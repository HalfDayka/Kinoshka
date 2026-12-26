package hd.kinoshka.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.local.AnimeRatingPoint
import hd.kinoshka.app.data.local.PlaybackUsageStats
import hd.kinoshka.app.data.local.UserStateStoreBase
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.diagnostics.DebugState
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptOutcome
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import hd.kinoshka.app.data.model.ANIME_PICKER_SOURCES
import hd.kinoshka.app.data.model.AnimeEpisode
import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import hd.kinoshka.app.data.model.displaySourceName
import hd.kinoshka.app.data.model.qualityBadgeLabel
import hd.kinoshka.app.data.model.qualityRank
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.CustomSource
import hd.kinoshka.app.data.source.EpisodeRating
import hd.kinoshka.app.data.source.EpisodeRatingsRepository
import hd.kinoshka.app.data.source.SourceCategory
import hd.kinoshka.app.data.source.SourceCircuitBreaker
import hd.kinoshka.app.data.source.SourceErrorCode
import hd.kinoshka.app.data.source.SourceFailure
import hd.kinoshka.app.data.source.SourceStage
import hd.kinoshka.app.data.source.SourceStageResult
import hd.kinoshka.app.ui.screens.SourceBrandIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Выбор серии/озвучки/источника для аниме на ПК — общая страница с мобильной логикой.
 *
 * Поток «сначала серии»: пользователь выбирает серию, затем озвучку и источник.
 * Все источники (встроенные + свои) грузятся прогрессивно и параллельно: каждый
 * отвечает сам за себя, поэтому страница не висит на самом медленном провайдере.
 * Выключенные в настройках источники не запрашиваются, скрытые — не показываются.
 */

private enum class AnimePickerFilter {
    VOICE,
    SUBTITLES
}

/** Сортировка озвучек/источников в аниме-пикере. */
private enum class AnimePickerSortMode(val label: String) {
    DEFAULT("По умолчанию"),
    QUALITY("По качеству"),
    EPISODES("Больше серий")
}

/** Состояние загрузки одного источника. */
private sealed interface AnimeSourceLoadState {
    data object Loading : AnimeSourceLoadState
    data class Ready(val translations: List<FlatTranslation>) : AnimeSourceLoadState

    /** Источник ответил, но тайтла/серий у него нет — это не ошибка. */
    data object Empty : AnimeSourceLoadState
    data class Failed(val message: String) : AnimeSourceLoadState
}

/** Один слот источника: встроенный (enum) либо пользовательский (custom id). */
private data class AnimePickerSource(
    val key: String,
    val label: String,
    val iconId: String,
    val builtIn: AnimeSourceType? = null,
    val custom: CustomSource? = null
)

/** Настройки источников, прочитанные с диска одним заходом. */
private data class AnimePickerSettings(
    val disabled: Set<String> = emptySet(),
    val hidden: Set<String> = emptySet(),
    val customs: List<CustomSource> = emptyList()
)

/** Hard cap for one source's prefetch: the cascade must stay bounded overall. */
// Anixart releases can expose 30+ dubbers; 25s cut Frieren off before its rows arrived.
private const val ANIME_SOURCE_TIMEOUT_MS = 45_000L

/** Потолок «закодированных» номеров сезонов: season * 100000 + episode. */
private const val ANIME_ENCODED_EPISODE_START = 100_000

/** Семейства имён озвучек: одна команда под разными подписями в каталогах источников. */
private val ANIME_DUB_FAMILIES: List<Pair<Regex, String>> = listOf(
    Regex("anilibri|aniliber") to "anilibria",
    Regex("jamclub|^jam$") to "jamclub",
    Regex("anistar") to "anistar",
    Regex("anidub") to "anidub",
    Regex("anileague") to "anileague"
)

/** Ключ команды озвучки: нормализуем регистр/пунктуацию и сводим варианты семейства. */
private fun animeDubTitleKey(title: String): String {
    val normalized = title.trim().lowercase().replace('ё', 'е').filter { it.isLetterOrDigit() }
    for ((pattern, familyKey) in ANIME_DUB_FAMILIES) {
        if (pattern.containsMatchIn(normalized)) return familyKey
    }
    return normalized
}

/** True, если заголовок серии синтетический («Серия N»), а не настоящее название. */
private fun animeIsSyntheticEpisodeTitle(title: String?, episodeNumber: Int): Boolean {
    val t = title?.trim().orEmpty()
    if (t.isBlank() || t.equals("null", ignoreCase = true)) return true
    val compact = t.lowercase().replace(Regex("""\s+"""), " ").trim()
    val n = episodeNumber % ANIME_ENCODED_EPISODE_START
    if (compact == "серия $n" || compact == "эпизод $n" || compact == "episode $n") return true
    if (Regex("""^(серия|эпизод|episode|special|спешл)\s*\d+(\s*(из|of)\s*\d+)?$""").matches(compact)) return true
    return Regex("""^s\d+e\d+$""").matches(compact)
}

private fun animeHasRealTitle(episode: AnimeEpisode): Boolean =
    !animeIsSyntheticEpisodeTitle(episode.title, episode.number)

private fun FlatTranslation.isSubtitle(): Boolean =
    type == "sub" || type == "subtitles"

/**
 * Лучшее качество озвучки: у выбранной серии, иначе максимум по всем сериям строки.
 * Бейдж рисуется по самому высокому рангу, а не по первому непустому hint'у.
 */
private fun FlatTranslation.animeQualityForEpisode(episode: AnimeEpisode?): String? =
    episode?.let { selected -> episodes.firstOrNull { it.number == selected.number }?.maxQuality }
        ?: episodes.maxByOrNull { qualityRank(it.maxQuality) }?.maxQuality

/** Recency-then-frequency rank of a source in the global usage memory. */
private fun animeSourceUsageRank(
    usage: PlaybackUsageStats,
    source: AnimeSourceType
): Pair<Long, Int> {
    val entry = usage.sources[source.name]
    return (entry?.lastUsedAt ?: 0L) to (entry?.count ?: 0)
}

/** Recency-then-frequency rank of a dub team: per-title memory first, global as fallback. */
private fun animeDubUsageRank(
    usage: PlaybackUsageStats,
    mediaKey: String?,
    title: String
): Pair<Long, Int> {
    val key = title.trim().lowercase()
    val entry = mediaKey?.let { mk -> usage.titleDubs["$mk|$key"] } ?: usage.dubs[key]
    return (entry?.lastUsedAt ?: 0L) to (entry?.count ?: 0)
}

/** Порядок источников как в мобильном пикере; свои — после встроенных. */
private fun animeSourceOrder(source: AnimeSourceType): Int {
    val index = ANIME_PICKER_SOURCES.indexOf(source)
    return if (index >= 0) index else ANIME_PICKER_SOURCES.size + source.ordinal
}

private fun animeTranslationKey(translation: FlatTranslation): String =
    "${translation.source.name}:${translation.translationId}:${translation.sourceLabel.orEmpty()}"

/** Видимая рамка фокуса для скруглённых кликабельных карточек (клавиатура/ТВ). */
@Composable
private fun Modifier.animePickerFocusBorder(
    interaction: MutableInteractionSource,
    shape: RoundedCornerShape
): Modifier {
    val focused by interaction.collectIsFocusedAsState()
    return border(
        width = 1.5.dp,
        color = if (focused) MaterialTheme.colorScheme.primary else Color.Transparent,
        shape = shape
    )
}

/** Компактная кнопка сортировки. */
@Composable
private fun AnimeSortButton(
    current: AnimePickerSortMode,
    onSelect: (AnimePickerSortMode) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = 8.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Sort,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(current.label, style = MaterialTheme.typography.labelLarge)
            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            AnimePickerSortMode.entries.forEach { mode ->
                DropdownMenuItem(
                    text = { Text(mode.label) },
                    onClick = {
                        onSelect(mode)
                        expanded = false
                    },
                    leadingIcon = {
                        if (mode == current) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                )
            }
        }
    }
}

/** Скруглённый чип источника без квадратного ripple. */
@Composable
private fun AnimePickerChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    val interaction = remember { MutableInteractionSource() }
    Surface(
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        border = if (selected) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
        } else null,
        modifier = Modifier
            .clip(shape)
            .animePickerFocusBorder(interaction, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Скруглённая кнопка фильтра «Озвучка / Субтитры» без квадратного ripple. */
@Composable
private fun AnimeFilterToggle(
    text: String,
    icon: ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(12.dp)
    val interaction = remember { MutableInteractionSource() }
    Surface(
        shape = shape,
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        contentColor = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        border = if (selected) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
        } else null,
        modifier = modifier
            .clip(shape)
            .animePickerFocusBorder(interaction, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        }
    }
}

/** Короткий бейдж качества/счётчика. */
@Composable
private fun AnimePickerBadge(
    text: String,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            fontWeight = FontWeight.Bold
        )
    }
}

/** Закруглённая звезда + оценка серии: тот же стиль, что в рейтинге на странице тайтла. */
@Composable
private fun AnimePickerRatingBadge(score: Double) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Star,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(12.dp)
            )
            Spacer(modifier = Modifier.width(3.dp))
            Text(
                text = String.format(Locale.US, "%.1f", score),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

/** Карточка ошибки с повтором. */
@Composable
private fun AnimePickerErrorCard(
    message: String,
    buttonLabel: String,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(40.dp)
        )
        Text(
            text = message,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
        TextButton(onClick = onRetry) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(buttonLabel)
        }
    }
}

/** Строка статуса источника: видно, кто ответил, кто пуст, кто упал. */
@Composable
private fun AnimeSourceStatusRow(
    source: AnimePickerSource,
    state: AnimeSourceLoadState?,
    onRetry: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.6f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SourceBrandIcon(sourceId = source.iconId, size = 28.dp)
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = source.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                val statusText = when (state) {
                    is AnimeSourceLoadState.Loading, null -> "Поиск озвучек…"
                    is AnimeSourceLoadState.Ready -> "${state.translations.size} озвучек"
                    is AnimeSourceLoadState.Empty -> "нет серий"
                    is AnimeSourceLoadState.Failed -> state.message
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is AnimeSourceLoadState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            when (state) {
                is AnimeSourceLoadState.Loading, null -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                is AnimeSourceLoadState.Ready -> Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Источник ответил",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                is AnimeSourceLoadState.Failed -> TextButton(
                    onClick = onRetry,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text("Повторить", style = MaterialTheme.typography.labelLarge)
                }
                is AnimeSourceLoadState.Empty -> Unit
            }
        }
    }
}

/** Строка серии: номер, настоящее название, качество, число озвучек, отметка просмотра. */
@Composable
private fun AnimeEpisodeRow(
    episode: AnimeEpisode,
    dubCount: Int,
    watched: Boolean,
    tmdbRating: Double? = null,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val interaction = remember(episode.number) { MutableInteractionSource() }
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(shape)
            .animePickerFocusBorder(interaction, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Иконка состояния как в beta.2: светлая галочка — просмотрено,
            // тёмный Play — ещё нет.
            EpisodeStatusBadge(watched = watched, size = 40.dp)
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Серия ${episode.number}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (watched) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.onSurface
                    )
                    val badge = qualityBadgeLabel(episode.maxQuality)
                    if (badge != null) {
                        Spacer(modifier = Modifier.width(8.dp))
                        AnimePickerBadge(badge)
                    }
                    if (tmdbRating != null) {
                        Spacer(modifier = Modifier.width(6.dp))
                        AnimePickerRatingBadge(tmdbRating)
                    }
                    if (dubCount > 0) {
                        Spacer(modifier = Modifier.width(6.dp))
                        AnimePickerBadge("$dubCount озв.")
                    }
                }
                if (animeHasRealTitle(episode)) {
                    Text(
                        text = episode.title.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    // Keep the row height identical whether or not the source has a title.
                    Spacer(modifier = Modifier.height(18.dp))
                }
            }
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** Строка озвучки/субтитров: название, источник, качество, счётчик серий, favorite. */
@Composable
private fun AnimeDubRow(
    translation: FlatTranslation,
    episode: AnimeEpisode?,
    favorite: Boolean,
    resolving: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val interaction = remember(animeTranslationKey(translation)) { MutableInteractionSource() }
    val isSub = translation.isSubtitle()
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(shape)
            .animePickerFocusBorder(interaction, shape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = !resolving,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSub) MaterialTheme.colorScheme.tertiaryContainer
                        else MaterialTheme.colorScheme.secondaryContainer
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isSub) Icons.Default.ClosedCaption else Icons.Default.Mic,
                    contentDescription = null,
                    tint = if (isSub) MaterialTheme.colorScheme.onTertiaryContainer
                    else MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = translation.title.ifBlank { "Без названия" },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(translation.displaySourceName())
                        append(" · ")
                        append("${translation.episodes.size} эп.")
                        if (episode != null) {
                            append(" · для серии ")
                            append(episode.number)
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (favorite) {
                Icon(
                    imageVector = Icons.Default.Star,
                    contentDescription = "Любимая озвучка или источник",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            val badge = qualityBadgeLabel(translation.animeQualityForEpisode(episode))
            if (badge != null) {
                AnimePickerBadge(badge)
                Spacer(modifier = Modifier.width(8.dp))
            }
            if (resolving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            }
        }
    }
}

/** Шаг серий: прогресс источников, рейтинг, серии и статусы источников. */
@Composable
private fun AnimeEpisodesStep(
    episodes: List<AnimeEpisode>,
    dubCounts: Map<Int, Int>,
    watchedEpisodes: Int?,
    ratingHistory: List<AnimeRatingPoint>,
    currentScore: Double?,
    episodeRatings: Map<Int, EpisodeRating>,
    sources: List<AnimePickerSource>,
    sourceStates: Map<String, AnimeSourceLoadState>,
    isLoadingSources: Boolean,
    settledCount: Int,
    errorMessage: String?,
    onRetrySource: (AnimePickerSource) -> Unit,
    onRetryAll: () -> Unit,
    onEpisodeSelected: (AnimeEpisode) -> Unit
) {
    var ascending by remember { mutableStateOf(true) }
    val sortedEpisodes = remember(episodes, ascending) {
        if (ascending) episodes.sortedBy { it.number }
        else episodes.sortedByDescending { it.number }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        // Плитка «Оценка по сериям» убрана: оценки показываются прямо на сериях.
        item(key = "episode-actions") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (episodes.isEmpty()) "Серии" else "Серии · ${episodes.size}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { ascending = !ascending },
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(
                        imageVector = if (ascending) Icons.Default.ArrowUpward
                        else Icons.Default.ArrowDownward,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (ascending) "По порядку" else "Сначала новые",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }

        // Компактная плашка о провалах: даже когда часть источников уже отдала серии,
        // видно, что список неполный и какой источник не ответил.
        val failedHere = sources.mapNotNull { source ->
            if (sourceStates[source.key] is AnimeSourceLoadState.Failed) source else null
        }
        if (failedHere.isNotEmpty()) {
            item(key = "failed-banner") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Не ответили: " +
                                failedHere.take(3).joinToString(", ") { it.label } +
                                if (failedHere.size > 3) " и ещё ${failedHere.size - 3}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(
                            onClick = { failedHere.forEach(onRetrySource) },
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Text("Повторить")
                        }
                    }
                }
            }
        }

        if (sortedEpisodes.isEmpty()) {
            item(key = "episode-empty") {
                if (isLoadingSources) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        KinoLoadingIndicator()
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = "Ищем серии… загрузка источников $settledCount/${sources.size}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    AnimePickerErrorCard(
                        message = errorMessage ?: "Серии не найдены",
                        buttonLabel = "Повторить поиск",
                        onRetry = onRetryAll
                    )
                }
            }
        } else {
            itemsIndexed(
                items = sortedEpisodes,
                key = { index, episode -> "ep:${episode.number}:$index" }
            ) { _, episode ->
                val watchedHigh = watchedEpisodes ?: 0
                val watched = watchedHigh > 0 && episode.number <= watchedHigh &&
                    (episode.number < ANIME_ENCODED_EPISODE_START ||
                        watchedHigh >= ANIME_ENCODED_EPISODE_START)
                AnimeEpisodeRow(
                    episode = episode,
                    dubCount = dubCounts[episode.number] ?: 0,
                    watched = watched,
                    tmdbRating = episodeRatings[episode.number]?.score,
                    onClick = { onEpisodeSelected(episode) }
                )
            }
        }

        item(key = "sources-header") {
            Text(
                text = "Источники",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp)
            )
        }
        itemsIndexed(
            items = sources,
            key = { index, source -> "source:${source.key}:$index" }
        ) { _, source ->
            AnimeSourceStatusRow(
                source = source,
                state = sourceStates[source.key],
                onRetry = { onRetrySource(source) }
            )
        }
    }
}

/** Шаг озвучки/субтитров и источника для выбранной серии. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnimeDubStep(
    selectedEpisode: AnimeEpisode?,
    allTranslations: List<FlatTranslation>,
    filterMode: AnimePickerFilter,
    onFilterModeChange: (AnimePickerFilter) -> Unit,
    sortMode: AnimePickerSortMode,
    onSortModeChange: (AnimePickerSortMode) -> Unit,
    sourceFilter: String?,
    onSourceFilterChange: (String?) -> Unit,
    isLoadingSources: Boolean,
    settledCount: Int,
    sourceCount: Int,
    playbackUsage: PlaybackUsageStats,
    dubMediaKey: String?,
    resolvingKey: String?,
    resolveError: String?,
    onRetryResolve: () -> Unit,
    onTranslationSelected: (FlatTranslation) -> Unit,
    failedSources: List<Pair<AnimePickerSource, AnimeSourceLoadState.Failed>>,
    onRetrySource: (AnimePickerSource) -> Unit
) {
    val modeFiltered = remember(allTranslations, filterMode, selectedEpisode) {
        allTranslations
            .filter { translation ->
                translation.isSubtitle() == (filterMode == AnimePickerFilter.SUBTITLES)
            }
            .filter { translation ->
                selectedEpisode == null ||
                    translation.episodes.any { it.number == selectedEpisode.number }
            }
    }

    val sourceNames = remember(modeFiltered) {
        modeFiltered
            .sortedBy { animeSourceOrder(it.source) }
            .map { it.displaySourceName() }
            .distinct()
    }

    // Выбранный чип мог исчезнуть после смены озвучка/субтитры — сбрасываем фильтр.
    LaunchedEffect(sourceNames) {
        if (sourceFilter != null && sourceFilter !in sourceNames) onSourceFilterChange(null)
    }

    val activeFilter = sourceFilter?.takeIf { it in sourceNames }
    val visibleTranslations = remember(
        modeFiltered,
        activeFilter,
        sortMode,
        selectedEpisode,
        playbackUsage,
        dubMediaKey
    ) {
        val filtered = activeFilter?.let { name ->
            modeFiltered.filter { it.displaySourceName() == name }
        } ?: modeFiltered
        when (sortMode) {
            AnimePickerSortMode.DEFAULT -> filtered.sortedWith(
                compareByDescending<FlatTranslation> {
                    animeDubUsageRank(playbackUsage, dubMediaKey, it.title).first
                }
                    .thenByDescending {
                        animeDubUsageRank(playbackUsage, dubMediaKey, it.title).second
                    }
                    .thenByDescending { animeSourceUsageRank(playbackUsage, it.source).first }
                    .thenBy { animeSourceOrder(it.source) }
                    .thenByDescending { it.episodes.size }
                    .thenBy { it.title.lowercase() }
            )
            AnimePickerSortMode.QUALITY -> filtered.sortedWith(
                compareByDescending<FlatTranslation> {
                    qualityRank(it.animeQualityForEpisode(selectedEpisode))
                }
                    .thenByDescending { it.episodes.size }
                    .thenBy { animeSourceOrder(it.source) }
            )
            AnimePickerSortMode.EPISODES -> filtered.sortedWith(
                compareByDescending<FlatTranslation> { it.episodes.size }
                    .thenByDescending {
                        qualityRank(it.animeQualityForEpisode(selectedEpisode))
                    }
                    .thenBy { animeSourceOrder(it.source) }
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        if (isLoadingSources) {
            item(key = "dub-loading") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Ещё ищем озвучки… $settledCount/$sourceCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (resolveError != null) {
            item(key = "resolve-error") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = resolveError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onRetryResolve,
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Text("Повторить")
                        }
                    }
                }
            }
        }

        item(key = "filters") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnimeFilterToggle(
                    text = "Озвучка",
                    icon = Icons.Default.Mic,
                    selected = filterMode == AnimePickerFilter.VOICE,
                    modifier = Modifier.weight(1f),
                    onClick = { onFilterModeChange(AnimePickerFilter.VOICE) }
                )
                AnimeFilterToggle(
                    text = "Субтитры",
                    icon = Icons.Default.ClosedCaption,
                    selected = filterMode == AnimePickerFilter.SUBTITLES,
                    modifier = Modifier.weight(1f),
                    onClick = { onFilterModeChange(AnimePickerFilter.SUBTITLES) }
                )
            }
        }

        if (sourceNames.isNotEmpty()) {
            item(key = "source-filters") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Источник",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AnimePickerChip(
                            text = "Все",
                            selected = activeFilter == null,
                            onClick = { onSourceFilterChange(null) }
                        )
                        sourceNames.forEach { name ->
                            AnimePickerChip(
                                text = name,
                                selected = activeFilter == name,
                                onClick = { onSourceFilterChange(name) }
                            )
                        }
                    }
                }
            }
        }

        item(key = "dub-header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (filterMode == AnimePickerFilter.VOICE) "Озвучки" else "Субтитры",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (selectedEpisode != null) {
                        Text(
                            text = "для серии ${selectedEpisode.number}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                AnimeSortButton(current = sortMode, onSelect = onSortModeChange)
            }
        }

        if (visibleTranslations.isEmpty()) {
            item(key = "dub-empty") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isLoadingSources) {
                        KinoLoadingIndicator()
                        Text(
                            text = "Ищем озвучки… загрузка источников $settledCount/$sourceCount",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    } else {
                        Text(
                            text = if (modeFiltered.isEmpty()) {
                                "Нет доступных вариантов"
                            } else {
                                "У этого источника нет вариантов"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                    if (activeFilter != null) {
                        TextButton(onClick = { onSourceFilterChange(null) }) {
                            Text("Показать все источники")
                        }
                    }
                }
            }
        } else {
            itemsIndexed(
                items = visibleTranslations,
                key = { index, translation ->
                    "dub:${animeTranslationKey(translation)}:$index"
                }
            ) { _, translation ->
                val key = animeTranslationKey(translation)
                AnimeDubRow(
                    translation = translation,
                    episode = selectedEpisode,
                    favorite = animeDubUsageRank(playbackUsage, dubMediaKey, translation.title).first > 0L ||
                        animeSourceUsageRank(playbackUsage, translation.source).first > 0L,
                    resolving = resolvingKey == key,
                    onClick = { onTranslationSelected(translation) }
                )
            }
        }

        if (failedSources.isNotEmpty()) {
            item(key = "failed-sources-header") {
                Text(
                    text = "Не ответили",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp)
                )
            }
            itemsIndexed(
                items = failedSources,
                key = { index, pair -> "failed:${pair.first.key}:$index" }
            ) { _, pair ->
                AnimeSourceStatusRow(
                    source = pair.first,
                    state = pair.second,
                    onRetry = { onRetrySource(pair.first) }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnimePlaybackSelectionSheet(
    shikimoriId: Int,
    animeTitle: String,
    kinopoiskId: Int = 0,
    imdbId: String? = null,
    userStateStore: UserStateStoreBase? = null,
    onDismissRequest: () -> Unit,
    onStreamSelected: (
        stream: AnimeMediaStream,
        episodeNumber: Int,
        episodeTitle: String,
        source: AnimeSourceType,
        translationTitle: String,
        episodes: List<AnimeEpisode>,
        translations: List<FlatTranslation>,
        currentTranslationId: String
    ) -> Unit
) {
    val sheetState = rememberKinoSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var isDubStep by remember { mutableStateOf(false) }
    var selectedEpisode by remember { mutableStateOf<AnimeEpisode?>(null) }
    var filterMode by remember { mutableStateOf(AnimePickerFilter.VOICE) }
    var sortMode by remember { mutableStateOf(AnimePickerSortMode.DEFAULT) }
    var sourceFilter by remember { mutableStateOf<String?>(null) }

    var isResolvingStream by remember { mutableStateOf(false) }
    var resolvingKey by remember { mutableStateOf<String?>(null) }
    var resolveError by remember { mutableStateOf<String?>(null) }
    var failedTranslation by remember { mutableStateOf<FlatTranslation?>(null) }
    var retryEpisode by remember { mutableStateOf<AnimeEpisode?>(null) }

    val profileKey = remember(shikimoriId, kinopoiskId) {
        if (shikimoriId > 0) shikimoriId + ANIME_ID_OFFSET else kinopoiskId
    }
    val dubMediaKey = remember(shikimoriId, kinopoiskId) {
        when {
            shikimoriId > 0 -> "sh:$shikimoriId"
            kinopoiskId > 0 -> "kp:$kinopoiskId"
            else -> null
        }
    }

    // Настройки источников и свои источники: одно чтение prefs в IO.
    val settings by produceState<AnimePickerSettings?>(
        initialValue = null,
        key1 = shikimoriId,
        key2 = userStateStore
    ) {
        value = if (userStateStore == null) {
            AnimePickerSettings()
        } else {
            withContext(Dispatchers.IO) {
                val disabled = userStateStore.getDisabledSources(SourceCategory.ANIME)
                val hidden = userStateStore.getHiddenSources()
                AnimePickerSettings(
                    disabled = disabled,
                    hidden = hidden,
                    customs = userStateStore.getCustomSources()
                )
            }
        }
    }
    val prefsReady = settings != null
    val disabledSources = settings?.disabled.orEmpty()
    val hiddenSources = settings?.hidden.orEmpty()
    val animeCustoms = remember(settings) {
        settings?.customs.orEmpty().filter { custom ->
            SourceCategory.ANIME in custom.categories &&
                custom.id.uppercase() !in disabledSources &&
                custom.name.uppercase() !in disabledSources &&
                custom.id.uppercase() !in hiddenSources &&
                custom.name.uppercase() !in hiddenSources
        }
    }
    val builtInSources = remember(disabledSources, hiddenSources) {
        ANIME_PICKER_SOURCES.filter {
            it.name !in disabledSources && it.name !in hiddenSources
        }
    }
    val pickerSources = remember(builtInSources, animeCustoms) {
        builtInSources.map { source ->
            AnimePickerSource(
                key = source.name,
                label = source.displayName,
                iconId = source.name,
                builtIn = source
            )
        } + animeCustoms.map { custom ->
            AnimePickerSource(
                key = custom.id,
                label = custom.name,
                iconId = custom.name,
                custom = custom
            )
        }
    }

    // Прогрессивная загрузка: каждый источник обновляет только свою запись, страница
    // перерисовывается сразу после первого ответа и не ждёт самого медленного.
    // Shikimori knows both the romaji and the Russian title. Anixart matches
    // title_ru/title_original; passing both aliases avoids exact-match misses for shows whose
    // UI title is the localized one (Attack on Titan, Frieren, A Silent Voice).
    var shikimoriName by remember(shikimoriId) { mutableStateOf<String?>(null) }
    var shikimoriRussian by remember(shikimoriId) { mutableStateOf<String?>(null) }
    // Sources must not start before cached Shikimori aliases are read: AniLib/AniStar/Anixart/
    // AniLiberty need the romaji/English title to avoid matching a base series by the Russian
    // title. Missing store / missing cache entry still completes (aliases simply stay empty).
    var shikimoriAliasesLoaded by remember(shikimoriId, userStateStore) {
        mutableStateOf(shikimoriId <= 0 || userStateStore == null)
    }

    LaunchedEffect(shikimoriId, kinopoiskId, animeTitle) {
        DebugState.screen("anime_picker", mapOf("title" to animeTitle))
        DebugState.title(animeTitle, shikimoriId, kinopoiskId)
    }

    val sourceStates = remember(shikimoriId, animeTitle, kinopoiskId, imdbId) {
        mutableStateMapOf<String, AnimeSourceLoadState>()
    }
    val startedSources = remember(shikimoriId, animeTitle, kinopoiskId, imdbId) {
        mutableSetOf<String>()
    }
    val loadTokens = remember(shikimoriId, animeTitle, kinopoiskId, imdbId) {
        mutableMapOf<String, Int>()
    }

    fun startSource(source: AnimePickerSource) {
        if (!prefsReady) return
        val key = source.key
        when (sourceStates[key]) {
            is AnimeSourceLoadState.Loading,
            is AnimeSourceLoadState.Ready,
            is AnimeSourceLoadState.Empty -> return
            is AnimeSourceLoadState.Failed, null -> Unit
        }
        if (!startedSources.add(key)) return
        val token = (loadTokens[key] ?: 0) + 1
        loadTokens[key] = token
        sourceStates[key] = AnimeSourceLoadState.Loading
        DebugState.source(source.label, "loading")
        scope.launch {
            val deferred = scope.async(Dispatchers.IO) {
                val loaded = when {
                    source.builtIn != null -> AnimeStreamResolver.fetchSourceMedia(
                        shikimoriId = shikimoriId,
                        animeTitle = animeTitle,
                        source = source.builtIn,
                        titleAliases = listOfNotNull(shikimoriRussian, shikimoriName)
                    )
                    source.custom != null -> AnimeStreamResolver.fetchCustomAnimeTranslations(
                        custom = source.custom,
                        shikimoriId = shikimoriId,
                        animeTitle = animeTitle,
                        kinopoiskId = kinopoiskId,
                        imdbId = imdbId
                    )
                    else -> emptyList()
                }
                loaded.filter { it.episodes.isNotEmpty() }
            }
            // Timeout does not cancel the underlying fetch, so a retry hits its cache.
            val result = withTimeoutOrNull(ANIME_SOURCE_TIMEOUT_MS) { deferred.await() }
            if (loadTokens[key] != token) return@launch
            val newState = when {
                result == null -> AnimeSourceLoadState.Failed(
                    if (source.builtIn?.name == "KODIK") "Kodik API не отвечает — включите VPN/прокси"
                    else "Превышено время ожидания"
                )
                result.isEmpty() -> {
                    // Distinguish a genuine «нет серий» from a blocked API: empty Kodik/Anixart
                    // used to render as an inert row with no retry button, so users waited for
                    // a VPN or restarted the app. Probe the provider only in the empty case.
                    val builtIn = source.builtIn
                    val health = if (builtIn != null) {
                        runCatching {
                            hd.kinoshka.app.data.source.SourceHealthChecker.check(builtIn.name, 8_000L)
                        }.getOrNull()
                    } else null
                    if (health != null && health.isProblem) {
                        AnimeSourceLoadState.Failed(health.message)
                    } else {
                        AnimeSourceLoadState.Empty
                    }
                }
                else -> AnimeSourceLoadState.Ready(result)
            }
            sourceStates[key] = newState
            when (newState) {
                is AnimeSourceLoadState.Ready ->
                    DebugState.source(source.label, "ready", newState.translations.size)
                is AnimeSourceLoadState.Empty -> DebugState.source(source.label, "empty")
                is AnimeSourceLoadState.Failed ->
                    DebugState.source(source.label, "failed", message = newState.message)
                AnimeSourceLoadState.Loading -> Unit
            }
        }
    }

    fun retrySource(source: AnimePickerSource) {
        val builtIn = source.builtIn
        // Ручной повтор возвращает доверие источнику: key — канонический
        // AnimeSourceType.name либо id своего источника.
        SourceCircuitBreaker.reset(source.builtIn?.name ?: source.custom?.id ?: source.key)
        if (builtIn != null) {
            hd.kinoshka.app.data.source.AnimeStreamResolver.evictSourceMedia(
                shikimoriId = shikimoriId,
                animeTitle = animeTitle,
                source = builtIn,
            )
        }
        sourceStates.remove(source.key)
        startedSources.remove(source.key)
        startSource(source)
    }

    fun retryAllSources() {
        hd.kinoshka.app.data.source.AnimeStreamResolver.evictAllSourceCaches()
        SourceCircuitBreaker.resetAll()
        pickerSources.forEach { source ->
            if (sourceStates[source.key] !is AnimeSourceLoadState.Ready) {
                sourceStates.remove(source.key)
                startedSources.remove(source.key)
            }
        }
        pickerSources.forEach { source -> startSource(source) }
    }

    LaunchedEffect(shikimoriId, animeTitle, kinopoiskId, imdbId, prefsReady, pickerSources, shikimoriAliasesLoaded) {
        if (!prefsReady || !shikimoriAliasesLoaded) return@LaunchedEffect
        pickerSources.forEach { source -> startSource(source) }
    }

    val playbackUsage by produceState(
        initialValue = PlaybackUsageStats(),
        key1 = shikimoriId,
        key2 = userStateStore
    ) {
        value = if (userStateStore == null) {
            PlaybackUsageStats()
        } else {
            withContext(Dispatchers.IO) { userStateStore.getPlaybackUsage() }
        }
    }

    var watchedEpisodes by remember(profileKey) { mutableStateOf<Int?>(null) }
    LaunchedEffect(profileKey, userStateStore) {
        watchedEpisodes = if (profileKey <= 0 || userStateStore == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                userStateStore.getProfile(profileKey)?.watchedEpisodes
            }
        }
    }

    // Community-рейтинг и его история: только диск, без сетевых обновлений.
    var ratingHistory by remember(profileKey) {
        mutableStateOf<List<AnimeRatingPoint>>(emptyList())
    }
    var currentScore by remember(profileKey, shikimoriId) { mutableStateOf<Double?>(null) }
    var shikimoriYear by remember(shikimoriId) { mutableStateOf<Int?>(null) }
    // Реальные оценки серий TMDB (ключ — номер серии источника).
    var episodeRatings by remember(profileKey, shikimoriId) {
        mutableStateOf<Map<Int, EpisodeRating>>(emptyMap())
    }
    LaunchedEffect(profileKey, shikimoriId, userStateStore) {
        val store = userStateStore
        if (store == null) {
            shikimoriAliasesLoaded = true
            return@LaunchedEffect
        }
        if (profileKey > 0) {
            ratingHistory = withContext(Dispatchers.IO) {
                runCatching { store.getAnimeRatingHistory(profileKey) }.getOrDefault(emptyList())
            }
        }
        if (shikimoriId > 0) {
            val info = withContext(Dispatchers.IO) {
                runCatching { store.getShikimoriAnimeInfo(shikimoriId) }.getOrNull()
            }
            currentScore = info?.score
                ?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
            shikimoriName = info?.name?.trim()?.takeIf { it.isNotEmpty() }
            shikimoriRussian = info?.russian?.trim()?.takeIf { it.isNotEmpty() }
            shikimoriYear = info?.year
        }
        shikimoriAliasesLoaded = true
    }

    // Все готовые озвучки всех источников: дубли по (source, translationId, sourceLabel)
    // схлопываются — этот же список уходит в плеер для его селектора озвучек.
    val allTranslations = pickerSources
        .flatMap { source ->
            (sourceStates[source.key] as? AnimeSourceLoadState.Ready)?.translations.orEmpty()
        }
        .filter { translation ->
            translation.source.name !in hiddenSources && translation.episodes.isNotEmpty()
        }
        .distinctBy { translation ->
            Triple(translation.source.name, translation.translationId, translation.sourceLabel.orEmpty())
        }

    // Серии всех источников: номер → запись с настоящим названием и максимальным качеством.
    val mergedEpisodes = remember(allTranslations) {
        allTranslations
            .flatMap { it.episodes }
            .groupBy { it.number }
            .map { (_, episodes) ->
                val titled = episodes.firstOrNull { animeHasRealTitle(it) }
                val bestQuality = episodes
                    .mapNotNull { it.maxQuality }
                    .maxByOrNull { qualityRank(it) }
                val base = titled ?: episodes.first()
                base.copy(maxQuality = bestQuality ?: base.maxQuality)
            }
            .sortedBy { it.number }
    }

    // Серия → число различных команд озвучки (субтитры не считаются).
    val episodeDubCounts = remember(allTranslations) {
        buildMap<Int, MutableSet<String>> {
            allTranslations.forEach { translation ->
                if (translation.isSubtitle()) return@forEach
                val key = animeDubTitleKey(translation.title)
                translation.episodes.forEach { episode ->
                    getOrPut(episode.number) { mutableSetOf() }.add(key)
                }
            }
        }.mapValues { (_, keys) -> keys.size }
    }

    // Оценки серий TMDB грузятся фоном: список серий/источников не ждёт этот запрос.
    LaunchedEffect(
        shikimoriId,
        animeTitle,
        shikimoriName,
        shikimoriRussian,
        shikimoriYear,
        mergedEpisodes
    ) {
        if (mergedEpisodes.isEmpty()) {
            episodeRatings = emptyMap()
            return@LaunchedEffect
        }
        val candidates = listOfNotNull(shikimoriRussian, shikimoriName, animeTitle)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        episodeRatings = withContext(Dispatchers.IO) {
            EpisodeRatingsRepository.fetchForAnime(candidates, shikimoriYear, mergedEpisodes)
        }
    }

    fun isTerminal(state: AnimeSourceLoadState?): Boolean =
        state is AnimeSourceLoadState.Ready ||
            state is AnimeSourceLoadState.Empty ||
            state is AnimeSourceLoadState.Failed

    val isLoadingSources = !prefsReady || !shikimoriAliasesLoaded || pickerSources.any { source ->
        val state = sourceStates[source.key]
        state == null || state is AnimeSourceLoadState.Loading
    }
    val allSourcesSettled = prefsReady && shikimoriAliasesLoaded && pickerSources.all { source ->
        isTerminal(sourceStates[source.key])
    }
    val settledCount = pickerSources.count { source ->
        isTerminal(sourceStates[source.key])
    }
    val failedSources = pickerSources.mapNotNull { source ->
        (sourceStates[source.key] as? AnimeSourceLoadState.Failed)?.let { source to it }
    }
    val hasConfiguredBuiltIns = remember(disabledSources) {
        ANIME_PICKER_SOURCES.any { it.name !in disabledSources }
    }
    val errorMessage = if (allSourcesSettled && allTranslations.isEmpty()) {
        when {
            pickerSources.isEmpty() && !hasConfiguredBuiltIns && animeCustoms.isEmpty() ->
                "Все источники выключены — включите их в настройках."
            pickerSources.isEmpty() ->
                "Источники скрыты в настройках — включите их отображение."
            failedSources.size == pickerSources.size ->
                "Источники не ответили. Проверьте подключение к интернету и повторите."
            else -> "Не удалось найти видео для этого аниме."
        }
    } else null

    fun handleBack() {
        if (isDubStep) {
            isDubStep = false
            selectedEpisode = null
            resolveError = null
            failedTranslation = null
            retryEpisode = null
        } else {
            onDismissRequest()
        }
    }

    fun resolveAndPlay(translation: FlatTranslation, episode: AnimeEpisode) {
        if (isResolvingStream) return
        val key = animeTranslationKey(translation)
        isResolvingStream = true
        resolvingKey = key
        resolveError = null
        failedTranslation = null
        retryEpisode = episode
        scope.launch {
            val attempt = PlaybackAttemptRuntime.start(translation.source.name, engine = "MPV")
            val resolveStartedAtMs = System.currentTimeMillis()
            var handedOff = false
            try {
                val stream = withContext(Dispatchers.IO) {
                    AnimeStreamResolver.resolveStream(
                        shikimoriId = shikimoriId,
                        animeTitle = animeTitle,
                        sourceType = translation.source,
                        translationId = translation.translationId,
                        episodeNumber = episode.number,
                        kinopoiskId = kinopoiskId,
                        imdbId = imdbId
                    )
                }
                val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
                if (stream != null) {
                    attempt.stage(SourceStageResult.passed(SourceStage.STREAM_RESOLVE, elapsedMs))
                    isResolvingStream = false
                    resolvingKey = null
                    PlaybackAttemptRuntime.handoff(attempt)
                    handedOff = true
                    onStreamSelected(
                        stream,
                        episode.number,
                        // Guard against JSON-null leaking as the literal string "null".
                        episode.title?.takeIf {
                            it.isNotBlank() && !it.equals("null", ignoreCase = true)
                        } ?: "Серия ${episode.number}",
                        translation.source,
                        translation.title,
                        translation.episodes,
                        allTranslations,
                        translation.translationId
                    )
                    onDismissRequest()
                } else {
                    attempt.stage(
                        SourceStageResult.failed(
                            SourceStage.STREAM_RESOLVE,
                            elapsedMs,
                            SourceFailure(
                                attempt.sourceId,
                                SourceStage.STREAM_RESOLVE,
                                SourceErrorCode.STREAM_UNAVAILABLE
                            )
                        )
                    )
                    attempt.finish(PlaybackAttemptOutcome.FAILED)
                    resolveError = "Не удалось получить ссылку на видео для серии ${episode.number}"
                    failedTranslation = translation
                }
            } catch (e: CancellationException) {
                if (!handedOff && !attempt.isFinished) attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                throw e
            } catch (e: Exception) {
                if (!handedOff && !attempt.isFinished) {
                    try {
                        val elapsedMs = (System.currentTimeMillis() - resolveStartedAtMs).coerceAtLeast(0L)
                        val failure = PlaybackAttemptRuntime.failureFor(
                            attempt.sourceId,
                            SourceStage.STREAM_RESOLVE,
                            e
                        )
                        attempt.stage(
                            SourceStageResult.failed(SourceStage.STREAM_RESOLVE, elapsedMs, failure)
                        )
                        attempt.finish(PlaybackAttemptOutcome.FAILED)
                    } catch (cancel: CancellationException) {
                        if (!attempt.isFinished) attempt.finish(PlaybackAttemptOutcome.CANCELLED)
                        throw cancel
                    }
                }
                resolveError = "Ошибка при получении видеопотока: " +
                    (e.localizedMessage ?: e.message ?: "неизвестная ошибка")
                failedTranslation = translation
            } finally {
                isResolvingStream = false
                resolvingKey = null
            }
        }
    }

    AdaptiveSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dialogMaxWidth = 1040.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .sheetSquashStretch()
                .padding(horizontal = 20.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isDubStep) {
                    IconButton(onClick = ::handleBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                } else {
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = if (isDubStep) 0.dp else 4.dp)
                ) {
                    Text(
                        text = animeTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isDubStep) {
                            selectedEpisode?.let { "Озвучка и источник • Серия ${it.number}" }
                                ?: "Озвучка и источник"
                        } else {
                            "Выбор серии"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDismissRequest) {
                    Icon(Icons.Default.Close, contentDescription = "Закрыть")
                }
            }

            AnimatedVisibility(visible = isLoadingSources) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Загрузка источников… $settledCount/${pickerSources.size}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                if (!isDubStep) {
                    AnimeEpisodesStep(
                        episodes = mergedEpisodes,
                        dubCounts = episodeDubCounts,
                        watchedEpisodes = watchedEpisodes,
                        ratingHistory = ratingHistory,
                        currentScore = currentScore,
                        episodeRatings = episodeRatings,
                        sources = pickerSources,
                        sourceStates = sourceStates,
                        isLoadingSources = isLoadingSources,
                        settledCount = settledCount,
                        errorMessage = errorMessage,
                        onRetrySource = ::retrySource,
                        onRetryAll = ::retryAllSources,
                        onEpisodeSelected = { episode ->
                            selectedEpisode = episode
                            sourceFilter = null
                            isDubStep = true
                        }
                    )
                } else {
                    AnimeDubStep(
                        selectedEpisode = selectedEpisode,
                        allTranslations = allTranslations,
                        filterMode = filterMode,
                        onFilterModeChange = { filterMode = it },
                        sortMode = sortMode,
                        onSortModeChange = { sortMode = it },
                        sourceFilter = sourceFilter,
                        onSourceFilterChange = { sourceFilter = it },
                        isLoadingSources = isLoadingSources,
                        settledCount = settledCount,
                        sourceCount = pickerSources.size,
                        playbackUsage = playbackUsage,
                        dubMediaKey = dubMediaKey,
                        resolvingKey = resolvingKey,
                        resolveError = resolveError,
                        onRetryResolve = {
                            val translation = failedTranslation
                            val episode = retryEpisode ?: selectedEpisode
                            if (translation != null && episode != null) {
                                resolveAndPlay(translation, episode)
                            }
                        },
                        onTranslationSelected = { translation ->
                            val episode = selectedEpisode
                            if (episode != null) resolveAndPlay(translation, episode)
                        },
                        failedSources = failedSources,
                        onRetrySource = ::retrySource
                    )
                }
            }
        }
    }
}
