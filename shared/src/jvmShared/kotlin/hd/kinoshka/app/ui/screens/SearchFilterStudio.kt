package hd.kinoshka.app.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.model.CARTOON_CONTENT_TYPE
import hd.kinoshka.app.data.model.FilterItem
import java.util.Calendar

/**
 * Полная студия фильтров: вместо длинной простыни — секции-аккордеоны
 * с подписью выбранного значения, плитки жанров/стран и таймлайн годов.
 * Быстрый шит и студия делят один SearchFilterState.
 */
private enum class StudioSection { GENRES, COUNTRY, YEAR, RATING, TYPE, STATUS, SEASON, AGE }

private data class StudioTileData(
    val id: Int,
    val label: String,
    val badge: String? = null,
    val icon: ImageVector? = null
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FilterStudioContent(
    state: SearchFilterState,
    onStateChange: (SearchFilterState) -> Unit,
    contentType: ContentType,
    genres: List<FilterItem>,
    countries: List<FilterItem>,
    startWithGenres: Boolean = false
) {
    val isAnime = contentType == ContentType.ANIME
    val currentYear = remember { Calendar.getInstance().get(Calendar.YEAR) }
    var expandedSection by remember(startWithGenres) {
        mutableStateOf<StudioSection?>(if (startWithGenres) StudioSection.GENRES else null)
    }
    var genreQuery by remember { mutableStateOf("") }
    var countryQuery by remember { mutableStateOf("") }

    val activeFilters = remember(state, contentType, genres, countries) {
        buildQuickActiveFilters(state, contentType, genres, countries)
    }
    val selectedGenreIds = if (isAnime) state.animeGenreIds else state.selectedGenreIds
    val filteredGenres = remember(genres, genreQuery) {
        if (genreQuery.isBlank()) genres
        else genres.filter { it.genre.orEmpty().contains(genreQuery.trim(), ignoreCase = true) }
    }
    val filteredCountries = remember(countries, countryQuery) {
        if (countryQuery.isBlank()) countries
        else countries.filter { it.country.orEmpty().contains(countryQuery.trim(), ignoreCase = true) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FilterActiveChipsRow(activeFilters, onStateChange)

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Сортировка",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            QuickSortRows(
                state = state,
                contentType = contentType,
                onStateChange = onStateChange
            )
        }

        StudioSectionCard(
            title = "Жанры",
            summary = if (selectedGenreIds.isEmpty()) "Все" else "${selectedGenreIds.size} выбрано",
            icon = Icons.Filled.AutoAwesome,
            expanded = expandedSection == StudioSection.GENRES,
            onToggle = {
                expandedSection = if (expandedSection == StudioSection.GENRES) null else StudioSection.GENRES
            }
        ) {
            StudioSearchField(
                value = genreQuery,
                onValueChange = { genreQuery = it },
                placeholder = "Найти жанр"
            )
            if (selectedGenreIds.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onStateChange(
                                if (isAnime) state.copy(animeGenreIds = emptySet())
                                else state.copy(selectedGenreIds = emptySet())
                            )
                        }
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Сбросить жанры",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            StudioTileGrid(
                tiles = filteredGenres.map { genre ->
                    StudioTileData(
                        id = genre.id,
                        label = genre.genre.orEmpty(),
                        icon = quickGenreIcon(genre.genre.orEmpty())
                    )
                },
                selectedIds = selectedGenreIds,
                onToggle = { id ->
                    onStateChange(
                        if (isAnime) {
                            state.copy(animeGenreIds = toggleGenreId(state.animeGenreIds, id))
                        } else {
                            state.copy(selectedGenreIds = toggleGenreId(state.selectedGenreIds, id))
                        }
                    )
                }
            )
        }

        if (isAnime) {
            StudioSectionCard(
                title = "Тип",
                summary = state.animeKind?.let(::animeKindLabel) ?: "Все",
                icon = Icons.Filled.Movie,
                expanded = expandedSection == StudioSection.TYPE,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.TYPE) null else StudioSection.TYPE
                }
            ) {
                StudioPillRow(
                    options = listOf(
                        "" to "Все",
                        "tv" to "ТВ",
                        "movie" to "Фильм",
                        "ova" to "OVA",
                        "ona" to "ONA",
                        "special" to "Спешл"
                    ),
                    selected = state.animeKind.orEmpty(),
                    onSelect = { value ->
                        onStateChange(state.copy(animeKind = value.ifEmpty { null }))
                    }
                )
            }
            StudioSectionCard(
                title = "Статус выхода",
                summary = state.animeStatus?.let(::animeStatusLabel) ?: "Все",
                icon = Icons.Filled.Visibility,
                expanded = expandedSection == StudioSection.STATUS,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.STATUS) null else StudioSection.STATUS
                }
            ) {
                StudioPillRow(
                    options = listOf(
                        "" to "Все",
                        "ongoing" to "Онгоинг",
                        "released" to "Вышло",
                        "anons" to "Анонс"
                    ),
                    selected = state.animeStatus.orEmpty(),
                    onSelect = { value ->
                        onStateChange(state.copy(animeStatus = value.ifEmpty { null }))
                    }
                )
            }
            StudioSectionCard(
                title = "Сезон",
                summary = state.animeSeason?.let(::seasonRuLabel) ?: "Любой",
                icon = Icons.Filled.Schedule,
                expanded = expandedSection == StudioSection.SEASON,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.SEASON) null else StudioSection.SEASON
                }
            ) {
                StudioPillRow(
                    options = listOf("" to "Любой") +
                        recentSeasonKeys(4).map { it to seasonRuLabel(it) },
                    selected = state.animeSeason.orEmpty(),
                    onSelect = { value ->
                        onStateChange(state.copy(animeSeason = value.ifEmpty { null }))
                    }
                )
                Spacer(modifier = Modifier.height(4.dp))
                StudioPillRow(
                    options = listOf(
                        currentYear.toString() to currentYear.toString(),
                        (currentYear - 1).toString() to (currentYear - 1).toString(),
                        (currentYear - 2).toString() to (currentYear - 2).toString()
                    ),
                    selected = state.animeSeason.orEmpty(),
                    onSelect = { value ->
                        onStateChange(state.copy(animeSeason = value.ifEmpty { null }))
                    }
                )
            }
        } else {
            StudioSectionCard(
                title = "Тип контента",
                summary = filmTypeLabel(state.selectedType),
                icon = Icons.Filled.Movie,
                expanded = expandedSection == StudioSection.TYPE,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.TYPE) null else StudioSection.TYPE
                }
            ) {
                StudioPillRow(
                    options = listOf(
                        "ALL" to "Все",
                        "FILM" to "Фильмы",
                        "TV_SERIES" to "Сериалы",
                        CARTOON_CONTENT_TYPE to "Мультфильмы"
                    ),
                    selected = state.selectedType,
                    onSelect = { value ->
                        onStateChange(state.copy(selectedType = value))
                    }
                )
            }
        }

        StudioSectionCard(
            title = if (isAnime) "Оценка" else "Рейтинг",
            summary = (if (isAnime) state.animeScoreFrom else state.ratingFrom)
                ?.let { "от $it" } ?: "Любой",
            icon = Icons.Rounded.Star,
            expanded = expandedSection == StudioSection.RATING,
            onToggle = {
                expandedSection = if (expandedSection == StudioSection.RATING) null else StudioSection.RATING
            }
        ) {
            StudioScoreSlider(
                isAnime = isAnime,
                state = state,
                onStateChange = onStateChange
            )
        }

        if (isAnime) {
            StudioSectionCard(
                title = "Возраст",
                summary = state.animeRating?.let(::animeAgeLabel) ?: "Все",
                icon = Icons.Filled.Person,
                expanded = expandedSection == StudioSection.AGE,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.AGE) null else StudioSection.AGE
                }
            ) {
                StudioPillRow(
                    options = listOf(
                        "" to "Все",
                        "g" to "0+",
                        "pg" to "6+",
                        "pg_13" to "13+",
                        "r" to "17+",
                        "r_plus" to "18+"
                    ),
                    selected = state.animeRating.orEmpty(),
                    onSelect = { value ->
                        onStateChange(state.copy(animeRating = value.ifEmpty { null }))
                    }
                )
            }
        } else {
            StudioSectionCard(
                title = "Страна",
                summary = state.selectedCountryId?.let { id ->
                    countries.firstOrNull { it.id == id }?.country
                } ?: "Любая",
                icon = Icons.Filled.Public,
                expanded = expandedSection == StudioSection.COUNTRY,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.COUNTRY) {
                        null
                    } else {
                        StudioSection.COUNTRY
                    }
                }
            ) {
                StudioSearchField(
                    value = countryQuery,
                    onValueChange = { countryQuery = it },
                    placeholder = "Найти страну"
                )
                if (state.selectedCountryId != null) {
                    Text(
                        text = "Все страны",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onStateChange(state.copy(selectedCountryId = null)) }
                            .padding(horizontal = 2.dp, vertical = 2.dp)
                    )
                }
                StudioTileGrid(
                    tiles = filteredCountries.map { country ->
                        StudioTileData(
                            id = country.id,
                            label = country.country.orEmpty(),
                            badge = country.country.orEmpty().take(2).uppercase()
                        )
                    },
                    selectedIds = setOfNotNull(state.selectedCountryId),
                    onToggle = { id ->
                        onStateChange(
                            state.copy(
                                selectedCountryId = if (state.selectedCountryId == id) null else id
                            )
                        )
                    }
                )
            }

            StudioSectionCard(
                title = "Годы",
                summary = yearSummary(state.yearFrom, state.yearTo),
                icon = Icons.Filled.Schedule,
                expanded = expandedSection == StudioSection.YEAR,
                onToggle = {
                    expandedSection = if (expandedSection == StudioSection.YEAR) null else StudioSection.YEAR
                }
            ) {
                StudioYearPresets(
                    currentYear = currentYear,
                    state = state,
                    onStateChange = onStateChange
                )
                StudioYearRange(
                    currentYear = currentYear,
                    state = state,
                    onStateChange = onStateChange
                )
            }
        }
    }
}

@Composable
internal fun StudioSectionCard(
    title: String,
    summary: String,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onToggle)
    ) {
        Column(modifier = Modifier.animateContentSize()) {
            Row(
                modifier = Modifier.padding(13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp
                    else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "Свернуть" else "Развернуть",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(start = 13.dp, end = 13.dp, bottom = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    content()
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StudioPillRow(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        options.forEach { (value, label) ->
            FilterChip(
                selected = selected == value,
                onClick = { onSelect(value) },
                label = {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1
                    )
                }
            )
        }
    }
}

@Composable
private fun StudioScoreSlider(
    isAnime: Boolean,
    state: SearchFilterState,
    onStateChange: (SearchFilterState) -> Unit
) {
    val selected = if (isAnime) state.animeScoreFrom else state.ratingFrom
    val starInteraction = remember { MutableInteractionSource() }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = selected?.let { "от $it" } ?: "Любой",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = if (selected != null) QuickGold else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (selected != null) {
                Icon(
                    imageVector = Icons.Rounded.Star,
                    contentDescription = null,
                    tint = QuickGold,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Slider(
            value = (selected ?: 0).toFloat(),
            onValueChange = { value ->
                val score = value.toInt()
                onStateChange(
                    if (isAnime) state.copy(animeScoreFrom = score.takeIf { it > 0 })
                    else state.copy(ratingFrom = score.takeIf { it > 0 })
                )
            },
            valueRange = 0f..9f,
            steps = 8,
            interactionSource = starInteraction,
            thumb = {
                SliderDefaults.Thumb(
                    interactionSource = starInteraction,
                    thumbSize = DpSize(6.dp, 16.dp)
                )
            },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("0", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("5", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("9", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StudioYearPresets(
    currentYear: Int,
    state: SearchFilterState,
    onStateChange: (SearchFilterState) -> Unit
) {
    val active = when {
        state.yearFrom == null && state.yearTo == null -> "all"
        state.yearFrom == 2020 && state.yearTo == null -> "2020"
        state.yearFrom == 2010 && state.yearTo == 2019 -> "2010"
        state.yearFrom == 2000 && state.yearTo == 2009 -> "2000"
        state.yearFrom == null && state.yearTo == 1999 -> "classic"
        else -> ""
    }
    StudioPillRow(
        options = listOf(
            "all" to "Все",
            "2020" to "2020-е",
            "2010" to "2010-е",
            "2000" to "2000-е",
            "classic" to "Классика"
        ),
        selected = active,
        onSelect = { value ->
            onStateChange(
                when (value) {
                    "2020" -> state.copy(yearFrom = 2020, yearTo = null)
                    "2010" -> state.copy(yearFrom = 2010, yearTo = 2019)
                    "2000" -> state.copy(yearFrom = 2000, yearTo = 2009)
                    "classic" -> state.copy(yearFrom = null, yearTo = 1999)
                    else -> state.copy(yearFrom = null, yearTo = null)
                }
            )
        }
    )
}

@Composable
private fun StudioYearRange(
    currentYear: Int,
    state: SearchFilterState,
    onStateChange: (SearchFilterState) -> Unit
) {
    val from = (state.yearFrom ?: 1980).toFloat()
    val to = (state.yearTo ?: currentYear).toFloat()
    val startInteraction = remember { MutableInteractionSource() }
    val endInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Годы выпуска",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = yearSummary(state.yearFrom, state.yearTo),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
    }
    RangeSlider(
        value = from..to,
        onValueChange = { range: ClosedFloatingPointRange<Float> ->
            onStateChange(
                state.copy(
                    yearFrom = if (range.start <= 1980f) null else range.start.toInt(),
                    yearTo = if (range.endInclusive >= currentYear.toFloat()) null
                    else range.endInclusive.toInt()
                )
            )
        },
        valueRange = 1980f..currentYear.toFloat(),
        // Непрерывный трек без частокола точек: значение всё равно приводим к году.
        steps = 0,
        startInteractionSource = startInteraction,
        endInteractionSource = endInteraction,
        startThumb = {
            SliderDefaults.Thumb(
                interactionSource = startInteraction,
                thumbSize = DpSize(6.dp, 16.dp)
            )
        },
        endThumb = {
            SliderDefaults.Thumb(
                interactionSource = endInteraction,
                thumbSize = DpSize(6.dp, 16.dp)
            )
        },
        modifier = Modifier.fillMaxWidth()
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text("1980", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("1990", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("2000", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("2010", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("2020", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("$currentYear", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StudioSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(17.dp)
            )
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (value.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Очистить",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(17.dp)
                        .clickable { onValueChange("") }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StudioTileGrid(
    tiles: List<StudioTileData>,
    selectedIds: Set<Int>,
    onToggle: (Int) -> Unit,
    columns: Int = 2
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.chunked(columns).forEach { rowTiles ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowTiles.forEach { tile ->
                    StudioTile(
                        tile = tile,
                        selected = tile.id in selectedIds,
                        onClick = { onToggle(tile.id) },
                        modifier = Modifier.weight(1f)
                    )
                }
                repeat(columns - rowTiles.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun StudioTile(
    tile: StudioTileData,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Выбор плитки — обычный Material-контейнер темы, без градиента.
    val container = if (selected) MaterialTheme.colorScheme.secondaryContainer
    else MaterialTheme.colorScheme.surfaceContainer
    val content = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
    else MaterialTheme.colorScheme.onSurface
    Box(
        modifier = modifier
            .height(68.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(container)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 10.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (selected) content.copy(alpha = 0.12f)
                            else MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (tile.icon != null) {
                        Icon(
                            imageVector = tile.icon,
                            contentDescription = null,
                            tint = if (selected) content else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    } else if (!tile.badge.isNullOrBlank()) {
                        Text(
                            text = tile.badge,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) content else MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                if (selected) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = content,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
            Text(
                text = tile.label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun yearSummary(yearFrom: Int?, yearTo: Int?): String = when {
    yearFrom != null && yearTo != null -> "$yearFrom — $yearTo"
    yearFrom != null -> "с $yearFrom"
    yearTo != null -> "до $yearTo"
    else -> "Все"
}

private fun recentSeasonKeys(count: Int): List<String> {
    val calendar = Calendar.getInstance()
    var year = calendar.get(Calendar.YEAR)
    var quarter = when (calendar.get(Calendar.MONTH)) {
        0, 1, 2 -> 0
        3, 4, 5 -> 1
        6, 7, 8 -> 2
        else -> 3
    }
    val names = listOf("winter", "spring", "summer", "fall")
    return (0 until count).map { offset ->
        var q = quarter - offset
        var y = year
        while (q < 0) {
            q += 4
            y -= 1
        }
        "${names[q]}_$y"
    }
}
