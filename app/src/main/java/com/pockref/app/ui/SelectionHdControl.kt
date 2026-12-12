package com.pockref.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.BorderStroke
import com.pockref.app.ui.theme.Dimens
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class OriginalResolutionSelectionState {
    OFF,
    MIXED,
    ON,
}

internal fun originalResolutionStateFor(values: List<Boolean>): OriginalResolutionSelectionState = when {
    values.isEmpty() || values.none { it } -> OriginalResolutionSelectionState.OFF
    values.all { it } -> OriginalResolutionSelectionState.ON
    else -> OriginalResolutionSelectionState.MIXED
}

internal fun targetOriginalResolutionEnabled(values: List<Boolean>): Boolean =
    values.isNotEmpty() && !values.all { it }

internal fun shouldShowOriginalResolutionControl(
    rotationActive: Boolean,
    containsAnimatedGif: Boolean,
): Boolean = !rotationActive && !containsAnimatedGif

internal fun originalResolutionControlPosition(
    frame: Rect,
    controlWidthPx: Float = CONTROL_WIDTH_PX,
    controlHeightPx: Float = CONTROL_HEIGHT_PX,
    insetPx: Float = CONTROL_INSET_PX,
): Offset {
    val x = if (frame.width >= controlWidthPx + insetPx * 2f) {
        frame.right - insetPx - controlWidthPx / 2f
    } else {
        frame.center.x
    }
    val y = if (frame.height >= controlHeightPx + insetPx * 2f) {
        frame.bottom - insetPx - controlHeightPx / 2f
    } else {
        frame.center.y
    }
    return Offset(x, y)
}

internal fun projectSelectionFrameToScreen(
    worldFrame: Rect,
    canvasOffset: Offset,
    canvasScale: Float,
    viewportSize: Size,
): Rect {
    val canvasCenter = Offset(
        x = viewportSize.width / 2f + canvasOffset.x,
        y = viewportSize.height / 2f + canvasOffset.y,
    )
    return Rect(
        left = canvasCenter.x + worldFrame.left * canvasScale,
        top = canvasCenter.y + worldFrame.top * canvasScale,
        right = canvasCenter.x + worldFrame.right * canvasScale,
        bottom = canvasCenter.y + worldFrame.bottom * canvasScale,
    )
}

/**
 * Projects the HD control's local position through the same rotation frame
 * used by the selected image renderer. The caller supplies the image center
 * and dimensions in screen pixels so canvas zoom is already represented.
 */
internal fun projectOriginalResolutionControlCenter(
    imageCenter: Offset,
    imageWidthPx: Float,
    imageHeightPx: Float,
    rotationDegrees: Float,
    flipX: Boolean = false,
    flipY: Boolean = false,
    controlWidthPx: Float = CONTROL_WIDTH_PX,
    controlHeightPx: Float = CONTROL_HEIGHT_PX,
    insetPx: Float = CONTROL_INSET_PX,
): Offset {
    val localCenter = originalResolutionControlPosition(
        frame = Rect(0f, 0f, imageWidthPx, imageHeightPx),
        controlWidthPx = controlWidthPx,
        controlHeightPx = controlHeightPx,
        insetPx = insetPx,
    )
    val dx = (localCenter.x - imageWidthPx / 2f) * if (flipX) -1f else 1f
    val dy = (localCenter.y - imageHeightPx / 2f) * if (flipY) -1f else 1f
    val radians = Math.toRadians(rotationDegrees.toDouble())
    val cosRotation = kotlin.math.cos(radians).toFloat()
    val sinRotation = kotlin.math.sin(radians).toFloat()
    return Offset(
        x = imageCenter.x + dx * cosRotation - dy * sinRotation,
        y = imageCenter.y + dx * sinRotation + dy * cosRotation,
    )
}

internal data class OriginalResolutionControlPlacement(
    val center: Offset,
    val rotationDegrees: Float,
    val controlWidthPx: Float,
    val controlHeightPx: Float,
)

@Composable
internal fun SelectionHdControl(
    state: OriginalResolutionSelectionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    rotationDegrees: Float = 0f,
) {
    val selected = state != OriginalResolutionSelectionState.OFF
    val colors = MaterialTheme.colorScheme
    val stateLabel = when (state) {
        OriginalResolutionSelectionState.OFF -> "关闭"
        OriginalResolutionSelectionState.MIXED -> "部分开启"
        OriginalResolutionSelectionState.ON -> "开启"
    }

    GlassSurface(
        onClick = onClick,
        modifier = modifier
            .size(width = 52.dp, height = Dimens.MinTouchTarget)
            .graphicsLayer {
                rotationZ = rotationDegrees
            }
            .semantics {
                contentDescription = "高清显示"
                stateDescription = stateLabel
            },
        shape = CircleShape,
        role = GlassRole.Popup,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
        color = if (selected) colors.primaryContainer else colors.surface,
        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "HD",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            if (state == OriginalResolutionSelectionState.MIXED) {
                Text(
                    text = "-",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

private const val CONTROL_WIDTH_PX = 52f
private const val CONTROL_HEIGHT_PX = 48f
private const val CONTROL_INSET_PX = 8f
