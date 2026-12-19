package com.pockref.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.pockref.app.ui.theme.Dimens

@Composable
internal fun BoxScope.CanvasActionRail(
    onAction: (PockRefAction) -> Unit,
    onSaveScene: () -> Unit,
    onExportCanvas: () -> Unit,
    onOpenWatermark: () -> Unit,
    settingsOpen: Boolean,
    layersOpen: Boolean,
    showLayerButton: Boolean,
    onOpenLayers: () -> Unit,
    hasMarkup: Boolean,
    statusBarTop: Dp,
) {
    val clearance = Dimens.CornerInset + Dimens.TopToolbarHeight + 8.dp
    val topInset = statusBarTop + clearance + if (hasMarkup) Dimens.BottomPanelChromeSize + 8.dp else 0.dp
    BoxWithConstraints(
        Modifier.fillMaxSize().navigationBarsPadding()
            .padding(end = Dimens.CornerInset),
    ) {
        val spare = (maxHeight - Dimens.BottomPanelChromeSize).coerceAtLeast(0.dp)
        val top = minOf(topInset, spare)
        val bottom = minOf(clearance, spare - top)
        val tools = buildList {
            add(SheetActionSpec(Icons.Outlined.Brush, "标记", false) {
                onAction(PockRefAction.SetMarkupModeActive(true))
            })
            if (showLayerButton) add(SheetActionSpec(Icons.Outlined.Layers, "图层", layersOpen, onClick = onOpenLayers))
            add(SheetActionSpec(CanvasToolIcons.Export, "导出画布", false, onClick = onExportCanvas))
            add(SheetActionSpec(Icons.Outlined.Image, "水印", false, onClick = onOpenWatermark))
            add(SheetActionSpec(Icons.Outlined.Save, "保存画布", false, onClick = onSaveScene))
            add(SheetActionSpec(Icons.Outlined.Settings, "设置", settingsOpen) {
                onAction(PockRefAction.SetSettingsSheetOpen(!settingsOpen))
            })
        }
        val gap = 10.dp
        val fullRailHeight = Dimens.MinTouchTarget * tools.size + 13.dp + 8.dp
        val detached = maxHeight - topInset - clearance >= fullRailHeight
        val arrangeSpace = if (detached) 0.dp else Dimens.BottomPanelChromeSize + gap
        val room = maxHeight - top - bottom - arrangeSpace - 8.dp
        val count = if (detached) tools.size else ((room / Dimens.MinTouchTarget).toInt() - 1).coerceAtLeast(0)
        // Keep both end shadows inside the scroll clip, using the existing clearance.
        val shadowInset = minOf(8.dp, top, bottom)
        Column(
            Modifier.align(Alignment.CenterEnd)
                .padding(top = top - shadowInset, bottom = bottom - shadowInset)
                .verticalScroll(rememberScrollState())
                .padding(vertical = shadowInset),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            CanvasToolSurface {
                Column(Modifier.width(Dimens.BottomPanelChromeSize).padding(4.dp)) {
                    tools.take(count).forEachIndexed { index, tool ->
                        if (detached && index == tools.size - 2) {
                            HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), color = CanvasToolColors.border)
                        }
                        CanvasToolButton(tool.icon, tool.label, tool.onClick, active = tool.active)
                    }
                    if (!detached) MoreActions(tools.drop(count))
                }
            }
            if (!detached) ArrangeButton(onAction)
        }
        if (detached) {
            ArrangeButton(onAction, Modifier.align(Alignment.BottomEnd).padding(bottom = Dimens.CornerInset))
        }
    }
}

@Composable
private fun ArrangeButton(onAction: (PockRefAction) -> Unit, modifier: Modifier = Modifier) {
    CanvasToolSurface(modifier, color = CanvasToolColors.selected) {
        CanvasToolButton(
            CanvasToolIcons.Arrange, "一键排版",
            onClick = { onAction(PockRefAction.ExecuteAutoLayout) },
            modifier = Modifier.padding(4.dp),
            tint = CanvasToolColors.accent,
            showLabelOnLongPress = true,
        )
    }
}
