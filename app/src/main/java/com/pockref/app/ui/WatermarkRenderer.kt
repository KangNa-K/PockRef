package com.pockref.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.pockref.app.model.CanvasWatermark
import com.pockref.app.model.WatermarkMode
import kotlin.math.max
import kotlin.math.min

internal object WatermarkRenderer {
    fun decode(bytes: ByteArray, maxDimension: Int = 2048): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxDimension) {
            sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }

    fun draw(canvas: Canvas, bitmap: Bitmap, watermark: CanvasWatermark, bounds: RectF) {
        if (!watermark.enabled || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = (watermark.opacity.coerceIn(0f, 1f) * 255f).toInt()
        }
        val save = canvas.save()
        try {
            canvas.clipRect(bounds)
            when (watermark.mode) {
                WatermarkMode.FULL_SCREEN -> drawFullScreen(canvas, bitmap, watermark, bounds, paint)
                WatermarkMode.CENTER -> drawCenter(canvas, bitmap, watermark, bounds, paint)
                WatermarkMode.TILED -> drawTiled(canvas, bitmap, watermark, bounds, paint)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun drawFullScreen(
        canvas: Canvas,
        bitmap: Bitmap,
        watermark: CanvasWatermark,
        bounds: RectF,
        paint: Paint,
    ) {
        rotateAroundCenter(canvas, watermark.rotationDegrees, bounds)
        canvas.drawBitmap(bitmap, null, bounds, paint)
    }

    private fun drawCenter(
        canvas: Canvas,
        bitmap: Bitmap,
        watermark: CanvasWatermark,
        bounds: RectF,
        paint: Paint,
    ) {
        val fit = min(bounds.width() / bitmap.width, bounds.height() / bitmap.height)
        val size = fit * watermark.scale.coerceIn(0.01f, 4f)
        val width = bitmap.width * size
        val height = bitmap.height * size
        val left = bounds.centerX() - width / 2f
        val top = bounds.centerY() - height / 2f
        rotateAroundCenter(canvas, watermark.rotationDegrees, bounds)
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), paint)
    }

    private fun drawTiled(
        canvas: Canvas,
        bitmap: Bitmap,
        watermark: CanvasWatermark,
        bounds: RectF,
        paint: Paint,
    ) {
        val shortestEdge = min(bounds.width(), bounds.height())
        val height = max(1f, shortestEdge * watermark.scale.coerceIn(0.01f, 4f))
        val width = max(1f, bitmap.width.toFloat() / bitmap.height.toFloat() * height)
        val gapX = watermark.spacingX.coerceAtLeast(0f)
        val gapY = watermark.spacingY.coerceAtLeast(0f)
        val stepX = max(1f, width + gapX)
        val stepY = max(1f, height + gapY)

        rotateAroundCenter(canvas, watermark.rotationDegrees, bounds)
        var top = bounds.top - height
        while (top <= bounds.bottom + height) {
            var left = bounds.left - width
            while (left <= bounds.right + width) {
                canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), paint)
                left += stepX
            }
            top += stepY
        }
    }

    private fun rotateAroundCenter(canvas: Canvas, degrees: Float, bounds: RectF) {
        if (degrees.isFinite() && degrees != 0f) {
            canvas.rotate(degrees, bounds.centerX(), bounds.centerY())
        }
    }
}
