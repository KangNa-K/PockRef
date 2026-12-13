package com.pockref.app.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.pockref.app.ui.theme.Dimens
import androidx.compose.ui.unit.dp
import com.pockref.app.model.PockRefUiState
import com.pockref.app.ui.PockRefAction

/**
 * "通用" tab — device-input behaviors and persistence:
 * -边缘吸附 (edge snap to other images)
 * -旋转角度吸附 (rotation snap to0/90/180/270°)
 * - 自动保存 (interval slider,1 min ~1 h)
 * - 默认保存路径 (可开关,可在文件管理器中选择文件夹)
 * - S Pen按钮 (PRESS_AND_HOLD vs TOGGLE vs DOUBLE_TAP)
 *
 * Uses [LazyColumn] so the long auto-save + S Pen sections
 * compose lazily on phone (portrait, ~700dp tall — the content
 * is ~900dp and used to clip the bottom2 rows under the old
 * [verticalScroll] approach).
 */
@Composable
internal fun SettingsGeneralTab(
 state: PockRefUiState,
 onAction: (PockRefAction) -> Unit,
 onChooseDefaultSaveDirectory: () -> Unit,
) {
    val showUpdates = LocalAppUpdateController.current != null
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("settings_general_list"),
        contentPadding = PaddingValues(Dimens.SettingsContentInset),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SettingsGroup("基础行为") {
                SettingsToggleRow("吸附图像",
                    if (state.edgeSnapEnabled) "拖动时对齐其他图片的边缘或中线" else "已关闭",
                    state.edgeSnapEnabled) { onAction(PockRefAction.SetEdgeSnapEnabled(it)) }
                SettingsToggleRow("吸附旋转",
                    if (state.rotationSnapEnabled) "旋转时吸附到 90° 的整数倍" else "已关闭",
                    state.rotationSnapEnabled) { onAction(PockRefAction.SetRotationSnapEnabled(it)) }
            }
        }
        item {
            SettingsGroup("保存与恢复") {
                SettingsAutoSaveSection(state, onAction)
                SettingsToggleRow(
                    title = "使用默认保存路径",
                    subtitle = when {
                        !state.defaultSavePathEnabled -> "由系统文件管理器决定初始位置"
                        state.defaultSaveDirectoryName != null -> "保存时从 ${state.defaultSaveDirectoryName} 打开"
                        else -> "已开启，尚未选择文件夹"
                    },
                    checked = state.defaultSavePathEnabled,
                    onCheckedChange = { onAction(PockRefAction.SetDefaultSavePathEnabled(it)) },
                )
                Column {
                    Text("默认保存路径", style = MaterialTheme.typography.titleSmall)
                    Text(state.defaultSaveDirectoryName ?: "尚未选择文件夹",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = onChooseDefaultSaveDirectory,
                        shape = MaterialTheme.shapes.small,
                        contentPadding = PaddingValues(8.dp),
                        modifier = Modifier.weight(1f).heightIn(min = Dimens.MinTouchTarget),
                    ) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("选择文件夹")
                    }
                    if (state.defaultSaveDirectoryUri != null) {
                        OutlinedButton(
                            onClick = { onAction(PockRefAction.SetDefaultSaveDirectory(null, null)) },
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(8.dp),
                            modifier = Modifier.heightIn(min = Dimens.MinTouchTarget),
                        ) { Text("清除选择") }
                    }
                }
            }
        }
        item {
            SettingsGroup("设备输入") {
                SettingsToggleRow(
                    title = "S Pen 悬停自动放大",
                    subtitle = "悬停时放大参考图或展开小地图图标",
                    checked = state.spenHoverZoomEnabled,
                    onCheckedChange = { onAction(PockRefAction.SetSpenHoverZoomEnabled(it)) },
                )
                SettingsSpenSection(state, onAction)
            }
        }
        if (showUpdates) item { SettingsGroup("关于") { SettingsUpdateSection() } }
    }
}
