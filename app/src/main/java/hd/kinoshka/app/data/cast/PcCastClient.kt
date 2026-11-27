package hd.kinoshka.app.data.cast

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** One «Киношка» PC receiver found on the LAN. */
data class PcCastDevice(
    val host: String,
    val port: Int = PcCastClient.DEFAULT_PORT,
    val name: String = "Киношка (ПК)",
) {
    val endpoint: String get() = "http://$host:$port"
}

/** Currently selected cast target. null = Google Cast session (or nothing). */
object PcCastRouter {
    @Volatile
    var target: PcCastDevice? = null

    fun clear() {
        target = null
    }
}

object PcCastClient {
    const val DEFAULT_PORT = 45870
    private const val DISCOVERY_PORT = 45871
    private const val MAGIC = "KINOCAST_DISCOVER"

    /**
     * Дольше прежних 1400 мс: на Android широковещательный пакет иногда
     * доходит до ПК со второй-третьей попытки (энергосбережение Wi-Fi,
     * ретрансляция точки доступа). Отправляем 3 раза внутри окна.
     */
    const val DEFAULT_DISCOVERY_TIMEOUT_MS = 2000

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /** Handshake: returns the receiver info or null when the PC is not reachable. */
    suspend fun info(host: String, port: Int = DEFAULT_PORT): PcCastDevice? =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url("http://${host.trim()}:$port/info")
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching null
                    val body = response.body?.string().orEmpty()
                    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                    PcCastDevice(
                        host = host.trim(),
                        port = port,
                        name = obj?.get("name")?.asString?.takeIf { it.isNotBlank() }
                            ?: "Киношка (ПК)",
                    )
                }
            }.getOrNull()
        }

    /** Sends a resolved stream; the PC starts its own mpv window. */
    fun loadAsync(
        device: PcCastDevice,
        url: String,
        title: String,
        headers: Map<String, String>,
        onResult: (Boolean) -> Unit,
    ) {
        val payload = JsonObject().apply {
            addProperty("url", url)
            addProperty("title", title)
            val h = JsonObject()
            headers.forEach { (key, value) -> h.addProperty(key, value) }
            add("headers", h)
        }
        val request = Request.Builder()
            .url("${device.endpoint}/load")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        http.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Handler(Looper.getMainLooper()).post { onResult(false) }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val ok = response.isSuccessful
                response.close()
                Handler(Looper.getMainLooper()).post { onResult(ok) }
            }
        })
    }

    /** UDP broadcast discovery без multicast-lock (совместимый вход). */
    suspend fun discover(timeoutMs: Int = DEFAULT_DISCOVERY_TIMEOUT_MS): List<PcCastDevice> =
        discover(context = null, timeoutMs = timeoutMs)

    /**
     * UDP broadcast discovery; returns unique PCs that answered within [timeoutMs].
     *
     * Шлём magic не только на 255.255.255.255, но и на subnet-directed
     * broadcast каждого активного IPv4-интерфейса (ip | ~mask): часть
     * Android-прошивок/роутеров не пропускает limited broadcast, а адрес
     * подсети доходит. [context] нужен только для MulticastLock — без него
     * поиск тоже работает.
     */
    suspend fun discover(
        context: Context?,
        timeoutMs: Int = DEFAULT_DISCOVERY_TIMEOUT_MS,
    ): List<PcCastDevice> =
        withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, PcCastDevice>()
            val multicastLock = context?.let(::acquireMulticastLock)
            try {
                // Любая ошибка сокета/прав не должна ронять UI-пикер: просто
                // возвращаем то, что успели найти (возможно, ничего).
                runCatching {
                    DatagramSocket().use { socket ->
                        runCatching { socket.broadcast = true }
                        runCatching { socket.soTimeout = 250 }
                        val message = MAGIC.toByteArray(Charsets.UTF_8)
                        val targets = broadcastAddresses()
                        val deadline = System.currentTimeMillis() + timeoutMs
                        var rounds = 0
                        var nextSendAt = 0L
                        val buffer = ByteArray(2048)
                        while (System.currentTimeMillis() < deadline) {
                            val now = System.currentTimeMillis()
                            if (rounds < 3 && now >= nextSendAt) {
                                rounds++
                                targets.forEach { target ->
                                    runCatching {
                                        socket.send(
                                            DatagramPacket(message, message.size, target, DISCOVERY_PORT)
                                        )
                                    }
                                }
                                nextSendAt = now + 420
                            }
                            val packet = DatagramPacket(buffer, buffer.size)
                            try {
                                socket.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                continue
                            } catch (_: Exception) {
                                break
                            }
                            val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                            val obj = runCatching { JsonParser.parseString(text).asJsonObject }
                                .getOrNull() ?: continue
                            if (obj.get("magic")?.asString != "kinocast") continue
                            val host = packet.address.hostAddress ?: continue
                            val port = obj.get("port")?.asInt ?: DEFAULT_PORT
                            found[host] = PcCastDevice(
                                host = host,
                                port = port,
                                name = obj.get("name")?.asString ?: "Киношка (ПК)",
                            )
                        }
                    }
                }
            } finally {
                runCatching { multicastLock?.release() }
            }
            found.values.toList()
        }

    /** Limited broadcast + subnet-directed broadcast для всех активных IPv4-интерфейсов. */
    private fun broadcastAddresses(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        runCatching { targets += InetAddress.getByName("255.255.255.255") }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                if (!network.isUp || network.isLoopback) continue
                for (interfaceAddress in network.interfaceAddresses) {
                    val address = interfaceAddress.address as? Inet4Address ?: continue
                    interfaceAddress.broadcast?.let { targets += it }
                    subnetBroadcast(interfaceAddress)?.let { targets += it }
                }
            }
        }
        return targets.toList()
    }

    private fun subnetBroadcast(interfaceAddress: InterfaceAddress): InetAddress? = runCatching {
        val address = interfaceAddress.address as? Inet4Address ?: return@runCatching null
        val prefix = interfaceAddress.networkPrefixLength.toInt().coerceIn(1, 31)
        val mask = (-1 shl (32 - prefix))
        val ip = address.address.fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF) }
        val broadcast = ip or mask.inv()
        InetAddress.getByAddress(
            byteArrayOf(
                (broadcast ushr 24).toByte(),
                (broadcast ushr 16).toByte(),
                (broadcast ushr 8).toByte(),
                broadcast.toByte(),
            )
        )
    }.getOrNull()

    /**
     * Некоторые устройства не принимают broadcast без Wi-Fi multicast lock.
     * Разрешение CHANGE_WIFI_MULTICAST_STATE; любая ошибка — просто без lock.
     */
    private fun acquireMulticastLock(context: Context): WifiManager.MulticastLock? = runCatching {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return@runCatching null
        wifi.createMulticastLock("kinoshka-pc-discovery").apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()
}
