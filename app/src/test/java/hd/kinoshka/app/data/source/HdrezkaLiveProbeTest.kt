package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.model.MoviePlaybackRequest
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Method
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/**
 * Opt-in live diagnostics for HDRezka (skipped unless KINO_HDREZKA_LIVE=1).
 * Prints only sanitized hosts/paths/statuses — never tokens, query strings or cookies.
 */
class HdrezkaLiveProbeTest {

    @Before
    fun requireOptIn() {
        assumeTrue(
            "HDRezka live probe is opt-in: set KINO_HDREZKA_LIVE=1",
            System.getenv("KINO_HDREZKA_LIVE") == "1"
        )
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private fun sanitized(url: String): String {
        val noQuery = url.substringBefore('#').substringBefore('?')
        val parsed = runCatching { URI(noQuery) }.getOrNull()
        val host = parsed?.host
        val path = parsed?.rawPath
        val full = if (host != null && path != null) "$host$path" else noQuery
        return redactTokens(full)
    }

    private fun redactTokens(value: String): String =
        Regex("[A-Za-z0-9+/=_-]{24,}").replace(value) { match ->
            val text = match.value
            if (text.length > 16) text.take(6) + "…<" + text.length + ">" else text
        }

    private suspend fun invokeSuspend(method: Method, vararg args: Any?): Any? =
        suspendCoroutineUninterceptedOrReturn { cont ->
            val params = arrayOfNulls<Any?>(args.size + 1)
            for (i in args.indices) params[i] = args[i]
            params[args.size] = cont
            val result = method.invoke(HdrezkaApi, *params)
            if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else result
        }

    private fun probe(
        label: String,
        url: String,
        headers: Map<String, String>,
        method: String = "GET",
        range: Boolean = true
    ) {
        val result = runCatching {
            val req = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
                if (range && method == "GET") header("Range", "bytes=0-2047")
                if (method == "HEAD") head() else get()
            }.build()
            client.newCall(req).execute().use { r ->
                val body = if (method == "GET") r.peekBody(4096).string() else ""
                val routing = r.header("X-Routing")
                val loc = r.header("Location")?.let { sanitized(it) }
                "status=${r.code} ct=${r.header("Content-Type")} len=${r.header("Content-Length")} " +
                    "cr=${r.header("Content-Range")} routing=${routing ?: "-"} loc=${loc ?: "-"} " +
                    "extm3u=${body.trimStart().startsWith("#EXTM3U")} bodyLen=${body.length}"
            }
        }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message?.take(120)}" }
        println("  PROBE [$label] method=$method url=${sanitized(url)} -> $result")
    }

    private fun rawAlternatives(raw: String): List<Pair<String, List<String>>> {
        // "[360p]urlA or urlB,[720p]urlC ..." -> quality to all alternatives (order preserved).
        val trimmed = raw.trim().removePrefix("[")
        val out = ArrayList<Pair<String, List<String>>>()
        for (chunk in trimmed.split(",[")) {
            val idx = chunk.indexOf(']')
            if (idx <= 0) continue
            val label = chunk.substring(0, idx).trim()
            val urls = chunk.substring(idx + 1).split(" or ").map { it.trim() }.filter { it.isNotEmpty() }
            out += label to urls
        }
        return out
    }

    @Test
    fun `probe hdrezka live resolve and media urls`() {
        val request = MoviePlaybackRequest(
            kinopoiskId = 301,
            imdbId = null,
            titles = listOf("Матрица"),
            year = 1999,
            kind = MovieContentKind.MOVIE
        )
        runBlocking {
            println("=== HDREZKA LIVE PROBE ===")
            val hits = HdrezkaApi.searchTitles("матрица")
            println("searchTitles('матрица') -> ${hits.size} hits")
            hits.take(3).forEach { hit ->
                println("  hit title='${hit.title}' year=${hit.year} kind=${hit.kind} url=${sanitized(hit.url)}")
            }
            val matched = hits.firstOrNull {
                KodikMovieParser.normalizeTitle(it.title) == KodikMovieParser.normalizeTitle("Матрица") &&
                    (it.year?.let { y -> kotlin.math.abs(y - 1999) <= 1 } ?: true)
            }
            println("matched=${matched?.let { sanitized(it.url) } ?: "none"}")

            // Inspect raw ajax response via reflection to see ' or ' alternatives before parsing.
            if (matched != null) {
                val loadTitle = HdrezkaApi::class.java.getDeclaredMethod(
                    "loadTitle", String::class.java, String::class.java, Continuation::class.java
                ).apply { isAccessible = true }
                val page = invokeSuspend(loadTitle, "https://rezka.ag", matched.url) as? HdrezkaApi.TitlePage
                println("loadTitle -> postId=${page?.postId} translators=${page?.translators?.size} " +
                    "default=${page?.defaultTranslatorId} seasons=${page?.seasons}")
                val ajax = HdrezkaApi::class.java.getDeclaredMethod(
                    "ajax", String::class.java, String::class.java, Map::class.java, Continuation::class.java
                ).apply { isAccessible = true }
                val translators = page?.translators?.take(3).orEmpty()
                for (tr in translators) {
                    val params = mapOf(
                        "id" to page!!.postId,
                        "translator_id" to tr.id,
                        "action" to "get_movie"
                    )
                    val json = invokeSuspend(ajax, "https://rezka.ag", matched.url, params) as? JSONObject
                    val raw = json?.optString("url").orEmpty()
                    println("ajax tr=${tr.id} '${tr.name}': rawLen=${raw.length} " +
                        "orCount=${Regex(" or ").findAll(raw).count()} keys=${json?.keys()?.asSequence()?.toList()}")
                    if (raw.isNotEmpty()) {
                        println("  rawSanitized=${redactTokens(raw).take(600)}")
                        val alts = rawAlternatives(raw)
                        println("  qualities=${alts.map { it.first to it.second.size }}")
                        val firstQuality = alts.firstOrNull()
                        if (firstQuality != null) {
                            firstQuality.second.forEachIndexed { index, url ->
                                println("  quality=${firstQuality.first} alt#$index ${sanitized(url)}")
                                probe("raw-alt#$index parse", url, mapOf(
                                    "Referer" to "https://rezka.ag/",
                                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                                        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                                ))
                            }
                        }
                        // Also probe the best parsed rung from this raw response.
                        val parsed = HdrezkaApi.ladderFromUrl(raw)
                        if (parsed != null) {
                            println("  parsedBest=${sanitized(parsed.first)} ladder=${parsed.second.keys}")
                            probe("parsedBest", parsed.first, mapOf(
                                "Referer" to "https://rezka.ag/",
                                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                                    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                            ))
                        }
                    }
                }
            }

            val parse = HdrezkaApi.resolve(request)
            if (parse == null) {
                println("resolve -> null")
                return@runBlocking
            }
            println("resolve source=${parse.sourceName} url=${sanitized(parse.url)}")
            println("resolve headers keys=${parse.headers.keys} values=${parse.headers.filterKeys { it != "Cookie" }}")
            println("resolve qualities=${parse.qualities.keys} voiceCount=${parse.voiceRows.size}")
            val baseHeaders = parse.headers
            probe("parse+range", parse.url, baseHeaders)
            probe("parse+origin+range", parse.url, baseHeaders + ("Origin" to "https://rezka.ag"))
            probe("no-referer+range", parse.url, mapOf("User-Agent" to baseHeaders["User-Agent"].orEmpty()))
            probe("parse+no-range", parse.url, baseHeaders, range = false)
            parse.ladders.values.firstOrNull()?.forEach { (q, u) ->
                probe("ladder[$q]", u, baseHeaders)
            }

            // Distinguish token validation vs uniform CDN refusal: mutate token/path/scheme.
            probe("mutated-path-char", parse.url.dropLast(1) + "5", baseHeaders)
            val tokenStart = parse.url.indexOf("one/") + 4
            if (tokenStart > 3 && tokenStart + 2 < parse.url.length) {
                val mutatedToken = parse.url.substring(0, tokenStart + 1) +
                    (if (parse.url[tokenStart + 1] == '0') '1' else '0') +
                    parse.url.substring(tokenStart + 2)
                probe("mutated-token", mutatedToken, baseHeaders)
            }
            if (parse.url.contains("==")) {
                probe("encoded-equals", parse.url.replace("==", "%3D%3D"), baseHeaders)
            }
            if (parse.url.startsWith("https://")) {
                probe("http-scheme", "http://" + parse.url.removePrefix("https://"), baseHeaders)
            }
            if (parse.url.contains("stream.voidboost.one")) {
                probe(
                    "host-cc",
                    parse.url.replace("stream.voidboost.one", "stream.voidboost.cc"),
                    baseHeaders
                )
            }

            // Different title, same host?
            val second = HdrezkaApi.resolve(
                MoviePlaybackRequest(
                    kinopoiskId = 447301,
                    imdbId = null,
                    titles = listOf("Начало"),
                    year = 2010,
                    kind = MovieContentKind.MOVIE
                )
            )
            if (second != null) {
                println("second resolve url=${sanitized(second.url)}")
                probe("second-title parse+range", second.url, second.headers)
            } else {
                println("second resolve -> null")
            }
        }
    }
}
