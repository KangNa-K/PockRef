package com.pockref.app.core

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import android.os.SystemClock
import android.os.strictmode.DiskReadViolation
import android.system.Os
import android.util.Log
import android.view.FrameMetrics
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.BuildConfig
import com.pockref.app.MainActivity
import com.pockref.app.model.PockRefScene
import com.pockref.app.ui.PockRefAction
import com.pockref.app.ui.PockRefApp
import com.pockref.app.ui.PockRefViewModel
import com.pockref.app.ui.theme.PockRefTheme
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Manual 175-image PUR benchmark. Supply an absolute, target-app-readable largeScenePath.
 * Optional largeSceneMode selects the core and largeSceneLabel identifies baseline/fixed reports.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class LargeSceneRenderingPerformanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext

    @Test
    fun realPurPanZoomFramesAndMainThreadReads() {
        val arguments = InstrumentationRegistry.getArguments()
        val path = arguments.getString("largeScenePath")
        assumeTrue("Supply largeScenePath to run the manual real-file benchmark", !path.isNullOrBlank())
        val source = File(checkNotNull(path)).canonicalFile
        assertTrue("largeScenePath must be a readable PUR file", source.isFile && source.canRead())
        val modeName = arguments.getString("largeSceneMode") ?: CoreMode.configured().name
        val mode = CoreMode.valueOf(modeName.uppercase(java.util.Locale.ROOT))
        check(BuildConfig.DEBUG || mode == CoreMode.configured()) { "Mode overrides require a debug build" }
        val label = (arguments.getString("largeSceneLabel") ?: "manual")
            .replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64).ifBlank { "manual" }
        val directory = File(target.cacheDir, "large-scene-${UUID.randomUUID()}")
        val application = RenderingApplication(target, directory)
        val result = File(target.cacheDir, "large-scene-rendering-$label-${mode.name}-${UUID.randomUUID()}.json")
        val report = JSONObject().put("schemaVersion", 1).put("status", "running")
            .put("label", label).put("mode", mode.name).put("configuredBuildMode", CoreMode.configured().name)
            .put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT))
            .put("source", JSONObject().put("path", source.absolutePath).put("bytes", source.length()))
            .put("samplesPerPass", SAMPLES).put("warmups", WARMUPS).put("decodeSettleMs", DECODE_SETTLE_MS)
            .put("clock", "SystemClock.elapsedRealtimeNanos").put("durationUnit", "ns").put("memoryUnit", "KiB")
            .put("interactionScope", "ViewModel PanCanvas and ZoomCanvas dispatch, descendant draw recording and matching hardware frame commit")
            .put("inputScope", "Deterministic pan deltas and zoom factors through the production ViewModel entry point")
            .put("frameMetricsScope", "Window callbacks delivered during each pass, including adjacent frames and callback drops")
            .put("memoryScope", "Sampled process PSS after loading, warmup and each ten committed gestures, including test resources")
            .put("decodeScope", "Production PockRefApp, ViewModel codec and decoder with a fresh temporary cache per invocation")
            .put("firstBitmapReady", "unmeasured").put("processIsolated", false)
            .put("appLogsSuppressed", false)
            .put("strictModeScope", "A separate 60-pan diagnostic pass follows the timing pass with listener-only disk-read detection")
            .put("passes", JSONObject())
        val recovery = target.getSharedPreferences("pockref_recovery_session", Context.MODE_PRIVATE)
        val hadSessionFlag = recovery.contains("session_active")
        val sessionFlag = recovery.getBoolean("session_active", false)
        val realApplication = target.applicationContext as Application
        val token = UUID.randomUUID().toString()
        val resumed = CountDownLatch(1)
        val destroyed = CountDownLatch(1)
        var frameListenerAdded = false
        val viewportReady = CountDownLatch(1)
        val frames = FrameCollector()
        val draws = DrawRecorder()
        val frameThread = HandlerThread("PockRefLargeSceneFrames")
        val extractedSources = linkedSetOf<File>()
        val memorySamples = JSONArray()
        report.put("memorySamples", memorySamples)
        val sourceLength = source.length()
        val sourceModified = source.lastModified()
        var sourceHash: String? = null
        var activity: MainActivity? = null
        var viewModel: PockRefViewModel? = null
        var store: ViewModelStore? = null
        var viewModelJob: Job? = null
        var failure: Throwable? = null
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(created: Activity, savedInstanceState: Bundle?) {
                if (created !is MainActivity || created.intent.getStringExtra(TOKEN) != token) return
                check(activity == null) { "Unexpected benchmark Activity recreation" }
                activity = created
                store = created.viewModelStore
                val vm = ViewModelProvider(created, ViewModelProvider.AndroidViewModelFactory(application))[
                    PockRefViewModel::class.java]
                viewModel = vm
                viewModelJob = vm.viewModelScope.coroutineContext[Job]
                check(vm.getApplication<Application>() === application) { "Temporary ViewModel injection failed" }
                assertEquals("Selected core mode", mode, vm.coreCoordinator.runtime.mode)
                vm._uiState.value = vm.uiState.value.copy(
                    autoSaveEnabled = false, blankCanvasOpen = true, isBusy = true,
                    globalImageLock = false, lockCanvasFrozen = false,
                )
            }
            override fun onActivityCreated(created: Activity, savedInstanceState: Bundle?) {
                if (created !== activity) return
                created.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                created.setShowWhenLocked(true)
                created.setTurnScreenOn(true)
            }
            override fun onActivityDestroyed(destroyedActivity: Activity) {
                if (destroyedActivity === activity) destroyed.countDown()
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(started: Activity) {
                if (started === activity) resumed.countDown()
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        }
        // Attempt every cleanup step and preserve the original failure in the report.
        fun cleanup(name: String, action: () -> Unit) {
            try {
                action()
                report.put(name, true)
            } catch (error: Throwable) {
                report.put(name, false)
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        try {
            application.initializeDirectories()
            sourceHash = sha256(source)
            report.getJSONObject("source").put("sha256", sourceHash)
            check(application.getSharedPreferences("pockref_core", Context.MODE_PRIVATE).edit()
                .putString("internal_mode", mode.name).commit())
            check(application.getSharedPreferences("pockref_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("auto_save_enabled", false).commit())
            check(application.getSharedPreferences("pockref_updates", Context.MODE_PRIVATE).edit()
                .putLong("last_check", System.currentTimeMillis()).commit())
            frameThread.start()
            val frameHandler = Handler(frameThread.looper)
            realApplication.registerActivityLifecycleCallbacks(callbacks)
            val intent = Intent(target, MainActivity::class.java).putExtra(TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            target.startActivity(intent)
            assertTrue("Benchmark activity resumed", resumed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val launched = checkNotNull(activity)
            val vm = checkNotNull(viewModel)

            // Match production's Kotlin read, optional native read and source compaction on a worker.
            // Kotlin publishes retained blobs in java.io.tmpdir, outside the temporary Application.
            val workingCopy = source.copyTo(File(directory, "scene.pur"))
            val loadStarted = now()
            val kotlinScene = try {
                vm.codec.readFromFile(workingCopy)
            } finally {
                // Track only this parser's binding, including a failure after blob publication.
                vm.imageLazyLoader.sourceRaf?.fd?.let { descriptor ->
                    ParcelFileDescriptor.dup(descriptor).use { duplicate ->
                        val file = File(Os.readlink("/proc/self/fd/${duplicate.fd}")).canonicalFile
                        if (file != source && file.name.startsWith("pockref_source_")) extractedSources.add(file)
                    }
                }
            }
            val scene = vm.coreCoordinator.runtime.compactSources(
                vm.coreCoordinator.runtime.readScene(workingCopy.absolutePath, kotlinScene))
            report.put("sourceLoadNs", now() - loadStarted).put("imageCount", scene.images.size)
            assertEquals("Original large PUR image count", 175, scene.images.size)
            assertTrue("Real decoded sources remain file-backed", scene.images.all {
                it.imageBytes.isEmpty() && it.sourcePath != null
            })
            instrumentation.runOnMainSync {
                projectScene(vm, scene)
                check(ViewModelProvider(launched)[PockRefViewModel::class.java] === vm)
                assertTrue("Hardware rendering required", launched.window.decorView.isHardwareAccelerated)
                report.getJSONObject("device").put("refreshRateHz", launched.window.decorView.display.refreshRate)
                    .put("densityDpi", launched.resources.displayMetrics.densityDpi)
                launched.window.addOnFrameMetricsAvailableListener(frames, frameHandler)
                frameListenerAdded = true
                draws.attach(launched.window.decorView)
                launched.setContent {
                    val state by vm.uiState.collectAsState()
                    PockRefTheme(themeMode = state.themeMode, frostedGlassEnabled = state.frostedGlassEnabled) {
                        Box(Modifier.fillMaxSize().drawWithContent {
                            val started = now()
                            drawContent()
                            draws.afterDraw(state.canvasOffset, state.canvasScale, now() - started)
                        }) {
                            PockRefApp(state = state, onAction = { action ->
                                vm.onAction(action)
                                if (action is PockRefAction.UpdateCanvasViewport && action.width > 0f && action.height > 0f) {
                                    viewportReady.countDown()
                                }
                            }, coreRuntime = vm.coreCoordinator.runtime, imageLazyLoader = vm.imageLazyLoader,
                                imageDecoder = vm.imageDecoder, errorsFlow = vm.errors)
                        }
                    }
                }
            }
            assertTrue("Canvas viewport measured", viewportReady.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { vm.onAction(PockRefAction.FitToScreen) }
            memorySamples.put(memory("loaded", 0))
            // Give the actual asynchronous image pipeline a fixed, repeatable head start.
            // Decode completion and time to first bitmap remain explicitly unmeasured.
            SystemClock.sleep(DECODE_SETTLE_MS)
            repeat(WARMUPS) { step -> gesture(vm, draws, PockRefAction.PanCanvas(if (step % 2 == 0) Offset(12f, 6f) else Offset(-12f, -6f))) }
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            try {
                val preview = File(target.cacheDir, "large-scene-$label-${UUID.randomUUID()}.png")
                preview.outputStream().use { output ->
                    check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                report.put("screenshot", preview.absolutePath)
            } finally {
                screenshot.recycle()
            }
            instrumentation.runOnMainSync {
                val state = vm.uiState.value
                report.put("viewport", JSONObject().put("width", state.canvasViewportSize.width)
                    .put("height", state.canvasViewportSize.height).put("scale", state.canvasScale)
                    .put("offsetX", state.canvasOffset.x).put("offsetY", state.canvasOffset.y))
            }
            report.put("gcCountersBefore", JSONObject(Debug.getRuntimeStats()))
            val passes = report.getJSONObject("passes")
            for (name in listOf("timing", "strictMode", "zoom")) {
                val output = JSONObject()
                passes.put(name, output)
                measureGestures(name, vm, draws, frames, frameHandler, memorySamples, output)
                if (name == "strictMode" && arguments.getString("largeSceneExpectNoDrawReads") == "true") {
                    assertEquals("Drawing performs no file metadata reads", 0,
                        output.getJSONObject("strictMode").getInt("drawCaptureDiskReadCallbacks"))
                }
            }
            report.put("gcCountersAfter", JSONObject(Debug.getRuntimeStats()))
                .put("peakPssKiB", peakMemory(memorySamples))
            instrumentation.runOnMainSync {
                assertEquals("Final image count", scene.images.size, vm.uiState.value.images.size)
                assertEquals("Core mode preserved", mode, vm.coreCoordinator.runtime.mode)
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            frames.collecting.set(false)
            cleanup("activityClosed") {
                activity?.let { launched ->
                    instrumentation.runOnMainSync {
                        draws.close()
                        if (frameListenerAdded) launched.window.removeOnFrameMetricsAvailableListener(frames)
                        try { launched.setContent { } } finally { launched.finishAndRemoveTask() }
                    }
                    assertTrue("Benchmark Activity destroyed", destroyed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                }
            }
            cleanup("viewModelReleased") {
                try {
                    instrumentation.runOnMainSync { store?.clear() }
                    runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)) { viewModelJob?.join() } }
                } finally {
                    instrumentation.runOnMainSync { viewModel?.codec?.release() }
                }
            }
            cleanup("activityCallbacksUnregistered") { realApplication.unregisterActivityLifecycleCallbacks(callbacks) }
            cleanup("frameThreadStopped") {
                frameThread.quitSafely()
                frameThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                check(!frameThread.isAlive) { "FrameMetrics thread still running" }
            }
            cleanup("recoveryPreferenceRestored") {
                val edit = recovery.edit()
                if (hadSessionFlag) edit.putBoolean("session_active", sessionFlag) else edit.remove("session_active")
                check(edit.commit() && recovery.contains("session_active") == hadSessionFlag &&
                    recovery.getBoolean("session_active", false) == sessionFlag)
            }
            cleanup("temporaryPreferencesRemoved") { application.clearPreferences() }
            cleanup("extractedSourcesRemoved") {
                check(extractedSources.map { !it.exists() || it.delete() }.all { it })
            }
            cleanup("temporaryFilesRemoved") { check(directory.deleteRecursively()) }
            cleanup("sourcePreserved") {
                check(source.length() == sourceLength && source.lastModified() == sourceModified)
                sourceHash?.let { assertEquals("Source PUR SHA-256 preserved", it, sha256(source)) }
            }
        }
        report.put("status", if (failure == null) "passed" else "failed")
        failure?.let { report.put("failure", Log.getStackTraceString(it)) }
        val pending = File.createTempFile("large-scene-report-", ".json", target.cacheDir)
        try {
            pending.writeText(report.toString(2))
            Os.rename(pending.absolutePath, result.absolutePath)
        } finally {
            pending.delete()
        }
        Log.i(TAG, "${report.getString("status")} ${result.absolutePath}")
        instrumentation.sendStatus(0, Bundle().apply { putString("largeSceneReport", result.absolutePath) })
        failure?.let { throw it }
    }

    private fun projectScene(vm: PockRefViewModel, scene: PockRefScene) {
        vm._uiState.value = vm.uiState.value.copy(
            sceneName = scene.name, images = scene.images, groups = scene.groups,
            requiresGroupFlattening = scene.requiresGroupFlattening,
            backgroundColor = scene.backgroundColor, backgroundCustomColor = scene.backgroundColor,
            markupStrokes = scene.markupStrokes, markupTexts = scene.markupTexts,
            markupSourceMetadata = scene.markupSourceMetadata, markupCompatibilityWarning = scene.markupCompatibilityWarning,
            markupLayers = scene.markupLayers, activeMarkupLayerId = scene.activeMarkupLayerId,
            watermark = scene.watermark, sceneDefaultSpacing = scene.defaultSpacing,
            sceneDefaultAlignment = scene.defaultAlignment, autoSaveEnabled = false,
            blankCanvasOpen = true, isBusy = false, selectedImageId = null, selectedImageIds = emptySet(),
            globalImageLock = false, lockCanvasFrozen = false,
        )
        vm.coreCoordinator.reset(scene)
    }

    private fun measureGestures(
        name: String, vm: PockRefViewModel, draws: DrawRecorder, frames: FrameCollector,
        handler: Handler, memorySamples: JSONArray, output: JSONObject,
    ) {
        val diskReads = DiskReadCollector()
        val samples = JSONArray()
        output.put("samples", samples)
        memorySamples.put(memory(name, 0))
        frames.reset()
        try {
            instrumentation.runOnMainSync {
                if (name == "strictMode") diskReads.install()
                frames.collecting.set(true)
            }
            repeat(SAMPLES) { step ->
                // A closed rectangle keeps both passes over the same visible scene region.
                val delta = when (step / 15) {
                    0 -> Offset(12f, 6f)
                    1 -> Offset(-12f, 6f)
                    2 -> Offset(-12f, -6f)
                    else -> Offset(12f, -6f)
                }
                val action = if (name == "zoom") {
                    PockRefAction.ZoomCanvas(if (step < SAMPLES / 2) 1.05f else 1f / 1.05f, Offset.Zero)
                } else {
                    PockRefAction.PanCanvas(delta)
                }
                samples.put(gesture(vm, draws, action))
                if ((step + 1) % 10 == 0) memorySamples.put(memory(name, step + 1))
            }
            instrumentation.runOnMainSync { }
            val drained = CountDownLatch(1)
            handler.post { drained.countDown() }
            assertTrue("FrameMetrics callback drain", drained.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync {
                frames.collecting.set(false)
                diskReads.close()
            }
            output.put("strictMode", diskReads.json())
        }
        val windowMetrics = frames.json()
        val passMemory = JSONArray((0 until memorySamples.length()).map(memorySamples::getJSONObject)
            .filter { it.getString("phase") == name })
        output.put("dispatch", summary((0 until samples.length()).map { samples.getJSONObject(it).getLong("dispatchNs") }))
            .put("gestureToFrameCommit", summary((0 until samples.length()).map { samples.getJSONObject(it).getLong("commitNs") }))
            .put("descendantDraw", summary((0 until samples.length()).map { samples.getJSONObject(it).getLong("drawNs") }))
            .put("windowFrameMetrics", windowMetrics).put("peakPssKiB", peakMemory(passMemory))
        assertEquals("Sixty committed gestures in $name", SAMPLES, samples.length())
        assertTrue("Actual Window.FrameMetrics samples in $name", windowMetrics.getInt("count") > 0)
    }

    private fun gesture(vm: PockRefViewModel, draws: DrawRecorder, action: PockRefAction): JSONObject {
        var request: DrawRequest? = null
        try {
            instrumentation.runOnMainSync {
                val state = vm.uiState.value
                val start = now()
                vm.onAction(action)
                val elapsed = now() - start
                val updated = vm.uiState.value
                when (action) {
                    is PockRefAction.PanCanvas -> assertEquals("PanCanvas offset", state.canvasOffset + action.delta, updated.canvasOffset)
                    is PockRefAction.ZoomCanvas -> assertTrue("ZoomCanvas scale", state.canvasScale != updated.canvasScale)
                    else -> error("Unexpected gesture")
                }
                val next = DrawRequest(updated.canvasOffset, updated.canvasScale)
                next.startNs = start
                next.dispatchNs = elapsed
                request = next
                draws.begin(next)
            }
            val measured = checkNotNull(request)
            assertTrue("Gesture matching draw and hardware commit", measured.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue("Confirmed target draw token", measured.drawFrameToken > 0)
            assertEquals("Matching draw and commit frame", measured.drawFrameToken, measured.commitFrameToken)
            assertTrue("Positive gesture-to-commit time", measured.commitNs > 0)
            return JSONObject().put("dispatchNs", measured.dispatchNs).put("commitNs", measured.commitNs)
                .put("drawNs", measured.drawNs).put("frameToken", measured.commitFrameToken)
                .put("offsetX", measured.offset.x).put("offsetY", measured.offset.y).put("scale", measured.scale)
        } finally {
            instrumentation.runOnMainSync { request?.let(draws::clear) }
        }
    }

    private class DrawRequest(val offset: Offset, val scale: Float) {
        val finished = CountDownLatch(1)
        var startNs = 0L
        var dispatchNs = 0L
        var drawNs = 0L
        var commitNs = 0L
        var drawFrameToken = 0L
        var commitFrameToken = 0L
    }

    /** Same per-frame draw/commit pairing used by CoreRenderingPerformanceTest, keyed by viewport. */
    private class DrawRecorder : ViewTreeObserver.OnPreDrawListener {
        private var view: View? = null
        private var observer: ViewTreeObserver? = null
        private var pending: DrawRequest? = null
        private var nextToken = 0L
        private var drawingFrame: DrawFrame? = null
        private val callbacks = linkedMapOf<Runnable, ViewTreeObserver>()

        fun attach(view: View) {
            this.view = view
            observer = view.viewTreeObserver.also { it.addOnPreDrawListener(this) }
        }

        fun begin(request: DrawRequest) {
            check(observer != null && pending == null)
            pending = request
        }

        override fun onPreDraw(): Boolean {
            drawingFrame = null
            val request = pending ?: return true
            if (request.finished.count == 0L) return true
            val tree = checkNotNull(view).viewTreeObserver
            val frame = DrawFrame(++nextToken, request)
            drawingFrame = frame
            val callback = object : Runnable {
                override fun run() {
                    callbacks.remove(this)
                    if (pending !== request || !frame.matched || request.finished.count == 0L) return
                    request.drawFrameToken = frame.token
                    request.commitFrameToken = frame.token
                    request.drawNs = frame.drawNs
                    request.commitNs = now() - request.startNs
                    request.finished.countDown()
                }
            }
            callbacks[callback] = tree
            tree.registerFrameCommitCallback(callback)
            return true
        }

        fun afterDraw(offset: Offset, scale: Float, elapsedNs: Long) {
            val frame = drawingFrame ?: return
            if (pending === frame.request && offset == frame.request.offset && scale == frame.request.scale) {
                frame.matched = true
                frame.drawNs = elapsedNs
            }
        }

        fun clear(request: DrawRequest) {
            if (pending !== request) return
            pending = null
            drawingFrame = null
            unregisterCallbacks()
        }

        fun close() {
            pending = null
            drawingFrame = null
            val tree = observer?.takeIf { it.isAlive } ?: view?.viewTreeObserver
            tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            unregisterCallbacks()
            observer = null
            view = null
        }

        private fun unregisterCallbacks() {
            for ((callback, registered) in callbacks) {
                val tree = registered.takeIf { it.isAlive } ?: view?.viewTreeObserver
                tree?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(callback)
            }
            callbacks.clear()
        }

        private class DrawFrame(val token: Long, val request: DrawRequest) {
            var matched = false
            var drawNs = 0L
        }
    }

    private class FrameCollector : Window.OnFrameMetricsAvailableListener {
        val collecting = AtomicBoolean(false)
        private val totals = mutableListOf<Long>()
        private val draws = mutableListOf<Long>()
        private var drops = 0

        @Synchronized override fun onFrameMetricsAvailable(window: Window, metrics: FrameMetrics, dropped: Int) {
            if (!collecting.get()) return
            totals.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
            draws.add(metrics.getMetric(FrameMetrics.DRAW_DURATION))
            drops += dropped
        }

        @Synchronized fun reset() {
            collecting.set(false)
            totals.clear()
            draws.clear()
            drops = 0
        }

        @Synchronized fun json(): JSONObject = JSONObject().put("count", totals.size).put("droppedCallbacks", drops)
            .put("totalDuration", summary(totals)).put("drawDuration", summary(draws))
    }

    private class DiskReadCollector : AutoCloseable {
        private var previous: StrictMode.ThreadPolicy? = null
        private var installed = false
        private var total = 0
        private var drawCapture = 0
        private val stacks = linkedMapOf<String, Int>()

        fun install() {
            previous = StrictMode.getThreadPolicy()
            // Listener-only policy avoids StrictMode logcat penalties during every offending frame.
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads()
                .penaltyListener({ command -> command.run() }) { violation ->
                    if (violation is DiskReadViolation) record(violation)
                }.build())
            installed = true
        }

        @Synchronized private fun record(violation: DiskReadViolation) {
            total++
            val trace = violation.stackTrace
            val app = trace.any { it.className.startsWith("com.pockref.app.") }
            val drawing = app && trace.any {
                it.methodName.contains("capture", ignoreCase = true) ||
                    it.className.startsWith("androidx.compose.ui") && it.methodName.contains("draw", ignoreCase = true)
            }
            if (drawing) drawCapture++
            val key = trace.take(24).joinToString("\n")
            if (key in stacks || stacks.size < 16) stacks[key] = (stacks[key] ?: 0) + 1
        }

        override fun close() {
            previous?.let(StrictMode::setThreadPolicy)
            previous = null
        }

        @Synchronized fun json(): JSONObject = JSONObject().put("enabled", installed).put("penaltyLog", false)
            .put("mainThreadDiskReadCallbacks", total).put("drawCaptureDiskReadCallbacks", drawCapture)
            .put("countScope", "Delivered DiskReadViolation callbacks, subject to platform per-loop limits and deduplication")
            .put("stackSamples", JSONArray(stacks.map { (stack, count) ->
                JSONObject().put("count", count).put("stack", stack)
            }))
    }

    private class RenderingApplication(context: Context, directory: File) : Application() {
        private val prefix = "large-scene-${UUID.randomUUID()}-"
        private val preferenceNames = linkedSetOf<String>()
        private val temporaryFiles = File(directory, "files")
        private val temporaryCache = File(directory, "cache")
        init { attachBaseContext(context) }
        fun initializeDirectories() {
            check(temporaryFiles.mkdirs())
            check(temporaryCache.mkdirs())
        }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = temporaryFiles
        override fun getCacheDir(): File = temporaryCache
        @Synchronized override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = prefix + name
            preferenceNames.add(isolatedName)
            return super.getSharedPreferences(isolatedName, mode)
        }
        @Synchronized fun clearPreferences() {
            check(preferenceNames.map { deleteSharedPreferences(it) }.all { it })
        }
    }

    private companion object {
        const val TAG = "PockRefLargeScenePerf"
        const val TOKEN = "com.pockref.app.core.LARGE_SCENE_BENCHMARK"
        const val WARMUPS = 8
        const val SAMPLES = 60
        const val DECODE_SETTLE_MS = 5_000L
        const val TIMEOUT_SECONDS = 60L
        fun now(): Long = SystemClock.elapsedRealtimeNanos()

        fun summary(values: List<Long>): JSONObject {
            if (values.isEmpty()) return JSONObject().put("count", 0)
            val sorted = values.sorted()
            return JSONObject().put("count", values.size).put("minNs", sorted.first())
                .put("p50Ns", sorted[ceil(values.size * 0.5).toInt() - 1])
                .put("p95Ns", sorted[ceil(values.size * 0.95).toInt() - 1])
                .put("maxNs", sorted.last()).put("samplesNs", JSONArray(values))
        }

        fun memory(phase: String, pans: Int): JSONObject {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            assertTrue("Positive sampled process PSS", info.totalPss > 0)
            return JSONObject().put("phase", phase).put("completedGestures", pans).put("atNs", now())
                .put("totalPss", info.totalPss).put("dalvikPss", info.dalvikPss).put("nativePss", info.nativePss)
        }

        fun peakMemory(samples: JSONArray): JSONObject {
            val snapshots = (0 until samples.length()).map(samples::getJSONObject)
            return JSONObject().put("totalPss", snapshots.maxOf { it.getInt("totalPss") })
                .put("dalvikPss", snapshots.maxOf { it.getInt("dalvikPss") })
                .put("nativePss", snapshots.maxOf { it.getInt("nativePss") })
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                var count = input.read(buffer)
                while (count >= 0) {
                    digest.update(buffer, 0, count)
                    count = input.read(buffer)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
