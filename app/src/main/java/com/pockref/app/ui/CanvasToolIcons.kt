package com.pockref.app.ui

import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Canvas commands share a 24-unit viewport and rounded stroke endpoints. */
internal object CanvasToolIcons {
    private fun lineIcon(name: String, path: String) = lazy {
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            )
        }.build()
    }

    val Import by lineIcon("Import", "M13 4H5Q3 4 3 6V18Q3 20 5 20H18Q20 20 20 18V11 M3 17L9 11L13 15L16 12L20 16 M18 2V8 M15 5H21")
    val Floating by lineIcon("Floating", "M21 9V6Q21 4 19 4H5Q3 4 3 6V17Q3 19 5 19H9 M12 12H21V20H12Z M7 8L10 11 M7 11H10V8")
    val Arrange by lineIcon("Arrange", "M3 4H10V13H3Z M3 17H10V21H3Z M14 12H21V21H14Z M17 2Q17 6 13 6Q17 6 17 10Q17 6 21 6Q17 6 17 2Z")
    val Group by lineIcon("Group", "M3 6V3H6 M10 3H14 M18 3H21V6 M21 10V14 M21 18V21H18 M14 21H10 M6 21H3V18 M3 14V10 M7 7H13V13H7Z M13 11H17V17H11V13")
    val Flip by lineIcon("Flip", "M12 2V5 M12 9V15 M12 19V22 M8 6V18H2Z M16 6V18H22Z")
    val Rotate by lineIcon("Rotate", "M3 10H14V21H3Z M8 6C13 0 22 5 20 14 M16 11L20 15L23 10")
    val Export by lineIcon("Export", "M12 15V3 M7 8L12 3L17 8 M4 14V18Q4 20 6 20H18Q20 20 20 18V14")
    val Cover by lineIcon("Cover", "M11 4H5Q3 4 3 6V18Q3 20 5 20H18Q20 20 20 18V14 M3 17L9 11L13 15L16 13L20 17 M17 2L18.6 5.4L22 6L19.5 8.4L20 12L17 10.3L14 12L14.5 8.4L12 6L15.4 5.4Z")
    val Frozen by lineIcon("Frozen", "M20 8V5Q20 3 18 3H5Q3 3 3 5V17Q3 19 5 19H9 M12 14H22V21H12Z M14 14V12A3 3 0 0 1 20 12V14 M17 17V18")
}
