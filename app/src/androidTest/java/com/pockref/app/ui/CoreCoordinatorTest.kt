package com.pockref.app.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.core.CoreMode
import com.pockref.app.core.coreSampleImage
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CropRect
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreCoordinatorTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun toolbarCommandsAndHistoryUseTheNativeSession() = withViewModel(CoreMode.RUST) { vm ->
        val initial = vm.uiState.value.images.single()
        vm.onAction(PockRefAction.FlipHorizontal)
        assertEquals(!initial.flipX, vm.uiState.value.images.single().flipX)
        assertTrue(vm.coreCoordinator.runtime.canUndo)
        vm.onAction(PockRefAction.Undo)
        assertEquals(initial.flipX, vm.uiState.value.images.single().flipX)
        assertTrue(vm.coreCoordinator.runtime.canRedo)
        vm.onAction(PockRefAction.Redo)
        assertEquals(!initial.flipX, vm.uiState.value.images.single().flipX)
        vm._uiState.value = vm.uiState.value.copy(globalImageLock = true)
        vm.onAction(PockRefAction.FlipVertical)
        assertEquals(initial.flipY, vm.uiState.value.images.single().flipY)
    }

    @Test fun frameBatchesProduceOneUndoAndPreserveUiStateInBothModes() {
        for (mode in listOf(CoreMode.RUST, CoreMode.SHADOW)) withViewModel(mode) { vm ->
            val initial = vm.uiState.value.images.single()
            vm.onAction(PockRefAction.BeginSceneGesture)
            for (x in listOf(20f, 40f, 60f)) {
                vm.updateSceneForGesture {
                    copy(images = images.map { it.copy(center = Offset(x, it.center.y)) })
                }
                vm.coreCoordinator.dispatchFrame()
            }
            vm.coreCoordinator.flush()
            vm.onAction(PockRefAction.EndSceneGesture)
            assertEquals(60f, vm.uiState.value.images.single().center.x)
            assertTrue(vm.coreCoordinator.runtime.canUndo)
            vm.onAction(PockRefAction.Undo)
            assertEquals(initial.center, vm.uiState.value.images.single().center)
            assertFalse(vm.coreCoordinator.runtime.canUndo)
            vm.onAction(PockRefAction.Redo)
            assertEquals(60f, vm.uiState.value.images.single().center.x)
            assertEquals(initial.id, vm.uiState.value.selectedImageId)
        }
    }

    @Test fun closePivotPinchBatchesPreserveCropAndLockedSelectionAcrossModes() {
        for (mode in CoreMode.entries) withViewModel(mode) { vm ->
            val base = vm.uiState.value.images.single()
            val moving = base.copy(
                id = "moving", center = Offset(40f, 30f), displaySize = Size2D(200f, 100f),
                scale = 1f, rotationDegrees = 350f, cropRect = CropRect(0.1f, 0.2f, 0.9f, 0.8f),
            )
            val locked = base.copy(
                id = "locked", locked = true, center = Offset(-5000f, 6000f),
                scale = 0.05f, rotationDegrees = -450f,
            )
            val before = installGestureScene(vm, listOf(locked, moving))
            val pivot = Offset.Zero
            val samples = listOf(
                PockRefAction.TransformSelectedImage(1.1f, 10f, Offset(6f, -4f), pivot),
                PockRefAction.TransformSelectedImage(0.9f, -20f, Offset(4f, 8f), pivot),
                PockRefAction.TransformSelectedImage(1.05f, 30f, Offset(-2f, 2f), pivot),
            )
            var expected = moving
            vm.onAction(PockRefAction.BeginSceneGesture)
            repeat(2) {
                for (sample in samples) {
                    expected = expectedTransform(expected, pivot, sample, sample.pan / before.canvasScale)
                    vm.onAction(sample)
                    assertImagePose(expected, vm.uiState.value.images.single { it.id == moving.id })
                }
                // Three real action samples reach one semantic frame batch.
                vm.coreCoordinator.flush()
                assertImagePose(expected, vm.uiState.value.images.single { it.id == moving.id })
                assertImagePose(locked, vm.uiState.value.images.single { it.id == locked.id })
                assertNoDiagnostics(vm)
            }
            vm.onAction(PockRefAction.EndSceneGesture)
            val expectedState = before.copy(images = listOf(locked, expected))
            assertScenePose(expectedState, vm.uiState.value)
            assertOneUndoRedo(vm, before, expectedState)
        }
    }

    @Test fun multiImagePinchUsesCloseCompensationAndFarPivotFallbackAcrossModes() {
        for (mode in CoreMode.entries) {
            for (worldPivot in listOf(Offset(10f, 5f), Offset(100000f, -100000f))) {
                withViewModel(mode) { vm ->
                    val base = vm.uiState.value.images.single()
                    val images = listOf(-50f, 50f).mapIndexed { index, x ->
                        base.copy(
                            id = "pinch-$index", center = Offset(x, 0f),
                            displaySize = Size2D(80f, 40f), scale = 1f, rotationDegrees = 0f,
                        )
                    }
                    val before = installGestureScene(vm, images)
                    val samples = listOf(
                        PockRefAction.TransformSelectedImage(1.2f, 5f, Offset(4f, 6f), worldPivot),
                        PockRefAction.TransformSelectedImage(1.1f, -15f, Offset(-2f, 4f), worldPivot),
                        PockRefAction.TransformSelectedImage(0.95f, 20f, Offset(8f, -6f), worldPivot),
                    )
                    var expected = images
                    vm.onAction(PockRefAction.BeginSceneGesture)
                    repeat(2) {
                        for (sample in samples) {
                            // Equal image extents keep the selection AABB
                            // centered at the midpoint, even after rotation.
                            val pivot = (expected[0].center + expected[1].center) / 2f
                            val correction = if (worldPivot.x < 1000f) {
                                (pivot - worldPivot) * ((sample.scaleChange - 1f) / sample.scaleChange)
                            } else Offset.Zero
                            expected = expected.map {
                                expectedTransform(it, pivot, sample, sample.pan / before.canvasScale + correction)
                            }
                            vm.onAction(sample)
                        }
                        vm.coreCoordinator.flush()
                        assertScenePose(before.copy(images = expected), vm.uiState.value)
                        assertNoDiagnostics(vm)
                    }
                    vm.onAction(PockRefAction.EndSceneGesture)
                    assertOneUndoRedo(vm, before, before.copy(images = expected))
                }
            }
        }
    }

    @Test fun pinchBatchesClampScaleAndKeepUnwrappedRotationAcrossModes() {
        for (mode in CoreMode.entries) withViewModel(mode) { vm ->
            val base = vm.uiState.value.images.single()
            val moving = base.copy(id = "limits", scale = 7.5f, rotationDegrees = 350f)
            val locked = base.copy(id = "locked-limits", locked = true, scale = 0.05f)
            val before = installGestureScene(vm, listOf(locked, moving))
            val pivot = Offset(100000f, -100000f)
            val samples = listOf(
                PockRefAction.TransformSelectedImage(2f, 25f, Offset(6f, -4f), pivot),
                PockRefAction.TransformSelectedImage(2f, 40f, Offset(4f, 8f), pivot),
                PockRefAction.TransformSelectedImage(2f, -10f, Offset(-2f, 2f), pivot),
                PockRefAction.TransformSelectedImage(0.001f, 25f, Offset(6f, -4f), pivot),
                PockRefAction.TransformSelectedImage(0.5f, 40f, Offset(4f, 8f), pivot),
                PockRefAction.TransformSelectedImage(0.5f, -10f, Offset(-2f, 2f), pivot),
            )
            val scales = listOf(8f, 8f, 8f, 0.1f, 0.1f, 0.1f)
            var expected = moving
            vm.onAction(PockRefAction.BeginSceneGesture)
            samples.forEachIndexed { index, sample ->
                expected = expected.copy(
                    center = expected.center + sample.pan / before.canvasScale,
                    scale = scales[index],
                    rotationDegrees = expected.rotationDegrees + sample.rotationChange,
                )
                vm.onAction(sample)
                assertImagePose(expected, vm.uiState.value.images.single { it.id == moving.id })
                if (index % 3 == 2) {
                    vm.coreCoordinator.flush()
                    assertImagePose(expected, vm.uiState.value.images.single { it.id == moving.id })
                    assertImagePose(locked, vm.uiState.value.images.single { it.id == locked.id })
                    assertNoDiagnostics(vm)
                }
            }
            vm.onAction(PockRefAction.EndSceneGesture)
            assertTrue(expected.rotationDegrees > 360f)
            assertOneUndoRedo(vm, before, before.copy(images = listOf(locked, expected)))
        }
    }

    @Test fun groupDragMovesCapturedUnlockedAnnotationsOnceAcrossModes() {
        for (mode in CoreMode.entries) withViewModel(mode) { vm ->
            val before = installGroupDragScene(vm)
            vm.onAction(PockRefAction.BeginImageDrag(before.images.first().id))
            assertEquals(setOf("inside-stroke", "inside-note"), vm.uiState.value.transientDragMarkupIds)
            for (delta in listOf(Offset(500f, 80f), Offset(200f, -40f), Offset(200f, -40f))) {
                vm.onAction(PockRefAction.UpdateImageDrag(delta))
            }
            // Screen deltas clamp to 200 per sample, then divide by canvas zoom.
            val delta = Offset(300f, 0f)
            assertEquals(delta, vm.uiState.value.transientDragDelta)
            vm.coreCoordinator.flush()
            assertScenePose(before, vm.uiState.value)
            vm.onAction(PockRefAction.CommitImageDrag)
            val expected = before.copy(
                images = before.images.map { it.copy(center = it.center + delta) },
                markupStrokes = before.markupStrokes.map {
                    if (it.id == "inside-stroke") it.copy(points = it.points.map { point -> point + delta }) else it
                },
                markupTexts = before.markupTexts.map {
                    if (it.id == "inside-note") it.copy(position = it.position + delta) else it
                },
            )
            assertScenePose(expected, vm.uiState.value)
            assertTrue(vm.uiState.value.transientDragImageIds.isEmpty())
            assertTrue(vm.uiState.value.transientDragMarkupIds.isEmpty())
            assertEquals(Offset.Zero, vm.uiState.value.transientDragDelta)
            assertOneUndoRedo(vm, before, expected)
        }
    }

    @Test fun groupDragCommitIntersectsFrozenMembershipWithUnlockedMarkupAcrossModes() {
        for (mode in CoreMode.entries) withViewModel(mode) { vm ->
            val before = installGroupDragScene(vm)
            vm.onAction(PockRefAction.BeginImageDrag(before.images.first().id))
            assertEquals(setOf("inside-stroke", "inside-note"), vm.uiState.value.transientDragMarkupIds)
            // Exercise a retained preview membership containing stale IDs.
            // Uncaptured in-bounds markup, outside markup and locked markup
            // each remain stationary at the real commit action entry point.
            vm._uiState.value = vm.uiState.value.copy(
                transientDragMarkupIds = setOf("inside-stroke", "locked-stroke", "outside-stroke"),
            )
            vm.onAction(PockRefAction.UpdateImageDrag(Offset(80f, 20f)))
            vm.onAction(PockRefAction.CommitImageDrag)
            val delta = Offset(40f, 10f)
            val expected = before.copy(
                images = before.images.map { it.copy(center = it.center + delta) },
                markupStrokes = before.markupStrokes.map {
                    if (it.id == "inside-stroke") it.copy(points = it.points.map { point -> point + delta }) else it
                },
            )
            assertScenePose(expected, vm.uiState.value)
            assertOneUndoRedo(vm, before, expected)
        }
    }

    @Test fun dragPurePanPreservesLegacyScaleRotationAndCropAcrossModes() {
        for (mode in CoreMode.entries) withViewModel(mode) { vm ->
            val image = vm.uiState.value.images.single().copy(scale = 9f, rotationDegrees = 720f)
            val before = installGestureScene(vm, listOf(image))
            vm.onAction(PockRefAction.BeginImageDrag(image.id))
            vm.onAction(PockRefAction.UpdateImageDrag(Offset(500f, -500f)))
            vm.onAction(PockRefAction.CommitImageDrag)
            val expected = before.copy(images = listOf(image.copy(center = image.center + Offset(100f, -100f))))
            assertScenePose(expected, vm.uiState.value)
            assertOneUndoRedo(vm, before, expected)
        }
    }

    private fun installGestureScene(
        vm: PockRefViewModel,
        images: List<SceneImage>,
        groups: List<SceneGroup> = emptyList(),
        strokes: List<CanvasMarkupStroke> = emptyList(),
        texts: List<CanvasMarkupText> = emptyList(),
    ): PockRefUiState {
        vm._uiState.value = vm.uiState.value.copy(
            images = images, groups = groups, markupStrokes = strokes, markupTexts = texts,
            selectedImageId = images.first().id,
            selectedImageIds = images.mapTo(linkedSetOf()) { it.id },
            selectedGroupIds = emptySet(), editingGroupId = null,
            globalImageLock = false, requiresGroupFlattening = false, markupModeActive = false,
            edgeSnapEnabled = false, rotationSnapEnabled = false, canvasScale = 2f,
            canvasOffset = Offset(30f, -20f),
        )
        vm.coreCoordinator.reset()
        assertNoDiagnostics(vm)
        return vm.uiState.value
    }

    private fun installGroupDragScene(vm: PockRefViewModel): PockRefUiState {
        val base = vm.uiState.value.images.single()
        val images = listOf(-80f, 80f, -60f, 60f).mapIndexed { index, x ->
            base.copy(
                id = "member-$index", center = Offset(x, 0f),
                displaySize = Size2D(80f, 80f), scale = 1f, rotationDegrees = 0f, cropRect = null,
            )
        }
        val groups = listOf(
            SceneGroup(id = "group-a", imageIds = images.take(2).map { it.id }),
            SceneGroup(id = "group-b", imageIds = images.drop(2).map { it.id }),
        )
        val inside = CanvasMarkupStroke(
            id = "inside-stroke", points = listOf(Offset(-10f, 0f), Offset(10f, 0f)),
        )
        val strokes = listOf(
            inside,
            inside.copy(id = "locked-stroke", locked = true),
            inside.copy(id = "outside-stroke", points = listOf(Offset(300f, 0f), Offset(320f, 0f))),
            inside.copy(id = "crossing-stroke", points = listOf(Offset.Zero, Offset(300f, 0f))),
        )
        val note = CanvasMarkupText(
            id = "inside-note", text = "Note", position = Offset.Zero,
            fontSize = 12f, boxSize = Size2D(20f, 20f),
        )
        return installGestureScene(
            vm, images, groups, strokes,
            listOf(note, note.copy(id = "locked-note", locked = true),
                note.copy(id = "outside-note", position = Offset(300f, 0f))),
        )
    }

    private fun expectedTransform(
        image: SceneImage,
        pivot: Offset,
        sample: PockRefAction.TransformSelectedImage,
        pan: Offset,
    ): SceneImage {
        val radians = Math.toRadians(sample.rotationChange.toDouble())
        val cosine = kotlin.math.cos(radians).toFloat()
        val sine = kotlin.math.sin(radians).toFloat()
        val displacement = (image.center - pivot) * sample.scaleChange
        return image.copy(
            center = pivot + Offset(
                displacement.x * cosine - displacement.y * sine,
                displacement.x * sine + displacement.y * cosine,
            ) + pan,
            scale = image.scale * sample.scaleChange,
            rotationDegrees = image.rotationDegrees + sample.rotationChange,
        )
    }

    private fun assertImagePose(expected: SceneImage, actual: SceneImage) {
        assertEquals(expected.id, actual.id)
        assertEquals(expected.center.x, actual.center.x, 0.002f)
        assertEquals(expected.center.y, actual.center.y, 0.002f)
        assertEquals(expected.scale, actual.scale, 0.0001f)
        assertEquals(expected.rotationDegrees, actual.rotationDegrees, 0.002f)
        assertEquals(expected.displaySize, actual.displaySize)
        assertEquals(expected.cropRect, actual.cropRect)
        assertEquals(expected.locked, actual.locked)
        assertEquals(expected.flipX, actual.flipX)
        assertEquals(expected.flipY, actual.flipY)
    }

    private fun assertScenePose(expected: PockRefUiState, actual: PockRefUiState) {
        assertEquals(expected.images.map { it.id }, actual.images.map { it.id })
        expected.images.zip(actual.images).forEach { (before, after) -> assertImagePose(before, after) }
        assertEquals(expected.groups, actual.groups)
        assertEquals(expected.markupStrokes, actual.markupStrokes)
        assertEquals(expected.markupTexts, actual.markupTexts)
        assertEquals(expected.canvasScale, actual.canvasScale)
        assertEquals(expected.canvasOffset, actual.canvasOffset)
    }

    private fun assertOneUndoRedo(vm: PockRefViewModel, before: PockRefUiState, after: PockRefUiState) {
        assertEquals(1, vm.undoStackSize)
        assertEquals(0, vm.redoStackSize)
        if (vm.coreCoordinator.runtime.mode != CoreMode.KOTLIN) assertTrue(vm.coreCoordinator.runtime.canUndo)
        assertNoDiagnostics(vm)
        vm.onAction(PockRefAction.Undo)
        assertScenePose(before, vm.uiState.value)
        assertEquals(0, vm.undoStackSize)
        assertEquals(1, vm.redoStackSize)
        if (vm.coreCoordinator.runtime.mode != CoreMode.KOTLIN) assertFalse(vm.coreCoordinator.runtime.canUndo)
        assertNoDiagnostics(vm)
        vm.onAction(PockRefAction.Redo)
        assertScenePose(after, vm.uiState.value)
        assertEquals(1, vm.undoStackSize)
        assertEquals(0, vm.redoStackSize)
        if (vm.coreCoordinator.runtime.mode != CoreMode.KOTLIN) assertFalse(vm.coreCoordinator.runtime.canRedo)
        assertNoDiagnostics(vm)
    }

    private fun assertNoDiagnostics(vm: PockRefViewModel) {
        val errors = vm.snapshotRecentErrors()
        assertTrue("${vm.coreCoordinator.runtime.mode} diagnostics $errors", errors.isEmpty())
    }

    private fun withViewModel(mode: CoreMode, block: (PockRefViewModel) -> Unit) {
        val directory = File(instrumentation.targetContext.cacheDir, "coordinator-${UUID.randomUUID()}")
        check(directory.mkdirs())
        val application = TestApplication(instrumentation.targetContext, directory)
        application.getSharedPreferences("pockref_core", Context.MODE_PRIVATE)
            .edit().putString("internal_mode", mode.name).commit()
        val store = ViewModelStore()
        lateinit var vm: PockRefViewModel
        try {
            instrumentation.runOnMainSync {
                vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(application))[PockRefViewModel::class.java]
            }
            val image = vm.coreCoordinator.runtime.compactSources(
                PockRefScene(images = listOf(coreSampleImage().copy(locked = false))),
            ).images.single()
            instrumentation.runOnMainSync {
                vm._uiState.value = vm.uiState.value.copy(
                    images = listOf(image), groups = emptyList(), selectedImageId = image.id,
                    selectedImageIds = setOf(image.id), requiresGroupFlattening = false,
                    globalImageLock = false,
                )
                vm.coreCoordinator.reset()
                assertEquals(mode, vm.coreCoordinator.runtime.mode)
                block(vm)
            }
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            application.clearTestPreferences()
            directory.deleteRecursively()
        }
    }

    private class TestApplication(context: Context, private val directory: File) : Application() {
        private val prefix = "core-coordinator-${UUID.randomUUID()}-"
        private val preferences = mutableSetOf<String>()
        init { attachBaseContext(context) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(directory, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(directory, "cache").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val testName = prefix + name
            preferences.add(testName)
            return super.getSharedPreferences(testName, mode)
        }
        fun clearTestPreferences() { preferences.forEach { deleteSharedPreferences(it) } }
    }
}
