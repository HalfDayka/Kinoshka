package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeMediaStream
import hd.kinoshka.app.data.model.AnimeSourceType
import hd.kinoshka.app.data.model.FlatTranslation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Opt-in live check of AniStar through the real public entry points
 * ([AnimeStreamResolver.fetchSourceMedia] → [AnimeStreamResolver.resolveStream]) plus a
 * sanitized media probe (HLS master/variant/first segment or ranged MP4/direct bytes).
 *
 * Skipped by default. Run with `KINO_ANISTAR_LIVE=1` and the usual Gradle `--tests` filter.
 * Output never includes full URLs, query strings, tokens or header values — only hosts,
 * HTTP statuses, byte counts and article paths.
 */
class AniStarLiveCheckTest {

    @Before
    fun requireLiveOptIn() {
        assumeTrue(
            "Live AniStar check is opt-in: set KINO_ANISTAR_LIVE=1 to run it",
            System.getenv("KINO_ANISTAR_LIVE") == "1"
        )
    }

    @Test
    fun `live anistar check for six classic titles`() {
        val rows = mutableListOf<String>()
        val header = "TITLE | PICKER | ARTICLE | RESOLVE | MEDIA | ms"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            println("=== KINO ANISTAR LIVE CHECK ===")
            println(header)
            runBlocking {
                for (title in TITLES) {
                    val row = checkTitle(scope, title)
                    rows += row
                    println(row)
                }
            }
        } finally {
            scope.cancel()
        }
        writeReport(listOf(header) + rows)
    }

    // ============================ per-title flow ============================

    private suspend fun checkTitle(scope: CoroutineScope, title: LiveTitle): String {
        val started = System.currentTimeMillis()
        val picker = timed(scope, FETCH_TIMEOUT_MS) {
            AnimeStreamResolver.fetchSourceMedia(
                shikimoriId = title.shikimoriId,
                animeTitle = title.titleRu,
                source = AnimeSourceType.ANISTAR,
                titleAliases = title.aliases
            )
        }
        return when (picker) {
            is Stage.Failed -> row(title, "ERROR(${picker.errorClass})", "-", "-", "-", started)
            is Stage.TimedOut -> row(title, "TIMEOUT(>${FETCH_TIMEOUT_MS}ms)", "-", "-", "-", started)
            is Stage.Ok -> {
                val translations = picker.value
                val episodes = translations.sumOf { it.episodes.size }
                val pickerText = "rows=${translations.size},eps=$episodes,ms=${picker.durationMs}"
                val translation = translations.firstOrNull { it.episodes.isNotEmpty() }
                if (translation == null) {
                    row(title, pickerText, "-", "NO_ROWS", "-", started)
                } else {
                    val episode = translation.episodes.minByOrNull { it.number }
                        ?: translation.episodes.first()
                    val article = sanitizeArticle(translation.translationId)
                    AnimeStreamResolver.evictEpisodeResolveCache(
                        title.shikimoriId,
                        title.titleRu,
                        AnimeSourceType.ANISTAR,
                        translation.translationId,
                        episode.number
                    )
                    val resolve = timed(scope, RESOLVE_TIMEOUT_MS) {
                        AnimeStreamResolver.resolveStream(
                            shikimoriId = title.shikimoriId,
                            animeTitle = title.titleRu,
                            sourceType = AnimeSourceType.ANISTAR,
                            translationId = translation.translationId,
                            episodeNumber = episode.number
                        )
                    }
                    when (resolve) {
                        is Stage.Failed ->
                            row(title, pickerText, article, "ERROR(${resolve.errorClass})", "-", started)
                        is Stage.TimedOut ->
                            row(title, pickerText, article, "TIMEOUT(>${RESOLVE_TIMEOUT_MS}ms)", "-", started)
                        is Stage.Ok -> {
                            val stream = resolve.value
                            if (stream == null) {
                                row(
                                    title, pickerText, article,
                                    "NO_STREAM(ep=${episode.number},q=${episode.maxQuality ?: "-"},ms=${resolve.durationMs})",
                                    "-", started
                                )
                            } else {
                                val probe = timed(scope, MEDIA_TIMEOUT_MS) { probeMedia(stream) }
                                val mediaText = when (probe) {
                                    is Stage.Ok -> probe.value
                                    is Stage.Failed -> "PROBE_ERROR(${probe.errorClass})"
                                    is Stage.TimedOut -> "PROBE_TIMEOUT(>${MEDIA_TIMEOUT_MS}ms)"
                                }
                                row(
                                    title, pickerText, article,
                                    "OK(ep=${episode.number},q=${episode.maxQuality ?: stream.quality},ms=${resolve.durationMs})",
                                    mediaText, started
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun row(
        title: LiveTitle,
        picker: String,
        article: String,
        resolve: String,
        media: String,
        startedAt: Long,
    ): String = "${title.titleRu} | $picker | $article | $resolve | $media | ${System.currentTimeMillis() - startedAt}"

    private fun sanitizeArticle(translationId: String): String {
        val raw = translationId.substringAfter("anistar|", translationId)
        val clean = raw.substringBefore('?').substringBefore('#')
        return if (clean.startsWith("/") && clean.length <= 140) clean else "anistar"
    }

    // ============================ media probe ============================

    private fun probeMedia(stream: AnimeMediaStream): String {
        val headers = LinkedHashMap<String, String>()
        stream.headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) headers[name] = value
        }
        if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            headers["User-Agent"] = BROWSER_UA
        }
        headers["Accept"] = "*/*"

        val initial = fetchPreview(stream.url, headers, RANGE_PREVIEW)
        val initialHost = initial.host
        val initialStatus = initial.status
        if (initialStatus !in 200..299) {
            return "HTTP_${initialStatus}(host=$initialHost)"
        }
        if (initial.bytes.isEmpty()) {
            return "EMPTY(host=$initialHost,status=$initialStatus)"
        }
        val trimmed = initial.text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val looksHls = initial.contentType.contains("mpegurl") || trimmed.startsWith("#EXTM3U")
        if (looksHls) {
            return probeHls(initial, headers)
        }
        if (trimmed.startsWith("<")) {
            return "HTML(host=$initialHost,status=$initialStatus,bytes=${initial.bytes.size})"
        }
        return "DIRECT(host=$initialHost,status=$initialStatus,bytes=${initial.bytes.size},type=${initial.contentType.take(32).ifBlank { "-" }})"
    }

    private fun probeHls(initial: PreviewResponse, headers: Map<String, String>): String {
        val lines = initial.text.lineSequence().map { it.trim() }.toList()
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
        if (isMaster) {
            val variantUri = firstUriAfter(lines) { it.startsWith("#EXT-X-STREAM-INF") }
            val variantUrl = variantUri?.let { resolveUrl(initial.finalUrl, it) }
                ?: return "HLS_MASTER_NO_VARIANT(host=${initial.host},status=${initial.status})"
            val variant = fetchPreview(variantUrl, headers, RANGE_PREVIEW)
            if (variant.status !in 200..299) {
                return "HLS_MASTER_VARIANT_HTTP_${variant.status}(host=${variant.host},segHost=-)"
            }
            val variantLines = variant.text.lineSequence().map { it.trim() }.toList()
            val segmentUri = firstUriAfter(variantLines) { it.startsWith("#EXTINF") }
            val segmentUrl = segmentUri?.let { resolveUrl(variant.finalUrl, it) }
            if (segmentUrl == null) {
                return "HLS_MASTER(host=${initial.host},variantHost=${variant.host},variantHttp=${variant.status},segment=none)"
            }
            val segment = fetchPreview(segmentUrl, headers, RANGE_SEGMENT)
            return "HLS_MASTER(host=${initial.host},variantHost=${variant.host},variantHttp=${variant.status}," +
                "segHost=${segment.host},segHttp=${segment.status},segBytes=${segment.bytes.size})"
        }
        val hasMedia = lines.any {
            it.startsWith("#EXTINF") || it.startsWith("#EXT-X-TARGETDURATION")
        }
        if (!hasMedia) {
            return "HLS_NO_EXTINF(host=${initial.host},status=${initial.status})"
        }
        val segmentUri = firstUriAfter(lines) { it.startsWith("#EXTINF") }
        val segmentUrl = segmentUri?.let { resolveUrl(initial.finalUrl, it) }
            ?: return "HLS_MEDIA(host=${initial.host},status=${initial.status},segment=none)"
        val segment = fetchPreview(segmentUrl, headers, RANGE_SEGMENT)
        return "HLS_MEDIA(host=${initial.host},status=${initial.status}," +
            "segHost=${segment.host},segHttp=${segment.status},segBytes=${segment.bytes.size})"
    }

    private fun firstUriAfter(lines: List<String>, predicate: (String) -> Boolean): String? {
        var armed = false
        for (line in lines) {
            if (!armed) {
                if (predicate(line)) armed = true
                continue
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            return line
        }
        return null
    }

    private fun resolveUrl(baseUrl: String, reference: String): String? =
        runCatching { java.net.URI(baseUrl).resolve(reference).toString() }.getOrNull()

    private fun fetchPreview(url: String, headers: Map<String, String>, range: String?): PreviewResponse {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (range != null) builder.header("Range", range)
        mediaClient.newCall(builder.build()).execute().use { response ->
            val bytes = response.peekBody(PREVIEW_BYTES).bytes()
            val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
            return PreviewResponse(
                status = response.code,
                host = response.request.url.host,
                finalUrl = response.request.url.toString(),
                contentType = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase(),
                bytes = bytes,
                text = text,
            )
        }
    }

    private data class PreviewResponse(
        val status: Int,
        val host: String,
        val finalUrl: String,
        val contentType: String,
        val bytes: ByteArray,
        val text: String,
    )

    // ============================ timed stage ============================

    private class Boxed<T>(val value: T)

    private sealed class Stage<out T> {
        data class Ok<T>(val value: T, val durationMs: Long) : Stage<T>()
        data class Failed(val errorClass: String, val durationMs: Long) : Stage<Nothing>()
        data class TimedOut(val durationMs: Long) : Stage<Nothing>()
    }

    private suspend fun <T> timed(
        scope: CoroutineScope,
        timeoutMs: Long,
        block: suspend () -> T,
    ): Stage<T> {
        val started = System.currentTimeMillis()
        val deferred = scope.async(Dispatchers.IO) { Boxed(block()) }
        return try {
            val boxed = withTimeoutOrNull(timeoutMs) { deferred.await() }
            val elapsed = System.currentTimeMillis() - started
            if (boxed == null) {
                deferred.cancel()
                Stage.TimedOut(elapsed)
            } else {
                Stage.Ok(boxed.value, elapsed)
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            deferred.cancel()
            Stage.Failed("CancellationException", System.currentTimeMillis() - started)
        } catch (e: Throwable) {
            deferred.cancel()
            Stage.Failed(e.javaClass.simpleName.ifBlank { "Throwable" }, System.currentTimeMillis() - started)
        }
    }

    // ============================ report ============================

    private fun writeReport(lines: List<String>) {
        val candidates = listOf(
            File("app/build/reports/anistar-live-check.txt"),
            File("build/reports/anistar-live-check.txt")
        )
        val file = candidates.firstOrNull { it.parentFile?.isDirectory == true }
            ?: File("build/reports/anistar-live-check.txt")
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
            println("REPORT: ${file.absolutePath}")
        }.onFailure { println("REPORT WRITE FAILED: ${it.javaClass.simpleName}") }
    }

    // ============================ data ============================

    private data class LiveTitle(
        val shikimoriId: Int,
        val titleRu: String,
        val aliases: List<String>,
    )

    private val mediaClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private companion object {
        const val FETCH_TIMEOUT_MS = 28_000L
        const val RESOLVE_TIMEOUT_MS = 28_000L
        const val MEDIA_TIMEOUT_MS = 24_000L
        const val RANGE_PREVIEW = "bytes=0-11999"
        const val RANGE_SEGMENT = "bytes=0-1023"
        const val PREVIEW_BYTES = 12_000L
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        val TITLES = listOf(
            LiveTitle(1, "Ковбой Бибоп", listOf("Cowboy Bebop")),
            LiveTitle(20, "Наруто", listOf("Naruto")),
            LiveTitle(16498, "Атака титанов", listOf("Shingeki no Kyojin", "Attack on Titan")),
            LiveTitle(1535, "Тетрадь смерти", listOf("Death Note")),
            LiveTitle(11757, "Мастера меча онлайн", listOf("Sword Art Online")),
            LiveTitle(5114, "Стальной алхимик: Братство", listOf("Fullmetal Alchemist: Brotherhood"))
        )
    }
}
