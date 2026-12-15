package com.pockref.app.ui

import androidx.compose.ui.geometry.Offset
import com.pockref.app.model.CanvasMarkupStroke
import kotlin.math.*

/** Geometry-only freehand recognition. Tolerances are normalized by gesture size. */
internal fun regularizeMarkupStrokeForCommit(stroke: CanvasMarkupStroke): CanvasMarkupStroke {
    val points = cleanedMarkupPoints(stroke.points)
    val recognized = recognizeMarkupShape(points, stroke.lineWidth)
    return if (recognized == null) {
        stroke.copy(points = smoothMarkupStrokePoints(points))
    } else {
        stroke.copy(points = recognized.points, kind = recognized.kind)
    }
}

/**
 * Applies a small, adaptive one-pole stabilizer while the stroke is being drawn.
 * Slow movement receives more smoothing because hand tremor is most visible there.
 * Fast movement keeps a larger fraction of the new sample to avoid visible lag.
 */
internal fun stabilizedMarkupPoint(stroke: CanvasMarkupStroke, rawPoint: Offset): Offset {
    val last = stroke.points.lastOrNull() ?: return rawPoint
    if (stroke.points.size < 2) return rawPoint
    val previous = stroke.points[stroke.points.lastIndex - 1]
    val speed = markupDistance(last, previous)
    val alpha = (0.24f + (speed / 18f).coerceIn(0f, 1f) * 0.46f).coerceIn(0.24f, 0.70f)
    val filtered = last + (rawPoint - last) * alpha
    val velocity = filtered - last
    return filtered + velocity * 0.10f
}

internal data class RecognizedMarkupShape(val kind: String, val points: List<Offset>)

private fun recognizeMarkupShape(points: List<Offset>, lineWidth: Float): RecognizedMarkupShape? {
    if (points.size < 7) return null
    val bounds = points.markupBounds() ?: return null
    val size = max(bounds.width, bounds.height)
    if (size < max(8f, lineWidth * 6f)) return null
    val sample = uniformMarkupSamples(points, 96)
    if (markupDistance(sample.first(), sample.last()) > size * .22f) {
        return recognizeMarkupLine(sample, size, lineWidth)?.let { RecognizedMarkupShape("line", it) }
    }
    val candidates = buildList {
        recognizeMarkupEllipse(sample, size)?.let(::add)
        recognizeMarkupRectangle(sample, size)?.let(::add)
        recognizeMarkupPolygon(sample, size)?.let(::add)
    }
    return candidates.minByOrNull { candidate ->
        markupShapeError(sample, candidate) + when (candidate.size) {
            97 -> .004f
            5 -> .002f
            else -> .008f
        }
    }?.let { pointsForShape ->
        val kind = when (pointsForShape.size) {
            97 -> "ellipse"
            5 -> "rectangle"
            else -> "polygon"
        }
        RecognizedMarkupShape(kind, pointsForShape)
    }
}

private fun recognizeMarkupLine(points: List<Offset>, size: Float, lineWidth: Float): List<Offset>? {
    val first = points.first()
    val last = points.last()
    val length = markupDistance(first, last)
    if (length < size * .72f) return null
    return if (points.maxOf { it.distanceToLine(first, last) } <= max(lineWidth * 1.6f, size * .045f)) {
        listOf(first, last)
    } else null
}

private fun recognizeMarkupRectangle(points: List<Offset>, size: Float): List<Offset>? {
    val frame = principalFrame(points)
    val projected = points.map(frame::project)
    val left = projected.minOf { it.x }; val right = projected.maxOf { it.x }
    val top = projected.minOf { it.y }; val bottom = projected.maxOf { it.y }
    if (right - left < size * .15f || bottom - top < size * .15f) return null
    val corners = listOf(
        frame.unproject(Offset(left, top)), frame.unproject(Offset(right, top)),
        frame.unproject(Offset(right, bottom)), frame.unproject(Offset(left, bottom)),
    )
    return if (markupShapeError(points, corners + corners.first()) <= .075f) corners + corners.first() else null
}

private fun recognizeMarkupPolygon(points: List<Offset>, size: Float): List<Offset>? {
    var simplified = rdpMarkupPoints(points + points.first(), size * .045f)
    if (simplified.size > 1 && markupDistance(simplified.first(), simplified.last()) < size * .18f) simplified = simplified.dropLast(1)
    simplified = removeNearMarkupDuplicates(simplified, size * .07f)
    if (simplified.size !in 3..8 || abs(markupPolygonArea(simplified)) < size * size * .12f) return null
    return if (markupShapeError(points, simplified + simplified.first()) <= .075f) simplified + simplified.first() else null
}

private fun recognizeMarkupEllipse(points: List<Offset>, size: Float): List<Offset>? {
    val frame = principalFrame(points)
    val projected = points.map(frame::project)
    val left = projected.minOf { it.x }; val right = projected.maxOf { it.x }
    val top = projected.minOf { it.y }; val bottom = projected.maxOf { it.y }
    val rx = (right - left) / 2f; val ry = (bottom - top) / 2f
    if (rx < size * .08f || ry < size * .08f) return null
    val center = Offset((left + right) / 2f, (top + bottom) / 2f)
    val error = projected.map { point ->
        abs(sqrt(((point.x - center.x) / rx).pow(2) + ((point.y - center.y) / ry).pow(2)) - 1f)
    }.average()
    if (error > .105) return null
    val circle = min(rx, ry) / max(rx, ry) >= .84f
    val radiusX = if (circle) (rx + ry) / 2f else rx
    val radiusY = if (circle) radiusX else ry
    val start = atan2(projected.first().y - center.y, projected.first().x - center.x)
    return (0..96).map { index ->
        val theta = start + index * 2f * PI.toFloat() / 96f
        frame.unproject(Offset(center.x + cos(theta) * radiusX, center.y + sin(theta) * radiusY))
    }
}

private data class MarkupFrame(val center: Offset, val angle: Float) {
    private val c = cos(angle); private val s = sin(angle)
    fun project(point: Offset): Offset { val d = point - center; return Offset(d.x * c + d.y * s, -d.x * s + d.y * c) }
    fun unproject(point: Offset): Offset = center + Offset(point.x * c - point.y * s, point.x * s + point.y * c)
}

private fun principalFrame(points: List<Offset>): MarkupFrame {
    val center = Offset(points.map { it.x }.average().toFloat(), points.map { it.y }.average().toFloat())
    var xx = 0f; var yy = 0f; var xy = 0f
    points.forEach { val dx = it.x - center.x; val dy = it.y - center.y; xx += dx * dx; yy += dy * dy; xy += dx * dy }
    return MarkupFrame(center, .5f * atan2(2f * xy, xx - yy))
}

private fun markupShapeError(source: List<Offset>, shape: List<Offset>): Float {
    val edges = shape.zipWithNext()
    if (edges.isEmpty()) return 1f
    val scale = max(source.maxOf { it.x } - source.minOf { it.x }, source.maxOf { it.y } - source.minOf { it.y }).coerceAtLeast(1f)
    return sqrt(source.map { point -> edges.minOf { (a, b) -> point.distanceToSegment(a, b) }.pow(2) }.average()).toFloat() / scale
}

private fun uniformMarkupSamples(points: List<Offset>, count: Int): List<Offset> {
    val cumulative = mutableListOf(0f)
    points.zipWithNext().forEach { (a, b) -> cumulative += cumulative.last() + markupDistance(a, b) }
    val total = cumulative.lastOrNull() ?: return points
    if (total <= 0f) return points
    return (0 until count).map { index ->
        val target = total * index / (count - 1).toFloat()
        val segment = (0 until cumulative.lastIndex).firstOrNull { target <= cumulative[it + 1] } ?: cumulative.lastIndex - 1
        val t = ((target - cumulative[segment]) / (cumulative[segment + 1] - cumulative[segment]).coerceAtLeast(.0001f)).coerceIn(0f, 1f)
        points[segment] * (1f - t) + points[segment + 1] * t
    }
}

private fun smoothMarkupStrokePoints(points: List<Offset>): List<Offset> {
    if (points.size < 4) return points
    var smoothed = points
    repeat(2) {
        smoothed = buildList {
            add(smoothed.first())
            for (i in 1 until smoothed.lastIndex) {
                add(smoothed[i - 1] * .20f + smoothed[i] * .60f + smoothed[i + 1] * .20f)
            }
            add(smoothed.last())
        }
    }
    return smoothed
}

private fun cleanedMarkupPoints(points: List<Offset>): List<Offset> = points.fold(mutableListOf()) { result, point ->
    if (result.lastOrNull()?.let { markupDistance(it, point) > 0f } != false) result += point
    result
}

private fun removeNearMarkupDuplicates(points: List<Offset>, distance: Float): List<Offset> = points.fold(mutableListOf()) { result, point ->
    if (result.lastOrNull()?.let { markupDistance(it, point) >= distance } != false) result += point
    result
}

private fun rdpMarkupPoints(points: List<Offset>, epsilon: Float): List<Offset> {
    if (points.size <= 2) return points
    val first = points.first(); val last = points.last()
    val farthest = points.drop(1).dropLast(1).mapIndexed { index, point -> index + 1 to point.distanceToLine(first, last) }.maxByOrNull { it.second }
        ?: return listOf(first, last)
    return if (farthest.second > epsilon) rdpMarkupPoints(points.subList(0, farthest.first + 1), epsilon).dropLast(1) + rdpMarkupPoints(points.subList(farthest.first, points.size), epsilon) else listOf(first, last)
}

private fun List<Offset>.markupBounds(): MarkupBounds? = firstOrNull()?.let { MarkupBounds(minOf { it.x }, maxOf { it.x }, minOf { it.y }, maxOf { it.y }) }
private data class MarkupBounds(val left: Float, val right: Float, val top: Float, val bottom: Float) { val width get() = right - left; val height get() = bottom - top }
private fun Offset.distanceToLine(a: Offset, b: Offset): Float { val length = markupDistance(a, b); return if (length <= .0001f) markupDistance(this, a) else abs((x - a.x) * (b.y - a.y) - (y - a.y) * (b.x - a.x)) / length }
private fun Offset.distanceToSegment(a: Offset, b: Offset): Float { val v = b - a; val denominator = v.x * v.x + v.y * v.y; val t = if (denominator <= .0001f) 0f else (((this - a).x * v.x + (this - a).y * v.y) / denominator).coerceIn(0f, 1f); return markupDistance(this, a + v * t) }
private fun markupPolygonArea(points: List<Offset>): Float = points.indices.sumOf { i -> val n = points[(i + 1) % points.size]; (points[i].x * n.y - n.x * points[i].y).toDouble() }.toFloat() / 2f
private fun markupDistance(a: Offset, b: Offset): Float = (a - b).getDistance()
