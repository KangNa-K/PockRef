package com.pockref.app.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.pockref.app.model.AlignMode
import com.pockref.app.model.SceneImage
import com.pockref.core.NativeImagePose
import com.pockref.core.NativeRect
import com.pockref.core.geometryAlign
import com.pockref.core.geometryAutoLayout
import com.pockref.core.geometryLayoutUnits
import com.pockref.core.geometryRowPack
import org.json.JSONArray
import org.json.JSONObject

/** Source-free geometry. The controller owns selection, locking and scene history. */
internal class CoreGeometry(
    private val report: (String, Throwable?) -> Unit,
) {
    data class Placement(val center: Offset, val scaleFactor: Float)

    fun align(
        images: List<SceneImage>, mode: AlignMode, gap: Float,
        kotlin: () -> List<SceneImage>,
    ): List<SceneImage> = resolveImages("align/${mode.name}", images, kotlin) {
        geometryAlign(imageJson(images), mode.ordinal.toUInt(), gap)
    }

    fun rowPack(
        images: List<SceneImage>, maxRowWidth: Float, gap: Float,
        kotlin: () -> List<SceneImage>,
    ): List<SceneImage> = resolveImages("rowPack", images, kotlin) {
        geometryRowPack(imageJson(images), maxRowWidth, gap)
    }

    fun autoLayout(
        images: List<SceneImage>, viewportWidth: Float, viewportHeight: Float,
        existingBottom: Float?, gap: Float = 2f, edgePadding: Float = 2f,
        kotlin: () -> List<SceneImage>,
    ): List<SceneImage> = resolveImages("autoLayout", images, kotlin) {
        geometryAutoLayout(imageJson(images), viewportWidth, viewportHeight, gap, edgePadding, existingBottom)
    }

    fun layoutUnits(
        bounds: List<Rect>, viewportWidth: Float, viewportHeight: Float,
        gap: Float = 2f, edgePadding: Float = 2f,
        kotlin: () -> List<Placement>,
    ): List<Placement> {
        val native = attempt("layoutUnits") {
            require(bounds.size <= MAX_IMAGES) { "Geometry unit count exceeds $MAX_IMAGES" }
            geometryLayoutUnits(bounds.map { NativeRect(it.left, it.top, it.right, it.bottom) },
                viewportWidth, viewportHeight, gap, edgePadding).map {
                require(it.centerX.isFinite() && it.centerY.isFinite() && it.scaleFactor.isFinite() && it.scaleFactor > 0f)
                Placement(Offset(it.centerX, it.centerY), it.scaleFactor)
            }.also { require(it.size == bounds.size) { "Geometry unit count changed" } }
        }
        return native ?: kotlin()
    }

    private fun resolveImages(
        operation: String,
        images: List<SceneImage>,
        kotlin: () -> List<SceneImage>,
        calculate: () -> List<NativeImagePose>,
    ): List<SceneImage> {
        val native = attempt(operation) {
            val originals = images.associateBy { it.id }
            require(originals.size == images.size) { "Duplicate geometry image IDs" }
            val poses = calculate()
            require(poses.size == images.size && poses.map { it.imageId }.toSet() == originals.keys) {
                "Geometry result changed image IDs"
            }
            poses.map { pose ->
                require(pose.centerX.isFinite() && pose.centerY.isFinite() && pose.scale.isFinite() && pose.scale > 0f)
                originals.getValue(pose.imageId).copy(center = Offset(pose.centerX, pose.centerY), scale = pose.scale)
            }
        }
        return native ?: kotlin()
    }

    private fun <T> attempt(operation: String, block: () -> T): T? = try {
        block()
    } catch (error: Exception) {
        report("Rust geometry $operation failed, using Kotlin fallback", error)
        null
    } catch (error: LinkageError) {
        report("Rust geometry $operation unavailable, using Kotlin fallback", error)
        null
    }

    private fun imageJson(images: List<SceneImage>): String {
        require(images.size <= MAX_IMAGES) { "Geometry image count exceeds $MAX_IMAGES" }
        return JSONArray().also { array -> images.forEach { image ->
            array.put(JSONObject().put("id", image.id)
                .put("center", JSONObject().put("x", image.center.x).put("y", image.center.y))
                .put("displaySize", JSONObject().put("width", image.displaySize.width).put("height", image.displaySize.height))
                .put("scale", image.scale).put("rotationDegrees", image.rotationDegrees).put("zIndex", image.zIndex))
        } }.toString()
    }

    private companion object { const val MAX_IMAGES = 4096 }
}
