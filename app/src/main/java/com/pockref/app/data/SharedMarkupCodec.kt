package com.pockref.app.data

import android.util.Base64
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CanvasWatermark
import com.pockref.app.model.MarkupLayer
import com.pockref.app.model.MarkupDocument
import com.pockref.app.model.Size2D
import com.pockref.app.model.WatermarkMode
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_WATERMARK_BYTES = 24 * 1024 * 1024
private const val MAX_WATERMARK_BASE64_LENGTH = 33_554_432

/** Apple Codable geometry uses arrays: CGPoint [x,y], CGRect [[x,y],[w,h]]. */
internal object SharedMarkupCodec {
    private val supported = setOf("pen", "highlighter", "line", "arrow", "rectangle", "ellipse", "polygon", "text")
    data class Decoded(
        val strokes: List<CanvasMarkupStroke>,
        val texts: List<CanvasMarkupText>,
        val layers: List<MarkupLayer> = listOf(MarkupLayer()),
        val activeLayerId: String = MarkupDocument.DEFAULT_LAYER_ID,
        val warning: String? = null,
        val watermark: CanvasWatermark? = null,
    )

    fun decode(metadata: JSONObject): Decoded? {
        require(!metadata.has("annotationDocument") || metadata.isNull("annotationDocument") ||
            metadata.optJSONObject("annotationDocument") != null) { "标记文档不是有效对象" }
        val document = metadata.optJSONObject("annotationDocument") ?: return if (
            !metadata.isNull("paperKitMarkup") || !metadata.isNull("markupLayer")
        ) Decoded(
            emptyList(),
            emptyList(),
            warning = "此文件包含未转换的 iOS 原生标记，请在 iOS 转换后编辑",
            watermark = decodeWatermark(metadata.optJSONObject("watermark")),
        ) else null
        val schemaVersion = document.optInt("schemaVersion", 1)
        if (schemaVersion !in 1..MarkupDocument.CURRENT_SCHEMA_VERSION) {
            return Decoded(
                emptyList(),
                emptyList(),
                warning = "暂不支持此标记文档版本，请保留原文件",
                watermark = decodeWatermark(metadata.optJSONObject("watermark")),
            )
        }
        val layers = decodeLayers(document)
        val layerIds = layers.first.map { it.id }.toSet()
        val fallbackLayerId = layers.first.first().id
        val items = document.getJSONArray("items")
        require(items.length() <= 100_000) { "标记对象数量超出安全限制" }
        val strokes = mutableListOf<CanvasMarkupStroke>()
        val texts = mutableListOf<CanvasMarkupText>()
        val ids = hashSetOf<String>()
        var pointCount = 0
        var unsupported = false
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            val id = item.getString("id")
            require(id.isNotBlank() && id.length <= 1024) { "标记对象 ID 无效" }
            require(ids.add(id)) { "标记对象 ID 重复" }
            val kind = item.getString("kind")
            if (kind !in supported) { unsupported = true; continue }
            val array = item.getJSONArray("points")
            pointCount += array.length()
            require(pointCount <= 2_000_000) { "标记采样数量超出安全限制" }
            var points = (0 until array.length()).map { point(array.getJSONArray(it)) }
            if (kind in setOf("rectangle", "ellipse")) item.optJSONArray("bounds")?.let {
                val origin = point(it.getJSONArray(0)); val size = point(it.getJSONArray(1))
                require(size.x >= 0 && size.y >= 0) { "无效形状尺寸" }
                points = listOf(origin, origin + size)
            }
            val color = color(item.getJSONObject("color"))
            val opacity = finite(item, "opacity", 1.0).coerceIn(0f, 1f)
            val rotation = finite(item, "rotation", 0.0)
            val locked = item.optBoolean("locked", false)
            val order = item.optInt("zOrder", index)
            val layerId = item.optString("layerId", fallbackLayerId)
                .takeIf { it in layerIds } ?: fallbackLayerId
            if (kind == "text") {
                val bounds = item.optJSONArray("bounds")
                val origin = bounds?.let { point(it.getJSONArray(0)) } ?: points.firstOrNull() ?: Offset.Zero
                val size = bounds?.let { point(it.getJSONArray(1)) }
                require(size == null || (size.x >= 0 && size.y >= 0)) { "无效文本尺寸" }
                val font = finite(item, "textFontSize", (size?.y?.div(2f) ?: 24f).toDouble())
                require(font in 0.01f..10000f) { "文本字号超出安全限制" }
                require(item.optString("text", "").length <= 1_000_000) { "文本长度超出安全限制" }
                texts += CanvasMarkupText(id, item.optString("text", ""),
                    origin + (size ?: Offset.Zero) / 2f, color, font, rotation, opacity, locked, order,
                    size?.let { Size2D(it.x.coerceAtLeast(0f), it.y.coerceAtLeast(0f)) }, item.toString(),
                    finite(item, "textPadding", 0.0).coerceAtLeast(0f),
                    layerId)
            } else {
                val width = finite(item, "lineWidth", 4.0)
                require(width in 0.01f..10000f) { "标记线宽超出安全限制" }
                strokes += CanvasMarkupStroke(id, color, width,
                    points, kind, opacity, rotation, locked, order, item.toString(),
                    layerId)
            }
        }
        val opaquePencil = !metadata.isNull("markupLayer") &&
            !document.optBoolean("nativeArchivesAreStale", false) &&
            !document.optBoolean("includesPencilKitContent", false)
        val opaquePaper = !metadata.isNull("paperKitMarkup") &&
            !document.optBoolean("nativeArchivesAreStale", false) &&
            !document.optBoolean("includesPaperKitContent", false)
        return Decoded(strokes, texts, layers.first, layers.second, when {
            opaquePaper || opaquePencil -> "此文件包含尚未转换的 iOS 原生标记，请先在支持的 iOS 版本导出可编辑标记"
            unsupported -> "此文件含尚不支持的标记对象，已保留原始数据，暂不可编辑"
            else -> null
        }, decodeWatermark(metadata.optJSONObject("watermark")))
    }

    fun document(strokes: List<CanvasMarkupStroke>, texts: List<CanvasMarkupText>, original: JSONObject? = null): JSONObject {
        val result = original?.let { JSONObject(it.toString()) } ?: JSONObject()
        result.put("schemaVersion", MarkupDocument.CURRENT_SCHEMA_VERSION)
        result.put("nativeArchivesAreStale", true)
        val items = (strokes.map { stroke ->
            val item = stroke.sourceJson?.let(::JSONObject) ?: JSONObject()
            common(item, stroke.id, stroke.kind, stroke.color, stroke.opacity, stroke.rotation, stroke.locked, stroke.zOrder, stroke.layerId)
            item.put("points", points(stroke.points)).put("lineWidth", stroke.lineWidth)
            if (stroke.kind == "rectangle" || stroke.kind == "ellipse") {
                val a = stroke.points.firstOrNull() ?: Offset.Zero
                val b = stroke.points.lastOrNull() ?: a
                item.put("bounds", JSONArray().put(point(Offset(minOf(a.x,b.x), minOf(a.y,b.y))))
                    .put(point(Offset(kotlin.math.abs(b.x-a.x), kotlin.math.abs(b.y-a.y)))))
            }
            item
        } + texts.map { text ->
            val item = text.sourceJson?.let(::JSONObject) ?: JSONObject()
            common(item, text.id, "text", text.color, text.opacity, text.rotation, text.locked, text.zOrder, text.layerId)
            val size = text.boxSize ?: Size2D((text.text.lines().maxOfOrNull { it.length } ?: 1) * text.fontSize,
                text.text.lines().size * text.fontSize * 1.2f)
            val origin = text.position - Offset(size.width, size.height) / 2f
            item.put("points", points(listOf(origin, origin + Offset(size.width, size.height))))
                .put("bounds", JSONArray().put(point(origin)).put(point(Offset(size.width, size.height))))
                .put("text", text.text).put("textFontSize", text.fontSize).put("lineWidth", 0)
                .put("textPadding", text.textPadding)
            item
        }).sortedBy { it.getInt("zOrder") }
        result.put("items", JSONArray(items))
        return result
    }

    fun metadata(
        strokes: List<CanvasMarkupStroke>,
        texts: List<CanvasMarkupText>,
        source: String?,
        layers: List<MarkupLayer> = listOf(MarkupLayer()),
        activeLayerId: String = MarkupDocument.DEFAULT_LAYER_ID,
        watermark: CanvasWatermark? = null,
    ): JSONObject {
        val root = source?.let(::JSONObject) ?: JSONObject()
        // Unsupported archives must remain byte-for-byte semantically intact until migrated.
        if (source != null && decode(root)?.warning != null) {
            if (watermark == null) root.remove("watermark")
            else root.put("watermark", encodeWatermark(watermark))
            return root
        }
        val decoded = decode(root)
        val requestedLayers = layers.ifEmpty { listOf(MarkupLayer()) }
        val annotationSource = root.optJSONObject("annotationDocument")
        val sourceLayers = decoded?.layers.orEmpty()
        val sourceActiveLayer = decoded?.activeLayerId
        val hasCurrentDocument = decoded != null &&
            annotationSource?.optInt("schemaVersion", 1) == MarkupDocument.CURRENT_SCHEMA_VERSION &&
            annotationSource.has("layers") &&
            decoded.strokes == strokes && decoded.texts == texts &&
            sourceLayers == requestedLayers && sourceActiveLayer == activeLayerId &&
            watermarksEqual(decoded.watermark, watermark)
        if (hasCurrentDocument) return root
        val annotation = document(strokes, texts, root.optJSONObject("annotationDocument"))
        annotation.put("layers", JSONArray(requestedLayers.map { layer ->
            JSONObject().apply {
                put("id", layer.id)
                put("name", layer.name)
                put("visible", layer.visible)
                put("locked", layer.locked)
                put("opacity", layer.opacity.coerceIn(0f, 1f))
                put("zOrder", layer.zOrder)
            }
        }))
        annotation.put("activeLayerId", activeLayerId)
        root.put("annotationDocument", annotation)
        if (watermark == null) {
            root.remove("watermark")
        } else {
            root.put("watermark", encodeWatermark(watermark))
        }
        return root
    }

    private fun encodeWatermark(watermark: CanvasWatermark): JSONObject = JSONObject().apply {
        put("mimeType", watermark.mimeType)
        put("name", watermark.name)
        put("enabled", watermark.enabled)
        put("mode", watermark.mode.name)
        put("opacity", watermark.opacity.coerceIn(0f, 1f))
        put("scale", watermark.scale.coerceIn(0.01f, 4f))
        put("rotationDegrees", watermark.rotationDegrees)
        put("spacingX", watermark.spacingX.coerceAtLeast(0f))
        put("spacingY", watermark.spacingY.coerceAtLeast(0f))
        put("locked", watermark.locked)
        put("imageBase64", Base64.encodeToString(watermark.imageBytes, Base64.NO_WRAP))
    }

    private fun decodeWatermark(value: JSONObject?): CanvasWatermark? {
        if (value == null) return null
        val encoded = value.optString("imageBase64")
        if (encoded.isBlank()) return null
        require(encoded.length <= MAX_WATERMARK_BASE64_LENGTH) { "水印图片数据超出安全限制" }
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
            ?.also { require(it.size <= MAX_WATERMARK_BYTES) { "水印图片数据超出安全限制" } }
            ?.takeIf { it.isNotEmpty() } ?: return null
        val mode = runCatching { WatermarkMode.valueOf(value.optString("mode", WatermarkMode.TILED.name)) }
            .getOrDefault(WatermarkMode.TILED)
        return CanvasWatermark(
            imageBytes = bytes,
            mimeType = value.optString("mimeType", "image/png"),
            name = value.optString("name", "watermark.png"),
            enabled = value.optBoolean("enabled", true),
            mode = mode,
            opacity = value.optDouble("opacity", 0.22).toFloat().coerceIn(0f, 1f),
            scale = value.optDouble("scale", 0.28).toFloat().coerceIn(0.01f, 4f),
            rotationDegrees = value.optDouble("rotationDegrees", -25.0).toFloat(),
            spacingX = value.optDouble("spacingX", 48.0).toFloat().coerceAtLeast(0f),
            spacingY = value.optDouble("spacingY", 48.0).toFloat().coerceAtLeast(0f),
            locked = value.optBoolean("locked", true),
        )
    }

    private fun watermarksEqual(first: CanvasWatermark?, second: CanvasWatermark?): Boolean {
        if (first == null || second == null) return first == null && second == null
        return first.mimeType == second.mimeType &&
            first.name == second.name &&
            first.enabled == second.enabled &&
            first.mode == second.mode &&
            first.opacity == second.opacity &&
            first.scale == second.scale &&
            first.rotationDegrees == second.rotationDegrees &&
            first.spacingX == second.spacingX &&
            first.spacingY == second.spacingY &&
            first.locked == second.locked &&
            first.imageBytes.contentEquals(second.imageBytes)
    }

    private fun decodeLayers(document: JSONObject): Pair<List<MarkupLayer>, String> {
        val array = document.optJSONArray("layers")
        if (array == null || array.length() == 0) {
            return listOf(MarkupLayer()) to MarkupDocument.DEFAULT_LAYER_ID
        }
        val layers = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            MarkupLayer(
                id = item.optString("id").ifBlank { "markup-layer-$index" },
                name = item.optString("name", "标记").ifBlank { "标记" },
                visible = item.optBoolean("visible", true),
                locked = item.optBoolean("locked", false),
                opacity = item.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                zOrder = item.optInt("zOrder", index),
            )
        }.distinctBy { it.id }
        val safeLayers = layers.ifEmpty { listOf(MarkupLayer()) }
        return safeLayers to document.optString("activeLayerId", safeLayers.first().id).takeIf { id -> safeLayers.any { it.id == id } }
            .orEmpty().ifBlank { safeLayers.first().id }
    }

    private fun common(item: JSONObject, id: String, kind: String, color: Color, opacity: Float, rotation: Float, locked: Boolean, order: Int, layerId: String) {
        val argb = color.toArgb()
        item.put("id", id).put("kind", kind).put("opacity", opacity).put("rotation", rotation)
            .put("locked", locked).put("zOrder", order).put("layerId", layerId).put("color", JSONObject()
                .put("r", argb ushr 16 and 255).put("g", argb ushr 8 and 255).put("b", argb and 255).put("a", argb ushr 24))
    }
    private fun color(value: JSONObject): Color = Color(
        value.getInt("r").coerceIn(0,255), value.getInt("g").coerceIn(0,255),
        value.getInt("b").coerceIn(0,255), value.optInt("a",255).coerceIn(0,255))
    private fun finite(item: JSONObject, key: String, fallback: Double): Float = item.optDouble(key, fallback).toFloat().also {
        require(it.isFinite()) { "无效标记数值: $key" }
    }
    private fun point(value: JSONArray): Offset = Offset(value.getDouble(0).toFloat(), value.getDouble(1).toFloat()).also {
        require(it.x.isFinite() && it.y.isFinite() && kotlin.math.abs(it.x) <= 10_000_000f && kotlin.math.abs(it.y) <= 10_000_000f) { "无效标记坐标" }
    }
    private fun point(value: Offset) = JSONArray().put(value.x).put(value.y)
    private fun points(values: List<Offset>) = JSONArray(values.map(::point))
}
