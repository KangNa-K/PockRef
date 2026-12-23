package com.pockref.app.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pockref.app.model.PockRefUiState
import com.pockref.app.ui.theme.Dimens

private val SelectionToolbarInset = 4.dp
internal val compactSelectionWidth = Dimens.MinTouchTarget * 2 + SelectionToolbarInset * 2
private val modeTitles = listOf("单选", "多选", "框选")
internal val SelectionModeDividerWidth = SelectionToolbarInset * 2 + 1.dp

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
    val rowWidth = inlineWidth - SelectionModeDividerWidth - segment * 3
    val inline = availableWidth >= inlineWidth
    val mode = when {
        state.boxSelectMode -> 2
        state.multiSelectMode -> 1
        else -> 0
    }
    val changeMode: (Int) -> Unit = { next ->
        if (next == 2 || state.boxSelectMode) onAction(PockRefAction.ToggleBoxSelectMode)
        if (next != 2 && (next == 1) != state.multiSelectMode) onAction(PockRefAction.ToggleMultiSelectMode)
    }
    if (availableWidth < segment * 3 + SelectionToolbarInset * 2) {
        CanvasToolSurface(Modifier.testTag("selection-action-toolbar")) {
            val content: @Composable () -> Unit = {
                Box { CompactSelectionMode(mode, changeMode) }
                MoreActions(actions)
            }
            if (availableWidth >= compactSelectionWidth) {
                Row(Modifier.padding(SelectionToolbarInset)) { content() }
            } else {
                Column(Modifier.padding(SelectionToolbarInset)) { content() }
            }
        }
        return
    }
    if (!inline) {
        CanvasToolSurface {
            Box(Modifier.padding(SelectionToolbarInset)) {
                SelectionModes(mode, segment, changeMode)
            }
        }
    }
    CanvasToolSurface(Modifier.testTag("selection-action-toolbar")) {
        Row(Modifier.padding(SelectionToolbarInset), verticalAlignment = Alignment.CenterVertically) {
            if (inline) {
                SelectionModes(mode, segment, changeMode)
                CanvasToolDivider(inset = SelectionToolbarInset)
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
private fun CompactSelectionMode(mode: Int, change: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val accent = CanvasToolColors.accent
    Column(
        Modifier.testTag("selection-mode-toggle")
            .size(Dimens.MinTouchTarget)
            .clip(RoundedCornerShape(Dimens.ChromeCornerRadius - SelectionToolbarInset))
            .background(CanvasToolColors.selected)
            .clickable(role = Role.Button, onClickLabel = "切换选择模式") { open = true },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(modeTitles[mode], color = accent, fontSize = 13.sp, maxLines = 1)
        Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp), tint = accent)
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        modeTitles.forEachIndexed { index, title ->
            DropdownMenuItem(
                text = { Text(title, color = if (index == mode) accent else CanvasToolColors.foreground) },
                trailingIcon = {
                    if (index == mode) Icon(Icons.Rounded.Check, "当前模式", tint = accent)
                },
                onClick = {
                    open = false
                    if (index != mode) change(index)
                },
            )
        }
    }
}

@Composable
private fun SelectionModes(mode: Int, segment: Dp, change: (Int) -> Unit) {
    val offset by animateDpAsState(segment * mode, tween(180), label = "selection mode")
    val shape = RoundedCornerShape(Dimens.ChromeCornerRadius - SelectionToolbarInset)
    val segmentSize = Modifier.size(segment, Dimens.MinTouchTarget)
    Box(
        Modifier.testTag("selection-mode-toggle")
            .clip(shape)
            .background(CanvasToolColors.foreground.copy(alpha = .055f)),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.offset { IntOffset(offset.roundToPx(), 0) }
            .then(segmentSize)
            .background(CanvasToolColors.selected, shape))
        Row {
            modeTitles.forEachIndexed { index, title ->
                Box(segmentSize.selectable(selected = mode == index, role = Role.Tab) {
                    if (index != mode) change(index)
                }, contentAlignment = Alignment.Center) {
                    Text(title, fontSize = 13.sp, maxLines = 1,
                        color = if (mode == index) CanvasToolColors.accent else CanvasToolColors.foreground)
                }
            }
        }
    }
}
