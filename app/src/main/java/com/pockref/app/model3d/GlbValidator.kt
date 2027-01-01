package com.pockref.app.model3d

import android.graphics.BitmapFactory
import android.util.Base64
import com.pockref.app.core.CoreSourceRef
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException

class GlbValidationException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Checks a bounded file region before giving it to Filament's native glTF parser. */
object GlbValidator {
    const val MAX_FILE_BYTES: Long = 64L * 1024 * 1024
    private const val MAX_JSON_BYTES = 8 * 1024 * 1024
    private const val MAX_RECORDS = 32_768
    private const val MAX_ELEMENTS = 12_000_000
    private const val MAX_TEXTURE_PIXELS = 32L * 1024 * 1024
    private const val MAX_TEXTURE_SIDE = 4096
    private const val MAGIC = 0x46546c67
    private const val JSON_CHUNK = 0x4e4f534a
    private const val BIN_CHUNK = 0x004e4942
    private const val JSON_OFFSET = 20

    // Only declare extensions that the static, embedded-asset pipeline implements.
    private val supportedRequiredExtensions = setOf(
        "KHR_materials_unlit",
        "KHR_texture_transform",
        "KHR_materials_emissive_strength",
    )

    internal fun openRenderAsset(source: CoreSourceRef): ByteBuffer {
        checkGlb(source.offset <= Long.MAX_VALUE.toULong() &&
            source.length in JSON_OFFSET.toULong()..MAX_FILE_BYTES.toULong(),
            "GLB file is truncated or exceeds the 64 MiB size limit.")
        val offset = source.offset.toLong()
        val length = source.length.toLong()
        val data = RandomAccessFile(source.path, "r").use { file ->
            checkGlb(offset <= file.length() && length <= file.length() - offset, "GLB file region is truncated.")
            file.channel.map(FileChannel.MapMode.READ_ONLY, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        }
        val chunks = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        checkGlb(chunks.int == MAGIC && chunks.int == 2, "Expected a glTF Binary 2.0 file.")
        checkGlb(chunks.int == data.limit(), "GLB header length does not match the file region.")
        val jsonLength = chunks.chunkLength()
        checkGlb(chunks.int == JSON_CHUNK && jsonLength in 1..MAX_JSON_BYTES, "Missing or oversized GLB JSON chunk.")
        val json = chunks.slice().apply { limit(jsonLength) }
        chunks.position(chunks.position() + jsonLength)
        var bin: ByteBuffer? = null
        if (chunks.hasRemaining()) {
            val chunkLength = chunks.chunkLength()
            val type = chunks.int
            checkGlb(type != JSON_CHUNK, "Unexpected repeated GLB JSON chunk.")
            if (type == BIN_CHUNK) {
                bin = chunks.slice().order(ByteOrder.LITTLE_ENDIAN).apply { limit(chunkLength) }
            }
            chunks.position(chunks.position() + chunkLength)
        }
        while (chunks.hasRemaining()) {
            val chunkLength = chunks.chunkLength()
            val type = chunks.int
            checkGlb(type != JSON_CHUNK && type != BIN_CHUNK, "Unexpected repeated or misplaced GLB chunk.")
            chunks.position(chunks.position() + chunkLength)
        }
        return try {
            val tokens = JSONTokener(Charsets.UTF_8.newDecoder().decode(json).toString())
            val root = tokens.nextValue() as? JSONObject ?: throw GlbValidationException("Invalid GLB JSON object.")
            checkGlb(tokens.nextClean() == '\u0000', "Unexpected data after the GLB JSON object.")
            if (validateAndSelectScene(root, bin)) withRenderMetadata(data, jsonLength, root) else data
        } catch (error: JSONException) {
            throw GlbValidationException("Invalid glTF metadata: ${error.message}", error)
        } catch (error: CharacterCodingException) {
            throw GlbValidationException("GLB metadata must be encoded as UTF-8.", error)
        }
    }

    private fun withRenderMetadata(data: ByteBuffer, jsonLength: Int, metadata: JSONObject): ByteBuffer {
        // Android escapes solidus characters. Filament uses raw MIME/URI strings for textures.
        val json = metadata.toString().replace("\\/", "/").toByteArray(Charsets.UTF_8)
        val paddedLength = (json.size + 3) and -4
        val chunks = data.duplicate().apply { position(JSON_OFFSET + jsonLength) }
        val totalLength = JSON_OFFSET + paddedLength + chunks.remaining()
        return ByteBuffer.allocateDirect(totalLength).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(MAGIC)
            putInt(2)
            putInt(totalLength)
            putInt(paddedLength)
            putInt(JSON_CHUNK)
            put(json)
            repeat(paddedLength - json.size) { put(0x20.toByte()) }
            put(chunks)
            position(0)
        }
    }

    private fun ByteBuffer.chunkLength(): Int {
        checkGlb(remaining() >= 8, "Incomplete GLB chunk header.")
        return int.also {
            checkGlb(it >= 0 && it % 4 == 0 && it <= remaining() - 4, "Invalid GLB chunk length.")
        }
    }

    private fun validateAndSelectScene(root: JSONObject, bin: ByteBuffer?): Boolean {
        val asset = root.getJSONObject("asset")
        checkGlb(asset.getString("version") == "2.0" && asset.optString("minVersion", "2.0") == "2.0",
            "Unsupported glTF asset version.")
        val required = root.array("extensionsRequired")
        for (index in 0 until required.length()) {
            val extension = required.getString(index)
            checkGlb(extension in supportedRequiredExtensions, "Unsupported required glTF extension: $extension.")
        }
        checkGlb(root.array("animations").length() == 0 && root.array("skins").length() == 0,
            "PockRef supports static GLB models.")
        val buffers = root.array("buffers")
        checkGlb(buffers.length() == 1 && bin != null, "GLB geometry must use a single embedded binary buffer.")
        val buffer = buffers.getJSONObject(0)
        checkGlb(!buffer.has("uri"), "GLB geometry buffer must be embedded.")
        val bufferSize = buffer.integer("byteLength")
        checkGlb(bufferSize > 0 && requireNotNull(bin).limit() - bufferSize in 0..3,
            "Embedded GLB buffer length does not match the BIN chunk.")

        val views = root.array("bufferViews").objects { view ->
            val offset = view.integer("byteOffset", 0)
            val length = view.integer("byteLength")
            val stride = view.integer("byteStride", 0)
            checkGlb(view.integer("buffer") == 0 && offset >= 0 && length > 0 && offset <= bufferSize - length,
                "GLB buffer view is outside the embedded binary buffer.")
            checkGlb(stride == 0 || stride in 4..252 && stride % 4 == 0, "Invalid glTF buffer view stride.")
            BufferView(offset, length, stride)
        }
        val accessors = root.array("accessors").objects { accessor ->
            validateAccessor(accessor, views, requireNotNull(bin))
        }
        validateTextures(root, views, requireNotNull(bin))
        val materials = root.array("materials")
        val textures = root.array("textures")
        materials.objects { material ->
            validateTextureInfo(material, "normalTexture", textures.length())
            validateTextureInfo(material, "occlusionTexture", textures.length())
            validateTextureInfo(material, "emissiveTexture", textures.length())
            material.optJSONObject("pbrMetallicRoughness")?.let {
                validateTextureInfo(it, "baseColorTexture", textures.length())
                validateTextureInfo(it, "metallicRoughnessTexture", textures.length())
            }
        }
        val meshes = root.array("meshes")
        checkGlb(meshes.length() > 0, "The GLB contains no meshes.")
        var totalVertices = 0L
        var totalIndices = 0L
        meshes.objects { mesh ->
            val primitives = mesh.array("primitives")
            checkGlb(primitives.length() > 0, "A GLB mesh contains no primitives.")
            primitives.objects { primitive ->
                val attributes = primitive.getJSONObject("attributes")
                val positions = accessors.index(attributes.integer("POSITION"), "POSITION accessor")
                checkGlb(positions.shape == "VEC3" && positions.componentType == 5126 &&
                    positions.hasBounds, "A GLB mesh requires finite float POSITION bounds.")
                checkGlb(primitive.array("targets").length() == 0, "GLB morph targets aren't supported.")
                val mode = primitive.integer("mode", 4)
                checkGlb(mode == 4, "PockRef supports triangle-list GLB primitives.")
                totalVertices += positions.count
                checkGlb(totalVertices <= MAX_ELEMENTS, "GLB exceeds the geometry size limit.")
                for (name in attributes.keys()) {
                    val attribute = accessors.index(attributes.integer(name), "vertex accessor")
                    checkGlb(attribute.count == positions.count, "GLB vertex accessor counts do not match.")
                }
                if (primitive.has("indices")) {
                    val indices = accessors.index(primitive.integer("indices"), "index accessor")
                    totalIndices += indices.count
                    checkGlb(totalIndices <= MAX_ELEMENTS, "GLB exceeds the geometry size limit.")
                    validateIndices(indices, positions.count, bin)
                }
                if (primitive.has("material")) {
                    checkIndex(primitive.integer("material"), materials.length(), "material")
                }
            }
        }
        return selectScene(root, meshes.length())
    }

    private fun validateAccessor(accessor: JSONObject, views: List<BufferView>, bin: ByteBuffer): Accessor {
        val componentType = accessor.integer("componentType")
        val componentSize = componentSize(componentType)
        val shape = accessor.getString("type")
        val elementSize = when (shape) {
            "SCALAR" -> componentSize
            "VEC2" -> 2 * componentSize
            "VEC3" -> 3 * componentSize
            "VEC4" -> 4 * componentSize
            "MAT2" -> 2 * alignedColumnSize(2 * componentSize)
            "MAT3" -> 3 * alignedColumnSize(3 * componentSize)
            "MAT4" -> 4 * alignedColumnSize(4 * componentSize)
            else -> throw GlbValidationException("Invalid glTF accessor type: $shape.")
        }
        val count = accessor.integer("count")
        checkGlb(count in 1..MAX_ELEMENTS, "Invalid or oversized GLB accessor.")
        val view = if (accessor.has("bufferView")) views.index(accessor.integer("bufferView"), "buffer view") else null
        val offset = accessor.integer("byteOffset", 0)
        val base = view?.region(offset, count, elementSize, componentSize)
        val sparse = accessor.optJSONObject("sparse")?.let { metadata ->
            val sparseCount = metadata.integer("count")
            val indices = metadata.getJSONObject("indices")
            val values = metadata.getJSONObject("values")
            val indexSize = unsignedIndexSize(indices.integer("componentType"))
            val indicesView = views.index(indices.integer("bufferView"), "sparse indices view")
            val valuesView = views.index(values.integer("bufferView"), "sparse values view")
            checkGlb(sparseCount in 1..count && indicesView.stride == 0 && valuesView.stride == 0,
                "Invalid GLB sparse accessor.")
            val indexData = indicesView.region(indices.integer("byteOffset", 0), sparseCount, indexSize, indexSize)
            val valueData = valuesView.region(values.integer("byteOffset", 0), sparseCount, elementSize, componentSize)
            var previous = -1L
            for (index in 0 until sparseCount) {
                val value = bin.unsigned(indexData.offset + index * indexSize, indexSize)
                checkGlb(value > previous && value < count, "Invalid GLB sparse element index.")
                previous = value
            }
            Sparse(sparseCount, indexData.offset, indexSize, valueData.offset)
        }
        checkGlb(base != null || offset == 0, "GLB accessor without a buffer view has a byte offset.")
        val hasBounds = if (shape == "VEC3") {
            val min = accessor.optJSONArray("min")
            val max = accessor.optJSONArray("max")
            min != null && max != null && min.length() == 3 && max.length() == 3 &&
                (0..2).all { index ->
                    val lo = min.getDouble(index).toFloat()
                    val hi = max.getDouble(index).toFloat()
                    lo.isFinite() && hi.isFinite() && lo <= hi
                }
        } else false
        return Accessor(count, componentType, shape, base, sparse, hasBounds)
    }

    private fun validateIndices(accessor: Accessor, vertexCount: Int, bin: ByteBuffer) {
        checkGlb(accessor.shape == "SCALAR", "GLB primitive indices must be scalar.")
        val size = unsignedIndexSize(accessor.componentType)
        var sparseIndex = 0
        val sparse = accessor.sparse
        for (index in 0 until accessor.count) {
            val value = if (sparse != null && sparseIndex < sparse.count &&
                bin.unsigned(sparse.indices + sparseIndex * sparse.indexSize, sparse.indexSize) == index.toLong()
            ) {
                bin.unsigned(sparse.values + sparseIndex++ * size, size)
            } else {
                accessor.base?.let { bin.unsigned(it.offset + index * it.stride, size) } ?: 0L
            }
            checkGlb(value < vertexCount, "GLB primitive index exceeds its vertex count.")
        }
    }

    private fun validateTextures(root: JSONObject, views: List<BufferView>, bin: ByteBuffer) {
        val images = root.array("images")
        val samplers = root.array("samplers")
        var totalPixels = 0L
        images.objects { image ->
            val uri = image.optString("uri")
            val bytes = if (image.has("uri")) {
                checkGlb(!image.has("bufferView") &&
                    (uri.startsWith("data:image/png;base64,") || uri.startsWith("data:image/jpeg;base64,")),
                    "GLB images must be embedded PNG or JPEG textures.")
                try {
                    Base64.decode(uri.substringAfter(','), Base64.DEFAULT)
                } catch (error: IllegalArgumentException) {
                    throw GlbValidationException("Invalid embedded GLB texture data.", error)
                }
            } else {
                checkGlb(image.optString("mimeType") in setOf("image/png", "image/jpeg"),
                    "GLB images must be embedded PNG or JPEG textures.")
                val view = views.index(image.integer("bufferView"), "image buffer view")
                ByteArray(view.length).also {
                    val encoded = bin.duplicate()
                    encoded.position(view.offset)
                    encoded.get(it)
                }
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            checkGlb(options.outMimeType in setOf("image/png", "image/jpeg") &&
                options.outWidth in 1..MAX_TEXTURE_SIDE && options.outHeight in 1..MAX_TEXTURE_SIDE,
                "Invalid GLB texture or texture exceeds 4096 pixels per side.")
            totalPixels += options.outWidth.toLong() * options.outHeight
            checkGlb(totalPixels <= MAX_TEXTURE_PIXELS, "GLB exceeds the combined texture size limit.")
        }
        root.array("textures").objects { texture ->
            checkIndex(texture.integer("source"), images.length(), "texture source")
            if (texture.has("sampler")) checkIndex(texture.integer("sampler"), samplers.length(), "sampler")
        }
    }

    private fun validateTextureInfo(material: JSONObject, key: String, textureCount: Int) {
        if (!material.has(key)) return
        val info = material.getJSONObject(key)
        checkIndex(info.integer("index"), textureCount, "texture")
        checkGlb(info.integer("texCoord", 0) in 0..7, "Unsupported GLB texture coordinate set.")
    }

    private fun selectScene(root: JSONObject, meshCount: Int): Boolean {
        val nodes = root.array("nodes")
        val parents = IntArray(nodes.length()) { -1 }
        val meshes = IntArray(nodes.length()) { -1 }
        val children = nodes.objects { node ->
            for ((key, size) in listOf("matrix" to 16, "translation" to 3, "rotation" to 4, "scale" to 3)) {
                if (!node.has(key)) continue
                val values = node.getJSONArray(key)
                checkGlb(values.length() == size &&
                    (0 until size).all { values.getDouble(it).toFloat().isFinite() },
                    "Invalid GLB node transform.")
            }
            val indices = node.array("children")
            IntArray(indices.length()) { indices.integer(it) }
        }
        for (index in children.indices) {
            val node = nodes.getJSONObject(index)
            if (node.has("mesh")) {
                meshes[index] = node.integer("mesh").also { checkIndex(it, meshCount, "mesh") }
            }
            for (child in children[index]) {
                checkIndex(child, nodes.length(), "child node")
                checkGlb(parents[child] == -1, "A GLB node has more than one parent.")
                parents[child] = index
            }
        }
        // Bound the depth passed to the native loader and detect cycles even in unused nodes.
        val roots = children.indices.filter { parents[it] == -1 }
        var visited = 0
        fun visit(index: Int, depth: Int): Boolean {
            checkGlb(depth <= 128, "GLB node hierarchy is too deep.")
            visited++
            var hasMesh = meshes[index] >= 0
            children[index].forEach { hasMesh = visit(it, depth + 1) || hasMesh }
            return hasMesh
        }
        val nodeHasMesh = BooleanArray(nodes.length())
        for (index in roots) nodeHasMesh[index] = visit(index, 0)
        checkGlb(visited == nodes.length(), "GLB node hierarchy contains a cycle.")
        val scenes = root.array("scenes")
        val sceneIndex = root.integer("scene", 0)
        checkIndex(sceneIndex, scenes.length(), "scene")
        for (index in 0 until scenes.length()) {
            val sceneRoots = scenes.getJSONObject(index).array("nodes")
            var hasMesh = false
            for (position in 0 until sceneRoots.length()) {
                val node = sceneRoots.integer(position)
                checkIndex(node, nodes.length(), "scene root")
                checkGlb(parents[node] == -1, "GLB scene references a non-root node.")
                hasMesh = hasMesh || nodeHasMesh[node]
            }
            if (index == sceneIndex) checkGlb(hasMesh, "The GLB scene contains no visible mesh.")
        }

        val selectedScene = scenes.getJSONObject(sceneIndex)
        val selectedRoots = selectedScene.array("nodes")
        val included = BooleanArray(nodes.length())
        fun include(index: Int) {
            if (included[index]) return
            included[index] = true
            children[index].forEach(::include)
        }
        for (index in 0 until selectedRoots.length()) include(selectedRoots.integer(index))
        if (scenes.length() == 1 && included.all { it }) return false

        // Filament creates renderables even for nodes outside the selected scene.
        // Keep node indices stable and strip inactive geometry from its input.
        for (index in included.indices) {
            if (!included[index]) nodes.put(index, JSONObject())
        }
        root.put("scenes", JSONArray().put(selectedScene)).put("scene", 0)
        return true
    }

    private fun componentSize(componentType: Int): Int = when (componentType) {
        5120, 5121 -> 1
        5122, 5123 -> 2
        5125, 5126 -> 4
        else -> throw GlbValidationException("Invalid GLB accessor component type.")
    }

    private fun unsignedIndexSize(componentType: Int): Int = when (componentType) {
        5121, 5123, 5125 -> componentSize(componentType)
        else -> throw GlbValidationException("Invalid GLB index component type.")
    }

    private fun alignedColumnSize(size: Int) = (size + 3) and -4

    private fun ByteBuffer.unsigned(offset: Int, size: Int): Long = when (size) {
        1 -> get(offset).toLong() and 0xff
        2 -> getShort(offset).toLong() and 0xffff
        else -> getInt(offset).toLong() and 0xffffffffL
    }

    private data class Region(val offset: Int, val stride: Int)
    private data class Sparse(val count: Int, val indices: Int, val indexSize: Int, val values: Int)
    private data class Accessor(
        val count: Int,
        val componentType: Int,
        val shape: String,
        val base: Region?,
        val sparse: Sparse?,
        val hasBounds: Boolean,
    )

    private data class BufferView(val offset: Int, val length: Int, val stride: Int) {
        fun region(relativeOffset: Int, count: Int, elementSize: Int, componentSize: Int): Region {
            val step = if (stride == 0) elementSize else stride
            val end = relativeOffset.toLong() + (count - 1L) * step + elementSize
            checkGlb(relativeOffset >= 0 && step >= elementSize && end <= length &&
                relativeOffset % componentSize == 0 && (offset + relativeOffset) % componentSize == 0,
                "GLB accessor is outside its buffer view or misaligned.")
            return Region(offset + relativeOffset, step)
        }
    }

    private fun JSONObject.array(key: String): JSONArray = if (has(key)) getJSONArray(key) else JSONArray()

    private inline fun <T> JSONArray.objects(read: (JSONObject) -> T): List<T> {
        checkGlb(length() <= MAX_RECORDS, "GLB metadata exceeds the object count limit.")
        return List(length()) { read(getJSONObject(it)) }
    }

    private fun JSONObject.integer(key: String, default: Int? = null): Int =
        if (!has(key) && default != null) default else integer(get(key))

    private fun JSONArray.integer(index: Int): Int = integer(get(index))

    private fun integer(value: Any): Int {
        checkGlb(value is Number, "Invalid numeric value in GLB metadata.")
        val number = (value as Number).toDouble()
        val integer = number.toInt()
        checkGlb(number == integer.toDouble(), "Expected a bounded integer in GLB metadata.")
        return integer
    }

    private fun <T> List<T>.index(index: Int, what: String): T {
        checkIndex(index, size, what)
        return this[index]
    }

    private fun checkIndex(index: Int, size: Int, what: String) =
        checkGlb(index in 0 until size, "Invalid GLB $what index.")

    private fun checkGlb(condition: Boolean, message: String) {
        if (!condition) throw GlbValidationException(message)
    }
}
