package com.pockref.app.data

import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Path
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.pockref.app.core.CoreSourceRef
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.ColorAdjust
import com.pockref.app.model.CropRect
import com.pockref.app.model.ImageAlignment
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.math.atan2
import kotlin.math.hypot

class PurSceneCodec {
    fun write(scene: PockRefScene, output: OutputStream) {
        val images = scene.images.sortedBy { it.zIndex }
        val models = PurModelResources.prepare(images) { _, image -> image.id }
        writeCustomScene(scene, images, models.metadata, output)
        if (models.sources.isNotEmpty()) {
            output.write(MODEL_RESOURCES_MAGIC)
            output.writeIntLe(models.sources.size)
            models.sources.forEach { (resource, source) ->
                output.writeStringUtf8(resource.hash)
                output.writeIntLe(resource.length.toInt())
                PurModelResources.verify(source, resource) { bytes, count -> output.write(bytes, 0, count) }
            }
        }
    }

    /** Encodes scene content for change detection using GLB descriptors in place of payloads. */
    internal fun writeForAutoSaveHash(scene: PockRefScene, output: OutputStream) {
        val images = scene.images.sortedBy { it.zIndex }
        val models = PurModelResources.prepare(images, reuseKnownHashesForChangeDetection = true) { _, image -> image.id }
        writeCustomScene(scene, images, models.metadata, output)
    }

    private fun writeCustomScene(
        scene: PockRefScene,
        images: List<SceneImage>,
        modelMetadata: JSONObject,
        output: OutputStream,
    ) {
        val hasModels = modelMetadata.length() > 0
        if (hasModels) {
            require(images.size <= 100_000 && images.map { it.id }.toSet().size == images.size) {
                "GLB 画板素材数量或 ID 无效"
            }
        }
        output.write(MAGIC)
        output.writeIntLe(if (hasModels) CUSTOM_MODEL_SCENE_VERSION else CUSTOM_SCENE_VERSION)
        output.writeStringUtf8(scene.name)
        output.writeLongLe(scene.backgroundColor.value.toLong())
        output.writeIntLe(images.size)
        images.forEach { image ->
            val imgBytes = resolveImageBytes(image)
            output.writeStringUtf8(image.id)
            output.writeStringUtf8(image.name)
            output.writeStringUtf8(image.mimeType)
            output.writeIntLe(imgBytes.size)
            output.write(imgBytes)
            output.writeIntLe(image.intrinsicWidth)
            output.writeIntLe(image.intrinsicHeight)
            output.writeFloatLe(image.center.x)
            output.writeFloatLe(image.center.y)
            output.writeFloatLe(image.displaySize.width)
            output.writeFloatLe(image.displaySize.height)
            output.writeFloatLe(image.colorAdjust.brightness)
            output.writeFloatLe(image.colorAdjust.contrast)
            output.writeFloatLe(image.colorAdjust.saturation)
            output.writeFloatLe(image.rotationDegrees)
            output.writeFloatLe(image.scale)
            output.writeBooleanByte(image.flipX)
            output.writeBooleanByte(image.flipY)
            output.writeIntLe(image.zIndex)
            // V2 fields: locked + cropRect
            output.writeBooleanByte(image.locked)
            val crop = image.cropRect
            output.writeBooleanByte(crop != null)
            if (crop != null) {
                output.writeFloatLe(crop.left)
                output.writeFloatLe(crop.top)
                output.writeFloatLe(crop.right)
                output.writeFloatLe(crop.bottom)
            }
            output.writeBooleanByte(image.showsOriginalResolution)
            output.writeIntLe(image.posterizeLevels?.toSupportedPosterizeLevel() ?: 0)
        }
        output.writeMarkupBlock(scene)
        output.writeSceneSettingsBlock(scene)
        // The private checkpoint format carries both group flags.  Keep the
        // legacy desktop metadata block below on its original one-byte shape.
        output.writeSceneGroupsBlock(scene.groups, includeMovesAsUnit = true)
        output.writeStringUtf8(SharedMarkupCodec.metadata(
            scene.markupStrokes,
            scene.markupTexts,
            scene.markupSourceMetadata,
            scene.markupLayers,
            scene.activeMarkupLayerId,
            scene.watermark,
        ).apply {
            remove(PurModelResources.METADATA_KEY)
            if (hasModels) put(PurModelResources.METADATA_KEY, modelMetadata)
        }.toString())
    }

    /** Write the native PureRef 2.x container, including native group membership. */
    fun writePureRefCompatible(scene: PockRefScene, output: OutputStream, workDir: File) {
        require(scene.markupCompatibilityWarning == null) { scene.markupCompatibilityWarning.orEmpty() }
        PurV2SceneWriter(workDir, ::resolveImageBytes).write(scene, output)
    }

    private data class LegacySceneExtension(
        val defaultSpacing: Size2D = Size2D(8f, 8f),
        val defaultAlignment: ImageAlignment = ImageAlignment.CENTER,
        val markupStrokes: List<CanvasMarkupStroke> = emptyList(),
        val markupTexts: List<CanvasMarkupText> = emptyList(),
        val originalResolutionImageIndexes: Set<Int> = emptySet(),
        val imageStates: List<LegacyImageState> = emptyList(),
        val groups: List<SceneGroup> = emptyList(),
    )

    private data class LegacyImageState(
        val legacyIndex: Int,
        val center: Offset,
        val displaySize: Size2D,
        val colorAdjust: ColorAdjust,
        val posterizeLevels: Int?,
        val rotationDegrees: Float,
        val scale: Float,
        val flipX: Boolean,
        val flipY: Boolean,
        val zIndex: Int,
        val locked: Boolean,
        val cropRect: CropRect?,
        val showsOriginalResolution: Boolean,
    )

    private fun OutputStream.writeSceneGroupsBlock(
        groups: List<SceneGroup>,
        legacyImageIds: Map<String, String>? = null,
        includeMovesAsUnit: Boolean = false,
    ) {
        val encodedGroups = groups.mapNotNull { group ->
            val imageIds = legacyImageIds?.let { idMap -> group.imageIds.mapNotNull(idMap::get) }
                ?: group.imageIds
            group to imageIds
        }.filter { (_, imageIds) -> imageIds.isNotEmpty() }
        write(SCENE_GROUPS_MAGIC)
        writeIntLe(encodedGroups.size)
        encodedGroups.forEach { (group, imageIds) ->
            writeStringUtf8(group.id)
            writeStringUtf8(group.name)
            writeIntLe(imageIds.size)
            imageIds.forEach { imageId -> writeStringUtf8(imageId) }
            writeLongLe(group.backgroundColor.value.toLong())
            writeFloatLe(group.backgroundOpacity)
            // Legacy desktop metadata has one group lock byte. The custom
            // checkpoint format appends the native move-mode bit in v6.
            writeBooleanByte(group.positionLocked)
            if (includeMovesAsUnit) writeBooleanByte(group.movesAsUnit)
        }
    }

    private fun OutputStream.writeMarkupBlock(scene: PockRefScene) {
        write(MARKUP_MAGIC)
        writeIntLe(scene.markupStrokes.size)
        scene.markupStrokes.forEach { stroke ->
            writeStringUtf8(stroke.id)
            writeLongLe(stroke.color.value.toLong())
            writeFloatLe(stroke.lineWidth)
            writeIntLe(stroke.points.size)
            stroke.points.forEach { point ->
                writeFloatLe(point.x)
                writeFloatLe(point.y)
            }
        }
        writeIntLe(scene.markupTexts.size)
        scene.markupTexts.forEach { text ->
            writeStringUtf8(text.id)
            writeStringUtf8(text.text)
            writeFloatLe(text.position.x)
            writeFloatLe(text.position.y)
            writeLongLe(text.color.value.toLong())
            writeFloatLe(text.fontSize)
        }
    }

    private fun OutputStream.writeSceneSettingsBlock(scene: PockRefScene) {
        write(SCENE_SETTINGS_MAGIC)
        writeFloatLe(scene.defaultSpacing.width)
        writeFloatLe(scene.defaultSpacing.height)
        writeIntLe(scene.defaultAlignment.ordinal)
    }

    private val purFileParser = PurFileParser()
    private val retainedSceneSources = linkedSetOf<File>()
    private var boundSourceFile: File? = null

    val imageDecoder = SceneImageDecoder(null /* cacheDir set lazily via initCacheDir */)

    private var _cacheDir: File? = null

    fun initCacheDir(cacheDir: File) {
        _cacheDir = cacheDir
        imageDecoder.setCacheDir(cacheDir)
    }

    val imageLazyLoader: PurFileParser get() = purFileParser

    private fun resolveImageBytes(image: SceneImage): ByteArray {
        return imageDecoder.readImageBytes(image)
            ?: error("Unable to read image data for ${image.name}")
    }

    @Synchronized
    fun read(input: InputStream): PockRefScene {
        val tempFile = File.createTempFile("pockref_input_", ".tmp", _cacheDir)
        var retained = false
        try {
            val copiedBytes = tempFile.outputStream().use { out -> input.copyTo(out, 65536) }
            require(copiedBytes > 0L) { "Input stream produced 0 bytes" }
            val scene = readFromFile(tempFile)
            retained = tempFile.absolutePath in sceneSourcePaths(scene)
            if (retained) retainedSceneSources.add(tempFile)
            return scene
        } finally {
            if (!retained) tempFile.delete()
        }
    }

    @Synchronized
    fun readFromFile(file: File): PockRefScene {
        release()
        val raf = RandomAccessFile(file, "r")
        try {
            val fileLen = raf.length()
            require(fileLen > 0L) { "Input file is empty" }
            val headerSize = minOf(fileLen, 108L).toInt()
            val header = ByteArray(headerSize)
            raf.readFully(header)

            if (header.hasPrefix(MAGIC)) {
                raf.seek(MAGIC.size.toLong())
                return bindLazySource(file, readCustomSceneFromFile(raf, fileLen, file))
            }

            if (looksLikeDesktopPur(raf, header)) {
                // A recognized scene must parse completely. Image-only recovery would
                // silently discard editable objects and permit overwriting the source.
                val scene = purFileParser.parseFromFile(file)
                val extendedScene = applyLegacySceneExtension(file, scene)
                return bindLazySource(file, extendedScene)
            }

            if (looksLikeLegacyPur(header)) {
                // For large files, skip the readAllBytes path entirely —
                // it causes OOM. Go straight to the streaming parser.
                if (fileLen > 100_000_000L) {
                    Log.i(TAG, "Large legacy file ($fileLen bytes), using streaming parser")
                    return try {
                        val scene = purFileParser.parseFromFile(file)
                        bindLazySource(file, applyLegacySceneExtension(file, scene))
                    } catch (e2: Exception) {
                        Log.w(TAG, "Desktop parser failed for large legacy file", e2)
                        throw e2
                    }
                }
                raf.seek(0)
                val allBytes = try {
                    readAllBytes(raf, fileLen)
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM reading $fileLen bytes for legacy parser; falling back", oom)
                    return try {
                        val scene = purFileParser.parseFromFile(file)
                        bindLazySource(file, applyLegacySceneExtension(file, scene))
                    } catch (e2: Exception) {
                        Log.w(TAG, "Desktop parser also failed for large file", e2)
                        throw oom
                    }
                }
                try {
                    return applyLegacySceneExtension(file, readLegacyPurScene(allBytes))
                } catch (e: Exception) {
                    Log.w(TAG, "Legacy parser failed, trying desktop parser", e)
                    try {
                        val scene = purFileParser.parseFromFile(file)
                        return bindLazySource(file, applyLegacySceneExtension(file, scene))
                    } catch (e2: Exception) {
                        Log.w(TAG, "Desktop parser also failed", e2)
                        throw e
                    }
                }
            }

            Log.w(TAG, "All format detection methods failed, trying parseFromFile fallback")
            try {
                val scene = purFileParser.parseFromFile(file)
                return bindLazySource(file, applyLegacySceneExtension(file, scene))
            } catch (e: Exception) {
                Log.e(TAG, "parseFromFile fallback also failed", e)
                tryReadEmbeddedImagesFallback(file, fileLen)?.let { return it }
                val hexDump = header.take(32).joinToString(" ") { "%02x".format(it) }
                error("Unsupported file header: $hexDump (file size: $fileLen bytes)")
            }
        } catch (error: Throwable) {
            release()
            throw error
        } finally {
            raf.close()
        }
    }

    private fun bindLazySource(originalFile: File, scene: PockRefScene): PockRefScene {
        val parserSource = purFileParser.lazySourceFile
        val source = if (parserSource != null && scene.images.any {
                it.sourcePath == parserSource.absolutePath ||
                    it.model3D?.source?.path == parserSource.absolutePath ||
                    (it.sourcePath == null && it.imageBytes.isEmpty() &&
                        it.imageByteOffset >= 0 && it.imageByteLength > 0)
            }
        ) {
            // The parser deletes its temp paths on release. Transfer its image blob
            // to a new path before publishing references, preserving lazy I/O for
            // undo snapshots and in-flight saves after the next scene is opened.
            val retained = File.createTempFile("pockref_source_", ".bin", parserSource.parentFile)
            if (!parserSource.renameTo(retained)) {
                retained.delete()
                error("Unable to retain scene image source")
            }
            retained
        } else {
            parserSource ?: originalFile
        }
        try {
            purFileParser.bindSourceFile(source)
            imageDecoder.setSourceFile(source)
            boundSourceFile = source
            val boundScene = scene.copy(images = scene.images.map { image ->
                val referenced = if (parserSource != null && image.sourcePath == parserSource.absolutePath) {
                    image.copy(sourcePath = source.absolutePath)
                } else {
                    ImageSourceReader.bind(image, source)
                }
                // Validate before publishing any references to the retained blob.
                if (referenced.sourcePath != null) ImageSourceReader.open(referenced)?.close()
                val model = referenced.model3D
                if (model != null && model.source.path == parserSource?.absolutePath) {
                    referenced.copy(model3D = model.copy(source = model.source.copy(path = source.absolutePath)))
                } else {
                    referenced
                }
            })
            if (source != parserSource && source != originalFile) retainedSceneSources.add(source)
            return boundScene
        } catch (error: Throwable) {
            release()
            if (source != parserSource && source != originalFile) source.delete()
            throw error
        }
    }

    private fun readAllBytes(raf: RandomAccessFile, fileLen: Long): ByteArray {
        require(fileLen <= Int.MAX_VALUE) { "File too large to read eagerly: $fileLen bytes" }
        val bytes = ByteArray(fileLen.toInt())
        raf.seek(0)
        raf.readFully(bytes)
        return bytes
    }

    private fun applyLegacySceneExtension(file: File, scene: PockRefScene): PockRefScene {
        val extension = readLegacySceneExtensionFromFile(file)
        val backgroundColor = readLegacyBackgroundColorFromFile(file)
        val iosMetadata = readIosLegacyMarkupMetadata(file, purFileParser)
        val shared = iosMetadata?.let(SharedMarkupCodec::decode)
        if (extension == null && backgroundColor == null && iosMetadata == null) return scene
        val imageStatesByLegacyIndex = extension?.imageStates
            ?.associateBy { it.legacyIndex }
            .orEmpty()
        return scene.copy(
            images = scene.images.mapIndexed { index, image ->
                val legacyIndex = image.id.toIntOrNull() ?: index
                val state = imageStatesByLegacyIndex[legacyIndex]
                when {
                    state != null -> image.copy(
                        center = state.center,
                        displaySize = state.displaySize,
                        colorAdjust = state.colorAdjust,
                        posterizeLevels = state.posterizeLevels,
                        rotationDegrees = state.rotationDegrees,
                        scale = state.scale,
                        flipX = state.flipX,
                        flipY = state.flipY,
                        zIndex = state.zIndex,
                        locked = state.locked,
                        cropRect = state.cropRect,
                        showsOriginalResolution = state.showsOriginalResolution,
                    )
                    extension != null -> image.copy(
                        showsOriginalResolution = legacyIndex in extension.originalResolutionImageIndexes,
                    )
                    else -> image
                }
            },
            defaultSpacing = extension?.defaultSpacing ?: scene.defaultSpacing,
            defaultAlignment = extension?.defaultAlignment ?: scene.defaultAlignment,
            markupStrokes = shared?.strokes ?: extension?.markupStrokes ?: scene.markupStrokes,
            markupTexts = shared?.texts ?: extension?.markupTexts ?: scene.markupTexts,
            markupSourceMetadata = iosMetadata?.toString() ?: scene.markupSourceMetadata,
            markupCompatibilityWarning = shared?.warning ?: scene.markupCompatibilityWarning,
            groups = extension?.groups ?: scene.groups,
            backgroundColor = backgroundColor ?: scene.backgroundColor,
            backgroundColorIsPersisted = backgroundColor != null || scene.backgroundColorIsPersisted,
        )
    }

    private fun readLegacyBackgroundColorFromFile(file: File): Color? = runCatching {
        if (file.length() < LEGACY_BACKGROUND_TRAILER_SIZE) return@runCatching null
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(file.length() - LEGACY_BACKGROUND_TRAILER_SIZE)
            val marker = ByteArray(LEGACY_BACKGROUND_TRAILER_MAGIC.size)
            raf.readFully(marker)
            if (!marker.contentEquals(LEGACY_BACKGROUND_TRAILER_MAGIC)) {
                null
            } else {
                Color(raf.readLong().toULong())
            }
        }
    }.getOrNull()

    private fun readLegacySceneExtensionFromFile(file: File): LegacySceneExtension? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 224L) return@runCatching null
            val header = ByteArray(minOf(fileLen, 224L).toInt())
            raf.readFully(header)
            val parsedHeader = purFileParser.parseHeader(header)
            val indexOffset = parsedHeader.sqliteOffset
            if (indexOffset <= 0L || indexOffset > fileLen) return@runCatching null
            if (parsedHeader.formatVersion.startsWith("2.")) return@runCatching null

            val imageCount = parsedHeader.numImages
            val extensionStart = if (imageCount == 0) {
                224L
            } else {
                val indexSize = (fileLen - indexOffset).toInt().coerceAtLeast(0)
                val entrySize = when {
                    imageCount > 0 && indexSize >= imageCount * 20 -> 20
                    imageCount > 0 && indexSize >= imageCount * 12 -> 12
                    else -> return@runCatching null
                }
                var maxImageEnd = 224L
                raf.seek(indexOffset)
                repeat(imageCount) {
                    if (entrySize == 20) {
                        raf.readIntBe()
                        raf.readLongBe()
                        val end = raf.readLongBe()
                        if (end > maxImageEnd) maxImageEnd = end
                    } else {
                        raf.readIntBe()
                        raf.readIntBe()
                        val end = raf.readIntBe().toLong()
                        if (end > maxImageEnd) maxImageEnd = end
                    }
                }
                maxImageEnd
            }

            if (extensionStart < 0L || extensionStart >= indexOffset) return@runCatching null
            val extensionLength = indexOffset - extensionStart
            if (extensionLength > Int.MAX_VALUE) return@runCatching null
            raf.seek(extensionStart)
            val bytes = ByteArray(extensionLength.toInt())
            raf.readFully(bytes)
            readLegacySceneExtensionFromSegment(
                bytes = bytes,
                imageCount = imageCount,
                baseOffset = extensionStart,
            )
        }
    }.getOrNull()

    private fun readLegacySceneExtensionFromSegment(
        bytes: ByteArray,
        imageCount: Int,
        baseOffset: Long,
    ): LegacySceneExtension? {
        var cursor = 0
        repeat(imageCount) {
            if (cursor + 8 > bytes.size) return null
            val endAddress = readLongBe(bytes, cursor)
            val next = (endAddress - baseOffset).toInt()
            if (next <= cursor || next > bytes.size) return null
            cursor = next
        }

        if (cursor + 4 > bytes.size) return null
        val nameByteLength = readIntBe(bytes, cursor)
        if (nameByteLength < 0 || cursor + 4 + nameByteLength > bytes.size) return null
        cursor += 4 + nameByteLength

        return readLegacySceneExtensionAt(bytes, cursor, bytes.size)?.first
    }

    private fun readLegacySceneExtensionAt(
        bytes: ByteArray,
        offset: Int,
        limit: Int,
    ): Pair<LegacySceneExtension, Int>? {
        if (offset + 4 > limit || limit > bytes.size) return null
        val metadataLen = readIntBe(bytes, offset)
        val payloadStart = offset + 4
        val payloadEnd = payloadStart + metadataLen
        if (metadataLen < SCENE_METADATA_PAYLOAD_SIZE || payloadEnd > limit) return null

        val payloadBuf = ByteBuffer.wrap(bytes, payloadStart, SCENE_METADATA_PAYLOAD_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
        val defaultSpacing = Size2D(
            width = payloadBuf.getDouble().toFloat(),
            height = payloadBuf.getDouble().toFloat(),
        )
        val alignmentOrdinal = payloadBuf.getInt()
        val defaultAlignment = ImageAlignment.entries.getOrNull(alignmentOrdinal)
            ?: ImageAlignment.CENTER

        val (markupStrokes, markupTexts) = if (payloadEnd - payloadStart > SCENE_METADATA_PAYLOAD_SIZE) {
            DataInputStream(
                ByteArrayInputStream(
                    bytes,
                    payloadStart + SCENE_METADATA_PAYLOAD_SIZE,
                    payloadEnd - payloadStart - SCENE_METADATA_PAYLOAD_SIZE,
                ),
            ).use { readMarkupTail(it) }
        } else {
            emptyList<CanvasMarkupStroke>() to emptyList()
        }
        val originalResolutionImageIndexes = readOriginalResolutionImageIndexes(
            bytes = bytes,
            payloadStart = payloadStart + SCENE_METADATA_PAYLOAD_SIZE,
            payloadEnd = payloadEnd,
        )
        val imageStates = readLegacyImageStates(
            bytes = bytes,
            payloadStart = payloadStart + SCENE_METADATA_PAYLOAD_SIZE,
            payloadEnd = payloadEnd,
        )
        val groups = readLegacySceneGroups(
            bytes = bytes,
            payloadStart = payloadStart + SCENE_METADATA_PAYLOAD_SIZE,
            payloadEnd = payloadEnd,
        )

        return LegacySceneExtension(
            defaultSpacing = defaultSpacing,
            defaultAlignment = defaultAlignment,
            markupStrokes = markupStrokes,
            markupTexts = markupTexts,
            originalResolutionImageIndexes = originalResolutionImageIndexes,
            imageStates = imageStates,
            groups = groups,
        ) to payloadEnd
    }

    private fun readLegacySceneGroups(
        bytes: ByteArray,
        payloadStart: Int,
        payloadEnd: Int,
    ): List<SceneGroup> {
        val headerSize = SCENE_GROUPS_MAGIC.size + Int.SIZE_BYTES
        if (payloadEnd - payloadStart < headerSize) return emptyList()
        for (offset in payloadStart..payloadEnd - headerSize) {
            if (!bytes.matchesAt(SCENE_GROUPS_MAGIC, offset)) continue
            val groups = runCatching {
                DataInputStream(
                    ByteArrayInputStream(bytes, offset + SCENE_GROUPS_MAGIC.size, payloadEnd - offset - SCENE_GROUPS_MAGIC.size),
                ).use { data ->
                    val count = data.readIntLe()
                    require(count in 0..10_000)
                    buildList(count) {
                        repeat(count) {
                            val id = data.readStringUtf8()
                            val name = data.readStringUtf8()
                            val memberCount = data.readIntLe()
                            require(memberCount in 1..10_000)
                            val imageIds = List(memberCount) { data.readStringUtf8() }
                            val color = Color(data.readLongLe().toULong())
                            val opacity = data.readFloatLe()
                            val locked = data.readBooleanByte()
                            require(opacity.isFinite())
                            add(
                                SceneGroup(
                                    id = id,
                                    name = name,
                                    imageIds = imageIds,
                                    backgroundColor = color,
                                    backgroundOpacity = opacity.coerceIn(0f, 1f),
                                    positionLocked = locked,
                                ),
                            )
                        }
                    }
                }
            }.getOrNull()
            if (groups != null) return groups
        }
        return emptyList()
    }

    private fun readOriginalResolutionImageIndexes(
        bytes: ByteArray,
        payloadStart: Int,
        payloadEnd: Int,
    ): Set<Int> {
        val headerSize = ORIGINAL_RESOLUTION_MAGIC.size + Int.SIZE_BYTES
        if (payloadEnd - payloadStart < headerSize) return emptySet()
        for (offset in payloadStart..payloadEnd - headerSize) {
            if (!bytes.matchesAt(ORIGINAL_RESOLUTION_MAGIC, offset)) continue
            val imageCount = readIntBe(bytes, offset + ORIGINAL_RESOLUTION_MAGIC.size)
            val flagsStart = offset + headerSize
            if (imageCount < 0 || flagsStart + imageCount > payloadEnd) return emptySet()
            return buildSet {
                repeat(imageCount) { index ->
                    if (bytes[flagsStart + index].toInt() != 0) add(index)
                }
            }
        }
        return emptySet()
    }

    private fun readLegacyImageStates(
        bytes: ByteArray,
        payloadStart: Int,
        payloadEnd: Int,
    ): List<LegacyImageState> {
        val headerSize = IMAGE_STATE_MAGIC.size + Int.SIZE_BYTES
        if (payloadEnd - payloadStart < headerSize) return emptyList()
        for (offset in payloadStart..payloadEnd - headerSize) {
            if (!bytes.matchesAt(IMAGE_STATE_MAGIC, offset)) continue
            val states = runCatching {
                DataInputStream(
                    ByteArrayInputStream(
                        bytes,
                        offset + IMAGE_STATE_MAGIC.size,
                        payloadEnd - offset - IMAGE_STATE_MAGIC.size,
                    ),
                ).use { data ->
                    val imageCount = data.readInt()
                    require(imageCount in 0..10_000) { "Invalid PockRef image-state count: $imageCount" }
                    buildList(imageCount) {
                        repeat(imageCount) {
                            val legacyIndex = data.readIntLe()
                            val center = Offset(data.readFloatLe(), data.readFloatLe())
                            val displaySize = Size2D(data.readFloatLe(), data.readFloatLe())
                            val colorAdjust = ColorAdjust(
                                brightness = data.readFloatLe(),
                                contrast = data.readFloatLe(),
                                saturation = data.readFloatLe(),
                            )
                            val posterizeLevels = data.readIntLe().toSupportedPosterizeLevel()
                            val rotationDegrees = data.readFloatLe()
                            val scale = data.readFloatLe()
                            val flipX = data.readBooleanByte()
                            val flipY = data.readBooleanByte()
                            val zIndex = data.readIntLe()
                            val locked = data.readBooleanByte()
                            val hasCrop = data.readBooleanByte()
                            val cropRect = if (hasCrop) {
                                CropRect(
                                    left = data.readFloatLe(),
                                    top = data.readFloatLe(),
                                    right = data.readFloatLe(),
                                    bottom = data.readFloatLe(),
                                )
                            } else {
                                null
                            }
                            val showsOriginalResolution = data.readBooleanByte()
                            require(
                                legacyIndex >= 0 &&
                                    center.x.isFinite() && center.y.isFinite() &&
                                    displaySize.width.isFinite() && displaySize.height.isFinite() &&
                                    displaySize.width > 0f && displaySize.height > 0f &&
                                    rotationDegrees.isFinite() && scale.isFinite() && scale > 0f,
                            ) { "Invalid PockRef image-state values" }
                            add(
                                LegacyImageState(
                                    legacyIndex = legacyIndex,
                                    center = center,
                                    displaySize = displaySize,
                                    colorAdjust = colorAdjust,
                                    posterizeLevels = posterizeLevels,
                                    rotationDegrees = rotationDegrees,
                                    scale = scale,
                                    flipX = flipX,
                                    flipY = flipY,
                                    zIndex = zIndex,
                                    locked = locked,
                                    cropRect = cropRect,
                                    showsOriginalResolution = showsOriginalResolution,
                                ),
                            )
                        }
                    }
                }
            }.getOrNull()
            if (states != null) return states
        }
        return emptyList()
    }

    private fun tryReadEmbeddedImagesFallback(file: File, fileLen: Long): PockRefScene? {
        if (fileLen <= 0L || fileLen > EMBEDDED_IMAGE_FALLBACK_MAX_BYTES) return null
        return runCatching {
            val bytes = file.readBytes()
            readEmbeddedImagesScene(bytes).takeIf { it.images.isNotEmpty() }
        }.onFailure {
            Log.w(TAG, "Embedded image fallback failed", it)
        }.getOrNull()
    }

    private fun looksLikeDesktopPur(raf: RandomAccessFile, header: ByteArray): Boolean {
        if (header.size < HEADER_MIN_SIZE) return false
        try {
            val parsedHeader = purFileParser.parseHeader(header)
            if (parsedHeader.formatVersion.startsWith("2.")
                && parsedHeader.sqliteOffset > 0 && parsedHeader.sqliteOffset < raf.length()
            ) {
                return true
            }
            if (parsedHeader.numImages > 0
                && parsedHeader.sqliteOffset > 0 && parsedHeader.sqliteOffset < raf.length()
            ) {
                val indexOffset = parsedHeader.sqliteOffset
                val indexSize = (raf.length() - indexOffset).toInt()
                val desktopEntrySize = 12
                val legacyEntrySize = 20
                val desktopEntries = indexSize / desktopEntrySize
                val legacyEntries = indexSize / legacyEntrySize
                val isLikelyDesktopV1 = if (desktopEntries > 0 && desktopEntries == parsedHeader.numImages) {
                    try {
                        raf.seek(indexOffset)
                        val firstEntry = ByteArray(desktopEntrySize)
                        raf.readFully(firstEntry)
                        val startOffset = readIntBe(firstEntry, 4)
                        val endOffset = readIntBe(firstEntry, 8)
                        startOffset > 0 && endOffset > startOffset && endOffset <= indexOffset
                    } catch (_: Exception) { false }
                } else false
                val isLikelyLegacyV1 = if (legacyEntries > 0 && legacyEntries == parsedHeader.numImages) {
                    try {
                        raf.seek(indexOffset)
                        val firstEntry = ByteArray(legacyEntrySize)
                        raf.readFully(firstEntry)
                        val startOffset = readLongBe(firstEntry, 4)
                        val endOffset = readLongBe(firstEntry, 12)
                        startOffset > 0 && endOffset > startOffset && endOffset <= indexOffset
                    } catch (_: Exception) { false }
                } else false
                if (isLikelyDesktopV1 || isLikelyLegacyV1) {
                    return true
                }
            }
        } catch (e: Exception) {
        }
        return false
    }

    private fun readCustomScene(bytes: ByteArray): PockRefScene {
        val data = DataInputStream(ByteArrayInputStream(bytes, MAGIC.size, bytes.size - MAGIC.size))
        val version = data.readIntLe()
        val name = data.readStringUtf8()
        val backgroundColor = Color(data.readLongLe().toULong())
        val imageCount = data.readIntLe()
        require(imageCount >= 0 && imageCount <= data.available()) { "Invalid image count: $imageCount" }
        val images = buildList {
            repeat(imageCount) {
                val base = SceneImage(
                    id = data.readStringUtf8(),
                    name = data.readStringUtf8(),
                    mimeType = data.readStringUtf8(),
                    imageBytes = data.readByteArray(),
                    intrinsicWidth = data.readIntLe(),
                    intrinsicHeight = data.readIntLe(),
                    center = Offset(data.readFloatLe(), data.readFloatLe()),
                    displaySize = Size2D(data.readFloatLe(), data.readFloatLe()),
                    colorAdjust = ColorAdjust(
                        brightness = data.readFloatLe(),
                        contrast = data.readFloatLe(),
                        saturation = data.readFloatLe(),
                    ),
                    rotationDegrees = data.readFloatLe(),
                    scale = data.readFloatLe(),
                    flipX = data.readBooleanByte(),
                    flipY = data.readBooleanByte(),
                    zIndex = data.readIntLe(),
                )
                // V2 fields: locked + cropRect. Version 1 files
                // don't have these — they default to false / null.
                val img = if (version >= 2) {
                    val locked = data.readBooleanByte()
                    val hasCrop = data.readBooleanByte()
                    val cropRect = if (hasCrop) {
                        CropRect(
                            left = data.readFloatLe(),
                            top = data.readFloatLe(),
                            right = data.readFloatLe(),
                            bottom = data.readFloatLe(),
                        )
                    } else null
                    base.copy(
                        locked = locked,
                        cropRect = cropRect,
                        showsOriginalResolution = if (version >= 3) data.readBooleanByte() else false,
                        posterizeLevels = if (version >= 4) {
                            data.readIntLe().toSupportedPosterizeLevel()
                        } else {
                            null
                        },
                    )
                } else {
                    base
                }
                add(img)
            }
        }
        val (markupStrokes, markupTexts) = readMarkupTail(data)
        val (defaultSpacing, defaultAlignment) = readSceneSettingsTail(data)
        val groups = if (version >= 5) readSceneGroupsTail(data, includeMovesAsUnit = version >= 6) else emptyList()
        val sharedMetadata = if (version >= 7) data.readStringUtf8() else null
        val shared = sharedMetadata?.let { SharedMarkupCodec.decode(org.json.JSONObject(it)) }
        return PockRefScene(
            version = version,
            name = name,
            backgroundColor = backgroundColor,
            backgroundColorIsPersisted = true,
            images = images,
            groups = groups,
            markupStrokes = shared?.strokes ?: markupStrokes,
            markupTexts = shared?.texts ?: markupTexts,
            markupSourceMetadata = sharedMetadata,
            markupLayers = shared?.layers ?: listOf(com.pockref.app.model.MarkupLayer()),
            activeMarkupLayerId = shared?.activeLayerId ?: com.pockref.app.model.MarkupDocument.DEFAULT_LAYER_ID,
            markupCompatibilityWarning = shared?.warning,
            watermark = shared?.watermark,
            defaultSpacing = defaultSpacing,
            defaultAlignment = defaultAlignment,
        )
    }

    private fun readCustomSceneFromFile(raf: RandomAccessFile, fileLen: Long, source: File): PockRefScene {
        val version = raf.readIntLe()
        require(version in 1..CUSTOM_MODEL_SCENE_VERSION) { "Unsupported custom scene version: $version" }
        val name = raf.readStringUtf8()
        val backgroundColor = Color(raf.readLongLe().toULong())
        val imageCount = raf.readIntLe()
        require(imageCount >= 0 && imageCount.toLong() <= fileLen - raf.filePointer) {
            "Invalid image count: $imageCount"
        }
        val images = buildList {
            repeat(imageCount) {
                val id = raf.readStringUtf8()
                val imageName = raf.readStringUtf8()
                val mimeType = raf.readStringUtf8()
                val imageLength = raf.readIntLe()
                require(imageLength >= 0) { "Negative image byte length for $imageName" }
                val imageOffset = raf.filePointer
                raf.skipFully(imageLength.toLong(), fileLen)
                val base = SceneImage(
                    id = id,
                    name = imageName,
                    mimeType = mimeType,
                    imageByteOffset = if (imageOffset <= Int.MAX_VALUE) imageOffset.toInt() else -1,
                    imageByteLength = imageLength,
                    sourcePath = source.absolutePath.takeIf { imageLength > 0 },
                    sourceOffset = imageOffset,
                    sourceLength = imageLength.toLong(),
                    intrinsicWidth = raf.readIntLe(),
                    intrinsicHeight = raf.readIntLe(),
                    center = Offset(raf.readFloatLe(), raf.readFloatLe()),
                    displaySize = Size2D(raf.readFloatLe(), raf.readFloatLe()),
                    colorAdjust = ColorAdjust(
                        brightness = raf.readFloatLe(),
                        contrast = raf.readFloatLe(),
                        saturation = raf.readFloatLe(),
                    ),
                    rotationDegrees = raf.readFloatLe(),
                    scale = raf.readFloatLe(),
                    flipX = raf.readBooleanByte(),
                    flipY = raf.readBooleanByte(),
                    zIndex = raf.readIntLe(),
                )
                val image = if (version >= 2) {
                    val locked = raf.readBooleanByte()
                    val hasCrop = raf.readBooleanByte()
                    val cropRect = if (hasCrop) {
                        CropRect(
                            left = raf.readFloatLe(),
                            top = raf.readFloatLe(),
                            right = raf.readFloatLe(),
                            bottom = raf.readFloatLe(),
                        )
                    } else {
                        null
                    }
                    base.copy(
                        locked = locked,
                        cropRect = cropRect,
                        showsOriginalResolution = if (version >= 3) raf.readBooleanByte() else false,
                        posterizeLevels = if (version >= 4) {
                            raf.readIntLe().toSupportedPosterizeLevel()
                        } else {
                            null
                        },
                    )
                } else {
                    base
                }
                add(image)
            }
        }
        val (markupStrokes, markupTexts) = readMarkupTail(raf, fileLen)
        val (defaultSpacing, defaultAlignment) = readSceneSettingsTail(raf, fileLen)
        val groups = if (version >= 5) {
            readSceneGroupsTail(raf, fileLen, includeMovesAsUnit = version >= 6)
        } else {
            emptyList()
        }
        val sharedMetadata = if (version >= 7) raf.readStringUtf8() else null
        val metadata = sharedMetadata?.let(::JSONObject)
        val shared = metadata?.let(SharedMarkupCodec::decode)
        val restoredImages = if (version == CUSTOM_MODEL_SCENE_VERSION) {
            val associations = requireNotNull(PurModelResources.metadata(metadata)) { "GLB 关联数据缺失" }
            val resources = readCustomModelResources(raf, source, fileLen, imageCount)
            val used = hashSetOf<PurModelResources.Resource>()
            PurModelResources.attach(images, associations) { resource ->
                used.add(resource)
                requireNotNull(resources[resource]) { "GLB 资源缺失" }
            }.also { restored ->
                require(used.size == resources.size && associations.length() == restored.count { it.model3D != null }) {
                    "GLB 关联数据无效"
                }
            }
        } else {
            images
        }
        return PockRefScene(
            version = version,
            name = name,
            backgroundColor = backgroundColor,
            backgroundColorIsPersisted = true,
            images = restoredImages,
            groups = groups,
            markupStrokes = shared?.strokes ?: markupStrokes,
            markupTexts = shared?.texts ?: markupTexts,
            markupSourceMetadata = sharedMetadata,
            markupLayers = shared?.layers ?: listOf(com.pockref.app.model.MarkupLayer()),
            activeMarkupLayerId = shared?.activeLayerId ?: com.pockref.app.model.MarkupDocument.DEFAULT_LAYER_ID,
            markupCompatibilityWarning = shared?.warning,
            watermark = shared?.watermark,
            defaultSpacing = defaultSpacing,
            defaultAlignment = defaultAlignment,
        )
    }

    private fun readCustomModelResources(
        raf: RandomAccessFile,
        file: File,
        fileLength: Long,
        imageCount: Int,
    ): Map<PurModelResources.Resource, CoreSourceRef> {
        val marker = ByteArray(MODEL_RESOURCES_MAGIC.size)
        raf.readFully(marker)
        require(marker.contentEquals(MODEL_RESOURCES_MAGIC)) { "GLB 资源块缺失" }
        val count = raf.readIntLe()
        require(count in 1..minOf(imageCount, 100_000)) { "GLB 资源数量无效" }
        val resources = buildMap {
            repeat(count) {
                val resource = PurModelResources.resource(raf.readStringUtf8(), raf.readIntLe().toLong())
                val offset = raf.filePointer
                raf.skipFully(resource.length, fileLength)
                require(resource !in this) { "GLB 资源重复" }
                put(resource, PurModelResources.verifiedSource(file, offset, resource))
            }
        }
        require(raf.filePointer == fileLength) { "GLB 资源块长度无效" }
        return resources
    }

    private fun readSceneSettingsTail(data: DataInputStream): Pair<Size2D, ImageAlignment> {
        if (data.available() < SCENE_SETTINGS_MAGIC.size + 12) {
            return Size2D(8f, 8f) to ImageAlignment.CENTER
        }
        val marker = ByteArray(SCENE_SETTINGS_MAGIC.size)
        data.readFully(marker)
        if (!marker.contentEquals(SCENE_SETTINGS_MAGIC)) {
            return Size2D(8f, 8f) to ImageAlignment.CENTER
        }
        val spacing = Size2D(data.readFloatLe(), data.readFloatLe())
        val alignment = ImageAlignment.entries.getOrNull(data.readIntLe()) ?: ImageAlignment.CENTER
        return spacing to alignment
    }

    private fun readSceneSettingsTail(raf: RandomAccessFile, fileLen: Long): Pair<Size2D, ImageAlignment> {
        if (fileLen - raf.filePointer < SCENE_SETTINGS_MAGIC.size + 12) {
            return Size2D(8f, 8f) to ImageAlignment.CENTER
        }
        val marker = ByteArray(SCENE_SETTINGS_MAGIC.size)
        raf.readFully(marker)
        if (!marker.contentEquals(SCENE_SETTINGS_MAGIC)) {
            return Size2D(8f, 8f) to ImageAlignment.CENTER
        }
        val spacing = Size2D(raf.readFloatLe(), raf.readFloatLe())
        val alignment = ImageAlignment.entries.getOrNull(raf.readIntLe()) ?: ImageAlignment.CENTER
        return spacing to alignment
    }

    private fun readSceneGroupsTail(
        data: DataInputStream,
        includeMovesAsUnit: Boolean,
    ): List<SceneGroup> {
        if (data.available() < SCENE_GROUPS_MAGIC.size + Int.SIZE_BYTES) return emptyList()
        val marker = ByteArray(SCENE_GROUPS_MAGIC.size)
        data.readFully(marker)
        if (!marker.contentEquals(SCENE_GROUPS_MAGIC)) return emptyList()
        return readSceneGroups(data, includeMovesAsUnit)
    }

    private fun readSceneGroupsTail(
        raf: RandomAccessFile,
        fileLen: Long,
        includeMovesAsUnit: Boolean,
    ): List<SceneGroup> {
        if (fileLen - raf.filePointer < SCENE_GROUPS_MAGIC.size + Int.SIZE_BYTES) return emptyList()
        val marker = ByteArray(SCENE_GROUPS_MAGIC.size)
        raf.readFully(marker)
        if (!marker.contentEquals(SCENE_GROUPS_MAGIC)) return emptyList()
        val count = raf.readIntLe()
        require(count in 0..10_000) { "Invalid scene group count: $count" }
        return buildList(count) {
            repeat(count) {
                val id = raf.readStringUtf8()
                val name = raf.readStringUtf8()
                val memberCount = raf.readIntLe()
                require(memberCount in 1..10_000) { "Invalid scene group member count: $memberCount" }
                val imageIds = List(memberCount) { raf.readStringUtf8() }
                val color = Color(raf.readLongLe().toULong())
                val opacity = raf.readFloatLe()
                val locked = raf.readBooleanByte()
                val movesAsUnit = if (includeMovesAsUnit) raf.readBooleanByte() else true
                require(opacity.isFinite()) { "Invalid scene group opacity" }
                add(
                    SceneGroup(
                        id = id,
                        name = name,
                        imageIds = imageIds,
                        backgroundColor = color,
                        backgroundOpacity = opacity.coerceIn(0f, 1f),
                        movesAsUnit = movesAsUnit,
                        positionLocked = locked,
                    ),
                )
            }
        }
    }

    private fun readSceneGroups(
        data: DataInputStream,
        includeMovesAsUnit: Boolean,
    ): List<SceneGroup> {
        val count = data.readIntLe()
        require(count in 0..10_000) { "Invalid scene group count: $count" }
        return buildList(count) {
            repeat(count) {
                val id = data.readStringUtf8()
                val name = data.readStringUtf8()
                val memberCount = data.readIntLe()
                require(memberCount in 1..10_000) { "Invalid scene group member count: $memberCount" }
                val imageIds = List(memberCount) { data.readStringUtf8() }
                val color = Color(data.readLongLe().toULong())
                val opacity = data.readFloatLe()
                val locked = data.readBooleanByte()
                val movesAsUnit = if (includeMovesAsUnit) data.readBooleanByte() else true
                require(opacity.isFinite()) { "Invalid scene group opacity" }
                add(
                    SceneGroup(
                        id = id,
                        name = name,
                        imageIds = imageIds,
                        backgroundColor = color,
                        backgroundOpacity = opacity.coerceIn(0f, 1f),
                        movesAsUnit = movesAsUnit,
                        positionLocked = locked,
                    ),
                )
            }
        }
    }

    private fun readMarkupTail(data: DataInputStream): Pair<List<CanvasMarkupStroke>, List<CanvasMarkupText>> {
        if (data.available() < MARKUP_MAGIC.size) return emptyList<CanvasMarkupStroke>() to emptyList()
        val marker = ByteArray(MARKUP_MAGIC.size)
        data.readFully(marker)
        if (!marker.contentEquals(MARKUP_MAGIC)) return emptyList<CanvasMarkupStroke>() to emptyList()
        val strokes = buildList {
            repeat(data.readIntLe().coerceAtLeast(0)) {
                val id = data.readStringUtf8()
                val color = Color(data.readLongLe().toULong())
                val lineWidth = data.readFloatLe()
                val pointCount = data.readIntLe().coerceAtLeast(0)
                val points = buildList(pointCount) {
                    repeat(pointCount) {
                        add(Offset(data.readFloatLe(), data.readFloatLe()))
                    }
                }
                add(CanvasMarkupStroke(id = id, color = color, lineWidth = lineWidth, points = points))
            }
        }
        val texts = buildList {
            repeat(data.readIntLe().coerceAtLeast(0)) {
                add(
                    CanvasMarkupText(
                        id = data.readStringUtf8(),
                        text = data.readStringUtf8(),
                        position = Offset(data.readFloatLe(), data.readFloatLe()),
                        color = Color(data.readLongLe().toULong()),
                        fontSize = data.readFloatLe(),
                    ),
                )
            }
        }
        return strokes to texts
    }

    private fun readMarkupTail(raf: RandomAccessFile, fileLen: Long): Pair<List<CanvasMarkupStroke>, List<CanvasMarkupText>> {
        if (fileLen - raf.filePointer < MARKUP_MAGIC.size) return emptyList<CanvasMarkupStroke>() to emptyList()
        val marker = ByteArray(MARKUP_MAGIC.size)
        raf.readFully(marker)
        if (!marker.contentEquals(MARKUP_MAGIC)) return emptyList<CanvasMarkupStroke>() to emptyList()
        val strokes = buildList {
            repeat(raf.readIntLe().coerceAtLeast(0)) {
                val id = raf.readStringUtf8()
                val color = Color(raf.readLongLe().toULong())
                val lineWidth = raf.readFloatLe()
                val pointCount = raf.readIntLe().coerceAtLeast(0)
                val points = buildList(pointCount) {
                    repeat(pointCount) {
                        add(Offset(raf.readFloatLe(), raf.readFloatLe()))
                    }
                }
                add(CanvasMarkupStroke(id = id, color = color, lineWidth = lineWidth, points = points))
            }
        }
        val texts = buildList {
            repeat(raf.readIntLe().coerceAtLeast(0)) {
                add(
                    CanvasMarkupText(
                        id = raf.readStringUtf8(),
                        text = raf.readStringUtf8(),
                        position = Offset(raf.readFloatLe(), raf.readFloatLe()),
                        color = Color(raf.readLongLe().toULong()),
                        fontSize = raf.readFloatLe(),
                    ),
                )
            }
        }
        return strokes to texts
    }

    private fun readLegacyPurScene(bytes: ByteArray): PockRefScene {
        require(bytes.size >= 224) { "Invalid legacy PockRef file" }
        val fileType = readIntBe(bytes, 0)
        require(fileType == 8) { "Not a legacy PockRef file" }
        val imageCount = readUnsignedShortBe(bytes, 14)
        val transformIdCount = readIntBe(bytes, 108)
        val indexOffset = readLongBe(bytes, 16)

        val indexEntrySize = 20
        val indexEntries = mutableListOf<Triple<Int, Long, Long>>()
        if (indexOffset > 0 && indexOffset + imageCount * indexEntrySize <= bytes.size) {
            var idxCursor = indexOffset.toInt()
            repeat(imageCount) {
                val id = readIntBe(bytes, idxCursor)
                val start = readLongBe(bytes, idxCursor + 4)
                val end = readLongBe(bytes, idxCursor + 12)
                indexEntries.add(Triple(id, start, end))
                idxCursor += indexEntrySize
            }
        } else {
            Log.w(TAG, "readLegacyPurScene: invalid indexOffset=$indexOffset, falling back to signature detection")
        }

        val imageBlobs = mutableListOf<LegacyImageBlob>()
        if (indexEntries.size == imageCount) {
            for ((_, start, end) in indexEntries) {
                if (start >= 0 && end > start && end <= bytes.size) {
                    val blob = bytes.copyOfRange(start.toInt(), end.toInt())
                    imageBlobs += LegacyImageBlob(start, end, blob)
                } else {
                    Log.w(TAG, "readLegacyPurScene: invalid blob range start=$start end=$end")
                }
            }
        } else {
            var cursor = 224
            repeat(imageCount) {
                val start = cursor
                val imageEndCandidates = listOfNotNull(
                    findPngEnd(bytes, cursor),
                    findJpegEnd(bytes, cursor),
                    findWebpEnd(bytes, cursor),
                    findGifEnd(bytes, cursor),
                )
                val end = when {
                    imageEndCandidates.isNotEmpty() -> imageEndCandidates.min()
                    else -> error("Missing image data at offset $cursor")
                }
                val imageBytes = bytes.copyOfRange(start, end)
                imageBlobs += LegacyImageBlob(start.toLong(), end.toLong(), imageBytes)
                cursor = end
            }
        }

        var cursor = if (imageBlobs.isNotEmpty()) {
            imageBlobs.maxOf { it.end.toInt() }
        } else {
            224
        }

        val transforms = mutableListOf<LegacyImageTransform>()
        run loop@{
            repeat(imageCount) { idx ->
                if (cursor + 12 > bytes.size) {
                    Log.e(TAG, "readLegacyPurScene: cursor=$cursor out of bounds at transform $idx (size=${bytes.size})")
                    return@loop
                }
                val endAddress = readLongBe(bytes, cursor)
                cursor += 8
                val type = readIntBe(bytes, cursor)
                cursor += 4
                if (type !in 1..1000) {
                    Log.e(TAG, "readLegacyPurScene: invalid type=$type at transform $idx cursor=$cursor, aborting")
                    return@loop
                }
                val standardTextLength = type
                cursor += standardTextLength
                val source = readStringUtf16Be(bytes, cursor).also { cursor += 4 + it.byteLengthUtf16Be() }
                val name = readStringUtf16Be(bytes, cursor).also { cursor += 4 + it.byteLengthUtf16Be() }
                cursor += 8
                val matrix = readLegacyMatrix(bytes, cursor)
                cursor += 48
                val x = readDoubleBe(bytes, cursor)
                cursor += 8
                val y = readDoubleBe(bytes, cursor)
                cursor += 8
                cursor += 8
                val id = readIntBe(bytes, cursor)
                cursor += 4
                val zLayer = readDoubleBe(bytes, cursor)
                cursor += 8
                val matrixBeforeCrop = readLegacyMatrix(bytes, cursor)
                cursor += 48
                val xCrop = readDoubleBe(bytes, cursor)
                cursor += 8
                val yCrop = readDoubleBe(bytes, cursor)
                cursor += 8
                val scaleCrop = readDoubleBe(bytes, cursor)
                cursor += 8
                val pointCount = readIntBe(bytes, cursor)
                cursor += 4
                val pointX = mutableListOf<Double>()
                val pointY = mutableListOf<Double>()
                repeat(pointCount) {
                    cursor += 4
                    pointX += readDoubleBe(bytes, cursor)
                    cursor += 8
                    pointY += readDoubleBe(bytes, cursor)
                    cursor += 8
                }
                val colorAdjust = if (cursor + 28 <= endAddress && readIntBe(bytes, cursor) == COLOR_ADJUST_SENTINEL) {
                    com.pockref.app.model.ColorAdjust(
                        brightness = readDoubleBe(bytes, cursor + 4).toFloat(),
                        contrast = readDoubleBe(bytes, cursor + 12).toFloat(),
                        saturation = readDoubleBe(bytes, cursor + 20).toFloat(),
                    )
                } else {
                    com.pockref.app.model.ColorAdjust()
                }
                cursor += 8 + 4 + 1 + 8 + 4
                cursor = endAddress.toInt()
                transforms += LegacyImageTransform(
                    id = id,
                    source = source,
                    name = name,
                    matrix = matrix,
                    x = x,
                    y = y,
                    zLayer = zLayer,
                    matrixBeforeCrop = matrixBeforeCrop,
                    xCrop = xCrop,
                    yCrop = yCrop,
                    scaleCrop = scaleCrop,
                    pointX = pointX,
                    pointY = pointY,
                    colorAdjust = colorAdjust,
                )
            }
        }

        val folderLocation = readStringUtf16Be(bytes, cursor).also { cursor += 4 + it.byteLengthUtf16Be() }

        var extension = LegacySceneExtension()
        readLegacySceneExtensionAt(
            bytes = bytes,
            offset = cursor,
            limit = indexOffset.toInt().coerceAtMost(bytes.size),
        )?.let { (parsed, nextCursor) ->
            extension = parsed
            cursor = nextCursor
        }

        val images = mutableListOf<SceneImage>()
        repeat(transformIdCount) {
            val id = readIntBe(bytes, cursor)
            cursor += 4
            val start = readLongBe(bytes, cursor)
            cursor += 8
            val end = readLongBe(bytes, cursor)
            cursor += 8
            val blob = imageBlobs.firstOrNull { it.start == start && it.end == end } ?: return@repeat
            val transform = transforms.firstOrNull { it.id == id } ?: return@repeat
            val size = probeRasterSize(blob.bytes)
            val isPng = blob.bytes.size >= PNG_SIGNATURE.size &&
                blob.bytes.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)
            val isGif = !isPng && blob.bytes.hasGifHeader()
            val isWebp = !isPng && !isGif && blob.bytes.size >= WEBP_RIFF_SIGNATURE.size + 4 &&
                blob.bytes.copyOfRange(0, WEBP_RIFF_SIGNATURE.size).contentEquals(WEBP_RIFF_SIGNATURE) &&
                blob.bytes.copyOfRange(8, 12).contentEquals(WEBP_MARKER)
            val display = displayFromMatrix(transform.matrix, size.first, size.second)
            if (images.size < 3) {
            }
            // Diagnostic: also log for images 3..7 so a typical 8-image scene
            // shows full coverage. Comment out after debugging.
            if (images.size in 3..7) {
            }
            images += SceneImage(
                id = id.toString(),
                name = transform.name.ifBlank { transform.source.ifBlank { "image_$id" } },
                mimeType = when {
                    isPng -> "image/png"
                    isGif -> "image/gif"
                    isWebp -> "image/webp"
                    else -> "image/jpeg"
                },
                imageBytes = blob.bytes,
                intrinsicWidth = size.first,
                intrinsicHeight = size.second,
                center = Offset(transform.x.toFloat(), transform.y.toFloat()),
                displaySize = Size2D(display.first, display.second),
                colorAdjust = transform.colorAdjust,
                rotationDegrees = rotationFromMatrix(transform.matrix),
                scale = 1f,
                flipX = transform.matrix[0] < 0,
                flipY = transform.matrix[3] < 0,
                zIndex = transform.zLayer.toInt(),
            )
        }

        return PockRefScene(
            version = 1,
            // [folderLocation] is the V1 .pur's "where this file
            // was exported from" metadata, NOT a user-set scene
            // name. The legacy desktop format never had a real
            // scene-name field, so most real-world .pur files
            // have a blank or stale folderLocation. Previously
            // we fell back to the "Desktop PockRef Import"
            // placeholder, which won over the call site's
            // [SceneNaming.fromPurFileName] file-name fallback
            // and pinned the title to the placeholder. Returning
            // blank here lets the [loadScene] call site use the
            // file's display name (e.g. "MyProject" for
            // "MyProject.pur") — matching user expectation that
            // the title reflects the file they opened.
            name = folderLocation.ifBlank { "" },
            backgroundColor = Color(0xFF111111),
            backgroundColorIsPersisted = false,
            images = images.mapIndexed { index, image ->
                image.copy(showsOriginalResolution = index in extension.originalResolutionImageIndexes)
            }.sortedBy { it.zIndex },
            markupStrokes = extension.markupStrokes,
            markupTexts = extension.markupTexts,
            defaultSpacing = extension.defaultSpacing,
            defaultAlignment = extension.defaultAlignment,
        )
    }

    private fun readEmbeddedImagesScene(bytes: ByteArray): PockRefScene {
        val images = mutableListOf<SceneImage>()
        var cursor = 0
        while (cursor < bytes.size) {
            val nextStart = listOfNotNull(
                bytes.indexOfSubArray(PNG_SIGNATURE, cursor),
                bytes.indexOfSubArray(JPEG_SIGNATURE, cursor),
                bytes.indexOfSubArray(GIF87A_SIGNATURE, cursor),
                bytes.indexOfSubArray(GIF89A_SIGNATURE, cursor),
            ).minOrNull() ?: break

            val isPng = bytes.matchesAt(PNG_SIGNATURE, nextStart)
            val isGif = bytes.hasGifHeader(nextStart)
            val end = when {
                isPng -> findPngEnd(bytes, nextStart)
                isGif -> findGifEnd(bytes, nextStart)
                else -> findJpegEnd(bytes, nextStart)
            } ?: break

            val imageBytes = bytes.copyOfRange(nextStart, end)
            val size = probeRasterSize(imageBytes)
            val displayWidth = size.first.toFloat().coerceAtMost(720f)
            val displayHeight = size.second.toFloat() * (displayWidth / size.first.toFloat().coerceAtLeast(1f))
            val index = images.size
            images += SceneImage(
                id = index.toString(),
                name = "image_$index",
                mimeType = when {
                    isPng -> "image/png"
                    isGif -> "image/gif"
                    else -> "image/jpeg"
                },
                imageBytes = imageBytes,
                intrinsicWidth = size.first,
                intrinsicHeight = size.second,
                center = Offset(160f + index * 80f, 160f + index * 60f),
                displaySize = Size2D(displayWidth, displayHeight.coerceAtLeast(64f)),
                colorAdjust = ColorAdjust(),
                zIndex = index,
            )
            cursor = end
        }

        return PockRefScene(
            version = 1,
            // [name=""] — this is the "file is so malformed
            // we could only pull out the embedded images"
            // fallback path ([tryReadEmbeddedImagesFallback]).
            // Returning blank lets the [loadScene] call site
            // use the file's display name as the title via
            // [SceneNaming.fromPurFileName] (matched the user's
            // "title should show the opened .pur file's name"
            // bug report). The old "Desktop PockRef Import"
            // placeholder was misleading — the user picked
            // this file, the title should reflect the file.
            name = "",
            backgroundColor = Color(0xFF111111),
            images = images,
        )
    }

    private fun createTransparentPng(width: Int, height: Int): ByteArray {
        val rowSize = 1 + width * 4
        val raw = ByteArray(rowSize * height)
        ByteArrayOutputStream().use { zlibBytes ->
            DeflaterOutputStream(zlibBytes).use { it.write(raw) }
            val compressed = zlibBytes.toByteArray()
            return ByteArrayOutputStream().apply {
                write(PNG_SIGNATURE)
                writePngChunk("IHDR", ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
                    .putInt(width)
                    .putInt(height)
                    .put(8)
                    .put(6)
                    .put(0)
                    .put(0)
                    .put(0)
                    .array())
                writePngChunk("IDAT", compressed)
                writePngChunk("IEND", ByteArray(0))
            }.toByteArray()
        }
    }

    private fun OutputStream.writePngChunk(type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        writeIntBe(data.size)
        write(typeBytes)
        write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        writeIntBe(crc)
    }

    private fun looksLikeDesktopPur(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_MIN_SIZE) return false
        return false
    }

    private fun looksLikeLegacyPur(bytes: ByteArray): Boolean {
        if (bytes.size < 14 || readIntBe(bytes, 0) != 8) return false
        val imageCount = readUnsignedShortBe(bytes, 12)
        if (imageCount == 0 || imageCount > 10000) return false
        if (bytes.size >= 12) {
            val versionBe = decodeUtf16Be(bytes.copyOfRange(4, 12)).trim('\u0000')
            if (!versionBe.matches(Regex("""\d+\.\d+.*"""))) return false
        }
        return true
    }

    private fun probePngSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 24) return null
        if (!bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) return null
        val width = readIntBe(bytes, 16)
        val height = readIntBe(bytes, 20)
        return if (width > 0 && height > 0) width to height else null
    }

    private fun findPngEnd(bytes: ByteArray, fromIndex: Int): Int? {
        val footerIndex = bytes.indexOfSubArray(PNG_FOOTER, fromIndex)
        return footerIndex?.plus(PNG_FOOTER.size)
    }

    private fun findJpegEnd(bytes: ByteArray, fromIndex: Int): Int? {
        val footerIndex = bytes.indexOfSubArray(JPEG_FOOTER, fromIndex + JPEG_SIGNATURE.size)
        return footerIndex?.plus(JPEG_FOOTER.size)
    }

    private fun findWebpEnd(bytes: ByteArray, fromIndex: Int): Int? {
        if (fromIndex + 12 > bytes.size) return null
        if (!bytes.copyOfRange(fromIndex, fromIndex + 4).contentEquals(WEBP_RIFF_SIGNATURE)) return null
        if (!bytes.copyOfRange(fromIndex + 8, fromIndex + 12).contentEquals(WEBP_MARKER)) return null
        val riffSize = ((bytes[fromIndex + 4].toInt() and 0xFF)) or
            ((bytes[fromIndex + 5].toInt() and 0xFF) shl 8) or
            ((bytes[fromIndex + 6].toInt() and 0xFF) shl 16) or
            ((bytes[fromIndex + 7].toInt() and 0xFF) shl 24)
        val totalSize = 8 + riffSize
        val endIndex = fromIndex + totalSize
        if (endIndex > bytes.size) return bytes.size
        return endIndex
    }

    private fun findGifEnd(bytes: ByteArray, fromIndex: Int): Int? {
        if (!bytes.hasGifHeader(fromIndex)) return null
        if (fromIndex + GIF_LOGICAL_SCREEN_DESCRIPTOR_END > bytes.size) return null

        val packed = bytes[fromIndex + GIF_PACKED_FIELD_OFFSET].toInt() and 0xFF
        var cursor = fromIndex + GIF_LOGICAL_SCREEN_DESCRIPTOR_END
        if ((packed and GIF_GLOBAL_COLOR_TABLE_FLAG) != 0) {
            cursor += 3 * (1 shl ((packed and GIF_COLOR_TABLE_SIZE_MASK) + 1))
        }

        while (cursor < bytes.size) {
            when (bytes[cursor].toInt() and 0xFF) {
                GIF_TRAILER -> return cursor + 1
                GIF_EXTENSION_INTRODUCER -> {
                    if (cursor + 2 > bytes.size) return null
                    cursor += 2
                    cursor = skipGifSubBlocks(bytes, cursor) ?: return null
                }
                GIF_IMAGE_SEPARATOR -> {
                    if (cursor + GIF_IMAGE_DESCRIPTOR_SIZE > bytes.size) return null
                    val imagePacked = bytes[cursor + GIF_IMAGE_PACKED_FIELD_OFFSET].toInt() and 0xFF
                    cursor += GIF_IMAGE_DESCRIPTOR_SIZE
                    if ((imagePacked and GIF_LOCAL_COLOR_TABLE_FLAG) != 0) {
                        cursor += 3 * (1 shl ((imagePacked and GIF_COLOR_TABLE_SIZE_MASK) + 1))
                    }
                    if (cursor >= bytes.size) return null
                    cursor += 1
                    cursor = skipGifSubBlocks(bytes, cursor) ?: return null
                }
                else -> return null
            }
        }
        return null
    }

    private fun skipGifSubBlocks(bytes: ByteArray, fromIndex: Int): Int? {
        var cursor = fromIndex
        while (cursor < bytes.size) {
            val blockSize = bytes[cursor].toInt() and 0xFF
            cursor += 1
            if (blockSize == 0) return cursor
            cursor += blockSize
            if (cursor > bytes.size) return null
        }
        return null
    }

    private fun probeRasterSize(bytes: ByteArray): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth > 0 && options.outHeight > 0) {
            return options.outWidth to options.outHeight
        }
        return probePngSize(bytes) ?: probeGifSize(bytes) ?: probeJpegSize(bytes) ?: (1024 to 1024)
    }

    private fun probeGifSize(bytes: ByteArray): Pair<Int, Int>? {
        if (!bytes.hasGifHeader() || bytes.size < 10) return null
        val width = readUnsignedShortLe(bytes, 6)
        val height = readUnsignedShortLe(bytes, 8)
        return if (width > 0 && height > 0) width to height else null
    }

    private fun probeJpegSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4 || !bytes.copyOfRange(0, 2).contentEquals(JPEG_SIGNATURE)) return null
        var offset = 2
        while (offset + 4 < bytes.size) {
            while (offset < bytes.size && bytes[offset] != 0xFF.toByte()) offset++
            while (offset < bytes.size && bytes[offset] == 0xFF.toByte()) offset++
            if (offset >= bytes.size) return null
            val marker = bytes[offset].toInt() and 0xFF
            offset++

            if (marker == 0xD9 || marker == 0xDA) return null
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            if (offset + 2 > bytes.size) return null

            val segmentLength = readUnsignedShortBe(bytes, offset)
            if (segmentLength < 2 || offset + segmentLength > bytes.size) return null

            if (marker in JPEG_SIZE_MARKERS && offset + 7 <= bytes.size) {
                val height = readUnsignedShortBe(bytes, offset + 3)
                val width = readUnsignedShortBe(bytes, offset + 5)
                if (width > 0 && height > 0) return width to height
            }
            offset += segmentLength
        }
        return null
    }

    @androidx.annotation.VisibleForTesting
    internal fun displayFromMatrixForTest(matrix: List<Double>, intrinsicWidth: Int, intrinsicHeight: Int): Pair<Float, Float> =
        displayFromMatrix(matrix, intrinsicWidth, intrinsicHeight)

    private fun displayFromMatrix(matrix: List<Double>, intrinsicWidth: Int, intrinsicHeight: Int): Pair<Float, Float> {
        val scaleX = hypot(matrix[0], matrix[2]) * intrinsicWidth
        val scaleY = hypot(matrix[1], matrix[3]) * intrinsicHeight
        return scaleX.toFloat() to scaleY.toFloat()
    }

    private fun rotationFromMatrix(matrix: List<Double>): Float {
        return Math.toDegrees(atan2(matrix[2], matrix[0])).toFloat()
    }



    private fun decodeUtf16Be(bytes: ByteArray): String {
        val chars = CharArray(bytes.size / 2)
        var charIndex = 0
        var index = 0
        while (index < bytes.size - 1) {
            val codePoint = ((bytes[index].toInt() and 0xFF) shl 8) or (bytes[index + 1].toInt() and 0xFF)
            chars[charIndex++] = codePoint.toChar()
            index += 2
        }
        return String(chars, 0, charIndex)
    }

    // These helpers only receive ByteArrayInputStream-backed data streams.
    private fun DataInputStream.readByteArray(): ByteArray {
        val size = readIntLe()
        if (size < 0 || size > available()) {
            throw EOFException("Invalid byte array size: $size")
        }
        return ByteArray(size).also(::readFully)
    }

    private fun DataInputStream.readStringUtf8(): String {
        val size = readIntLe()
        if (size < 0 || size > available()) {
            throw EOFException("Invalid string size: $size")
        }
        val bytes = ByteArray(size)
        readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun DataInputStream.readIntLe(): Int {
        val bytes = ByteArray(4)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun DataInputStream.readLongLe(): Long {
        val bytes = ByteArray(8)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private fun DataInputStream.readFloatLe(): Float {
        val bytes = ByteArray(4)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).float
    }

    private fun DataInputStream.readBooleanByte(): Boolean = readUnsignedByte() == 1

    private fun Int.toSupportedPosterizeLevel(): Int? = when (this) {
        2, 4, 8, 16 -> this
        else -> null
    }

    private fun RandomAccessFile.readStringUtf8(): String {
        val size = readIntLe()
        if (size < 0 || size.toLong() > length() - filePointer) {
            throw EOFException("Invalid string size: $size")
        }
        val bytes = ByteArray(size)
        readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun RandomAccessFile.readIntLe(): Int {
        val bytes = ByteArray(4)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun RandomAccessFile.readLongLe(): Long {
        val bytes = ByteArray(8)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private fun RandomAccessFile.readIntBe(): Int {
        val bytes = ByteArray(4)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).int
    }

    private fun RandomAccessFile.readLongBe(): Long {
        val bytes = ByteArray(8)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).long
    }

    private fun RandomAccessFile.readFloatLe(): Float {
        val bytes = ByteArray(4)
        readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).float
    }

    private fun RandomAccessFile.readBooleanByte(): Boolean = readUnsignedByte() == 1

    private fun RandomAccessFile.skipFully(byteCount: Long, fileLen: Long) {
        if (byteCount < 0) {
            throw EOFException("Negative skip length")
        }
        val next = filePointer + byteCount
        if (next < filePointer || next > fileLen) {
            throw EOFException("Image payload exceeds file bounds")
        }
        seek(next)
    }

    private fun OutputStream.writeStringUtf8(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeIntLe(bytes.size)
        write(bytes)
    }

    private fun OutputStream.writeIntLe(value: Int) {
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
    }

    private fun OutputStream.writeLongLe(value: Long) {
        write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
    }

    private fun OutputStream.writeFloatLe(value: Float) {
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array())
    }

    private fun OutputStream.writeBooleanByte(value: Boolean) {
        write(if (value) 1 else 0)
    }

    private fun OutputStream.writeIntBe(value: Int) {
        write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array())
    }

    companion object {
        private const val TAG = "PurSceneCodec"
        private const val CUSTOM_SCENE_VERSION = 7
        private const val CUSTOM_MODEL_SCENE_VERSION = 8
        private val MODEL_RESOURCES_MAGIC = byteArrayOf(0x47, 0x4c, 0x42, 0x31) // GLB1
        private const val HEADER_MIN_SIZE = 0x6C
        private const val EMBEDDED_IMAGE_FALLBACK_MAX_BYTES = 64L * 1024L * 1024L
        // Scene-level metadata payload size (spacingX + spacingY + alignment).
        private const val SCENE_METADATA_PAYLOAD_SIZE = 8 + 8 + 4
        private const val LEGACY_BACKGROUND_TRAILER_SIZE = 4 + 8
        private val LEGACY_BACKGROUND_TRAILER_MAGIC = byteArrayOf(
            'P'.code.toByte(), 'R'.code.toByte(), 'B'.code.toByte(), 'G'.code.toByte(),
        )
        private val MAGIC = byteArrayOf('P'.code.toByte(), 'R'.code.toByte(), 'F'.code.toByte(), 'A'.code.toByte())
        private val MARKUP_MAGIC = byteArrayOf('M'.code.toByte(), 'R'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())
        private val SCENE_SETTINGS_MAGIC = byteArrayOf('S'.code.toByte(), 'E'.code.toByte(), 'T'.code.toByte(), '1'.code.toByte())
        private val ORIGINAL_RESOLUTION_MAGIC = byteArrayOf('H'.code.toByte(), 'D'.code.toByte(), '0'.code.toByte(), '1'.code.toByte())
        private val IMAGE_STATE_MAGIC = byteArrayOf('I'.code.toByte(), 'M'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
        private val SCENE_GROUPS_MAGIC = byteArrayOf('G'.code.toByte(), 'R'.code.toByte(), 'P'.code.toByte(), '1'.code.toByte())
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val PNG_FOOTER = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
        private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        private val JPEG_FOOTER = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        private val GIF87A_SIGNATURE = byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '7'.code.toByte(), 'a'.code.toByte())
        private val GIF89A_SIGNATURE = byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte())
        private const val GIF_PACKED_FIELD_OFFSET = 10
        private const val GIF_LOGICAL_SCREEN_DESCRIPTOR_END = 13
        private const val GIF_GLOBAL_COLOR_TABLE_FLAG = 0x80
        private const val GIF_LOCAL_COLOR_TABLE_FLAG = 0x80
        private const val GIF_COLOR_TABLE_SIZE_MASK = 0x07
        private const val GIF_EXTENSION_INTRODUCER = 0x21
        private const val GIF_IMAGE_SEPARATOR = 0x2C
        private const val GIF_TRAILER = 0x3B
        private const val GIF_IMAGE_DESCRIPTOR_SIZE = 10
        private const val GIF_IMAGE_PACKED_FIELD_OFFSET = 9
        private val WEBP_RIFF_SIGNATURE = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte())
        private val WEBP_MARKER = byteArrayOf('W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte())
        private val JPEG_SIZE_MARKERS = setOf(
            0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
            0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
        )
    }

    /** Closes parser handles and decoded resources. Published file references retain their backing. */
    @Synchronized
    fun release() {
        imageDecoder.release()
        purFileParser.release()
        boundSourceFile = null
    }

    private fun sceneSourcePaths(scene: PockRefScene): Set<String> = buildSet {
        scene.images.forEach { image ->
            image.sourcePath?.let(::add)
            image.model3D?.source?.path?.let(::add)
        }
    }

    /** Releases codec-owned backing files after callers have copied their scene sources elsewhere. */
    @Synchronized
    fun releaseSceneSources(scene: PockRefScene, retainedScene: PockRefScene? = null) {
        val referencedPaths = sceneSourcePaths(scene) - retainedScene?.let(::sceneSourcePaths).orEmpty()
        val released = retainedSceneSources.filter { it.absolutePath in referencedPaths }
        if (boundSourceFile?.let(released::contains) == true) release()
        released.forEach { source ->
            if (source.delete() || !source.exists()) retainedSceneSources.remove(source)
        }
    }
}

private data class LegacyImageBlob(
    val start: Long,
    val end: Long,
    val bytes: ByteArray,
)

private data class LegacyImageTransform(
    val id: Int,
    val source: String,
    val name: String,
    val matrix: List<Double>,
    val x: Double,
    val y: Double,
    val zLayer: Double,
    val matrixBeforeCrop: List<Double>,
    val xCrop: Double,
    val yCrop: Double,
    val scaleCrop: Double,
    val pointX: List<Double>,
    val pointY: List<Double>,
    val colorAdjust: com.pockref.app.model.ColorAdjust = com.pockref.app.model.ColorAdjust(),
)

private fun ByteArray.indexOfSubArray(pattern: ByteArray, fromIndex: Int = 0): Int? {
    if (pattern.isEmpty() || size < pattern.size) return null
    outer@ for (i in fromIndex.coerceAtLeast(0)..(size - pattern.size)) {
        for (j in pattern.indices) {
            if (this[i + j] != pattern[j]) continue@outer
        }
        return i
    }
    return null
}

private fun ByteArray.matchesAt(pattern: ByteArray, offset: Int): Boolean =
    offset >= 0 && offset + pattern.size <= size && pattern.indices.all { index ->
        this[offset + index] == pattern[index]
    }

private fun ByteArray.hasGifHeader(offset: Int = 0): Boolean =
    matchesAt(byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '7'.code.toByte(), 'a'.code.toByte()), offset) ||
        matchesAt(byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()), offset)

private fun readIntBe(bytes: ByteArray, index: Int): Int =
    ByteBuffer.wrap(bytes, index, 4).order(ByteOrder.BIG_ENDIAN).int

private fun readUnsignedShortBe(bytes: ByteArray, index: Int): Int =
    ByteBuffer.wrap(bytes, index, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF

private fun readUnsignedShortLe(bytes: ByteArray, index: Int): Int =
    (bytes[index].toInt() and 0xFF) or ((bytes[index + 1].toInt() and 0xFF) shl 8)

private fun readLongBe(bytes: ByteArray, index: Int): Long =
    ByteBuffer.wrap(bytes, index, 8).order(ByteOrder.BIG_ENDIAN).long

private fun readDoubleBe(bytes: ByteArray, index: Int): Double =
    ByteBuffer.wrap(bytes, index, 8).order(ByteOrder.BIG_ENDIAN).double

// ASCII "PRCA" (PockRef ColorAdjust) in big-endian. Marks the
// start of a colorAdjust block inside an Android-written legacy .pur
// transform; desktop .pur files end their transform block with a
// different 25-byte trailer (double 0.0 + int 1 + byte 0 + long -1 +
// int 0) and the first 4 of those bytes never match this value, so the
// reader falls back to ColorAdjust() instead of misreading trailer
// bytes as brightness/contrast/saturation (which can yield
// saturation = -1 → grayscale on desktop imports). Must stay in sync
// with PurFileParser.COLOR_ADJUST_SENTINEL.
private const val COLOR_ADJUST_SENTINEL = 0x50524341

private fun readStringUtf16Be(bytes: ByteArray, index: Int): String {
    val length = readIntBe(bytes, index)
    val textBytes = bytes.copyOfRange(index + 4, index + 4 + length)
    return String(textBytes, Charsets.UTF_16BE)
}

private fun String.byteLengthUtf16Be(): Int = toByteArray(Charsets.UTF_16BE).size

private fun readLegacyMatrix(bytes: ByteArray, index: Int): List<Double> = listOf(
    readDoubleBe(bytes, index),
    readDoubleBe(bytes, index + 8),
    readDoubleBe(bytes, index + 24),
    readDoubleBe(bytes, index + 32),
)

private fun ByteArray.hasPrefix(prefix: ByteArray): Boolean =
    size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)
