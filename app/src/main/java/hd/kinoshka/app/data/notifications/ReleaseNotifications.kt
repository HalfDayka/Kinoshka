package hd.kinoshka.app.data.notifications

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import hd.kinoshka.app.MainActivity
import hd.kinoshka.app.R
import hd.kinoshka.app.data.api.ApiClient
import hd.kinoshka.app.data.model.ShikimoriCalendarItem
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.runBlocking
import java.util.concurrent.TimeUnit

/**
 * Per-title "notify me about new episodes" subscriptions.
 *
 * A subscription stores the Shikimori anime id and arms a one-shot AlarmManager alarm for
 * the known next episode. A daily alarm refreshes the Shikimori calendar in the background
 * and re-arms the next episode, so the feature keeps working without opening the app.
 * No WorkManager dependency is needed; AlarmManager + a manifest receiver is enough here.
 */
private const val EXTRA_ANIME_ID = "anime_id"
private const val EXTRA_TITLE = "anime_title"
private const val EXTRA_EPISODE = "episode_number"

object ReleaseNotifications {
    private const val TAG = "ReleaseNotifications"
    private const val PREFS = "release_notifications"
    private const val KEY_IDS = "subscribed_anime_ids"
    private const val CHANNEL_ID = "release_notifications"
    private const val CHANNEL_NAME = "Новые серии"
    private const val DAILY_REQUEST_CODE = 0x5EED
    private const val NOTIFICATION_ID_BASE = 30_000
    private val DAY_MS = TimeUnit.DAYS.toMillis(1)

    fun init(context: Context) {
        createChannel(context)
        if (subscribedIds(context).isNotEmpty()) scheduleDailyCheck(context)
    }

    fun isSubscribed(context: Context, animeId: Int): Boolean =
        animeId > 0 && animeId in subscribedIds(context)

    /** @return true when the title is now subscribed, false when it was removed. */
    fun toggle(
        context: Context,
        animeId: Int,
        title: String,
        nextEpisodeAt: String?,
        episodeNumber: Int
    ): Boolean {
        if (animeId <= 0) return false
        val ids = subscribedIds(context).toMutableSet()
        val nowSubscribed = if (animeId in ids) {
            ids.remove(animeId)
            cancel(context, animeId)
            false
        } else {
            ids.add(animeId)
            schedule(context, animeId, title, nextEpisodeAt, episodeNumber)
            true
        }
        prefs(context).edit()
            .putStringSet(KEY_IDS, ids.map { it.toString() }.toSet())
            .apply()
        if (ids.isEmpty()) cancelDailyCheck(context) else scheduleDailyCheck(context)
        return nowSubscribed
    }

    /** Re-arm alarms from a fresh Shikimori calendar (app start + daily receiver). */
    fun syncFromCalendar(context: Context, items: List<ShikimoriCalendarItem>) {
        val ids = subscribedIds(context)
        if (ids.isEmpty()) {
            cancelDailyCheck(context)
            return
        }
        items.forEach { item ->
            val anime = item.anime ?: return@forEach
            if (anime.id !in ids) return@forEach
            val title = anime.displayTitle
            val episode = item.nextEpisode ?: ((anime.episodesAired ?: 0) + 1)
            schedule(context, anime.id, title, item.nextEpisodeAt, episode)
        }
    }

    fun scheduleDailyCheck(context: Context) {
        if (subscribedIds(context).isEmpty()) return
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = dailyPendingIntent(context)
        runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + DAY_MS,
                pending
            )
        }
    }

    fun post(context: Context, animeId: Int, title: String, episodeNumber: Int) {
        createChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val safeTitle = title.ifBlank { "Аниме" }
        val text = if (episodeNumber > 0) "«$safeTitle» — серия $episodeNumber" else "«$safeTitle»"
        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            animeId,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Вышла новая серия")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .build()
        runCatching {
            NotificationManagerCompat.from(context)
                .notify(NOTIFICATION_ID_BASE + animeId, notification)
        }.onFailure { KLog.w(TAG, "notify failed: ${it.javaClass.simpleName}") }
    }

    private fun schedule(
        context: Context,
        animeId: Int,
        title: String,
        nextEpisodeAt: String?,
        episodeNumber: Int
    ) {
        val triggerAt = parseTime(nextEpisodeAt) ?: return
        if (triggerAt <= System.currentTimeMillis() + 30_000L) return
        val intent = Intent(context, ReleaseAlarmReceiver::class.java).apply {
            putExtra(EXTRA_ANIME_ID, animeId)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_EPISODE, episodeNumber)
        }
        val pending = PendingIntent.getBroadcast(
            context,
            animeId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }.onFailure { KLog.w(TAG, "schedule failed: ${it.javaClass.simpleName}") }
    }

    private fun cancel(context: Context, animeId: Int) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, ReleaseAlarmReceiver::class.java)
        val pending = PendingIntent.getBroadcast(
            context,
            animeId,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pending != null) {
            alarmManager.cancel(pending)
            pending.cancel()
        }
    }

    private fun cancelDailyCheck(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getBroadcast(
            context,
            DAILY_REQUEST_CODE,
            Intent(context, ReleaseCheckReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pending != null) {
            alarmManager.cancel(pending)
            pending.cancel()
        }
    }

    private fun dailyPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            DAILY_REQUEST_CODE,
            Intent(context, ReleaseCheckReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun subscribedIds(context: Context): Set<Int> =
        prefs(context).getStringSet(KEY_IDS, emptySet())
            .orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .toSet()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Выход новых серий в отслеживаемых тайтлах"
            }
        )
    }

    private fun parseTime(raw: String?): Long? {
        val value = raw?.trim().takeUnless { it.isNullOrBlank() } ?: return null
        return runCatching {
            val normalized = when {
                value.endsWith("Z") || value.contains("+") || value.substringAfterLast('T').contains("-") -> value
                else -> value + "Z"
            }
            java.time.OffsetDateTime.parse(normalized).toInstant().toEpochMilli()
        }.getOrNull()
    }
}

/** One-shot alarm: the known next episode has aired. */
class ReleaseAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val animeId = intent.getIntExtra(EXTRA_ANIME_ID, 0)
        if (animeId <= 0) return
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val episode = intent.getIntExtra(EXTRA_EPISODE, 0)
        ReleaseNotifications.post(context, animeId, title, episode)
    }
}

/** Daily refresh: fetch Shikimori calendar and re-arm alarms for subscribed titles. */
class ReleaseCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                val items = runCatching {
                    runBlocking { ApiClient.shikimoriApi(context.cacheDir).calendar() }
                }.getOrElse {
                    KLog.w("ReleaseNotifications", "daily calendar refresh failed: ${it.javaClass.simpleName}")
                    emptyList()
                }
                if (items.isNotEmpty()) ReleaseNotifications.syncFromCalendar(context, items)
            } finally {
                ReleaseNotifications.scheduleDailyCheck(context)
                pending.finish()
            }
        }.start()
    }
}
