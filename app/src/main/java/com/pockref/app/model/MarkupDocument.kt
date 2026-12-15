package com.pockref.app.model

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import java.util.UUID

/** Versioned vector representation used as the migration target for markup. */
data class MarkupDocument(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val layers: List<MarkupLayer> = listOf(MarkupLayer()),
    val objects: List<MarkupObject> = emptyList(),
    val activeLayerId: String = layers.firstOrNull()?.id ?: DEFAULT_LAYER_ID,
) {
    fun normalized(): MarkupDocument {
        val safeLayers = layers.ifEmpty { listOf(MarkupLayer()) }
        val ids = safeLayers.map { it.id }.toSet()
        val fallback = safeLayers.first().id
        return copy(
            schemaVersion = CURRENT_SCHEMA_VERSION,
            layers = safeLayers,
            activeLayerId = activeLayerId.takeIf { it in ids } ?: fallback,
            objects = objects.map { if (it.layerId in ids) it else it.copy(layerId = fallback) },
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        const val DEFAULT_LAYER_ID = "markup-default-layer"
    }
}

data class MarkupLayer(
    val id: String = MarkupDocument.DEFAULT_LAYER_ID,
    val name: String = "标记",
    val visible: Boolean = true,
    val locked: Boolean = false,
    val opacity: Float = 1f,
    val zOrder: Int = 0,
)

enum class MarkupObjectType { PATH, HIGHLIGHTER, LINE, ARROW, RECTANGLE, ELLIPSE, CLOUD, TEXT, IMAGE_STAMP }

data class MarkupGeometry(
    val points: List<Offset> = emptyList(),
    val bounds: Rect? = null,
    val text: String? = null,
    val imageUri: String? = null,
)

data class MarkupStyle(
    val color: Color = Color(0xFFE53935),
    val opacity: Float = 1f,
    val lineWidth: Float = 4f,
    val fillColor: Color? = null,
    val fontSize: Float = 80f,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val textAlign: String = "start",
    val lineHeight: Float = 1.18f,
    val textPadding: Float = 0f,
    val cornerRadius: Float = 0f,
    val arrowLength: Float = 24f,
    val arrowAngle: Float = 30f,
)

data class MarkupTransform(
    val position: Offset = Offset.Zero,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotation: Float = 0f,
    val pivot: Offset = Offset.Zero,
    val mirrorX: Boolean = false,
    val mirrorY: Boolean = false,
)

data class MarkupObject(
    val id: String = UUID.randomUUID().toString(),
    val layerId: String = MarkupDocument.DEFAULT_LAYER_ID,
    val type: MarkupObjectType = MarkupObjectType.PATH,
    val geometry: MarkupGeometry = MarkupGeometry(),
    val style: MarkupStyle = MarkupStyle(),
    val transform: MarkupTransform = MarkupTransform(),
    val zOrder: Int = 0,
    val locked: Boolean = false,
    val visible: Boolean = true,
    val sourceMetadata: String? = null,
)

object MarkupDocumentMigration {
    fun fromLegacy(strokes: List<CanvasMarkupStroke>, texts: List<CanvasMarkupText>): MarkupDocument {
        val objects = strokes.map { stroke ->
            MarkupObject(
                id = stroke.id,
                type = when (stroke.kind.lowercase()) {
                    "highlighter" -> MarkupObjectType.HIGHLIGHTER
                    "line" -> MarkupObjectType.LINE
                    "arrow" -> MarkupObjectType.ARROW
                    "rectangle" -> MarkupObjectType.RECTANGLE
                    "ellipse" -> MarkupObjectType.ELLIPSE
                    "cloud" -> MarkupObjectType.CLOUD
                    else -> MarkupObjectType.PATH
                },
                geometry = MarkupGeometry(points = stroke.points),
                style = MarkupStyle(color = stroke.color, opacity = stroke.opacity, lineWidth = stroke.lineWidth),
                transform = MarkupTransform(rotation = stroke.rotation),
                zOrder = stroke.zOrder,
                locked = stroke.locked,
                layerId = stroke.layerId,
                sourceMetadata = stroke.sourceJson,
            )
        } + texts.map { text ->
            MarkupObject(
                id = text.id,
                type = MarkupObjectType.TEXT,
                geometry = MarkupGeometry(
                    bounds = text.boxSize?.let { Rect(-it.width / 2f, -it.height / 2f, it.width / 2f, it.height / 2f) },
                    text = text.text,
                ),
                style = MarkupStyle(color = text.color, opacity = text.opacity, fontSize = text.fontSize, textPadding = text.textPadding),
                transform = MarkupTransform(position = text.position, rotation = text.rotation),
                zOrder = text.zOrder,
                locked = text.locked,
                layerId = text.layerId,
                sourceMetadata = text.sourceJson,
            )
        }
        return MarkupDocument(objects = objects).normalized()
    }
}
