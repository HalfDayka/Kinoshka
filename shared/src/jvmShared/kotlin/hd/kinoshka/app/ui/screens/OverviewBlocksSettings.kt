package hd.kinoshka.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.local.OverviewBlock
import hd.kinoshka.app.data.local.OverviewHeroMode
import kotlin.math.roundToInt

/**
 * Overview page settings: which hero block to pin on top of the anime feed and in
 * which order the remaining blocks are drawn. The hero itself is always first; only
 * calendar / genres / sections can be reordered.
 */
@Composable
fun OverviewBlocksSettings(
    heroMode: OverviewHeroMode,
    order: List<OverviewBlock>,
    onHeroModeSelected: (OverviewHeroMode) -> Unit,
    onMoveBlock: (fromIndex: Int, toIndex: Int) -> Unit
) {
    KinoSettingsSectionHeader("Верхний блок (аниме)")
    KinoSettingsCard {
        OverviewHeroMode.entries.forEachIndexed { index, mode ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onHeroModeSelected(mode) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = heroMode == mode,
                    onClick = { onHeroModeSelected(mode) }
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = mode.title(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = mode.summary(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (index != OverviewHeroMode.entries.lastIndex) KinoSettingsDivider()
        }
    }

    KinoSettingsSectionHeader("Порядок блоков")
    var dragIndex by remember { mutableIntStateOf(-1) }
    var dragDy by remember { mutableFloatStateOf(0f) }
    var rowHeightPx by remember { mutableFloatStateOf(1f) }
    KinoSettingsCard {
        order.forEachIndexed { index, block ->
            val dragging = dragIndex == index
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { if (index == 0) rowHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    .graphicsLayer {
                        translationY = if (dragging) dragDy else 0f
                        scaleX = if (dragging) 1.02f else 1f
                        scaleY = if (dragging) 1.02f else 1f
                    }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .pointerInput(block) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    dragIndex = index
                                    dragDy = 0f
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragDy += amount.y
                                },
                                onDragEnd = {
                                    val from = dragIndex
                                    if (from >= 0) {
                                        val target = (from + (dragDy / rowHeightPx).roundToInt())
                                            .coerceIn(0, order.lastIndex)
                                        if (target != from) onMoveBlock(from, target)
                                    }
                                    dragIndex = -1
                                    dragDy = 0f
                                },
                                onDragCancel = {
                                    dragIndex = -1
                                    dragDy = 0f
                                },
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.DragHandle,
                        contentDescription = "Перетащить",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = block.title(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = block.summary(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (index != order.lastIndex) KinoSettingsDivider()
        }
    }
    Text(
        text = "Верхний блок всегда остаётся первым. Остальные можно перетаскивать за ручку.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp)
    )
}

private fun OverviewHeroMode.title(): String = when (this) {
    OverviewHeroMode.AUTO -> "Авто"
    OverviewHeroMode.NEWS -> "Новости"
    OverviewHeroMode.CONTINUE_WATCHING -> "Продолжить просмотр"
}

private fun OverviewHeroMode.summary(): String = when (this) {
    OverviewHeroMode.AUTO -> "Новости, если они есть; иначе — продолжить просмотр или «Скоро выйдет»"
    OverviewHeroMode.NEWS -> "Всегда показывать блок новостей. Если новостей нет — блок скрыт"
    OverviewHeroMode.CONTINUE_WATCHING -> "Всегда показывать «Продолжить просмотр». Если нечего продолжать — блок скрыт"
}

private fun OverviewBlock.title(): String = when (this) {
    OverviewBlock.CALENDAR -> "Календарь онгоингов"
    OverviewBlock.GENRES -> "Жанры"
    OverviewBlock.SECTIONS -> "Подборки"
}

private fun OverviewBlock.summary(): String = when (this) {
    OverviewBlock.CALENDAR -> "Только на вкладке «Аниме»"
    OverviewBlock.GENRES -> "Быстрый переход в жанры"
    OverviewBlock.SECTIONS -> "Карусели подборок и рекомендаций"
}
