package hd.kinoshka.app.data.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Снимок состояния Cast-поиска для разбора «ТВ не виден».
 *
 * Всё хранится только в памяти процесса: никаких файлов и отправок. Пикер
 * обновляет снимок при открытии, при каждом изменении маршрутов и по кнопке
 * «Пересканировать», а затем отдаёт [dump] в UI и в logcat под тегом
 * [TAG]. Этого достаточно, чтобы по одному тексту понять, где обрывается
 * цепочка: разрешение → сеть → селектор → MediaRouter → CastContext.
 */
object CastDiagnostics {

    const val TAG = "CastDiagnostics"

    private const val MAX_ROUTES = 200
    private const val LOG_CHUNK_SIZE = 3_500
    private const val NOT_COLLECTED = "ещё не собрано"

    private data class PermissionRecord(
        val name: String,
        val declared: Boolean,
        val granted: Boolean,
        val note: String,
    )

    private data class RouteRecord(
        val name: String,
        val enabled: Boolean,
        val isDefault: Boolean,
        val castCapable: Boolean,
        val remoteDisplay: Boolean,
        val deviceType: Int,
        val connectionState: Int,
        val description: String?,
        val categories: List<String>,
    )

    private var permissions: List<PermissionRecord> = emptyList()
    private var network: String = NOT_COLLECTED
    private var discoverySelector: List<String> = emptyList()
    private var chooserSelector: List<String> = emptyList()
    private var routes: List<RouteRecord> = emptyList()
    private var routesCollectedAt: Long = 0L
    private var castContext: String = "ещё не проверялся"
    private var probeCount: Int = 0
    private var probeReason: String = "—"
    private var probeAt: Long = 0L
    private var targetSdk: Int = 0

    /**
     * Полный срез окружения + текущих маршрутов. Вызывать при открытии пикера
     * и при каждом пересканировании, до/после перерегистрации callback'а.
     */
    @Synchronized
    fun probe(context: Context, router: MediaRouter, reason: String) {
        val appContext = context.applicationContext
        probeCount++
        probeReason = reason
        probeAt = System.currentTimeMillis()
        targetSdk = appContext.applicationInfo.targetSdkVersion
        permissions = collectPermissions(appContext)
        network = collectNetwork(appContext)
        discoverySelector = collectCategories(CastDiscovery.discoverySelector)
        chooserSelector = collectCategories(CastDiscovery.selector)
        routes = snapshotRoutes(router)
        routesCollectedAt = System.currentTimeMillis()
        castContext = collectCastContext(appContext)
    }

    /** Только маршруты: вызывается из onRouteAdded/Changed/Removed без полного probe. */
    @Synchronized
    fun recordRoutes(router: MediaRouter) {
        routes = snapshotRoutes(router)
        routesCollectedAt = System.currentTimeMillis()
    }

    /** Плоский текст для показа в пикере, копирования и logcat. */
    @Synchronized
    fun dump(): String = buildString {
        appendLine("Kino Cast diagnostics")
        appendLine("время: ${formatTime(probeAt)}")
        appendLine(
            "Android: API ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE}), " +
                "targetSdk=$targetSdk"
        )
        appendLine("probe: #$probeCount · $probeReason")
        appendLine()

        appendLine("[Разрешения]")
        if (permissions.isEmpty()) {
            appendLine("  $NOT_COLLECTED")
        } else {
            permissions.forEach { permission ->
                appendLine(
                    "  ${permission.name}: ${if (permission.granted) "granted" else "DENIED"}" +
                        " · declared=${permission.declared} · ${permission.note}"
                )
            }
        }
        appendLine()

        appendLine("[Сеть]")
        appendLine("  $network")
        appendLine()

        appendLine("[Селекторы]")
        appendLine("  discoverySelector (${discoverySelector.size}):")
        discoverySelector.forEach { appendLine("    - $it") }
        appendLine("  chooserSelector (${chooserSelector.size}):")
        chooserSelector.forEach { appendLine("    - $it") }
        appendLine()

        appendLine("[CastContext]")
        castContext.lineSequence().forEach { appendLine("  $it") }
        appendLine()

        appendLine(
            "[Маршруты] всего=${routes.size} " +
                "(mediaRouter.routes, включая default/disabled), " +
                "срез ${formatTime(routesCollectedAt)}"
        )
        if (routes.isEmpty()) {
            appendLine("  MediaRouter не знает ни одного маршрута — поиск не дошёл до провайдера.")
        } else {
            routes.forEachIndexed { index, route ->
                appendLine(
                    "  ${index + 1}. \"${oneLine(route.name)}\"" +
                        " enabled=${route.enabled}" +
                        " default=${route.isDefault}" +
                        " cast=${route.castCapable}" +
                        " mirror=${route.remoteDisplay}" +
                        " device=${deviceTypeLabel(route.deviceType)}(${route.deviceType})" +
                        " connection=${connectionStateLabel(route.connectionState)}" +
                        " desc=\"${oneLine(route.description.orEmpty())}\""
                )
                if (route.categories.isNotEmpty()) {
                    appendLine("     categories: ${route.categories.joinToString("; ")}")
                }
            }
        }
    }

    /** Пишет полный дамп в logcat, не теряя хвост на лимите одной строки. */
    fun log() {
        dump().chunked(LOG_CHUNK_SIZE).forEach { chunk -> Log.i(TAG, chunk) }
    }

    private fun collectPermissions(context: Context): List<PermissionRecord> {
        val declared = declaredPermissions(context)
        val nearby = Manifest.permission.NEARBY_WIFI_DEVICES
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        return listOf(
            PermissionRecord(
                name = "NEARBY_WIFI_DEVICES",
                declared = nearby in declared,
                granted = isGranted(context, nearby),
                note = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "runtime, Android 13+ (mDNS/NSD)"
                } else {
                    "не запрашивается до Android 13"
                },
            ),
            PermissionRecord(
                name = "ACCESS_FINE_LOCATION",
                declared = fine in declared,
                granted = isGranted(context, fine),
                note = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "не запрашивается: maxSdkVersion=32"
                } else {
                    "runtime, Android 12 и ниже"
                },
            ),
        )
    }

    private fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun declaredPermissions(context: Context): Set<String> {
        val packageManager = context.packageManager
        return runCatching {
            val flags = PackageManager.GET_PERMISSIONS
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(context.packageName, flags)
            }
            info.requestedPermissions?.toSet().orEmpty()
        }.getOrDefault(emptySet())
    }

    private fun collectNetwork(context: Context): String {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: return "ConnectivityManager недоступен"
        return buildString {
            val network = runCatching { connectivity.activeNetwork }.getOrNull()
            append("active=")
            append(if (network == null) "нет" else "да")

            val caps = network?.let {
                runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull()
            }
            if (caps != null) {
                append(", transport=").append(transportLabel(caps))
                append(", internet=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                append(", validated=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                append(", notMetered=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                append(", down=").append(caps.linkDownstreamBandwidthKbps).append("kbps")
            } else {
                append(", capabilities=н/д")
            }

            val link = network?.let {
                runCatching { connectivity.getLinkProperties(it) }.getOrNull()
            }
            if (link != null) {
                append(", iface=").append(link.interfaceName ?: "н/д")
                val addresses = link.linkAddresses.map { address ->
                    "${address.address.hostAddress}/${address.prefixLength}"
                }
                if (addresses.isNotEmpty()) {
                    append(", addr=").append(addresses.joinToString(","))
                }
            }

            val wifi = context.getSystemService(WifiManager::class.java)
            if (wifi != null) {
                @Suppress("DEPRECATION")
                val wifiEnabled = runCatching { wifi.isWifiEnabled }.getOrNull()
                append(", wifiEnabled=").append(wifiEnabled ?: "н/д")
            }
        }
    }

    private fun transportLabel(caps: NetworkCapabilities): String = buildList {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("WIFI")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ETHERNET")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("CELLULAR")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("BLUETOOTH")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
    }.joinToString("+").ifEmpty { "NONE" }

    private fun collectCategories(selector: MediaRouteSelector): List<String> =
        runCatching { selector.controlCategories.toList() }
            .getOrElse { listOf("ошибка чтения: ${it.javaClass.simpleName}") }

    private fun snapshotRoutes(router: MediaRouter): List<RouteRecord> {
        val all = runCatching { router.routes }.getOrElse { emptyList() }
        return all.take(MAX_ROUTES).map { route ->
            RouteRecord(
                name = route.name,
                enabled = route.isEnabled,
                isDefault = route.isDefault,
                castCapable = runCatching { CastDiscovery.isCastRoute(route) }.getOrDefault(false),
                remoteDisplay = runCatching { CastDiscovery.isRemoteDisplay(route) }.getOrDefault(false),
                deviceType = route.deviceType,
                connectionState = route.connectionState,
                description = route.description,
                categories = runCatching {
                    route.controlFilters.flatMap { filter ->
                        (0 until filter.countCategories()).map { index -> filter.getCategory(index) }
                    }.distinct()
                }.getOrDefault(emptyList()),
            )
        }
    }

    private fun collectCastContext(context: Context): String {
        val startedAt = SystemClock.elapsedRealtime()
        return runCatching {
            val castContext = CastContext.getSharedInstance(context)
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val state = runCatching { castContext.castState }.getOrNull()
            val receiver = runCatching { castContext.castOptions.receiverApplicationId }.getOrNull()
            val mergedCategories = runCatching {
                castContext.mergedSelector?.controlCategories?.toList()
            }.getOrNull()
            buildString {
                append("available (").append(elapsedMs).append(" ms)")
                append(", state=").append(castStateLabel(state))
                append(", receiver=").append(receiver ?: "н/д")
                mergedCategories?.let { categories ->
                    appendLine()
                    append("mergedSelector (").append(categories.size).append("): ")
                    append(categories.joinToString("; "))
                }
            }
        }.getOrElse { error ->
            "ERROR ${error.javaClass.simpleName}: ${error.message ?: "без сообщения"}"
        }
    }

    private fun castStateLabel(state: Int?): String = when (state) {
        CastState.NO_DEVICES_AVAILABLE -> "NO_DEVICES_AVAILABLE(${CastState.NO_DEVICES_AVAILABLE})"
        CastState.NOT_CONNECTED -> "NOT_CONNECTED(${CastState.NOT_CONNECTED})"
        CastState.CONNECTING -> "CONNECTING(${CastState.CONNECTING})"
        CastState.CONNECTED -> "CONNECTED(${CastState.CONNECTED})"
        null -> "н/д"
        else -> "UNKNOWN($state)"
    }

    private fun deviceTypeLabel(type: Int): String = when (type) {
        MediaRouter.RouteInfo.DEVICE_TYPE_TV -> "TV"
        MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER -> "SPEAKER"
        MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH_A2DP -> "BLUETOOTH"
        MediaRouter.RouteInfo.DEVICE_TYPE_AUDIO_VIDEO_RECEIVER -> "AV_RECEIVER"
        MediaRouter.RouteInfo.DEVICE_TYPE_TABLET -> "TABLET"
        MediaRouter.RouteInfo.DEVICE_TYPE_TABLET_DOCKED -> "TABLET_DOCKED"
        MediaRouter.RouteInfo.DEVICE_TYPE_COMPUTER -> "COMPUTER"
        MediaRouter.RouteInfo.DEVICE_TYPE_GAME_CONSOLE -> "GAME_CONSOLE"
        MediaRouter.RouteInfo.DEVICE_TYPE_CAR -> "CAR"
        MediaRouter.RouteInfo.DEVICE_TYPE_SMARTWATCH -> "SMARTWATCH"
        MediaRouter.RouteInfo.DEVICE_TYPE_GROUP -> "GROUP"
        else -> "UNKNOWN"
    }

    private fun connectionStateLabel(state: Int): String = when (state) {
        MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED -> "DISCONNECTED"
        MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING -> "CONNECTING"
        MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED -> "CONNECTED"
        else -> "UNKNOWN"
    }

    private fun oneLine(value: String): String = value.replace('\n', ' ').replace('\r', ' ').trim()

    private fun formatTime(timeMs: Long): String =
        if (timeMs <= 0L) "—" else SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(Date(timeMs))
}
