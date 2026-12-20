package com.pockref.app.core

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.BuildConfig
import com.pockref.app.data.ImageSourceReader
import com.pockref.app.data.ImageTilePlanner
import com.pockref.app.data.PurSceneCodec
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CropRect
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.app.ui.imageRotatedFootprint
import com.pockref.core.NativeRect
import com.pockref.core.NativeCoreException
import com.pockref.core.NativeTile
import com.pockref.core.RustSceneSession
import com.pockref.core.rotatedFootprint
import com.pockref.core.visibleTiles
import java.io.File
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs headlessly. All sources, codec outputs and runtime stores belong to one temporary tree. */
@RunWith(AndroidJUnit4::class)
class NativePerformanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val targetContext = instrumentation.targetContext
    private val assets = instrumentation.context.assets
    private val useModePreferences = InstrumentationRegistry.getArguments()
        .getString("coreBenchmarkUseModePreferences") == "true"
    private var modePreferencesRestored = true
    private val kotlinExtractedSources = linkedSetOf<File>()

    @Test
    fun fixedSceneBenchmarkAndInteroperability() {
        val directory = File.createTempFile("core-benchmark-", ".tmp", targetContext.cacheDir)
        check(directory.delete() && directory.mkdirs())
        val report = JSONObject()
            .put("schemaVersion", 1)
            .put("status", "running")
            .put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
                .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())))
            .put("clock", "SystemClock.elapsedRealtimeNanos")
            .put("durationUnit", "ns")
            .put("memoryUnit", "KiB")
            .put("gcTimeUnit", "ms")
            .put("percentile", "nearest rank ceil(0.95 * count)")
            .put("scope", "Core work only. First-visible and full-render frame timings are unmeasured.")
            .put("rendering", JSONObject()
                .put("firstVisible", JSONObject().put("status", "unmeasured"))
                .put("fullRender", JSONObject().put("status", "unmeasured"))
                .put("reason", "Requires an additional Compose rendering harness"))
            .put("modeSelection", if (useModePreferences) "Scoped pockref_core.internal_mode preference override"
                else "Explicit CoreRuntime overrideMode with temporary Application storage")
            .put("fileTimingScope", "Serialized codec calls. SHADOW completes Kotlin and Rust calls before returning. Validation is outside timing.")
            .put("gestureTimingScope", "CoreRuntime includes beginGesture, eight Kotlin projections and afterAction calls, then endGesture. Undo/redo includes moveHistory with prepared Kotlin snapshots.")
            .put("nativeCommandTimingScope", "Direct applyGestureBatch and undo/redo command calls. Command construction, snapshot hydration and semantic validation are outside timing.")
            .put("memoryScope", "Same-process PSS snapshots, sequential modes, no forced GC. Peaks include live scene/history and codec resources.")
            .put("modeOrder", JSONArray(CoreMode.entries.map { it.name }))
            .put("modes", JSONObject())
        try {
            val fixture = fixture("benchmark-scene.json")
            val warmups = fixture.getInt("warmups")
            val samples = fixture.getInt("samples")
            assertTrue("Repeated warmups required", warmups >= 2)
            assertTrue("At least 30 samples required", samples >= 30)
            report.put("fixture", fixture).put("warmups", warmups).put("samples", samples)
            val source = File(directory, "image-1.png")
            assets.open(fixture.getString("asset")).use { input ->
                source.outputStream().use { output -> input.copyTo(output) }
            }
            val scene = fixedScene(fixture, source)
            validateSharedFixtures(directory, source)
            val kotlinResaves = validateNativeV2Interoperability(directory, scene)
            report.put("interoperability", JSONObject().put("passed", true)
                .put("nativeV2SaveCycles", 3).put("kotlinResaveCycles", 3)
                .put("kotlinResaveReads", kotlinResaves)
                .put("sharedFixtures", JSONArray(listOf("empty.json", "locking.json", "unknown-metadata.json")))
                .put("worldTolerance", WORLD_TOLERANCE).put("geometrySqlStorageClass", "text"))
            for (mode in CoreMode.entries) {
                val modeDirectory = File(directory, mode.name).apply { check(mkdirs()) }
                val modeReport = JSONObject()
                report.getJSONObject("modes").put(mode.name, modeReport)
                benchmarkRuntime(mode, modeDirectory, scene, fixture, warmups, samples, modeReport)
                benchmarkCodec(mode, modeDirectory, scene, "custom", warmups, samples, modeReport)
                benchmarkCodec(mode, modeDirectory, scene, "pureRefV2", warmups, samples, modeReport)
                Log.i(TAG, "${mode.name} completed with $samples samples per workload")
            }
            val nativeCommands = JSONObject()
            report.put("nativeCommands", nativeCommands)
            benchmarkNativeGestures(directory, scene, fixture, warmups, samples, nativeCommands)
            report.put("gates", gates(report.getJSONObject("modes")))
                .put("semanticRegressions", 0).put("metricsValid", true).put("status", "passed")
        } catch (error: Throwable) {
            report.put("status", "failed").put("metricsValid", false)
                .put("failure", Log.getStackTraceString(error))
            throw error
        } finally {
            report.put("modePreferencesRestored", modePreferencesRestored)
            // Parser-published image blobs retain their backing after codec.release().
            val extractedSourcesRemoved = kotlinExtractedSources.map { !it.exists() || it.delete() }.all { it }
            val temporaryFilesRemoved = directory.deleteRecursively() && extractedSourcesRemoved
            report.put("temporaryFilesRemoved", temporaryFilesRemoved)
            if (!temporaryFilesRemoved && report.getString("status") == "passed") {
                report.put("status", "failed").put("failure", "Unable to remove benchmark temporary files")
            }
            val destination = File(targetContext.cacheDir, "core-benchmark.json")
            val pending = File.createTempFile("core-benchmark-result-", ".json", targetContext.cacheDir)
            try {
                pending.writeText(report.toString(2))
                Os.rename(pending.absolutePath, destination.absolutePath)
            } finally {
                pending.delete()
            }
            Log.i(TAG, "Result ${report.getString("status")} ${destination.absolutePath}")
            assertTrue("Benchmark temporary files cleanup failed", temporaryFilesRemoved)
        }
    }

    private fun benchmarkRuntime(
        mode: CoreMode,
        directory: File,
        seed: PockRefScene,
        fixture: JSONObject,
        warmups: Int,
        samples: Int,
        output: JSONObject,
    ) {
        val diagnostics = mutableListOf<String>()
        val application = TemporaryApplication(targetContext, directory)
        withRuntime(application, mode, { message, error ->
            synchronized(diagnostics) { diagnostics.add("$message ${error?.message.orEmpty()}") }
        }) { runtime ->
            val scene = seed.copy(images = seed.images.map(runtime::compactImage))
            assertTrue(scene.images.all { it.imageBytes.isEmpty() && it.sourcePath != null })
            // Initialize native sessions and source mappings before the repeated warmups.
            runtime.afterAction(scene, scene, gestureActive = false)
            var current = scene
            var expected = scene
            measure(output, "edits", warmups, samples, operation = { step ->
                // Include the Kotlin projection in every mode, matching the coordinator entry path.
                expected = edit(current, step)
                runtime.afterAction(current, expected, gestureActive = false)
            }, verify = { actual ->
                assertWorlds(expected, actual, checkBytes = false)
                current = actual
                synchronized(diagnostics) { assertTrue(diagnostics.joinToString("\n"), diagnostics.isEmpty()) }
            })
            benchmarkRuntimeGestures(mode, runtime, scene, fixture, warmups, samples, output)
            val mapper = SceneJsonMapper(CoreSourceStore(File(directory, "mapper")), ::resolveBytes)
            val cases = tileCases(scene, fixture).map { (image, viewport) ->
                TileCase(image, viewport, mapper.imageToJson(image), kotlinTiles(image, viewport))
            }
            output.put("tileCases", cases.size)
            measure(output, "tilePlan", warmups, samples, operation = {
                cases.map { case ->
                    runtime.visibleTiles(case.image, case.viewport) { kotlinTiles(case.image, case.viewport) }
                }
            }, verify = { plans ->
                cases.zip(plans).forEach { (case, plan) ->
                    assertEquals("Tile plan ${case.image.id}", case.expected, plan)
                    assertEquals(case.expected, visibleTiles(case.json, case.viewport.nativeRect()))
                }
            })
            measure(output, "rotatedFootprint", warmups, samples, operation = {
                scene.images.map { image ->
                    runtime.rotatedFootprint(image.displaySize.width * image.scale,
                        image.displaySize.height * image.scale, image.rotationDegrees) {
                        imageRotatedFootprint(image).let { Size2D(it.width, it.height) }
                    }
                }
            }, verify = { footprints ->
                scene.images.zip(footprints).forEach { (image, footprint) ->
                    val kotlin = imageRotatedFootprint(image)
                    val native = rotatedFootprint(image.displaySize.width * image.scale,
                        image.displaySize.height * image.scale, image.rotationDegrees)
                    assertEquals(kotlin.width, footprint.width, 0.001f)
                    assertEquals(kotlin.height, footprint.height, 0.001f)
                    assertEquals(kotlin.width, native.width, 0.001f)
                    assertEquals(kotlin.height, native.height, 0.001f)
                }
            })
            synchronized(diagnostics) { assertTrue(diagnostics.joinToString("\n"), diagnostics.isEmpty()) }
            output.put("runtimeDiagnostics", JSONArray(diagnostics))
        }
    }

    private fun benchmarkRuntimeGestures(
        mode: CoreMode,
        runtime: CoreRuntime,
        scene: PockRefScene,
        fixture: JSONObject,
        warmups: Int,
        samples: Int,
        output: JSONObject,
    ) {
        runtime.reset(scene)
        val input = gestureInput(scene, fixture)
        val expected = gestureResult(scene, input)
        output.put("gestureConfiguration", JSONObject().put("increments", input.commands.size)
            .put("selectedImages", input.ids.size).put("sceneImages", scene.images.size)
            .put("maxUndoEntries", 1))

        fun applyGesture(): PockRefScene {
            var current = scene
            runtime.beginGesture(current)
            repeat(input.commands.size) {
                val projected = translate(current, input)
                current = runtime.afterAction(current, projected, gestureActive = true)
            }
            runtime.endGesture()
            return current
        }

        fun assertHistory(undo: Boolean, redo: Boolean) {
            if (mode != CoreMode.KOTLIN) {
                assertEquals("${mode.name} canUndo", undo, runtime.canUndo)
                assertEquals("${mode.name} canRedo", redo, runtime.canRedo)
            }
        }

        fun restore(current: PockRefScene) {
            assertWorlds(scene, runtime.moveHistory(current, scene, redo = false), checkBytes = false)
            assertHistory(undo = false, redo = true)
        }

        measure(output, "gestureBatch", warmups, samples, operation = {
            applyGesture()
        }, verify = { actual ->
            assertWorlds(expected, actual, checkBytes = false)
            assertHistory(undo = true, redo = false)
            restore(actual)
        })
        var changed = expected
        measure(output, "gestureUndo", warmups, samples, prepare = {
            changed = applyGesture()
            assertHistory(undo = true, redo = false)
        }, operation = {
            runtime.moveHistory(changed, scene, redo = false)
        }, verify = { actual ->
            assertWorlds(scene, actual, checkBytes = false)
            assertHistory(undo = false, redo = true)
        })
        measure(output, "gestureRedo", warmups, samples, prepare = {
            changed = applyGesture()
            restore(changed)
        }, operation = {
            runtime.moveHistory(scene, expected, redo = true)
        }, verify = { actual ->
            assertWorlds(expected, actual, checkBytes = false)
            assertHistory(undo = true, redo = false)
            restore(actual)
        })
    }

    private fun benchmarkNativeGestures(
        directory: File,
        scene: PockRefScene,
        fixture: JSONObject,
        warmups: Int,
        samples: Int,
        output: JSONObject,
    ) {
        val mapper = SceneJsonMapper(CoreSourceStore(File(directory, "native-command-sources")), ::resolveBytes)
        val input = gestureInput(scene, fixture)
        val expected = gestureResult(scene, input)
        val undo = """{"type":"undo"}"""
        val redo = """{"type":"redo"}"""
        output.put("configuration", JSONObject().put("increments", input.commands.size)
            .put("selectedImages", input.ids.size).put("sceneImages", scene.images.size)
            .put("maxUndoEntries", 1))
        withSession(mapper.toJson(scene)) { session ->
            fun assertSnapshot(expectedScene: PockRefScene, canUndo: Boolean, canRedo: Boolean) {
                val snapshot = session.snapshot()
                assertWorlds(expectedScene, mapper.fromJson(snapshot.sceneJson), checkBytes = false)
                assertEquals(canUndo, snapshot.canUndo)
                assertEquals(canRedo, snapshot.canRedo)
            }

            fun restore() {
                val patch = session.apply(undo)
                assertWorlds(scene, mapper.applyPatch(expected, patch), checkBytes = false)
                assertSnapshot(scene, canUndo = false, canRedo = true)
            }

            var previousRevision = session.snapshot().revision
            measure(output, "gestureBatch", warmups, samples, prepare = {
                previousRevision = session.snapshot().revision
            }, operation = {
                session.applyGestureBatch(input.commands)
            }, verify = { patch ->
                assertEquals(previousRevision + 1uL, patch.revision)
                assertEquals(previousRevision, patch.previousRevision)
                assertWorlds(expected, mapper.applyPatch(scene, patch), checkBytes = false)
                assertSnapshot(expected, canUndo = true, canRedo = false)
                restore()
            })
            measure(output, "gestureUndo", warmups, samples, prepare = {
                session.applyGestureBatch(input.commands)
                assertSnapshot(expected, canUndo = true, canRedo = false)
            }, operation = {
                session.apply(undo)
            }, verify = { patch ->
                assertWorlds(scene, mapper.applyPatch(expected, patch), checkBytes = false)
                assertSnapshot(scene, canUndo = false, canRedo = true)
            })
            measure(output, "gestureRedo", warmups, samples, prepare = {
                session.applyGestureBatch(input.commands)
                restore()
            }, operation = {
                session.apply(redo)
            }, verify = { patch ->
                assertWorlds(expected, mapper.applyPatch(scene, patch), checkBytes = false)
                assertSnapshot(expected, canUndo = true, canRedo = false)
                restore()
            })
        }
    }

    private fun benchmarkCodec(
        mode: CoreMode,
        directory: File,
        scene: PockRefScene,
        format: String,
        warmups: Int,
        samples: Int,
        output: JSONObject,
    ) {
        val work = File(directory, format).apply { check(mkdirs()) }
        val mapper = SceneJsonMapper(CoreSourceStore(File(work, "sources")), ::resolveBytes)
        val saveDurations = mutableListOf<Long>()
        val openDurations = mutableListOf<Long>()
        val saveMemory = JSONArray()
        val openMemory = JSONArray()
        val baseline = memory()
        var afterWarmups = baseline
        val writer = if (mode == CoreMode.KOTLIN) null else RustSceneSession(mapper.toJson(scene))
        try {
            repeat(warmups + samples) { step ->
                val sample = File(work, "sample-$step").apply { check(mkdirs()) }
                val kotlinFile = File(sample, "kotlin.pur")
                val nativeFile = File(sample, "rust.pur")
                val codec = codec(sample)
                var kotlinScene: PockRefScene? = null
                try {
                    val saveStart = SystemClock.elapsedRealtimeNanos()
                    if (mode != CoreMode.RUST) saveKotlin(codec, scene, kotlinFile, format, sample)
                    writer?.save(nativeFile.absolutePath, format)
                    val saveElapsed = SystemClock.elapsedRealtimeNanos() - saveStart
                    if (step >= warmups) saveMemory.put(memory())
                    var nativeScene: PockRefScene? = null
                    val openStart = SystemClock.elapsedRealtimeNanos()
                    if (mode != CoreMode.RUST) kotlinScene = codec.readFromFile(kotlinFile)
                    if (mode != CoreMode.KOTLIN) nativeScene = readNative(nativeFile, sample)
                    val openElapsed = SystemClock.elapsedRealtimeNanos() - openStart
                    if (step >= warmups) {
                        saveDurations.add(saveElapsed)
                        openDurations.add(openElapsed)
                        openMemory.put(memory())
                    }
                    kotlinScene?.let { assertWorlds(scene, it) }
                    nativeScene?.let { assertWorlds(scene, it) }
                    if (mode == CoreMode.SHADOW) assertWorlds(checkNotNull(kotlinScene), checkNotNull(nativeScene))
                    // A Rust writer must also be readable through the Android parser.
                    if (mode == CoreMode.RUST) {
                        val loaded = codec.readFromFile(nativeFile)
                        retainKotlinSources(loaded)
                        assertWorlds(scene, loaded)
                    }
                } finally {
                    // Kotlin parser sources and Rust extractions stay alive through every comparison.
                    kotlinScene?.let(::retainKotlinSources)
                    codec.release()
                    check(sample.deleteRecursively())
                }
                if (step == warmups - 1) afterWarmups = memory()
            }
        } finally {
            if (writer != null) {
                try { writer.closeSession() } finally { writer.close() }
            }
        }
        output.put("${format}Save", metric(saveDurations, baseline, afterWarmups, saveMemory))
            .put("${format}Open", metric(openDurations, baseline, afterWarmups, openMemory))
        for (name in listOf("${format}Save", "${format}Open")) {
            val result = output.getJSONObject(name)
            Log.i(TAG, "${mode.name} $name n=${result.getInt("count")} p95Ns=${result.getLong("p95Ns")} " +
                "peakPssKiB=${result.getJSONObject("peakPssKiB")}")
        }
    }

    private fun <T> measure(
        output: JSONObject,
        name: String,
        warmups: Int,
        samples: Int,
        prepare: (Int) -> Unit = {},
        operation: (Int) -> T,
        verify: (T) -> Unit,
    ) {
        val durations = mutableListOf<Long>()
        val snapshots = JSONArray()
        val baseline = memory()
        var afterWarmups = baseline
        repeat(warmups + samples) { step ->
            prepare(step)
            val start = SystemClock.elapsedRealtimeNanos()
            val value = operation(step)
            val elapsed = SystemClock.elapsedRealtimeNanos() - start
            if (step >= warmups) {
                durations.add(elapsed)
                snapshots.put(memory())
            }
            verify(value)
            if (step == warmups - 1) afterWarmups = memory()
        }
        val result = metric(durations, baseline, afterWarmups, snapshots)
        output.put(name, result)
        Log.i(TAG, "$name n=${durations.size} p95Ns=${result.getLong("p95Ns")} " +
            "peakPssKiB=${result.getJSONObject("peakPssKiB")}")
    }

    private fun metric(
        durations: List<Long>,
        baseline: JSONObject,
        afterWarmups: JSONObject,
        snapshots: JSONArray,
    ): JSONObject {
        assertTrue(durations.size >= 30)
        assertEquals(durations.size, snapshots.length())
        assertTrue("Nonpositive duration", durations.all { it > 0L })
        val sorted = durations.sorted()
        val peak = JSONObject()
        for (key in listOf("dalvikPss", "nativePss", "totalPss")) {
            peak.put(key, (0 until snapshots.length()).maxOf { snapshots.getJSONObject(it).getLong(key) })
        }
        return JSONObject().put("count", durations.size).put("samplesNs", JSONArray(durations))
            .put("minNs", sorted.first()).put("medianNs", sorted[(sorted.size - 1) / 2])
            .put("p95Ns", sorted[ceil(sorted.size * 0.95).toInt() - 1]).put("maxNs", sorted.last())
            .put("meanNs", durations.average()).put("memoryBefore", baseline)
            .put("memoryAfterWarmups", afterWarmups).put("memorySamples", snapshots).put("peakPssKiB", peak)
            .put("gcDelta", gcDelta(afterWarmups, snapshots.getJSONObject(snapshots.length() - 1)))
    }

    private fun memory(): JSONObject {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        assertTrue(info.dalvikPss >= 0 && info.nativePss >= 0 && info.totalPss > 0)
        val stats = Debug.getRuntimeStats()
        val gc = JSONObject()
        stats.filterKeys { it.startsWith("art.gc.") }.forEach { (key, value) -> gc.put(key, value) }
        assertTrue("ART GC statistics unavailable", gc.length() > 0)
        return JSONObject().put("elapsedRealtimeNs", SystemClock.elapsedRealtimeNanos())
            .put("dalvikPss", info.dalvikPss).put("nativePss", info.nativePss).put("totalPss", info.totalPss)
            .put("gcRuntimeStats", gc)
    }

    private fun gcDelta(before: JSONObject, after: JSONObject): JSONObject {
        val first = before.getJSONObject("gcRuntimeStats")
        val last = after.getJSONObject("gcRuntimeStats")
        val result = JSONObject()
        for (key in listOf("art.gc.gc-count", "art.gc.gc-time", "art.gc.blocking-gc-count", "art.gc.blocking-gc-time")) {
            val a = first.optString(key).toLongOrNull()
            val b = last.optString(key).toLongOrNull()
            if (a != null && b != null) {
                assertTrue("GC counter decreased $key", b >= a)
                result.put(key, b - a)
            } else result.put(key, JSONObject.NULL)
        }
        return result
    }

    private fun gates(modes: JSONObject): JSONObject {
        val kotlin = modes.getJSONObject(CoreMode.KOTLIN.name)
        val rust = modes.getJSONObject(CoreMode.RUST.name)
        val workloads = JSONObject()
        for (name in WORKLOADS) {
            val baseline = kotlin.getJSONObject(name).getLong("p95Ns").toDouble()
            val candidate = rust.getJSONObject(name).getLong("p95Ns").toDouble()
            val improvement = 1.0 - candidate / baseline
            workloads.put(name, JSONObject().put("measuredReduction", improvement)
                .put("kotlinP95Ns", baseline).put("rustP95Ns", candidate))
        }
        val kotlinPss = WORKLOADS.maxOf { kotlin.getJSONObject(it).getJSONObject("peakPssKiB").getLong("totalPss") }
        val rustPss = WORKLOADS.maxOf { rust.getJSONObject(it).getJSONObject("peakPssKiB").getLong("totalPss") }
        val reduction = 1.0 - rustPss.toDouble() / kotlinPss
        return JSONObject().put("workloadP95Comparisons", workloads)
            .put("workloadComparisonsInformational", true)
            .put("firstVisibleOrInteractionP95Reduction15Percent", JSONObject()
                .put("requiredReduction", 0.15).put("status", "unmeasured")
                .put("passed", JSONObject.NULL)
                .put("reason", "Requires actual first-visible or interaction rendering measurements"))
            .put("peakPssReduction20Percent", JSONObject().put("requiredReduction", 0.20)
                .put("measuredReduction", reduction).put("kotlinPeakTotalPssKiB", kotlinPss)
                .put("rustPeakTotalPssKiB", rustPss).put("passed", reduction >= 0.20)
                .put("scope", "Observed core-workload sequential same-process peak PSS. Rendered-scene peak and device-level causal attribution remain unmeasured."))
            .put("semanticZeroRegressions", true).put("performanceGatesAffectTestPass", false)
    }

    private fun fixedScene(fixture: JSONObject, source: File): PockRefScene {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, options)?.recycle()
        assertEquals(fixture.getInt("intrinsicWidth"), options.outWidth)
        assertEquals(fixture.getInt("intrinsicHeight"), options.outHeight)
        val columns = fixture.getInt("columns")
        val images = List(fixture.getInt("imageCount")) { index ->
            val crop = if (index % 3 == 0) CropRect(0.125f, 0.0625f, 0.625f, 0.8125f) else null
            SceneImage(id = "benchmark-$index", name = "benchmark-${index.toString().padStart(3, '0')}.png",
                mimeType = "image/png", intrinsicWidth = options.outWidth, intrinsicHeight = options.outHeight,
                center = Offset((index % columns) * 320f - 3040.5f, (index / columns) * 240f - 1080.25f),
                displaySize = if (crop == null) Size2D(240f, 160f) else Size2D(150f, 150f),
                rotationDegrees = floatArrayOf(0f, 33f, -17f, 90f, 181f)[index % 5],
                scale = floatArrayOf(0.75f, 1f, 1.25f)[index % 3], flipX = index % 4 == 1,
                flipY = index % 4 == 2, locked = index % 17 == 0, cropRect = crop, zIndex = index,
                showsOriginalResolution = index % 7 == 0, sourcePath = source.absolutePath,
                sourceLength = source.length())
        }
        assertEquals(200, images.size)
        return PockRefScene(name = fixture.getString("name"), backgroundColor = Color(0xFF202830),
            backgroundColorIsPersisted = true, images = images, defaultSpacing = Size2D(12.5f, 8.25f))
    }

    private fun edit(scene: PockRefScene, step: Int): PockRefScene = scene.copy(
        images = scene.images.mapIndexed { index, image ->
            if (image.locked || (index + step) % 5 != 0) image else image.copy(
                center = image.center + Offset(if (step % 2 == 0) 1.25f else -1.25f, -0.75f),
                rotationDegrees = image.rotationDegrees + if (step % 2 == 0) 0.5f else -0.5f,
            )
        },
    )

    private fun gestureInput(scene: PockRefScene, fixture: JSONObject): GestureInput {
        val count = fixture.getInt("gestureSamples")
        val stride = fixture.getInt("gestureImageStride")
        assertTrue("Bounded gesture increment count", count in 2..16)
        assertTrue("Positive gesture image stride", stride > 0)
        val ids = scene.images.filterIndexed { index, _ -> index % stride == 0 }.map { it.id }.toSet()
        val dx = fixture.getDouble("gestureDx").toFloat()
        val dy = fixture.getDouble("gestureDy").toFloat()
        assertTrue("Gesture must move images", dx.isFinite() && dy.isFinite() && (dx != 0f || dy != 0f))
        assertTrue(scene.images.any { it.id in ids && !it.locked })
        val command = JSONObject().put("type", "transform").put("ids", JSONArray(ids.toList()))
            .put("dx", dx).put("dy", dy).toString()
        return GestureInput(ids, dx, dy, List(count) { command })
    }

    private fun translate(scene: PockRefScene, input: GestureInput): PockRefScene = scene.copy(
        images = scene.images.map { image ->
            if (image.id !in input.ids || image.locked) image
            else image.copy(center = image.center + Offset(input.dx, input.dy))
        },
    )

    private fun gestureResult(scene: PockRefScene, input: GestureInput): PockRefScene {
        var result = scene
        repeat(input.commands.size) { result = translate(result, input) }
        return result
    }

    private fun tileCases(scene: PockRefScene, fixture: JSONObject): List<Pair<SceneImage, Rect>> {
        val geometry = fixture.getJSONObject("tileGeometry")
        val large = scene.images.first().copy(id = "geometry-large", intrinsicWidth = geometry.getInt("intrinsicWidth"),
            intrinsicHeight = geometry.getInt("intrinsicHeight"), center = Offset(-120.5f, 80.25f),
            displaySize = Size2D(geometry.getDouble("displayWidth").toFloat(), geometry.getDouble("displayHeight").toFloat()),
            scale = 1f, flipX = false, flipY = false, locked = false)
        val all = Rect(-10000f, -10000f, 10000f, 10000f)
        val middle = Rect(-260.5f, -29.75f, 19.5f, 190.25f)
        return scene.images.map { it to all } + listOf(
            large.copy(rotationDegrees = 0f, cropRect = null) to middle,
            large.copy(rotationDegrees = 33f) to middle,
            large.copy(rotationDegrees = -17f) to middle,
            large.copy(rotationDegrees = 90f, flipX = true, cropRect = null) to all,
            large.copy(rotationDegrees = 181f, flipY = true, cropRect = null) to all,
            large.copy(rotationDegrees = 0f) to Rect(20000f, 20000f, 21000f, 21000f),
        )
    }

    private fun kotlinTiles(image: SceneImage, viewport: Rect): List<NativeTile> =
        ImageTilePlanner.visibleTiles(image, viewport).map {
            NativeTile(it.key.imageId, it.key.column.toUInt(), it.key.row.toUInt(), it.sourceLeft.toUInt(),
                it.sourceTop.toUInt(), it.sourceWidth.toUInt(), it.sourceHeight.toUInt())
        }

    private fun validateNativeV2Interoperability(directory: File, seed: PockRefScene): JSONArray {
        val work = File(directory, "interop").apply { check(mkdirs()) }
        val resaveReads = JSONArray()
        val images = seed.images.take(4).mapIndexed { index, image ->
            image.copy(cropRect = CropRect(0.125f, 0.0625f, 0.625f, 0.8125f),
                displaySize = Size2D(150f + index * 12.5f, 120f + index * 8f),
                rotationDegrees = floatArrayOf(-19f, 33f, 57f, 90f)[index],
                flipX = index and 1 != 0, flipY = index and 2 != 0)
        }
        val original = seed.copy(images = images,
            groups = listOf(SceneGroup(id = "interop-group", name = "Interop group",
                imageIds = images.take(2).map { it.id }, movesAsUnit = false, positionLocked = true)),
            markupTexts = listOf(CanvasMarkupText(id = "interop-note", text = "Native V2 互通",
                position = Offset(-125.5f, 321.25f), fontSize = 24f)),
            markupStrokes = listOf(CanvasMarkupStroke(id = "interop-stroke",
                points = listOf(Offset(-180.25f, 250.5f), Offset(140.75f, 250.5f)))))
        val mapper = SceneJsonMapper(CoreSourceStore(File(work, "sources")), ::resolveBytes)
        var current = original
        repeat(3) { cycle ->
            val nativeFile = File(work, "native-$cycle.pur")
            try {
                withSession(mapper.toJson(current)) { it.save(nativeFile.absolutePath, "pureRefV2") }
                assertGeometryIsText(nativeFile, work)
                val kotlin = codec(work)
                try {
                    val loaded = kotlin.readFromFile(nativeFile)
                    retainKotlinSources(loaded)
                    assertWorlds(original, loaded, context = "V2 cycle ${cycle + 1} native save to Kotlin open")
                    val native = readNative(nativeFile, work)
                    assertWorlds(original, native, context = "V2 cycle ${cycle + 1} native save to native open")
                    assertWorlds(loaded, native, context = "V2 cycle ${cycle + 1} Kotlin and native open")
                    val kotlinFile = File(work, "kotlin-$cycle.pur")
                    saveKotlin(kotlin, loaded, kotlinFile, "pureRefV2", work)
                    assertGeometryIsText(kotlinFile, work)
                    val kotlinResaved = kotlin.readFromFile(kotlinFile)
                    retainKotlinSources(kotlinResaved)
                    assertWorlds(original, kotlinResaved, context = "V2 cycle ${cycle + 1} Kotlin resave to Kotlin open")
                    current = readKotlinResave(kotlinFile, kotlinResaved, work, cycle, resaveReads)
                    assertWorlds(original, current, context = "V2 cycle ${cycle + 1} Kotlin resave through RUST readScene")
                } finally {
                    kotlin.release()
                }
            } catch (error: AssertionError) {
                throw AssertionError("V2 interoperability save cycle ${cycle + 1}", error)
            }
        }
        return resaveReads
    }

    private fun readKotlinResave(
        file: File,
        kotlinScene: PockRefScene,
        directory: File,
        cycle: Int,
        output: JSONArray,
    ): PockRefScene {
        val label = "V2 cycle ${cycle + 1} Kotlin resave"
        try {
            return readNative(file, directory).also {
                output.put(JSONObject().put("cycle", cycle + 1).put("directNative", "supported")
                    .put("fallbackUsed", false))
            }
        } catch (error: NativeCoreException.Failure) {
            assertEquals("$label native error code", 415u, error.code)
            assertEquals("$label native unsupported reason",
                "unsupported: native annotation lacks an unchanged shared representation", error.detail)
            val diagnostics = mutableListOf<Pair<String, Throwable?>>()
            val application = TemporaryApplication(targetContext, File(directory, "fallback-$cycle"))
            CoreRuntime(application, ::resolveBytes, overrideMode = CoreMode.RUST,
                onDiagnostic = { message, cause -> diagnostics.add(message to cause) }).use { runtime ->
                val loaded = runtime.readScene(file.absolutePath, kotlinScene)
                assertEquals("$label fallback diagnostic count", 1, diagnostics.size)
                assertEquals("$label fallback diagnostic", "RUST native read failed, using Kotlin scene",
                    diagnostics.single().first)
                val cause = diagnostics.single().second
                assertTrue("$label fallback cause", cause is NativeCoreException.Failure)
                cause as NativeCoreException.Failure
                assertEquals("$label fallback code", error.code, cause.code)
                assertEquals("$label fallback detail", error.detail, cause.detail)
                assertWorlds(kotlinScene, loaded, context = "$label explicit production fallback")
                output.put(JSONObject().put("cycle", cycle + 1).put("directNative", "unsupported")
                    .put("code", error.code.toLong()).put("detail", error.detail)
                    .put("fallbackUsed", true).put("fallbackSemanticMatch", true))
                return loaded
            }
        }
    }

    private fun validateSharedFixtures(directory: File, source: File) {
        val work = File(directory, "shared-fixtures").apply { check(mkdirs()) }
        val empty = fixture("empty.json")
        withSession(empty.toString()) { assertEquals(0, JSONObject(it.snapshot().sceneJson).getJSONArray("images").length()) }
        val locking = reboundFixture("locking.json", source)
        withSession(locking.toString()) { session ->
            for (id in listOf("locked-image", "group-member")) {
                session.apply(JSONObject().put("type", "transform").put("ids", JSONArray(listOf(id)))
                    .put("dx", 2.5).put("dy", -1.25).toString())
                val actual = JSONObject(session.snapshot().sceneJson).getJSONArray("images")
                assertJson(locking.getJSONArray("images"), actual)
            }
            session.apply("""{"type":"transform","ids":["free-image"],"dx":2.5,"dy":-1.25}""")
            val moved = JSONObject(session.snapshot().sceneJson).getJSONArray("images").getJSONObject(2).getJSONObject("center")
            assertEquals(303.0, moved.getDouble("x"), 0.0)
            assertEquals(99.0, moved.getDouble("y"), 0.0)
        }
        val unknown = reboundFixture("unknown-metadata.json", source)
        val mapper = SceneJsonMapper(CoreSourceStore(File(work, "sources")), ::resolveBytes)
        val remapped = JSONObject(mapper.toJson(mapper.fromJson(unknown.toString())))
        assertUnknown(unknown, remapped)
        for (format in listOf("custom", "pureRefV2")) {
            var document = unknown.toString()
            repeat(3) { cycle ->
                val file = File(work, "$format-$cycle.pur")
                withSession(document) { session ->
                    session.apply("""{"type":"transform","ids":["extended-image"],"dx":0.25}""")
                    session.save(file.absolutePath, format)
                }
                // Keep extracted sources until every later save and comparison is finished.
                document = withSession("{}") { it.openSceneIn(file.absolutePath, work.absolutePath).sceneJson }
                assertUnknown(unknown, JSONObject(document))
            }
        }
    }

    private fun assertUnknown(expected: JSONObject, actual: JSONObject) {
        assertJson(expected.getJSONObject("futureScene"), actual.getJSONObject("futureScene"))
        val a = expected.getJSONArray("images").getJSONObject(0)
        val b = actual.getJSONArray("images").getJSONObject(0)
        assertJson(a.getJSONObject("futureImage"), b.getJSONObject("futureImage"))
        assertEquals(a.getJSONObject("center").getString("futurePoint"), b.getJSONObject("center").getString("futurePoint"))
        assertJson(expected.getJSONArray("groups").getJSONObject(0).getJSONObject("futureGroup"),
            actual.getJSONArray("groups").getJSONObject(0).getJSONObject("futureGroup"))
    }

    private fun assertWorlds(
        expected: PockRefScene,
        actual: PockRefScene,
        checkBytes: Boolean = true,
        context: String = "scene",
    ) {
        assertEquals("$context name", expected.name, actual.name)
        assertEquals("$context backgroundColor", expected.backgroundColor, actual.backgroundColor)
        assertEquals("$context backgroundColorIsPersisted", expected.backgroundColorIsPersisted, actual.backgroundColorIsPersisted)
        assertEquals("$context requiresGroupFlattening", expected.requiresGroupFlattening, actual.requiresGroupFlattening)
        assertEquals("$context defaultAlignment", expected.defaultAlignment, actual.defaultAlignment)
        assertEquals("$context defaultSpacing.width", expected.defaultSpacing.width, actual.defaultSpacing.width, 0.001f)
        assertEquals("$context defaultSpacing.height", expected.defaultSpacing.height, actual.defaultSpacing.height, 0.001f)
        assertEquals("$context image count", expected.images.size, actual.images.size)
        val a = expected.images.sortedBy { it.zIndex }
        val b = actual.images.sortedBy { it.zIndex }
        assertEquals("$context image order", a.map { it.name }, b.map { it.name })
        a.zip(b).forEach { (image, loaded) ->
            val label = "$context image ${image.name}"
            assertEquals("$label intrinsicWidth", image.intrinsicWidth, loaded.intrinsicWidth)
            assertEquals("$label intrinsicHeight", image.intrinsicHeight, loaded.intrinsicHeight)
            assertEquals("$label mimeType", image.mimeType, loaded.mimeType)
            assertEquals("$label locked", image.locked, loaded.locked)
            assertEquals("$label showsOriginalResolution", image.showsOriginalResolution, loaded.showsOriginalResolution)
            assertEquals("$label colorAdjust", image.colorAdjust, loaded.colorAdjust)
            assertEquals("$label posterizeLevels", image.posterizeLevels, loaded.posterizeLevels)
            val crop = image.cropRect ?: CropRect()
            val other = loaded.cropRect ?: CropRect()
            assertEquals("$label crop.left", crop.left, other.left, 0.00001f)
            assertEquals("$label crop.top", crop.top, other.top, 0.00001f)
            assertEquals("$label crop.right", crop.right, other.right, 0.00001f)
            assertEquals("$label crop.bottom", crop.bottom, other.bottom, 0.00001f)
            // Matrix decomposition can exchange mirror axes and add 180 degrees.
            for ((u, v) in listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0, 0.3 to 0.7)) {
                val p = worldPoint(image, u, v)
                val q = worldPoint(loaded, u, v)
                assertEquals("$label world($u, $v).x", p.first, q.first, WORLD_TOLERANCE)
                assertEquals("$label world($u, $v).y", p.second, q.second, WORLD_TOLERANCE)
            }
            if (checkBytes) assertArrayEquals("$label encoded bytes", resolveBytes(image), resolveBytes(loaded))
        }
        val expectedNames = expected.images.associate { it.id to it.name }
        val actualNames = actual.images.associate { it.id to it.name }
        val groups = expected.groups.sortedBy { it.name }
        val loadedGroups = actual.groups.sortedBy { it.name }
        assertEquals("$context group count", groups.size, loadedGroups.size)
        groups.zip(loadedGroups).forEach { (group, loaded) ->
            val label = "$context group ${group.name}"
            assertEquals("$label name", group.name, loaded.name)
            assertEquals("$label members", group.imageIds.map { expectedNames.getValue(it) }.sorted(),
                loaded.imageIds.map { actualNames.getValue(it) }.sorted())
            assertEquals("$label movesAsUnit", group.movesAsUnit, loaded.movesAsUnit)
            assertEquals("$label positionLocked", group.positionLocked, loaded.positionLocked)
            assertEquals("$label backgroundColor", group.backgroundColor, loaded.backgroundColor)
            assertEquals("$label backgroundOpacity", group.backgroundOpacity, loaded.backgroundOpacity, 0.001f)
        }
        assertEquals("$context markup texts", expected.markupTexts.map { it.text }, actual.markupTexts.map { it.text })
        expected.markupTexts.zip(actual.markupTexts).forEach { (text, loaded) ->
            val label = "$context text ${text.id}"
            assertEquals("$label position.x", text.position.x, loaded.position.x, 0.001f)
            assertEquals("$label position.y", text.position.y, loaded.position.y, 0.001f)
            assertEquals("$label fontSize", text.fontSize, loaded.fontSize, 0.001f)
            assertEquals("$label rotation", text.rotation, loaded.rotation, 0.001f)
            assertEquals("$label color", text.color, loaded.color)
            assertEquals("$label opacity", text.opacity, loaded.opacity, 0.001f)
            assertEquals("$label locked", text.locked, loaded.locked)
            assertEquals("$label layerId", text.layerId, loaded.layerId)
        }
        assertEquals("$context stroke count", expected.markupStrokes.size, actual.markupStrokes.size)
        expected.markupStrokes.zip(actual.markupStrokes).forEach { (stroke, loaded) ->
            val label = "$context stroke ${stroke.id}"
            assertEquals("$label points", stroke.points, loaded.points)
            assertEquals("$label lineWidth", stroke.lineWidth, loaded.lineWidth, 0.001f)
            assertEquals("$label color", stroke.color, loaded.color)
            assertEquals("$label opacity", stroke.opacity, loaded.opacity, 0.001f)
            assertEquals("$label rotation", stroke.rotation, loaded.rotation, 0.001f)
            assertEquals("$label locked", stroke.locked, loaded.locked)
            assertEquals("$label layerId", stroke.layerId, loaded.layerId)
        }
        assertEquals("$context markupLayers", expected.markupLayers, actual.markupLayers)
        assertEquals("$context activeMarkupLayerId", expected.activeMarkupLayerId, actual.activeMarkupLayerId)
        assertEquals("$context markupCompatibilityWarning", expected.markupCompatibilityWarning, actual.markupCompatibilityWarning)
    }

    private fun worldPoint(image: SceneImage, u: Double, v: Double): Pair<Double, Double> {
        val x = (u - 0.5) * image.displaySize.width * image.scale * if (image.flipX) -1 else 1
        val y = (v - 0.5) * image.displaySize.height * image.scale * if (image.flipY) -1 else 1
        val angle = Math.toRadians(image.rotationDegrees.toDouble())
        return (image.center.x + x * cos(angle) - y * sin(angle)) to
            (image.center.y + x * sin(angle) + y * cos(angle))
    }

    private fun assertGeometryIsText(file: File, directory: File) {
        val bytes = file.readBytes()
        val databaseSize = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getLong(14).toInt()
        val prefix = bytes.size - databaseSize
        val signature = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        val offset = (prefix..bytes.size - signature.size).first { position ->
            signature.indices.all { bytes[position + it] == signature[it] }
        }
        val database = File.createTempFile("geometry-", ".sqlite", directory)
        try {
            database.outputStream().use {
                it.write(bytes, offset, bytes.size - offset)
                it.write(bytes, prefix, offset - prefix)
            }
            SQLiteDatabase.openDatabase(database.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                for ((table, column) in listOf("items" to "transform", "items" to "sort_order",
                    "items_images" to "image_bounds", "items_images" to "image_transform",
                    "metadata" to "view_transform", "items_notes" to "fixed_size", "items_drawings" to "strokes")) {
                    db.rawQuery("SELECT typeof($column) FROM $table", null).use { cursor ->
                        assertTrue("Missing $table.$column", cursor.moveToFirst())
                        do { assertEquals("$table.$column", "text", cursor.getString(0)) } while (cursor.moveToNext())
                    }
                }
            }
        } finally {
            database.delete()
        }
    }

    private fun assertJson(expected: Any?, actual: Any?) {
        when {
            expected is JSONObject && actual is JSONObject -> {
                assertEquals(expected.keys().asSequence().toSet(), actual.keys().asSequence().toSet())
                expected.keys().forEach { key -> assertJson(expected.get(key), actual.get(key)) }
            }
            expected is JSONArray && actual is JSONArray -> {
                assertEquals(expected.length(), actual.length())
                repeat(expected.length()) { assertJson(expected.get(it), actual.get(it)) }
            }
            expected is Number && actual is Number ->
                assertEquals(0, BigDecimal(expected.toString()).compareTo(BigDecimal(actual.toString())))
            else -> assertEquals(expected, actual)
        }
    }

    private fun readNative(file: File, directory: File): PockRefScene = withSession("{}") { session ->
        val snapshot = session.openSceneIn(file.absolutePath, directory.absolutePath)
        SceneJsonMapper(CoreSourceStore(File(directory, "read-sources")), ::resolveBytes).fromJson(snapshot.sceneJson)
    }

    private fun saveKotlin(codec: PurSceneCodec, scene: PockRefScene, file: File, format: String, directory: File) {
        file.outputStream().use { output ->
            when (format) {
                "custom" -> codec.write(scene, output)
                "pureRefV2" -> codec.writePureRefCompatible(scene, output, directory)
                else -> error("Unsupported benchmark format $format")
            }
        }
    }

    private fun codec(directory: File) = PurSceneCodec().apply { initCacheDir(directory) }

    private fun fixture(name: String): JSONObject =
        assets.open(name).bufferedReader().use { JSONObject(it.readText()) }

    private fun reboundFixture(name: String, source: File): JSONObject = fixture(name).also { scene ->
        val images = scene.getJSONArray("images")
        repeat(images.length()) {
            images.getJSONObject(it).getJSONObject("source").put("path", source.absolutePath)
                .put("offset", 0).put("length", source.length())
        }
    }

    private fun resolveBytes(image: SceneImage): ByteArray =
        checkNotNull(ImageSourceReader.read(image)) { "Missing source ${image.id}" }

    private fun retainKotlinSources(scene: PockRefScene) {
        scene.images.mapNotNull { it.sourcePath }.map(::File)
            .filterTo(kotlinExtractedSources) { it.name.startsWith("pockref_source_") }
    }

    private fun withRuntime(
        application: Application,
        mode: CoreMode,
        onDiagnostic: (String, Throwable?) -> Unit,
        block: (CoreRuntime) -> Unit,
    ) {
        check(!useModePreferences || BuildConfig.DEBUG) { "Preference opt-in requires a debug build" }
        val preferences = if (useModePreferences) targetContext.getSharedPreferences("pockref_core", Context.MODE_PRIVATE) else null
        val hadValue = preferences?.contains("internal_mode") == true
        val original = preferences?.getString("internal_mode", null)
        try {
            if (preferences != null) {
                modePreferencesRestored = false
                assertTrue("Unable to set benchmark mode preference",
                    preferences.edit().putString("internal_mode", mode.name).commit())
            }
            CoreRuntime(application, ::resolveBytes, if (useModePreferences) null else mode, onDiagnostic).use { runtime ->
                assertEquals("Configured runtime mode", mode, runtime.mode)
                block(runtime)
            }
        } finally {
            if (preferences != null) {
                val restore = preferences.edit()
                if (hadValue) restore.putString("internal_mode", original) else restore.remove("internal_mode")
                assertTrue("Unable to restore benchmark mode preference", restore.commit())
                modePreferencesRestored = preferences.contains("internal_mode") == hadValue &&
                    preferences.getString("internal_mode", null) == original
                assertTrue("Benchmark mode preference restoration failed", modePreferencesRestored)
            }
        }
    }

    private fun <T> withSession(json: String, block: (RustSceneSession) -> T): T {
        val session = RustSceneSession(json)
        return try { block(session) } finally {
            try { session.closeSession() } finally { session.close() }
        }
    }

    private fun Rect.nativeRect() = NativeRect(left, top, right, bottom)

    private data class TileCase(val image: SceneImage, val viewport: Rect, val json: String, val expected: List<NativeTile>)

    private data class GestureInput(val ids: Set<String>, val dx: Float, val dy: Float, val commands: List<String>)

    /** Gives CoreRuntime its own source/cache paths while retaining the real Android services. */
    private class TemporaryApplication(context: Context, private val directory: File) : Application() {
        init { attachBaseContext(context) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(directory, "files").apply { check(isDirectory || mkdirs()) }
        override fun getCacheDir(): File = File(directory, "cache").apply { check(isDirectory || mkdirs()) }
    }

    private companion object {
        const val TAG = "PockRefCoreBenchmark"
        const val WORLD_TOLERANCE = 0.002
        val WORKLOADS = listOf("edits", "gestureBatch", "gestureUndo", "gestureRedo", "tilePlan",
            "rotatedFootprint", "customSave", "customOpen", "pureRefV2Save", "pureRefV2Open")
    }
}
