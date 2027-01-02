package com.pockref.app.data

import com.pockref.app.core.CoreSourceRef
import com.pockref.app.model.Model3D
import com.pockref.app.model.Model3DJson
import com.pockref.app.model.SceneImage
import com.pockref.app.model3d.GlbValidator
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Shared by PRFA v8 and the private SQLite resources in a PureRef 2.x canvas. */
internal object PurModelResources {
    const val METADATA_KEY = "pockrefModels"
    const val CHUNK_SIZE = 256 * 1024
    private const val MAX_LENGTH = GlbValidator.MAX_FILE_BYTES
    private const val MIN_LENGTH = 24L
    private const val JSON_CHUNK_TYPE = 0x4E4F534A
    private val sha256 = Regex("[0-9a-f]{64}")
    private val embeddedMagic = "PockRef3D".toByteArray(Charsets.US_ASCII)

    data class EmbeddedTrailer(
        val metadata: JSONObject,
        val model: Resource?,
        val previewLength: Long,
        val modelBytesOffset: Long,
    )

    fun appendEmbeddedTrailer(
        preview: ByteArray,
        metadata: JSONObject,
        model: Resource?,
        source: CoreSourceRef?,
    ): ByteArray {
        require((model == null) == (source == null))
        val json = metadata.toString().toByteArray(Charsets.UTF_8)
        val modelLength = model?.length ?: 0L
        val totalLength = preview.size.toLong() + json.size + modelLength + 21L
        require(totalLength <= Int.MAX_VALUE) { "Embedded image data exceeds supported size" }
        val output = ByteArray(totalLength.toInt())
        preview.copyInto(output)
        json.copyInto(output, preview.size)
        var modelOffset = preview.size + json.size
        if (model != null && source != null) {
            verify(source, model) { bytes, count ->
                bytes.copyInto(output, modelOffset, 0, count)
                modelOffset += count
            }
        }
        ByteBuffer.wrap(output).order(ByteOrder.BIG_ENDIAN).apply {
            position(modelOffset)
            putInt(json.size)
            putLong(modelLength)
            put(embeddedMagic)
        }
        return output
    }

    fun readEmbeddedTrailer(file: RandomAccessFile, offset: Long, length: Long): EmbeddedTrailer? {
        if (length < 21L) return null
        file.seek(offset + length - 21L)
        val jsonLength = file.readInt()
        val modelLength = file.readLong()
        val magic = ByteArray(embeddedMagic.size).also(file::readFully)
        if (!magic.contentEquals(embeddedMagic) || jsonLength < 2 || modelLength < 0L ||
            jsonLength.toLong() + modelLength + 21L > length) return null
        val jsonOffset = offset + length - 21L - modelLength - jsonLength
        val jsonBytes = ByteArray(jsonLength)
        file.seek(jsonOffset)
        file.readFully(jsonBytes)
        val metadata = JSONObject(String(jsonBytes, Charsets.UTF_8))
        val descriptor = metadata.optJSONObject("model")
        val resource = if (modelLength == 0L) {
            require(descriptor == null) { "Embedded GLB descriptor is missing its payload" }
            null
        } else {
            requireNotNull(descriptor) { "Embedded GLB descriptor is missing" }
            val sourceDescriptor = descriptor.optJSONObject("source") ?: descriptor
            val resource = resource(sourceDescriptor.getString("hash"), modelLength)
            val expectedHash = sourceDescriptor.optString("hash")
            val digest = MessageDigest.getInstance("SHA-256")
            val modelOffset = jsonOffset + jsonLength
            file.seek(modelOffset)
            val buffer = ByteArray(CHUNK_SIZE)
            var remaining = modelLength
            while (remaining > 0L) {
                val count = minOf(buffer.size.toLong(), remaining).toInt()
                file.readFully(buffer, 0, count)
                digest.update(buffer, 0, count)
                remaining -= count
            }
            require(digest.digest().joinToString("") { "%02x".format(it) } == expectedHash) {
                "Embedded GLB checksum mismatch"
            }
            resource
        }
        return EmbeddedTrailer(metadata, resource, jsonOffset - offset, jsonOffset + jsonLength)
    }

    data class Resource(val hash: String, val length: Long)
    data class Prepared(val metadata: JSONObject, val sources: Map<Resource, CoreSourceRef>)

    fun prepare(
        images: List<SceneImage>,
        reuseKnownHashesForChangeDetection: Boolean = false,
        persistedId: (Int, SceneImage) -> String,
    ): Prepared {
        val metadata = JSONObject()
        val resources = linkedMapOf<Resource, CoreSourceRef>()
        val bySource = mutableMapOf<CoreSourceRef, Resource>()
        images.forEachIndexed { index, image ->
            val model = image.model3D ?: return@forEachIndexed
            val resource = bySource.getOrPut(model.source) {
                val knownHash = model.source.hash
                val hash = if (reuseKnownHashesForChangeDetection && knownHash != null) {
                    knownHash
                } else {
                    stream(model.source) { _, _ -> }.also {
                        require(knownHash == null || knownHash == it) { "GLB 资源校验失败" }
                    }
                }
                resource(hash, model.source.length.toLong())
            }
            resources.putIfAbsent(resource, model.source)
            val view = Model3DJson.encodeView(model.view)
            Model3DJson.decodeView(view)
            metadata.put(persistedId(index, image), JSONObject()
                .put("source", JSONObject().put("hash", resource.hash).put("length", resource.length))
                .put("view", view))
        }
        return Prepared(metadata, resources)
    }

    fun resource(hash: String, length: Long): Resource {
        require(hash.matches(sha256) && length in MIN_LENGTH..MAX_LENGTH) { "GLB 资源信息无效" }
        return Resource(hash, length)
    }

    fun metadata(container: JSONObject?): JSONObject? {
        if (container == null || !container.has(METADATA_KEY)) return null
        return container.getJSONObject(METADATA_KEY)
    }

    fun attach(
        images: List<SceneImage>,
        metadata: JSONObject?,
        resolve: (Resource) -> CoreSourceRef,
    ): List<SceneImage> {
        if (metadata == null) return images
        val sources = mutableMapOf<Resource, CoreSourceRef>()
        return images.map { image ->
            if (!metadata.has(image.id)) return@map image
            val saved = metadata.getJSONObject(image.id)
            val descriptor = saved.getJSONObject("source")
            val length = (descriptor.get("length") as? Number)?.toString()?.toLongOrNull()
            val resource = resource(descriptor.getString("hash"), requireNotNull(length))
            val source = sources.getOrPut(resource) { resolve(resource) }
            val model = Model3D(source, Model3DJson.decodeView(saved.getJSONObject("view")))
            image.copy(model3D = model)
        }
    }

    fun verifiedSource(file: File, offset: Long, resource: Resource): CoreSourceRef {
        val source = CoreSourceRef(file.absolutePath, offset.toULong(), resource.length.toULong(), resource.hash)
        verify(source, resource) { _, _ -> }
        return source
    }

    fun verify(source: CoreSourceRef, resource: Resource, consume: (ByteArray, Int) -> Unit) {
        require(source.length == resource.length.toULong()) { "GLB 资源长度不匹配" }
        require(stream(source, consume) == resource.hash) { "GLB 资源校验失败" }
    }

    private fun stream(source: CoreSourceRef, consume: (ByteArray, Int) -> Unit): String {
        require(source.offset <= Long.MAX_VALUE.toULong() && source.length <= MAX_LENGTH.toULong()) {
            "GLB 资源范围超出限制"
        }
        val offset = source.offset.toLong()
        val length = source.length.toLong()
        require(length in MIN_LENGTH..MAX_LENGTH) { "GLB 资源长度无效" }
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(source.path, "r").use { input ->
            require(offset <= input.length() && length <= input.length() - offset) { "GLB 资源范围无效" }
            input.seek(offset)
            require(input.readInt() == 0x676C5446 && Integer.reverseBytes(input.readInt()) == 2 &&
                Integer.reverseBytes(input.readInt()).toLong() == length) { "GLB 文件头无效" }
            val end = offset + length
            var firstChunk = true
            while (input.filePointer < end) {
                require(end - input.filePointer >= 8) { "GLB 数据块头不完整" }
                val size = Integer.reverseBytes(input.readInt()).toLong()
                val type = Integer.reverseBytes(input.readInt())
                require(size >= 0 && size % 4L == 0L && size <= end - input.filePointer &&
                    (!firstChunk || (size > 0 && type == JSON_CHUNK_TYPE))) { "GLB 数据块无效" }
                input.seek(input.filePointer + size)
                firstChunk = false
            }
            input.seek(offset)
            val buffer = ByteArray(CHUNK_SIZE)
            var remaining = length
            while (remaining > 0) {
                val count = minOf(buffer.size.toLong(), remaining).toInt()
                input.readFully(buffer, 0, count)
                digest.update(buffer, 0, count)
                consume(buffer, count)
                remaining -= count
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
