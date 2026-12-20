package hd.kinoshka.app.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import hd.kinoshka.app.ui.components.AdaptiveSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import hd.kinoshka.app.ui.tv.rememberTvLayout
import hd.kinoshka.app.ui.tv.tvFocusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.SmartDisplay
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.local.AppThemeMode
import hd.kinoshka.app.data.local.FilmTileSize
import hd.kinoshka.app.data.source.HdrezkaApi
import hd.kinoshka.app.data.source.RutrackerResolver
import kotlinx.coroutines.launch

/**
 * Настройки и «О приложении» — общие для Android и desktop (переехали из app-модуля в рамках
 * TV-дизайна: обе страницы нужны на больших экранах). Платформенные вещи приходят параметрами:
 * [showDebugSettings] (BuildConfig.DEBUG), [appVersion]/[appPackage] (BuildConfig) и
 * [onReportProblem] (сбор diagnostics — только на Android).
 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    selectedThemeMode: AppThemeMode,
    hideRussianContent: Boolean,
    selectedDiscoverTileSize: FilmTileSize,
    selectedLibraryTileSize: FilmTileSize,
    selectedShowFpsCounter: Boolean,
    fastEpisodeLaunch: Boolean = false,
    onFastEpisodeLaunchChanged: ((Boolean) -> Unit)? = null,
    autoPlayNextEpisode: Boolean = true,
    onAutoPlayNextEpisodeChanged: ((Boolean) -> Unit)? = null,
    autoResumePlayback: Boolean = false,
    onAutoResumePlaybackChanged: ((Boolean) -> Unit)? = null,
    onThemeModeSelected: (AppThemeMode) -> Unit,
    onHideRussianChanged: (Boolean) -> Unit,
    onShowFpsCounterChanged: (Boolean) -> Unit,
    showDebugSettings: Boolean = false,
    // Настройки плеера mpvEx есть только на Android: их UI живёт в app-модуле, desktop-плеер их не читает.
    onOpenPlayerSettings: (() -> Unit)? = null,
    // «О приложении» живёт внутри настроек (раньше — отдельный пункт меню).
    onOpenAbout: (() -> Unit)? = null,
    // Управление источниками живёт на отдельной странице.
    onOpenSources: (() -> Unit)? = null,
    // Домашний медиасервер Jellyfin (только Android: экран живёт в app-модуле;
    // null — строка скрыта, как на desktop).
    onOpenJellyfin: (() -> Unit)? = null,
    // Память и хранилище (только Android: замеры и очистка живут в app-модуле;
    // null — строка скрыта, как на desktop).
    onOpenStorage: (() -> Unit)? = null,
    // Управление нижней пилюлей (порядок/видимость вкладок, вибрация).
    // null — строка скрыта.
    onOpenNavMenu: (() -> Unit)? = null,
    // Страницы разделов: размер плиток и вид сетки. null — строка скрыта.
    onOpenOverview: (() -> Unit)? = null,
    onOpenLibrary: (() -> Unit)? = null,
    // Иконки строк как в пилюле: Android inject'ит drawable-глифы,
    // без инъекции (desktop) — material-фолбэк. null — фолбэк.
    overviewIconContent: (@Composable () -> Unit)? = null,
    libraryIconContent: (@Composable () -> Unit)? = null,
    // Прокси для блокируемых провайдером хостов (Rutracker/Rutor): значение,
    // сохранение и проверка — на платформе. null-колбэк — строка скрыта (desktop).
    proxyUrl: String = "",
    onProxyUrlChanged: ((String) -> Unit)? = null,
    onCheckProxy: (suspend (String) -> Pair<Boolean, String>)? = null,
    // Страница прокси в стиле Telegram («Настройки прокси» + «Прокси-сервер»).
    // Если задан — строка открывает страницу, окно-диалог больше не используется.
    onOpenProxy: (() -> Unit)? = null,
    // Зеркало Rutracker: null — авто, иначе один из RutrackerResolver.MIRRORS.
    rutrackerMirror: String? = null,
    onRutrackerMirrorChanged: ((String?) -> Unit)? = null,
    // Зеркало HDRezka: null — авто, иначе известное или своё зеркало.
    hdrezkaMirror: String? = null,
    onHdrezkaMirrorChanged: ((String?) -> Unit)? = null
) {
    var showThemePicker by remember { mutableStateOf(false) }
    var showProxyDialog by remember { mutableStateOf(false) }
    var showMirrorPicker by remember { mutableStateOf(false) }
    var showHdrezkaMirrorPicker by remember { mutableStateOf(false) }
    var showHdrezkaCustomMirror by remember { mutableStateOf(false) }

    // Шапка-пилюля парит поверх контента без подложки: список уходит под неё,
    // обрезка видна только за самой пилюлей, глухих полос нет.
    // Секции собираются в список: на телефоне — один столбик, на ТВ —
    // по две карточки в ряд на всю ширину экрана.
    val sections: List<@Composable () -> Unit> = buildList {
        add({
            KinoSettingsSectionHeader("Внешний вид")
            KinoSettingsCard {
                KinoSettingsRow(
                    title = "Тема",
                    summary = selectedThemeMode.toSettingsLabel(),
                    icon = Icons.Outlined.Palette,
                    onClick = { showThemePicker = true }
                )
                if (onOpenOverview != null) {
                    KinoSettingsDivider()
                    KinoSettingsRow(
                        title = "Обзор",
                        summary = "Размер плиток: ${selectedDiscoverTileSize.toSettingsLabel()}",
                        icon = if (overviewIconContent == null) Icons.Outlined.Explore else null,
                        iconContent = overviewIconContent,
                        onClick = onOpenOverview
                    )
                }
                if (onOpenLibrary != null) {
                    KinoSettingsDivider()
                    KinoSettingsRow(
                        title = "Библиотека",
                        summary = "Размер плиток, вкладки и их порядок",
                        icon = if (libraryIconContent == null) LibraryShelfIcon else null,
                        iconContent = libraryIconContent,
                        onClick = onOpenLibrary
                    )
                }
                if (onOpenNavMenu != null) {
                    KinoSettingsDivider()
                    KinoSettingsRow(
                        title = "Навигационное меню",
                        summary = "Вкладки пилюли: порядок, видимость, вибрация",
                        icon = Icons.Outlined.Menu,
                        onClick = onOpenNavMenu
                    )
                }
            }
        })
        if (onOpenPlayerSettings != null || onOpenSources != null || onOpenJellyfin != null ||
            onFastEpisodeLaunchChanged != null || onAutoPlayNextEpisodeChanged != null
        ) {
            add({
                KinoSettingsSectionHeader("Плеер")
                KinoSettingsCard {
                    if (onOpenPlayerSettings != null) {
                        KinoSettingsRow(
                            title = "Настройки плеера",
                            summary = "Скорость, звук, видео, субтитры, сеть",
                            icon = Icons.Outlined.Tune,
                            onClick = onOpenPlayerSettings
                        )
                    }
                    if (onOpenSources != null) {
                        if (onOpenPlayerSettings != null) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Источники видео",
                            summary = "Фильмы, аниме и 18+: вкл/выкл и проверка",
                            icon = Icons.Outlined.VideoLibrary,
                            onClick = onOpenSources
                        )
                    }
                    if (onOpenJellyfin != null) {
                        if (onOpenPlayerSettings != null || onOpenSources != null) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Jellyfin",
                            summary = "Домашний медиасервер",
                            icon = Icons.Outlined.Public,
                            onClick = onOpenJellyfin
                        )
                    }
                    if (onAutoPlayNextEpisodeChanged != null) {
                        if (onOpenPlayerSettings != null || onOpenSources != null || onOpenJellyfin != null) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Продолжать серии автоматически",
                            summary = if (autoPlayNextEpisode) {
                                "Следующая серия включается сама после окончания текущей"
                            } else {
                                "После серии появится плашка «Продолжить с N»"
                            },
                            icon = Icons.Outlined.SkipNext,
                            trailing = {
                                Switch(
                                    checked = autoPlayNextEpisode,
                                    onCheckedChange = onAutoPlayNextEpisodeChanged
                                )
                            }
                        )
                    }
                    if (onFastEpisodeLaunchChanged != null) {
                        if (onOpenPlayerSettings != null || onOpenSources != null ||
                            onOpenJellyfin != null || onAutoPlayNextEpisodeChanged != null
                        ) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Быстрый запуск серий (экспериментально)",
                            summary = "Тап по серии сразу играет её с любимой озвучкой и источником",
                            icon = Icons.Outlined.Speed,
                            trailing = {
                                Switch(
                                    checked = fastEpisodeLaunch,
                                    onCheckedChange = onFastEpisodeLaunchChanged
                                )
                            }
                        )
                    }
                    if (onAutoResumePlaybackChanged != null) {
                        if (onOpenPlayerSettings != null || onOpenSources != null ||
                            onOpenJellyfin != null || onAutoPlayNextEpisodeChanged != null ||
                            onFastEpisodeLaunchChanged != null
                        ) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Продолжать с места остановки",
                            summary = if (autoResumePlayback) {
                                "Плеер сразу перематывает на сохранённую позицию"
                            } else {
                                "При запуске появится плашка «Продолжить с ...»"
                            },
                            icon = Icons.Outlined.PlayArrow,
                            trailing = {
                                Switch(
                                    checked = autoResumePlayback,
                                    onCheckedChange = onAutoResumePlaybackChanged
                                )
                            }
                        )
                    }
                }
            })
        }
        if (onProxyUrlChanged != null || onOpenProxy != null ||
            onRutrackerMirrorChanged != null || onHdrezkaMirrorChanged != null
        ) {
            add({
                KinoSettingsSectionHeader("Сеть")
                KinoSettingsCard {
                    if (onProxyUrlChanged != null || onOpenProxy != null) {
                        KinoSettingsRow(
                            title = "Прокси",
                            summary = if (proxyUrl.isBlank()) {
                                "Выключен — включить, если Rutracker недоступен"
                            } else {
                                "Включён: ${proxyShortLabel(proxyUrl)}"
                            },
                            icon = Icons.Outlined.VpnKey,
                            onClick = {
                                if (onOpenProxy != null) onOpenProxy()
                                else showProxyDialog = true
                            }
                        )
                    }
                    if (onRutrackerMirrorChanged != null) {
                        if (onProxyUrlChanged != null || onOpenProxy != null) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Зеркало Rutracker",
                            summary = rutrackerMirrorLabel(rutrackerMirror),
                            icon = Icons.Outlined.Public,
                            onClick = { showMirrorPicker = true }
                        )
                    }
                    if (onHdrezkaMirrorChanged != null) {
                        if (onProxyUrlChanged != null || onOpenProxy != null ||
                            onRutrackerMirrorChanged != null
                        ) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Зеркало HDRezka",
                            summary = hdrezkaMirrorLabel(hdrezkaMirror),
                            icon = Icons.Outlined.Public,
                            onClick = { showHdrezkaMirrorPicker = true }
                        )
                    }
                }
            })
        }
        add({
            KinoSettingsSectionHeader("Фильтры и отладка")
            KinoSettingsCard {
                KinoSettingsRow(
                    title = "Скрывать российские фильмы/сериалы",
                    summary = "Фильтр применяется к обзору и библиотеке",
                    icon = Icons.Outlined.VisibilityOff,
                    trailing = {
                        Switch(checked = hideRussianContent, onCheckedChange = onHideRussianChanged)
                    }
                )
                if (showDebugSettings) {
                    KinoSettingsDivider()
                    KinoSettingsRow(
                        title = "Показывать FPS",
                        summary = "Счётчик кадров поверх главного экрана (только debug)",
                        icon = Icons.Outlined.Speed,
                        trailing = {
                            Switch(checked = selectedShowFpsCounter, onCheckedChange = onShowFpsCounterChanged)
                        }
                    )
                }
            }
        })
        if (onOpenAbout != null || onOpenStorage != null) {
            add({
                KinoSettingsSectionHeader("Приложение")
                KinoSettingsCard {
                    if (onOpenStorage != null) {
                        KinoSettingsRow(
                            title = "Память и хранилище",
                            summary = "Размер кэша, очистка, загрузки",
                            icon = Icons.Outlined.Storage,
                            onClick = onOpenStorage
                        )
                    }
                    if (onOpenAbout != null) {
                        if (onOpenStorage != null) KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "О приложении",
                            summary = "Версия, обновления и полезные ссылки",
                            icon = Icons.Outlined.Info,
                            onClick = onOpenAbout
                        )
                    }
                }
            })
        }
    }

    PinnedHeaderPage(
        title = "Настройки",
        subtitle = "Внешний вид, сеть и библиотека",
        onBack = onBack
    ) { topPad ->
        if (rememberTvLayout()) {
            // Две независимые колонки, а не пары «строка за строкой»: секции
            // разной высоты больше не оставляют пустые полосы и распределены
            // равномерно (Внешний вид + Сеть слева, Плеер + Фильтры + О приложении справа).
            val leftSections = sections.filterIndexed { index, _ -> index == 0 || index == 2 }
            val rightSections = sections.filterIndexed { index, _ -> index == 1 || index == 3 || index == 4 }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = topPad, start = 24.dp, end = 24.dp, bottom = 24.dp),
            ) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            leftSections.forEach { section -> section() }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            rightSections.forEach { section -> section() }
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = topPad, bottom = 24.dp)
            ) {
                items(sections) { section -> section() }
            }
        }
    }

    if (showThemePicker) {
        ThemePickerBottomSheet(
            selected = selectedThemeMode,
            onSelect = onThemeModeSelected,
            onDismiss = { showThemePicker = false }
        )
    }

    if (showProxyDialog && onProxyUrlChanged != null) {
        ProxySettingsDialog(
            initial = proxyUrl,
            onDismiss = { showProxyDialog = false },
            onSave = { value ->
                onProxyUrlChanged(value)
                showProxyDialog = false
            },
            onCheck = onCheckProxy
        )
    }
    if (showMirrorPicker && onRutrackerMirrorChanged != null) {
        RutrackerMirrorDialog(
            selected = rutrackerMirror,
            onSelect = { value ->
                onRutrackerMirrorChanged(value)
                showMirrorPicker = false
            },
            onDismiss = { showMirrorPicker = false }
        )
    }
    if (showHdrezkaMirrorPicker && onHdrezkaMirrorChanged != null) {
        HdrezkaMirrorDialog(
            selected = hdrezkaMirror,
            onSelect = { value ->
                onHdrezkaMirrorChanged(value)
                showHdrezkaMirrorPicker = false
            },
            onCustom = {
                showHdrezkaMirrorPicker = false
                showHdrezkaCustomMirror = true
            },
            onDismiss = { showHdrezkaMirrorPicker = false }
        )
    }
    if (showHdrezkaCustomMirror && onHdrezkaMirrorChanged != null) {
        CustomMirrorDialog(
            initial = hdrezkaMirror.orEmpty(),
            onSave = { value ->
                onHdrezkaMirrorChanged(value)
                showHdrezkaCustomMirror = false
            },
            onDismiss = { showHdrezkaCustomMirror = false }
        )
    }
}

/** Короткая подпись прокси без кредов: `http://user:pass@host:port` → `host:port`. */
private fun proxyShortLabel(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return trimmed.substringAfter("://", trimmed).substringAfterLast('@').substringBefore('/')
}

private fun rutrackerMirrorLabel(value: String?): String = when (value) {
    null -> "Авто (последнее рабочее зеркало)"
    "https://rutracker.org" -> "rutracker.org"
    "https://rutracker.net" -> "rutracker.net"
    else -> value
}

@Composable
private fun RutrackerMirrorDialog(
    selected: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf<String?>(null) + RutrackerResolver.MIRRORS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Зеркало Rutracker") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Если rutracker.org зависает на проверке Cloudflare, выберите .net. " +
                        "Вход и поиск раздач пойдут через выбранное зеркало.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(androidx.compose.ui.Modifier.height(8.dp))
                options.forEach { value ->
                    Row(
                        modifier = androidx.compose.ui.Modifier
                            .fillMaxWidth()
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                            .clickable { onSelect(value) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selected == value, onClick = { onSelect(value) })
                        Text(
                            text = rutrackerMirrorLabel(value),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        }
    )
}

private fun hdrezkaMirrorLabel(value: String?): String =
    if (value == null) "Авто (перебор зеркал)"
    else value.removePrefix("https://").removePrefix("http://").trimEnd('/')

@Composable
private fun HdrezkaMirrorDialog(
    selected: String?,
    onSelect: (String?) -> Unit,
    onCustom: () -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf<String?>(null) + HdrezkaApi.MIRRORS
    val customSelected = selected != null && selected !in HdrezkaApi.MIRRORS
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Зеркало HDRezka") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "Авто перебирает зеркала по порядку. Если ни одно не отвечает, " +
                        "выберите рабочее или добавьте своё.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(androidx.compose.ui.Modifier.height(6.dp))
                options.forEach { value ->
                    Row(
                        modifier = androidx.compose.ui.Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelect(value) }
                            .padding(vertical = 6.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selected == value, onClick = { onSelect(value) })
                        Text(
                            text = hdrezkaMirrorLabel(value),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
                Row(
                    modifier = androidx.compose.ui.Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onCustom)
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = customSelected, onClick = onCustom)
                    Text(
                        text = if (customSelected) "Своё: ${hdrezkaMirrorLabel(selected)}"
                        else "Своё зеркало…",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        }
    )
}

@Composable
private fun CustomMirrorDialog(
    initial: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var draft by remember { mutableStateOf(initial) }
    val valid = draft.trim().startsWith("http://") || draft.trim().startsWith("https://")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Своё зеркало HDRezka") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Вставьте адрес зеркала, например https://hdrezka.ag",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    label = { Text("https://…") }
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(draft.trim().trimEnd('/')) },
                enabled = valid
            ) { Text("Сохранить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

@Composable
private fun ProxySettingsDialog(
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onCheck: (suspend (String) -> Pair<Boolean, String>)?
) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(initial) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusOk by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!checking) onDismiss() },
        title = { Text("Прокси") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Для источников, которые режет провайдер (Rutracker, Rutor): их трафик пойдёт " +
                        "через прокси, остальное — напрямую. Подойдёт и локальный прокси " +
                        "от v2rayNG / NekoBox / Orbot.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it; status = null },
                    label = { Text("Адрес прокси") },
                    placeholder = { Text("socks5://127.0.0.1:1080") },
                    singleLine = true,
                    enabled = !checking,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "http://host:port, https://…, socks5://host:port или host:port, " +
                        "можно с user:pass@. Пусто — прокси выключен.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                status?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusOk) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error
                    )
                }
                if (checking) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(draft.trim()) },
                enabled = !checking
            ) { Text("Сохранить") }
        },
        dismissButton = {
            if (onCheck != null) {
                TextButton(
                    onClick = {
                        checking = true
                        status = null
                        val value = draft.trim()
                        scope.launch {
                            val (ok, text) = runCatching { onCheck(value) }
                                .getOrElse { false to "Ошибка проверки: ${it.message}" }
                            status = text
                            statusOk = ok
                            checking = false
                        }
                    },
                    enabled = !checking
                ) { Text("Проверить") }
            }
            TextButton(
                onClick = onDismiss,
                enabled = !checking
            ) { Text("Отмена") }
        }
    )
}

/**
 * Строка использования хранилища для секции «Память и хранилище».
 * [key] — ключ категории (см. StorageUsageManager в app-модуле),
 * [destructive] — удаление необратимо (загрузки, история) → спрашиваем подтверждение.
 */
data class StorageUsageRow(
    val key: String,
    val title: String,
    val bytes: Long,
    val destructive: Boolean = false
)

/** Лимиты из секции «Память и хранилище» (хранятся в kinoshka_app_settings). */
data class StorageLimits(
    val imageLimitMb: Int,
    val retentionDays: Int,
    /** 0 = бессрочно. */
    val autoCleanup: Boolean,
    /** Доступные ступени слайдера лимита (МБ), по возрастанию. */
    val imageOptions: List<Int> = listOf(32, 80, 150)
)

fun formatStorageBytes(bytes: Long): String {
    if (bytes <= 0) return "0 Б"
    val kb = bytes / 1024.0
    if (kb < 1024) return if (bytes < 1024) "$bytes Б" else "%.1f КБ".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f МБ".format(mb)
    return "%.2f ГБ".format(mb / 1024.0)
}

/** Один сегмент кольцевой диаграммы хранилища. */
private data class StorageDonutSegment(
    val key: String,
    val title: String,
    val bytes: Long,
    val color: androidx.compose.ui.graphics.Color
)

/** Фиксированная палитра диаграммы и точек строк (как в Telegram). */
private fun storagePalette(): List<androidx.compose.ui.graphics.Color> = listOf(
    androidx.compose.ui.graphics.Color(0xFF5EA3F7),
    androidx.compose.ui.graphics.Color(0xFF3BC5C3),
    androidx.compose.ui.graphics.Color(0xFF4A7FD4),
    androidx.compose.ui.graphics.Color(0xFFF2994A),
    androidx.compose.ui.graphics.Color(0xFFF2C94C),
    androidx.compose.ui.graphics.Color(0xFF9AA4B2)
)

private fun storageShareText(bytes: Long, total: Long): String {
    if (total <= 0 || bytes <= 0) return "0%"
    val percent = bytes * 100.0 / total
    if (percent < 1.0) return "<1%"
    return "${Math.round(percent)}%"
}

/** Центр диаграммы всегда в МБ (не прыгает в КБ/Б при снятии галочек). */
private fun formatStorageCenterMb(bytes: Long): String {
    val mb = bytes.coerceAtLeast(0L) / 1024.0 / 1024.0
    return "%.1f".format(mb)
}

/**
 * Содержимое страницы «Память и хранилище» в стиле Telegram: кольцевая диаграмма
 * с долями сверху, строки разделов с размером, большая кнопка очистки кэша,
 * ниже — автоудаление временных файлов и лимит кэша картинок.
 */
@Composable
fun StorageSectionCard(
    rows: List<StorageUsageRow>,
    limits: StorageLimits?,
    clearingKeys: Set<String>,
    onClearSelected: (List<String>) -> Unit,
    onImageLimitSelected: (Int) -> Unit,
    onRetentionSelected: (Int) -> Unit,
    onAutoCleanupChanged: (Boolean) -> Unit
) {
    var confirmDestructive by remember { mutableStateOf(false) }
    var otherExpanded by remember { mutableStateOf(false) }
    // Выбранные для очистки разделы (как чекбоксы в Telegram). Дефолт — всё неудаляемое
    // ненулевое; после обновлений сбрасываем обнулившиеся ключи, остальное живёт дальше.
    var selection by remember { mutableStateOf<Set<String>?>(null) }
    val busy = clearingKeys.isNotEmpty()
    LaunchedEffect(rows) {
        val alive = rows.filter { it.bytes > 0 }.map { it.key }.toSet()
        selection = selection?.intersect(alive)
            ?: rows.filter { !it.destructive && it.bytes > 0 }.map { it.key }.toSet()
    }
    val selected = selection.orEmpty()
    val selectedBytes = rows.filter { it.key in selected }.sumOf { it.bytes }
    val destructiveSelected = rows.filter { it.key in selected && it.destructive }
    val total = rows.sumOf { it.bytes }
    val sorted = rows.filter { it.bytes > 0 }.sortedByDescending { it.bytes }
    val top = sorted.take(4)
    val rest = sorted.drop(4)
    // Нулевые разделы в диаграмму не попадают, но в списке показываем все —
    // иначе пункты пропадают со страницы без объяснений.
    val zeroRows = rows.filter { it.bytes <= 0 }
    val restBytes = rest.sumOf { it.bytes }
    val palette = storagePalette()
    val rowColors = buildMap<String, androidx.compose.ui.graphics.Color> {
        top.forEachIndexed { index, row -> put(row.key, palette[index % palette.size]) }
        rest.forEachIndexed { index, row -> put(row.key, palette[(top.size + index) % palette.size]) }
    }
    val segments = buildList {
        // В диаграмме — только выбранное; цвета стабильны по общему рангу.
        val selTop = top.filter { it.key in selected }
        val selRestBytes = rest.filter { it.key in selected }.sumOf { it.bytes }
        selTop.forEach { row ->
            add(StorageDonutSegment(row.key, row.title, row.bytes, rowColors[row.key] ?: palette.first()))
        }
        if (selRestBytes > 0) {
            add(StorageDonutSegment("other", "Другое", selRestBytes, palette[selTop.size % palette.size]))
        }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        StorageDonut(
            segments = segments,
            totalBytes = total,
            centerBytes = selectedBytes,
            modifier = Modifier.fillMaxWidth().padding(top = 20.dp)
        )
        Text(
            text = "Использование памяти",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp)
        )
        Text(
            text = "Занято приложением: ${formatStorageBytes(total)}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 12.dp)
        )

        KinoSettingsCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                fun toggle(key: String) {
                    if (busy) return
                    selection = selection?.let {
                        if (it.contains(key)) it - key else it + key
                    } ?: setOf(key)
                }
                top.forEachIndexed { index, row ->
                    if (index > 0) KinoSettingsDivider()
                    StorageCategoryRow(
                        color = rowColors[row.key] ?: palette.first(),
                        title = row.title,
                        shareText = storageShareText(row.bytes, total),
                        bytesText = formatStorageBytes(row.bytes),
                        clearing = row.key in clearingKeys,
                        selected = row.key in selected,
                        onToggle = { toggle(row.key) }
                    )
                }
                if (rest.isNotEmpty()) {
                    KinoSettingsDivider()
                    StorageOtherRow(
                        bytes = restBytes,
                        total = total,
                        expanded = otherExpanded,
                        onToggle = { otherExpanded = !otherExpanded }
                    )
                    if (otherExpanded) {
                        rest.forEach { row ->
                            KinoSettingsDivider()
                            StorageCategoryRow(
                                color = rowColors[row.key] ?: palette.last(),
                                title = row.title,
                                shareText = storageShareText(row.bytes, total),
                                bytesText = formatStorageBytes(row.bytes),
                                clearing = row.key in clearingKeys,
                                selected = row.key in selected,
                                onToggle = { toggle(row.key) }
                            )
                        }
                    }
                }
                zeroRows.forEach { row ->
                    KinoSettingsDivider()
                    StorageCategoryRow(
                        color = MaterialTheme.colorScheme.outline,
                        title = row.title,
                        shareText = "0%",
                        bytesText = formatStorageBytes(row.bytes),
                        clearing = row.key in clearingKeys,
                        selected = row.key in selected,
                        onToggle = { toggle(row.key) }
                    )
                }
            }
        }

        Button(
            onClick = {
                if (destructiveSelected.isNotEmpty()) confirmDestructive = true
                else onClearSelected(selected.toList())
            },
            enabled = !busy && selectedBytes > 0,
            shape = RoundedCornerShape(26.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).height(52.dp)
        ) {
            Text("Очистить кэш ${formatStorageBytes(selectedBytes)}")
        }

        KinoSettingsSectionHeader("Автоудаление временных файлов")
        KinoSettingsCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                val currentRetention = limits?.retentionDays ?: 30
                listOf(7 to "7 дней", 30 to "30 дней", 0 to "Бессрочно").forEachIndexed { index, (days, label) ->
                    if (index > 0) KinoSettingsDivider()
                    KinoSettingsRow(
                        title = label,
                        onClick = { onRetentionSelected(days) },
                        trailing = {
                            RadioButton(
                                selected = currentRetention == days,
                                onClick = { onRetentionSelected(days) }
                            )
                        }
                    )
                }
            }
        }
        KinoSettingsSectionHeader("Максимальный размер кэша")
        KinoSettingsCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                val imageOptions = limits?.imageOptions?.takeIf { it.size >= 2 }
                    ?: listOf(32, 80, 150)
                val maxIndex = imageOptions.size - 1
                val selectedIndex = imageOptions.indexOf(limits?.imageLimitMb ?: 80).takeIf { it >= 0 } ?: 1
                Slider(
                    value = selectedIndex.toFloat(),
                    onValueChange = { onImageLimitSelected(imageOptions[Math.round(it).coerceIn(0, maxIndex)]) },
                    valueRange = 0f..maxIndex.toFloat(),
                    steps = (maxIndex - 1).coerceAtLeast(0),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    imageOptions.forEachIndexed { index, mb ->
                        Text(
                            text = "$mb МБ",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (index == selectedIndex) FontWeight.Bold else FontWeight.Normal,
                            color = if (index == selectedIndex) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
                Text(
                    text = "Кэш изображений сверх лимита подрезается. Применится после перезапуска.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
                KinoSettingsDivider(modifier = Modifier.padding(top = 12.dp))
                KinoSettingsRow(
                    title = "Автоочистка при старте",
                    summary = "Подрезать кэш до лимитов при запуске приложения",
                    trailing = {
                        Switch(
                            checked = limits?.autoCleanup ?: false,
                            onCheckedChange = onAutoCleanupChanged
                        )
                    }
                )
            }
        }
    }
    if (confirmDestructive) {
        val doomed = destructiveSelected
        AlertDialog(
            onDismissRequest = { confirmDestructive = false },
            title = { Text("Удалить выбранное?") },
            text = {
                Text(
                    buildString {
                        doomed.forEach { row ->
                            appendLine("• ${row.title} — ${formatStorageBytes(row.bytes)}")
                        }
                        if (doomed.any { it.key == "offline" }) {
                            appendLine("Все скачанные серии будут удалены с устройства.")
                        }
                        append("Освободится около ${formatStorageBytes(selectedBytes)}.")
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDestructive = false; onClearSelected(selected.toList()) }) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDestructive = false }) { Text("Отмена") }
            }
        )
    }
}

/**
 * Кольцевая диаграмма хранилища: только выбранные разделы, доли от общего объёма
 * (стабильны при переключениях), в центре — выбранное для очистки.
 * Сегменты плавно перетекают при изменениях: углы анимируются по ключу категории,
 * удалённые тают в ноль.
 */
@Composable
private fun StorageDonut(
    segments: List<StorageDonutSegment>,
    totalBytes: Long,
    centerBytes: Long,
    modifier: Modifier = Modifier
) {
    val total = totalBytes.coerceAtLeast(1L)
    val targets = remember(segments, total) {
        segments.associate { it.key to (it.bytes.toFloat() / total * 360f) }
    }
    // По одной анимации на категорию: новые вырастают из нуля, удалённые тают.
    val animatables = remember { mutableMapOf<String, Animatable<Float, AnimationVector1D>>() }
    LaunchedEffect(targets) {
        targets.forEach { (key, target) ->
            val anim = animatables.getOrPut(key) {
                Animatable(0f)
            }
            launch {
                anim.animateTo(
                    target,
                    tween(
                        durationMillis = 700,
                        easing = FastOutSlowInEasing
                    )
                )
            }
        }
        (animatables.keys - targets.keys).forEach { gone ->
            launch {
                animatables[gone]?.animateTo(
                    0f,
                    tween(
                        durationMillis = 700,
                        easing = FastOutSlowInEasing
                    )
                )
            }
        }
    }
    val drawn = remember(targets) {
        // Порядок — как в targets, затем тающие (чтобы не прыгали поверх).
        (targets.keys.toList() + animatables.keys.filter { it !in targets }).distinct()
    }
    val animatedTotal by animateFloatAsState(
        targetValue = centerBytes.toFloat(),
        animationSpec = tween(
            durationMillis = 700,
            easing = FastOutSlowInEasing
        ),
        label = "storageTotal"
    )
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        val chartSize = 160.dp
        val ringWidth = 36.dp
        Box(
            modifier = Modifier.size(chartSize),
            contentAlignment = Alignment.Center
        ) {
            val density = LocalDensity.current
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokePx = ringWidth.toPx()
                // Дуга со Stroke центрируется на окружности: без отступа внешняя
                // половина линии обрезалась краем канваса, а подписи висели на кромке.
                val arcTopLeft = Offset(strokePx / 2f, strokePx / 2f)
                val arcSize = Size(size.width - strokePx, size.height - strokePx)
                // Подложка кольца.
                drawArc(
                    color = androidx.compose.ui.graphics.Color.Gray.copy(alpha = 0.25f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = strokePx)
                )
                var startAngle = -90f
                drawn.forEach { key ->
                    val sweep = animatables[key]?.value ?: 0f
                    if (sweep > 0.5f) {
                        val gap = if (sweep > 5f) 2f else 0f
                        val color = segments.firstOrNull { it.key == key }?.color
                            ?: androidx.compose.ui.graphics.Color.Gray
                        drawArc(
                            color = color,
                            startAngle = startAngle + gap / 2f,
                            sweepAngle = sweep - gap,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = strokePx)
                        )
                    }
                    startAngle += sweep
                }
            }
            // Подписи долей поверх сегментов (только крупные, как в Telegram).
            var labelAngle = -90.0
            drawn.forEach { key ->
                val sweep = (animatables[key]?.value ?: 0f).toDouble()
                val share = sweep / 360.0
                if (share >= 0.07 && sweep > 1.0) {
                    val midRad = Math.toRadians(labelAngle + sweep / 2.0)
                    val radiusPx = with(density) { (chartSize.toPx() - ringWidth.toPx()) / 2f }
                    val dx = (radiusPx * kotlin.math.cos(midRad)).toFloat()
                    val dy = (radiusPx * kotlin.math.sin(midRad)).toFloat()
                    val label = "${Math.round(share * 100)}%"
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = androidx.compose.ui.graphics.Color.White,
                        // align(Center) уже ставит центр текста в центр диаграммы —
                        // сдвиг ровно на полярный вектор, без вычета полтекста
                        // (он и уводил все подписи вверх-влево от сегментов).
                        modifier = Modifier.align(Alignment.Center).graphicsLayer {
                            translationX = dx
                            translationY = dy
                        }
                    )
                }
                labelAngle += sweep
            }
            // Центр: выбранное для очистки, всегда в МБ (не прыгает в КБ при снятии галочек).
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = formatStorageCenterMb(animatedTotal.toLong().coerceAtLeast(0L)),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "МБ",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Строка раздела хранилища: чекбокс цвета категории, название с долей, размер справа. Тап — выбрать/снять. */
@Composable
private fun StorageCategoryRow(
    color: androidx.compose.ui.graphics.Color,
    title: String,
    shareText: String,
    bytesText: String,
    clearing: Boolean,
    selected: Boolean,
    onToggle: () -> Unit
) {
    // Плавное появление/исчезновение галочки.
    val checkProgress by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(durationMillis = 250),
        label = "storageCheck"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = checkProgress))
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 1f - checkProgress),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = null,
                tint = androidx.compose.ui.graphics.Color.White.copy(alpha = checkProgress),
                modifier = Modifier.size(15.dp).graphicsLayer {
                    val scale = 0.5f + 0.5f * checkProgress
                    scaleX = scale
                    scaleY = scale
                }
            )
        }
        Spacer(modifier = Modifier.size(10.dp))
        Text(
            text = "$title $shareText",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        if (clearing) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            Text(
                text = bytesText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** Раскрывающаяся строка «Другое»: мелкие разделы прячутся под шеврон, как в Telegram. */
@Composable
private fun StorageOtherRow(
    bytes: Long,
    total: Long,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (expanded) {
                Icons.Filled.KeyboardArrowDown
            } else {
                Icons.AutoMirrored.Filled.KeyboardArrowRight
            },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.size(10.dp))
        Text(
            text = "Другое ${storageShareText(bytes, total)}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = formatStorageBytes(bytes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

/**
 * Строка настроек для поиска на странице Профиля: тап открывает сами настройки.
 */
data class SettingsSearchEntry(
    val title: String,
    val subtitle: String,
    val keywords: String,
    /** Куда вести тап из поиска Профиля: settings, settings_overview, settings_library, nav_menu, sources... */
    val route: String = "settings"
)

/** Все строки экрана настроек, видимые при данных флагах (для поиска с Профиля). */
fun settingsSearchEntries(
    hasPlayerSettings: Boolean,
    showDebugSettings: Boolean,
    hasProxySettings: Boolean = false
): List<SettingsSearchEntry> = buildList {
    add(SettingsSearchEntry("Тема", "Внешний вид приложения", "тема тёмная светлая amoled оформление внешность", "settings"))
    add(SettingsSearchEntry("Обзор", "Размер плиток страницы", "обзор плитки размер сетка крупные мелкие", "settings_overview"))
    add(SettingsSearchEntry("Библиотека", "Размер плиток и вкладки страницы", "библиотека плитки размер сетка крупные мелкие вкладки порядок скрыть", "settings_library"))
    add(SettingsSearchEntry("Навигационное меню", "Вкладки пилюли: порядок, видимость, вибрация", "меню навигация вкладки пилюля порядок скрыть вибрация вибро тактильный", "nav_menu"))
    if (hasPlayerSettings) {
        add(SettingsSearchEntry("Настройки плеера", "Скорость, жесты, субтитры, декодер", "mpvex скорость жесты субтитры декодер сброс плеер", "player_settings"))
    }
    add(SettingsSearchEntry("Скрывать российские фильмы", "Фильтр обзора и библиотеки", "скрыть российские русские фильтр", "settings"))
    add(SettingsSearchEntry("Источники", "Включение и проверка Kodik, Turbo, VideoCDN", "источники kodik turbo videocdn collaps voidboost alloha videohub hdrezka shikimori aniliberty anilib anistar smarthard хентай фильмы сериалы мультфильмы аниме проверка вкл выкл", "sources"))
    add(SettingsSearchEntry("Быстрый запуск серий", "Экспериментально: тап по серии сразу играет", "быстрый запуск серии серия экспериментально пикер запуск сразу play", "settings"))
    if (hasProxySettings) {
        add(SettingsSearchEntry("Прокси", "Доступ к Rutracker и Rutor при блокировке", "прокси proxy socks впн vpn блокировка рутрекер рутор rutracker rutor обход недоступен сеть", "proxy"))
        add(SettingsSearchEntry("Зеркало Rutracker", "org/net — если .org зависает", "зеркало rutracker org net домен зеркало rutracker.org rutracker.net", "settings"))
    }
    if (showDebugSettings) {
        add(SettingsSearchEntry("Показывать FPS", "Счётчик кадров (только debug)", "fps кадры счётчик отладка debug", "settings"))
    }
    add(SettingsSearchEntry("Память и хранилище", "Размер кэша, очистка, загрузки", "память хранилище кэш cache очистить загрузки вес размер лимит telegram", "storage"))
    add(SettingsSearchEntry("О приложении", "Версия, обновления и ссылки", "о приложении версия обновление github telegram шикимори", "about"))
}

/**
 * Совпадение поискового запроса: все слова запроса должны встретиться
 * хотя бы в одном из полей. Пустой запрос совпадает со всем.
 */
fun matchesSearchQuery(query: String, vararg fields: String): Boolean {
    val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return true
    val haystacks = fields.map { it.lowercase() }
    return tokens.all { token -> haystacks.any { it.contains(token) } }
}

@Composable
fun AboutScreen(
    onBack: () -> Unit,
    updateStatusText: String,
    isUpdateCheckRunning: Boolean,
    onCheckUpdates: () -> Unit,
    /** Тег уже найденного обновления; null — кнопки «Скачать» нет. */
    updateAvailableTag: String? = null,
    onDownloadUpdate: (() -> Unit)? = null,
    betaUpdatesEnabled: Boolean = false,
    onBetaUpdatesChanged: ((Boolean) -> Unit)? = null,
    onOpenGithub: () -> Unit,
    onOpenTelegram: () -> Unit,
    onOpen4Pda: (() -> Unit)? = null,
    onOpenShikimori: () -> Unit,
    appVersion: String,
    appVersionCode: Int? = null,
    appPackage: String? = null,
    onReportProblem: (() -> Unit)? = null,
    // Настоящая иконка приложения в круге (Android передаёт лаунчер-иконку);
    // null — запасной SmartDisplay (desktop без ресурса иконки).
    appIcon: (@Composable () -> Unit)? = null
) {
    val isUpdateAvailable = updateStatusText.contains("Доступна", ignoreCase = true)
    val statusColor = if (isUpdateAvailable) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary

    val isBeta = appVersion.contains("beta", ignoreCase = true)
    val statusIcon = if (isUpdateAvailable) Icons.Rounded.SystemUpdate else Icons.Rounded.CheckCircle
    val channelSummary = when {
        isUpdateAvailable -> updateAvailableTag?.let { "Доступна $it" } ?: "Обновление готово к загрузке"
        betaUpdatesEnabled -> "Канал обновлений: Beta"
        else -> "Канал обновлений: стабильный"
    }

    // Шапка-пилюля закреплена и парит без подложки (с тенью и градиентом),
    // как на остальных страницах настроек.
    PinnedHeaderPage(
        title = "О приложении",
        subtitle = "Версия, обновления и ссылки",
        onBack = onBack
    ) { topPad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = topPad, bottom = 24.dp)
        ) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(28.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 20.dp)
                            .animateContentSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        if (appIcon != null) {
                            appIcon()
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.SmartDisplay,
                                contentDescription = "Иконка приложения",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(84.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Киношка",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (isBeta) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                                ) {
                                    Text(
                                        text = "BETA",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = "Фильмы, сериалы и аниме",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = buildString {
                                append("Версия ")
                                append(appVersion)
                                appVersionCode?.let {
                                    append(" · build ")
                                    append(it)
                                }
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        appPackage?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
                            )
                        }
                    }
                }
            }
            item { KinoSettingsSectionHeader("Обновления") }
            item {
                KinoSettingsCard {
                    KinoSettingsRow(
                        title = updateStatusText,
                        summary = channelSummary,
                        iconContent = {
                            Icon(
                                imageVector = statusIcon,
                                contentDescription = null,
                                tint = statusColor,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    )
                    KinoSettingsDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (updateAvailableTag != null && onDownloadUpdate != null) {
                            Button(
                                onClick = onDownloadUpdate,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isUpdateCheckRunning
                            ) {
                                Text("Скачать обновление")
                            }
                            TextButton(
                                onClick = onCheckUpdates,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isUpdateCheckRunning
                            ) {
                                Text(if (isUpdateCheckRunning) "Проверка..." else "Проверить снова")
                            }
                        } else {
                            FilledTonalButton(
                                onClick = onCheckUpdates,
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !isUpdateCheckRunning
                            ) {
                                Text(if (isUpdateCheckRunning) "Проверка..." else "Проверить обновления")
                            }
                        }
                    }
                    if (onBetaUpdatesChanged != null) {
                        KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "Получать бета-версии",
                            summary = "Ранний доступ; сборки могут содержать ошибки",
                            icon = Icons.Outlined.Science,
                            trailing = {
                                Switch(
                                    checked = betaUpdatesEnabled,
                                    onCheckedChange = onBetaUpdatesChanged,
                                    enabled = !isUpdateCheckRunning
                                )
                            }
                        )
                    }
                }
            }
            item { KinoSettingsSectionHeader("Ссылки") }
            item {
                KinoSettingsCard {
                    KinoSettingsRow(
                        title = "GitHub",
                        summary = "Исходный код и релизы",
                        icon = Icons.Outlined.Code,
                        onClick = onOpenGithub
                    )
                    KinoSettingsDivider()
                    KinoSettingsRow(
                        title = "Telegram",
                        summary = "Новые версии, обсуждение и новости",
                        icon = Icons.Outlined.Send,
                        onClick = onOpenTelegram
                    )
                    if (onOpen4Pda != null) {
                        KinoSettingsDivider()
                        KinoSettingsRow(
                            title = "4PDA",
                            summary = "Тема приложения, обсуждение и APK",
                            icon = Icons.Outlined.Forum,
                            onClick = onOpen4Pda
                        )
                    }
                    KinoSettingsDivider()
                    KinoSettingsRow(
                        title = "Shikimori",
                        summary = "Энциклопедия аниме и манги",
                        icon = Icons.Outlined.AutoStories,
                        onClick = onOpenShikimori
                    )
                }
            }
            if (onReportProblem != null) {
                item { KinoSettingsSectionHeader("Помощь") }
                item {
                    KinoSettingsCard {
                        KinoSettingsRow(
                            title = "Собрать отчёт о проблеме",
                            summary = "Устройство, события плеера и логи — отправить в любое приложение",
                            icon = Icons.Outlined.BugReport,
                            onClick = onReportProblem
                        )
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun <T> SettingsSelectBottomSheet(
    title: String,
    options: List<T>,
    selected: T,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        hd.kinoshka.app.ui.platform.KinoKeepDialogNavBarEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp)
            )
            options.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            onSelect(option)
                            onDismiss()
                        }
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RadioButton(
                        selected = selected == option,
                        onClick = {
                            onSelect(option)
                            onDismiss()
                        }
                    )
                    Text(
                        text = optionLabel(option),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

/**
 * Выбор темы с живыми превью: сетка 2×2 (системная / светлая / тёмная / AMOLED),
 * каждая карточка — мини-макет интерфейса в своих цветах.
 * Выбор применяется сразу и не закрывает шит: видна и анимация рамки с галочкой,
 * и плавный перелив темы всего приложения (animateKinoColorScheme в KinoTheme).
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ThemePickerBottomSheet(
    selected: AppThemeMode,
    onSelect: (AppThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    AdaptiveSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        hd.kinoshka.app.ui.platform.KinoKeepDialogNavBarEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Тема",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                )
                Text(
                    text = "Оформление применяется сразу, с плавной анимацией",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                )
            }
            val options = listOf(
                AppThemeMode.CURRENT,
                AppThemeMode.LIGHT,
                AppThemeMode.DARK,
                AppThemeMode.AMOLED
            )
            options.chunked(2).forEachIndexed { rowIndex, row ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    row.forEachIndexed { colIndex, mode ->
                        ThemeOptionCard(
                            mode = mode,
                            isSelected = selected == mode,
                            entranceIndex = rowIndex * 2 + colIndex,
                            onClick = { onSelect(mode) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (row.size < 2) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
            // Выбор применяется сразу — отдельной кнопки не нужно,
            // шит закрывается свайпом/тапом мимо/кнопкой «Назад».
            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

/** Карточка варианта темы: превью сверху, иконка + название + подсказка снизу. */
@Composable
private fun ThemeOptionCard(
    mode: AppThemeMode,
    isSelected: Boolean,
    entranceIndex: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Каскадное появление карточек при открытии шита.
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val entrance by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(
            durationMillis = 350,
            delayMillis = entranceIndex * 70,
            easing = FastOutSlowInEasing
        ),
        label = "themeCardEntrance"
    )
    // Анимация выбора: рамка цветом/толщиной, галочка — пружиной.
    val borderColor by animateColorAsState(
        targetValue = if (isSelected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        },
        animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
        label = "themeCardBorder"
    )
    val borderWidth by animateDpAsState(
        targetValue = if (isSelected) 2.dp else 1.dp,
        animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
        label = "themeCardBorderWidth"
    )
    val checkScale by animateFloatAsState(
        targetValue = if (isSelected) 1f else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "themeCardCheck"
    )
    val density = LocalDensity.current
    val cardShape = RoundedCornerShape(20.dp)
    Card(
        shape = cardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = modifier
            .graphicsLayer {
                alpha = entrance
                val scale = 0.92f + 0.08f * entrance
                scaleX = scale
                scaleY = scale
                translationY = with(density) { ((1f - entrance) * 16.dp.toPx()) }
            }
            .clip(cardShape)
            .clickable(onClick = onClick)
            .border(width = borderWidth, color = borderColor, shape = cardShape)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                ThemePreview(
                    mode = mode,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(86.dp)
                        .clip(RoundedCornerShape(14.dp))
                )
                if (checkScale > 0.02f) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        shadowElevation = 4.dp,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 4.dp, y = (-4).dp)
                            .size(24.dp)
                            .graphicsLayer {
                                scaleX = checkScale
                                scaleY = checkScale
                                alpha = checkScale.coerceIn(0f, 1f)
                            }
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.fillMaxSize()
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Выбрано",
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.size(32.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Icon(
                            imageVector = mode.toThemeIcon(),
                            contentDescription = null,
                            tint = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp)
                ) {
                    Text(
                        text = mode.toSettingsLabel(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold
                    )
                    Text(
                        text = mode.toThemeHint(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * Мини-макет интерфейса в цветах темы: шапка-пилюля, две строки текста
 * и ряд маленьких карточек. Цвета зафиксированы — превью не зависит
 * от текущей темы и всегда показывает правду.
 */
@Composable
private fun ThemePreview(
    mode: AppThemeMode,
    modifier: Modifier = Modifier
) {
    if (mode == AppThemeMode.CURRENT) {
        Row(modifier = modifier) {
            ThemePreviewMock(
                bg = Color(0xFFF7F9FF),
                onBg = Color(0xFF1A1C20),
                primary = Color(0xFF1D4A8A),
                card = Color(0xFFDDE5F5),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )
            ThemePreviewMock(
                bg = Color(0xFF10141D),
                onBg = Color(0xFFE2E6EF),
                primary = Color(0xFFA7C8FF),
                card = Color(0xFF202A3C),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }
        return
    }
    val bg: Color
    val onBg: Color
    val primary: Color
    val card: Color
    when (mode) {
        AppThemeMode.LIGHT -> {
            bg = Color(0xFFF7F9FF)
            onBg = Color(0xFF1A1C20)
            primary = Color(0xFF1D4A8A)
            card = Color(0xFFDDE5F5)
        }
        AppThemeMode.DARK -> {
            bg = Color(0xFF10141D)
            onBg = Color(0xFFE2E6EF)
            primary = Color(0xFFA7C8FF)
            card = Color(0xFF202A3C)
        }
        else -> {
            bg = Color(0xFF000000)
            onBg = Color(0xFFF2F5FA)
            primary = Color(0xFFA7C8FF)
            card = Color(0xFF151515)
        }
    }
    ThemePreviewMock(
        bg = bg,
        onBg = onBg,
        primary = primary,
        card = card,
        modifier = modifier
    )
}

@Composable
private fun ThemePreviewMock(
    bg: Color,
    onBg: Color,
    primary: Color,
    card: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.background(bg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Шапка: акцентная пилюля + точка меню.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 30.dp, height = 9.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(primary)
                )
                Spacer(modifier = Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(onBg.copy(alpha = 0.45f))
                )
            }
            // Строки текста.
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.85f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(onBg.copy(alpha = 0.75f))
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.6f)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(onBg.copy(alpha = 0.35f))
            )
            Spacer(modifier = Modifier.weight(1f))
            // Ряд карточек.
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(3) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(20.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(card)
                    )
                }
            }
        }
    }
}

private fun AppThemeMode.toThemeIcon(): ImageVector {
    return when (this) {
        AppThemeMode.CURRENT -> Icons.Outlined.Smartphone
        AppThemeMode.LIGHT -> Icons.Outlined.LightMode
        AppThemeMode.DARK -> Icons.Outlined.DarkMode
        AppThemeMode.AMOLED -> Icons.Outlined.Contrast
    }
}

private fun AppThemeMode.toThemeHint(): String {
    return when (this) {
        AppThemeMode.CURRENT -> "Как в системе"
        AppThemeMode.LIGHT -> "Светлый фон"
        AppThemeMode.DARK -> "Мягкий тёмный"
        AppThemeMode.AMOLED -> "Чистый чёрный"
    }
}

@Composable
private fun SettingsSelectRow(    title: String,
    value: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun AppThemeMode.toSettingsLabel(): String {
    return when (this) {
        AppThemeMode.CURRENT -> "Системная"
        AppThemeMode.LIGHT -> "Светлая"
        AppThemeMode.DARK -> "Темная"
        AppThemeMode.AMOLED -> "AMOLED"
    }
}

internal fun FilmTileSize.toSettingsLabel(): String {
    return when (this) {
        FilmTileSize.COMPACT -> "4 в ряд"
        FilmTileSize.MEDIUM -> "3 в ряд"
        FilmTileSize.LARGE -> "2 в ряд"
        FilmTileSize.VERTICAL -> "Вертикальные"
    }
}

@Composable
fun SettingsHeaderCard(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    // Действие справа от заголовка (например, «Очистить всё» на Загрузках).
    action: (@Composable () -> Unit)? = null,
    // ТВ: стартовый фокус на «Назад» (пульт без фокуса не двигает интерфейс).
    backFocusRequester: FocusRequester? = null,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        // Тень под пилюлей, чтобы не сливалась со страницей: подложки-полосы
        // за шапкой нет, глубина читается только тенью карточки + градиентом.
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier
                    .size(40.dp)
                    .tvFocusable(
                        onClick = onBack,
                        shape = CircleShape,
                        focusedScale = 1.06f,
                        focusRequester = backFocusRequester,
                    ),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Назад",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (action != null) {
                action()
            }
        }
    }
}
