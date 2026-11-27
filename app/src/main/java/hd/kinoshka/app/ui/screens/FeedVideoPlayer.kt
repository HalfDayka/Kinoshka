package hd.kinoshka.app.ui.screens

import android.graphics.Color as AndroidColor
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * ExoPlayer-слой ленты. Экземпляр на URL живёт в [FeedPlayerPool], поэтому карточка и
 * горизонтальный плеер делят один и тот же буфер: переход в полноэкранный режим не
 * перезагружает видео, а только перепривязывает PlayerView.
 */
@Composable
internal fun FeedVideoSurface(
    url: String,
    headers: Map<String, String> = emptyMap(),
    active: Boolean,
    soundOn: Boolean,
    startPositionMs: Long = 0L,
    autoPlay: Boolean = true,
    loop: Boolean = true,
    resizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
    onPlayerChanged: (ExoPlayer?) -> Unit = {},
    onEnded: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latestOnPlayerChanged by rememberUpdatedState(onPlayerChanged)
    val latestOnEnded by rememberUpdatedState(onEnded)
    var player by remember(url) { mutableStateOf<ExoPlayer?>(null) }

    DisposableEffect(url, context) {
        val exo = FeedPlayerPool.acquire(context, url, headers, startPositionMs)
        player = exo
        latestOnPlayerChanged(exo)
        Log.i("FeedVideo", "attach ${url.take(120)} active=$active loop=$loop")
        onDispose {
            latestOnPlayerChanged(null)
            FeedPlayerPool.release(url)
            player = null
        }
    }

    DisposableEffect(player, loop) {
        val exo = player
        if (exo == null) {
            onDispose { }
        } else {
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && !loop) {
                        latestOnEnded?.invoke()
                    }
                }
            }
            exo.addListener(listener)
            onDispose { exo.removeListener(listener) }
        }
    }

    LaunchedEffect(player, active, soundOn, autoPlay, loop) {
        val exo = player ?: return@LaunchedEffect
        exo.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        exo.volume = if (active && soundOn) 1f else 0f
        if (active && autoPlay) {
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            exo.play()
        } else {
            exo.pause()
        }
    }

    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                this.resizeMode = resizeMode
                setShutterBackgroundColor(AndroidColor.BLACK)
                // The theater draws Compose controls and the TikTok pager ABOVE this
                // AndroidView. If the PlayerView stays clickable it becomes the touch
                // target and swallows every tap/swipe, so chips/back/rotation looked
                // dead. Make it a pure video surface: all input belongs to Compose.
                isClickable = false
                isLongClickable = false
                isContextClickable = false
                isFocusable = false
                isFocusableInTouchMode = false
                importantForAccessibility =
                    android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setOnTouchListener { _, _ -> false }
            }
        },
        update = { view ->
            view.player = player
            view.resizeMode = resizeMode
        },
        modifier = modifier
    )
}

internal fun String.isHlsUrl(): Boolean {
    val lower = lowercase()
    return lower.contains(".m3u8") || lower.contains("/hls/")
}
