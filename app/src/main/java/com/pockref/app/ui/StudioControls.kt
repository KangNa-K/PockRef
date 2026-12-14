package com.pockref.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.pockref.app.ui.theme.Dimens
import com.pockref.app.ui.theme.StudioMotion

@Composable
internal fun Modifier.studioAction(
    enabled: Boolean = true,
    active: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val overlay = animateFloatAsState(
        when {
            !enabled -> 0f
            pressed -> 0.16f
            active -> 0.12f
            hovered -> 0.07f
            else -> 0f
        },
        tween(StudioMotion.Press), label = "tool-press",
    )
    val accent = MaterialTheme.colorScheme.primary
    return hoverable(interaction, enabled)
        .drawBehind {
            val inset = 3.dp.toPx()
            if (overlay.value > 0f) drawRoundRect(
                accent.copy(alpha = overlay.value), Offset(inset, inset),
                Size(size.width - 2 * inset, size.height - 2 * inset),
                CornerRadius(Dimens.ButtonCornerRadius.toPx()),
            )
        }
        .combinedClickable(
            interactionSource = interaction, indication = null, enabled = enabled,
            role = Role.Button, onLongClick = onLongClick, onClick = onClick,
        )
}
