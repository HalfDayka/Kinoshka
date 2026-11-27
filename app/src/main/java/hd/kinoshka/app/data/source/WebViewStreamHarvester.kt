package hd.kinoshka.app.data.source

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Extracts a direct stream URL by loading an embed page in an invisible real-browser environment.
 *
 * Some video sources (alloha, veoveo) guard their streams behind region/session checks and JS
 * bootstrapping that no HTTP-only extractor can reproduce; others (collaps) hand out HLS tokens
 * that expire within seconds of issuance. Loading the embed in a headless WebView defeats all
 * three at once: the player's own JavaScript resolves everything, and we merely eavesdrop on the
 * network layer for the first media-manifest request it makes.
 *
 * Must be initialized once with an application context ([init]) before first use.
 */
object WebViewStreamHarvester {
    private const val TAG = "StreamHarvester"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    data class Harvested(
        val url: String,
        /** Referer observed on the manifest request - required by most CDNs when playing. */
        val referer: String?,
        /** Auth/CORS headers the player's fetch used (Alloha signs with `authorizations`). */
        val headers: Map<String, String> = emptyMap(),
    )

    // Only manifests are harvested: they are unambiguous playback entry points, unlike segment
    // requests which ad CDNs sometimes mimic. Progressive MP4 streams are captured too: some
    // providers (Alloha via `userplay.live`) expose only a signed MP4 file instead of HLS.
    private val STREAM_HINTS = listOf(".m3u8", "/manifest.mpd", ".mpd", ".mp4")
    private val AD_HINTS = listOf(
        "doubleclick", "googlesyndication", "ads.", "/ads/", "adserver",
        "buzzoola", "bidderstack", "propeller", "clickadu", "vast.",
        "adfox", "an.yandex", "yandex.ru/ads", "ad.mail.ru", "adriver",
        "smartadserver", "adnxs", "criteo", "blank.mp4", "sample.mp4"
    )

    private fun looksLikeStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (AD_HINTS.any { lower.contains(it) }) return false
        return STREAM_HINTS.any { lower.contains(it) }
    }

    /**
     * Loads [embedUrl] offscreen and returns the first captured stream manifest, or null on
     * timeout/failure. The embed's own origin is forwarded as [pageReferer] — sources served via
     * the ddbb aggregator reject frames without it.
     *
     * Some providers (Alloha/Veoveo) refuse to play when their embed is the top-level document:
     * their page checks `window != window.top` and replaces itself with a "content unavailable"
     * message. Pass [framed] = true to load the embed inside a tiny wrapper iframe instead;
     * [wrapperBaseUrl] becomes the wrapper document's origin, which is also the Referer sent to
     * the embed (pass the provider origin, e.g. `https://alloha.tv/`).
     */
    suspend fun harvest(
        embedUrl: String,
        pageReferer: String? = null,
        timeoutMs: Long = 20_000L,
        framed: Boolean = false,
        wrapperBaseUrl: String? = null,
    ): Harvested? {
        val context = appContext ?: run {
            Log.w(TAG, "harvest() before init()")
            return null
        }
        return suspendCancellableCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            var webView: WebView? = null
            var finished = false
            val captured = AtomicReference<Harvested?>(null)
            // Alloha's player first requests the master without the anti-bot `Borth`
            // header (403), then retries with it. Stopping on the first capture handed
            // mpv the failed request; wait briefly and prefer a Borth/authorizations
            // candidate, or the last stronger one.
            // Alloha's own fetch chain is slow (page boot -> signed /movies/ POST -> manifest):
            // 3.5 s lets the strong candidate arrive instead of handing out the first probe.
            val isAlloha = AllohaApi.isAllohaIframe(embedUrl) ||
                embedUrl.contains("token_movie=", ignoreCase = true) ||
                embedUrl.contains("stravers.live", ignoreCase = true)
            val settleMs = if (isAlloha) 3_500L else 0L

            fun candidateScore(candidate: Harvested): Int {
                var score = 0
                if (candidate.headers.keys.any { it.equals("Borth", ignoreCase = true) }) score += 200
                if (candidate.headers.keys.any { it.equals("Authorizations", ignoreCase = true) }) score += 20
                if (candidate.url.contains(".m3u8", ignoreCase = true)) score += 20
                if (candidate.url.contains("master.m3u8", ignoreCase = true)) score += 30
                return score
            }

            /** Same score → prefer the candidate that carries more player headers (anti-bot). */
            fun isBetter(candidate: Harvested, current: Harvested): Boolean {
                val candidateScoreValue = candidateScore(candidate)
                val currentScoreValue = candidateScore(current)
                return candidateScoreValue > currentScoreValue ||
                    (candidateScoreValue == currentScoreValue &&
                        candidate.headers.size > current.headers.size)
            }

            fun finish(result: Harvested?) {
                if (finished) return
                finished = true
                // The master response may set a host cookie (userplay edges do); the
                // request headers captured before the response have none. Read the jar
                // after the page has loaded so segment requests replay the session too.
                val enriched = result?.let { candidate ->
                    val cookie = runCatching {
                        CookieManager.getInstance().getCookie(candidate.url)
                    }.getOrNull()
                    if (cookie.isNullOrBlank()) candidate
                    else candidate.copy(headers = candidate.headers + ("Cookie" to cookie))
                }
                if (enriched != null && enriched.headers.containsKey("Cookie")) {
                    Log.i(TAG, "harvest cookie len=${enriched.headers["Cookie"]?.length}")
                }
                main.post {
                    runCatching {
                        webView?.stopLoading()
                        webView?.loadUrl("about:blank")
                        webView?.destroy()
                    }
                }
                if (cont.isActive) cont.resume(enriched)
            }

            fun accept(candidate: Harvested) {
                val current = captured.get()
                if (current == null) {
                    captured.set(candidate)
                    Log.i(TAG, "candidate ${candidate.url.take(100)} score=${candidateScore(candidate)} headers=${candidate.headers.keys}")
                    if (settleMs <= 0L || candidateScore(candidate) >= 200) {
                        finish(candidate)
                    } else {
                        main.postDelayed({ finish(captured.get()) }, settleMs)
                    }
                } else if (isBetter(candidate, current)) {
                    Log.i(
                        TAG,
                        "candidate ${candidate.url.take(100)} score=${candidateScore(candidate)} " +
                            "replaces ${candidateScore(current)} headers=${candidate.headers.keys}"
                    )
                    captured.set(candidate)
                    if (candidateScore(candidate) >= 200) finish(candidate)
                }
            }

            main.post {
                try {
                    val wv = createWebView(context, embedUrl, isDone = { finished }) { url, referer, headers ->
                        accept(Harvested(url, referer, headers))
                    }
                    webView = wv
                    if (framed) {
                        // A real iframe makes the embed's `window.top` check pass; the base URL
                        // supplies the provider origin as Referer, which its CDN validates.
                        val escaped = embedUrl.replace("&", "&amp;").replace("\"", "&quot;")
                        val html = """
                            <!doctype html>
                            <html><head><meta charset="utf-8"></head>
                            <body style="margin:0;background:#000">
                            <iframe src="$escaped" style="width:1280px;height:720px;border:0"
                                allow="autoplay; encrypted-media; fullscreen"></iframe>
                            </body></html>
                        """.trimIndent()
                        wv.loadDataWithBaseURL(
                            wrapperBaseUrl ?: pageReferer ?: "https://alloha.tv/",
                            html,
                            "text/html",
                            "UTF-8",
                            null,
                        )
                    } else {
                        val headers = if (pageReferer.isNullOrBlank()) emptyMap() else mapOf("Referer" to pageReferer)
                        if (headers.isEmpty()) wv.loadUrl(embedUrl) else wv.loadUrl(embedUrl, headers)
                    }
                    main.postDelayed({ finish(captured.get()) }, timeoutMs)
                } catch (t: Throwable) {
                    Log.w(TAG, "harvest failed to start: ${t.message}")
                    finish(null)
                }
            }

            cont.invokeOnCancellation {
                main.post { runCatching { webView?.destroy() } }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        context: Context,
        fallbackReferer: String? = null,
        isDone: () -> Boolean = { false },
        onStreamFound: (url: String, referer: String?, headers: Map<String, String>) -> Unit,
    ): WebView =
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.blockNetworkImage = true // faster load, less tracking
            // Deliberately keep the WebView's own UA. Spoofing a desktop Windows Chrome UA
            // got the anti-bot/Cloudflare fingerprint (UA vs. real engine/screen) flagged and
            // turned the Alloha player into a 404 "Ошибка!" page.
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    // The player logs its own bootstrap failures here (manifest 403, hls
                    // errors) — useful when a harvest comes back empty.
                    Log.d(TAG, "console ${message.messageLevel()}: ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                    return true
                }
            }
            // The Alloha iframe is cross-site (alloha.tv wrapper -> stravers.live player).
            // Third-party cookies carry its session/anti-bot bootstrap; blocking them made
            // harvest() intermittently return null on modern WebView.
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    val url = request.url.toString()
                    // A CORS preflight is not the manifest: its headers only announce which
                    // custom headers the real GET will carry (Alloha sends `authorizations`).
                    if (request.method.equals("OPTIONS", ignoreCase = true)) return null
                    if (looksLikeStreamUrl(url)) {
                        val rawHeaders = request.requestHeaders.orEmpty()
                        val referer = rawHeaders.entries
                            .firstOrNull { it.key.equals("referer", ignoreCase = true) }?.value
                            // The embed page is the referer the CDN validates; the
                            // stream's own origin is almost never accepted.
                            ?: fallbackReferer
                            ?: runCatching { java.net.URI(url) }.getOrNull()
                                ?.let { "${it.scheme}://${it.host}/" }
                        val forwarded = rawHeaders.filterKeys { key ->
                            key.lowercase() !in setOf(
                                "host", "connection", "content-length", "accept-encoding", "range",
                            )
                        }.toMutableMap()
                        // WebView often omits Cookie from requestHeaders even though its
                        // network stack sends it. Alloha/userplay rejects a cookie-less
                        // manifest with 403, so forward the jar explicitly.
                        if (forwarded.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                            runCatching { CookieManager.getInstance().getCookie(url) }
                                .getOrNull()
                                ?.takeIf { it.isNotBlank() }
                                ?.let { forwarded["Cookie"] = it }
                        }
                        // WebView may omit Origin from requestHeaders. userplay/Alloha
                        // validates the player page's origin, so synthesize it from the
                        // embed URL we actually loaded (not from the CDN host).
                        if (forwarded.keys.none { it.equals("Origin", ignoreCase = true) }) {
                            runCatching { java.net.URI(fallbackReferer ?: url) }.getOrNull()
                                ?.let { origin ->
                                    origin.scheme?.let { scheme ->
                                        origin.host?.let { host ->
                                            forwarded["Origin"] =
                                                if (origin.port > 0) "$scheme://$host:${origin.port}"
                                                else "$scheme://$host"
                                        }
                                    }
                                }
                        }
                        Log.i(TAG, "Harvested stream from ${request.url.host} headers=${forwarded.keys}")
                        onStreamFound(url, referer, forwarded)
                    }
                    return null
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    // Same rationale as InAppWebScreen: these hosts ship broken cert chains but
                    // play fine; there is nothing sensitive about this throwaway session.
                    handler?.proceed()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val webViewRef = view ?: return
                    if (url.isNullOrBlank() || url == "about:blank") return
                    // The player sets `video.src`/hls.js only after its own signed config
                    // request returns, and blob-backed sources never reach
                    // shouldInterceptRequest at all. Read the live DOM/resources afterwards
                    // as a fallback; two passes cover the slower Alloha bootstrap.
                    // The WebView is never attached to a window (View.post* would queue
                    // forever), so schedule on the main looper explicitly.
                    val uiHandler = Handler(Looper.getMainLooper())
                    for (delayMs in longArrayOf(1_200L, 2_600L)) {
                        uiHandler.postDelayed({
                            if (isDone()) return@postDelayed
                            runCatching {
                                webViewRef.evaluateJavascript(DOM_MEDIA_SCAN_JS) { raw ->
                                    for (mediaUrl in parsePageCandidateUrls(raw)) {
                                        // The JS already narrowed this to media-ish URLs; only
                                        // the ad-filter is repeated here.
                                        if (AD_HINTS.any { mediaUrl.lowercase().contains(it) }) continue
                                        Log.i(TAG, "DOM candidate ${mediaUrl.take(100)}")
                                        // Referer = the embed we loaded; no request headers exist
                                        // for a DOM-discovered URL (the player set it via JS/blob).
                                        onStreamFound(mediaUrl, fallbackReferer, emptyMap())
                                    }
                                }
                            }.onFailure { Log.d(TAG, "DOM scan failed: ${it.message}") }
                        }, delayMs)
                    }
                }
                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?,
                ) {
                    // Non-fatal: Alloha retries its own bootstrapping requests. Log the code
                    // because a 403/404 on /movies/ (or the api/manifest call) is exactly the
                    // difference between "player will recover" and "this embed is dead".
                    Log.w(
                        TAG,
                        "http ${errorResponse?.statusCode} ${request?.method} " +
                            "${request?.url?.toString()?.take(120)} main=${request?.isForMainFrame}"
                    )
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        Log.w(
                            TAG,
                            "load error ${error?.errorCode} ${error?.description} " +
                                request.url.toString().take(120)
                        )
                    } else {
                        Log.d(TAG, "subresource error ${error?.errorCode} ${request?.url?.toString()?.take(120)}")
                    }
                }
            }
        }

    /**
     * Runs in the page after load. Collects every plausible media entry point the player has
     * exposed so far — `video.currentSrc`/`src`, `<source>` children, resource-timing entries
     * and any URL found inside `window.fileList`/`window.config`. Returns a JSON array string.
     */
    private const val DOM_MEDIA_SCAN_JS = """
        (function () {
          try {
            var out = [];
            function add(u) {
              if (!u || typeof u !== 'string') return;
              if (u.indexOf('blob:') === 0) return;
              if (out.length >= 40) return;
              if (out.indexOf(u) === -1) out.push(u);
            }
            try {
              var v = document.querySelector('video');
              if (v) { add(v.currentSrc); add(v.src); }
              var sources = document.querySelectorAll('video source');
              for (var i = 0; i < sources.length; i++) add(sources[i].src);
            } catch (e) {}
            try {
              var entries = performance.getEntriesByType('resource') || [];
              for (var j = 0; j < entries.length; j++) {
                var name = entries[j].name || '';
                if (/\.m3u8|\.mp4|\.webm|\/stream\/|master/i.test(name)) add(name);
              }
            } catch (e) {}
            try {
              var blobs = [];
              // `const fileList` lives in the global lexical scope, not on window.
              try { if (typeof fileList !== 'undefined' && fileList) blobs.push(fileList); } catch (e) {}
              try { if (typeof config !== 'undefined' && config) blobs.push(config); } catch (e) {}
              if (window.fileList) blobs.push(window.fileList);
              if (window.config) blobs.push(window.config);
              if (window.playerConfig) blobs.push(window.playerConfig);
              for (var k = 0; k < blobs.length; k++) {
                var text = '';
                try { text = JSON.stringify(blobs[k]) || ''; } catch (e) { text = ''; }
                var re = /https?:\/\/[^"'\s]+/g;
                var m;
                while ((m = re.exec(text)) !== null && out.length < 40) {
                  add(m[0].replace(/\\\//g, '/'));
                }
              }
            } catch (e) {}
            return JSON.stringify(out);
          } catch (e) { return '[]'; }
        })()
    """

    /** Tolerant reader of the [DOM_MEDIA_SCAN_JS] result (WebView JSON-encodes the return value). */
    private fun parsePageCandidateUrls(raw: String?): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null") return emptyList()
        val json = runCatching {
            when (val value = JSONTokener(text).nextValue()) {
                is String -> value
                is JSONArray -> value.toString()
                else -> null
            }
        }.getOrNull() ?: return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val urls = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val url = runCatching { array.optString(index) }.getOrNull().orEmpty().trim()
            if (url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true)
            ) {
                urls.add(url)
            }
        }
        return urls
    }
}
