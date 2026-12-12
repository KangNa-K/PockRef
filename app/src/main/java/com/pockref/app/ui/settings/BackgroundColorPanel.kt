package com.pockref.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pockref.app.model.BackgroundPreset
import com.pockref.app.ui.theme.Dimens

@Composable
internal fun BackgroundColorPanel(currentColor: Color, onPreset: (BackgroundPreset) -> Unit) {
    val active = BackgroundPreset.fromColor(currentColor)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Text("背景颜色", style = MaterialTheme.typography.titleSmall)
        Text(stringResource(active.labelRes), style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        maxItemsInEachRow = 4,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        BackgroundPreset.entries.forEach { preset ->
            val selected = preset == active
            val label = stringResource(preset.labelRes)
            val color = if (selected) currentColor else preset.color
            val swatch = if (preset == BackgroundPreset.Custom && !selected) {
                Modifier.background(Brush.sweepGradient(listOf(
                    Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red,
                )), CircleShape)
            } else Modifier.background(color, CircleShape)
            Box(
                Modifier.size(Dimens.MinTouchTarget).clip(CircleShape)
                    .semantics { contentDescription = label }
                    .selectable(selected, role = Role.RadioButton) { onPreset(preset) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(40.dp)
                        .then(if (selected) Modifier.border(2.dp, colors.primary, CircleShape) else Modifier)
                        .padding(4.dp).then(swatch)
                        .border(1.dp, colors.onSurface.copy(alpha = 0.16f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) Icon(Icons.Rounded.Check, null, Modifier.size(20.dp),
                        tint = if (color.luminance() > 0.18f) Color.Black else Color.White)
                }
            }
        }
    }
}
