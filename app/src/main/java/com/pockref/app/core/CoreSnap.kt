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
import kotlin.math.abs

/** Read-only drag queries. SceneEngine edits are coalesced separately by the coordinator. */
internal class CoreSnap(
    private val mode: CoreMode,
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
        if (mode == CoreMode.KOTLIN || dragIds.isEmpty() || allImages.size <= dragIds.size) return kotlin()
        val expected = if (mode == CoreMode.SHADOW) kotlin() else null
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
            report("$mode snap failed, using Kotlin snap", error)
            null
        } catch (error: LinkageError) {
            report("$mode snap unavailable, using Kotlin snap", error)
            null
        }
        if (expected != null) {
            if (native != null && !sameEvaluation(expected, native)) report("SHADOW snap discrepancy", null)
            return expected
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

    private fun sameEvaluation(expected: Evaluation, actual: Evaluation): Boolean {
        val ep = expected.proximity
        val ap = actual.proximity
        if (ep == null || ap == null) {
            if (ep != ap) return false
        } else if (ep.targetImageId != ap.targetImageId || !near(ep.distanceWorld, ap.distanceWorld)) return false

        val e = expected.snapResult
        val a = actual.snapResult
        if (!near(e.adjustedDeltaWorld.dx, a.adjustedDeltaWorld.dx) ||
            !near(e.adjustedDeltaWorld.dy, a.adjustedDeltaWorld.dy)) return false
        val eg = e.guide
        val ag = a.guide
        if (eg == null || ag == null) return eg == ag
        if (eg.isCornerSnap != ag.isCornerSnap) return false
        val ex = eg.axisX
        val ax = ag.axisX
        if (ex == null || ax == null) {
            if (ex != ax) return false
        } else if (ex.copy(movingEdgeWorld = ax.movingEdgeWorld, targetEdgeWorld = ax.targetEdgeWorld,
                distanceWorld = ax.distanceWorld) != ax || !near(ex.movingEdgeWorld, ax.movingEdgeWorld) ||
            !near(ex.targetEdgeWorld, ax.targetEdgeWorld) || !near(ex.distanceWorld, ax.distanceWorld)) return false
        val ey = eg.axisY
        val ay = ag.axisY
        if (ey == null || ay == null) {
            if (ey != ay) return false
        } else if (ey.copy(movingEdgeWorld = ay.movingEdgeWorld, targetEdgeWorld = ay.targetEdgeWorld,
                distanceWorld = ay.distanceWorld) != ay || !near(ey.movingEdgeWorld, ay.movingEdgeWorld) ||
            !near(ey.targetEdgeWorld, ay.targetEdgeWorld) || !near(ey.distanceWorld, ay.distanceWorld)) return false
        return near(eg.groupBounds.left, ag.groupBounds.left) && near(eg.groupBounds.top, ag.groupBounds.top) &&
            near(eg.groupBounds.right, ag.groupBounds.right) && near(eg.groupBounds.bottom, ag.groupBounds.bottom)
    }

    private fun near(a: Float, b: Float): Boolean = a.isFinite() && b.isFinite() &&
        abs(a - b) <= maxOf(0.001f, abs(b) * 0.00001f)

    private companion object { const val MAX_IMAGES = 4096 }
}
