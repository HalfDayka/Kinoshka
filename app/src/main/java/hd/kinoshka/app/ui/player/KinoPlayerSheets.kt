package hd.kinoshka.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.ui.AspectRatioFrameLayout

private val speedPresets = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

/** Shared playback-speed sheet: slider + MPVEX-like presets. */
@Composable
fun KinoSpeedSheet(
    speed: Float,
    onSpeedChange: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    KinoPlayerBottomSheet(title = "Скорость", onDismiss = onDismiss) {
        Column(modifier = Modifier.padding(horizontal = 18.dp)) {
            Text(
                text = "${speed}x",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                fontFamily = PlayerDesign.titleFont
            )
            Slider(
                value = speed.coerceIn(0.5f, 2f),
                onValueChange = onSpeedChange,
                valueRange = 0.5f..2f,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f)
                )
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                speedPresets.forEach { preset ->
                    val selected = kotlin.math.abs(preset - speed) < 0.01f
                    Surface(
                        onClick = { onSpeedChange(preset) },
                        shape = RoundedCornerShape(50),
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        contentColor = if (selected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (preset == 1f) "1x" else "${preset}x",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            fontFamily = PlayerDesign.titleFont,
                            modifier = Modifier.padding(vertical = 10.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

/** Shared aspect-ratio sheet. Custom numeric ratios are not supported by SurfaceView. */
@Composable
fun KinoAspectSheet(
    currentMode: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    KinoPlayerBottomSheet(title = "Соотношение сторон", onDismiss = onDismiss) {
        Column(modifier = Modifier.padding(bottom = 12.dp)) {
            listOf(
                "Вписать" to AspectRatioFrameLayout.RESIZE_MODE_FIT,
                "Заполнить" to AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                "Растянуть" to AspectRatioFrameLayout.RESIZE_MODE_FILL
            ).forEach { (label, mode) ->
                KinoPlayerOptionRow(
                    title = label,
                    subtitle = when (mode) {
                        AspectRatioFrameLayout.RESIZE_MODE_FIT -> "Видео целиком, чёрные поля"
                        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Без полей, края обрезаны"
                        else -> "Растянуть на весь экран"
                    },
                    selected = currentMode == mode,
                    enabled = true,
                    leadingIcon = Icons.Filled.AspectRatio,
                    onClick = {
                        onSelect(mode)
                        onDismiss()
                    }
                )
            }
        }
    }
}
