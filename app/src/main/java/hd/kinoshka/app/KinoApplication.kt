package hd.kinoshka.app

import android.app.Application
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class KinoApplication : Application(), ImageLoaderFactory {

    private val appScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
    )

    override fun onCreate() {
        super.onCreate()

        // Диагностика (краш-хендлер + буфер событий + mpv-логи) — как можно раньше,
        // чтобы ловить даже сбои ранней инициализации.
        hd.kinoshka.app.data.diagnostics.AppDiagnostics.init(this)
        // Конфигурация отчётов о попытках воспроизведения (shared не знает BuildConfig).
        hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime.configure(
            BuildConfig.VERSION_NAME,
            "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        )
        // Debug-only loopback control API (`/state`, `/resolve`, `/open`); no-op in release.
        hd.kinoshka.app.debug.DebugBridge.init(this)
        // Мониторинг смены сети: сбрасывает network-sensitive кэши/breaker и уведомляет плеер.
        hd.kinoshka.app.data.net.NetworkChangeMonitor.start(this)

        // Нативное Rust-ядро: резолверы и turbo-разбор ddbb. libmpv-JNI живёт
        // в общем модуле app.mpvox:mpv-engine и инициализируется KinoMpvLib.
        hd.kinoshka.app.data.source.KinoSourceNative.install()

        // HTTP-логи OkHttp (каждая строка запроса/ответа в logcat) — только в дебаге.
        // Должны выставиться до первого построения ApiClient-синглтонов.
        hd.kinoshka.app.data.api.ApiClient.httpLoggingEnabled = BuildConfig.DEBUG

        // Прокси для заблокированных источников (вебмастер-трио, хентай, YouTube). Глобальная
        // настройка: клиенты читают её на каждый запрос через StreamProxySelector, mpv — при
        // каждом loadfile, так что применится без перезапуска после правки в настройках.
        // Список из страниц в стиле Telegram; legacy-ключ — fallback для старых настроек.
        hd.kinoshka.app.data.source.StreamProxyConfig.proxyUrl = runCatching {
            val prefs = getSharedPreferences("kinoshka_app_settings", MODE_PRIVATE)
            val enabled = prefs.getBoolean("stream_proxy_enabled", false)
            val listJson = prefs.getString("stream_proxy_list", null).orEmpty()
            val list = if (listJson.isBlank()) {
                emptyList()
            } else {
                hd.kinoshka.app.ui.screens.decodeProxiesFromJson(listJson)
            }
            val activeId = prefs.getString("stream_proxy_active_id", null)
            if (enabled) {
                list.firstOrNull { it.id == activeId }?.toProxyUrl()
                    ?: prefs.getString("stream_proxy_url", null)
            } else {
                null
            }
        }.getOrNull() ?: getSharedPreferences(
            "kinoshka_app_settings", MODE_PRIVATE
        ).getString("stream_proxy_url", null)

        // Анонимная статистика запускается ниже; здесь — привязка Filmix (device-code flow).
        hd.kinoshka.app.data.local.FilmixAuthRuntime.install(
            hd.kinoshka.app.data.local.FilmixAuthStore(this)
        )

        // Свои источники (вариант A): реестр имён, прокси-хосты и health-провайдер
        // поднимаются из стора; дальше сохранения/удаления синкают рантайм сами.
        runCatching {
            hd.kinoshka.app.data.source.syncCustomSourceRuntime {
                hd.kinoshka.app.data.local.UserStateStore(this).getCustomSources()
            }
        }

        // Google Cast: без инициализации CastContext на старте его MediaRouter-
        // провайдер не регистрируется до открытия каст-пикера. Системный экран
        // Google Cast видел ТВ, а приложение — только Bluetooth-наушники.
        // Инициализация лёгкая и асинхронная; на ТВ она просто не используется.
        runCatching {
            com.google.android.gms.cast.framework.CastContext.getSharedInstance(this)
        }

        // Initialize Koin for mpvEx
        startKoin {
            androidContext(this@KinoApplication)
            modules(
                app.marlboroadvance.mpvex.di.PreferencesModule,
                app.marlboroadvance.mpvex.di.DatabaseModule,
                app.marlboroadvance.mpvex.di.FileManagerModule,
                app.marlboroadvance.mpvex.di.domainModule,
            )
        }

        // Headless-WebView stream extractor needs an application context.
        hd.kinoshka.app.data.source.WebViewStreamHarvester.init(this)
        // Мосты общих (shared) резолверов к Android-механике: ddbb-харвест и события диагностики.
        // Маппим app-тип Harvested в тип моста: у каждого модуля свой data class (одинаковые поля).
        hd.kinoshka.app.data.source.DdbbHarvestBridge.harvester =
            { embedUrl, pageReferer, timeoutMs, framed, wrapperBaseUrl ->
                hd.kinoshka.app.data.source.WebViewStreamHarvester.harvest(
                    embedUrl,
                    pageReferer,
                    timeoutMs,
                    framed,
                    wrapperBaseUrl,
                )
                    ?.let { hd.kinoshka.app.data.source.DdbbHarvestBridge.Harvested(it.url, it.referer, it.headers) }
            }
        hd.kinoshka.app.data.diagnostics.SharedDiag.sink =
            { message -> hd.kinoshka.app.data.diagnostics.AppDiagnostics.event(message) }

        // Кадры «Кадров» из видео и дисковой кэш каталога 18+ пишутся в кэш приложения.
        hd.kinoshka.app.data.source.HentaiStreamResolver.init(cacheDir)
        // Код JS-плагинов (вариант C) живёт в файлах (персистентно, не в кэше).
        hd.kinoshka.app.data.source.JsPluginStore.init(filesDir)
        // Кэш витрины каталога плагинов — там же.
        hd.kinoshka.app.data.source.PluginCatalog.init(filesDir)
        // Подписанная удалённая конфигурация источников: публичный ключ берётся из
        // BuildConfig.REMOTE_CONFIG_PUBLIC_KEY (пусто по умолчанию — доставка выключена,
        // сеть не используется, кэш не применяется). При заданном ключе конфиг
        // обновляется в фоне после init и переживает перезапуск через кэш.
        val remoteConfigPublicKey = BuildConfig.REMOTE_CONFIG_PUBLIC_KEY.trim()
        val remoteConfigPublicKeyOrNull = remoteConfigPublicKey.takeIf { it.isNotEmpty() }
        hd.kinoshka.app.data.source.RemoteConfigStore.configureVerification(
            publicKeyProvider = { remoteConfigPublicKeyOrNull },
            appVersionCodeProvider = { BuildConfig.VERSION_CODE }
        )
        hd.kinoshka.app.data.source.RemoteConfigStore.init(filesDir)
        runCatching {
            hd.kinoshka.app.data.source.RemoteConfigUpdater.refreshInBackground(
                scope = appScope,
                publicKey = remoteConfigPublicKey,
                appVersionCode = BuildConfig.VERSION_CODE,
                url = BuildConfig.REMOTE_CONFIG_URL
            )
        }
        // Каталог hanime (теги/трейлер/кадры 18+) больше не греется на старте:
        // он нужен только разделу «Хентай» и грузится при его открытии.

        // Офлайн-библиотека: подхват персистентного списка скачанных серий.
        hd.kinoshka.app.data.download.EpisodeDownloadManager.init(this)

        // Уведомления о выходе серий: канал + восстановление ежедневной проверки.
        hd.kinoshka.app.data.notifications.ReleaseNotifications.init(this)

        // Rutracker: восстановление сессии трекера для шита «Торренты» (без входа
        // раздачи Rutracker не ищутся; пароль не хранится — только кука сессии).
        hd.kinoshka.app.data.source.RutrackerResolver.attachPrefs(
            hd.kinoshka.app.data.local.KinoPrefs.from(this)
        )
        // HDRezka: user-selected mirror (or auto fallback across the known list).
        hd.kinoshka.app.data.source.HdrezkaApi.attachPrefs(
            hd.kinoshka.app.data.local.KinoPrefs.from(this)
        )

        // Авточистка временных файлов по лимитам из «Память и хранилище» (фоном, no-op при выкл. тумблере).
        appScope.launch {
            runCatching { hd.kinoshka.app.data.storage.StorageUsageManager.enforceLimits(this@KinoApplication) }
        }

        // Офлайн-индекс Shikimori для импорта Anixart: ридер бандла
        // (ленивый — читается только при первом catch-up; в APK лежит
        // распакованным shiki_index.json — пайплайн ассетов сам разжал .gz).
        hd.kinoshka.app.data.source.ShikiIndexBridge.provider = {
            runCatching { assets.open("shiki_index.json").readBytes() }.getOrNull()
        }

        // Per-episode watch progress for the movie/series episode picker (same Room states the
        // player writes: ks_series_<kp>_s<season>e<episode>).
        hd.kinoshka.app.data.playback.SeriesProgressBridge.provider = { kinopoiskId ->
            runCatching {
                val repository = org.koin.core.context.GlobalContext.get()
                    .get<app.marlboroadvance.mpvex.domain.playbackstate.repository.PlaybackStateRepository>()
                val prefix = "ks_series_${kinopoiskId}_s"
                repository.getStatesByTitlePrefix(prefix).mapNotNull { state ->
                    val match = Regex("""^ks_series_${kinopoiskId}_s(\d+)e(\d+)$""")
                        .find(state.mediaTitle) ?: return@mapNotNull null
                    val total = state.lastPosition + state.timeRemaining
                    val fraction = when {
                        state.hasBeenWatched -> 1f
                        state.timeRemaining > 0 && total > 0 ->
                            (state.lastPosition.toFloat() / total).coerceIn(0f, 1f)
                        else -> 0f
                    }
                    (match.groupValues[1].toInt() to match.groupValues[2].toInt()) to fraction
                }.toMap()
            }.getOrDefault(emptyMap())
        }

        // Импорт Anixart: детерминированный прогресс catch-up (total>0; фаза
        // «Добираем обложки» неопределённая и сервиса не требует) поднимает
        // foreground-сервис с системным уведомлением. Гасится сервис сам —
        // по опустевшей шине, с итоговым «завершено».
        appScope.launch {
            hd.kinoshka.app.ui.screens.AnixartImportBus.flow.collect { p ->
                if (p != null && p.total > 0) {
                    hd.kinoshka.app.data.sync.AnixartImportService.start(this@KinoApplication)
                }
            }
        }

        // Анонимная статистика запусков для веб-админки. Один ping в день,
        // в фоне; сбой сети не влияет на старт приложения.
        runCatching {
            hd.kinoshka.app.data.telemetry.UsageTelemetry.ping(
                hd.kinoshka.app.data.local.KinoPrefs.from(this),
                BuildConfig.VERSION_NAME,
                "android"
            )
        }

        // Initialize FastThumbnails from mpv-android-lib
        `is`.xyz.mpv.FastThumbnails.initialize(this)
    }

    override fun newImageLoader(): ImageLoader {
        // Лимит дискового кэша изображений выбирается в «Настройки → Память и хранилище»
        // (применяется после перезапуска: Coil строит синглтон один раз на процесс).
        val imageLimitMb = hd.kinoshka.app.data.storage.StorageUsageManager.getImageLimitMb(this)
        val imageHttpCache = Cache(cacheDir.resolve("http_image_cache"), 32L * 1024L * 1024L)
        val imageClient = OkHttpClient.Builder()
            // Тот же DNS, что у стрим-резолверов: на РФ-сетях системный DNS отравлен
            // для части хостов с картинками (зеркала каталогов, shikimori-CDN) — без DoH
            // найденные резолвером кадры/постеры не скачивались самим загрузчиком.
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .cache(imageHttpCache)
            // HD-постеры идут с зеркала smarthard; если оно недоступно, ждать
            // дефолтные 10–15 с на каждую плитку нельзя — быстрый фолбэк ниже.
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(imageClient)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(imageLimitMb * 1024L * 1024L)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
    }
}

