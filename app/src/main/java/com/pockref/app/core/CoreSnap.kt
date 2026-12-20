package com.pockref.app.core

import com.pockref.app.model.AxisKind
import com.pockref.app.model.ImageBounds
import com.pockref.app.model.SceneImage
import com.pockref.app.model.SnapAxisX
import com.pockref.app.model.SnapAxisY
import com.pockref.app.model.SnapEdge
import com.pockref.app.model.SnapGuide
import com.pockref.app.ui.SnapEngine
import com.pockref.app.ui.imageRotatedAabb
import com.pockref.core.NativeRect
import com.pockref.core.NativeSnapEvaluation
import com.pockref.core.NativeSnapImage
import com.pockref.core.geometrySnap

/** Read-only drag queries. SceneEngine edits are coalesced separately by the coordinator. */
internal class CoreSnap(
    private val frameQueryBudget: CoreFrameQueryBudget? = null,
    private val nativeQuery: (
        List<NativeSnapImage>, List<String>, Float, Float, Float,
    ) -> NativeSnapEvaluation = ::geometrySnap,
    private val report: (String, Throwable?) -> Unit,
) {
    class Evaluation(
        val proximity: SnapEngine.TargetProximity?,
        compute: () -> SnapEngine.SnapResult,
    ) {
        // Kotlin retains its engaged-only full computation.
        val snapResult: SnapEngine.SnapResult by lazy(LazyThreadSafetyMode.NONE, compute)
    }

    fun evaluate(
        deltaWorld: SnapEngine.SnapDelta,
        dragIds: Set<String>,
        allImages: List<SceneImage>,
        thresholdWorld: Float,
        kotlin: () -> Evaluation = {
            Evaluation(SnapEngine.measureClosestTargetDistance(deltaWorld, dragIds, allImages)) {
                SnapEngine.compute(deltaWorld, dragIds, allImages, thresholdWorld)
            }
        },
    ): Evaluation {
        if (dragIds.isEmpty() || allImages.size <= dragIds.size) return kotlin()
        val native = try {
            // Excess events keep their own Kotlin feedback and intent samples.
            // Direct geometry parity callers can omit the controller-owned budget.
            if (frameQueryBudget?.tryAcquire() == false) {
                null
            } else {
                require(allImages.size <= MAX_IMAGES && dragIds.size <= MAX_IMAGES) {
                    "Snap image count exceeds $MAX_IMAGES"
                }
                // Reuse the exact rendered Float AABB. Geometry and source bytes are independent.
                val images = allImages.map { image ->
                    val bounds = imageRotatedAabb(image)
                    NativeSnapImage(
                        image.id, image.center.x, image.center.y,
                        NativeRect(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    )
                }
                // One JNI query supplies both proximity and full snap, including before engagement.
                nativeQuery(images, dragIds.toList(), deltaWorld.dx, deltaWorld.dy, thresholdWorld).toEvaluation()
            }
        } catch (error: Exception) {
            report("Rust snap failed, using Kotlin fallback", error)
            null
        } catch (error: LinkageError) {
            report("Rust snap unavailable, using Kotlin fallback", error)
            null
        }
        return native ?: kotlin()
    }

    private fun NativeSnapEvaluation.toEvaluation(): Evaluation {
        require(deltaX.isFinite() && deltaY.isFinite()) { "Nonfinite native snap delta" }
        val x = axisX?.let {
            SnapAxisX(
                movingEdge = if (it.movingFar) SnapEdge.RIGHT else SnapEdge.LEFT,
                movingEdgeWorld = it.movingEdgeWorld,
                sourceImageId = it.sourceImageId,
                targetImageId = it.targetImageId,
                targetEdge = if (it.targetFar) SnapEdge.RIGHT else SnapEdge.LEFT,
                targetEdgeWorld = it.targetEdgeWorld,
                distanceWorld = it.distanceWorld,
                axisKind = if (it.isCenter) AxisKind.CENTER else AxisKind.EDGE,
            )
        }
        val y = axisY?.let {
            SnapAxisY(
                movingEdge = if (it.movingFar) SnapEdge.BOTTOM else SnapEdge.TOP,
                movingEdgeWorld = it.movingEdgeWorld,
                sourceImageId = it.sourceImageId,
                targetImageId = it.targetImageId,
                targetEdge = if (it.targetFar) SnapEdge.BOTTOM else SnapEdge.TOP,
                targetEdgeWorld = it.targetEdgeWorld,
                distanceWorld = it.distanceWorld,
                axisKind = if (it.isCenter) AxisKind.CENTER else AxisKind.EDGE,
            )
        }
        val guide = if (x != null || y != null) {
            val bounds = requireNotNull(groupBounds) { "Missing native snap bounds" }
            SnapGuide(x, y, ImageBounds(bounds.left, bounds.top, bounds.right, bounds.bottom), isCornerSnap)
        } else null
        val result = SnapEngine.SnapResult(SnapEngine.SnapDelta(deltaX, deltaY), guide)
        val proximity = proximity?.let { SnapEngine.TargetProximity(it.targetImageId, it.distanceWorld) }
        return Evaluation(proximity) { result }
    }

    private companion object { const val MAX_IMAGES = 4096 }
}
