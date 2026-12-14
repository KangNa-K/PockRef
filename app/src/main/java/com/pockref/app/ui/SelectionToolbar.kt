package com.pockref.app.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pockref.app.model.PockRefUiState
import com.pockref.app.ui.theme.Dimens

internal data class SheetActionSpec(
    val icon: ImageVector,
    val label: String,
    val active: Boolean,
    val tint: Color? = null,
    val onLongClick: (() -> Unit)? = null,
    val onClick: () -> Unit,
)

@Composable
internal fun SelectionToolbar(
    state: PockRefUiState,
    onAction: (PockRefAction) -> Unit,
    groups: List<List<SheetActionSpec>>,
    availableWidth: Dp,
    segment: Dp,
    inlineWidth: Dp,
) {
    val actions = groups.flatten()
    val rowWidth = inlineWidth - 13.dp - segment * 3
    val inline = availableWidth >= inlineWidth
    val mode = when {
        state.boxSelectMode -> 2
        state.multiSelectMode -> 1
        else -> 0
    }
    val toggle: @Composable () -> Unit = {
        SelectionModes(mode, segment) { next ->
            if (next == 2 || state.boxSelectMode) onAction(PockRefAction.ToggleBoxSelectMode)
            if (next != 2 && (next == 1) != state.multiSelectMode) onAction(PockRefAction.ToggleMultiSelectMode)
        }
    }
    if (!inline) {
        CanvasToolSurface {
            Box(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp)) { toggle() }
        }
    }
    CanvasToolSurface(Modifier.testTag("selection-action-toolbar")) {
        Row(Modifier.height(56.dp).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (inline) {
                toggle()
                CanvasToolDivider()
            }
            if (rowWidth <= availableWidth) {
                // Keep the previous commands only for the outgoing animation.
                val layout = groups.map { group -> group.map { it.icon } }
                Crossfade(layout, animationSpec = tween(150), label = "selection actions") { target ->
                    val previous = remember(target) { groups }
                    val shown = if (target == layout) groups else previous
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        shown.forEachIndexed { index, group ->
                            if (index > 0) CanvasToolDivider()
                            group.forEach { Command(it, enabled = target == layout) }
                        }
                    }
                }
            } else {
                val count = ((availableWidth - 8.dp) / Dimens.MinTouchTarget).toInt().coerceAtLeast(1)
                val priority = listOf(CanvasToolIcons.Flip, Icons.Rounded.Crop, CanvasToolIcons.Rotate, Icons.Rounded.Contrast, CanvasToolIcons.Export)
                val visible = actions.sortedBy { if (it.icon in priority) 0 else 1 }.take(count - 1)
                visible.forEach { Command(it) }
                MoreActions(actions - visible.toSet())
            }
        }
    }
}

@Composable
private fun Command(spec: SheetActionSpec, enabled: Boolean = true) {
    CanvasToolButton(spec.icon, spec.label, spec.onClick, active = spec.active, enabled = enabled,
        onLongClick = spec.onLongClick, tint = spec.tint ?: Color.Unspecified)
}

@Composable
internal fun MoreActions(commands: List<SheetActionSpec>) {
    var open by remember { mutableStateOf(false) }
    Box {
        CanvasToolButton(Icons.Rounded.MoreHoriz, "更多操作", { open = true }, active = open || commands.any { it.active })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            commands.forEach { spec ->
                val color = spec.tint ?: if (spec.active) CanvasToolColors.accent else CanvasToolColors.foreground
                DropdownMenuItem(
                    text = { Text(spec.label, color = color) },
                    leadingIcon = { Icon(spec.icon, null, tint = color) },
                    onClick = {
                        open = false
                        spec.onClick()
                    },
                )
            }
        }
    }
}

@Composable
private fun SelectionModes(mode: Int, segment: Dp, change: (Int) -> Unit) {
    val offset by animateDpAsState(segment * mode, tween(180), label = "selection mode")
    val shape = RoundedCornerShape(Dimens.ButtonCornerRadius)
    Box(Modifier.testTag("selection-mode-toggle"), contentAlignment = Alignment.CenterStart) {
        Box(Modifier.size(segment * 3, 40.dp).background(CanvasToolColors.foreground.copy(alpha = .055f), shape))
        Box(Modifier.offset(x = offset).size(segment, 40.dp).background(CanvasToolColors.selected, shape))
        Row {
            listOf("单选", "多选", "框选").forEachIndexed { index, title ->
                Box(Modifier.size(segment, 48.dp).selectable(selected = mode == index, role = Role.Tab) {
                    if (index != mode) change(index)
                }, contentAlignment = Alignment.Center) {
                    Text(title, fontSize = 13.sp, maxLines = 1,
                        color = if (mode == index) CanvasToolColors.accent else CanvasToolColors.foreground)
                }
            }
        }
    }
}
