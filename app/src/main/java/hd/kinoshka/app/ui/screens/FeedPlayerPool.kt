package hd.kinoshka.app.ui.screens

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * One ExoPlayer per stream URL for the whole feed.
 *
 * The vertical card and the horizontal swipe player share the same instance, so entering
 * the full player does not re-open/download the video: it only attaches a new PlayerView
 * and continues from the same buffered position. Neighbour cards keep their players
 * prepared for instant swipes.
 */
object FeedPlayerPool {

    private const val MAX_PLAYERS = 5
    private const val IDLE_EVICT_MS = 20_000L

    private data class Entry(
        val player: ExoPlayer,
        var refs: Int,
        var idleAt: Long
    )

    private val entries = linkedMapOf<String, Entry>()
    private val handler = Handler(Looper.getMainLooper())
    private val evictRunnable = Runnable { evictIdle() }

    fun acquire(
        context: Context,
        url: String,
        headers: Map<String, String>,
        startPositionMs: Long = 0L
    ): ExoPlayer {
        entries[url]?.let { entry ->
            entry.refs += 1
            entry.idleAt = 0L
            return entry.player
        }
        val player = build(context, url, headers)
        if (startPositionMs > 0L) player.seekTo(startPositionMs)
        entries[url] = Entry(player, 1, 0L)
        trim()
        return player
    }

    fun release(url: String) {
        val entry = entries[url] ?: return
        entry.refs = (entry.refs - 1).coerceAtLeast(0)
        if (entry.refs == 0) {
            entry.player.pause()
            entry.idleAt = System.currentTimeMillis()
            handler.removeCallbacks(evictRunnable)
            handler.postDelayed(evictRunnable, IDLE_EVICT_MS)
        }
    }

    /** Replaces the media source on a pooled player (quality / episode / voiceover switch). */
    fun switchSource(
        context: Context,
        player: ExoPlayer,
        url: String,
        headers: Map<String, String>,
        startPositionMs: Long = 0L
    ) {
        player.setMediaSource(buildSource(context, url, headers))
        player.prepare()
        if (startPositionMs > 0L) player.seekTo(startPositionMs)
    }

    private fun build(context: Context, url: String, headers: Map<String, String>): ExoPlayer =
        ExoPlayer.Builder(context).build().apply {
            setMediaSource(buildSource(context, url, headers))
            volume = 0f
            playWhenReady = false
            addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    Log.w(
                        "FeedPlayer",
                        "player error ${url.take(140)}: ${error.errorCodeName}",
                        error
                    )
                }
            })
            prepare()
        }

    private fun buildSource(
        context: Context,
        url: String,
        headers: Map<String, String>
    ): androidx.media3.exoplayer.source.MediaSource {
        val dataSource = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
        return if (url.isHlsUrl()) {
            HlsMediaSource.Factory(dataSource).createMediaSource(MediaItem.fromUri(url))
        } else {
            DefaultMediaSourceFactory(dataSource).createMediaSource(MediaItem.fromUri(url))
        }
    }

    private fun trim() {
        while (entries.size > MAX_PLAYERS) {
            val idle = entries.entries.firstOrNull { it.value.refs == 0 } ?: return
            idle.value.player.release()
            entries.remove(idle.key)
        }
    }

    private fun evictIdle() {
        val now = System.currentTimeMillis()
        val stale = entries.entries.filter { it.value.refs == 0 && now - it.value.idleAt >= IDLE_EVICT_MS }
        stale.forEach {
            it.value.player.release()
            entries.remove(it.key)
        }
        if (entries.any { it.value.refs == 0 }) {
            handler.postDelayed(evictRunnable, IDLE_EVICT_MS)
        }
    }

    fun clear() {
        handler.removeCallbacks(evictRunnable)
        entries.values.forEach { it.player.release() }
        entries.clear()
    }
}
