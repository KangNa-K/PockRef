package com.pockref.app.core

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.BuildConfig
import com.pockref.app.MainActivity
import com.pockref.app.model.CropRect
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.app.ui.PockRefAction
import com.pockref.app.ui.PockRefApp
import com.pockref.app.ui.PockRefViewModel
import com.pockref.app.ui.theme.PockRefTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real PockRefApp draws in a separate MainActivity task with a pre-injected temporary ViewModel. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class CoreRenderingPerformanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext

    @Test
    fun fixedSceneInteractionFramesAndMemory() {
        assumeTrue("Mode preference selection requires a debug variant", BuildConfig.DEBUG)
        val directory = File(target.cacheDir, "core-rendering-${UUID.randomUUID()}")
        check(directory.mkdirs())
        val report = JSONObject().put("schemaVersion", 1).put("status", "running")
            .put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT))
            .put("warmups", WARMUPS).put("samplesPerAction", SAMPLES).put("imageCount", 200)
            .put("clock", "SystemClock.elapsedRealtimeNanos").put("durationUnit", "ns")
            .put("memoryUnit", "KiB").put("modes", JSONObject())
            .put("interactionScope", "ViewModel FlipHorizontal or Undo dispatch through a matching Compose draw and hardware frame commit. Input dispatch, GPU completion and display presentation are unmeasured.")
            .put("frameCommitValidation", "Commit callbacks are registered at OnPreDraw. The target state must draw with the same frame token before its commit completes the interaction.")
            .put("frameMetricsScope", "Actual Window.FrameMetrics callbacks during measured interactions, including adjacent frames. Listener drops are counted.")
            .put("memoryScope", "Startup PSS samples cover content installation and warmup pair boundaries. Warmed PSS samples follow all warmups and every sixth measured pair, after frame commit. peakPssKiB includes both phases. Sequential modes share process heaps, caches and the rendering harness.")
            .put("processIsolated", false)
            .put("firstVisible", JSONObject().put("status", "unmeasured")
                .put("reason", "The production decode pipeline exposes no bitmap-ready observer to this harness"))
            .put("bitmapToFirstDraw", JSONObject().put("status", "unmeasured"))
            .put("fullRender", JSONObject().put("status", "unmeasured"))
            .put("tileDecode", JSONObject().put("status", "unmeasured")
                .put("reason", "The shared 240x160 asset exercises normal image decoding. It does not activate large-image region tiles."))
            .put("isolation", "Temporary Application files/cache and uniquely named preferences. A ViewModel is installed before MainActivity.onCreate. The real recovery session flag is restored after the separate task closes.")
        try {
            val source = File(directory, "image-1.png")
            instrumentation.context.assets.open("pur-compat/image-1.png").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            for (mode in CoreMode.entries) {
                val output = JSONObject()
                report.getJSONObject("modes").put(mode.name, output)
                benchmarkMode(mode, File(directory, mode.name), source, output)
            }
            report.put("gates", gates(report.getJSONObject("modes"))).put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("failure", Log.getStackTraceString(error))
            throw error
        } finally {
            val removed = directory.deleteRecursively()
            report.put("temporaryFilesRemoved", removed)
            if (!removed) report.put("status", "failed")
            val result = File(target.cacheDir, "core-rendering-benchmark.json")
            val pending = File.createTempFile("core-rendering-result-", ".json", target.cacheDir)
            try {
                pending.writeText(report.toString(2))
                Os.rename(pending.absolutePath, result.absolutePath)
            } finally {
                pending.delete()
            }
            Log.i(TAG, "Rendering result ${report.getString("status")} ${result.absolutePath}")
            assertTrue("Rendering temporary directory cleanup", removed)
        }
    }

    private fun benchmarkMode(mode: CoreMode, directory: File, source: File, output: JSONObject) {
        check(directory.mkdirs())
        val application = RenderingApplication(target, directory)
        val modePrefs = application.getSharedPreferences("pockref_core", Context.MODE_PRIVATE)
        val originalMode = modePrefs.getString("internal_mode", null)
        val hadMode = modePrefs.contains("internal_mode")
        val recovery = target.getSharedPreferences("pockref_recovery_session", Context.MODE_PRIVATE)
        val hadSessionFlag = recovery.contains("session_active")
        val sessionFlag = recovery.getBoolean("session_active", false)
        val realApplication = target.applicationContext as Application
        val token = UUID.randomUUID().toString()
        val destroyed = CountDownLatch(1)
        val frames = FrameCollector()
        val frameThread = HandlerThread("PockRefRenderingFrames").apply { start() }
        val handler = Handler(frameThread.looper)
        val draws = DrawRecorder()
        var activity: MainActivity? = null
        var viewModel: PockRefViewModel? = null
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(created: Activity, savedInstanceState: Bundle?) {
                if (created !is MainActivity || created.intent.getStringExtra(TOKEN) != token) return
                check(activity == null) { "Unexpected benchmark Activity recreation" }
                activity = created
                val vm = ViewModelProvider(created, ViewModelProvider.AndroidViewModelFactory(application))[
                    PockRefViewModel::class.java]
                check(vm.getApplication<Application>() === application) { "Temporary ViewModel injection failed" }
                viewModel = vm
                assertEquals("Rendering coreMode", mode, vm.coreCoordinator.runtime.mode)
                val images = fixedImages(source)
                vm._uiState.value = vm.uiState.value.copy(
                    sceneName = "Rendering benchmark", images = images, groups = emptyList(),
                    selectedImageId = images[SELECTED].id, selectedImageIds = setOf(images[SELECTED].id),
                    requiresGroupFlattening = false, blankCanvasOpen = true,
                    globalImageLock = false, autoSaveEnabled = false, canvasScale = 0.15f,
                    canvasOffset = Offset.Zero,
                )
                vm.coreCoordinator.reset()
            }
            override fun onActivityDestroyed(destroyedActivity: Activity) {
                if (destroyedActivity === activity) destroyed.countDown()
            }
            override fun onActivityCreated(created: Activity, savedInstanceState: Bundle?) {
                if (created !== activity) return
                created.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                created.setShowWhenLocked(true)
                created.setTurnScreenOn(true)
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        }
        try {
            check(modePrefs.edit().putString("internal_mode", mode.name).commit())
            check(application.getSharedPreferences("pockref_settings", Context.MODE_PRIVATE).edit()
                .putBoolean("auto_save_enabled", false).commit())
            check(application.getSharedPreferences("pockref_updates", Context.MODE_PRIVATE).edit()
                .putLong("last_check", System.currentTimeMillis()).commit())
            realApplication.registerActivityLifecycleCallbacks(callbacks)
            val intent = Intent(target, MainActivity::class.java).putExtra(TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val launched = instrumentation.startActivitySync(intent) as MainActivity
            check(launched === activity && viewModel != null) { "MainActivity pre-create hook did not run" }
            val vm = checkNotNull(viewModel)
            instrumentation.runOnMainSync {
                check(ViewModelProvider(launched)[PockRefViewModel::class.java] === vm)
                assertTrue("Hardware rendering required", launched.window.decorView.isHardwareAccelerated)
                launched.window.addOnFrameMetricsAvailableListener(frames, handler)
                draws.attach(launched.window.decorView)
                launched.setContent {
                    val state by vm.uiState.collectAsState()
                    PockRefTheme(themeMode = state.themeMode, frostedGlassEnabled = state.frostedGlassEnabled) {
                        Box(Modifier.fillMaxSize().drawWithContent {
                            drawContent()
                            draws.afterDraw(state.images[SELECTED].flipX)
                        }) {
                            PockRefApp(state = state, onAction = vm::onAction,
                                coreRuntime = vm.coreCoordinator.runtime, imageLazyLoader = vm.imageLazyLoader,
                                imageDecoder = vm.imageDecoder, errorsFlow = vm.errors)
                        }
                    }
                }
            }
            val memorySamples = JSONArray().put(memory("startup", 0))
            repeat(WARMUPS) { warmup ->
                interactionPair(vm, draws)
                if (warmup + 1 < WARMUPS) memorySamples.put(memory("startup", warmup + 1))
            }
            memorySamples.put(memory("warmed", 0))
            val beforeGc = Debug.getRuntimeStats()
            val flips = mutableListOf<Long>()
            val undos = mutableListOf<Long>()
            frames.collecting.set(true)
            repeat(SAMPLES) { sample ->
                val pair = interactionPair(vm, draws)
                flips.add(pair.first)
                undos.add(pair.second)
                if ((sample + 1) % 6 == 0) memorySamples.put(memory("warmed", sample + 1))
            }
            // A handler barrier drains callbacks already queued by the final committed frame.
            val drained = CountDownLatch(1)
            handler.post { drained.countDown() }
            assertTrue("FrameMetrics callback drain", drained.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            frames.collecting.set(false)
            val metrics = frames.json()
            assertTrue("Actual FrameMetrics samples required", metrics.getInt("count") >= SAMPLES)
            val memorySnapshots = (0 until memorySamples.length()).map { memorySamples.getJSONObject(it) }
            output.put("flipToFrameCommit", summary(flips)).put("undoToFrameCommit", summary(undos))
                .put("interactionToFrameCommit", summary(flips + undos)).put("windowFrameMetrics", metrics)
                .put("memorySamples", memorySamples).put("peakPssKiB", peakMemory(memorySnapshots))
                .put("startupPeakPssKiB", peakMemory(memorySnapshots.filter { it.getString("phase") == "startup" }))
                .put("warmedPeakPssKiB", peakMemory(memorySnapshots.filter { it.getString("phase") == "warmed" }))
                .put("gcCountersBefore", JSONObject(beforeGc)).put("gcCountersAfter", JSONObject(Debug.getRuntimeStats()))
            instrumentation.runOnMainSync {
                val state = vm.uiState.value
                assertEquals("Rendering image count", 200, state.images.size)
                assertTrue("Rendering sources remain file-backed", state.images.all { it.imageBytes.isEmpty() && it.sourcePath != null })
                assertEquals("Rendering undo restored flip", false, state.images[SELECTED].flipX)
                assertEquals("Rendering mode remains selected", mode, vm.coreCoordinator.runtime.mode)
                fixedImages(source).zip(state.images).forEach { (expected, actual) ->
                    val label = "Rendering undo image ${expected.id}"
                    assertEquals("$label id", expected.id, actual.id)
                    assertEquals("$label center", expected.center, actual.center)
                    assertEquals("$label displaySize", expected.displaySize, actual.displaySize)
                    assertEquals("$label rotation", expected.rotationDegrees, actual.rotationDegrees, 0.001f)
                    assertEquals("$label scale", expected.scale, actual.scale, 0.001f)
                    assertEquals("$label flipX", expected.flipX, actual.flipX)
                    assertEquals("$label flipY", expected.flipY, actual.flipY)
                    assertEquals("$label crop", expected.cropRect, actual.cropRect)
                }
            }
            Log.i(TAG, "${mode.name} interaction p95=${output.getJSONObject("interactionToFrameCommit").getLong("p95Ns")}ns peakPss=${output.getJSONObject("peakPssKiB").getLong("totalPss")}KiB")
        } finally {
            frames.collecting.set(false)
            try {
                activity?.let { launched ->
                    instrumentation.runOnMainSync {
                        draws.close()
                        launched.window.removeOnFrameMetricsAvailableListener(frames)
                        launched.setContent { }
                        launched.finishAndRemoveTask()
                    }
                    assertTrue("Rendering Activity destruction", destroyed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    instrumentation.waitForIdleSync()
                }
            } finally {
                realApplication.unregisterActivityLifecycleCallbacks(callbacks)
                frameThread.quitSafely()
                frameThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                instrumentation.runOnMainSync { viewModel?.codec?.release() }
                val restoreMode = modePrefs.edit()
                if (hadMode) restoreMode.putString("internal_mode", originalMode) else restoreMode.remove("internal_mode")
                val modeRestored = restoreMode.commit() && modePrefs.contains("internal_mode") == hadMode &&
                    modePrefs.getString("internal_mode", null) == originalMode
                val restoreRecovery = recovery.edit()
                if (hadSessionFlag) restoreRecovery.putBoolean("session_active", sessionFlag)
                else restoreRecovery.remove("session_active")
                val recoveryRestored = restoreRecovery.commit() && recovery.contains("session_active") == hadSessionFlag &&
                    recovery.getBoolean("session_active", false) == sessionFlag
                output.put("modePreferenceRestored", modeRestored).put("recoveryPreferenceRestored", recoveryRestored)
                application.clearPreferences()
                assertTrue("Rendering mode preference restoration", modeRestored)
                assertTrue("Recovery session flag restoration", recoveryRestored)
                assertTrue("FrameMetrics handler thread stopped", !frameThread.isAlive)
            }
        }
    }

    private fun interactionPair(vm: PockRefViewModel, draws: DrawRecorder): Pair<Long, Long> {
        val flip = interaction(vm, draws, true, PockRefAction.FlipHorizontal)
        val undo = interaction(vm, draws, false, PockRefAction.Undo)
        return flip to undo
    }

    private fun interaction(vm: PockRefViewModel, draws: DrawRecorder, expectedFlip: Boolean, action: PockRefAction): Long {
        val request = DrawRequest(expectedFlip)
        try {
            instrumentation.runOnMainSync {
                draws.begin(request)
                request.startNs = SystemClock.elapsedRealtimeNanos()
                vm.onAction(action)
                assertEquals("$action semantic result", expectedFlip, vm.uiState.value.images[SELECTED].flipX)
            }
            assertTrue("$action matching draw and hardware commit", request.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue("$action valid interaction duration", request.elapsedNs > 0)
            assertTrue("$action confirmed target draw token", request.drawFrameToken > 0)
            assertEquals("$action same draw and commit frame", request.drawFrameToken, request.commitFrameToken)
            return request.elapsedNs
        } finally {
            instrumentation.runOnMainSync { draws.clear(request) }
        }
    }

    private class DrawRequest(val expectedFlip: Boolean) {
        val finished = CountDownLatch(1)
        var startNs = 0L
        var elapsedNs = 0L
        var drawFrameToken = 0L
        var commitFrameToken = 0L
    }

    /** All recorder access, including commit callbacks, runs on the Activity main thread. */
    private class DrawRecorder : ViewTreeObserver.OnPreDrawListener {
        private var view: View? = null
        private var observer: ViewTreeObserver? = null
        private var pending: DrawRequest? = null
        private var nextFrameToken = 0L
        private var drawingFrame: DrawFrame? = null
        private val commitCallbacks = linkedMapOf<Runnable, ViewTreeObserver>()

        fun attach(view: View) {
            check(observer == null) { "Draw recorder already attached" }
            this.view = view
            observer = view.viewTreeObserver.also { it.addOnPreDrawListener(this) }
        }

        fun begin(request: DrawRequest) {
            check(observer != null && pending == null) { "Draw recorder requires an attached idle observer" }
            pending = request
        }

        override fun onPreDraw(): Boolean {
            drawingFrame = null
            val request = pending ?: return true
            if (request.finished.count == 0L) return true
            val tree = checkNotNull(view).viewTreeObserver
            val frame = DrawFrame(++nextFrameToken, request)
            drawingFrame = frame
            // Each callback retains its own frame, including when another listener cancels a draw.
            val callback = object : Runnable {
                override fun run() {
                    commitCallbacks.remove(this)
                    if (pending !== request || frame.drawToken != frame.token || request.finished.count == 0L) return
                    request.drawFrameToken = frame.drawToken
                    request.commitFrameToken = frame.token
                    request.elapsedNs = SystemClock.elapsedRealtimeNanos() - request.startNs
                    request.finished.countDown()
                }
            }
            commitCallbacks[callback] = tree
            tree.registerFrameCommitCallback(callback)
            return true
        }

        fun afterDraw(flip: Boolean) {
            val frame = drawingFrame ?: return
            if (pending === frame.request && flip == frame.request.expectedFlip) frame.drawToken = frame.token
        }

        fun clear(request: DrawRequest) {
            if (pending !== request) return
            pending = null
            drawingFrame = null
            unregisterCommitCallbacks()
        }

        fun close() {
            pending = null
            drawingFrame = null
            val tree = observer?.takeIf { it.isAlive } ?: view?.viewTreeObserver
            tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            unregisterCommitCallbacks()
            observer = null
            view = null
        }

        private fun unregisterCommitCallbacks() {
            val current = view?.viewTreeObserver
            for ((callback, registeredObserver) in commitCallbacks) {
                val tree = registeredObserver.takeIf { it.isAlive } ?: current
                tree?.takeIf { it.isAlive }?.unregisterFrameCommitCallback(callback)
            }
            commitCallbacks.clear()
        }

        private class DrawFrame(val token: Long, val request: DrawRequest) {
            var drawToken = 0L
        }
    }

    private class FrameCollector : Window.OnFrameMetricsAvailableListener {
        val collecting = AtomicBoolean(false)
        private val totals = mutableListOf<Long>()
        private val draws = mutableListOf<Long>()
        private var drops = 0
        override fun onFrameMetricsAvailable(window: Window, frameMetrics: FrameMetrics, dropCountSinceLastInvocation: Int) {
            if (!collecting.get()) return
            synchronized(this) {
                totals.add(frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION))
                draws.add(frameMetrics.getMetric(FrameMetrics.DRAW_DURATION))
                drops += dropCountSinceLastInvocation
            }
        }
        @Synchronized fun json(): JSONObject {
            assertTrue("Valid Window total durations", totals.all { it > 0 })
            assertTrue("Valid Window draw durations", draws.all { it >= 0 })
            return JSONObject().put("count", totals.size).put("droppedCallbacks", drops)
                .put("totalDuration", summary(totals)).put("drawDuration", summary(draws))
        }
    }

    private fun fixedImages(source: File): List<SceneImage> = List(200) { index ->
        val crop = if (index % 3 == 0) CropRect(0.125f, 0.0625f, 0.625f, 0.8125f) else null
        SceneImage(id = "render-$index", name = "render-$index.png", mimeType = "image/png",
            intrinsicWidth = 240, intrinsicHeight = 160, sourcePath = source.absolutePath, sourceLength = source.length(),
            displaySize = if (crop == null) Size2D(240f, 160f) else Size2D(150f, 150f),
            center = Offset((index % 20) * 320f - 3040.5f, (index / 20) * 240f - 1080.25f),
            rotationDegrees = floatArrayOf(0f, 33f, -17f, 90f, 181f)[index % 5],
            scale = floatArrayOf(0.75f, 1f, 1.25f)[index % 3], flipY = index % 4 == 2,
            cropRect = crop, zIndex = index)
    }

    private fun memory(phase: String, completedPairs: Int): JSONObject {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        assertTrue("Positive rendering PSS", info.totalPss > 0)
        assertTrue("Valid rendering heap PSS", info.dalvikPss >= 0 && info.nativePss >= 0)
        return JSONObject().put("atNs", SystemClock.elapsedRealtimeNanos()).put("phase", phase)
            .put("completedPairs", completedPairs).put("dalvikPss", info.dalvikPss)
            .put("nativePss", info.nativePss).put("totalPss", info.totalPss)
    }

    private fun peakMemory(samples: List<JSONObject>): JSONObject = JSONObject().apply {
        assertTrue("Nonempty rendering memory samples", samples.isNotEmpty())
        put("sampleCount", samples.size)
        for (name in listOf("dalvikPss", "nativePss", "totalPss")) {
            put(name, samples.maxOf { it.getLong(name) })
        }
    }

    private fun gates(modes: JSONObject): JSONObject {
        val kotlin = modes.getJSONObject(CoreMode.KOTLIN.name)
        val rust = modes.getJSONObject(CoreMode.RUST.name)
        val baseline = kotlin.getJSONObject("interactionToFrameCommit").getLong("p95Ns")
        val candidate = rust.getJSONObject("interactionToFrameCommit").getLong("p95Ns")
        val latencyReduction = 1.0 - candidate.toDouble() / baseline
        val kotlinPss = kotlin.getJSONObject("peakPssKiB").getLong("totalPss")
        val rustPss = rust.getJSONObject("peakPssKiB").getLong("totalPss")
        val pssReduction = 1.0 - rustPss.toDouble() / kotlinPss
        return JSONObject()
            .put("firstVisibleOrInteractionP95Reduction15Percent", JSONObject().put("requiredReduction", 0.15)
                .put("measuredMetric", "interactionToFrameCommit.p95Ns").put("measuredReduction", latencyReduction)
                .put("passed", latencyReduction >= 0.15))
            .put("peakPssReduction20Percent", JSONObject().put("requiredReduction", 0.20)
                .put("measuredReduction", pssReduction).put("passed", pssReduction >= 0.20)
                .put("scope", "Observed sampled process PSS across sequential rendered modes"))
            .put("performanceGatesAffectTestPass", false)
    }

    private class RenderingApplication(context: Context, private val directory: File) : Application() {
        private val prefix = "core-rendering-${UUID.randomUUID()}-"
        private val preferenceNames = linkedSetOf<String>()
        init { attachBaseContext(context) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(directory, "files").apply { check(isDirectory || mkdirs()) }
        override fun getCacheDir(): File = File(directory, "cache").apply { check(isDirectory || mkdirs()) }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = prefix + name
            preferenceNames.add(isolatedName)
            return super.getSharedPreferences(isolatedName, mode)
        }
        fun clearPreferences() {
            preferenceNames.forEach { assertTrue("Temporary preference deletion", deleteSharedPreferences(it)) }
        }
    }

    private companion object {
        const val TAG = "PockRefCoreBenchmark"
        const val TOKEN = "com.pockref.app.core.RENDERING_BENCHMARK"
        const val WARMUPS = 8
        const val SAMPLES = 36
        const val SELECTED = 105
        const val TIMEOUT_SECONDS = 20L

        fun summary(values: List<Long>): JSONObject {
            assertTrue("Nonempty measured samples", values.isNotEmpty())
            val sorted = values.sorted()
            return JSONObject().put("count", values.size).put("p95Ns", sorted[ceil(values.size * 0.95).toInt() - 1])
                .put("minNs", sorted.first()).put("maxNs", sorted.last())
                .put("samplesNs", JSONArray(values))
        }
    }
}
