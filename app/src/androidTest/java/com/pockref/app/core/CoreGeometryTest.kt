package com.pockref.app.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pockref.app.model.AlignMode
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.app.ui.alignImagesForBatch
import com.pockref.app.ui.calculateTransformPivot
import com.pockref.app.ui.computeGroupScaleFactor
import com.pockref.app.ui.layoutGroupMembersForDrag
import com.pockref.app.ui.layoutImagesInViewport
import com.pockref.app.ui.layoutSelectedGroupMembers
import com.pockref.app.ui.rotateImageAroundPivot
import com.pockref.app.ui.scaleImageAroundPivot
import com.pockref.core.RustSceneSession
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreGeometryTest {
    private fun image(id: String, width: Float, height: Float, rotation: Float = 0f, scale: Float = 1f, z: Int = 0) =
        SceneImage(id = id, name = "$id.png", mimeType = "image/png", intrinsicWidth = 100, intrinsicHeight = 100,
            center = Offset(z * 31f, z * -17f), displaySize = Size2D(width, height),
            rotationDegrees = rotation, scale = scale, zIndex = z,
            sourcePath = "/geometry-only/never-read", sourceLength = 5, sourceHash = "retained")

    private fun fixture() = listOf(
        image("wide", 220f, 37f, 35f, 1.8f, 2),
        image("tall", 32f, 320f, -70f, 0.7f, 0),
        image("square", 90f, 90f, 120f, 2.1f, 1),
        image("tiny", 1f, 1f, 0f, 0.3f, 3),
    )

    private fun geometry(mode: CoreMode, diagnostics: MutableList<String> = mutableListOf()) =
        CoreGeometry(mode) { message, error -> diagnostics += "$message ${error?.message.orEmpty()}" }

    private fun assertPoseEquals(expected: List<SceneImage>, actual: List<SceneImage>) {
        assertEquals(expected.map { it.id }, actual.map { it.id })
        expected.zip(actual).forEach { (a, b) ->
            near(a.center.x, b.center.x)
            near(a.center.y, b.center.y)
            near(a.scale, b.scale)
            assertEquals(a.copy(center = b.center, scale = b.scale), b)
        }
    }

    private fun near(a: Float, b: Float) {
        assertTrue("$a differs from $b", abs(a - b) <= maxOf(0.001f, abs(a) * 0.00001f))
    }

    @Test fun everyAlignmentMatchesKotlinIncludingClampedExtremeSizes() {
        val images = fixture()
        val diagnostics = mutableListOf<String>()
        for (mode in AlignMode.entries) {
            val expected = alignImagesForBatch(images, mode, 15f)
            val result = geometry(CoreMode.RUST, diagnostics).align(images, mode, 15f) {
                error("RUST unexpectedly used Kotlin alignment fallback")
            }
            assertPoseEquals(expected, result)
            val shadow = geometry(CoreMode.SHADOW, diagnostics).align(images, mode, 15f) { expected }
            assertSame(expected, shadow)
        }
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test fun edgeAlignmentTieBreaksByGeometryLayerAndId() {
        val images = listOf(image("b", 40f, 20f), image("a", 40f, 20f))
        for (mode in AlignMode.entries.take(4)) {
            assertPoseEquals(alignImagesForBatch(images, mode, 15f),
                geometry(CoreMode.RUST).align(images, mode, 15f) { error("Native align failed") })
        }
    }

    @Test fun rowPackMatchesKotlinAtWidthAndGapBoundaries() {
        val images = fixture()
        val diagnostics = mutableListOf<String>()
        for (width in listOf(1f, 100f, 500f, 2000f)) for (gap in listOf(-2f, 0f, 2f, 16f)) {
            val expected = layoutGroupMembersForDrag(images, width, gap)
            assertPoseEquals(expected, geometry(CoreMode.RUST, diagnostics).rowPack(images, width, gap) {
                error("RUST unexpectedly used Kotlin row-pack fallback")
            })
        }
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test fun viewportAutoLayoutMatchesKotlinSingleRowsSelectionOffsetAndExistingScale() {
        val diagnostics = mutableListOf<String>()
        val cases = listOf(fixture(), fixture().take(1), fixture().take(2), fixture().reversed())
        for (images in cases) for (size in listOf(Size2D(800f,600f), Size2D(300f,1000f))) {
            for (bottom in listOf(null, 250f)) {
                val expected = layoutImagesInViewport(images, size.width, size.height, bottom)
                assertPoseEquals(expected, geometry(CoreMode.RUST, diagnostics).autoLayout(images, size.width, size.height, bottom) {
                    error("RUST unexpectedly used Kotlin auto-layout fallback")
                })
                val shadow = geometry(CoreMode.SHADOW, diagnostics).autoLayout(images, size.width, size.height, bottom) { expected }
                assertSame(expected, shadow)
            }
        }
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test fun groupMemberRouteMatchesKotlinAndHonorsEditorSelectionAndLocks() {
        val images = fixture()
        val group = SceneGroup(id = "group", name = "Group", imageIds = images.take(3).map { it.id })
        val state = PockRefUiState(images = images, groups = listOf(group), selectedImageIds = group.imageIds.toSet(),
            selectedGroupIds = setOf(group.id), canvasViewportSize = Size2D(800f,600f))
        val cases = listOf(state,
            state.copy(editingGroupId = group.id, selectedImageIds = group.imageIds.take(2).toSet()),
            state.copy(globalImageLock = true), state.copy(lockCanvasFrozen = true),
            state.copy(groups = listOf(group.copy(positionLocked = true))),
            state.copy(images = images.mapIndexed { index, image -> if (index == 0) image.copy(locked = true) else image }))
        val diagnostics = mutableListOf<String>()
        for (input in cases) {
            val expected = layoutSelectedGroupMembers(input)!!
            val actual = layoutSelectedGroupMembers(input, geometry(CoreMode.RUST, diagnostics))!!
            assertPoseEquals(expected, actual)
        }
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test fun groupedUnitGridMatchesLegacyCells() {
        val bounds = listOf(Rect(-62f,-37f,62f,37f), Rect(-100f,-100f,100f,100f), Rect(0f,0f,10f,20f))
        val diagnostics = mutableListOf<String>()
        val actual = geometry(CoreMode.RUST, diagnostics).layoutUnits(bounds, 406f,206f) { error("Native grid failed") }
        assertEquals(listOf(Offset(-101f,-51f),Offset(101f,-51f),Offset(-101f,51f)), actual.map { it.center })
        near(100f/74f, actual[0].scaleFactor)
        near(0.5f, actual[1].scaleFactor)
        near(5f, actual[2].scaleFactor)
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test fun shadowReportsNumericalDiscrepancyAndReturnsKotlinObjects() {
        val images = fixture()
        val diagnostics = mutableListOf<String>()
        val result = geometry(CoreMode.SHADOW, diagnostics).rowPack(images, 500f, 2f) { images }
        assertSame(images, result)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single(), diagnostics.single().contains("discrepancy"))
    }

    @Test fun nativeInvalidRequestAndBoundedInputUseKotlinFallback() {
        val images = fixture()
        val diagnostics = mutableListOf<String>()
        val result = geometry(CoreMode.RUST, diagnostics).rowPack(images, Float.NaN, 2f) { images }
        assertSame(images, result)
        val oversized = List(4097) { index -> images.first().copy(id = "image-$index") }
        assertSame(oversized, geometry(CoreMode.RUST, diagnostics).rowPack(oversized, 500f,2f) { oversized })
        assertEquals(2, diagnostics.size)
    }

    private fun engineScene(images: List<SceneImage>): String = JSONObject().put("images",
        JSONArray().apply { images.forEach { image ->
            put(JSONObject().put("id", image.id).put("name", image.name).put("mimeType", image.mimeType)
                .put("intrinsicWidth", image.intrinsicWidth).put("intrinsicHeight", image.intrinsicHeight)
                .put("center", JSONObject().put("x", image.center.x).put("y", image.center.y))
                .put("displaySize", JSONObject().put("width", image.displaySize.width).put("height", image.displaySize.height))
                .put("scale", image.scale).put("rotationDegrees", image.rotationDegrees)
                .put("source", JSONObject().put("path", "/geometry-fixture/source")
                    .put("offset", 0).put("length", 1).put("hash", JSONObject.NULL)))
        } }).toString()

    private fun assertEnginePoses(expected: List<SceneImage>, session: RustSceneSession) {
        val actual = JSONObject(session.snapshot().sceneJson).getJSONArray("images")
        assertEquals(expected.size, actual.length())
        expected.forEachIndexed { index, image ->
            val value = actual.getJSONObject(index)
            assertEquals(image.id, value.getString("id"))
            near(image.center.x, value.getJSONObject("center").getDouble("x").toFloat())
            near(image.center.y, value.getJSONObject("center").getDouble("y").toFloat())
            near(image.scale, value.getDouble("scale").toFloat())
            near(image.rotationDegrees, value.getDouble("rotationDegrees").toFloat())
        }
    }

    @Test fun discreteScaleCommandMatchesKotlinGroupFactorAndPerImageClamps() {
        val cases = listOf(fixture(), listOf(
            image("below", 40f, 60f, scale = 0.01f),
            image("above", 90f, 20f, scale = 12f, z = 1),
            image("normal", 30f, 10f, scale = 1f, z = 2)))
        for (images in cases) for (factor in listOf(0.001f, 0.8f, 1f, 1.2f, 100f)) {
            val pivot = calculateTransformPivot(images)
            val effectiveFactor = computeGroupScaleFactor(images, factor)
            val expected = images.map { scaleImageAroundPivot(it, pivot, effectiveFactor) }
            val session = RustSceneSession(engineScene(images))
            try {
                val patch = session.apply(JSONObject().put("type", "transformSelection")
                    .put("ids", JSONArray(images.map { it.id })).put("scale", effectiveFactor)
                    .put("pivot", JSONObject().put("x", pivot.x).put("y", pivot.y)).toString())
                assertEnginePoses(expected, session)
                if (patch.canUndo) {
                    session.apply("{\"type\":\"undo\"}")
                    assertEnginePoses(images, session)
                    session.apply("{\"type\":\"redo\"}")
                    assertEnginePoses(expected, session)
                }
            } finally { try { session.closeSession() } finally { session.close() } }
        }
    }

    @Test fun discreteRotateCommandMatchesKotlinAndPreservesLegacyScales() {
        val images = fixture().mapIndexed { index, image ->
            if (index == 0) image.copy(scale = 0.01f) else image
        }
        val pivot = calculateTransformPivot(images)
        for (delta in listOf(-90f, 90f, 87f, 0f, 359.5f)) {
            val expected = images.map { rotateImageAroundPivot(it, pivot, delta) }
            val session = RustSceneSession(engineScene(images))
            try {
                session.apply(JSONObject().put("type", "transformSelection")
                    .put("ids", JSONArray(images.map { it.id })).put("rotationDegrees", delta)
                    .put("pivot", JSONObject().put("x", pivot.x).put("y", pivot.y)).toString())
                assertEnginePoses(expected, session)
            } finally { try { session.closeSession() } finally { session.close() } }
        }
    }
}
