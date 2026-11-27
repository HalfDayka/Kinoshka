package app.marlboroadvance.mpvex.ui.player.controls.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.marlboroadvance.mpvex.domain.anime4k.Anime4KManager
import app.marlboroadvance.mpvex.domain.anime4k.applyShaderChainRuntime
import app.marlboroadvance.mpvex.preferences.DecoderPreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.ui.player.PlayerViewModel
import app.marlboroadvance.mpvex.ui.theme.controlColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
fun AnimeShaderControl(
    hideBackground: Boolean,
    viewModel: PlayerViewModel
) {
    val decoderPreferences = koinInject<DecoderPreferences>()
    val anime4kManager = koinInject<Anime4KManager>()
    val scope = rememberCoroutineScope()

    val anime4kMode by decoderPreferences.anime4kMode.collectAsState()
    val anime4kQuality by decoderPreferences.anime4kQuality.collectAsState()

    var showDialog by remember { mutableStateOf(false) }

    val isOff = anime4kMode == "OFF"

    LaunchedEffect(showDialog) {
        viewModel.setAnimeModalOpen(showDialog)
    }

    Surface(
        shape = CircleShape,
        color = if (hideBackground) Color.Transparent else if (!isOff) MaterialTheme.colorScheme.primary.copy(alpha = 0.8f) else MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        contentColor = if (!isOff) MaterialTheme.colorScheme.onPrimary else (if (hideBackground) controlColor else MaterialTheme.colorScheme.onSurface),
        border = null,
        modifier = Modifier
            .size(45.dp)
            // clip ДО clickable: иначе ripple рисуется прямоугольником поверх круга.
            .clip(CircleShape)
            .clickable { showDialog = true }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = "4K",
                fontWeight = FontWeight.ExtraBold,
                fontSize = 15.sp,
                maxLines = 1
            )
        }
    }

    if (showDialog) {
        Dialog(
            onDismissRequest = { showDialog = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = true
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { showDialog = false },
                contentAlignment = Alignment.CenterEnd
            ) {
                Surface(
                    shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(340.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        // Header: Anime4K + hourglass | Filters button
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Anime4K",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Icon(
                                    imageVector = Icons.Default.HourglassEmpty,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            TextButton(
                                onClick = {
                                    showDialog = false
                                    viewModel.setAnimeModalOpen(false)
                                    viewModel.sheetShown.value =
                                        app.marlboroadvance.mpvex.ui.player.Sheets.None
                                    viewModel.panelShown.value =
                                        app.marlboroadvance.mpvex.ui.player.Panels.VideoFilters
                                    viewModel.hideControls()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Tune,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        "Фильтры",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        Text(
                            "Активируется после запуска видео",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))

                        // --- Тип улучшения ---
                        val modes = remember {
                            listOf(
                                ShaderModeInfo("OFF", "Выкл", "Оригинальное изображение без обработки", Icons.Default.Block),
                                ShaderModeInfo("A", "Чёткость", "Универсальное улучшение для большинства аниме", Icons.Default.CenterFocusStrong),
                                ShaderModeInfo("B", "Баланс", "Мягкое восстановление, баланс деталей и шума", Icons.Default.ThumbUp, LightLoadTint),
                                ShaderModeInfo("C", "Очистка", "Сглаживает шум и мыло, может быть полезно для 480p и 720p", Icons.Default.CleaningServices),
                                ShaderModeInfo("A_PLUS", "Чёткость+", "Усиленная чёткость и восстановление деталей", Icons.Default.Whatshot, HeavyLoadTint),
                                ShaderModeInfo("B_PLUS", "Баланс+", "Глубокое восстановление мягких линий", Icons.Default.Whatshot, HeavyLoadTint),
                                ShaderModeInfo("C_PLUS", "Восстановление", "Максимальное восстановление контуров", Icons.Default.Whatshot, HeavyLoadTint),
                            )
                        }
                        val selectedModeInfo = modes.firstOrNull { it.id == anime4kMode } ?: modes[0]

                        Text(
                            "Тип улучшения",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            selectedModeInfo.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            modes.forEach { mode ->
                                val isSelected = anime4kMode == mode.id
                                FilterChip(
                                    selected = isSelected,
                                    onClick = {
                                        decoderPreferences.anime4kMode.set(mode.id)
                                        applyShaders(mode.id, anime4kQuality, anime4kManager, decoderPreferences, scope)
                                    },
                                    label = {
                                        Text(
                                            mode.title,
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    },
                                    leadingIcon = mode.icon?.let { image ->
                                        {
                                            Icon(
                                                imageVector = image,
                                                contentDescription = null,
                                                tint = mode.iconTint ?: LocalContentColor.current,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // --- Режим обработки ---
                        val qualities = remember {
                            listOf(
                                ShaderQualityInfo("FAST", "Легко", "Минимальная нагрузка на устройство", Icons.Default.ThumbUp, LightLoadTint),
                                ShaderQualityInfo("BALANCED", "Оптимально", "Лучшее качество при умеренной нагрузке", Icons.Default.Speed),
                                ShaderQualityInfo("HIGH", "Максимум", "Максимальное качество, высокая нагрузка", Icons.Default.Whatshot, HeavyLoadTint),
                            )
                        }
                        val selectedQualityInfo =
                            qualities.firstOrNull { it.id == anime4kQuality } ?: qualities[1]

                        Text(
                            "Режим обработки",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            selectedQualityInfo.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            qualities.forEach { q ->
                                val isSelected = anime4kQuality == q.id
                                FilterChip(
                                    selected = isSelected,
                                    onClick = {
                                        decoderPreferences.anime4kQuality.set(q.id)
                                        applyShaders(anime4kMode, q.id, anime4kManager, decoderPreferences, scope)
                                    },
                                    label = {
                                        Text(
                                            q.title,
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    },
                                    leadingIcon = q.icon?.let { image ->
                                        {
                                            Icon(
                                                imageVector = image,
                                                contentDescription = null,
                                                tint = q.iconTint ?: LocalContentColor.current,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                    }
                }
            }
        }
    }
}

private val LightLoadTint = Color(0xFF4CAF50)
private val HeavyLoadTint = Color(0xFFE53935)

private data class ShaderModeInfo(
    val id: String,
    val title: String,
    val description: String,
    val icon: ImageVector? = null,
    val iconTint: Color? = null,
)

private data class ShaderQualityInfo(
    val id: String,
    val title: String,
    val description: String,
    val icon: ImageVector? = null,
    val iconTint: Color? = null,
)

private fun applyShaders(
    modeStr: String,
    qualityStr: String,
    manager: Anime4KManager,
    decoderPreferences: DecoderPreferences,
    scope: kotlinx.coroutines.CoroutineScope
) {
    decoderPreferences.enableAnime4K.set(modeStr != "OFF")
    scope.launch(Dispatchers.IO) {
        val mode = try { Anime4KManager.Mode.valueOf(modeStr) } catch(e: Exception) { Anime4KManager.Mode.OFF }
        val quality = try { Anime4KManager.Quality.valueOf(qualityStr) } catch(e: Exception) { Anime4KManager.Quality.BALANCED }
        manager.applyShaderChainRuntime(mode, quality)
    }
}
