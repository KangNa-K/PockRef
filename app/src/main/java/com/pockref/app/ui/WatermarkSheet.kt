package com.pockref.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.WatermarkMode
import kotlin.math.abs

private val WatermarkRotationPresets = listOf(
    -90f,
    -45f,
    -30f,
    -15f,
    0f,
    15f,
    30f,
    45f,
    90f,
    180f,
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun WatermarkSheet(
    state: PockRefUiState,
    onAction: (PockRefAction) -> Unit,
    onPickImage: () -> Unit,
) {
    if (!state.watermarkSheetOpen) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = { onAction(PockRefAction.CloseWatermarkSheet) },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Image, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("快速水印", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { onAction(PockRefAction.CloseWatermarkSheet) }) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭")
                }
            }

            Button(onClick = onPickImage, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Image, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(if (state.watermark == null) "选择水印图片" else "更换水印图片")
            }

            val watermark = state.watermark
            if (watermark == null) {
                Text(
                    "选择一张 PNG、JPG 或 WebP 图片后，水印会覆盖在画布上，并随场景一起保存。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(watermark.name, maxLines = 1)
                        Text(
                            if (watermark.enabled) "正在显示" else "已隐藏",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = watermark.enabled,
                        onCheckedChange = { onAction(PockRefAction.ToggleWatermark) },
                    )
                }

                Text("样式", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModeChip("平铺", WatermarkMode.TILED, watermark.mode, onAction)
                    ModeChip("居中", WatermarkMode.CENTER, watermark.mode, onAction)
                    ModeChip("全屏", WatermarkMode.FULL_SCREEN, watermark.mode, onAction)
                }

                WatermarkSlider(
                    label = "透明度",
                    value = watermark.opacity,
                    valueRange = 0.03f..1f,
                    valueText = "${(watermark.opacity * 100).toInt()}%",
                    onValueChange = {
                        onAction(PockRefAction.BeginWatermarkAdjustment)
                        onAction(PockRefAction.SetWatermarkOpacity(it))
                    },
                    onValueChangeFinished = { onAction(PockRefAction.EndWatermarkAdjustment) },
                )
                if (watermark.mode != WatermarkMode.FULL_SCREEN) {
                    WatermarkSlider(
                        label = "大小",
                        value = watermark.scale,
                        valueRange = 0.05f..1.5f,
                        valueText = "${(watermark.scale * 100).toInt()}%",
                        onValueChange = {
                            onAction(PockRefAction.BeginWatermarkAdjustment)
                            onAction(PockRefAction.SetWatermarkScale(it))
                        },
                        onValueChangeFinished = { onAction(PockRefAction.EndWatermarkAdjustment) },
                    )
                }
                WatermarkRotationControl(
                    value = watermark.rotationDegrees,
                    onValueChange = {
                        onAction(PockRefAction.BeginWatermarkAdjustment)
                        onAction(PockRefAction.SetWatermarkRotation(it))
                    },
                    onValueChangeFinished = { onAction(PockRefAction.EndWatermarkAdjustment) },
                    onReset = { onAction(PockRefAction.SetWatermarkRotation(0f)) },
                    onPresetSelected = { onAction(PockRefAction.SetWatermarkRotation(it)) },
                )
                if (watermark.mode == WatermarkMode.TILED) {
                    WatermarkSlider(
                        label = "横向间距",
                        value = watermark.spacingX,
                        valueRange = 0f..240f,
                        valueText = watermark.spacingX.toInt().toString(),
                        onValueChange = {
                            onAction(PockRefAction.BeginWatermarkAdjustment)
                            onAction(PockRefAction.SetWatermarkSpacing(it, watermark.spacingY))
                        },
                        onValueChangeFinished = { onAction(PockRefAction.EndWatermarkAdjustment) },
                    )
                    WatermarkSlider(
                        label = "纵向间距",
                        value = watermark.spacingY,
                        valueRange = 0f..240f,
                        valueText = watermark.spacingY.toInt().toString(),
                        onValueChange = {
                            onAction(PockRefAction.BeginWatermarkAdjustment)
                            onAction(PockRefAction.SetWatermarkSpacing(watermark.spacingX, it))
                        },
                        onValueChangeFinished = { onAction(PockRefAction.EndWatermarkAdjustment) },
                    )
                }

                TextButton(
                    onClick = { onAction(PockRefAction.ClearWatermark) },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Icon(Icons.Outlined.Delete, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("移除水印")
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun WatermarkRotationControl(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    onReset: () -> Unit,
    onPresetSelected: (Float) -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("旋转", modifier = Modifier.weight(1f))
            Text(
                "${value.toInt()}°",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (abs(value) > 0.01f) {
                TextButton(onClick = onReset) {
                    Text("归零")
                }
            }
        }
        Slider(
            value = value.coerceIn(-180f, 180f),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = -180f..180f,
        )
        Text(
            "常用角度",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        WatermarkRotationPresets.chunked(5).forEach { rowAngles ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowAngles.forEach { angle ->
                    FilterChip(
                        selected = abs(value - angle) < 0.01f,
                        onClick = { onPresetSelected(angle) },
                        label = { Text("${angle.toInt()}°") },
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeChip(
    label: String,
    mode: WatermarkMode,
    selected: WatermarkMode,
    onAction: (PockRefAction) -> Unit,
) {
    FilterChip(
        selected = mode == selected,
        onClick = { onAction(PockRefAction.SetWatermarkMode(mode)) },
        label = { Text(label) },
    )
}

@Composable
private fun WatermarkSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(valueText, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
        )
    }
}
