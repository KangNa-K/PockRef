package com.pockref.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.Build
import android.util.Log
import androidx.core.graphics.scale
import com.pockref.app.model.SceneImage
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.WeakHashMap

/**
 * Canvas LOD decoding and bounded original-pixel region decoding.
 * Encoded file ranges are opened independently for every decode pass.
 * Bounded LODs use a disk cache keyed by their encoded source identity.
 */
class SceneImageDecoder(
    private var cacheDir: File?,
) {
    var coreDecodeLevelPlanner: ((Int, Int, () -> Int) -> Int)? = null

    /**
     * Set or update the cache directory. Called by PurSceneCodec.initCacheDir()
     * once the Android Context is available.
     */
    fun setCacheDir(dir: File) {
        cacheDir = dir
    }

    companion object {
        private const val TAG = "SceneImageDecoder"

        // Decode ladder: for a given display-size bucket, decode at this
        // pixel count. Ordered from smallest to largest. The decoder picks
        // the smallest bucket where the decoded image is ≥ the requested
        // display size (after inSampleSize rounding).
        val DECODE_LADDER = intArrayOf(
            128,    // far zoomed out — barely visible
            256,    // thumbnail — default "at rest" view
            512,    // medium zoom
            1024,   // close zoom
            2048,   // pixel-perfect on most phones
            4096,   // ultra-zoom / tablet
        )

        const val ORIGINAL_LEVEL = 6

        // Maximum inSampleSize. Beyond this the quality loss is unacceptable;
        // we'd rather OOM and retry at a higher level than return a 4×4 blob.
        private const val MAX_SAMPLE_SIZE = 32

        // Disk cache version. Bump when the decode ladder changes or the
        // cache format changes — old entries will be evicted naturally.
        // V_NOW: bumped from 1 → 2 because earlier versions of this code
        // accidentally cached "valid-format but all-zero-pixel" bitmaps
        // produced by BitmapRegionDecoder on Samsung devices. Those
        // WebP entries decode cleanly back to all-gray bitmaps on the
        // next open, masking the real fallback decode and showing
        // uniform gray placeholders for every image. Version 2 makes
        // the existing v1 cache entries invisible (different key) and
        // [DiskThumbnailCache.init] cleans the orphaned files on first
        // construction of the new cache.
        private const val DISK_CACHE_VERSION = 4
        private const val DISK_CACHE_DIR = "image_decode_cache"
        private const val DISK_CACHE_MAX_BYTES = 64L * 1024 * 1024 // 64MB
        private const val ORIGINAL_SAMPLE_TILE_EDGE = 256
        private const val ORIGINAL_SAMPLE_CACHE_TILES = 6
    }

    // ── File reference management ──────────────────────────────────

    // Only old offset-only callers need a current-scene fallback. Published
    // scenes carry their own source path and never depend on this binding.
    @Volatile
    private var sourceFile: File? = null
    private val legacySources = WeakHashMap<SceneImage, File>()

    /**
     * Call after successfully parsing a .pur file for offset-only callers.
     */
    fun setSourceFile(file: File) {
        release()
        sourceFile = file.absoluteFile
    }

    /**
     * Clear the fallback scene binding and decoded resources.
     */
    fun release() {
        sourceFile = null
        synchronized(originalSampleTiles) {
            originalSampleTiles.values.forEach { it.recycle() }
            originalSampleTiles.clear()
        }
    }

    private data class OriginalSampleTileKey(
        val imageId: String,
        val sourceIdentity: String,
        val column: Int,
        val row: Int,
    )

    private val originalSampleTiles = LinkedHashMap<OriginalSampleTileKey, Bitmap>(
        ORIGINAL_SAMPLE_CACHE_TILES,
        0.75f,
        true,
    )

    private fun decodeWithRegionDecoder(
        image: SceneImage,
        decode: (BitmapRegionDecoder) -> Bitmap?,
    ): Bitmap? {
        return try {
            ImageSourceReader.open(bindSource(image))?.buffered()?.use { stream ->
                @Suppress("DEPRECATION")
                val decoder = BitmapRegionDecoder.newInstance(stream, false) ?: return@use null
                try {
                    decode(decoder)
                } finally {
                    decoder.recycle()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Region decode failed for ${image.name}", e)
            null
        }
    }

    // ── Disk cache ─────────────────────────────────────────────────

    private val diskCache: DiskThumbnailCache by lazy {
        val dir = cacheDir ?: throw IllegalStateException(
            "SceneImageDecoder.cacheDir not set. Call setCacheDir() before decoding."
        )
        DiskThumbnailCache(File(dir, DISK_CACHE_DIR), DISK_CACHE_MAX_BYTES)
    }

    /**
     * Read raw image bytes from the source file. Used by export/crop paths
     * that need the full uncompressed bytes, not a decoded Bitmap.
     */
    fun readImageBytes(offset: Int, length: Int): ByteArray? {
        val file = sourceFile ?: return null
        return try {
            ImageSourceReader.read(file, offset.toLong(), length.toLong())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read image bytes at offset=$offset length=$length", e)
            null
        }
    }

    fun readImageBytes(image: SceneImage): ByteArray? = try {
        ImageSourceReader.read(bindSource(image))
    } catch (error: Exception) {
        Log.w(TAG, "Failed to read image source for ${image.name}", error)
        null
    }

    fun openImageInputStream(image: SceneImage): InputStream? = try {
        ImageSourceReader.open(bindSource(image))
    } catch (error: Exception) {
        Log.w(TAG, "Failed to open image source for ${image.name}", error)
        null
    }

    private fun bindSource(image: SceneImage): SceneImage {
        if (image.sourcePath != null || image.imageBytes.isNotEmpty()) return image
        val boundFile = synchronized(legacySources) {
            legacySources[image] ?: sourceFile?.also { legacySources[image] = it }
        }
        return ImageSourceReader.bind(image, boundFile)
    }

    // ── Public decode API ──────────────────────────────────────────

    /**
     * Decode result. The [level] indicates which rung of the decode ladder
     * was used; callers can decide whether a re-decode at a higher level
     * is warranted based on the current zoom.
     */
    data class DecodeResult(
        val bitmap: Bitmap,
        val level: Int,       // from DECODE_LADDER
        val fromDiskCache: Boolean,
    )

    /**
     * Decode an image at the most appropriate level for the given display size.
     *
     * @param displayWidth  The pixel width the image will be drawn at on screen.
     * @param displayHeight The pixel height the image will be drawn at on screen.
     * @param maxLevel      Maximum decode level (index into DECODE_LADDER).
     *                      Use 0 for thumbnail-only, DECODE_LADDER.lastIndex for full.
     * @return The decoded bitmap, or null if decoding failed.
     */
    fun decode(
        image: SceneImage,
        displayWidth: Int,
        displayHeight: Int,
        maxLevel: Int = DECODE_LADDER.lastIndex,
    ): DecodeResult? {
        val source = bindSource(image)
        val identity = sourceIdentity(source) ?: return null
        val targetSide = maxOf(displayWidth, displayHeight, 1)
        val level = pickDecodeLevel(targetSide, maxLevel)

        // 1. Check disk cache (bounded ladder levels only) — V_NOW: guarded
        // by `cacheDir != null` so the by-lazy `diskCache` initializer
        // doesn't throw when a SceneImageDecoder was constructed without
        // a cache dir (e.g. the fallback `SceneImageDecoder(null)` in
        // PockRefCanvas, or a secondary `PurSceneCodec` instance like
        // AutoSaveManager's that never calls `initCacheDir`). Without
        // this guard, the IllegalStateException was caught by
        // [ImageDecodePipeline.decodeAndNotify] and logged as a warning,
        // so the user saw a silent "decode failed → gray placeholder"
        // with no UI indication. Skipping the disk cache for these
        // decodes means we lose cross-session thumbnail reuse, but the
        // in-memory decode itself still works.
        if (source.sourcePath != null && ImageDiskCachePolicy.shouldCache(level) && cacheDir != null) {
            val diskKey = diskCacheKey(identity, level)
            diskCache.get(diskKey)?.let { cached ->
                return DecodeResult(cached, level, fromDiskCache = true)
            }
        }

        // 2. Decode
        val bitmap = if (source.sourcePath != null) {
            decodeFromFile(source, level, targetSide)
        } else if (source.imageBytes.isNotEmpty()) {
            decodeFromBytes(source, level, targetSide)
        } else {
            Log.w(TAG, "No data source for ${image.name}")
            return null
        }

        if (bitmap == null) {
            Log.w(TAG, "decode: bitmap is null for ${image.name}, source=$identity")
            return null
        }

        // 3. Write to disk cache (bounded ladder levels only) — same guard
        if (source.sourcePath != null && ImageDiskCachePolicy.shouldCache(level) && cacheDir != null) {
            val diskKey = diskCacheKey(identity, level)
            diskCache.put(diskKey, bitmap)
        }

        return DecodeResult(bitmap, level, fromDiskCache = false)
    }

    /**
     * Fast thumbnail-only decode. Used for the initial canvas fill where
     * we want every image visible ASAP, even at low quality.
     */
    fun decodeThumbnail(image: SceneImage): DecodeResult? {
        val source = bindSource(image)
        val identity = sourceIdentity(source) ?: return null
        // V_NOW: same cacheDir guard as [decode]. Skipping the disk
        // cache is acceptable here — the in-memory decode at level 1
        // (256px) is the common case for the initial canvas fill, and
        // the disk cache is purely a "second open is instant"
        // optimization.
        if (source.sourcePath != null && cacheDir != null) {
            val diskKey = diskCacheKey(identity, 1) // level 1 = 256px
            diskCache.get(diskKey)?.let { cached ->
                return DecodeResult(cached, 1, fromDiskCache = true)
            }
            // Level 0 (128px) disk cache as fallback
            val diskKey0 = diskCacheKey(identity, 0)
            diskCache.get(diskKey0)?.let { cached ->
                return DecodeResult(cached, 0, fromDiskCache = true)
            }
        }
        return decode(source, 256, 256, maxLevel = 1)
    }

    /**
     * Decodes one bounded full-resolution source region for the HD tile layer
     * or canvas export. With [sourcePad] greater than zero, the decoded region
     * includes that many extra source pixels on each side while [request] still
     * describes the interior region; callers draw only the interior so adjacent
     * export tiles share edge pixels instead of showing filtering seams.
     */
    internal fun decodeTile(
        image: SceneImage,
        request: ImageTileRequest,
        sourcePad: Int = 0,
    ): Bitmap? {
        if (request.sourceWidth !in 1..ImageTilePlanner.TILE_EDGE_PX ||
            request.sourceHeight !in 1..ImageTilePlanner.TILE_EDGE_PX
        ) {
            return null
        }
        return decodeWithRegionDecoder(image) { decoder ->
            val pad = sourcePad.coerceAtLeast(0)
            val sourceRight = request.sourceLeft + request.sourceWidth
            val sourceBottom = request.sourceTop + request.sourceHeight
            if (request.sourceLeft < 0 || request.sourceTop < 0 ||
                sourceRight > decoder.width || sourceBottom > decoder.height
            ) {
                null
            } else {
                val left = (request.sourceLeft - pad).coerceAtLeast(0)
                val top = (request.sourceTop - pad).coerceAtLeast(0)
                val right = (sourceRight + pad).coerceAtMost(decoder.width)
                val bottom = (sourceBottom + pad).coerceAtMost(decoder.height)
                decoder.decodeRegion(
                    Rect(left, top, right, bottom),
                    BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inMutable = false
                    },
                )
            }
        }
    }

    /** Reads one exact pixel from the original source, never from a display LOD. */
    internal fun sampleOriginalPixel(image: SceneImage, sourceX: Int, sourceY: Int): Int? {
        if (sourceX !in 0 until image.intrinsicWidth || sourceY !in 0 until image.intrinsicHeight) {
            return null
        }
        if (image.mimeType.equals("image/gif", ignoreCase = true)) return null

        val column = sourceX / ORIGINAL_SAMPLE_TILE_EDGE
        val row = sourceY / ORIGINAL_SAMPLE_TILE_EDGE
        val source = bindSource(image)
        val sourceIdentity = sourceIdentity(source) ?: return null
        val key = OriginalSampleTileKey(
            imageId = image.id,
            sourceIdentity = sourceIdentity,
            column = column,
            row = row,
        )
        synchronized(originalSampleTiles) {
            val cached = originalSampleTiles[key]
            if (cached != null && !cached.isRecycled) {
                return cached.getPixel(sourceX % ORIGINAL_SAMPLE_TILE_EDGE, sourceY % ORIGINAL_SAMPLE_TILE_EDGE)
            }
            if (cached != null) originalSampleTiles.remove(key)
        }

        val tile = decodeOriginalSampleTile(source, column, row) ?: return null
        synchronized(originalSampleTiles) {
            val existing = originalSampleTiles[key]
            if (existing != null && !existing.isRecycled) {
                tile.recycle()
                return existing.getPixel(sourceX % ORIGINAL_SAMPLE_TILE_EDGE, sourceY % ORIGINAL_SAMPLE_TILE_EDGE)
            }
            originalSampleTiles[key] = tile
            while (originalSampleTiles.size > ORIGINAL_SAMPLE_CACHE_TILES) {
                val eldest = originalSampleTiles.entries.iterator().next()
                originalSampleTiles.remove(eldest.key)
                if (!eldest.value.isRecycled) eldest.value.recycle()
            }
            return tile.getPixel(sourceX % ORIGINAL_SAMPLE_TILE_EDGE, sourceY % ORIGINAL_SAMPLE_TILE_EDGE)
        }
    }

    private fun decodeOriginalSampleTile(image: SceneImage, column: Int, row: Int): Bitmap? {
        val left = column * ORIGINAL_SAMPLE_TILE_EDGE
        val top = row * ORIGINAL_SAMPLE_TILE_EDGE
        return decodeWithRegionDecoder(image) { decoder ->
            if (left >= decoder.width || top >= decoder.height ||
                decoder.width != image.intrinsicWidth || decoder.height != image.intrinsicHeight
            ) {
                null
            } else {
                decoder.decodeRegion(
                    Rect(
                        left,
                        top,
                        minOf(left + ORIGINAL_SAMPLE_TILE_EDGE, decoder.width),
                        minOf(top + ORIGINAL_SAMPLE_TILE_EDGE, decoder.height),
                    ),
                    BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inMutable = false
                    },
                )
            }
        }
    }

    // ── Internal decode paths ──────────────────────────────────────

    private fun decodeFromBytes(image: SceneImage, level: Int, requestedSide: Int): Bitmap? {
        val targetSide = targetSideForLevel(level, requestedSide)
        return decodeSampledBitmap(image.imageBytes, targetSide, targetSide)
    }

    private fun decodeFromFile(image: SceneImage, level: Int, requestedSide: Int): Bitmap? {
        // Whole-image BitmapRegionDecoder ignored sampling and produced blank
        // pixels on Samsung devices. Keep ordinary LODs on BitmapFactory.
        return decodeFromFileStream(image, targetSideForLevel(level, requestedSide))
    }

    /** Sample encoded file ranges through fresh bounded streams for each decode pass. */
    private fun decodeFromFileStream(image: SceneImage, targetSide: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            decodeSourceStream(image, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return readImageBytes(image)?.let { decodeWithImageDecoder(it, targetSide) }
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, targetSide, targetSide)
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            val decoded = try {
                decodeSourceStream(image, options)
            } catch (error: OutOfMemoryError) {
                Log.w(TAG, "OOM decoding ${image.name}, retrying with 2x sample", error)
                options.inSampleSize *= 2
                decodeSourceStream(image, options)
            } ?: return readImageBytes(image)?.let { decodeWithImageDecoder(it, targetSide) }
            limitBitmapSize(decoded, targetSide)
        } catch (error: Exception) {
            Log.w(TAG, "File source decode failed for ${image.name}", error)
            null
        }
    }

    private fun decodeSourceStream(image: SceneImage, options: BitmapFactory.Options): Bitmap? =
        ImageSourceReader.open(image)?.buffered()?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        }

    private fun limitBitmapSize(bitmap: Bitmap, targetLongEdge: Int): Bitmap {
        val longSide = maxOf(bitmap.width, bitmap.height)
        if (longSide <= targetLongEdge) return bitmap
        val scale = targetLongEdge.toFloat() / longSide.toFloat()
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return bitmap.scale(width, height, filter = true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    // ── Decode ladder logic ────────────────────────────────────────

    private fun pickDecodeLevel(targetSide: Int, maxLevel: Int): Int {
        return coreDecodeLevelPlanner?.invoke(targetSide, maxLevel) {
            pickKotlinDecodeLevel(targetSide, maxLevel)
        } ?: pickKotlinDecodeLevel(targetSide, maxLevel)
    }

    private fun pickKotlinDecodeLevel(targetSide: Int, maxLevel: Int): Int {
        if (maxLevel >= ORIGINAL_LEVEL) return ORIGINAL_LEVEL
        // Pick the smallest ladder rung whose decoded size is >= targetSide
        // (after inSampleSize rounding). In practice, since inSampleSize
        // rounds down to power-of-2, a 2000px image decoded at level 1 (256)
        // with sampleSize=8 yields 250px, which is "close enough" to 256.
        // We don't need to be exact — the draw path scales to fit anyway.
        for (i in 0..maxLevel.coerceAtMost(DECODE_LADDER.lastIndex)) {
            if (DECODE_LADDER[i] >= targetSide) return i
        }
        return maxLevel.coerceAtMost(DECODE_LADDER.lastIndex)
    }

    private fun targetSideForLevel(level: Int, requestedSide: Int): Int =
        if (level == ORIGINAL_LEVEL) {
            requestedSide
        } else {
            DECODE_LADDER[level.coerceIn(DECODE_LADDER.indices)]
        }

    // ── Disk cache key ─────────────────────────────────────────────

    private fun diskCacheKey(sourceIdentity: String, level: Int): String =
        "v${DISK_CACHE_VERSION}_${sourceIdentity}_$level"

    private fun sourceIdentity(image: SceneImage): String? = try {
        ImageSourceReader.identity(image)
    } catch (error: Exception) {
        Log.w(TAG, "Invalid image source for ${image.name}", error)
        null
    }

    // ── Shared helpers ─────────────────────────────────────────────

    /** Applies the LOD size limit even when a vendor codec ignores inSampleSize. */
    private fun decodeSampledBitmap(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val targetLongEdge = maxOf(reqWidth, reqHeight)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return decodeWithImageDecoder(bytes, targetLongEdge)
        }
        val sample = calculateSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (oom: OutOfMemoryError) {
            // V_NOW (e4b2b31 didn't touch this path because the
            // first OOM retry with sample*2 was already here; the
            // new force-scale fix below catches the case where
            // inSampleSize is silently ignored, which the OOM
            // retry would NOT catch — OOM only fires on a real
            // allocation failure, not on a 1:1 decode that
            // succeeds because the heap happens to have the room).
            Log.w(TAG, "OOM decoding, retrying with 2x sample")
            opts.inSampleSize = sample * 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } ?: return decodeWithImageDecoder(bytes, targetLongEdge)

        return limitBitmapSize(decoded, targetLongEdge)
    }

    /**
     * BitmapFactory and ImageDecoder share most codecs, but Android vendor
     * builds can route them through different allocation paths. In particular,
     * Xiaomi Android 16 devices can return null from BitmapFactory for an
     * otherwise readable image and log `... image decoder ... unimplemented`.
     */
    private fun decodeWithImageDecoder(bytes: ByteArray, targetLongEdge: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
                val sourceLongEdge = maxOf(info.size.width, info.size.height)
                if (sourceLongEdge > targetLongEdge) {
                    val scale = targetLongEdge.toDouble() / sourceLongEdge.toDouble()
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1),
                    )
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "ImageDecoder fallback failed", error)
            null
        }
    }

    private fun calculateSampleSize(width: Int, height: Int, reqWidth: Int, reqHeight: Int): Int {
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtMost(MAX_SAMPLE_SIZE)
    }
}

// ── Disk LOD cache ─────────────────────────────────────────────────

/**
 * Simple file-based LRU cache for bounded decoded image levels.
 *
 * Layout: cacheDir/<hex-hash-of-key>.webp
 *
 * Uses WebP lossy for thumbnails — typically 2-5KB per 256px image,
 * vs 30-50KB for the equivalent PNG. Decoding WebP is fast on all
 * Android 5.0+ devices.
 *
 * Thread-safe. Eviction is lazy (on put when total size exceeds max).
 */
private class DiskThumbnailCache(
    private val cacheDir: File,
    private val maxBytes: Long,
) {
    private val indexFile = File(cacheDir, "index")
    // Map: key → (fileName, sizeBytes, lastAccessTime)
    private val index = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)
    private var totalSize = 0L

    private data class CacheEntry(val file: File, val size: Long, var lastAccess: Long)

    init {
        cacheDir.mkdirs()
        // V_NOW: one-time wipe of the old (v1) cache directory. The
        // earlier code path could have written WebP files whose
        // content decodes back to an all-zero-pixel bitmap — a
        // "valid" but useless entry that would shadow the real
        // fallback decode on the next open and show uniform gray
        // rectangles for every image. We use a marker file so the
        // wipe runs exactly once per device, not on every app
        // launch. Subsequent runs are no-ops.
        val marker = File(cacheDir, ".v2_migrated")
        if (!marker.exists()) {
            cacheDir.listFiles()?.forEach { it.delete() }
            marker.createNewFile()
        }
        loadIndex()
    }

    @Synchronized
    fun get(key: String): Bitmap? {
        val entry = index[key] ?: return null
        if (!entry.file.exists()) {
            index.remove(key)
            totalSize -= entry.size
            return null
        }
        entry.lastAccess = System.currentTimeMillis()
        return BitmapFactory.decodeFile(entry.file.absolutePath)
    }

    @Synchronized
    fun put(key: String, bitmap: Bitmap) {
        val fileName = thumbnailCacheFileName(key)
        val file = File(cacheDir, fileName)
        val size: Long
        try {
            file.outputStream().use { out ->
                val compressed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)
                } else {
                    @Suppress("DEPRECATION")
                    bitmap.compress(Bitmap.CompressFormat.WEBP, 80, out)
                }
                check(compressed) { "Thumbnail compression failed" }
            }
            size = file.length()
        } catch (e: Exception) {
            file.delete()
            return
        }

        // Remove old entry if overwriting
        index[key]?.let { old ->
            if (old.file.exists() && old.file != file) old.file.delete()
            totalSize -= old.size
        }

        index[key] = CacheEntry(file, size, System.currentTimeMillis())
        totalSize += size
        while (totalSize > maxBytes && index.isNotEmpty()) {
            val oldest = index.entries.first()
            oldest.value.file.delete()
            totalSize -= oldest.value.size
            index.remove(oldest.key)
        }
        saveIndex()
    }

    private fun loadIndex() {
        if (!indexFile.exists()) return
        try {
            indexFile.readLines().forEach { line ->
                val parts = line.split('\t')
                if (parts.size >= 3) {
                    val key = parts[0]
                    val file = File(cacheDir, parts[1])
                    val size = parts[2].toLongOrNull() ?: 0L
                    if (file.exists()) {
                        index[key] = CacheEntry(file, size, System.currentTimeMillis())
                        totalSize += size
                    }
                }
            }
        } catch (_: Exception) {
            // Corrupt index — start fresh
            index.clear()
            totalSize = 0
        }
    }

    private fun saveIndex() {
        try {
            indexFile.writeText(index.entries.joinToString("\n") { (key, entry) ->
                "$key\t${entry.file.name}\t${entry.size}"
            })
        } catch (_: Exception) {
            // Best effort — cache still works in-memory for this session
        }
    }
}

internal fun thumbnailCacheFileName(key: String): String =
    MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) } + ".webp"
