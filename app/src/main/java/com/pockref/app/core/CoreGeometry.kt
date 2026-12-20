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
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** Source-free geometry. The controller owns selection, locking and scene history. */
internal class CoreGeometry(
    private val mode: CoreMode,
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
        if (mode == CoreMode.KOTLIN) return kotlin()
        val expected = if (mode == CoreMode.SHADOW) kotlin() else null
        val native = attempt("layoutUnits") {
            require(bounds.size <= MAX_IMAGES) { "Geometry unit count exceeds $MAX_IMAGES" }
            geometryLayoutUnits(bounds.map { NativeRect(it.left, it.top, it.right, it.bottom) },
                viewportWidth, viewportHeight, gap, edgePadding).map {
                require(it.centerX.isFinite() && it.centerY.isFinite() && it.scaleFactor.isFinite() && it.scaleFactor > 0f)
                Placement(Offset(it.centerX, it.centerY), it.scaleFactor)
            }.also { require(it.size == bounds.size) { "Geometry unit count changed" } }
        }
        if (expected != null) {
            if (native != null && !samePlacements(expected, native)) report("SHADOW geometry layoutUnits discrepancy", null)
            return expected
        }
        return native ?: kotlin()
    }

    private fun resolveImages(
        operation: String,
        images: List<SceneImage>,
        kotlin: () -> List<SceneImage>,
        calculate: () -> List<NativeImagePose>,
    ): List<SceneImage> {
        if (mode == CoreMode.KOTLIN) return kotlin()
        val expected = if (mode == CoreMode.SHADOW) kotlin() else null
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
        if (expected != null) {
            if (native != null && !sameImages(expected, native)) report("SHADOW geometry $operation discrepancy", null)
            return expected
        }
        return native ?: kotlin()
    }

    private fun <T> attempt(operation: String, block: () -> T): T? = try {
        block()
    } catch (error: Exception) {
        report("$mode geometry $operation failed, using Kotlin geometry", error)
        null
    } catch (error: LinkageError) {
        report("$mode geometry $operation unavailable, using Kotlin geometry", error)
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

    private fun sameImages(expected: List<SceneImage>, actual: List<SceneImage>): Boolean =
        expected.size == actual.size && expected.zip(actual).all { (a, b) ->
            a.id == b.id && near(a.center.x, b.center.x) && near(a.center.y, b.center.y) && near(a.scale, b.scale)
        }

    private fun samePlacements(expected: List<Placement>, actual: List<Placement>): Boolean =
        expected.size == actual.size && expected.zip(actual).all { (a, b) ->
            near(a.center.x, b.center.x) && near(a.center.y, b.center.y) && near(a.scaleFactor, b.scaleFactor)
        }

    private fun near(a: Float, b: Float): Boolean = a.isFinite() && b.isFinite() &&
        abs(a - b) <= maxOf(0.001f, abs(b) * 0.00001f)

    private companion object { const val MAX_IMAGES = 4096 }
}
