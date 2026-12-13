package com.pockref.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.pockref.app.ui.theme.Dimens

@Composable
internal fun BoardLibraryHeader(
    brandFont: FontFamily,
    onBrandClick: () -> Unit,
    onOpen: () -> Unit,
    onNew: () -> Unit,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val iconSize = with(LocalDensity.current) { 40.dp.roundToPx() }
    val icon = remember(context, iconSize) {
        context.packageManager.getApplicationIcon(context.packageName)
            .toBitmap(iconSize, iconSize).asImageBitmap()
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 510.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val brand: @Composable () -> Unit = {
            Row(
                Modifier.heightIn(min = Dimens.MinTouchTarget)
                    .clip(MaterialTheme.shapes.small).clickable(onClick = onBrandClick),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Image(icon, contentDescription = null, Modifier.size(40.dp))
                Text("PockRef", fontFamily = brandFont, fontSize = 28.sp, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground)
            }
        }
        val actions: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val target = Modifier.heightIn(min = Dimens.MinTouchTarget)
                    .then(if (stacked) Modifier.weight(1f) else Modifier)
                val padding = PaddingValues(horizontal = if (stacked) 8.dp else 18.dp, vertical = 10.dp)
                OutlinedButton(
                    onClick = onOpen, enabled = enabled, modifier = target.testTag("open-board"),
                    shape = MaterialTheme.shapes.small, contentPadding = padding,
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.primary,
                    ),
                    border = BorderStroke(
                        1.dp,
                        if (enabled) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                        else MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                    Icon(Icons.Outlined.FolderOpen, null, Modifier.size(Dimens.ToolbarIcon))
                    Spacer(Modifier.width(8.dp))
                    Text("打开画板")
                }
                Button(
                    onClick = onNew, enabled = enabled, modifier = target.testTag("new-board"),
                    shape = MaterialTheme.shapes.small, contentPadding = padding,
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(Dimens.ToolbarIcon))
                    Spacer(Modifier.width(8.dp))
                    Text("新建画板")
                }
            }
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                brand()
                actions()
            }
        } else {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                brand()
                actions()
            }
        }
    }
}

@Composable
internal fun EmptyBoardLibrary(onNew: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(148.dp, 112.dp)) {
            val radius = CornerRadius(11.dp.toPx())
            val card = Size(93.dp.toPx(), 69.dp.toPx())
            rotate(-16f) {
                drawRoundRect(colors.primary.copy(alpha = 0.18f), Offset(13.dp.toPx(), 16.dp.toPx()), card, radius)
            }
            rotate(11f) {
                val origin = Offset(40.dp.toPx(), 14.dp.toPx())
                drawRoundRect(colors.surface, origin, card, radius)
                drawRoundRect(colors.outlineVariant, origin, card, radius, style = Stroke(1.dp.toPx()))
            }
            val front = Offset(26.dp.toPx(), 30.dp.toPx())
            drawRoundRect(colors.surface, front, card, radius)
            drawRoundRect(colors.primary.copy(alpha = 0.5f), front, card, radius, style = Stroke(1.5.dp.toPx()))
            drawCircle(colors.primary.copy(alpha = 0.6f), 6.dp.toPx(), Offset(55.dp.toPx(), 51.dp.toPx()))
            val ridges = Path().apply {
                moveTo(36.dp.toPx(), 87.dp.toPx())
                lineTo(59.dp.toPx(), 65.dp.toPx())
                lineTo(70.dp.toPx(), 75.dp.toPx())
                lineTo(88.dp.toPx(), 54.dp.toPx())
                lineTo(109.dp.toPx(), 87.dp.toPx())
                close()
            }
            drawPath(ridges, colors.primary.copy(alpha = 0.32f))
        }
        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onNew, shape = RoundedCornerShape(Dimens.ButtonCornerRadius)) {
            Text("创建你的第一个画板", style = MaterialTheme.typography.titleMedium)
        }
    }
}
