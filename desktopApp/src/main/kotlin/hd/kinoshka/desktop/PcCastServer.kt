package hd.kinoshka.desktop

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets

data class PcCastRequest(
    val url: String,
    val title: String,
    val headers: Map<String, String>,
)

/** Bridges the LAN HTTP receiver to the Compose state that opens PlayerWindow. */
object PcCastBridge {
    // Буферизованный канал, а не SharedFlow: запрос с телефона может прийти
    // раньше, чем LaunchedEffect начнёт collect (старт приложения, Home ещё
    // не скомпонован). Канал придерживает его до первого получателя.
    private val channel = Channel<PcCastRequest>(capacity = Channel.BUFFERED)

    val requests: Flow<PcCastRequest> = channel.receiveAsFlow()

    internal fun submit(request: PcCastRequest) {
        channel.trySend(request)
    }
}

/**
 * Minimal Kino-specific cast receiver for the PC.
 *
 * The phone sends the already-resolved stream URL + headers over the local
 * network; the PC opens its normal mpv player window. This is deliberately not
 * a Google Cast receiver (that would need a registered CASTV2 app).
 *
 * HTTP живёт на 0.0.0.0:PORT, discovery — UDP на 0.0.0.0:DISCOVERY_PORT.
 * Дискавери необязателен: если Windows/брандмауэр не дал забиндить UDP,
 * HTTP всё равно работает и ПК можно подключить вручную по IP.
 */
class PcCastServer private constructor(
    private val http: HttpServer,
    private val discovery: DatagramSocket?,
    private val discoveryThread: Thread?,
    val receiverName: String,
    val lanIp: String?,
    val discoveryError: String?,
) {
    @Volatile private var running = true

    val port: Int get() = PORT
    val isRunning: Boolean get() = running
    val endpointUrl: String? get() = lanIp?.let { "http://$it:$PORT" }

    fun stop() {
        running = false
        runCatching { http.stop(0) }
        runCatching { discovery?.close() }
        runCatching { discoveryThread?.interrupt() }
    }

    companion object {
        const val PORT = 45870
        private const val DISCOVERY_PORT = 45871
        private const val DISCOVERY_MAGIC = "KINOCAST_DISCOVER"

        /** Причина, почему [start] вернул null (порт занят, нет прав и т.п.). */
        @Volatile
        var lastError: String? = null
            private set

        fun start(): PcCastServer? {
            lastError = null
            val name = buildReceiverName()
            val lanIp = findLanIpv4()

            val server = try {
                HttpServer.create(InetSocketAddress("0.0.0.0", PORT), 0)
            } catch (e: Exception) {
                lastError = "Не удалось занять порт $PORT: ${e.message ?: e::class.simpleName}"
                println("[Kino] PC cast receiver: $lastError")
                return null
            }

            try {
                server.createContext("/info") { exchange ->
                    if (exchange.requestMethod != "GET") {
                        exchange.respond(405, """{"error":"method"}""")
                        return@createContext
                    }
                    exchange.respond(200, infoJson(name, lanIp).toString())
                }
                // Health-алиас: удобно проверять из браузера/телефона, что
                // приёмник действительно слушает LAN.
                server.createContext("/health") { exchange ->
                    if (exchange.requestMethod != "GET") {
                        exchange.respond(405, """{"error":"method"}""")
                        return@createContext
                    }
                    exchange.respond(200, infoJson(name, lanIp).apply { addProperty("ok", true) }.toString())
                }
                server.createContext("/load") { exchange ->
                    if (exchange.requestMethod != "POST") {
                        exchange.respond(405, """{"error":"method"}""")
                        return@createContext
                    }
                    val raw = exchange.requestBody.bufferedReader().use { it.readText() }
                    val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                    val url = obj?.get("url")?.asString
                    if (obj == null || url.isNullOrBlank()) {
                        exchange.respond(400, """{"error":"url"}""")
                        return@createContext
                    }
                    val headers = LinkedHashMap<String, String>()
                    obj.getAsJsonObject("headers")?.entrySet()?.forEach { (key, value) ->
                        runCatching { headers[key] = value.asString }
                    }
                    PcCastBridge.submit(
                        PcCastRequest(
                            url = url,
                            title = obj.get("title")?.asString ?: "Киношка",
                            headers = headers,
                        )
                    )
                    println("[Kino] PC cast receiver: load \"${obj.get("title")?.asString.orEmpty()}\"")
                    exchange.respond(200, """{"ok":true}""")
                }
                server.start()
            } catch (e: Exception) {
                runCatching { server.stop(0) }
                lastError = "HTTP-приёмник не запустился: ${e.message ?: e::class.simpleName}"
                println("[Kino] PC cast receiver: $lastError")
                return null
            }

            // Дискавери — best effort: без него остаётся ручной ввод IP.
            var discovery: DatagramSocket? = null
            var discoveryError: String? = null
            var discoveryThread: Thread? = null
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress("0.0.0.0", DISCOVERY_PORT))
                }
                discovery = socket
                discoveryThread = Thread({
                    val buffer = ByteArray(512)
                    val reply = JsonObject().apply {
                        addProperty("magic", "kinocast")
                        addProperty("api", 1)
                        addProperty("name", name)
                        addProperty("port", PORT)
                        addProperty("ip", lanIp ?: "")
                    }.toString().toByteArray(StandardCharsets.UTF_8)
                    while (!Thread.currentThread().isInterrupted) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        val received = runCatching { socket.receive(packet) }.isSuccess
                        if (!received) {
                            if (socket.isClosed) break
                            continue
                        }
                        val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                        if (text.contains(DISCOVERY_MAGIC)) {
                            // Отвечаем ровно на источник пакета: широковещательный
                            // ответ Windows/роутеры режут чаще.
                            runCatching {
                                socket.send(
                                    DatagramPacket(
                                        reply,
                                        reply.size,
                                        packet.address,
                                        packet.port,
                                    )
                                )
                            }
                        }
                    }
                }, "kino-pc-cast-discovery").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                runCatching { discovery?.close() }
                discovery = null
                discoveryThread = null
                discoveryError = "UDP-поиск недоступен: ${e.message ?: e::class.simpleName}"
                println("[Kino] PC cast receiver: $discoveryError (ручной IP продолжит работать)")
            }

            val endpoint = lanIp?.let { "http://$it:$PORT" } ?: "http://<IP-компьютера>:$PORT"
            println("[Kino] PC cast receiver: $endpoint ($name), discovery=${discovery != null}")
            return PcCastServer(server, discovery, discoveryThread, name, lanIp, discoveryError)
        }

        private fun infoJson(name: String, lanIp: String?): JsonObject = JsonObject().apply {
            addProperty("api", 1)
            addProperty("name", name)
            addProperty("port", PORT)
            addProperty("ip", lanIp ?: "")
            addProperty("url", lanIp?.let { "http://$it:$PORT" } ?: "")
        }

        private fun buildReceiverName(): String {
            val host = System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() }
            return if (host != null) "Киношка · $host" else "Киношка"
        }

        /** Первый LAN IPv4 (без loopback/link-local); VPN/виртуалки идут после обычных. */
        private fun findLanIpv4(): String? {
            val addresses = ArrayList<Pair<String, Inet4Address>>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (interfaces.hasMoreElements()) {
                    val network = interfaces.nextElement()
                    if (!network.isUp || network.isLoopback) continue
                    val interfaceName = network.name.lowercase()
                    for (interfaceAddress in network.interfaceAddresses) {
                        val address = interfaceAddress.address as? Inet4Address ?: continue
                        if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                        addresses += interfaceName to address
                    }
                }
            }
            if (addresses.isEmpty()) return null
            val virtualHints = listOf("virtual", "vmware", "vbox", "vethernet", "tap", "tun", "vpn", "docker", "wsl")
            val preferred = addresses.firstOrNull { (iface, address) ->
                virtualHints.none { it in iface } && isPrivateLan(address)
            } ?: addresses.firstOrNull { (_, address) -> isPrivateLan(address) }
                ?: addresses.firstOrNull { (iface, _) -> virtualHints.none { it in iface } }
                ?: addresses.first()
            return preferred.second.hostAddress
        }

        private fun isPrivateLan(address: Inet4Address): Boolean {
            val bytes = address.address
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            return first == 10 ||
                (first == 172 && second in 16..31) ||
                (first == 192 && second == 168)
        }

        private fun HttpExchange.respond(code: Int, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            responseHeaders.set("Cache-Control", "no-store")
            responseHeaders.set("Access-Control-Allow-Origin", "*")
            sendResponseHeaders(code, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }
    }
}
