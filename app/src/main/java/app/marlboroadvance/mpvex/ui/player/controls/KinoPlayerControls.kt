package app.marlboroadvance.mpvex.ui.player.controls

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.marlboroadvance.mpvex.preferences.AppearancePreferences
import app.marlboroadvance.mpvex.preferences.AudioPreferences
import app.marlboroadvance.mpvex.preferences.PlayerPreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.preferences.preference.deleteAndGet
import app.marlboroadvance.mpvex.preferences.preference.minusAssign
import app.marlboroadvance.mpvex.preferences.preference.plusAssign
import app.marlboroadvance.mpvex.ui.player.Decoder.Companion.getDecoderFromValue
import app.marlboroadvance.mpvex.ui.player.Panels
import app.marlboroadvance.mpvex.ui.player.controls.DefaultPlayerControlsPreferences
import app.marlboroadvance.mpvex.ui.player.PlayerActivity
import app.marlboroadvance.mpvex.ui.player.PlayerViewModel
import app.marlboroadvance.mpvex.ui.player.Sheets
import app.marlboroadvance.mpvex.ui.player.controls.components.AnimeShaderControl
import app.marlboroadvance.mpvex.ui.player.controls.components.AnimeQualityDropdown
import app.marlboroadvance.mpvex.ui.player.controls.components.AnimeSeriesDropdown
import app.marlboroadvance.mpvex.ui.player.controls.components.AnimeTranslationDropdown
import app.marlboroadvance.mpvex.ui.player.controls.components.CastButton
import app.marlboroadvance.mpvex.ui.player.controls.components.SkipIntroOverlay
import app.marlboroadvance.mpvex.ui.player.controls.components.rememberEpisodeSkips
import app.marlboroadvance.mpvex.ui.player.controls.components.skipTargetAt
import hd.kinoshka.app.ui.tv.tvFocusable
import app.marlboroadvance.mpvex.ui.player.controls.components.sheets.toFixed
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.player.KinoMpvLib as MPVLib
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import org.koin.compose.koinInject

/**
 * Kinoshka's thin wrapper around the shared MPVox [PlayerControls].
 *
 * Only the source-specific parts live here: skip-intro, next-episode
 * countdown, pending-resolve recovery and the Kino sheet/panel slots.
 */
@Composable
fun KinoPlayerControls(
  viewModel: PlayerViewModel,
  onBackPress: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val activity = LocalActivity.current as PlayerActivity
  val appearancePreferences = koinInject<AppearancePreferences>()
  val playerPreferences = koinInject<PlayerPreferences>()
  val audioPreferences = koinInject<AudioPreferences>()
  val controlsPreferences = remember {
    DefaultPlayerControlsPreferences(
      appearancePreferences = appearancePreferences,
      playerPreferences = playerPreferences,
      audioPreferences = audioPreferences,
    )
  }

  val onOpenSheet: (Sheets) -> Unit = { sheet ->
    viewModel.sheetShown.update { sheet }
    if (sheet == Sheets.None) viewModel.showControls() else viewModel.hideControls()
  }
  val onOpenPanel: (Panels) -> Unit = { panel ->
    viewModel.panelShown.update { panel }
    if (panel == Panels.None) viewModel.showControls() else viewModel.hideControls()
  }

  val nextEpisode by viewModel.nextEpisodeOverlay.collectAsState()
  val nextEpisodeCountdown by viewModel.nextEpisodeCountdown.collectAsState()
  val currentEpisode by viewModel.currentAnimeEpisodeNumber.collectAsState()
  val animeEpisodes by viewModel.animeEpisodes.collectAsState()
  val animeTranslations by viewModel.animeTranslations.collectAsState()
  val animeQualities by viewModel.animeQualities.collectAsState()
  val currentTranslationId by viewModel.currentAnimeTranslationId.collectAsState()
  val currentQualityId by viewModel.currentAnimeQualityId.collectAsState()
  val animeSeasons by viewModel.animeSeasons.collectAsState()
  val currentAnimeSeason by viewModel.currentAnimeSeason.collectAsState()
  val duration by viewModel.durationFlow.collectAsState()
  val position by viewModel.posFlow.collectAsState()
  val pendingResolveError by viewModel.pendingResolveError.collectAsState()

  val skipShikimoriId = activity.intent.getIntExtra("anime_shikimori_id", 0)
  val skipEpisode = currentEpisode ?: activity.intent.getIntExtra("anime_current_episode", 1)
  val episodeSkips = rememberEpisodeSkips(
    skipShikimoriId,
    activity.intent.getStringExtra("anime_title").orEmpty(),
    skipEpisode,
  )
  val skipTimingsOk = remember(episodeSkips, duration) {
    val libDuration = episodeSkips?.sourceDurationSec
    val mediaDuration = duration ?: 0
    libDuration != null && libDuration > 0 && mediaDuration > 0 &&
      kotlin.math.abs(mediaDuration - libDuration) <= SKIP_DURATION_TOLERANCE_SEC
  }
  val skipRanges = remember(episodeSkips, skipTimingsOk) {
    if (!skipTimingsOk) {
      persistentListOf<Pair<Float, Float>>()
    } else {
      buildList {
        episodeSkips?.opening?.let { add(it.startSec.toFloat() to it.endSec.toFloat()) }
        episodeSkips?.ending?.let { add(it.startSec.toFloat() to it.endSec.toFloat()) }
      }.toImmutableList()
    }
  }
  // Пока пилюля «Пропустить …» видна, ОК без интерфейса на ТВ должен
  // пропускать отрезок, а не просто показывать контролы.
  val activeSkipTarget = remember(episodeSkips, skipTimingsOk, position) {
    if (skipTimingsOk) skipTargetAt(episodeSkips, position ?: 0) else null
  }
  LaunchedEffect(activeSkipTarget?.second) {
    activity.tvSkipTarget = activeSkipTarget?.second
  }
  DisposableEffect(activity) {
    onDispose { activity.tvSkipTarget = null }
  }

  // Стартовый фокус на кнопке play/pause ставит сам PlayerControls
  // (playPauseFocus): здесь дополнительный moveFocus только уводил его
  // на соседнюю «следующая серия».
  PlayerControls(
    viewModel = viewModel,
    prefs = controlsPreferences,
    host = activity,
    onBackPress = onBackPress,
    modifier = modifier,
    sourceRows = if (animeEpisodes.isNotEmpty() || animeTranslations.isNotEmpty()) {
      { hideBackground ->
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          if (animeEpisodes.isNotEmpty()) {
            AnimeSeriesDropdown(
              episodes = animeEpisodes,
              seasons = animeSeasons,
              currentSeason = currentAnimeSeason,
              currentEpisode = currentEpisode,
              hideBackground = hideBackground,
              viewModel = viewModel,
              onSeasonSelected = { viewModel.onAnimeSeasonSelected?.invoke(it) },
              onEpisodeSelected = { viewModel.onAnimeEpisodeSelected?.invoke(it) },
            )
          }
          if (animeTranslations.isNotEmpty()) {
            AnimeTranslationDropdown(
              translations = animeTranslations,
              currentTranslationId = currentTranslationId,
              hideBackground = hideBackground,
              viewModel = viewModel,
              onTranslationSelected = { viewModel.onAnimeTranslationSelected?.invoke(it) },
            )
          }
        }
      }
    } else {
      null
    },
    qualityContent = { hideBackground ->
      AnimeQualityDropdown(
        qualities = animeQualities,
        currentQualityId = currentQualityId,
        hideBackground = hideBackground,
        viewModel = viewModel,
        onQualitySelected = { viewModel.onAnimeQualitySelected?.invoke(it) },
      )
    },
    gestureLayer = { source, gestureModifier -> GestureHandler(viewModel, source, gestureModifier) },
    doubleTapOvals = { amount, text, ovals, icon, time, source ->
      DoubleTapToSeekOvals(amount, text, ovals, icon, time, source)
    },
    extraTopRight = { hideBackground ->
      CastButton(hideBackground = hideBackground)
      AnimeShaderControl(hideBackground = hideBackground, viewModel = viewModel)
    },
    skipRanges = skipRanges,
    extraOverlays = {
      Column(
        modifier = Modifier
          .align(Alignment.BottomCenter)
          .padding(bottom = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        nextEpisode?.let { episode ->
          NextEpisodeOverlay(
            nextEpisode = episode,
            countdown = nextEpisodeCountdown,
            onPlayNext = {
              activity.cancelNextEpisodeCountdown()
              viewModel.onAnimeEpisodeSelected?.invoke(episode)
            },
            onCancel = { activity.cancelNextEpisodeCountdown() },
          )
        }
        if (skipShikimoriId > 0) {
          SkipIntroOverlay(
            viewModel = viewModel,
            skips = episodeSkips,
            timingsOk = skipTimingsOk,
            position = position ?: 0,
          )
        }
      }

      pendingResolveError?.let { error ->
        PendingResolveOverlay(
          error = error,
          activity = activity,
          onRetry = viewModel::retryPendingResolve,
        )
      }
    },
    sheetContent = { sheet ->
      val subtitles by viewModel.subtitleTracks.collectAsState(persistentListOf())
      val audioTracks by viewModel.audioTracks.collectAsState(persistentListOf())
      val sleepTimerTimeRemaining by viewModel.remainingTime.collectAsState()
      val speedPresets by playerPreferences.speedPresets.collectAsState()
      val chapters by viewModel.chapters.collectAsState(persistentListOf())
      val currentChapter by MPVLib.propInt["chapter"].collectAsState()
      val mpvDecoder by MPVLib.propString["hwdec-current"].collectAsState()
      val decoder = getDecoderFromValue(mpvDecoder ?: "auto")
      val playbackSpeed by MPVLib.propFloat["speed"].collectAsState()

      PlayerSheets(
        viewModel = viewModel,
        sheetShown = sheet,
        subtitles = subtitles.toImmutableList(),
        onAddSubtitle = viewModel::addSubtitle,
        onToggleSubtitle = viewModel::toggleSubtitle,
        isSubtitleSelected = viewModel::isSubtitleSelected,
        onRemoveSubtitle = viewModel::removeSubtitle,
        audioTracks = audioTracks.toImmutableList(),
        onAddAudio = viewModel::addAudio,
        onSelectAudio = {
          if (MPVLib.getPropertyInt("aid") == it.id) {
            MPVLib.setPropertyBoolean("aid", false)
          } else {
            MPVLib.setPropertyInt("aid", it.id)
          }
        },
        chapter = chapters.getOrNull(currentChapter ?: 0),
        chapters = chapters.toImmutableList(),
        onSeekToChapter = {
          MPVLib.setPropertyInt("chapter", it)
          viewModel.unpause()
        },
        decoder = decoder,
        onUpdateDecoder = { MPVLib.setPropertyString("hwdec", it.value) },
        speed = playbackSpeed ?: playerPreferences.defaultSpeed.get(),
        onSpeedChange = { MPVLib.setPropertyFloat("speed", it.toFixed(2)) },
        onMakeDefaultSpeed = { playerPreferences.defaultSpeed.set(it.toFixed(2)) },
        onAddSpeedPreset = { playerPreferences.speedPresets += it.toFixed(2).toString() },
        onRemoveSpeedPreset = { playerPreferences.speedPresets -= it.toFixed(2).toString() },
        onResetSpeedPresets = playerPreferences.speedPresets::delete,
        speedPresets = speedPresets.map { it.toFloat() }.sorted(),
        onResetDefaultSpeed = {
          MPVLib.setPropertyFloat("speed", playerPreferences.defaultSpeed.deleteAndGet().toFixed(2))
        },
        sleepTimerTimeRemaining = sleepTimerTimeRemaining,
        onStartSleepTimer = viewModel::startTimer,
        onOpenPanel = onOpenPanel,
        onShowSheet = onOpenSheet,
        onDismissRequest = { onOpenSheet(Sheets.None) },
      )
    },
    panelContent = { panel ->
      PlayerPanels(
        panelShown = panel,
        onDismissRequest = { onOpenPanel(Panels.None) },
      )
    },
  )
}

@Composable
private fun NextEpisodeOverlay(
  nextEpisode: Int,
  countdown: Int,
  onPlayNext: () -> Unit,
  onCancel: () -> Unit,
) {
  val auto = countdown > 0
  Surface(
    shape = RoundedCornerShape(50),
    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.95f),
    modifier = Modifier.padding(horizontal = 24.dp),
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
      Text(
        text = if (auto) "Следующая серия через $countdown с" else "Продолжить с серии $nextEpisode",
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
      )
      Box(
        modifier = Modifier
          .size(34.dp)
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.primary)
          .tvFocusable(onClick = onPlayNext, shape = CircleShape, focusedScale = 1f),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = if (auto) Icons.Default.SkipNext else Icons.Default.PlayArrow,
          contentDescription = if (auto) "Следующая серия" else "Продолжить",
          tint = MaterialTheme.colorScheme.onPrimary,
          modifier = Modifier.size(18.dp),
        )
      }
      Box(
        modifier = Modifier
          .size(34.dp)
          .clip(CircleShape)
          .tvFocusable(onClick = onCancel, shape = CircleShape, focusedScale = 1f),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Default.Cancel,
          contentDescription = "Отмена",
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(20.dp),
        )
      }
    }
  }
}

@Composable
private fun PendingResolveOverlay(
  error: String,
  activity: PlayerActivity,
  onRetry: () -> Unit,
) {
  val retryFocus = remember { FocusRequester() }
  LaunchedEffect(error) {
    delay(300)
    repeat(6) {
      runCatching { retryFocus.requestFocus() }
      delay(250)
    }
  }
  Box(
    modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.65f)),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
      modifier = Modifier.padding(horizontal = 40.dp),
    ) {
      Icon(
        imageVector = Icons.Default.Warning,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.error,
        modifier = Modifier.size(44.dp),
      )
      Text(
        text = "Не удалось найти источник",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = Color.White,
      )
      Text(
        text = error,
        style = MaterialTheme.typography.bodySmall,
        color = Color.White.copy(alpha = 0.7f),
        textAlign = TextAlign.Center,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(onClick = onRetry, modifier = Modifier.focusRequester(retryFocus)) {
          Text("Повторить")
        }
        OutlinedButton(onClick = { AppDiagnostics.shareReport(activity) }) {
          Text("Поделиться", color = Color.White)
        }
      }
    }
  }
}

private const val SKIP_DURATION_TOLERANCE_SEC = 2

