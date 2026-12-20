package hd.kinoshka.app.debug

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import hd.kinoshka.app.BuildConfig
import hd.kinoshka.app.MainActivity
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.data.diagnostics.DebugState
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptFormatter
import hd.kinoshka.app.data.diagnostics.PlaybackAttemptStore
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.source.AnimeStreamResolver
import hd.kinoshka.app.data.source.AnixartVideoResolver
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.HentaiProvider
import hd.kinoshka.app.data.source.HentaiStreamResolver
import hd.kinoshka.app.data.source.PlaybackSources
import hd.kinoshka.app.data.source.RemoteConfigStore
import hd.kinoshka.app.data.source.SourceCircuitBreaker
import hd.kinoshka.app.data.source.SourceHealth
import hd.kinoshka.app.data.source.SourceHealthChecker
import hd.kinoshka.app.data.source.SourcePassiveHealth
import hd.kinoshka.app.data.source.WebmasterStreamSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Debug-only loopback control bridge. It lets an adb/CI script drive the app without taps or
 * screenshots:
 *
 *  adb forward tcp:18765 tcp:18765
 *  curl http://127.0.0.1:18765/state
 *  curl "http://127.0.0.1:18765/resolve?title=Фрирен&shim=52991&source=ANIXART&ep=1"
 *  curl "http://127.0.0.1:18765/open?screen=details&id=..."
 *
 * Release builds never start the server. State is also written to files/debug-state.json for
 * `adb shell run-as <pkg> cat files/debug-state.json`.
 */
object DebugBridge {
    private const val PORT = 18765
    private var server: NanoHTTPD? = null
    private var appContext: Context? = null

    fun init(context: Context) {
        if (!BuildConfig.DEBUG || server != null) return
        appContext = context.applicationContext
        DebugState.screen("startup")
        val s = object : NanoHTTPD("127.0.0.1", PORT) {
            override fun serve(session: IHTTPSession): Response = handle(session)
        }
        server = runCatching {
            s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            s
        }.getOrNull()
        DebugState.event(if (server != null) "debug bridge: http://127.0.0.1:$PORT" else "debug bridge: failed")
        writeStateFile()
        // Keep the JSON file fresh so `adb shell run-as ... cat files/debug/state.json` works
        // even when the HTTP port is not forwarded.
        Thread({
            while (true) {
                runCatching { writeStateFile() }
                runCatching { Thread.sleep(1_000L) }
            }
        }, "kino-debug-state").apply { isDaemon = true }.start()
    }

    fun onScreenStateChanged() {
        // Cheap and rare enough; the picker/player call this on every source/status change.
        runCatching { writeStateFile() }
    }

    private fun handle(session: IHTTPSession): Response {
        val uri = session.uri
        return runCatching {
            when (uri) {
                "/state" -> json(DebugState.snapshot())
                "/events" -> json(AppDiagnostics.snapshotEvents())
                "/attempts" -> attempts(session.parameters)
                "/last-attempt" -> lastAttempt()
                "/circuits" -> circuits()
                "/passive-health" -> passiveHealth()
                "/health" -> health(session.parameters)
                "/remote-config" -> json(RemoteConfigStore.statusJson())
                "/resolve" -> resolve(session.parameters)
                "/movie" -> movie(session.parameters)
                "/alloha" -> alloha(session.parameters)
                "/collaps" -> collaps(session.parameters)
                "/adult" -> adult(session.parameters)
                "/open" -> open(session.parameters)
                "/play" -> play(session.parameters)
                else -> text(404, "not found")
            }
        }.getOrElse { error ->
            DebugState.event("debug bridge ${error.javaClass.simpleName}: ${error.message}")
            text(500, "${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private fun resolve(params: Map<String, List<String>>): Response {
        val title = params["title"]?.firstOrNull().orEmpty()
        val shim = params["shim"]?.firstOrNull()?.toIntOrNull() ?: 0
        val kp = params["kp"]?.firstOrNull()?.toIntOrNull() ?: 0
        val sourceName = params["source"]?.firstOrNull()?.uppercase() ?: "ANIXART"
        val episode = params["ep"]?.firstOrNull()?.toIntOrNull() ?: 1
        val aliases = params["aliases"]?.firstOrNull()
            ?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val type = runCatching { AnimeSourceType.valueOf(sourceName) }.getOrNull()
            ?: return text(400, "unknown source $sourceName")
        val rows = runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(60_000L) {
                    AnimeStreamResolver.fetchSourceMedia(shim, title, type, aliases)
                }
            }
        }.getOrNull().orEmpty()
        val arr = JSONArray()
        rows.forEach { row ->
            arr.put(JSONObject().apply {
                put("source", row.source.name)
                put("translationId", row.translationId)
                put("title", row.title)
                put("type", row.type)
                put("episodes", row.episodes.size)
                put("firstEpisode", row.episodes.firstOrNull()?.number ?: 0)
            })
        }
        val result = JSONObject().apply {
            put("title", title)
            put("source", type.name)
            put("shim", shim)
            put("kp", kp)
            put("translations", arr)
        }
        val first = rows.firstOrNull { row ->
            row.episodes.any { it.number == episode } || row.episodes.isNotEmpty()
        }
        if (first != null) {
            val stream = runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(60_000L) {
                        AnimeStreamResolver.resolveStream(
                            shim, title, type, first.translationId, episode, kp
                        )
                    }
                }
            }.getOrNull()
            result.put("translation", first.translationId)
            result.put("stream", if (stream == null) JSONObject.NULL else JSONObject().apply {
                put("url", stream.url)
                put("quality", stream.quality)
                put("qualities", JSONObject(stream.qualities as Map<*, *>))
                put("headers", JSONObject(stream.headers as Map<*, *>))
            })
        }
        return json(result.toString(2))
    }

    private fun movie(params: Map<String, List<String>>): Response {
        val kp = params["kp"]?.firstOrNull()?.toIntOrNull() ?: 0
        if (kp <= 0) return text(400, "kp required")
        val series = params["series"]?.firstOrNull() in setOf("1", "true", "series")
        val includeDead = params["all"]?.firstOrNull() in setOf("1", "true")
        val disabled = if (includeDead) emptySet() else setOf(
            PlaybackSources.TURBO,
            PlaybackSources.VIDEOCDN,
            PlaybackSources.VOIDBOOST,
            PlaybackSources.HDREZKA,
        )
        val parses = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(40_000L) {
                DdbbStreamResolver.fetchSourceParses(
                    kinopoiskId = kp,
                    disabledIds = disabled,
                    isSeries = series,
                )
            }
        }.orEmpty()
        val arr = JSONArray()
        parses.forEach { parse ->
            arr.put(JSONObject().apply {
                put("source", parse.sourceName)
                put("url", parse.url)
                put("qualities", JSONObject(parse.qualities as Map<*, *>))
                put("voices", JSONArray(parse.voiceRows.map { it.first }))
                put("tracks", parse.tracks.size)
                put("headers", JSONObject(parse.headers as Map<*, *>))
            })
        }
        return json(JSONObject().apply {
            put("kp", kp)
            put("series", series)
            put("includeDead", includeDead)
            put("sources", arr)
        }.toString(2))
    }

    private fun alloha(params: Map<String, List<String>>): Response {
        val iframe = params["url"]?.firstOrNull().orEmpty()
        if (iframe.isBlank()) return text(400, "url required")
        val stream = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(60_000L) {
                DdbbStreamResolver.resolveAllohaIframe(iframe)
            }
        }
        if (stream == null) {
            return json(JSONObject().apply {
                put("url", iframe)
                put("stream", JSONObject.NULL)
            }.toString(2))
        }
        return json(JSONObject().apply {
            put("url", iframe)
            put("streamUrl", stream.url)
            put("quality", stream.quality)
            put("qualities", JSONObject(stream.qualities as Map<*, *>))
            put("headers", JSONObject(stream.headers as Map<*, *>))
        }.toString(2))
    }

    private fun collaps(params: Map<String, List<String>>): Response {
        val url = params["url"]?.firstOrNull().orEmpty()
        if (url.isBlank()) return text(400, "url required")
        val headers = params["headers"]?.firstOrNull().orEmpty()
            .split('|').mapNotNull { pair ->
                val i = pair.indexOf('=')
                if (i <= 0) null else pair.substring(0, i) to pair.substring(i + 1)
            }.toMap()
        val ladder = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(30_000L) {
                WebmasterStreamSources.collapsQualityLadder(url, 0, headers)
            }
        }.orEmpty()
        return json(JSONObject().apply {
            put("url", url)
            put("qualities", JSONObject(ladder as Map<*, *>))
        }.toString(2))
    }

    private fun adult(params: Map<String, List<String>>): Response {
        val title = params["title"]?.firstOrNull().orEmpty()
        if (title.isBlank()) return text(400, "title required")
        val russian = params["ru"]?.firstOrNull()
        val providerName = params["provider"]?.firstOrNull()?.uppercase() ?: "HENTFLIX"
        val provider = runCatching { HentaiProvider.valueOf(providerName) }.getOrNull()
            ?: return text(400, "unknown provider $providerName")
        val stream = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(60_000L) {
                HentaiStreamResolver.resolveFor(provider, title, russian)
            }
        }
        if (stream == null) {
            return json(JSONObject().apply {
                put("provider", provider.name)
                put("title", title)
                put("stream", JSONObject.NULL)
            }.toString(2))
        }
        return json(JSONObject().apply {
            put("provider", provider.name)
            put("title", title)
            put("url", stream.url)
            put("quality", stream.quality)
            put("headers", JSONObject(stream.headers as Map<*, *>))
            put("episodes", JSONArray(stream.episodes.map { episode ->
                JSONObject().apply {
                    put("label", episode.label)
                    put("url", episode.url)
                    put("quality", episode.maxQuality ?: "")
                }
            }))
        }.toString(2))
    }

    /**
     * Health-check источников. Query: `deep` (1/true/yes — глубокая проверка),
     * опционально `source` или `id` — проверить только один источник.
     * Таймаут — `healthTimeoutMs` активной удалённой конфигурации (5..60 с),
     * иначе прежние 8 с.
     */
    private fun health(params: Map<String, List<String>>): Response {
        val deep = params["deep"]?.firstOrNull()?.trim()?.lowercase() in setOf("1", "true", "yes")
        val singleId = (params["source"]?.firstOrNull() ?: params["id"]?.firstOrNull())
            ?.trim()?.takeIf { it.isNotEmpty() }
        val healthTimeoutMs = RemoteConfigStore.healthTimeoutMs()?.coerceIn(5_000L, 60_000L)
            ?: 8_000L
        val results: List<SourceHealth> = runBlocking(Dispatchers.IO) {
            if (singleId != null) {
                listOf(SourceHealthChecker.check(singleId, healthTimeoutMs, deep))
            } else {
                val ids = PlaybackSources.MOVIE_IDS + PlaybackSources.ANIME_IDS + PlaybackSources.ADULT_IDS
                SourceHealthChecker.checkAll(ids, healthTimeoutMs, deep).values.toList()
            }
        }
        val arr = JSONArray()
        results.forEach { health ->
            arr.put(JSONObject().apply {
                put("id", health.id)
                put("ok", health.ok)
                put("latencyMs", health.latencyMs)
                put("message", health.message)
                put("status", health.status.name)
                put("deep", health.deep)
                put("lastCheckedAtMs", health.lastCheckedAtMs)
                put("lastSuccessAtMs", health.lastSuccessAtMs ?: JSONObject.NULL)
                put("stages", JSONArray().apply {
                    health.stages.forEach { stage ->
                        put(JSONObject().apply {
                            put("stage", stage.stage.name)
                            put("status", stage.status.name)
                            put("durationMs", stage.durationMs)
                            put("failure", stage.failure?.let { failure ->
                                JSONObject().apply {
                                    put("code", failure.code.name)
                                    put("httpStatus", failure.httpStatus ?: JSONObject.NULL)
                                    put("retryAfterMs", failure.retryAfterMs ?: JSONObject.NULL)
                                }
                            } ?: JSONObject.NULL)
                        })
                    }
                })
            })
        }
        return json(arr.toString())
    }

    /** Последние попытки воспроизведения: limit по умолчанию 20, ограничен 1..100. */
    private fun attempts(params: Map<String, List<String>>): Response {
        val limit = (params["limit"]?.firstOrNull()?.toIntOrNull() ?: 20).coerceIn(1, 100)
        return json(PlaybackAttemptFormatter.toJsonArray(PlaybackAttemptStore.recent(limit)))
    }

    /** Последняя попытка воспроизведения; `{}`, если попыток ещё не было. */
    private fun lastAttempt(): Response {
        val last = PlaybackAttemptStore.last() ?: return json("{}")
        return json(PlaybackAttemptFormatter.toJson(last))
    }

    /**
     * Снимок circuit breaker источников (β32): массив `(sourceId, scope, state,
     * consecutiveFailures, openedAtMs, openedUntilMs, cooldownMs, lastFailureCode)`.
     * Сортировка детерминированная (sourceId, scope); URL/токенов в снимке нет.
     */
    private fun circuits(): Response {
        val snapshots = SourceCircuitBreaker.snapshot()
            .sortedWith(compareBy({ it.sourceId }, { it.scope.name }))
        val arr = JSONArray()
        snapshots.forEach { snap ->
            arr.put(JSONObject().apply {
                put("sourceId", snap.sourceId)
                put("scope", snap.scope.name)
                put("state", snap.state.name)
                put("consecutiveFailures", snap.consecutiveFailures)
                put("openedAtMs", snap.openedAtMs ?: JSONObject.NULL)
                put("openedUntilMs", snap.openedUntilMs ?: JSONObject.NULL)
                put("cooldownMs", snap.cooldownMs ?: JSONObject.NULL)
                put("lastFailureCode", snap.lastFailureCode?.name ?: JSONObject.NULL)
            })
        }
        return json(arr.toString())
    }

    /**
     * Пассивный health источников по реальным попыткам воспроизведения:
     * JSON-массив [SourcePassiveHealth.all], отсортированный по `sourceId`.
     * Для 18+ `sourceId` маскируется как `18+`; URL и токенов в снимке нет.
     */
    private fun passiveHealth(): Response = json(SourcePassiveHealth.toJsonArray())

    private fun open(params: Map<String, List<String>>): Response {
        val screen = params["screen"]?.firstOrNull().orEmpty()
        val id = params["id"]?.firstOrNull()?.toIntOrNull() ?: 0
        val ctx = appContext ?: return text(500, "no context")
        return when (screen) {
            "details", "film", "anime" -> {
                if (id <= 0) return text(400, "id required")
                DebugState.screen("details", mapOf("id" to id))
                ctx.startActivity(
                    Intent(ctx, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        putExtra("debug_open_details", id)
                    }
                )
                text(200, "opening details/$id")
            }
            "anime_picker" -> {
                // The picker opens from details; this keeps the command surface small while
                // still allowing a scripted title launch.
                if (id <= 0) return text(400, "id required (kinopoisk id + ANIME_ID_OFFSET)")
                ctx.startActivity(
                    Intent(ctx, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra("debug_open_details", id)
                        putExtra("debug_open_picker", true)
                    }
                )
                text(200, "opening anime_picker/$id")
            }
            "movie_picker" -> {
                // Drives the real picker -> resolve -> player path without taps. The picker
                // consumes the queued source once its catalog settles (see MoviePickerDebug).
                if (id <= 0) return text(400, "id required (kinopoisk id)")
                val source = params["source"]?.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?.uppercase() ?: PlaybackSources.COLLAPS
                hd.kinoshka.app.data.diagnostics.MoviePickerDebug.request(
                    kinopoiskId = id,
                    sourceId = source,
                    dubTitle = params["dub"]?.firstOrNull(),
                    season = params["season"]?.firstOrNull()?.toIntOrNull() ?: 1,
                    episode = params["ep"]?.firstOrNull()?.toIntOrNull() ?: 1,
                    forceDirect = params["direct"]?.firstOrNull() in setOf("1", "true"),
                )
                DebugState.event("debug bridge: movie auto-pick requested kp=$id source=$source")
                ctx.startActivity(
                    Intent(ctx, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        putExtra("debug_open_details", id)
                    }
                )
                text(200, "opening movie_picker/$id source=$source")
            }
            else -> text(400, "unknown screen $screen")
        }
    }

    private fun play(params: Map<String, List<String>>): Response {
        val url = params["url"]?.firstOrNull().orEmpty()
        if (url.isBlank()) return text(400, "url required")
        val title = params["title"]?.firstOrNull().orEmpty().ifBlank { "Debug stream" }
        val ctx = appContext ?: return text(500, "no context")
        DebugState.screen("player", mapOf("title" to title, "url" to url.take(160)))
        val headers = params["headers"]?.firstOrNull()
        val intent = Intent().apply {
            setClassName(ctx.packageName, "app.marlboroadvance.mpvex.ui.player.PlayerActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("uri", url)
            putExtra("title", title)
            putExtra("playback_mode", "QUALITY_ONLY_MOVIE")
            if (!headers.isNullOrBlank()) {
                val arr = headers.split('|').flatMap { pair ->
                    val i = pair.indexOf('=')
                    if (i <= 0) emptyList() else listOf(pair.substring(0, i), pair.substring(i + 1))
                }.toTypedArray()
                putExtra("headers", arr)
            }
        }
        ctx.startActivity(intent)
        return text(200, "opening player")
    }

    private fun writeStateFile() {
        val ctx = appContext ?: return
        runCatching {
            val dir = File(ctx.filesDir, "debug").apply { mkdirs() }
            File(dir, "state.json").writeText(DebugState.snapshot())
        }
    }

    private fun json(body: String): Response =
        NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/json; charset=utf-8", body)

    private fun text(status: Int, body: String): Response =
        NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.lookup(status) ?: NanoHTTPD.Response.Status.OK,
            "text/plain; charset=utf-8",
            body
        )
}
