package com.pockref.app.core

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.data.ImageTileKey
import com.pockref.app.data.ImageTilePipeline
import com.pockref.app.data.ImageTilePlanner
import com.pockref.app.data.ImageTileRequest
import com.pockref.app.data.SceneImageDecoder
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Encoded-image measurements through production Android decoders and core cache policies. */
@RunWith(AndroidJUnit4::class)
class CoreImageDecodePerformanceTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun encodedLargeSourceTileLadderAndCancellation() = runBlocking {
        val directory = File(target.cacheDir, "core-image-decode-" + UUID.randomUUID())
        check(directory.mkdirs())
        val startedNs = now()
        val report = JSONObject()
            .put("schemaVersion", 1).put("status", "running")
            .put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
                .put("maxJavaHeapBytes", Runtime.getRuntime().maxMemory()))
            .put("clock", "SystemClock.elapsedRealtimeNanos").put("durationUnit", "ns")
            .put("sizeUnit", "bytes").put("percentile", "nearest rank ceil(0.95 * count)")
            .put("warmupsPerWorkload", WARMUPS).put("samplesPerWorkload", SAMPLES)
            .put("modeOrder", JSONArray(listOf("KOTLIN", "RUST")))
            .put("configuredBuildMode", CoreMode.configured().name)
            .put("processIsolated", false).put("performanceGatesEvaluated", false)
            .put("validationScope", "Decoded sizes, pixels, native diagnostics and owned-job cleanup")
            .put("firstDisplay", JSONObject().put("status", "unmeasured"))
            .put("scope", "Bitmap readiness at SceneImageDecoder return and pipeline callback delivery. Display presentation, GPU upload and drawing are unmeasured.")
            .put("cacheScope", "Fresh CoreTileCache generation for each tile batch. LOD thumbnail disk caching disabled so every ladder sample decodes the JPEG. OS file cache is warmed and shared by sequential modes.")
            .put("isolation", "Unique temporary Application files/cache. Explicit constructor modes. No preference reads or writes, Activity launch or user scene access.")
            .put("modes", JSONObject())
        try {
            withTimeout(TOTAL_TIMEOUT_MS) {
                val fixtureApplication = BenchmarkApplication(target, File(directory, "fixture"))
                val source = withContext(Dispatchers.IO) { createSource(fixtureApplication, report) }
                val image = SceneImage(
                    id = "decode-benchmark-source", name = source.name, mimeType = "image/jpeg",
                    intrinsicWidth = SOURCE_WIDTH, intrinsicHeight = SOURCE_HEIGHT,
                    center = Offset(SOURCE_WIDTH / 2f, SOURCE_HEIGHT / 2f),
                    displaySize = Size2D(SOURCE_WIDTH.toFloat(), SOURCE_HEIGHT.toFloat()),
                    sourcePath = source.absolutePath, sourceOffset = 0L, sourceLength = source.length(),
                )
                val requests = ImageTilePlanner.visibleTiles(image, Rect(1024f, 0f, 3072f, 2048f))
                assertEquals("Four bounded full-size viewport tiles", 4, requests.size)
                for (mode in listOf(CoreMode.KOTLIN, CoreMode.RUST)) {
                    val output = JSONObject()
                    report.getJSONObject("modes").put(mode.name, output)
                    val application = BenchmarkApplication(target, File(directory, mode.name))
                    withContext(Dispatchers.Main.immediate) {
                        benchmarkMode(application, mode, image, requests, output)
                    }
                }
                compareModes(report)
                report.put("status", "completed")
            }
            Unit
        } catch (error: Throwable) {
            report.put("status", "failed").put("failure", Log.getStackTraceString(error))
            throw error
        } finally {
            val removed = directory.deleteRecursively()
            report.put("elapsedNs", now() - startedNs).put("temporaryFilesRemoved", removed)
            if (!removed) report.put("status", "failed")
            val destination = File(target.cacheDir, "core-image-decode-benchmark.json")
            val pending = File.createTempFile("core-image-decode-report-", ".json", target.cacheDir)
            try {
                pending.writeText(report.toString(2))
                Os.rename(pending.absolutePath, destination.absolutePath)
            } finally {
                pending.delete()
            }
            Log.i(TAG, "Image decode report " + report.getString("status") + " " + destination.absolutePath)
            assertTrue("Temporary source and isolated directories removed", removed)
        }
    }

    private fun createSource(application: Application, report: JSONObject): File {
        val source = File(application.cacheDir, "large-source.jpg")
        val bitmap = Bitmap.createBitmap(SOURCE_WIDTH, SOURCE_HEIGHT, Bitmap.Config.RGB_565)
        val generationStartedNs = now()
        val allocationBytes = bitmap.allocationByteCount
        try {
            val canvas = Canvas(bitmap)
            val paint = Paint()
            // Deterministic spatial detail gives the region decoder real encoded content.
            for (y in 0 until SOURCE_HEIGHT step 128) {
                for (x in 0 until SOURCE_WIDTH step 128) {
                    paint.color = Color.rgb((x / 16 + y / 8) % 256, (x / 8) % 256, (y / 8) % 256)
                    canvas.drawRect(x.toFloat(), y.toFloat(), (x + 128).toFloat(), (y + 128).toFloat(), paint)
                    paint.color = Color.rgb((x + y) % 256, (y / 4 + 63) % 256, (x / 4 + 127) % 256)
                    canvas.drawCircle(x + 40f, y + 56f, 27f, paint)
                }
            }
            source.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output))
            }
        } finally {
            bitmap.recycle()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        assertEquals(SOURCE_WIDTH, bounds.outWidth)
        assertEquals(SOURCE_HEIGHT, bounds.outHeight)
        assertTrue(source.length() > 0L)
        report.put("source", JSONObject().put("width", bounds.outWidth).put("height", bounds.outHeight)
            .put("mimeType", bounds.outMimeType).put("encodedBytes", source.length())
            .put("generationBitmapConfig", "RGB_565").put("generationAllocationBytes", allocationBytes)
            .put("jpegQuality", JPEG_QUALITY).put("generationNs", now() - generationStartedNs)
            .put("generationBitmapRecycledBeforeMeasurements", bitmap.isRecycled))
        return source
    }

    private suspend fun benchmarkMode(
        application: Application,
        mode: CoreMode,
        image: SceneImage,
        requests: List<ImageTileRequest>,
        output: JSONObject,
    ) {
        val diagnostics = ConcurrentLinkedQueue<String>()
        val diagnostic: (String, Throwable?) -> Unit = { message, error ->
            diagnostics.add(message + (error?.let { " " + it.javaClass.name } ?: ""))
        }
        val decoder = SceneImageDecoder(null)
        try {
            CoreRuntime(application, { checkNotNull(decoder.readImageBytes(it)) }, mode, diagnostic).use { runtime ->
                assertEquals(mode, runtime.mode)
                decoder.coreDecodeLevelPlanner = runtime::decodeLevel
                CoreTileCache(mode, report = diagnostic).use { cache ->
                    withContext(Dispatchers.IO) { benchmarkLadder(decoder, image, output) }
                    benchmarkTiles(decoder, cache, image, requests, output)
                    benchmarkCancellation(decoder, cache, image, requests, output)
                    output.put("promptCancellationRegression",
                        verifyPromptCancellationDiscard(decoder, image, requests.first()))
                    assertEquals("Native cache policy availability", mode == CoreMode.RUST, cache.active)
                }
            }
        } finally {
            decoder.release()
            output.put("diagnostics", JSONArray(diagnostics.toList()))
        }
        assertTrue("Native fallback or policy error " + diagnostics, diagnostics.isEmpty())
    }

    private fun benchmarkLadder(decoder: SceneImageDecoder, image: SceneImage, output: JSONObject) {
        val ladder = JSONArray()
        output.put("decodeLadder", ladder)
        for (level in 0..SceneImageDecoder.ORIGINAL_LEVEL) {
            val targetSide = if (level == SceneImageDecoder.ORIGINAL_LEVEL) {
                SOURCE_WIDTH
            } else {
                SceneImageDecoder.DECODE_LADDER[level]
            }
            val targetHeight = (SOURCE_HEIGHT.toLong() * targetSide / SOURCE_WIDTH).toInt().coerceAtLeast(1)
            val samples = JSONArray()
            val durations = mutableListOf<Long>()
            val rung = JSONObject().put("level", level).put("requestedWidth", targetSide)
                .put("requestedHeight", targetHeight).put("maximumLevel", level)
                .put("scope", "Direct SceneImageDecoder.decode call through CoreRuntime.decodeLevel")
                .put("samples", samples)
            ladder.put(rung)
            repeat(WARMUPS + SAMPLES) { iteration ->
                val startNs = now()
                val result = checkNotNull(decoder.decode(image, targetSide, targetHeight, maxLevel = level))
                val readyNs = now()
                try {
                    assertEquals("Decode ladder rung", level, result.level)
                    assertFalse("Each ladder sample must decode the JPEG", result.fromDiskCache)
                    assertTrue(maxOf(result.bitmap.width, result.bitmap.height) <= targetSide)
                    if (level == SceneImageDecoder.ORIGINAL_LEVEL) {
                        assertEquals(SOURCE_WIDTH, result.bitmap.width)
                        assertEquals(SOURCE_HEIGHT, result.bitmap.height)
                    }
                    if (iteration >= WARMUPS) {
                        val durationNs = readyNs - startNs
                        durations.add(durationNs)
                        samples.put(JSONObject().put("elapsedNs", durationNs)
                            .put("bitmap", bitmapInfo(result.bitmap)))
                    }
                } finally {
                    result.bitmap.recycle()
                }
            }
            rung.put("decodeNs", timingSummary(durations))
        }
    }

    private suspend fun benchmarkTiles(
        decoder: SceneImageDecoder,
        cache: CoreTileCache,
        image: SceneImage,
        requests: List<ImageTileRequest>,
        output: JSONObject,
    ) {
        val samples = JSONArray()
        val tileDurations = mutableListOf<Long>()
        val callbackDurations = mutableListOf<Long>()
        val firstDurations = mutableListOf<Long>()
        val allDurations = mutableListOf<Long>()
        val measurement = JSONObject().put("tilesPerBatch", requests.size).put("samples", samples)
            .put("requestStart", "Before CoreTileCache.prepare on Main, after viewport tile planning")
            .put("bitmapReadyEnd", "Immediately after SceneImageDecoder.decodeTile returns on IO")
            .put("callbackEnd", "ImageTilePipeline.onTileDecoded entry on Main")
            .put("decodeConcurrency", 1)
        output.put("tileDecode", measurement)
        repeat(WARMUPS + SAMPLES) { iteration ->
            val sample = measureTileBatch(decoder, cache, image, requests)
            if (iteration >= WARMUPS) {
                samples.put(sample)
                firstDurations.add(sample.getLong("firstBitmapReadyNs"))
                allDurations.add(sample.getLong("allBitmapsReadyNs"))
                val tiles = sample.getJSONArray("tiles")
                repeat(tiles.length()) { index ->
                    tileDurations.add(tiles.getJSONObject(index).getLong("requestToBitmapNs"))
                    callbackDurations.add(tiles.getJSONObject(index).getLong("requestToCallbackNs"))
                }
            }
        }
        measurement.put("requestToBitmapNs", timingSummary(tileDurations))
            .put("requestToCallbackNs", timingSummary(callbackDurations))
            .put("firstBitmapReadyNs", timingSummary(firstDurations))
            .put("allBitmapsReadyNs", timingSummary(allDurations))
    }

    private suspend fun measureTileBatch(
        decoder: SceneImageDecoder,
        cache: CoreTileCache,
        image: SceneImage,
        requests: List<ImageTileRequest>,
    ): JSONObject {
        cache.reset()
        val probe = TileProbe(decoder)
        val cached = mutableSetOf<ImageTileKey>()
        val evict: (ImageTileKey) -> Unit = { cached.remove(it) }
        var work = emptyList<CoreTileCache.Work>()
        try {
            val requestNs = now()
            work = cache.prepare("benchmark-source", requests, cached, evict)
            val preparedNs = now()
            assertEquals(requests.size, work.size)
            val workByKey = work.associateBy { it.request.key }
            val decoded = withTimeout(BATCH_TIMEOUT_MS) {
                probe.pipeline.decode(image, work.map { it.request }) { tile ->
                    probe.callbacks[tile.request.key] = now()
                    validateTile(tile.request, tile.bitmap)
                    assertTrue(cache.complete(workByKey.getValue(tile.request.key),
                        tile.bitmap.allocationByteCount.toLong(), evict))
                    cached.add(tile.request.key)
                }
            }
            val returnedNs = now()
            assertEquals(requests.size, decoded.size)
            val tiles = JSONArray()
            for (request in requests) {
                val observation = probe.observations.getValue(request.key)
                tiles.put(JSONObject().put("column", request.key.column).put("row", request.key.row)
                    .put("sourceLeft", request.sourceLeft).put("sourceTop", request.sourceTop)
                    .put("sourceWidth", request.sourceWidth).put("sourceHeight", request.sourceHeight)
                    .put("requestToBitmapNs", observation.readyNs - requestNs)
                    .put("decoderCallNs", observation.readyNs - observation.startedNs)
                    .put("requestToCallbackNs", probe.callbacks.getValue(request.key) - requestNs)
                    .put("bitmap", bitmapInfo(observation.bitmap)))
            }
            return JSONObject().put("requestAtNs", requestNs).put("prepareNs", preparedNs - requestNs)
                .put("firstBitmapReadyNs", probe.observations.values.minOf { it.readyNs } - requestNs)
                .put("allBitmapsReadyNs", probe.observations.values.maxOf { it.readyNs } - requestNs)
                .put("pipelineReturnNs", returnedNs - requestNs).put("tiles", tiles)
        } finally {
            try {
                cache.finish(work)
                cache.reset()
            } finally {
                probe.recycle()
            }
        }
    }

    private suspend fun benchmarkCancellation(
        decoder: SceneImageDecoder,
        cache: CoreTileCache,
        image: SceneImage,
        requests: List<ImageTileRequest>,
        output: JSONObject,
    ) {
        val samples = JSONArray()
        val completionDurations = mutableListOf<Long>()
        val overlappingDurations = mutableListOf<Long>()
        val measurement = JSONObject().put("samples", samples).put("requestedTiles", requests.size)
            .put("trigger", "First IO decoder wrapper entered, immediately before the real synchronous decode")
            .put("residualScope", "Owned pipeline Job and descendants plus active synchronous decoder calls")
            .put("observationOffsetsMs", JSONArray(listOf(0, 16, 100)))
            .put("overlapDefinition", "activeDecoderCallsAtCancel > 0 and pipeline incomplete before cancel")
        output.put("cancellation", measurement)
        repeat(WARMUPS + SAMPLES) { iteration ->
            val sample = measureCancellation(decoder, cache, image, requests)
            if (iteration >= WARMUPS) {
                samples.put(sample)
                completionDurations.add(sample.getLong("cancelToCompletionNs"))
                if (sample.getBoolean("overlappedDecoder")) {
                    overlappingDurations.add(sample.getLong("cancelToCompletionNs"))
                }
            }
        }
        measurement.put("cancelToCompletionNs", timingSummary(completionDurations))
            .put("overlappedDecoderSamples", overlappingDurations.size)
            .put("overlappedCancelToCompletionNs",
                if (overlappingDurations.isEmpty()) JSONObject.NULL else timingSummary(overlappingDurations))
    }

    private suspend fun measureCancellation(
        decoder: SceneImageDecoder,
        cache: CoreTileCache,
        image: SceneImage,
        requests: List<ImageTileRequest>,
    ): JSONObject = coroutineScope {
        cache.reset()
        val probe = TileProbe(decoder)
        val cached = mutableSetOf<ImageTileKey>()
        val evict: (ImageTileKey) -> Unit = { cached.remove(it) }
        var work = emptyList<CoreTileCache.Work>()
        var job: Job? = null
        try {
            work = cache.prepare("benchmark-source", requests, cached, evict)
            assertEquals(requests.size, work.size)
            val workByKey = work.associateBy { it.request.key }
            val completedAtNs = AtomicLong(0L)
            val activeJob = launch {
                probe.pipeline.decode(image, work.map { it.request }) { tile ->
                    probe.callbacks[tile.request.key] = now()
                    validateTile(tile.request, tile.bitmap)
                    assertTrue(cache.complete(workByKey.getValue(tile.request.key),
                        tile.bitmap.allocationByteCount.toLong(), evict))
                    cached.add(tile.request.key)
                }
            }
            job = activeJob
            activeJob.invokeOnCompletion { completedAtNs.set(now()) }
            withTimeout(BATCH_TIMEOUT_MS) { probe.firstStarted.await() }
            val completedBeforeCancel = activeJob.isCompleted
            val activeAtCancel = probe.inFlight.get()
            val cancelNs = now()
            probe.cancelNs.set(cancelNs)
            activeJob.cancel()
            val snapshots = JSONArray().put(residualSnapshot(activeJob, probe, cancelNs))
            for (offsetMs in listOf(16L, 100L)) {
                val remainingNs = offsetMs * 1_000_000L - (now() - cancelNs)
                if (remainingNs > 0L) delay((remainingNs + 999_999L) / 1_000_000L)
                snapshots.put(residualSnapshot(activeJob, probe, cancelNs).put("targetOffsetMs", offsetMs))
            }
            withTimeout(BATCH_TIMEOUT_MS) { activeJob.join() }
            val joinedNs = now()
            val terminal = residualSnapshot(activeJob, probe, cancelNs)
            assertEquals("Owned pipeline jobs drained", 0, terminal.getInt("unfinishedJobs"))
            assertEquals("Synchronous decoder calls drained", 0, probe.inFlight.get())
            assertTrue("Actual decoder entered", probe.started.get() > 0)
            val unpublished = probe.observations.filterKeys { it !in probe.callbacks }
            assertTrue("Pipeline discarded every unpublished bitmap",
                unpublished.values.all { it.bitmap.isRecycled })
            assertEquals("One discard per unpublished bitmap", unpublished.size, probe.discarded.get())
            val finishStartedNs = now()
            cache.finish(work)
            val finishNs = now() - finishStartedNs
            // Reacquiring the same keys exposes stale native leases after finish, without resetting.
            val retry = cache.prepare("benchmark-source", requests, cached, evict)
            try {
                assertEquals("Cancelled leases available for the same source", requests.size - cached.size, retry.size)
                return@coroutineScope JSONObject().put("cancelAtNs", cancelNs)
                    .put("activeDecoderCallsAtCancel", activeAtCancel)
                    .put("pipelineCompletedBeforeCancel", completedBeforeCancel)
                    .put("overlappedDecoder", activeAtCancel > 0 && !completedBeforeCancel)
                    .put("cancelToCompletionNs", (completedAtNs.get() - cancelNs).coerceAtLeast(0L))
                    .put("cancelToJoinObservationNs", joinedNs - cancelNs)
                    .put("decoderCallsStarted", probe.started.get()).put("decoderCallsFinished", probe.finished.get())
                    .put("decoderCallsStartedAfterCancel", probe.startedAfterCancel.get())
                    .put("callbacksAfterCancel", probe.callbacks.values.count { it >= cancelNs })
                    .put("bitmapsCreated", probe.observations.size)
                    .put("bitmapsWithoutCallback", unpublished.size)
                    .put("pipelineDiscardCalls", probe.discarded.get())
                    .put("recycledBeforeTestCleanup", probe.observations.values.count { it.bitmap.isRecycled })
                    .put("createdAllocationBytes", probe.observations.values.sumOf { it.allocationBytes })
                    .put("cacheFinishNs", finishNs).put("retryWorkCount", retry.size)
                    .put("snapshots", snapshots).put("afterJoin", terminal)
            } finally {
                cache.finish(retry)
            }
        } finally {
            try {
                withContext(NonCancellable) { job?.cancelAndJoin() }
                cache.finish(work)
                cache.reset()
            } finally {
                // withContext(IO) may discard a decoded return value on cancellation.
                // The IO observer owns every allocation until all child jobs have joined.
                probe.recycle()
            }
        }
    }

    private suspend fun verifyPromptCancellationDiscard(
        decoder: SceneImageDecoder,
        image: SceneImage,
        request: ImageTileRequest,
    ): JSONObject = coroutineScope {
        val releaseDecode = CountDownLatch(1)
        val probe = TileProbe(decoder, releaseDecode)
        val callbacks = AtomicInteger()
        val job = launch {
            probe.pipeline.decode(image, listOf(request)) { callbacks.incrementAndGet() }
        }
        try {
            withTimeout(BATCH_TIMEOUT_MS) { probe.firstBitmapReady.await() }
            val observation = probe.observations.getValue(request.key)
            assertFalse("Real tile allocated before cancellation", observation.bitmap.isRecycled)
            job.cancel()
            releaseDecode.countDown()
            withTimeout(BATCH_TIMEOUT_MS) { job.join() }
            assertTrue("Prompt cancellation reached the pipeline", job.isCancelled)
            assertEquals("Cancelled tile callback count", 0, callbacks.get())
            assertEquals("Cancelled allocation discarded exactly once", 1, probe.discarded.get())
            assertTrue("Discard callback recycled the real bitmap", observation.bitmap.isRecycled)
            return@coroutineScope JSONObject().put("status", "passed")
                .put("scope", "Functional ownership regression with a gated real decoder return")
                .put("performanceSample", false).put("allocationBytes", observation.allocationBytes)
                .put("callbacks", callbacks.get()).put("discardCalls", probe.discarded.get())
                .put("bitmapRecycledBeforeTestCleanup", observation.bitmap.isRecycled)
        } finally {
            releaseDecode.countDown()
            withContext(NonCancellable) { job.cancelAndJoin() }
            probe.recycle()
        }
    }

    private fun residualSnapshot(job: Job, probe: TileProbe, cancelNs: Long): JSONObject {
        val pending = ArrayDeque<Job>()
        pending.add(job)
        var unfinished = 0
        var active = 0
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (!current.isCompleted) unfinished++
            if (current.isActive) active++
            pending.addAll(current.children.toList())
        }
        return JSONObject().put("elapsedSinceCancelNs", now() - cancelNs)
            .put("unfinishedJobs", unfinished).put("activeJobs", active)
            .put("activeDecoderCalls", probe.inFlight.get())
            .put("decoderCallsStarted", probe.started.get()).put("decoderCallsFinished", probe.finished.get())
    }

    private fun compareModes(report: JSONObject) {
        val modes = report.getJSONObject("modes")
        val kotlin = modes.getJSONObject("KOTLIN")
        val rust = modes.getJSONObject("RUST")
        val ratios = JSONArray()
        for (level in 0..SceneImageDecoder.ORIGINAL_LEVEL) {
            val baseline = kotlin.getJSONArray("decodeLadder").getJSONObject(level)
            val candidate = rust.getJSONArray("decodeLadder").getJSONObject(level)
            assertEquals("Ladder bitmap policy parity",
                baseline.getJSONArray("samples").getJSONObject(0).getJSONObject("bitmap").toString(),
                candidate.getJSONArray("samples").getJSONObject(0).getJSONObject("bitmap").toString())
            ratios.put(JSONObject().put("level", level).put("rustOverKotlinP95",
                candidate.getJSONObject("decodeNs").getLong("p95Ns").toDouble() /
                    baseline.getJSONObject("decodeNs").getLong("p95Ns").coerceAtLeast(1L)))
        }
        val baseline = kotlin.getJSONObject("tileDecode")
        val candidate = rust.getJSONObject("tileDecode")
        val kotlinTiles = baseline.getJSONArray("samples").getJSONObject(0).getJSONArray("tiles")
        val rustTiles = candidate.getJSONArray("samples").getJSONObject(0).getJSONArray("tiles")
        repeat(kotlinTiles.length()) { index ->
            assertEquals("Tile bitmap policy parity", kotlinTiles.getJSONObject(index).getJSONObject("bitmap").toString(),
                rustTiles.getJSONObject(index).getJSONObject("bitmap").toString())
        }
        report.put("comparison", JSONObject().put("decodeLadder", ratios)
            .put("tileRequestToBitmapRustOverKotlinP95",
                candidate.getJSONObject("requestToBitmapNs").getLong("p95Ns").toDouble() /
                    baseline.getJSONObject("requestToBitmapNs").getLong("p95Ns").coerceAtLeast(1L))
            .put("performanceGatesEvaluated", false))
    }

    private fun timingSummary(values: List<Long>): JSONObject {
        check(values.isNotEmpty())
        val sorted = values.sorted()
        return JSONObject().put("sampleCount", values.size).put("samplesNs", JSONArray(values))
            .put("minNs", sorted.first()).put("p50Ns", sorted[ceil(sorted.size * 0.50).toInt() - 1])
            .put("p95Ns", sorted[ceil(sorted.size * 0.95).toInt() - 1]).put("maxNs", sorted.last())
    }

    private fun validateTile(request: ImageTileRequest, bitmap: Bitmap) {
        assertFalse(bitmap.isRecycled)
        assertEquals(request.sourceWidth, bitmap.width)
        assertEquals(request.sourceHeight, bitmap.height)
    }

    private fun bitmapInfo(bitmap: Bitmap): JSONObject = JSONObject()
        .put("width", bitmap.width).put("height", bitmap.height).put("config", bitmap.config?.name)
        .put("rowBytes", bitmap.rowBytes).put("byteCount", bitmap.byteCount)
        .put("allocationBytes", bitmap.allocationByteCount)
        .put("sampleArgb", JSONArray(listOf(bitmap.getPixel(0, 0),
            bitmap.getPixel(bitmap.width / 2, bitmap.height / 2),
            bitmap.getPixel(bitmap.width - 1, bitmap.height - 1))))

    private data class TileObservation(
        val bitmap: Bitmap,
        val startedNs: Long,
        val readyNs: Long,
        val allocationBytes: Long,
    )

    private class TileProbe(decoder: SceneImageDecoder, private val pauseAfterDecode: CountDownLatch? = null) {
        val observations = ConcurrentHashMap<ImageTileKey, TileObservation>()
        val callbacks = mutableMapOf<ImageTileKey, Long>()
        val firstStarted = CompletableDeferred<Unit>()
        val firstBitmapReady = CompletableDeferred<Unit>()
        val inFlight = AtomicInteger()
        val started = AtomicInteger()
        val finished = AtomicInteger()
        val discarded = AtomicInteger()
        val startedAfterCancel = AtomicInteger()
        val cancelNs = AtomicLong()
        val pipeline = ImageTilePipeline<Bitmap>(decodeTile = { image, request ->
            started.incrementAndGet()
            inFlight.incrementAndGet()
            if (cancelNs.get() != 0L) startedAfterCancel.incrementAndGet()
            val startedNs = now()
            firstStarted.complete(Unit)
            try {
                val bitmap = checkNotNull(decoder.decodeTile(image, request))
                val readyNs = now()
                observations[request.key] = TileObservation(bitmap, startedNs, readyNs,
                    bitmap.allocationByteCount.toLong())
                pauseAfterDecode?.let { release ->
                    firstBitmapReady.complete(Unit)
                    check(release.await(BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                }
                bitmap
            } finally {
                finished.incrementAndGet()
                inFlight.decrementAndGet()
            }
        }, discardTile = { bitmap ->
            discarded.incrementAndGet()
            bitmap.recycle()
        })

        fun recycle() {
            observations.values.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            observations.clear()
        }
    }

    private class BenchmarkApplication(context: Context, private val directory: File) : Application() {
        init { attachBaseContext(context) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(directory, "files").apply { check(isDirectory || mkdirs()) }
        override fun getCacheDir(): File = File(directory, "cache").apply { check(isDirectory || mkdirs()) }
    }

    private companion object {
        const val TAG = "PockRefCoreImageDecode"
        const val SOURCE_WIDTH = 4097
        const val SOURCE_HEIGHT = 3073
        const val JPEG_QUALITY = 90
        const val WARMUPS = 2
        const val SAMPLES = 30
        const val BATCH_TIMEOUT_MS = 10_000L
        const val TOTAL_TIMEOUT_MS = 300_000L
        fun now(): Long = SystemClock.elapsedRealtimeNanos()
    }
}
