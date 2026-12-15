package com.pockref.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import com.pockref.app.ui.theme.Dimens
import kotlinx.coroutines.delay

internal object CanvasToolColors {
    val dark @Composable get() = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val surface @Composable get() = (if (dark) Color(0xFF25272B) else Color.White).copy(alpha = 0.96f)
    val foreground @Composable get() = if (dark) Color(0xFFE5E7EB) else Color(0xFF303238)
    val border @Composable get() = if (dark) Color.White.copy(alpha = .10f) else Color.Black.copy(alpha = .08f)
    val accent @Composable get() = if (dark) Color(0xFFADC1FF) else Color(0xFF405FC4)
    val selected @Composable get() = if (dark) Color(0xFF303D63) else Color(0xFFE8EDFF)
    val danger @Composable get() = if (dark) Color(0xFFFF8585) else Color(0xFFD84444)
}

@Composable
internal fun CanvasToolSurface(
    modifier: Modifier = Modifier,
    color: Color = CanvasToolColors.surface,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier,
        color = color,
        contentColor = CanvasToolColors.foreground,
        shape = RoundedCornerShape(Dimens.ChromeCornerRadius),
        border = BorderStroke(Dimens.ChromeBorderWidth, CanvasToolColors.border),
        shadowElevation = Dimens.ToolbarElevation,
        content = content,
    )
}

@Composable
internal fun CanvasToolButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    tint: Color = Color.Unspecified,
    showLabelOnLongPress: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val foreground = when {
        tint != Color.Unspecified -> tint
        active -> CanvasToolColors.accent
        else -> CanvasToolColors.foreground
    }
    val background by animateColorAsState(when {
        pressed -> CanvasToolColors.accent.copy(alpha = .2f)
        active -> CanvasToolColors.selected
        hovered -> CanvasToolColors.accent.copy(alpha = .1f)
        else -> Color.Transparent
    }, tween(100), label = "tool background")
    val scale by animateFloatAsState(if (pressed) .94f else 1f, tween(100), label = "tool press")
    var longPressLabel by remember { mutableStateOf(false) }
    if (longPressLabel) {
        LaunchedEffect(Unit) {
            delay(1500)
            longPressLabel = false
        }
    }
    var motion by remember { mutableIntStateOf(0) }
    Box(
        modifier.size(Dimens.MinTouchTarget)
            .clip(RoundedCornerShape(Dimens.ButtonCornerRadius))
            .background(background)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Move || event.type == PointerEventType.Press) motion++
                    }
                }
            }
            .combinedClickable(
                interactionSource = interaction, indication = null, enabled = enabled,
                role = Role.Button, onClick = onClick,
                onLongClick = if (showLabelOnLongPress) ({ longPressLabel = true }) else onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(Dimens.ToolbarIcon).graphicsLayer {
            scaleX = scale
            scaleY = scale
        }, tint = if (enabled) foreground else foreground.copy(alpha = .32f))
        if (longPressLabel || (hovered && !pressed)) key(motion, label) {
            var show by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(400)
                show = true
            }
            if (longPressLabel || show) {
                val offset = with(androidx.compose.ui.platform.LocalDensity.current) { 40.dp.roundToPx() }
                Popup(Alignment.TopCenter, IntOffset(0, -offset)) {
                    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.inverseSurface,
                        contentColor = MaterialTheme.colorScheme.inverseOnSurface) {
                        Text(label, Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CanvasToolDivider(inset: Dp = 6.dp) {
    Box(Modifier.padding(horizontal = inset).size(1.dp, 20.dp).background(CanvasToolColors.foreground.copy(alpha = .16f)))
}
