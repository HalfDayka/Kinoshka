package app.marlboroadvance.mpvex.ui.player

import app.marlboroadvance.mpvex.preferences.AppearancePreferences
import app.marlboroadvance.mpvex.preferences.AudioPreferences
import app.marlboroadvance.mpvex.preferences.PlayerButton
import app.marlboroadvance.mpvex.preferences.PlayerPreferences
import app.marlboroadvance.mpvex.preferences.SeekbarStyle
import app.marlboroadvance.mpvex.preferences.preference.Preference
import app.marlboroadvance.mpvex.ui.player.controls.PlayerControlsPreferences
import app.marlboroadvance.mpvex.ui.player.controls.PlayerPref
import kotlinx.coroutines.flow.Flow

/** Adapts the app's DataStore preferences to the shared player UI contract. */
class KinoPlayerControlsPreferences(
  private val appearancePreferences: AppearancePreferences,
  private val playerPreferences: PlayerPreferences,
  private val audioPreferences: AudioPreferences,
) : PlayerControlsPreferences {

  override val appearance: PlayerControlsPreferences.Appearance =
    object : PlayerControlsPreferences.Appearance {
      override val hidePlayerButtonsBackground = appearancePreferences.hidePlayerButtonsBackground.asPlayerPref()
      override val topRightControls = appearancePreferences.topRightControls.asPlayerPref()
      override val bottomRightControls = appearancePreferences.bottomRightControls.asPlayerPref()
      override val bottomLeftControls = appearancePreferences.bottomLeftControls.asPlayerPref()
      override val portraitBottomControls = appearancePreferences.portraitBottomControls.asPlayerPref()
      override val seekbarStyle: PlayerPref<SeekbarStyle> = appearancePreferences.seekbarStyle.asPlayerPref()

      override fun parseButtons(
        value: String,
        usedButtons: MutableSet<PlayerButton>,
      ): List<PlayerButton> = appearancePreferences.parseButtons(value, usedButtons)
    }

  override val player: PlayerControlsPreferences.Playback =
    object : PlayerControlsPreferences.Playback {
      override val customAspectRatios = playerPreferences.customAspectRatios.asPlayerPref()
      override val customSkipDuration = playerPreferences.customSkipDuration.asPlayerPref()
      override val defaultSpeed = playerPreferences.defaultSpeed.asPlayerPref()
      override val displayVolumeAsPercentage = playerPreferences.displayVolumeAsPercentage.asPlayerPref()
      override val holdForMultipleSpeed = playerPreferences.holdForMultipleSpeed.asPlayerPref()
      override val invertDuration = playerPreferences.invertDuration.asPlayerPref()
      override val playerTimeToDisappear = playerPreferences.playerTimeToDisappear.asPlayerPref()
      override val playlistMode = playerPreferences.playlistMode.asPlayerPref()
      override val reduceMotion = playerPreferences.reduceMotion.asPlayerPref()
      override val showDoubleTapOvals = playerPreferences.showDoubleTapOvals.asPlayerPref()
      override val showDynamicSpeedOverlay = playerPreferences.showDynamicSpeedOverlay.asPlayerPref()
      override val showLoadingCircle = playerPreferences.showLoadingCircle.asPlayerPref()
      override val showSeekTimeWhileSeeking = playerPreferences.showSeekTimeWhileSeeking.asPlayerPref()
      override val showSystemNavigationBar = playerPreferences.showSystemNavigationBar.asPlayerPref()
      override val showSystemStatusBar = playerPreferences.showSystemStatusBar.asPlayerPref()
      override val speedPresets = playerPreferences.speedPresets.asPlayerPref()
      override val swapVolumeAndBrightness = playerPreferences.swapVolumeAndBrightness.asPlayerPref()
    }

  override val audio: PlayerControlsPreferences.Audio =
    object : PlayerControlsPreferences.Audio {
      override val volumeBoostCap = audioPreferences.volumeBoostCap.asPlayerPref()
    }
}

private class PreferenceAsPlayerPref<T>(
  private val preference: Preference<T>,
) : PlayerPref<T> {
  override fun get(): T = preference.get()

  override fun set(value: T) = preference.set(value)

  override fun delete() = preference.delete()

  override fun changes(): Flow<T> = preference.changes()
}

private fun <T> Preference<T>.asPlayerPref(): PlayerPref<T> = PreferenceAsPlayerPref(this)

