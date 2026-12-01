package hd.kinoshka.app.data.cast

import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent

/**
 * Единые правила поиска Cast-устройств.
 *
 * Раньше и приложение, и системный фолбэк фильтровали маршруты строго по
 * `categoryForCast(DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)`. Телевизоры, которые
 * умеют только зеркалирование экрана или рекламируют Cast без default-receiver,
 * из-за этого не попадали в список — при том что системный экран Google Cast их
 * видел. Для discovery используем широкий EMPTY-селектор, а совместимость с
 * приёмником проверяем отдельно при выборе маршрута.
 */
object CastDiscovery {

    /** Every Cast route advertises a category with this prefix, whatever its app id. */
    private const val CAST_CATEGORY_PREFIX = "com.google.android.gms.cast.CATEGORY_CAST"

    private val receiverCategory: String = CastMediaControlIntent.categoryForCast(
        CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
    )
    private val remotePlaybackCategory: String =
        CastMediaControlIntent.categoryForRemotePlayback()

    /** Селектор для системного chooser'а: все реально кастуемые маршруты. */
    val selector: MediaRouteSelector = MediaRouteSelector.Builder()
        .addControlCategory(receiverCategory)
        .addControlCategory(remotePlaybackCategory)
        .addControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK)
        .build()

    /**
     * Селектор для прослушивания списка. Здесь нельзя использовать «голый»
     * префикс CATEGORY_CAST: MediaRouter не матчит маршруты по префиксу, и
     * Cast-провайдер вообще не начинал discovery — системный Google Cast видел
     * ТВ, а приложение нет. Поэтому просим реальную категорию default-receiver
     * (её рекламирует Android TV/Chromecast) плюс remote playback для зеркалинга.
     */
    val discoverySelector: MediaRouteSelector = MediaRouteSelector.Builder()
        .addControlCategory(receiverCategory)
        .addControlCategory(remotePlaybackCategory)
        .addControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK)
        .build()

    fun isCastRoute(route: MediaRouter.RouteInfo): Boolean =
        route.supportsControlCategory(receiverCategory) || route.controlFilters.any { filter ->
            (0 until filter.countCategories()).any { index ->
                filter.getCategory(index).startsWith(CAST_CATEGORY_PREFIX)
            }
        }

    fun isRemoteDisplay(route: MediaRouter.RouteInfo): Boolean =
        route.supportsControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK) ||
            route.supportsControlCategory(remotePlaybackCategory)

    /** Подпись под именем устройства в пикере. */
    fun subtitle(route: MediaRouter.RouteInfo): String = when {
        isCastRoute(route) -> "Google Cast"
        isRemoteDisplay(route) -> "Зеркалирование экрана"
        else -> route.description?.takeIf { it.isNotBlank() } ?: "Медиаустройство"
    }
}
