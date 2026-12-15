package com.pockref.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import com.pockref.app.model.MinimapDisplayMode
import com.pockref.app.model.MinimapDockEdge
import com.pockref.app.model.MinimapSliderOrientation
import com.pockref.app.model.PockRefUiState
import com.pockref.app.ui.theme.Dimens
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val compactWidth = 600.dp
private val mapButtonWidth = 56.dp
private val zoomButtonWidth = 80.dp
private val navigationWidth = mapButtonWidth + 13.dp + zoomButtonWidth

internal val selectionRailInset = Dimens.BottomPanelChromeSize + 8.dp

internal fun minimapFooterWidth(state: PockRefUiState, width: Dp): Dp =
    if (width < compactWidth && state.minimapCollapsed) mapButtonWidth else navigationWidth

/** Width only. The caller owns the outer corner inset and the toolbar gap. */
internal fun minimapReservedWidth(state: PockRefUiState, maxWidth: Dp, maxHeight: Dp): Dp {
    if (state.images.isEmpty() || maxWidth < 320.dp || maxHeight < 320.dp) return 0.dp
    val footer = minimapFooterWidth(state, maxWidth)
    if (state.minimapCollapsed) return footer
    val panel = when {
        state.minimapDisplayMode == MinimapDisplayMode.MINIMAP -> MINIMAP_PANEL_MAX_DP
        state.minimapSliderOrientation == MinimapSliderOrientation.VERTICAL -> Dimens.BottomPanelChromeSize
        else -> Dimens.BottomPanelChromeSize * 4
    }
    val room = maxWidth - Dimens.CornerInset * 2 - selectionRailInset -
        8.dp - Dimens.BottomPanelChromeSize
    return maxOf(footer, minOf(panel, room))
}

/** Use the measured size, including the footer, when restoring a saved position after resize. */
internal fun Modifier.minimapPlacement(state: PockRefUiState): Modifier = layout { measurable, constraints ->
    val inset = Dimens.CornerInset.roundToPx()
    val panel = measurable.measure(constraints.offset(-2 * inset, -2 * inset))
    val right = (constraints.maxWidth - inset - panel.width).coerceAtLeast(inset)
    val bottom = (constraints.maxHeight - inset - panel.height).coerceAtLeast(inset)
    val position = state.minimapPosition
    val edge = if (state.minimapCollapsed) state.minimapDockEdge else MinimapDockEdge.NONE
    val x = when {
        edge == MinimapDockEdge.RIGHT -> right
        edge == MinimapDockEdge.LEFT || position == Offset.Unspecified -> inset
        else -> position.x.roundToInt().coerceIn(inset, right)
    }
    val y = when {
        edge == MinimapDockEdge.TOP -> inset
        edge == MinimapDockEdge.BOTTOM || position == Offset.Unspecified -> bottom
        else -> position.y.roundToInt().coerceIn(inset, bottom)
    }
    layout(constraints.maxWidth, constraints.maxHeight) { panel.place(x, y) }
}

@Composable
internal fun MinimapNavigation(
    state: PockRefUiState,
    width: Dp,
    onAction: (PockRefAction) -> Unit,
    onCollapse: () -> Unit,
    collapsedButton: @Composable () -> Unit,
    panel: @Composable () -> Unit,
) {
    val compact = width < compactWidth
    val collapsed = state.minimapCollapsed
    val percent = "${(state.canvasScale * 100).roundToInt()}%"
    Column(Modifier.minimapPlacement(state), horizontalAlignment = Alignment.Start) {
        if (!collapsed) {
            val visible = remember { MutableTransitionState(false).apply { targetState = true } }
            AnimatedVisibility(
                visibleState = visible,
                enter = fadeIn(tween(220)) + scaleIn(tween(220), 0.8f, TransformOrigin(0f, 1f)),
                modifier = Modifier.weight(1f, fill = false).padding(bottom = 6.dp),
            ) { panel() }
        }
        CanvasToolSurface {
            Row(
                Modifier.height(56.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (collapsed) {
                    collapsedButton()
                } else {
                    CanvasToolButton(icon = Icons.Outlined.Map, label = "收起导航", active = true, onClick = onCollapse)
                }
                if (!compact || !collapsed) {
                    CanvasToolDivider()
                    ZoomMenu(percent, state, onAction)
                }
            }
        }
    }
    if (compact && collapsed) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            TemporaryScaleHint(state.canvasScale, percent)
        }
    }
}

@Composable
private fun TemporaryScaleHint(scale: Float, percent: String) {
    var previous by remember { mutableFloatStateOf(scale) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(scale) {
        if (previous == scale) return@LaunchedEffect
        previous = scale
        visible = true
        delay(900)
        visible = false
    }
    AnimatedVisibility(visible, enter = fadeIn(tween(100)), exit = fadeOut(tween(140))) {
        Text(
            percent,
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.96f), MaterialTheme.shapes.medium)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ZoomMenu(percent: String, state: PockRefUiState, onAction: (PockRefAction) -> Unit) {
    var open by remember(state.lockCanvasFrozen) { mutableStateOf(false) }
    fun choose(action: PockRefAction) {
        open = false
        onAction(action)
    }
    Box {
        Row(
            Modifier
                .size(zoomButtonWidth, 48.dp)
                .clickable(enabled = !state.lockCanvasFrozen, onClickLabel = "画布缩放") { open = true },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                percent,
                fontFamily = FontFamily.Monospace,
                fontSize = with(LocalDensity.current) { minOf(14f, 18f / fontScale).sp },
                maxLines = 1,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("适应全部图片") }, onClick = { choose(PockRefAction.FitToScreen) })
            DropdownMenuItem(
                text = { Text("适应选中图片") },
                enabled = state.selectedImageIds.isNotEmpty(),
                onClick = { choose(PockRefAction.FitSelectionToScreen) },
            )
            HorizontalDivider()
            for (value in listOf(50, 100, 200)) {
                DropdownMenuItem(text = { Text("$value%") }, onClick = { choose(PockRefAction.SetCanvasZoom(value / 100f)) })
            }
        }
    }
}
