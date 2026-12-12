package com.pockref.app.ui

import androidx.compose.foundation.background
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import com.pockref.app.ui.theme.Dimens
import com.pockref.app.ui.theme.StudioMotion
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val posterizeLevelOptions = listOf(2, 4, 8, 16)

@Composable
internal fun PosterizeLevelButtons(
    selectedLevels: Int?,
    onLevelClick: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    CompactSegmentedControl(
        options = posterizeLevelOptions.map { "${it}级" },
        selectedIndex = posterizeLevelOptions.indexOf(selectedLevels),
        onOptionClick = { index -> onLevelClick(posterizeLevelOptions[index]) },
        modifier = modifier.fillMaxWidth(),
        equalWidth = true,
    )
}

@Composable
internal fun CompactSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onOptionClick: (Int) -> Unit,
    modifier: Modifier = Modifier,
    equalWidth: Boolean = false,
    embedded: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(50)
    val position = animateFloatAsState(
        selectedIndex.coerceAtLeast(0).toFloat(), tween(StudioMotion.Switch), label = "mode-indicator",
    )
    Row(
        modifier = modifier
            .then(if (equalWidth) Modifier.fillMaxWidth() else Modifier.width(IntrinsicSize.Max))
            .clip(shape)
            .then(if (embedded) Modifier.background(colors.background) else Modifier.glassMaterial(shape))
            .selectableGroup()
            .drawBehind {
                if (selectedIndex !in options.indices) return@drawBehind
                val cell = size.width / options.size
                val index = if (layoutDirection == LayoutDirection.Rtl) options.lastIndex - position.value else position.value
                val inset = 4.dp.toPx()
                drawRoundRect(
                    colors.primaryContainer,
                    Offset(index * cell + inset, inset),
                    Size(cell - inset * 2, size.height - inset * 2),
                    CornerRadius(size.height / 2),
                )
            },
    ) {
        options.forEachIndexed { index, label ->
            val selected = selectedIndex == index
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = Dimens.MinTouchTarget)
                    .clip(shape)
                    .selectable(selected, role = Role.RadioButton) { onOptionClick(index) }
                    .padding(horizontal = if (equalWidth) 4.dp else 15.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) {
                        colors.onPrimaryContainer
                    } else {
                        colors.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}
