package com.pockref.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.pockref.app.ui.theme.forGlassPanel
import com.pockref.app.ui.theme.studioColors
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioContrastTest {
    @Test
    fun libraryAndSettingsTextHasSufficientContrast() {
        for (dark in listOf(false, true)) {
            val colors = studioColors(dark)
            for (surface in listOf(colors.background, colors.surface, colors.surfaceVariant)) {
                assertReadable(colors.onSurface, surface)
                assertReadable(colors.onSurfaceVariant, surface)
                assertReadable(colors.primary, surface)
            }
            assertReadable(colors.onPrimary, colors.primary)
            assertReadable(colors.onPrimaryContainer, colors.primaryContainer)
            assertReadable(colors.error, colors.surface)
        }
    }

    @Test
    fun glassTextRemainsReadableOverOppositeCanvasColors() {
        for (dark in listOf(false, true)) {
            val colors = studioColors(dark)
            val canvas = if (dark) Color.White else Color.Black
            val toolbar = colors.surface.copy(alpha = GlassRole.Floating.tintAlpha).compositeOver(canvas)
            val panel = colors.surface.copy(alpha = GlassRole.Popup.tintAlpha).compositeOver(canvas)
            val hdBadge = colors.primaryContainer.copy(alpha = GlassRole.Popup.tintAlpha).compositeOver(canvas)
            assertReadable(colors.onSurface, toolbar)
            assertReadable(colors.onPrimaryContainer, hdBadge)
            with(colors.forGlassPanel()) {
                assertReadable(onSurface, panel)
                assertReadable(onSurfaceVariant, panel)
                assertReadable(primary, panel)
                assertReadable(error, panel)
            }
        }
    }

    private fun assertReadable(text: Color, background: Color) {
        val lighter = maxOf(text.luminance(), background.luminance())
        val darker = minOf(text.luminance(), background.luminance())
        val contrast = (lighter + 0.05f) / (darker + 0.05f)
        assertTrue("$text on $background has contrast $contrast", contrast >= 4.5f)
    }
}
