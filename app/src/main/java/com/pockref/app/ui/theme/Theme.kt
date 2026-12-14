package com.pockref.app.ui.theme

import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import com.pockref.app.data.ThemeMode
import com.pockref.app.ui.GlassBackdropHost

internal object StudioMotion {
    const val Press = 90
    const val Switch = 160
    const val Enter = 180
    const val Exit = 140
    val EaseOut = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)
}

internal val SelectionBlue = Color(0xFF405FC4)
internal val SelectionEdge = Color(0xAA123446)

private val LightAccent = Color(0xFF4757D6)
private val DarkAccent = Color(0xFFB2BCFF)

internal fun ColorScheme.forGlassPanel(): ColorScheme = if (surface.luminance() > 0.5f) {
    copy(primary = Color(0xFF394AC0), onSurfaceVariant = Color(0xFF5B606B), error = Color(0xFFAE2C34))
} else {
    copy(error = Color(0xFFFF8B8E))
}

internal fun studioColors(dark: Boolean) = with(if (dark) darkColorScheme() else lightColorScheme()) {
    val base = if (dark) Color(0xFF141518) else Color(0xFFF5F6F8)
    val panel = if (dark) Color(0xFF222428) else Color.White
    val raised = if (dark) Color(0xFF2D3035) else Color(0xFFECEEF2)
    val ink = if (dark) Color(0xFFF0F1F3) else Color(0xFF202124)
    val secondaryInk = if (dark) Color(0xFFA5AAB4) else Color(0xFF626873)
    val accent = if (dark) DarkAccent else LightAccent
    val accentInk = if (dark) Color(0xFF18225F) else Color.White
    val accentFill = if (dark) Color(0xFF303965) else Color(0xFFE5E9FF)
    val accentText = if (dark) Color(0xFFDFE3FF) else Color(0xFF26347E)
    copy(
        primary = accent, onPrimary = accentInk,
        primaryContainer = accentFill, onPrimaryContainer = accentText,
        secondary = accent, onSecondary = accentInk,
        secondaryContainer = accentFill, onSecondaryContainer = accentText,
        tertiary = accent, onTertiary = accentInk,
        tertiaryContainer = accentFill, onTertiaryContainer = accentText,
        error = if (dark) Color(0xFFFF7479) else Color(0xFFC73E43),
        onError = if (dark) Color(0xFF390006) else Color.White,
        background = base, onBackground = ink,
        surface = panel, onSurface = ink,
        surfaceVariant = raised, onSurfaceVariant = secondaryInk,
        surfaceContainerLowest = base, surfaceContainerLow = panel,
        surfaceContainer = raised, surfaceContainerHigh = raised,
        surfaceContainerHighest = raised, surfaceTint = Color.Transparent,
        outline = secondaryInk,
        outlineVariant = if (dark) Color(0xFF383B41) else Color(0xFFDFE2E7),
        inversePrimary = if (dark) LightAccent else DarkAccent,
        inverseSurface = ink, inverseOnSurface = panel,
    )
}

private val LightColors = studioColors(false)
private val DarkColors = studioColors(true)
private val StudioShapes = Shapes(
    extraSmall = RoundedCornerShape(Dimens.ButtonCornerRadius),
    small = RoundedCornerShape(Dimens.ButtonCornerRadius),
    medium = RoundedCornerShape(Dimens.ChromeCornerRadius),
    large = RoundedCornerShape(Dimens.PanelCornerRadius),
    extraLarge = RoundedCornerShape(Dimens.DialogCornerRadius),
)

@Composable
fun PockRefTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = false,
    frostedGlassEnabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colors = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        dark -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colors, typography = Typography, shapes = StudioShapes) {
        GlassBackdropHost(enabled = frostedGlassEnabled, content = content)
    }
}
