package app.marlboroadvance.mpvex.ui.player.controls.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.mediarouter.media.MediaRouter
import androidx.mediarouter.app.MediaRouteChooserDialogFragment
import app.marlboroadvance.mpvex.ui.theme.controlColor
import com.google.android.gms.cast.framework.CastContext
import hd.kinoshka.app.data.cast.CastDiscovery
import hd.kinoshka.app.data.cast.CastPlayback
import hd.kinoshka.app.util.isTvDevice
import kotlinx.coroutines.delay

/**
 * Кнопка трансляции на ТВ: открывает каст-пикер в стиле приложения.
 * После выбора плеер закрывается и открывается страница пульта (CastRemoteActivity).
 */
@Composable
fun CastButton(
    hideBackground: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // На Android TV приёмник — сама панель, Cast-кнопка бессмысленна.
    if (isTvDevice(context)) return
    val selector = CastDiscovery.selector
    // Подсветка активности: фон как у включённого Anime4K.
    var active by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // Дешёвый опрос без колбэков: кнопка живёт только пока открыт плеер.
        while (true) {
            active = CastPlayback.isCasting
            delay(1000)
        }
    }

    fun openSystemChooser() {
        showPicker = false
        runCatching { CastContext.getSharedInstance(context.applicationContext) }
        (context as? FragmentActivity)?.let { activity ->
            runCatching {
                MediaRouteChooserDialogFragment().apply {
                    routeSelector = selector
                }.show(activity.supportFragmentManager, "cast_chooser")
            }
        }
    }

    if (showPicker) {
        hd.kinoshka.app.ui.components.CastTargetPickerDialog(
            onDismiss = { showPicker = false },
            // В плеере уже играет локальный поток: отправить его на ПК нечем,
            // поэтому показываем только Google Cast-маршруты.
            onPcSelected = null,
            onCastRouteSelected = { route ->
                showPicker = false
                runCatching {
                    MediaRouter.getInstance(context.applicationContext).selectRoute(route)
                }.onFailure { openSystemChooser() }
            },
            onSystemChooser = ::openSystemChooser,
        )
    }

    Surface(
        onClick = {
            // Прогрев Cast-контекста до открытия пикера, иначе список пуст.
            runCatching { CastContext.getSharedInstance(context.applicationContext) }
            showPicker = true
        },
        shape = CircleShape,
        color = if (hideBackground) Color.Transparent
        else if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
        else MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f),
        contentColor = if (active) MaterialTheme.colorScheme.onPrimary
        else if (hideBackground) controlColor else MaterialTheme.colorScheme.onSurface,
        modifier = modifier.size(45.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.Cast,
                contentDescription = "Трансляция на ТВ",
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
