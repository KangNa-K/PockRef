package com.pockref.app.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CanvasWatermark
import com.pockref.app.model.ColorAdjust
import com.pockref.app.model.CropRect
import com.pockref.app.model.ImageAlignment
import com.pockref.app.model.MarkupDocument
import com.pockref.app.model.MarkupLayer
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Model3DJson
import com.pockref.app.model.Size2D
import com.pockref.app.model.WatermarkMode
import com.pockref.core.NativePatch
import java.io.File
import java.math.BigInteger
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import org.json.JSONArray
import org.json.JSONObject

/** Session-scoped mapper. Callers serialize access together with their native session. */
class SceneJsonMapper(
    private val sources: CoreSourceStore,
    private val resolveBytes: ((SceneImage) -> ByteArray?)? = null,
) {
    private var retained = JSONObject()
    private var retainedImages = emptyMap<String, JSONObject>()

    internal fun beginScene(scene: PockRefScene) {
        retain(extensionsFor(scene) ?: JSONObject())
    }

    fun toJson(scene: PockRefScene, sourceFile: File? = null): String {
        extensionsFor(scene)?.let { retain(it) }
        val known = metadataObject(scene)
            .put("images", array(scene.images) { imageObject(it, sourceFile) })
            .put("groups", groupsArray(scene))
        copyFields(markupObject(scene), known)
        val merged = CoreJson.merge(retained, known)
        retain(merged)
        remember(scene)
        return merged.toString()
    }

    fun fromJson(json: String, existing: PockRefScene? = null): PockRefScene {
        val document = CoreJson.objectFrom(json)
        val scene = decodeScene(document, existing)
        retain(document)
        remember(scene)
        return scene
    }

    fun imageToJson(image: SceneImage): String = imageObject(image).toString()

    internal fun imageObject(image: SceneImage, sourceFile: File? = null): JSONObject {
        val source = sources.sourceFor(image, sourceFile, resolveBytes)
        val known = JSONObject()
            .put("id", image.id).put("name", image.name).put("mimeType", image.mimeType)
            .put("intrinsicWidth", image.intrinsicWidth).put("intrinsicHeight", image.intrinsicHeight)
            .put("center", point(image.center)).put("displaySize", size(image.displaySize))
            .put("colorAdjust", JSONObject().put("brightness", image.colorAdjust.brightness)
                .put("contrast", image.colorAdjust.contrast).put("saturation", image.colorAdjust.saturation))
            .put("posterizeLevels", image.posterizeLevels ?: JSONObject.NULL)
            .put("rotationDegrees", image.rotationDegrees).put("scale", image.scale)
            .put("flipX", image.flipX).put("flipY", image.flipY).put("zIndex", image.zIndex)
            .put("initialCenter", point(image.initialCenter)).put("initialDisplaySize", size(image.initialDisplaySize))
            .put("locked", image.locked).put("showsOriginalResolution", image.showsOriginalResolution)
            .put("cropRect", image.cropRect?.let {
                JSONObject().put("left", it.left).put("top", it.top).put("right", it.right).put("bottom", it.bottom)
            } ?: JSONObject.NULL)
            .put("source", sourceObject(source))
            .put("model3D", image.model3D?.let(Model3DJson::encode) ?: JSONObject.NULL)
        return CoreJson.merge(retainedById("images", image.id), known)
    }

    internal fun groupsArray(scene: PockRefScene): JSONArray = array(scene.groups, ::groupObject)
        .let { known ->
            val previous = JSONObject().put("groups", retained.optJSONArray("groups") ?: JSONArray())
            CoreJson.merge(previous, JSONObject().put("groups", known)).getJSONArray("groups")
        }

    private fun groupObject(group: SceneGroup): JSONObject = JSONObject()
        .put("id", group.id).put("name", group.name).put("imageIds", JSONArray(group.imageIds))
        .putColor("backgroundColor", group.backgroundColor)
        .put("backgroundOpacity", group.backgroundOpacity).put("movesAsUnit", group.movesAsUnit)
        .put("positionLocked", group.positionLocked)

    internal fun metadataObject(scene: PockRefScene): JSONObject = JSONObject()
        .put("version", scene.version).put("name", scene.name)
        .putColor("backgroundColor", scene.backgroundColor)
        .put("backgroundColorIsPersisted", scene.backgroundColorIsPersisted)
        .put("requiresGroupFlattening", scene.requiresGroupFlattening)
        .put("defaultSpacing", size(scene.defaultSpacing)).put("defaultAlignment", scene.defaultAlignment.ordinal)
        .put("markupSourceMetadata", scene.markupSourceMetadata ?: JSONObject.NULL)
        .put("markupCompatibilityWarning", scene.markupCompatibilityWarning ?: JSONObject.NULL)
        .put("watermark", watermarkObject(scene.watermark) ?: JSONObject.NULL)

    internal fun markupObject(scene: PockRefScene): JSONObject {
        val strokes = array(scene.markupStrokes, ::strokeObject)
        val texts = array(scene.markupTexts, ::textObject)
        val layers = array(scene.markupLayers, ::layerObject)
        val known = JSONObject().put("markupStrokes", strokes).put("markupTexts", texts)
            .put("markupLayers", layers).put("activeMarkupLayerId", scene.activeMarkupLayerId)
            .put("markupSourceMetadata", scene.markupSourceMetadata ?: JSONObject.NULL)
            .put("markupCompatibilityWarning", scene.markupCompatibilityWarning ?: JSONObject.NULL)
            .put("watermark", watermarkObject(scene.watermark) ?: JSONObject.NULL)
        return JSONObject().also { result ->
            val previous = JSONObject()
            known.keys().forEach { key -> if (retained.has(key)) previous.put(key, retained.get(key)) }
            val merged = CoreJson.merge(previous, known)
            known.keys().forEach { result.put(it, merged.get(it)) }
        }
    }

    private fun strokeObject(stroke: CanvasMarkupStroke): JSONObject = JSONObject()
        .put("id", stroke.id).putColor("color", stroke.color)
        .put("lineWidth", stroke.lineWidth).put("points", array(stroke.points, ::point))
        .put("kind", stroke.kind).put("opacity", stroke.opacity).put("rotation", stroke.rotation)
        .put("locked", stroke.locked).put("zOrder", stroke.zOrder).put("layerId", stroke.layerId)
        .put("sourceJson", stroke.sourceJson ?: JSONObject.NULL)

    private fun textObject(text: CanvasMarkupText): JSONObject = JSONObject()
        .put("id", text.id).put("text", text.text).put("position", point(text.position))
        .putColor("color", text.color).put("fontSize", text.fontSize).put("rotation", text.rotation)
        .put("opacity", text.opacity).put("locked", text.locked).put("zOrder", text.zOrder)
        .put("boxSize", text.boxSize?.let(::size) ?: JSONObject.NULL)
        .put("sourceJson", text.sourceJson ?: JSONObject.NULL).put("textPadding", text.textPadding)
        .put("layerId", text.layerId)

    private fun layerObject(layer: MarkupLayer): JSONObject = JSONObject()
        .put("id", layer.id).put("name", layer.name).put("visible", layer.visible)
        .put("locked", layer.locked).put("opacity", layer.opacity).put("zOrder", layer.zOrder)

    /** Project record deltas while retaining untouched Kotlin objects and source-backed image data. */
    internal fun applyPatch(current: PockRefScene, patch: NativePatch): PockRefScene {
        val changed = CoreJson.arrayFrom(patch.imagesJson).objects()
        val removed = patch.removedImageIds
        val groups = patch.groupsJson?.let { CoreJson.objectFrom(it) }
        val markup = patch.markupJson?.let { CoreJson.objectFrom(it) }
        val metadata = patch.metadataJson?.let { CoreJson.objectFrom(it) }
        if (changed.isEmpty() && removed.isEmpty() && patch.imageOrder == null && groups == null && markup == null && metadata == null) return current

        fun validateIds(ids: List<String>): List<String> = ids.also {
            require(it.all(String::isNotEmpty) && it.size == it.toSet().size) { "Invalid or duplicate patch IDs" }
        }

        fun stringIds(values: JSONArray): List<String> = validateIds((0 until values.length()).map { index ->
            values.get(index) as? String ?: error("Patch IDs must be strings")
        })

        fun recordIds(records: List<JSONObject>): List<String> = validateIds(records.map {
            it.get("id") as? String ?: error("Record IDs must be strings")
        })

        val previous = extensionsFor(current) ?: retained
        val next = JSONObject()
        copyFields(previous, next)
        var images = current.images
        if (changed.isNotEmpty() || removed.isNotEmpty() || patch.imageOrder != null) {
            val changedIds = recordIds(changed)
            val removedIds = validateIds(removed).toSet()
            val currentIds = validateIds(current.images.map { it.id })
            require(changedIds.none { it in removedIds }) { "Patch both removes and updates an image" }
            val oldImages = current.images.associateBy { it.id }
            val updated = current.images.associateByTo(linkedMapOf()) { it.id }
            val documents = previous.optJSONArray("images")?.objects().orEmpty()
                .associateByTo(linkedMapOf()) { it.getString("id") }
            removedIds.forEach(updated::remove)
            removedIds.forEach(documents::remove)
            changed.forEach { value ->
                val id = value.getString("id")
                // Upserts carry complete records, including their extension fields.
                val document = CoreJson.copy(value)
                val old = oldImages[id]
                val decoded = decodeImage(document, old)
                updated[id] = old?.takeIf { it == decoded } ?: decoded
                documents[id] = document
            }
            val order = patch.imageOrder?.let(::validateIds) ?: updated.keys.toList()
            require(order.size == updated.size && order.toSet() == updated.keys) {
                "Image patch order must contain every retained ID exactly once"
            }
            if (order != currentIds || current.images.indices.any { updated[currentIds[it]] !== current.images[it] }) {
                images = order.map(updated::getValue)
            }
            next.put("images", array(images) { image -> documents[image.id] ?: imageObject(image) })
        }

        fun <T> projectCollection(
            key: String,
            delta: JSONObject,
            items: List<T>,
            recordId: (T) -> String,
            encode: (T) -> JSONObject,
            decode: (JSONObject) -> T,
        ): List<T> {
            require(delta.keys().asSequence().all { it in setOf("upsert", "removedIds", "order") }) {
                "Unknown collection patch field"
            }
            val upsert = delta.getJSONArray("upsert").objects()
            val upsertIds = recordIds(upsert)
            val removedIds = stringIds(delta.getJSONArray("removedIds")).toSet()
            require(upsertIds.none { it in removedIds }) { "Patch both removes and updates a record" }
            val currentIds = validateIds(items.map(recordId))
            val updated = items.associateByTo(linkedMapOf(), recordId)
            val documents = previous.optJSONArray(key)?.objects().orEmpty()
                .associateByTo(linkedMapOf()) { it.getString("id") }
            removedIds.forEach(updated::remove)
            removedIds.forEach(documents::remove)
            upsert.forEach { value ->
                val id = value.getString("id")
                val old = updated[id]
                val document = CoreJson.copy(value)
                val decoded = decode(document)
                updated[id] = old?.takeIf { it == decoded } ?: decoded
                documents[id] = document
            }
            val order = if (delta.has("order")) stringIds(delta.getJSONArray("order")) else updated.keys.toList()
            require(order.size == updated.size && order.toSet() == updated.keys) {
                "Collection patch order must contain every retained ID exactly once"
            }
            next.put(key, JSONArray().apply {
                order.forEach { id -> put(documents[id] ?: encode(updated.getValue(id))) }
            })
            return if (order == currentIds && items.indices.all { updated[currentIds[it]] === items[it] }) items
                else order.map(updated::getValue)
        }

        var result = current.copy(images = images)
        if (groups != null) result = result.copy(groups = projectCollection(
            "groups", groups, current.groups, SceneGroup::id, ::groupObject, ::decodeGroup,
        ))
        if (markup != null) {
            require(markup.keys().asSequence().all {
                it in setOf("markupStrokes", "markupTexts", "markupLayers", "activeMarkupLayerId")
            }) { "Unknown markup patch field" }
            if (markup.has("markupStrokes")) result = result.copy(markupStrokes = projectCollection(
                "markupStrokes", markup.getJSONObject("markupStrokes"), current.markupStrokes,
                CanvasMarkupStroke::id, ::strokeObject, ::decodeStroke,
            ))
            if (markup.has("markupTexts")) result = result.copy(markupTexts = projectCollection(
                "markupTexts", markup.getJSONObject("markupTexts"), current.markupTexts,
                CanvasMarkupText::id, ::textObject, ::decodeText,
            ))
            if (markup.has("markupLayers")) result = result.copy(markupLayers = projectCollection(
                "markupLayers", markup.getJSONObject("markupLayers"), current.markupLayers,
                MarkupLayer::id, ::layerObject, ::decodeLayer,
            ))
            if (markup.has("activeMarkupLayerId")) {
                val active = markup.get("activeMarkupLayerId") as? String ?: error("Invalid active markup layer ID")
                next.put("activeMarkupLayerId", active)
                result = result.copy(activeMarkupLayerId = active)
            }
            validateIds(result.markupStrokes.map { it.id } + result.markupTexts.map { it.id })
            val layerIds = validateIds(result.markupLayers.map { it.id })
            require(layerIds.isEmpty() || result.activeMarkupLayerId in layerIds) { "Active markup layer does not exist" }
        }
        if (metadata != null) {
            require(metadata.keys().asSequence().all { it in setOf("upsert", "removedKeys") }) {
                "Unknown metadata patch field"
            }
            val upsert = metadata.getJSONObject("upsert")
            val removedKeys = stringIds(metadata.getJSONArray("removedKeys"))
            val reserved = setOf("images", "groups", "markupStrokes", "markupTexts", "markupLayers", "activeMarkupLayerId")
            require(upsert.keys().asSequence().none { it in reserved || it in removedKeys } &&
                removedKeys.none { it in reserved }) { "Invalid metadata patch keys" }
            // A changed top-level value replaces its previous value, including nested objects and nulls.
            removedKeys.forEach(next::remove)
            copyFields(upsert, next)
            result = decodeMarkup(upsert, decodeMetadata(next, result))
        }
        // Publish retained data only after every component has projected successfully.
        retain(next)
        remember(result)
        return result
    }

    private fun decodeScene(json: JSONObject, existing: PockRefScene?): PockRefScene {
        val previousImages = existing?.images?.associateBy { it.id }.orEmpty()
        val scene = (existing ?: PockRefScene()).copy(
            images = json.optJSONArray("images")?.objects().orEmpty().map { decodeImage(it, previousImages[it.getString("id")]) },
            groups = json.optJSONArray("groups")?.objects().orEmpty().map(::decodeGroup),
        )
        return decodeMarkup(json, decodeMetadata(json, scene))
    }

    private fun decodeMetadata(json: JSONObject, scene: PockRefScene): PockRefScene = scene.copy(
        version = json.optInt("version", scene.version), name = json.optString("name", scene.name),
        backgroundColor = json.color("backgroundColor", scene.backgroundColor),
        backgroundColorIsPersisted = json.optBoolean("backgroundColorIsPersisted", scene.backgroundColorIsPersisted),
        requiresGroupFlattening = json.optBoolean("requiresGroupFlattening", scene.requiresGroupFlattening),
        defaultSpacing = json.optJSONObject("defaultSpacing")?.let(::decodeSize) ?: scene.defaultSpacing,
        defaultAlignment = json.optionalInt("defaultAlignment")?.let {
            ImageAlignment.entries.getOrNull(it) ?: error("Unknown image alignment ordinal $it")
        } ?: scene.defaultAlignment,
    )

    private fun decodeImage(json: JSONObject, existing: SceneImage? = null): SceneImage {
        val source = decodeSource(json.getJSONObject("source"))
        val center = decodePoint(json.getJSONObject("center"))
        val displaySize = decodeSize(json.getJSONObject("displaySize"))
        val adjust = json.optJSONObject("colorAdjust")
        val sameSource = existing?.sourcePath == source.path && existing.sourceOffset.toULong() == source.offset &&
            existing.sourceLength.toULong() == source.length && existing.sourceHash == source.hash
        return SceneImage(
            id = json.getString("id"), name = json.getString("name"), mimeType = json.getString("mimeType"),
            imageBytes = if (sameSource) existing.imageBytes else ByteArray(0),
            intrinsicWidth = json.getInt("intrinsicWidth"), intrinsicHeight = json.getInt("intrinsicHeight"),
            center = center, displaySize = displaySize,
            colorAdjust = ColorAdjust(adjust?.float("brightness") ?: 0f, adjust?.float("contrast") ?: 0f, adjust?.float("saturation") ?: 0f),
            posterizeLevels = json.optionalInt("posterizeLevels"), rotationDegrees = json.float("rotationDegrees"),
            scale = json.float("scale", 1f), flipX = json.optBoolean("flipX"), flipY = json.optBoolean("flipY"),
            zIndex = json.optInt("zIndex"),
            initialCenter = json.optJSONObject("initialCenter")?.let(::decodePoint) ?: center,
            initialDisplaySize = json.optJSONObject("initialDisplaySize")?.let(::decodeSize) ?: displaySize,
            locked = json.optBoolean("locked"), showsOriginalResolution = json.optBoolean("showsOriginalResolution"),
            cropRect = json.optJSONObject("cropRect")?.let { CropRect(it.float("left"), it.float("top"), it.float("right", 1f), it.float("bottom", 1f)) },
            sourcePath = source.path, sourceOffset = source.offset.toLong(), sourceLength = source.length.toLong(), sourceHash = source.hash,
            model3D = json.optJSONObject("model3D")?.let(Model3DJson::decode),
        )
    }

    private fun decodeGroup(json: JSONObject): SceneGroup = SceneGroup(
        id = json.getString("id"), name = json.optString("name", "组"),
        imageIds = json.getJSONArray("imageIds").let { ids -> (0 until ids.length()).map { ids.getString(it) } },
        backgroundColor = json.color("backgroundColor", Color.Black),
        backgroundOpacity = json.float("backgroundOpacity"), movesAsUnit = json.optBoolean("movesAsUnit", true),
        positionLocked = json.optBoolean("positionLocked"),
    )

    private fun decodeMarkup(json: JSONObject, scene: PockRefScene): PockRefScene = scene.copy(
        markupStrokes = json.optJSONArray("markupStrokes")?.objects()?.map(::decodeStroke) ?: scene.markupStrokes,
        markupTexts = json.optJSONArray("markupTexts")?.objects()?.map(::decodeText) ?: scene.markupTexts,
        markupLayers = json.optJSONArray("markupLayers")?.objects()?.map(::decodeLayer) ?: scene.markupLayers,
        activeMarkupLayerId = json.optString("activeMarkupLayerId", scene.activeMarkupLayerId),
        markupSourceMetadata = if (json.has("markupSourceMetadata")) json.nullableString("markupSourceMetadata") else scene.markupSourceMetadata,
        markupCompatibilityWarning = if (json.has("markupCompatibilityWarning")) json.nullableString("markupCompatibilityWarning") else scene.markupCompatibilityWarning,
        watermark = if (json.has("watermark")) json.optJSONObject("watermark")?.let { watermark ->
            val source = decodeSource(watermark.getJSONObject("source"))
            val retainedSource = retained.optJSONObject("watermark")?.optJSONObject("source")?.let(::decodeSource)
            val bytes = if (retainedSource == source && scene.watermark != null) scene.watermark.imageBytes else sources.read(source)
            CanvasWatermark(
                imageBytes = bytes, mimeType = watermark.optString("mimeType", "image/png"),
                name = watermark.optString("name", "watermark.png"), enabled = watermark.optBoolean("enabled", true),
                mode = WatermarkMode.valueOf(watermark.optString("mode", "TILED")), opacity = watermark.float("opacity", 0.22f),
                scale = watermark.float("scale", 0.28f), rotationDegrees = watermark.float("rotationDegrees", -25f),
                spacingX = watermark.float("spacingX", 48f), spacingY = watermark.float("spacingY", 48f), locked = watermark.optBoolean("locked", true),
            )
        } else scene.watermark,
    )

    private fun decodeStroke(json: JSONObject): CanvasMarkupStroke = CanvasMarkupStroke(
        id = json.getString("id"), color = json.color("color", Color(0xFFE53935)),
        lineWidth = json.float("lineWidth", 4f), points = json.getJSONArray("points").objects().map(::decodePoint),
        kind = json.optString("kind", "pen"), opacity = json.float("opacity", 1f), rotation = json.float("rotation"),
        locked = json.optBoolean("locked"), zOrder = json.optInt("zOrder"), sourceJson = json.nullableString("sourceJson"),
        layerId = json.optString("layerId", MarkupDocument.DEFAULT_LAYER_ID),
    )

    private fun decodeText(json: JSONObject): CanvasMarkupText = CanvasMarkupText(
        id = json.getString("id"), text = json.getString("text"), position = decodePoint(json.getJSONObject("position")),
        color = json.color("color", Color(0xFFE53935)), fontSize = json.float("fontSize", 80f),
        rotation = json.float("rotation"), opacity = json.float("opacity", 1f), locked = json.optBoolean("locked"),
        zOrder = json.optInt("zOrder"), boxSize = json.optJSONObject("boxSize")?.let(::decodeSize),
        sourceJson = json.nullableString("sourceJson"), textPadding = json.float("textPadding"),
        layerId = json.optString("layerId", MarkupDocument.DEFAULT_LAYER_ID),
    )

    private fun decodeLayer(json: JSONObject): MarkupLayer = MarkupLayer(
        json.getString("id"), json.optString("name", "标记"), json.optBoolean("visible", true),
        json.optBoolean("locked"), json.float("opacity", 1f), json.optInt("zOrder"),
    )

    private fun retainedById(key: String, id: String): JSONObject? = if (key == "images") retainedImages[id] else null

    private fun retain(document: JSONObject) {
        retained = document
        retainedImages = document.optJSONArray("images")?.objects().orEmpty().associateBy { it.getString("id") }
    }

    internal fun remember(scene: PockRefScene) {
        synchronized(extensions) {
            drainExtensions()
            extensions[SceneIdentity(scene, extensionQueue)] = retained
        }
    }

    private fun sourceObject(source: CoreSourceRef): JSONObject = JSONObject().put("path", source.path)
        .put("offset", BigInteger(source.offset.toString())).put("length", BigInteger(source.length.toString()))
        .put("hash", source.hash.orEmpty())

    private fun watermarkObject(watermark: CanvasWatermark?): JSONObject? = watermark?.let {
        JSONObject().put("source", sourceObject(sources.preparedSource(it.imageBytes) ?: sources.put(it.imageBytes)))
            .put("mimeType", it.mimeType).put("name", it.name).put("enabled", it.enabled)
            .put("mode", it.mode.name).put("opacity", it.opacity).put("scale", it.scale)
            .put("rotationDegrees", it.rotationDegrees).put("spacingX", it.spacingX)
            .put("spacingY", it.spacingY).put("locked", it.locked)
    }

    private fun decodeSource(json: JSONObject): CoreSourceRef = CoreSourceRef(
        path = json.getString("path"), offset = json.get("offset").toString().toULong(),
        length = json.get("length").toString().toULong(), hash = json.nullableString("hash")?.ifEmpty { null },
    )

    private fun point(value: Offset): JSONObject = JSONObject().put("x", value.x).put("y", value.y)
    private fun size(value: Size2D): JSONObject = JSONObject().put("width", value.width).put("height", value.height)
    private fun decodePoint(json: JSONObject): Offset = Offset(json.float("x"), json.float("y"))
    private fun decodeSize(json: JSONObject): Size2D = Size2D(json.float("width"), json.float("height"))
    private fun JSONObject.float(key: String, default: Float = 0f): Float =
        (if (has(key)) getDouble(key).toFloat() else default).also { require(it.isFinite()) { "Non-finite $key" } }
    private fun JSONObject.optionalInt(key: String): Int? = if (!has(key) || isNull(key)) null else getInt(key)
    private fun JSONObject.nullableString(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
    private fun JSONObject.putColor(key: String, color: Color): JSONObject =
        put(key, color.toArgb().toLong() and 0xffffffffL).put("${key}Value", color.value.toString())
    private fun JSONObject.color(key: String, default: Color): Color {
        if (!has(key)) return default
        val argb = getLong(key).also { require(it in 0..0xffffffffL) { "Invalid ARGB color" } }
        val packed = nullableString("${key}Value")?.toULongOrNull()?.let { Color(it) }
        return packed?.takeIf { it.toArgb().toLong() and 0xffffffffL == argb } ?: Color(argb.toInt())
    }

    private fun <T> array(values: List<T>, encode: (T) -> JSONObject): JSONArray = JSONArray().apply { values.forEach { put(encode(it)) } }
    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
    private fun copyFields(from: JSONObject, to: JSONObject) { from.keys().forEach { to.put(it, from.get(it)) } }

    companion object {
        private val extensionQueue = ReferenceQueue<PockRefScene>()
        private val extensions = HashMap<SceneIdentity, JSONObject>()

        internal fun transferExtensions(from: PockRefScene, to: PockRefScene) {
            synchronized(extensions) {
                drainExtensions()
                extensions[SceneIdentity(from)]?.let { extensions[SceneIdentity(to, extensionQueue)] = it }
            }
        }

        private fun extensionsFor(scene: PockRefScene): JSONObject? = synchronized(extensions) {
            drainExtensions()
            extensions[SceneIdentity(scene)]
        }

        private fun drainExtensions() {
            while (true) extensions.remove(extensionQueue.poll() ?: break)
        }

        private class SceneIdentity(scene: PockRefScene, queue: ReferenceQueue<PockRefScene>? = null) :
            WeakReference<PockRefScene>(scene, queue) {
            private val identity = System.identityHashCode(scene)
            override fun hashCode(): Int = identity
            override fun equals(other: Any?): Boolean = this === other ||
                other is SceneIdentity && get() != null && get() === other.get()
        }
    }
}
