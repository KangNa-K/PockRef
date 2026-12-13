package com.pockref.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.ui.geometry.Offset
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.data.AppPreferences
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.app.spen.SpenMode
import com.pockref.app.ui.GestureId
import com.pockref.app.ui.PockRefAction
import com.pockref.app.ui.PockRefViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class FloatingWindowLockGestureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val overlayAppOp = "--user current ${instrumentation.targetContext.packageName} SYSTEM_ALERT_WINDOW"
    private var originalOverlayMode: String? = null

    @Before
    fun grantOverlayPermission() {
        val context = instrumentation.targetContext
        if (Settings.canDrawOverlays(context)) return

        originalOverlayMode = readOverlayMode()
        shell("appops set $overlayAppOp allow")
        waitUntil("overlay permission granted") { Settings.canDrawOverlays(context) }
    }

    @After
    fun restoreOverlayPermission() {
        val mode = originalOverlayMode ?: return
        shell("appops set $overlayAppOp $mode")
        assertEquals("overlay permission restored", mode, readOverlayMode())
    }

    private fun readOverlayMode(): String {
        val result = shell("appops get $overlayAppOp")
        return Regex("(?m)^SYSTEM_ALERT_WINDOW: (\\w+)").find(result)?.groupValues?.get(1)
            ?: if (result.lineSequence().any { it == "No operations." }) "default"
            else error("Could not read overlay AppOp: $result")
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    @Test
    fun stylusHoverEntersAndLeavesFloatingWindow() = withLockedOverlay { fixture ->
        val inside = fixture.center + fixture.image.center
        instrumentation.uiAutomation.waitForIdle(100, 3000)
        hover(inside)
        waitUntil("stylus entered") { KeyWeaveWindow.event == "enter" }
        hover(inside + Offset(3f, 2f))
        assertEquals("enter", KeyWeaveWindow.event)
        hover(fixture.origin + Offset(fixture.width + fixture.dp(16), fixture.dp(100)))
        waitUntil("stylus left") { KeyWeaveWindow.event == "exit" }
    }

    private fun hover(point: Offset) {
        val now = SystemClock.uptimeMillis()
        val pointer = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_STYLUS
        }
        val coordinates = MotionEvent.PointerCoords().apply {
            x = point.x
            y = point.y
        }
        val event = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_HOVER_MOVE, 1, arrayOf(pointer), arrayOf(coordinates),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_STYLUS, 0,
        )
        try {
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            instrumentation.waitForIdleSync()
        } finally {
            event.recycle()
        }
    }

    @Test
    fun hoverZoomPreferenceIsIndependentOfShortcutRouting() = withLockedOverlay { fixture ->
        val vm = fixture.viewModel
        val original = vm.appPrefs.spenHoverZoomEnabled
        try {
            instrumentation.runOnMainSync {
                vm.onAction(PockRefAction.SetHoverPreview(fixture.image.id))
                vm.onAction(PockRefAction.SetSpenHoverZoomEnabled(false))
                assertEquals(null, vm.uiState.value.hoverPreviewImageId)
                assertEquals(false, AppPreferences(instrumentation.targetContext).spenHoverZoomEnabled)
                KeyWeaveWindow.input(MotionEvent.ACTION_HOVER_MOVE)
                assertEquals("enter", KeyWeaveWindow.event)
            }
            instrumentation.uiAutomation.waitForIdle(100, 3000)
            repeat(6) {
                hover(fixture.center + fixture.image.center + Offset(it.toFloat(), 0f))
                SystemClock.sleep(80)
            }
            assertEquals(null, vm.uiState.value.hoverPreviewImageId)
            assertEquals("enter", KeyWeaveWindow.event)
            hover(fixture.origin + Offset(fixture.width + fixture.dp(16), fixture.dp(100)))
        } finally {
            instrumentation.runOnMainSync {
                vm.onAction(PockRefAction.SetSpenHoverZoomEnabled(original))
            }
        }
    }

    @Test
    fun bridgeTracksSessionsAndPreservesManualHighlightAcrossInput() {
        var previous = 0
        repeat(2) {
            withLockedOverlay { fixture ->
                instrumentation.runOnMainSync {
                    val session = KeyWeaveWindow.session
                    assertTrue(session != 0 && session != previous)
                    assertEquals("stale_session", KeyWeaveWindow.execute(previous, "canvas.zoom.in"))
                    assertEquals(null, KeyWeaveWindow.execute(session, "canvas.zoom.in"))
                    assertEquals(1.2f, fixture.viewModel.uiState.value.canvasScale)
                    previous = session
                    KeyWeaveWindow.highlighted.value = true
                    KeyWeaveWindow.input(MotionEvent.ACTION_HOVER_ENTER)
                    assertEquals("enter", KeyWeaveWindow.event)
                    KeyWeaveWindow.input(MotionEvent.ACTION_HOVER_EXIT)
                    assertEquals("exit", KeyWeaveWindow.event)
                    assertTrue(KeyWeaveWindow.highlighted.value)
                }
                gesture(fixture.origin + Offset(fixture.dp(80), fixture.dp(120)), Offset.Zero)
                assertEquals("touch", KeyWeaveWindow.event)
                instrumentation.runOnMainSync {
                    KeyWeaveWindow.input(MotionEvent.ACTION_HOVER_ENTER)
                    KeyWeaveWindow.input(MotionEvent.ACTION_HOVER_EXIT)
                    assertTrue(KeyWeaveWindow.lastTouchInside)
                }
                gesture(fixture.origin + Offset(fixture.width + fixture.dp(16), fixture.dp(100)), Offset.Zero)
                assertEquals("outside", KeyWeaveWindow.event)
                assertEquals(false, KeyWeaveWindow.lastTouchInside)
                assertTrue(KeyWeaveWindow.highlighted.value)
            }
            assertEquals(0, KeyWeaveWindow.session)
            assertEquals("close", KeyWeaveWindow.event)
            assertEquals(false, KeyWeaveWindow.highlighted.value)
        }
    }

    @Test
    fun draggingHandleMovesOnlyTheWindow() = withLockedOverlay { fixture ->
        val before = fixture.viewModel.uiState.value
        val handle = fixture.origin + Offset(fixture.width / 2f, fixture.dp(20))
        val move = Offset(fixture.dp(32), fixture.dp(36))
        gesture(handle, move, steps = 8)
        waitUntil("floating window moved") {
            fixture.preferences.getInt("x", -1) == (fixture.origin.x + move.x).roundToInt() &&
                fixture.preferences.getInt("y", -1) == (fixture.origin.y + move.y).roundToInt()
        }
        val after = fixture.viewModel.uiState.value
        assertEquals(before.canvasOffset, after.canvasOffset)
        assertEquals(before.canvasScale, after.canvasScale)
        assertEquals(before.fittedImageId, after.fittedImageId)
    }

    @Test
    fun smallTapMotionPreservesFocusAndDoubleTapRestoresTheView() = withLockedOverlay { fixture ->
        val viewModel = fixture.viewModel
        val imagePoint = fixture.center + fixture.image.center
        val tapMotion = Offset(fixture.dp(3), fixture.dp(2))

        gesture(imagePoint, tapMotion)
        assertEquals(Offset.Zero, viewModel.uiState.value.canvasOffset)
        SystemClock.sleep(50)
        gesture(imagePoint, tapMotion)
        waitUntil("image focused") { viewModel.uiState.value.fittedImageId == fixture.image.id }

        doubleTap(fixture.center, tapMotion)
        waitUntil("image unfocused") { viewModel.uiState.value.fittedImageId == null }
        assertEquals(Offset.Zero, viewModel.uiState.value.canvasOffset)
        assertEquals(1f, viewModel.uiState.value.canvasScale, 0f)

        val pan = Offset(fixture.dp(44), 0f)
        gesture(imagePoint, pan, steps = 5)
        assertEquals(pan, viewModel.uiState.value.canvasOffset)
        assertEquals(fixture.origin.x.roundToInt(), fixture.preferences.getInt("x", -1))
    }

    @Test
    fun doubleTapFocusesGroupedImageWithoutOpeningGroupEditing() = withLockedOverlay(grouped = true) { fixture ->
        doubleTap(fixture.center + fixture.image.center)
        waitUntil("grouped image focused") { fixture.viewModel.uiState.value.fittedImageId == fixture.image.id }
        assertEquals(null, fixture.viewModel.uiState.value.editingGroupId)
    }

    @Test
    fun liftingPastThePanThresholdMovesOnlyTheCanvas() = withLockedOverlay { fixture ->
        val move = Offset(fixture.dp(3), fixture.dp(2))
        val release = Offset(fixture.dp(44), fixture.dp(16))

        gesture(fixture.center + fixture.image.center, move, releaseDelta = release)

        assertEquals(release, fixture.viewModel.uiState.value.canvasOffset)
        assertEquals(fixture.origin.x.roundToInt(), fixture.preferences.getInt("x", -1))
        assertEquals(fixture.origin.y.roundToInt(), fixture.preferences.getInt("y", -1))
    }

    @Test
    fun minimalModePreservesSelectionAndCanBeRestoredWithoutKeyboard() {
        withLockedOverlay(widthDp = 180) { fixture ->
            val vm = fixture.viewModel
            val selected = setOf(fixture.image.id)
            fun shortcut(id: String) = instrumentation.runOnMainSync {
                assertEquals(null, KeyWeaveWindow.execute(KeyWeaveWindow.session, id))
            }
            shortcut("canvas.lock")
            shortcut("selection.all")
            assertEquals(selected, vm.uiState.value.selectedImageIds)
            val before = vm.uiState.value
            shortcut("window.toggle_minimal")
            assertTrue(fixture.preferences.getBoolean("minimal_mode", false))
            instrumentation.uiAutomation.waitForIdle(300, 4000)
            assertEquals(selected, vm.uiState.value.selectedImageIds)
            assertEquals(before.canvasScale, vm.uiState.value.canvasScale)
            assertEquals(before.canvasOffset, vm.uiState.value.canvasOffset)
            shortcut("image.flipH")
            assertTrue(vm.uiState.value.images.single().flipX)
            shortcut("edit.undo")
            shortcut("image.crop")
            assertEquals(fixture.image.id, vm.uiState.value.cropImageId)
            shortcut("selection.deselect")
            shortcut("image.markup")
            assertTrue(vm.uiState.value.markupModeActive)
            instrumentation.runOnMainSync { vm.onAction(PockRefAction.CancelMarkupSession) }
            gesture(fixture.origin + Offset(fixture.width / 2f, fixture.dp(20)), Offset.Zero)
            instrumentation.uiAutomation.waitForIdle(350, 4000)
            gesture(fixture.origin + Offset(fixture.dp(69), fixture.dp(69)), Offset.Zero)
            waitUntil("minimized") { KeyWeaveWindow.session == 0 }
            gesture(Offset(fixture.dp(52), fixture.dp(108)), Offset.Zero)
            waitUntil("reopened") { KeyWeaveWindow.session != 0 }
            instrumentation.uiAutomation.waitForIdle(300, 4000)
            gesture(fixture.origin + Offset(fixture.width / 2f, fixture.dp(20)), Offset.Zero)
            instrumentation.uiAutomation.waitForIdle(350, 4000)
            gesture(fixture.origin + Offset(fixture.dp(27), fixture.dp(69)), Offset.Zero)
            waitUntil("restored from handle") { !fixture.preferences.getBoolean("minimal_mode", true) }
        }
    }

    private fun withLockedOverlay(grouped: Boolean = false, widthDp: Int = 236, block: (Fixture) -> Unit) {
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences("pockref_floating_window", Context.MODE_PRIVATE)
        val geometryKeys = listOf("x", "y", "width", "height", "bubble_x", "bubble_y")
        val savedMinimalMode = prefs.all["minimal_mode"] as? Boolean
        val savedGeometry = geometryKeys.associateWith { key -> prefs.all[key] as? Int }
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val origin = Offset(dp(24).toFloat(), maxOf(dp(80), statusBarHeight(context) + dp(16)).toFloat())
        val width = dp(widthDp)
        val height = dp(280)
        val image = SceneImage(
            name = "Reference",
            mimeType = "image/png",
            intrinsicWidth = 96,
            intrinsicHeight = 128,
            center = Offset(dp(12).toFloat(), dp(22).toFloat()),
            displaySize = Size2D(dp(96).toFloat(), dp(128).toFloat()),
        )
        prefs.edit {
            putInt("bubble_x", dp(24))
            putInt("bubble_y", dp(80))
            putBoolean("minimal_mode", false)
            putInt("x", origin.x.roundToInt())
            putInt("y", origin.y.roundToInt())
            putInt("width", width)
            putInt("height", height)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewModel: PockRefViewModel
            val service = Intent(context, FloatingWindowService::class.java)
            try {
                scenario.onActivity { activity ->
                    viewModel = ViewModelProvider(activity)[PockRefViewModel::class.java]
                    val state = viewModel.uiState.value
                    viewModel._uiState.value = state.copy(
                        images = listOf(image),
                        groups = if (grouped) listOf(SceneGroup(imageIds = listOf(image.id))) else emptyList(),
                        canvasOffset = Offset.Zero,
                        canvasScale = 1f,
                        globalImageLock = true,
                        lockCanvasFrozen = false,
                        fittedImageId = null,
                        gestureToggles = state.gestureToggles + (GestureId.SINGLE_FINGER_PAN to true),
                    )
                }
                instrumentation.uiAutomation.waitForIdle(600, 4000)
                scenario.onActivity { activity ->
                    FloatingWindowService.launch(activity, viewModel, SpenMode.PRESS_AND_HOLD) {}
                    assertTrue(activity.moveTaskToBack(true))
                }
                waitUntil("overlay attached") { KeyWeaveWindow.session != 0 }
                waitUntil("floating canvas laid out") {
                    viewModel.uiState.value.canvasViewportSize == Size2D(width.toFloat(), height.toFloat())
                }
                instrumentation.waitForIdleSync()
                block(Fixture(viewModel, image, prefs, origin, width, height, density))
            } finally {
                context.stopService(service)
                instrumentation.waitForIdleSync()
                prefs.edit {
                    if (savedMinimalMode == null) remove("minimal_mode") else putBoolean("minimal_mode", savedMinimalMode)
                    savedGeometry.forEach { (key, value) ->
                        if (value == null) remove(key) else putInt(key, value)
                    }
                }
            }
        }
    }

    private fun statusBarHeight(context: Context): Int {
        val metricsInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        } else {
            0
        }
        @Suppress("InternalInsetResource", "DiscouragedApi")
        val resourceId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val resourceInset = if (resourceId != 0) context.resources.getDimensionPixelSize(resourceId) else 0
        return maxOf(metricsInset, resourceInset)
    }

    private fun doubleTap(point: Offset, motion: Offset = Offset.Zero) {
        gesture(point, motion)
        SystemClock.sleep(50)
        gesture(point, motion)
    }

    private fun gesture(start: Offset, delta: Offset, steps: Int = 1, releaseDelta: Offset = delta) {
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, point: Offset) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, start)
        if (delta != Offset.Zero) {
            repeat(steps) { index ->
                SystemClock.sleep(24)
                send(MotionEvent.ACTION_MOVE, start + delta * ((index + 1f) / steps))
            }
        }
        send(MotionEvent.ACTION_UP, start + releaseDelta)
        instrumentation.waitForIdleSync()
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 4_000L
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(24)
        assertTrue(description, condition())
    }

    private data class Fixture(
        val viewModel: PockRefViewModel,
        val image: SceneImage,
        val preferences: android.content.SharedPreferences,
        val origin: Offset,
        val width: Int,
        val height: Int,
        val density: Float,
    ) {
        fun dp(value: Int) = (value * density).roundToInt().toFloat()
        val center: Offset get() = origin + Offset(width / 2f, height / 2f)
    }
}
