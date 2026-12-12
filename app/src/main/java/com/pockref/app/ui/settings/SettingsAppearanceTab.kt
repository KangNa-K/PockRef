package com.pockref.app.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pockref.app.data.ThemeMode
import com.pockref.app.model.CanvasStyle
import com.pockref.app.model.PockRefUiState
import com.pockref.app.ui.CompactSegmentedControl
import com.pockref.app.ui.PockRefAction
import com.pockref.app.ui.theme.Dimens

@Composable
internal fun SettingsAppearanceTab(state: PockRefUiState, onAction: (PockRefAction) -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(Dimens.SettingsContentInset),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SettingsGroup("界面") {
                val themes = listOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK)
                AppearanceOptions("主题", listOf("系统", "浅色", "深色"), themes.indexOf(state.themeMode),
                    "theme-mode-toggle") { onAction(PockRefAction.SetThemeMode(themes[it])) }
                SettingsToggleRow(
                    title = "毛玻璃效果",
                    subtitle = if (Build.VERSION.SDK_INT >= 31) {
                        "模糊工具栏和面板后方的画布"
                    } else {
                        "当前系统使用不透明背景"
                    },
                    checked = state.frostedGlassEnabled,
                    onCheckedChange = { onAction(PockRefAction.SetFrostedGlassEnabled(it)) },
                )
            }
        }
        item {
            SettingsGroup("画布") {
                val styles = listOf(CanvasStyle.SOLID, CanvasStyle.GRID)
                AppearanceOptions("样式", listOf("纯色", "网格"), styles.indexOf(state.canvasStyle),
                    "canvas-style-toggle") { onAction(PockRefAction.SetCanvasStyle(styles[it])) }
                BackgroundColorPanel(state.backgroundColor) { onAction(PockRefAction.SetBackgroundPreset(it)) }
                if (state.showBackgroundPicker) {
                    CustomColorWheel(
                        currentColor = state.backgroundColor,
                        onConfirm = { onAction(PockRefAction.SetBackgroundColor(it)) },
                        onCancel = { onAction(PockRefAction.ShowBackgroundPicker(false)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AppearanceOptions(
    title: String,
    labels: List<String>,
    selected: Int,
    tag: String,
    onSelect: (Int) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val optionWidth = 62.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        if (maxWidth < optionWidth * (labels.size + 1)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                CompactSegmentedControl(labels, selected, onSelect, Modifier.testTag(tag),
                    equalWidth = true, embedded = true)
            }
        } else {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                CompactSegmentedControl(labels, selected, onSelect, Modifier.width(optionWidth * labels.size)
                    .testTag(tag), equalWidth = true, embedded = true)
            }
        }
    }
}
