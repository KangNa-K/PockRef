package com.pockref.app.data

import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageDecodePipelineTest {
    @Test
    fun sourceChangeDropsOldResultAndPublishesOnlyLatestSource() = runBlocking(Dispatchers.Main.immediate) {
        val oldStarted = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val oldBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val newBitmap = Bitmap.createBitmap(3, 3, Bitmap.Config.ARGB_8888)
        val oldSource = ByteArray(1)
        val newSource = ByteArray(1)
        val callbacks = mutableListOf<Pair<Int, Bitmap>>()
        val pipeline = ImageDecodePipeline(
            decodeImage = { image, _, _ ->
                if (image.imageBytes === oldSource) {
                    oldStarted.complete(Unit)
                    runBlocking { releaseOld.await() }
                    SceneImageDecoder.DecodeResult(oldBitmap, 2, false)
                } else {
                    SceneImageDecoder.DecodeResult(newBitmap, 2, false)
                }
            },
            maxConcurrentDecodes = 2,
        )
        pipeline.onBitmapReady = { _, level, bitmap ->
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            callbacks += level to bitmap
            true
        }
        try {
            val oldImage = testImage(oldSource)
            val newImage = oldImage.copy(imageBytes = newSource)
            pipeline.onViewportChanged(listOf(oldImage), viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(512, 512, 4) }
            withTimeout(2_000) { oldStarted.await() }
            pipeline.onViewportChanged(listOf(newImage), viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(512, 512, 4) }
            withTimeout(2_000) { while (callbacks.isEmpty()) delay(1) }
            val pending = coroutineContext.job.children.toList()
            releaseOld.complete(Unit)
            withTimeout(2_000) { pending.joinAll() }

            assertEquals(listOf(newBitmap), callbacks.map { it.second })
            assertTrue("Canceled old source bitmap must be recycled", oldBitmap.isRecycled)
        } finally {
            releaseOld.complete(Unit)
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            if (!newBitmap.isRecycled) newBitmap.recycle()
            if (!oldBitmap.isRecycled) oldBitmap.recycle()
        }
    }

    @Test
    fun sameIdNewSourceCanPublishLowerLodAfterCacheEviction() = runBlocking(Dispatchers.Main.immediate) {
        val oldBytes = ByteArray(1)
        val newBytes = ByteArray(1)
        val oldBitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val newBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val delivered = mutableListOf<Pair<Int, Bitmap>>()
        val pipeline = ImageDecodePipeline(
            decodeImage = { image, _, _ ->
                if (image.imageBytes === oldBytes) {
                    SceneImageDecoder.DecodeResult(oldBitmap, 4, false)
                } else {
                    SceneImageDecoder.DecodeResult(newBitmap, 1, false)
                }
            },
        )
        pipeline.onBitmapReady = { _, level, bitmap ->
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            delivered += level to bitmap
            true
        }
        try {
            val image = testImage(oldBytes)
            pipeline.onViewportChanged(listOf(image), viewport(), emptySet(), emptyMap()) {
                ImageDecodeRequest(2048, 2048, 4)
            }
            withTimeout(2_000) { while (delivered.size < 1) delay(1) }
            // The UI evicts its old-source cache before reporting the replacement.
            pipeline.onSceneChanged(listOf(image.copy(imageBytes = newBytes)), viewport(), emptySet()) {
                ImageDecodeRequest(256, 256, 1)
            }
            withTimeout(2_000) { while (delivered.size < 2) delay(1) }
            assertEquals(listOf(4 to oldBitmap, 1 to newBitmap), delivered)
            assertTrue("Published bitmap belongs to the UI", !oldBitmap.isRecycled)
            assertTrue("New lower LOD bitmap belongs to the UI", !newBitmap.isRecycled)
        } finally {
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            if (!oldBitmap.isRecycled) oldBitmap.recycle()
            if (!newBitmap.isRecycled) newBitmap.recycle()
        }
    }

    @Test
    fun viewportChangeCancelsQueuedImageBeforeDecoderStarts() = runBlocking(Dispatchers.Main.immediate) {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var secondDecodeCalls = 0
        val firstBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val pipeline = ImageDecodePipeline(
            decodeImage = { image, _, _ ->
                if (image.id == "first") {
                    firstStarted.complete(Unit)
                    runBlocking { releaseFirst.await() }
                    SceneImageDecoder.DecodeResult(firstBitmap, 1, false)
                } else {
                    secondDecodeCalls++
                    null
                }
            },
            maxConcurrentDecodes = 1,
        )
        try {
            val first = testImage(ByteArray(1), "first")
            val second = testImage(ByteArray(1), "second")
            pipeline.onViewportChanged(listOf(first, second), viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(256, 256, 1) }
            withTimeout(2_000) { firstStarted.await() }
            pipeline.onViewportChanged(
                listOf(first, second), RectF(1_000f, 1_000f, 1_100f, 1_100f), emptySet(), emptyMap(),
            ) { ImageDecodeRequest(256, 256, 1) }
            releaseFirst.complete(Unit)
            withTimeout(2_000) { while (!firstBitmap.isRecycled) delay(1) }

            coroutineContext.job.children.toList().joinAll()
            assertEquals("The queued image was canceled before entering decode", 0, secondDecodeCalls)
        } finally {
            releaseFirst.complete(Unit)
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            if (!firstBitmap.isRecycled) firstBitmap.recycle()
        }
    }

    @Test
    fun higherLodSupersedesInFlightLowerLodAndRecyclesLowerBitmap() = runBlocking(Dispatchers.Main.immediate) {
        val lowStarted = CompletableDeferred<Unit>()
        val releaseLow = CompletableDeferred<Unit>()
        val lowBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val highBitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val levels = mutableListOf<Int>()
        val requestedWidths = mutableListOf<Int>()
        val pipeline = ImageDecodePipeline(
            decodeImage = { _, request, _ ->
                requestedWidths += request.displayWidth
                if (request.displayWidth < 1_000) {
                    lowStarted.complete(Unit)
                    runBlocking { releaseLow.await() }
                    SceneImageDecoder.DecodeResult(lowBitmap, 1, false)
                } else {
                    SceneImageDecoder.DecodeResult(highBitmap, 3, false)
                }
            },
            maxConcurrentDecodes = 1,
        )
        pipeline.onBitmapReady = { _, level, _ ->
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            levels += level
            true
        }
        try {
            val image = testImage(ByteArray(1), "lod")
            pipeline.onViewportChanged(listOf(image), viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(256, 256, 1) }
            withTimeout(2_000) { lowStarted.await() }
            // Repeated targets share one job. The final zoom must still replace it.
            pipeline.onViewportChanged(listOf(image), viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(256, 256, 1) }
            pipeline.onViewportChanged(listOf(image), viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(1024, 1024, 4) }
            releaseLow.complete(Unit)
            withTimeout(2_000) { while (levels.isEmpty()) delay(1) }

            assertEquals(listOf(3), levels)
            assertEquals(listOf(256, 1024), requestedWidths)
            assertTrue("Superseded lower LOD bitmap must be recycled", lowBitmap.isRecycled)
        } finally {
            releaseLow.complete(Unit)
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            if (!lowBitmap.isRecycled) lowBitmap.recycle()
            if (!highBitmap.isRecycled) highBitmap.recycle()
        }
    }

    @Test
    fun callerCancellationRecyclesUnpublishedBitmapAndCancelsQueuedWork() = runBlocking(Dispatchers.Main.immediate) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        var decodeCalls = 0
        var callbacks = 0
        val pipeline = ImageDecodePipeline(
            decodeImage = { _, _, _ ->
                decodeCalls++
                started.complete(Unit)
                runBlocking { release.await() }
                SceneImageDecoder.DecodeResult(bitmap, 1, false)
            },
            maxConcurrentDecodes = 1,
        )
        pipeline.onBitmapReady = { _, _, _ -> callbacks++; true }
        val owner = launch {
            pipeline.onViewportChanged(
                listOf(testImage(ByteArray(1), "first"), testImage(ByteArray(1), "queued")),
                viewport(), emptySet(), emptyMap(),
            ) { ImageDecodeRequest(256, 256, 1) }
        }
        try {
            withTimeout(2_000) { started.await() }
            owner.cancel()
            release.complete(Unit)
            withTimeout(2_000) { owner.join() }
            assertTrue(bitmap.isRecycled)
            assertEquals(1, decodeCalls)
            assertEquals(0, callbacks)
        } finally {
            release.complete(Unit)
            pipeline.close()
            owner.cancelAndJoin()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Test
    fun closeCancelsRunningDecodeAndRejectsFurtherScheduling() = runBlocking(Dispatchers.Main.immediate) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        var decodeCalls = 0
        var callbacks = 0
        val pipeline = ImageDecodePipeline(
            decodeImage = { _, _, _ ->
                decodeCalls++
                started.complete(Unit)
                runBlocking { release.await() }
                SceneImageDecoder.DecodeResult(bitmap, 1, false)
            },
            maxConcurrentDecodes = 1,
        )
        pipeline.onBitmapReady = { _, _, _ -> callbacks++; true }
        try {
            val images = listOf(testImage(ByteArray(1)))
            pipeline.onSceneChanged(images, viewport(), emptySet()) { ImageDecodeRequest(512, 512, 2) }
            withTimeout(2_000) { started.await() }
            pipeline.close()
            pipeline.onViewportChanged(images, viewport(), emptySet(), emptyMap()) { ImageDecodeRequest(512, 512, 2) }
            release.complete(Unit)
            coroutineContext.job.children.toList().joinAll()
            assertTrue(bitmap.isRecycled)
            assertEquals(1, decodeCalls)
            assertEquals(0, callbacks)
        } finally {
            release.complete(Unit)
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Test
    fun sceneStreamsThumbnailThenLodAndOnlyPrefetchesNearbyImages() = runBlocking(Dispatchers.Main.immediate) {
        val batchComplete = CompletableDeferred<Unit>()
        val calls = mutableListOf<Pair<String, Boolean>>()
        val bitmaps = mutableListOf<Bitmap>()
        val levels = mutableMapOf<String, MutableList<Int>>()
        val pipeline = ImageDecodePipeline(
            decodeImage = { image, _, thumbnail ->
                calls += image.id to thumbnail
                val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                bitmaps += bitmap
                SceneImageDecoder.DecodeResult(bitmap, if (thumbnail) 1 else 3, false)
            },
            maxConcurrentDecodes = 1,
        )
        pipeline.onBitmapReady = { id, level, _ ->
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            levels.getOrPut(id.id) { mutableListOf() } += level
            true
        }
        pipeline.onBatchComplete = {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            batchComplete.complete(Unit)
        }
        try {
            val visible = testImage(ByteArray(1), "visible")
            val near = testImage(ByteArray(1), "near").copy(
                center = Offset(120f, 50f), displaySize = Size2D(10f, 10f),
            )
            val far = near.copy(id = "far", center = Offset(500f, 50f))
            pipeline.onSceneChanged(listOf(far, near, visible), viewport(), emptySet()) {
                ImageDecodeRequest(1024, 1024, 3)
            }
            withTimeout(2_000) { batchComplete.await() }
            assertEquals(listOf(1, 3), levels["visible"])
            assertEquals(listOf(1), levels["near"])
            assertEquals(setOf("visible" to true, "visible" to false, "near" to true), calls.toSet())
            assertEquals("Visible thumbnails have priority", "visible" to true, calls.first())
        } finally {
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test
    fun rejectedLateSourceIsRecycledAndReplacementCanPublishLowerLevel() = runBlocking(Dispatchers.Main.immediate) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val oldBytes = ByteArray(1)
        val newBytes = ByteArray(1)
        val oldBitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val newBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val delivered = mutableListOf<Int>()
        var currentBytes = oldBytes
        val pipeline = ImageDecodePipeline(
            decodeImage = { image, _, _ ->
                if (image.imageBytes === oldBytes) {
                    started.complete(Unit)
                    runBlocking { release.await() }
                    SceneImageDecoder.DecodeResult(oldBitmap, 4, false)
                } else {
                    SceneImageDecoder.DecodeResult(newBitmap, 1, false)
                }
            },
        )
        pipeline.onBitmapReady = { image, level, _ ->
            val accepted = image.imageBytes === currentBytes
            if (accepted) delivered += level
            accepted
        }
        try {
            val image = testImage(oldBytes)
            pipeline.onViewportChanged(listOf(image), viewport(), emptySet(), emptyMap()) {
                ImageDecodeRequest(2048, 2048, 4)
            }
            withTimeout(2_000) { started.await() }
            // State changes before the new scene's scheduling effect runs.
            currentBytes = newBytes
            release.complete(Unit)
            withTimeout(2_000) { while (!oldBitmap.isRecycled) delay(1) }
            assertTrue(delivered.isEmpty())
            pipeline.onSceneChanged(listOf(image.copy(imageBytes = newBytes)), viewport(), emptySet()) {
                ImageDecodeRequest(256, 256, 1)
            }
            withTimeout(2_000) { while (delivered.isEmpty()) delay(1) }
            assertEquals(listOf(1), delivered)
            assertTrue(!newBitmap.isRecycled)
        } finally {
            release.complete(Unit)
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            if (!oldBitmap.isRecycled) oldBitmap.recycle()
            if (!newBitmap.isRecycled) newBitmap.recycle()
        }
    }

    @Test
    fun fullDecodesWaitForAllVisibleThumbnails() = runBlocking(Dispatchers.Main.immediate) {
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val fastDelivered = CompletableDeferred<Unit>()
        val batchComplete = CompletableDeferred<Unit>()
        val bitmaps = java.util.Collections.synchronizedList(mutableListOf<Bitmap>())
        val fullCalls = java.util.concurrent.atomic.AtomicInteger()
        val pipeline = ImageDecodePipeline(
            decodeImage = { image, _, thumbnail ->
                if (thumbnail && image.id == "slow") {
                    slowStarted.complete(Unit)
                    runBlocking { releaseSlow.await() }
                }
                if (!thumbnail) fullCalls.incrementAndGet()
                val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                bitmaps += bitmap
                SceneImageDecoder.DecodeResult(bitmap, if (thumbnail) 1 else 3, false)
            },
            maxConcurrentDecodes = 2,
        )
        pipeline.onBitmapReady = { image, level, _ ->
            if (image.id == "fast" && level == 1) fastDelivered.complete(Unit)
            true
        }
        pipeline.onBatchComplete = { batchComplete.complete(Unit) }
        try {
            pipeline.onSceneChanged(
                listOf(testImage(ByteArray(1), "fast"), testImage(ByteArray(1), "slow")),
                viewport(), emptySet(),
            ) { ImageDecodeRequest(1024, 1024, 3) }
            withTimeout(2_000) {
                slowStarted.await()
                fastDelivered.await()
            }
            delay(50)
            assertEquals(0, fullCalls.get())
            releaseSlow.complete(Unit)
            withTimeout(2_000) { batchComplete.await() }
            assertEquals(2, fullCalls.get())
        } finally {
            releaseSlow.complete(Unit)
            pipeline.close()
            coroutineContext.job.children.toList().joinAll()
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun testImage(bytes: ByteArray, id: String = "image"): SceneImage = SceneImage(
        id = id,
        name = id,
        mimeType = "image/png",
        imageBytes = bytes,
        intrinsicWidth = 2_000,
        intrinsicHeight = 2_000,
        center = Offset(50f, 50f),
        displaySize = Size2D(100f, 100f),
    )

    private fun viewport() = RectF(0f, 0f, 100f, 100f)
}
