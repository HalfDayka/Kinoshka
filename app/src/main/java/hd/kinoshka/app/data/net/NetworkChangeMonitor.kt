package hd.kinoshka.app.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.data.source.SourceCacheInvalidator
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Чистая (не зависящая от Android) логика отслеживания смены активной сети.
 *
 * `ConnectivityManager` присылает `onAvailable`/`onCapabilitiesChanged` несколько раз для
 * одной и той же сети, поэтому монитор пропускает ключ через gate: смена фиксируется только
 * когда ключ непустой и отличается от текущего.
 *
 * Потокобезопасен: все операции синхронизированы общим lock (callback'и Android приходят
 * с binder-потока, а `currentKey` может читаться с главного).
 */
class NetworkChangeGate(initialKey: String? = null) {
    private val lock = Any()
    private var current: String? = initialKey?.takeIf { it.isNotBlank() }

    /** Ключ текущей активной сети или `null`, если сети нет. */
    val currentKey: String?
        get() = synchronized(lock) { current }

    /**
     * Отмечает доступную сеть с ключом [key].
     * Возвращает `true` только если ключ непустой и отличается от текущего; в этом случае
     * текущий ключ обновляется. Пустой ключ игнорируется.
     */
    fun onAvailable(key: String): Boolean {
        if (key.isBlank()) return false
        return synchronized(lock) {
            if (key == current) return@synchronized false
            current = key
            true
        }
    }

    /**
     * Отмечает потерю сети с ключом [key]. Сбрасывает текущий ключ только если он совпадает:
     * потеря «старой» сети после перехода на новую не должна стирать новую.
     */
    fun onLost(key: String) {
        if (key.isBlank()) return
        synchronized(lock) {
            if (key == current) current = null
        }
    }
}

/**
 * Мониторинг смены активной сети (Wi-Fi ↔ LTE, VPN on/off, возврат из офлайна).
 *
 * При смене сети (первый `onAvailable` для новой сети):
 *  1. [SourceCacheInvalidator.invalidateNetworkSensitiveCaches] сбрасывает `HostCooldown`,
 *     circuit breaker и network-sensitive кэши резолверов (изолированно, ошибки не роняют
 *     callback);
 *  2. слушатели [addListener] уведомляются на главном потоке (уже после инвалидации).
 *
 * `onLost` только сбрасывает текущий ключ: инвалидация произойдёт при следующем
 * `onAvailable` новой сети. `onCapabilitiesChanged` для текущей сети игнорируется, для
 * другого ключа трактуется как смена сети.
 */
object NetworkChangeMonitor {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var started = false
    private var connectivityManager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var gate = NetworkChangeGate()

    private val mainHandler: Handler? by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }

    /**
     * Запускает мониторинг. Идемпотентно: повторный вызов — no-op. Если
     * `ConnectivityManager` недоступен или регистрация не удалась, тихо выходит.
     */
    fun start(context: Context) {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val appContext = context.applicationContext ?: context
        val cm = runCatching {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull()
        if (cm == null) {
            synchronized(lock) { started = false }
            return
        }

        // Стартовый onAvailable для уже активной сети не считается сменой сети.
        val initialKey = runCatching { cm.activeNetwork?.let(::keyOf) }.getOrNull()
        val localGate = NetworkChangeGate(initialKey)

        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handleAvailable(network)
            }

            override fun onLost(network: Network) {
                val key = keyOf(network)
                synchronized(lock) { gate.onLost(key) }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                // Capabilities текущей сети (сигнал/скорость) меняются часто — это не смена сети.
                val key = keyOf(network)
                if (key == gate.currentKey) return
                handleAvailable(network)
            }
        }

        val registered = runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
        }.isSuccess
        synchronized(lock) {
            if (registered) {
                gate = localGate
                connectivityManager = cm
                callback = networkCallback
            } else {
                started = false
            }
        }
    }

    /** Добавляет слушателя смены сети; повторное добавление того же экземпляра игнорируется. */
    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    /** Удаляет ранее добавленного слушателя. */
    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun handleAvailable(network: Network) {
        val key = keyOf(network)
        val changed = synchronized(lock) { gate.onAvailable(key) }
        if (!changed) return
        runCatching { SourceCacheInvalidator.invalidateNetworkSensitiveCaches() }
        runCatching { AppDiagnostics.event("network changed → caches invalidated") }
        notifyListeners()
    }

    private fun notifyListeners() {
        val handler = mainHandler
        if (handler == null) {
            dispatchListeners()
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchListeners()
        } else {
            handler.post { dispatchListeners() }
        }
    }

    private fun dispatchListeners() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }

    private fun keyOf(network: Network): String = network.toString()
}
