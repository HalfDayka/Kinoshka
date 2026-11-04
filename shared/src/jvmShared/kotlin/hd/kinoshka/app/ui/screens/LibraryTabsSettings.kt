package hd.kinoshka.app.ui.screens

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Library tabs order/visibility, in the same language as the navigation-pill settings.
 * [order] and [hidden] are LibraryTab.name strings so the app module does not depend on the
 * internal enum.
 */
@Composable
fun LibraryTabsSettings(
    order: List<String>,
    hidden: Set<String>,
    onMove: (fromIndex: Int, toIndex: Int) -> Unit,
    onToggle: (name: String, visible: Boolean) -> Unit,
    onReset: () -> Unit,
) {
    val tabs = order.mapNotNull { name -> LibraryTab.entries.firstOrNull { it.name == name } }
    val visibleCount = tabs.count { it.name !in hidden }
    var dragIndex by remember { mutableIntStateOf(-1) }
    var dragDy by remember { mutableFloatStateOf(0f) }
    var rowHeightPx by remember { mutableFloatStateOf(1f) }

    KinoSettingsSectionHeader("Вкладки библиотеки")
    KinoSettingsCard {
        tabs.forEachIndexed { index, tab ->
            val visible = tab.name !in hidden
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .pointerInput(tab) {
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
                                            .coerceIn(0, tabs.lastIndex)
                                        if (target != from) onMove(from, target)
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
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.DragHandle,
                        contentDescription = "Перетащить",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = tab.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (visible) "Показывается" else "Скрыта",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = visible,
                    onCheckedChange = { onToggle(tab.name, it) },
                    enabled = !(visible && visibleCount <= 1),
                )
            }
            if (index != tabs.lastIndex) KinoSettingsDivider()
        }
        KinoSettingsDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Удерживайте ручку, чтобы переставить. Последнюю видимую вкладку скрыть нельзя",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onReset) {
                Text("Сбросить")
            }
        }
    }
}
