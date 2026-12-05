package com.pockref.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SceneGroupLabelRenderingTest {
    @Test
    fun zoomLeavesOnlyTheFocalGroupLabelInView() {
        val centers = listOf(Offset(-116f, -16f), Offset.Zero, Offset(140f, 20f))
        val overview = renderGroups(centers, scale = 1f)
        val zoomed = renderGroups(centers, scale = 3f)

        assertTrue(hasLabelPixels(overview, 0 until 28))
        assertTrue(hasLabelPixels(overview, 260 until 286))
        assertTrue(hasLabelPixels(zoomed, 40 until 66))
        assertFalse(hasLabelPixels(zoomed, 0 until 28))
        assertFalse(hasLabelPixels(zoomed, 292 until VIEWPORT_WIDTH))
    }

    @Test
    fun partialFramesWithOffscreenCornersDoNotDrawLabels() {
        val left = renderGroups(listOf(Offset(-150f, 0f)))
        val top = renderGroups(listOf(Offset(0f, -161f)))

        assertFalse(hasLabelPixels(left, 0 until VIEWPORT_WIDTH))
        assertFalse(hasLabelPixels(top, 0 until VIEWPORT_WIDTH))
    }

    @Test
    fun labelAtRightEdgeStaysWithItsCornerAndClipsAtTheViewport() {
        val nearRight = renderGroups(listOf(Offset(190f, 0f)))

        assertFalse(hasLabelPixels(nearRight, 0 until 310))
        assertTrue(hasLabelPixels(nearRight, 310 until VIEWPORT_WIDTH))
        assertFalse(hasLabelPixels(nearRight, VIEWPORT_WIDTH until nearRight.width))
    }

    private fun renderGroups(centers: List<Offset>, scale: Float = 1f): Bitmap {
        // Leave space beyond the draw scope to detect drawing outside its viewport.
        val bitmap = Bitmap.createBitmap(VIEWPORT_WIDTH + 32, VIEWPORT_HEIGHT, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(bitmap.asImageBitmap()),
            size = Size(VIEWPORT_WIDTH.toFloat(), VIEWPORT_HEIGHT.toFloat()),
        ) {
            centers.forEachIndexed { index, center ->
                val image = SceneImage(
                    id = "image-$index",
                    name = "Reference",
                    mimeType = "image/png",
                    intrinsicWidth = 56,
                    intrinsicHeight = 56,
                    center = center,
                    displaySize = Size2D(56f, 56f),
                )
                drawSceneGroupContainer(
                    group = SceneGroup(imageIds = listOf(image.id)),
                    images = listOf(image),
                    isSelected = false,
                    centerOffset = this.center,
                    canvasScale = scale,
                    canvasOffset = Offset.Zero,
                )
            }
        }
        return bitmap
    }

    private fun hasLabelPixels(bitmap: Bitmap, columns: IntRange): Boolean {
        // The light label is brighter than both the black background and the unselected outline.
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (y in 0 until bitmap.height) {
            for (x in columns) {
                val pixel = pixels[y * bitmap.width + x]
                if (Color.red(pixel) > 180 && Color.green(pixel) > 180 && Color.blue(pixel) > 180) return true
            }
        }
        return false
    }

    private companion object {
        const val VIEWPORT_WIDTH = 320
        const val VIEWPORT_HEIGHT = 400
    }
}
