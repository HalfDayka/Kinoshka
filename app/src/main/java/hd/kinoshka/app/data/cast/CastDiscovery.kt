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

    /**
     * Селектор для системного chooser'а. Только категория Cast: MediaRouteSelector
     * требует, чтобы маршрут поддерживал ВСЕ категории селектора, поэтому
     * добавление remote playback рядом с Cast отсекало обычные ТВ.
     */
    val selector: MediaRouteSelector = MediaRouteSelector.Builder()
        .addControlCategory(receiverCategory)
        .build()

    /**
     * Discovery-селектор по умолчанию — широкий EMPTY: он не сужает выдачу
     * MediaRouter, а Cast-провайдер всё равно запускает mDNS-поиск. Основной
     * селектор берём из CastContext.mergedSelector в пикере.
     */
    val discoverySelector: MediaRouteSelector = MediaRouteSelector.EMPTY

    fun isCastRoute(route: MediaRouter.RouteInfo): Boolean =
        route.supportsControlCategory(receiverCategory) || route.controlFilters.any { filter ->
            (0 until filter.countCategories()).any { index ->
                filter.getCategory(index).startsWith(CAST_CATEGORY_PREFIX)
            }
        }

    fun isRemoteDisplay(route: MediaRouter.RouteInfo): Boolean =
        route.supportsControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK) ||
            route.supportsControlCategory(remotePlaybackCategory)

    /**
     * Аудио-маршруты (наушники, колонки, группы) не показываем в списке
     * телевизоров. В mediarouter 1.9 старый DEVICE_TYPE_BLUETOOTH заменён
     * набором конкретных типов, поэтому проверяем все аудио-варианты.
     */
    fun isAudioRoute(route: MediaRouter.RouteInfo): Boolean = when (route.deviceType) {
        MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER,
        MediaRouter.RouteInfo.DEVICE_TYPE_REMOTE_SPEAKER,
        MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH_A2DP,
        MediaRouter.RouteInfo.DEVICE_TYPE_BUILTIN_SPEAKER,
        MediaRouter.RouteInfo.DEVICE_TYPE_WIRED_HEADSET,
        MediaRouter.RouteInfo.DEVICE_TYPE_WIRED_HEADPHONES,
        MediaRouter.RouteInfo.DEVICE_TYPE_USB_HEADSET,
        MediaRouter.RouteInfo.DEVICE_TYPE_HEARING_AID,
        MediaRouter.RouteInfo.DEVICE_TYPE_BLE_HEADSET,
        MediaRouter.RouteInfo.DEVICE_TYPE_HDMI_ARC,
        MediaRouter.RouteInfo.DEVICE_TYPE_HDMI_EARC,
        MediaRouter.RouteInfo.DEVICE_TYPE_GROUP -> true
        else -> false
    }

    /** Подпись под именем устройства в пикере. */
    fun subtitle(route: MediaRouter.RouteInfo): String = when {
        isCastRoute(route) -> "Google Cast"
        isRemoteDisplay(route) -> "Зеркалирование экрана"
        else -> route.description?.takeIf { it.isNotBlank() } ?: "Медиаустройство"
    }
}
