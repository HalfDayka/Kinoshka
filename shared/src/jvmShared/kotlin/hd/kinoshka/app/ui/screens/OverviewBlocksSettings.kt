package hd.kinoshka.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.local.OverviewBlock
import hd.kinoshka.app.data.local.OverviewHeroMode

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
    KinoSettingsCard {
        order.forEachIndexed { index, block ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.width(32.dp)
                ) {
                    IconButton(
                        onClick = { onMoveBlock(index, index - 1) },
                        enabled = index > 0,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowUp,
                            contentDescription = "Выше",
                            tint = if (index > 0) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = { onMoveBlock(index, index + 1) },
                        enabled = index < order.lastIndex,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowDown,
                            contentDescription = "Ниже",
                            tint = if (index < order.lastIndex) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
            if (index != order.lastIndex) KinoSettingsDivider()
        }
    }
    Text(
        text = "Верхний блок всегда остаётся первым. Остальные блоки идут в выбранном порядке.",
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
