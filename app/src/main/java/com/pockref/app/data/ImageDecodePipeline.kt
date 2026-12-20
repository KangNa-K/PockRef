package com.pockref.app.data

import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import com.pockref.app.model.SceneImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Streams viewport LODs and nearby thumbnails. Each image has at most one current
 * request, owned by the calling coroutine. Calls return after scheduling so a
 * viewport collector can keep replacing obsolete work while decoding continues.
 */
class ImageDecodePipeline internal constructor(
    private val decodeImage: (SceneImage, ImageDecodeRequest, Boolean) -> SceneImageDecoder.DecodeResult?,
    maxConcurrentDecodes: Int = 6,
) {
    constructor(
        decoder: SceneImageDecoder,
        maxConcurrentDecodes: Int = 6,
    ) : this(
        decodeImage = { image, request, isThumbnail ->
            if (isThumbnail) {
                decoder.decodeThumbnail(image)
            } else {
                decoder.decode(image, request.displayWidth, request.displayHeight, request.maxLevel)
            }
        },
        maxConcurrentDecodes = maxConcurrentDecodes,
    )

    private companion object {
        const val TAG = "ImageDecodePipeline"
        const val PREFETCH_MARGIN = 0.25f
        val THUMBNAIL_REQUEST = ImageDecodeRequest(256, 256, 1)
    }

    // Byte arrays use reference identity, matching the immutable encoded payload
    // shared by SceneImage.copy(). Empty arrays have no source identity.
    private data class Source(
        val bytes: ByteArray?,
        val path: String?,
        val offset: Long,
        val length: Long,
        val hash: String?,
        val legacyOffset: Int,
        val legacyLength: Int,
        val mimeType: String,
        val width: Int,
        val height: Int,
    ) {
        constructor(image: SceneImage) : this(
            image.imageBytes.takeIf { it.isNotEmpty() }, image.sourcePath,
            image.sourceOffset, image.sourceLength, image.sourceHash,
            image.imageByteOffset, image.imageByteLength, image.mimeType,
            image.intrinsicWidth, image.intrinsicHeight,
        )
    }

    private class DecodeTask(
        val image: SceneImage,
        val source: Source,
        val request: ImageDecodeRequest,
        val targetLevel: Int,
        val thumbnailOnly: Boolean,
        val thumbnailFirst: Boolean,
    ) {
        lateinit var job: Job
        val thumbnailDone = CompletableDeferred<Unit>()
    }

    private data class CachedImage(val source: Source, val level: Int)

    private val decodePermits = Semaphore(maxConcurrentDecodes)
    private val lock = Any()
    private val tasks = mutableMapOf<String, DecodeTask>()
    private val cachedSources = mutableMapOf<String, CachedImage>()
    private var closed = false
    private var revision = 0L
    private var batchPending = false
    private var batchJob: Job? = null

    /** Runs on Main.immediate. Ownership transfers only when the callback returns true. */
    var onBitmapReady: ((image: SceneImage, level: Int, bitmap: Bitmap) -> Boolean)? = null

    /** Runs on Dispatchers.Main.immediate after the current scene batch drains. */
    var onBatchComplete: (() -> Unit)? = null

    fun close() {
        val jobs = synchronized(lock) {
            closed = true
            val pending = tasks.values.map { it.job } + listOfNotNull(batchJob)
            tasks.clear()
            cachedSources.clear()
            batchJob = null
            batchPending = false
            pending
        }
        jobs.forEach { it.cancel() }
    }

    suspend fun onSceneChanged(
        images: List<SceneImage>,
        viewportRect: RectF,
        cachedImageIds: Set<String>,
        decodeRequestForImage: (SceneImage) -> ImageDecodeRequest,
    ) {
        schedule(images, viewportRect, cachedImageIds, null, true, decodeRequestForImage)
    }

    suspend fun onViewportChanged(
        images: List<SceneImage>,
        viewportRect: RectF,
        cachedImageIds: Set<String>,
        cachedLevels: Map<String, Int>,
        decodeRequestForImage: (SceneImage) -> ImageDecodeRequest,
    ) {
        schedule(images, viewportRect, cachedImageIds, cachedLevels, false, decodeRequestForImage)
    }

    private suspend fun schedule(
        images: List<SceneImage>,
        viewportRect: RectF,
        cachedImageIds: Set<String>,
        cachedLevels: Map<String, Int>?,
        sceneChanged: Boolean,
        decodeRequestForImage: (SceneImage) -> ImageDecodeRequest,
    ) {
        // Capture the caller before withContext creates its own short-lived Job.
        // Decode children outlive this scheduling call and cancel with the caller.
        val owner = CoroutineScope(currentCoroutineContext())
        withContext(Dispatchers.Main.immediate) {
            synchronized(lock) {
                if (closed) return@synchronized
                val prefetchRect = expandedRect(viewportRect, PREFETCH_MARGIN)
                val desired = images.mapNotNull { image ->
                    val source = Source(image)
                    val cached = cachedSources.getOrPut(image.id) {
                        CachedImage(source, if (image.id in cachedImageIds) Int.MAX_VALUE else -1)
                    }
                    val cacheValid = image.id in cachedImageIds && cached.source == source
                    val cachedLevel = if (cacheValid) {
                        cachedLevels?.get(image.id) ?: cached.level
                    } else {
                        -1
                    }
                    cachedSources[image.id] = CachedImage(
                        if (image.id in cachedImageIds) cached.source else source, cachedLevel,
                    )
                    val bounds = imageWorldAabb(image)
                    val visible = rectsOverlap(bounds, viewportRect)
                    if (!visible && !rectsOverlap(bounds, prefetchRect)) return@mapNotNull null
                    val request = if (visible) decodeRequestForImage(image) else THUMBNAIL_REQUEST
                    val targetLevel = pickLevelForDisplaySize(
                        maxOf(request.displayWidth, request.displayHeight), request.maxLevel,
                    )
                    if (cacheValid && (!visible || cachedLevel >= targetLevel)) return@mapNotNull null
                    DecodeTask(image, source, request, targetLevel,
                        thumbnailOnly = !visible, thumbnailFirst = sceneChanged && !cacheValid)
                }.sortedBy { it.thumbnailOnly }.associateBy { it.image.id }

                // Remove obsolete queued requests before letting new ones take permits.
                val iterator = tasks.iterator()
                while (iterator.hasNext()) {
                    val (id, task) = iterator.next()
                    val replacement = desired[id]
                    if (!task.job.isActive || replacement == null ||
                        task.source != replacement.source || task.targetLevel != replacement.targetLevel ||
                        task.thumbnailOnly != replacement.thumbnailOnly
                    ) {
                        iterator.remove()
                        task.job.cancel()
                    }
                }
                cachedSources.keys.retainAll(images.map { it.id }.toSet())
                val newTasks = mutableListOf<DecodeTask>()
                for ((id, task) in desired) {
                    if (id in tasks) continue
                    task.job = owner.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
                        val thumbnailLevel = try {
                            if (task.thumbnailFirst || task.thumbnailOnly) {
                                decodeAndNotify(task, isThumbnail = true)
                            } else {
                                null
                            }
                        } finally {
                            task.thumbnailDone.complete(Unit)
                        }
                        if (!task.thumbnailOnly && (thumbnailLevel ?: -1) < task.targetLevel) {
                            // Let every visible preview finish before larger decodes compete.
                            val previews = synchronized(lock) {
                                tasks.values.filter { it.thumbnailFirst && !it.thumbnailOnly }
                                    .map { it.thumbnailDone }
                            }
                            previews.forEach { it.await() }
                            decodeAndNotify(task, isThumbnail = false)
                        }
                    }
                    tasks[id] = task
                    task.job.invokeOnCompletion {
                        task.thumbnailDone.complete(Unit)
                        synchronized(lock) {
                            if (tasks[id] === task) tasks.remove(id)
                        }
                    }
                    newTasks += task
                }
                newTasks.forEach { it.job.start() }
                revision++
                val currentRevision = revision
                batchJob?.cancel()
                batchPending = batchPending || (sceneChanged && tasks.isNotEmpty())
                if (batchPending) {
                    val pending = tasks.values.map { it.job }
                    batchJob = owner.launch(Dispatchers.Main.immediate) {
                        pending.joinAll()
                        currentCoroutineContext().ensureActive()
                        synchronized(lock) {
                            if (!closed && revision == currentRevision) {
                                batchPending = false
                                onBatchComplete?.invoke()
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun decodeAndNotify(task: DecodeTask, isThumbnail: Boolean): Int? {
        var result: SceneImageDecoder.DecodeResult? = null
        var published = false
        try {
            decodePermits.withPermit {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    // Acquire ownership inside IO. Prompt cancellation may discard
                    // withContext's return value after a synchronous decode finishes.
                    result = decodeImage(task.image, task.request, isThumbnail)
                }
            }
            currentCoroutineContext().ensureActive()
            val decoded = result ?: return null
            withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                synchronized(lock) {
                    if (closed || tasks[task.image.id] !== task) return@synchronized
                    val cached = cachedSources[task.image.id]
                    if (cached?.source == task.source && cached.level >= decoded.level) return@synchronized
                    val callback = onBitmapReady ?: return@synchronized
                    if (!callback(task.image, decoded.level, decoded.bitmap)) return@synchronized
                    published = true
                    if (!closed && tasks[task.image.id] === task) {
                        cachedSources[task.image.id] = CachedImage(task.source, decoded.level)
                    }
                }
            }
            return decoded.level
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Decode failed for ${task.image.name}", error)
            return null
        } finally {
            if (!published) result?.bitmap?.recycle()
        }
    }

    private fun imageWorldAabb(image: SceneImage): RectF {
        val hw = image.displaySize.width * image.scale / 2f
        val hh = image.displaySize.height * image.scale / 2f
        return RectF(image.center.x - hw, image.center.y - hh, image.center.x + hw, image.center.y + hh)
    }

    private fun rectsOverlap(a: RectF, b: RectF): Boolean =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top

    private fun expandedRect(rect: RectF, marginFraction: Float): RectF {
        val dx = rect.width() * marginFraction
        val dy = rect.height() * marginFraction
        return RectF(rect.left - dx, rect.top - dy, rect.right + dx, rect.bottom + dy)
    }

    private fun pickLevelForDisplaySize(targetSide: Int, maxLevel: Int): Int {
        if (maxLevel >= SceneImageDecoder.ORIGINAL_LEVEL) return SceneImageDecoder.ORIGINAL_LEVEL
        val cappedMaxLevel = maxLevel.coerceIn(0, SceneImageDecoder.DECODE_LADDER.lastIndex)
        for (i in 0..cappedMaxLevel) {
            if (SceneImageDecoder.DECODE_LADDER[i] >= targetSide) return i
        }
        return cappedMaxLevel
    }
}
