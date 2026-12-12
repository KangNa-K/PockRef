package com.pockref.app.ui

import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.MainActivity
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31)
class StudioGlassRenderingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun selectedImageKeepsHdTargetAcrossGlassChanges() {
        val image = SceneImage(
            name = "Reference",
            mimeType = "image/png",
            imageBytes = instrumentation.context.assets.open("pur-compat/image-1.png").use { it.readBytes() },
            intrinsicWidth = 240,
            intrinsicHeight = 160,
            center = Offset.Zero,
            displaySize = Size2D(240f, 160f),
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            for (enabled in listOf(false, true, false, true)) {
                scenario.onActivity { activity ->
                    val viewModel = ViewModelProvider(activity)[PockRefViewModel::class.java]
                    viewModel._uiState.value = viewModel.uiState.value.copy(
                        images = listOf(image),
                        selectedImageId = image.id,
                        selectedImageIds = setOf(image.id),
                        frostedGlassEnabled = enabled,
                        canvasOffset = Offset.Zero,
                        canvasScale = 1f,
                    )
                }
                instrumentation.waitForIdleSync()
                val automation = instrumentation.uiAutomation
                automation.waitForIdle(100, 5_000)
                val bounds = Rect()
                val deadline = SystemClock.uptimeMillis() + 5_000
                while (bounds.isEmpty && SystemClock.uptimeMillis() < deadline) {
                    automation.rootInActiveWindow?.let { findHdTarget(it) }?.getBoundsInScreen(bounds)
                    if (bounds.isEmpty) SystemClock.sleep(50)
                }
                val minimum = 48 * instrumentation.targetContext.resources.displayMetrics.density
                assertTrue("HD bounds $bounds with glass=$enabled", minOf(bounds.width(), bounds.height()) >= minimum - 1f)
            }
        }
    }

    private fun findHdTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.contentDescription == "高清显示") {
            return if (node.isClickable) node else node.parent?.takeIf { it.isClickable }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            findHdTarget(child)?.let { return it }
        }
        return null
    }
}
