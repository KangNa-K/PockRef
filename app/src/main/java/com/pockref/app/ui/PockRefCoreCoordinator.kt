package com.pockref.app.ui

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import com.pockref.app.core.CoreMode
import com.pockref.app.core.CoreRuntime
import com.pockref.app.core.SceneJsonMapper
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.toScene
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.lifecycle.viewModelScope
import org.json.JSONObject

/** Coalesces persistent changes from every controller at Android's frame boundary. */
internal class PockRefCoreCoordinator(private val viewModel: PockRefViewModel) : AutoCloseable {
    val runtime = CoreRuntime(
        viewModel.getApplication<Application>(),
        viewModel::resolveImageBytes,
        onDiagnostic = viewModel::recordCoreDiagnostic,
    )
    private var projectedState: PockRefUiState = viewModel._uiState.value
    private var framePending = false
    private val gestureCommands = mutableListOf<JSONObject>()
    private var gestureTarget: PockRefUiState? = null
    private var semanticGestureFrame = true
    private var observer: Job? = null
    private val frameLock = Any()
    private val frameExecutor = Executors.newSingleThreadExecutor(ThreadFactory { task ->
        Thread(task, "PockRef-core-frame").apply { isDaemon = true }
    })
    private val completedFrames = ConcurrentLinkedQueue<FrameResult>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingFrame: FrameSubmission? = null
    private var frameDrainScheduled = false
    private var latestFrameGeneration = 0L
    @Volatile private var closed = false
    private val frameCallback = Choreographer.FrameCallback {
        dispatchFrame()
    }

    fun start() {
        if (runtime.mode == CoreMode.KOTLIN) return
        runtime.setSourceCompactionListener {
            viewModel.viewModelScope.launch {
                flush()
                val state = viewModel._uiState.value
                val scene = state.toScene()
                val compacted = runtime.consumePreparedSources(scene)
                if (compacted !== scene) {
                    val next = state.withCoreScene(compacted)
                    viewModel._uiState.value = next
                    projectedState = next
                }
            }
        }
        observer = viewModel.viewModelScope.launch {
            viewModel.uiState.collect { state ->
                if (!samePersistentState(projectedState, state) && !framePending) {
                    framePending = true
                    Choreographer.getInstance().postFrameCallback(frameCallback)
                }
            }
        }
    }

    fun flush() {
        if (runtime.mode == CoreMode.KOTLIN) {
            projectedState = viewModel._uiState.value
            clearGestureCommands()
            return
        }
        if (framePending) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            framePending = false
        }
        submitCurrentFrame()
        awaitFrameWorker()
        applyCompletedFrames()
    }

    internal fun dispatchFrame() {
        if (framePending) Choreographer.getInstance().removeFrameCallback(frameCallback)
        framePending = false
        submitCurrentFrame()
    }

    private fun submitCurrentFrame() {
        if (closed) return
        val state = viewModel._uiState.value
        val commands = gestureCommands.takeIf {
            semanticGestureFrame && it.isNotEmpty() &&
                gestureTarget?.let { target -> samePersistentState(target, state) } == true
        }?.toList()
        clearGestureCommands()
        if (samePersistentState(projectedState, state)) return
        val before = projectedState.toScene()
        val after = state.toScene()
        val submission = FrameSubmission(
            generation = ++latestFrameGeneration,
            before = before,
            after = after,
            uiState = state,
            gestureActive = viewModel.sceneGestureActive,
            commands = commands?.map { JSONObject(it.toString()) },
        )
        projectedState = state
        synchronized(frameLock) {
            val queued = pendingFrame
            pendingFrame = if (queued == null) submission else queued.merge(submission)
            if (!frameDrainScheduled) {
                frameDrainScheduled = true
                frameExecutor.execute(::drainFrameQueue)
            }
        }
    }

    private fun drainFrameQueue() {
        while (true) {
            val submission = synchronized(frameLock) {
                pendingFrame.also {
                    pendingFrame = null
                    if (it == null) frameDrainScheduled = false
                }
            } ?: return

            try {
                val projected = runtime.afterAction(
                    submission.before,
                    submission.after,
                    submission.gestureActive,
                    submission.commands,
                )
                completedFrames.add(FrameResult(submission, projected))
                mainHandler.post(::applyCompletedFrames)
            } catch (error: Exception) {
                runtime.recordDiagnostic("Background frame update failed", error)
            } catch (error: LinkageError) {
                runtime.recordDiagnostic("Native frame runtime unavailable", error)
            }
        }
    }

    private fun awaitFrameWorker() {
        try {
            frameExecutor.submit {}.get()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
    }

    private fun applyCompletedFrames() {
        if (closed || Looper.myLooper() != Looper.getMainLooper()) return
        while (true) {
            val result = completedFrames.poll() ?: return
            val submission = result.submission
            if (submission.generation != latestFrameGeneration ||
                !samePersistentState(viewModel._uiState.value, submission.uiState) ||
                !samePersistentState(projectedState, submission.uiState) ||
                result.projected === submission.after
            ) continue
            val next = submission.uiState.withCoreScene(result.projected)
            viewModel._uiState.value = next
            projectedState = next
        }
    }

    /** Samples are accumulated on Main and submitted once at the next frame. */
    fun queueGesture(before: PockRefUiState, after: PockRefUiState, command: JSONObject?) {
        if (runtime.mode == CoreMode.KOTLIN) return
        val baseline = gestureTarget ?: projectedState
        if (command == null || !samePersistentState(baseline, before)) {
            semanticGestureFrame = false
            gestureCommands.clear()
        } else if (semanticGestureFrame) {
            gestureCommands.add(command)
        }
        gestureTarget = after
    }

    private fun clearGestureCommands() {
        gestureCommands.clear()
        gestureTarget = null
        semanticGestureFrame = true
    }

    fun apply(before: PockRefUiState, after: PockRefUiState, command: JSONObject? = null): PockRefUiState {
        if (runtime.mode == CoreMode.KOTLIN) return after
        flush()
        val native = if (command != null && runtime.mode == CoreMode.SHADOW) {
            runtime.execute(before.toScene(), command, after.toScene())
        } else null
        val scene = native ?: runtime.afterAction(before.toScene(), after.toScene(), gestureActive = false)
        return after.withCoreScene(scene).also { projectedState = it }
    }

    fun execute(state: PockRefUiState, command: JSONObject): PockRefUiState? {
        if (runtime.mode == CoreMode.KOTLIN) return null
        flush()
        return runtime.execute(state.toScene(), command)?.let { scene ->
            state.withCoreScene(scene).also { projectedState = it }
        }
    }

    fun beginGesture() {
        if (runtime.mode == CoreMode.KOTLIN) return
        flush()
        runtime.beginGesture(viewModel._uiState.value.toScene())
    }

    fun endGesture() {
        if (runtime.mode == CoreMode.KOTLIN) return
        flush()
        runtime.endGesture()
    }

    fun reset(source: PockRefScene? = null) {
        if (runtime.mode == CoreMode.KOTLIN) {
            projectedState = viewModel._uiState.value
            clearGestureCommands()
            return
        }
        discardQueuedFrames()
        clearGestureCommands()
        projectedState = viewModel._uiState.value
        val scene = projectedState.toScene()
        if (source != null) SceneJsonMapper.transferExtensions(source, scene)
        runtime.reset(scene)
    }

    fun history(before: PockRefUiState, expected: PockRefUiState, redo: Boolean): PockRefUiState {
        val scene = runtime.moveHistory(before.toScene(), expected.toScene(), redo)
        return expected.withCoreScene(scene).also { projectedState = it }
    }

    override fun close() {
        if (closed) return
        closed = true
        runtime.setSourceCompactionListener(null)
        observer?.cancel()
        if (framePending) Choreographer.getInstance().removeFrameCallback(frameCallback)
        framePending = false
        clearGestureCommands()
        synchronized(frameLock) { pendingFrame = null }
        if (runtime.mode != CoreMode.KOTLIN) {
            awaitFrameWorker()
            completedFrames.clear()
        }
        frameExecutor.shutdown()
        runtime.close()
    }

    private fun discardQueuedFrames() {
        if (framePending) {
            Choreographer.getInstance().removeFrameCallback(frameCallback)
            framePending = false
        }
        synchronized(frameLock) { pendingFrame = null }
        awaitFrameWorker()
        completedFrames.clear()
    }

    private data class FrameSubmission(
        val generation: Long,
        val before: PockRefScene,
        val after: PockRefScene,
        val uiState: PockRefUiState,
        val gestureActive: Boolean,
        val commands: List<JSONObject>?,
    ) {
        fun merge(next: FrameSubmission): FrameSubmission = copy(
            generation = next.generation,
            after = next.after,
            uiState = next.uiState,
            gestureActive = next.gestureActive,
            commands = if (commands != null && next.commands != null) commands + next.commands else null,
        )
    }

    private data class FrameResult(val submission: FrameSubmission, val projected: PockRefScene)
}

internal fun PockRefUiState.withCoreScene(scene: PockRefScene): PockRefUiState = copy(
    sceneName = scene.name,
    backgroundColor = scene.backgroundColor,
    images = scene.images,
    groups = scene.groups,
    requiresGroupFlattening = scene.requiresGroupFlattening,
    markupStrokes = if (markupModeActive) markupStrokes else scene.markupStrokes,
    markupTexts = if (markupModeActive) markupTexts else scene.markupTexts,
    markupLayers = scene.markupLayers,
    activeMarkupLayerId = scene.activeMarkupLayerId,
    markupSourceMetadata = scene.markupSourceMetadata,
    markupCompatibilityWarning = scene.markupCompatibilityWarning,
    watermark = scene.watermark,
    sceneDefaultSpacing = scene.defaultSpacing,
    sceneDefaultAlignment = scene.defaultAlignment,
).normalizeSelection()

private fun samePersistentState(a: PockRefUiState, b: PockRefUiState): Boolean =
    a.images === b.images && a.groups === b.groups && a.sceneName == b.sceneName &&
        a.backgroundColor == b.backgroundColor && a.requiresGroupFlattening == b.requiresGroupFlattening &&
        a.markupStrokes === b.markupStrokes && a.markupTexts === b.markupTexts &&
        a.markupLayers === b.markupLayers && a.activeMarkupLayerId == b.activeMarkupLayerId &&
        a.markupSourceMetadata == b.markupSourceMetadata && a.markupCompatibilityWarning == b.markupCompatibilityWarning &&
        a.watermark === b.watermark && a.sceneDefaultSpacing == b.sceneDefaultSpacing &&
        a.sceneDefaultAlignment == b.sceneDefaultAlignment && a.markupModeActive == b.markupModeActive
