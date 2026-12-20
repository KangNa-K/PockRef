package com.pockref.app.core

import android.view.Choreographer
import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pockref.app.model.AxisKind
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.app.ui.SnapEngine
import com.pockref.core.geometrySnap
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreSnapTest {
    private fun image(
        id: String, x: Float = 0f, y: Float = 0f,
        width: Float = 100f, height: Float = 100f,
        rotation: Float = 0f, scale: Float = 1f,
    ) = SceneImage(
        id = id, name = "$id.png", mimeType = "image/png",
        intrinsicWidth = 100, intrinsicHeight = 100,
        center = Offset(x, y), displaySize = Size2D(width, height),
        rotationDegrees = rotation, scale = scale,
        sourcePath = "/snap-geometry-only/never-read", sourceLength = 5,
    )

    private fun assertParity(
        images: List<SceneImage>, ids: Set<String> = setOf(images.first().id),
        dx: Float = 0f, dy: Float = 0f, threshold: Float = 15f,
    ): CoreSnap.Evaluation {
        val diagnostics = mutableListOf<String>()
        val delta = SnapEngine.SnapDelta(dx, dy)
        val expectedProximity = SnapEngine.measureClosestTargetDistance(delta, ids, images)
        val expectedResult = SnapEngine.compute(delta, ids, images, threshold)
        val native = CoreSnap(CoreMode.RUST) { message, error -> diagnostics += "$message $error" }
            .evaluate(delta, ids, images, threshold) { error("RUST used Kotlin snap fallback") }
        assertEquals(expectedProximity, native.proximity)
        assertEquals(expectedResult, native.snapResult)
        val shadow = CoreSnap(CoreMode.SHADOW) { message, error -> diagnostics += "$message $error" }
            .evaluate(delta, ids, images, threshold)
        assertEquals(expectedProximity, shadow.proximity)
        assertEquals(expectedResult, shadow.snapResult)
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        return native
    }

    @Test fun edgesCentersCornerFlagsAndAdjustedBoundsMatchKotlin() {
        val corner = assertParity(listOf(image("a"), image("b", 1f, 1f)))
        assertTrue(corner.snapResult.guide!!.isCornerSnap)
        assertEquals(AxisKind.EDGE, corner.snapResult.guide!!.axisX!!.axisKind)
        val crossing = assertParity(listOf(image("a"), image("b", 99f, 1f)))
        assertFalse(crossing.snapResult.guide!!.isCornerSnap)
        val separate = assertParity(listOf(image("a"), image("x", 1f, 30f, height = 1000f),
            image("y", 30f, 1f, width = 1000f)))
        assertEquals("x", separate.snapResult.guide!!.axisX!!.targetImageId)
        assertEquals("y", separate.snapResult.guide!!.axisY!!.targetImageId)
        assertFalse(separate.snapResult.guide!!.isCornerSnap)
    }

    @Test fun asymmetricCenterUsesVisualProbeNearestSourceAndArithmeticMeanAdjustment() {
        val result = assertParity(listOf(image("a", -100f, width = 10f), image("b", 90f, width = 50f),
            image("target", 6f, width = 10f)), setOf("a", "b"), threshold = 2f).snapResult
        assertEquals(AxisKind.CENTER, result.guide!!.axisX!!.axisKind)
        assertEquals("b", result.guide!!.axisX!!.sourceImageId)
        assertEquals(11f, result.adjustedDeltaWorld.dx, 0f)
    }

    @Test fun proximityUsesOnlyEdgesAndOverlapIsStrict() {
        val center = assertParity(listOf(image("a"), image("b", 5f, 5f, 20f, 20f)), threshold = 10f)
        assertEquals(AxisKind.CENTER, center.snapResult.guide!!.axisX!!.axisKind)
        assertEquals(35f, center.proximity!!.distanceWorld, 0f)
        val diagonalTouch = assertParity(listOf(image("a"), image("b", 100f, 100f)))
        assertNull(diagonalTouch.proximity)
        assertNull(diagonalTouch.snapResult.guide)
        assertParity(listOf(image("a"), image("b", 5f, 5f, 20f, 20f)), threshold = 0f)
    }

    @Test fun sceneOrderDeterminesTiedSourcesAndTargets() {
        val images = listOf(image("first"), image("second"), image("target1", 1f, 1f), image("target2", 1f, 1f))
        val result = assertParity(images, linkedSetOf("second", "first"))
        assertEquals("first", result.snapResult.guide!!.axisX!!.sourceImageId)
        assertEquals("target1", result.proximity!!.targetImageId)
        val reversed = assertParity(images.reversed(), linkedSetOf("first", "second"))
        assertEquals("second", reversed.snapResult.guide!!.axisX!!.sourceImageId)
        assertEquals("target2", reversed.proximity!!.targetImageId)
    }

    @Test fun floatRoundingAndInclusiveThresholdPreserveNativeDecisions() {
        val images = listOf(image("a"), image("b", 1f, 1f))
        assertNotNull(assertParity(images, threshold = 1f).snapResult.guide)
        assertNull(assertParity(images, threshold = Float.fromBits(1f.toBits() - 1)).snapResult.guide)
        val rounded = assertParity(listOf(image("first", 16_777_214f, width = 0f, height = 10f),
            image("rounded", 16_777_216f, width = 0f, height = 10f),
            image("target", 16_777_216f, width = 0f, height = 10f)),
            setOf("first", "rounded"), dx = 1f, threshold = 0.5f)
        assertEquals("rounded", rounded.snapResult.guide!!.axisX!!.sourceImageId)
    }

    @Test fun rotatedScaledAndSubImageBoundsMatchAcrossThresholds() {
        val images = listOf(image("a", -25f, 15f, 40f, 300f, 45f, 1.7f),
            image("b", 120f, -40f, 170f, 20f, -35f, 0.7f),
            image("target1", 185f, 60f, 120f, 200f, 80f), image("target2", -140f, 120f, 70f, 110f, -120f))
        for (ids in listOf(setOf("a"), setOf("a", "b"))) {
            for (threshold in listOf(0.5f, 15f, 100f)) {
                for (delta in listOf(Offset.Zero, Offset(47f, -13f), Offset(-90f, 101f))) {
                    assertParity(images, ids, delta.x, delta.y, threshold)
                }
            }
        }
    }

    @Test fun randomizedFloatGeometryMatchesKotlinWithoutNativeFallback() {
        val random = Random(7801)
        repeat(100) {
            val images = List(6) { index -> image("image-$index",
                random.nextFloat() * 1200f - 600f, random.nextFloat() * 1200f - 600f,
                random.nextFloat() * 300f + 1f, random.nextFloat() * 300f + 1f,
                random.nextFloat() * 720f - 360f, random.nextFloat() * 2f + 0.1f) }
            assertParity(images, setOf("image-0", "image-1"),
                random.nextFloat() * 100f - 50f, random.nextFloat() * 100f - 50f,
                random.nextFloat() * 100f)
        }
    }

    @Test fun shadowReportsDiscrepancyAndReturnsKotlinEvaluation() {
        val images = listOf(image("a"), image("b", 1f, 1f))
        val delta = SnapEngine.SnapDelta(0f, 0f)
        val expected = CoreSnap.Evaluation(null) { SnapEngine.SnapResult(delta, null) }
        val diagnostics = mutableListOf<String>()
        val result = CoreSnap(CoreMode.SHADOW) { message, _ -> diagnostics += message }
            .evaluate(delta, setOf("a"), images, 15f) { expected }
        assertSame(expected, result)
        assertEquals(listOf("SHADOW snap discrepancy"), diagnostics)
    }

    @Test fun nativeBudgetAllowsOneQueryPerFrameAndPreservesEveryEventsFeedback() {
        val frames = TestFrames()
        val budget = CoreFrameQueryBudget(frames::post, frames::remove)
        var nativeQueries = 0
        val snap = CoreSnap(CoreMode.RUST, budget, nativeQuery = { images, ids, dx, dy, threshold ->
            nativeQueries++
            geometrySnap(images, ids, dx, dy, threshold)
        }) { message, error -> throw AssertionError(message, error) }
        val images = listOf(image("a"), image("b", 1f, 1f))
        val ids = setOf("a")
        var actualDelta = SnapEngine.SnapDelta(0f, 0f)
        var expectedDelta = actualDelta
        try {
            repeat(3) { frame ->
                repeat(150) { event ->
                    val step = listOf(0.25f, -0.5f, 0.75f, 0f)[event % 4]
                    val candidate = SnapEngine.SnapDelta(actualDelta.dx + step, actualDelta.dy - step)
                    val expectedCandidate = SnapEngine.SnapDelta(expectedDelta.dx + step, expectedDelta.dy - step)
                    val expectedProximity = SnapEngine.measureClosestTargetDistance(expectedCandidate, ids, images)
                    val expected = SnapEngine.compute(expectedCandidate, ids, images, 15f)
                    val actual = snap.evaluate(candidate, ids, images, 15f)
                    assertEquals(expectedProximity, actual.proximity)
                    assertEquals(expected, actual.snapResult)
                    expectedDelta = expected.adjustedDeltaWorld
                    actualDelta = actual.snapResult.adjustedDeltaWorld
                }
                assertEquals(frame + 1, nativeQueries)
                assertEquals(frame + 1, frames.posts)
                assertNotNull(frames.pending)
                frames.advanceFrame()
                assertNull(frames.pending)
                assertEquals(frame + 1, frames.posts)
            }
        } finally {
            budget.close()
        }
    }

    @Test fun shadowBudgetReturnsEachEventsKotlinEvaluationAndQueriesOncePerFrame() {
        val frames = TestFrames()
        val budget = CoreFrameQueryBudget(frames::post, frames::remove)
        var nativeQueries = 0
        val snap = CoreSnap(CoreMode.SHADOW, budget, nativeQuery = { images, ids, dx, dy, threshold ->
            nativeQueries++
            geometrySnap(images, ids, dx, dy, threshold)
        }) { message, error -> throw AssertionError(message, error) }
        val images = listOf(image("a"), image("b", 1f, 1f))
        val ids = setOf("a")
        try {
            repeat(2) { frame ->
                repeat(100) { event ->
                    val delta = SnapEngine.SnapDelta(event * 0.25f, event * -0.5f)
                    val expected = CoreSnap.Evaluation(SnapEngine.measureClosestTargetDistance(delta, ids, images)) {
                        SnapEngine.compute(delta, ids, images, 15f)
                    }
                    assertSame(expected, snap.evaluate(delta, ids, images, 15f) { expected })
                }
                assertEquals(frame + 1, nativeQueries)
                assertEquals(frame + 1, frames.posts)
                frames.advanceFrame()
                assertNull(frames.pending)
            }
        } finally {
            budget.close()
        }
    }

    @Test fun gestureSelectionAndSceneChangesShareTheSameFrameAllowance() {
        val frames = TestFrames()
        val budget = CoreFrameQueryBudget(frames::post, frames::remove)
        var nativeQueries = 0
        val snap = CoreSnap(CoreMode.RUST, budget, nativeQuery = { images, ids, dx, dy, threshold ->
            nativeQueries++
            geometrySnap(images, ids, dx, dy, threshold)
        }) { message, error -> throw AssertionError(message, error) }
        val delta = SnapEngine.SnapDelta(0f, 0f)
        try {
            repeat(30) { gesture ->
                val images = listOf(image("moving-$gesture"), image("target-$gesture", 1f, 1f))
                val ids = setOf(images.first().id)
                val actual = snap.evaluate(delta, ids, images, 15f)
                assertEquals(SnapEngine.compute(delta, ids, images, 15f), actual.snapResult)
                assertNull(snap.evaluate(delta, emptySet(), images, 15f).proximity)
            }
            assertEquals(1, nativeQueries)
            assertEquals(1, frames.posts)
            frames.advanceFrame()
            snap.evaluate(delta, setOf("next"), listOf(image("next"), image("target", 1f, 1f)), 15f)
            assertEquals(2, nativeQueries)
            assertEquals(2, frames.posts)
        } finally {
            budget.close()
        }
    }

    @Test fun closingBudgetRemovesPendingCallbackAndPreventsLateReactivation() {
        val frames = TestFrames()
        val budget = CoreFrameQueryBudget(frames::post, frames::remove)
        var nativeQueries = 0
        val snap = CoreSnap(CoreMode.RUST, budget, nativeQuery = { images, ids, dx, dy, threshold ->
            nativeQueries++
            geometrySnap(images, ids, dx, dy, threshold)
        }) { message, error -> throw AssertionError(message, error) }
        val images = listOf(image("a"), image("b", 1f, 1f))
        val delta = SnapEngine.SnapDelta(0f, 0f)
        snap.evaluate(delta, setOf("a"), images, 15f)
        val lateCallback = checkNotNull(frames.pending)
        budget.close()
        budget.close()
        assertEquals(1, frames.removals)
        assertNull(frames.pending)
        lateCallback.doFrame(0L)
        val expected = CoreSnap.Evaluation(null) { SnapEngine.SnapResult(delta, null) }
        repeat(100) {
            assertSame(expected, snap.evaluate(delta, setOf("a"), images, 15f) { expected })
        }
        assertEquals(1, nativeQueries)
        assertEquals(1, frames.posts)

        val idleFrames = TestFrames()
        val idleBudget = CoreFrameQueryBudget(idleFrames::post, idleFrames::remove)
        idleBudget.close()
        assertFalse(idleBudget.tryAcquire())
        assertEquals(0, idleFrames.posts)
        assertEquals(0, idleFrames.removals)
    }

    @Test fun failedNativeQueryConsumesAllowanceUntilNextFrame() {
        val frames = TestFrames()
        val budget = CoreFrameQueryBudget(frames::post, frames::remove)
        val diagnostics = mutableListOf<String>()
        var nativeQueries = 0
        val snap = CoreSnap(CoreMode.RUST, budget, nativeQuery = { _, _, _, _, _ ->
            nativeQueries++
            throw IllegalStateException("Native snap unavailable")
        }) { message, _ -> diagnostics += message }
        val delta = SnapEngine.SnapDelta(0f, 0f)
        val expected = CoreSnap.Evaluation(null) { SnapEngine.SnapResult(delta, null) }
        val images = listOf(image("a"), image("b", 1f, 1f))
        try {
            repeat(2) { frame ->
                repeat(100) {
                    assertSame(expected, snap.evaluate(delta, setOf("a"), images, 15f) { expected })
                }
                assertEquals(frame + 1, nativeQueries)
                assertEquals(frame + 1, frames.posts)
                assertEquals(frame + 1, diagnostics.size)
                frames.advanceFrame()
                assertNull(frames.pending)
            }
        } finally {
            budget.close()
        }
    }

    @Test fun kotlinModeLeavesNativeBudgetUnused() {
        val frames = TestFrames()
        val budget = CoreFrameQueryBudget(frames::post, frames::remove)
        val snap = CoreSnap(CoreMode.KOTLIN, budget, nativeQuery = { _, _, _, _, _ ->
            error("Kotlin mode invoked native snap")
        }) { message, error -> throw AssertionError(message, error) }
        val images = listOf(image("a"), image("b", 1f, 1f))
        val delta = SnapEngine.SnapDelta(0f, 0f)
        try {
            repeat(100) {
                assertEquals(SnapEngine.compute(delta, setOf("a"), images, 15f),
                    snap.evaluate(delta, setOf("a"), images, 15f).snapResult)
            }
            assertEquals(0, frames.posts)
            assertTrue(budget.tryAcquire())
            assertEquals(1, frames.posts)
        } finally {
            budget.close()
        }
    }

    @Test fun kotlinModeAndInvalidNativeRequestsUseLegacyEvaluation() {
        val images = listOf(image("a"), image("b", 1f, 1f))
        val delta = SnapEngine.SnapDelta(0f, 0f)
        val expected = CoreSnap.Evaluation(null) { SnapEngine.SnapResult(delta, null) }
        val diagnostics = mutableListOf<String>()
        fun adapter(mode: CoreMode) = CoreSnap(mode) { message, _ -> diagnostics += message }
        assertSame(expected, adapter(CoreMode.KOTLIN).evaluate(delta, setOf("a"), images, 15f) { expected })
        assertTrue(diagnostics.isEmpty())
        assertSame(expected, adapter(CoreMode.RUST).evaluate(delta, setOf("a"), images, Float.NaN) { expected })
        val oversized = List(4097) { images.first().copy(id = "image-$it") }
        assertSame(expected, adapter(CoreMode.RUST).evaluate(delta, setOf("a"), oversized, 15f) { expected })
        assertEquals(2, diagnostics.size)
    }

    private class TestFrames {
        var posts = 0
            private set
        var removals = 0
            private set
        var pending: Choreographer.FrameCallback? = null
            private set

        fun post(callback: Choreographer.FrameCallback) {
            check(pending == null) { "Multiple callbacks posted in one frame" }
            pending = callback
            posts++
        }

        fun remove(callback: Choreographer.FrameCallback) {
            check(pending === callback) { "Removed an unexpected frame callback" }
            pending = null
            removals++
        }

        fun advanceFrame() {
            val callback = pending
            pending = null
            callback?.doFrame(posts * 16_666_667L)
        }
    }
}
