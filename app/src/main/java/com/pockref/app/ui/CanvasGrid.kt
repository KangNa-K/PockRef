package com.pockref.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

/** Draw only visible lines, sharing the images' world origin and presentation offset. */
internal fun DrawScope.drawCanvasGrid(
    backgroundColor: Color,
    canvasScale: Float,
    canvasOffset: Offset,
) {
    if (!canvasScale.isFinite() || canvasScale <= 0f ||
        !canvasOffset.x.isFinite() || !canvasOffset.y.isFinite() ||
        size.width <= 0f || size.height <= 0f
    ) return

    // Double precision keeps the phase stable when panning far from the world origin.
    var spacing = 64.0 * canvasScale
    val minSpacing = 12.dp.toPx().toDouble()
    while (spacing < minSpacing) spacing *= 5.0

    val originX = size.width / 2.0 + canvasOffset.x
    val originY = size.height / 2.0 + canvasOffset.y
    val ink = if (backgroundColor.luminance() > 0.5f) Color.Black else Color.White
    val major = ink.copy(alpha = 0.08f)
    val minor = ink.copy(alpha = 0.04f)

    // Track the phase over a whole group so panning never changes which line is major.
    fun drawAxis(origin: Double, length: Float, vertical: Boolean) {
        val period = spacing * 5.0
        val phase = ((origin % period) + period) % period
        val first = ceil(-phase / spacing).toInt()
        val end = ceil((length - phase) / spacing).toInt()
        for (index in first until end) {
            val position = (phase + index * spacing).toFloat()
            val color = if (index % 5 == 0) major else minor
            if (vertical) {
                drawLine(color, Offset(position, 0f), Offset(position, size.height), 1f)
            } else {
                drawLine(color, Offset(0f, position), Offset(size.width, position), 1f)
            }
        }
    }
    drawAxis(originX, size.width, vertical = true)
    drawAxis(originY, size.height, vertical = false)
}
