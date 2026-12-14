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
    onGallery: () -> Unit,
    galleryOpen: Boolean,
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
        Modifier.align(Alignment.CenterEnd).navigationBarsPadding()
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
            add(SheetActionSpec(Icons.Outlined.PhotoLibrary, "图片库", galleryOpen, onClick = onGallery))
            add(SheetActionSpec(Icons.Outlined.Save, "保存画布", false, onClick = onSaveScene))
            add(SheetActionSpec(Icons.Outlined.Settings, "设置", settingsOpen) {
                onAction(PockRefAction.SetSettingsSheetOpen(!settingsOpen))
            })
        }
        val gap = 10.dp
        val room = maxHeight - top - bottom - Dimens.BottomPanelChromeSize - gap - 8.dp
        val fits = room >= Dimens.MinTouchTarget * tools.size + 13.dp
        val count = if (fits) tools.size else ((room / Dimens.MinTouchTarget).toInt() - 1).coerceAtLeast(0)
        // Keep both end shadows inside the scroll clip, using the existing clearance.
        val shadowInset = minOf(8.dp, top, bottom)
        Column(
            Modifier
                .padding(top = top - shadowInset, bottom = bottom - shadowInset)
                .verticalScroll(rememberScrollState())
                .padding(vertical = shadowInset),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            CanvasToolSurface {
                Column(Modifier.width(Dimens.BottomPanelChromeSize).padding(4.dp)) {
                    tools.take(count).forEachIndexed { index, tool ->
                        if (fits && index == tools.size - 2) {
                            HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), color = CanvasToolColors.border)
                        }
                        CanvasToolButton(tool.icon, tool.label, tool.onClick, active = tool.active)
                    }
                    if (!fits) MoreActions(tools.drop(count))
                }
            }
            CanvasToolSurface(color = CanvasToolColors.selected) {
                CanvasToolButton(
                    CanvasToolIcons.Arrange, "一键排版",
                    onClick = { onAction(PockRefAction.ExecuteAutoLayout) },
                    modifier = Modifier.padding(4.dp), tint = CanvasToolColors.accent,
                )
            }
        }
    }
}
