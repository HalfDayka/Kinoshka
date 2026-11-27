package hd.kinoshka.app.data.source

import android.util.Log
import hd.kinoshka.app.data.streamproxy.StreamProxyNative

/**
 * Android-загрузчик нативного ядра.
 *
 * В отличие от desktop здесь нет JNA: библиотека вызывается через JNI
 * (экспорты `Java_hd_kinoshka_app_data_source_KinoSourceNative_*` в Rust).
 * Если `.so` не попала в APK или не загрузилась — провайдеры не ставятся,
 * и Ddbb-резолвер работает на Kotlin-фолбэке.
 */
object KinoSourceNative {
    private const val TAG = "KinoRustCore"

    @Volatile
    private var installed = false



    fun install() {
        if (installed) return
        installed = true
        val loaded = runCatching { System.loadLibrary("kino_core") }
            .onFailure { Log.w(TAG, "libkino_core.so не загрузилась: ${it.message}") }
            .isSuccess
        if (!loaded) return

        DdbbTurboNative.windowProvider = { blob ->
            runCatching { nativeTurboWindow(blob) }.getOrNull()
        }
        DdbbTurboNative.entriesProvider = { blob ->
            runCatching { nativeTurboEntries(blob) }.getOrNull()
                ?.let(DdbbTurboBinaryCodec::decodeEntries)
        }
        DdbbTurboNative.qualitiesProvider = { blob ->
            runCatching { nativeTurboQualities(blob) }.getOrNull()
                ?.let(DdbbTurboBinaryCodec::decodePairs)
        }
        ShikiIndexNative.provider = object : ShikiIndexNative.Provider {
            override fun parse(jsonBytes: ByteArray): ShikiIndexNative.Delegate? {
                val handle = runCatching { nativeShikiCreate(jsonBytes) }.getOrNull() ?: return null
                if (handle == 0L) return null
                return NativeShikiDelegate(
                    handle = handle,
                    matchJson = { h, query -> nativeShikiMatch(h, query) },
                    free = { h -> nativeShikiFree(h) }
                )
            }
        }
        VideocdnNative.provider = object : VideocdnNative.Provider {
            override fun parseQualityListJson(raw: String): String? =
                runCatching { nativeVideocdnParseQualityList(raw) }.getOrNull()

            override fun parseFilesJson(filesValue: String): String? =
                runCatching { nativeVideocdnParseFiles(filesValue) }.getOrNull()

            override fun parseFolderKeyJson(key: String): String? =
                runCatching { nativeVideocdnParseFolderKey(key) }.getOrNull()
        }
        AllohaNative.provider = object : AllohaNative.Provider {
            override fun parseCatalogJson(kinopoiskId: Int, catalogJson: String): String? =
                runCatching { nativeAllohaParseCatalog(kinopoiskId, catalogJson) }.getOrNull()

            override fun isIframe(url: String): Boolean? =
                runCatching { nativeAllohaIsIframe(url) }.getOrNull()

            override fun normalizeName(raw: String): String? =
                runCatching { nativeAllohaNormalizeName(raw) }.getOrNull()
        }
        VideoHubNative.provider = object : VideoHubNative.Provider {
            override fun parsePlaylistJson(json: String, isSeries: Boolean): String? =
                runCatching { nativeVideohubParsePlaylist(json, isSeries) }.getOrNull()

            override fun parseVideoJson(json: String): String? =
                runCatching { nativeVideohubParseVideo(json) }.getOrNull()

            override fun isLazyLink(url: String): Boolean? =
                runCatching { nativeVideohubIsLazy(url) }.getOrNull()
        }
        WebmasterNative.provider = object : WebmasterNative.Provider {
            override fun collapsParseMakePlayerJson(html: String): String? =
                runCatching { nativeCollapsParseMakePlayer(html) }.getOrNull()

            override fun collapsEdl(videoUrl: String, audioUrl: String?): String? =
                runCatching { nativeCollapsEdl(videoUrl, audioUrl) }.getOrNull()

            override fun voidboostParseEmbedJson(html: String): String? =
                runCatching { nativeVoidboostParseEmbed(html) }.getOrNull()

            override fun voidboostDecodeFile(raw: String): String? =
                runCatching { nativeVoidboostDecodeFile(raw) }.getOrNull()

            override fun voidboostParseQualityChunksJson(decoded: String): String? =
                runCatching { nativeVoidboostParseQualityChunks(decoded) }.getOrNull()
        }
        HdrezkaNative.provider = object : HdrezkaNative.Provider {
            override fun searchHitsJson(base: String, html: String): String? =
                runCatching { nativeHdrezkaSearchHits(base, html) }.getOrNull()

            override fun titlePageJson(url: String, html: String): String? =
                runCatching { nativeHdrezkaTitlePage(url, html) }.getOrNull()

            override fun translatorsJson(html: String): String? =
                runCatching { nativeHdrezkaTranslators(html) }.getOrNull()

            override fun postId(html: String): String? =
                runCatching { nativeHdrezkaPostId(html) }.getOrNull()

            override fun defaultTranslator(html: String): String? =
                runCatching { nativeHdrezkaDefaultTranslator(html) }.getOrNull()

            override fun seasonsJson(html: String): String? =
                runCatching { nativeHdrezkaSeasons(html) }.getOrNull()

            override fun episodesJson(html: String, season: Int): String? =
                runCatching { nativeHdrezkaEpisodes(html, season) }.getOrNull()

            override fun ladderFromUrlJson(raw: String): String? =
                runCatching { nativeHdrezkaLadderFromUrl(raw) }.getOrNull()

            override fun isAnubisChallenge(html: String): Boolean? =
                runCatching { nativeHdrezkaIsAnubis(html) }.getOrNull()

            override fun anubisChallengeJson(html: String): String? =
                runCatching { nativeHdrezkaAnubisChallenge(html) }.getOrNull()

            override fun solveAnubisJson(
                randomData: String,
                difficulty: Int,
                maxAttempts: Int
            ): String? = runCatching {
                nativeHdrezkaSolveAnubis(randomData, difficulty, maxAttempts)
            }.getOrNull()

            override fun anubisPassUrl(
                base: String,
                basePrefix: String,
                id: String,
                hashHex: String,
                nonce: Long,
                redir: String,
                elapsedMs: Long
            ): String? = runCatching {
                nativeHdrezkaAnubisPassUrl(
                    base, basePrefix, id, hashHex, nonce, redir, elapsedMs
                )
            }.getOrNull()
        }
        KodikNative.provider = object : KodikNative.Provider {
            override fun parseCandidatesJson(itemsJson: String): String? =
                runCatching { nativeKodikParseCandidates(itemsJson) }.getOrNull()

            override fun acceptedCandidatesJson(
                requestJson: String,
                candidatesJson: String,
                origin: String
            ): String? = runCatching {
                nativeKodikAcceptedCandidates(requestJson, candidatesJson, origin)
            }.getOrNull()

            override fun rankJson(requestJson: String, candidatesJson: String): String? =
                runCatching { nativeKodikRank(requestJson, candidatesJson) }.getOrNull()

            override fun normalizeTitle(raw: String): String? =
                runCatching { nativeKodikNormalizeTitle(raw) }.getOrNull()

            override fun normalizeImdb(raw: String?): String? =
                runCatching { nativeKodikNormalizeImdb(raw) }.getOrNull()
        }
        StremioNative.provider = object : StremioNative.Provider {
            override fun manifestJson(raw: String): String? =
                runCatching { nativeStremioManifest(raw) }.getOrNull()

            override fun metaVideosJson(raw: String): String? =
                runCatching { nativeStremioMetaVideos(raw) }.getOrNull()

            override fun streamsJson(raw: String): String? =
                runCatching { nativeStremioStreams(raw) }.getOrNull()

            override fun proxyHeadersJson(streamJson: String): String? =
                runCatching { nativeStremioProxyHeaders(streamJson) }.getOrNull()
        }
        AniStarNative.provider = object : AniStarNative.Provider {
            override fun episodesJson(body: String, base: String): String? =
                runCatching { nativeAniStarEpisodes(body, base) }.getOrNull()

            override fun torrentsJson(articleBody: String, base: String): String? =
                runCatching { nativeAniStarTorrents(articleBody, base) }.getOrNull()
        }
        SmarthardNative.provider = object : SmarthardNative.Provider {
            override fun recordsJson(body: String): String? =
                runCatching { nativeSmarthardRecords(body) }.getOrNull()

            override fun groupsJson(recordsJson: String): String? =
                runCatching { nativeSmarthardGroups(recordsJson) }.getOrNull()
        }
        ShikimoriVideoNative.provider = object : ShikimoriVideoNative.Provider {
            override fun playlistJson(body: String): String? =
                runCatching { nativeShikimoriPlaylist(body) }.getOrNull()

            override fun masterVariantsJson(masterBody: String, masterUrl: String): String? =
                runCatching { nativeShikimoriMasterVariants(masterBody, masterUrl) }.getOrNull()
        }
        AnixartNative.provider = object : AnixartNative.Provider {
            override fun dubbersJson(responseJson: String): String? =
                runCatching { nativeAnixartDubbers(responseJson) }.getOrNull()

            override fun sourcesJson(responseJson: String): String? =
                runCatching { nativeAnixartSources(responseJson) }.getOrNull()

            override fun sourcesUpdatesJson(responseJson: String, dubberId: Int): String? =
                runCatching { nativeAnixartSourcesUpdates(responseJson, dubberId) }.getOrNull()

            override fun episodesJson(responseJson: String): String? =
                runCatching { nativeAnixartEpisodes(responseJson) }.getOrNull()

            override fun targetEpisodeJson(
                responseJson: String,
                fallbackPosition: Int
            ): String? = runCatching {
                nativeAnixartTarget(responseJson, fallbackPosition)
            }.getOrNull()

            override fun unionEpisodesJson(perSourceJson: String): String? =
                runCatching { nativeAnixartUnion(perSourceJson) }.getOrNull()

            override fun orderSourcesJson(sourcesJson: String): String? =
                runCatching { nativeAnixartOrderSources(sourcesJson) }.getOrNull()
        }
        RutrackerNative.provider = object : RutrackerNative.Provider {
            override fun trackerJson(html: String, baseUrl: String): String? =
                runCatching { nativeRutrackerTracker(html, baseUrl) }.getOrNull()

            override fun username(html: String): String? =
                runCatching { nativeRutrackerUsername(html) }.getOrNull()

            override fun isLoginPage(html: String): Boolean? =
                runCatching { nativeRutrackerIsLogin(html) }.getOrNull()
        }
        AnimeCoreNative.provider = object : AnimeCoreNative.Provider {
            override fun anilibertyEpisodesJson(releaseJson: String): String? =
                runCatching { nativeAnimeAnilibertyEpisodes(releaseJson) }.getOrNull()

            override fun anilibertySkipsJson(releaseJson: String): String? =
                runCatching { nativeAnimeAnilibertySkips(releaseJson) }.getOrNull()

            override fun kodikTokensJson(body: String): String? =
                runCatching { nativeAnimeKodikTokens(body) }.getOrNull()

            override fun kodikDecodeToken(value: String): String? =
                runCatching { nativeAnimeKodikDecodeToken(value) }.getOrNull()

            override fun kodikDecodeUrl(value: String): String? =
                runCatching { nativeAnimeKodikDecodeUrl(value) }.getOrNull()

            override fun kodikLinksJson(body: String): String? =
                runCatching { nativeAnimeKodikLinks(body) }.getOrNull()

            override fun kodikEpisodesJson(itemJson: String): String? =
                runCatching { nativeAnimeKodikEpisodes(itemJson) }.getOrNull()
        }
        DownloadNative.provider = object : DownloadNative.Provider {
            override fun pickVariant(
                masterBody: String,
                baseUrl: String,
                preferredQuality: String?
            ): String? = runCatching {
                nativeDownloadPickVariant(masterBody, baseUrl, preferredQuality)
            }.getOrNull()

            override fun segmentsJson(body: String, baseUrl: String): String? =
                runCatching { nativeDownloadSegments(body, baseUrl) }.getOrNull()

            override fun localPlaylist(initName: String?, writtenJson: String): String? =
                runCatching { nativeDownloadLocalPlaylist(initName, writtenJson) }.getOrNull()

            override fun decrypt(cipher: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? =
                runCatching { nativeDownloadDecrypt(cipher, key, iv) }.getOrNull()
        }
        SourceParseNative.provider = object : SourceParseNative.Provider {
            override fun mergeJson(parsesJson: String): String? =
                runCatching { nativeSourceParseMerge(parsesJson) }.getOrNull()

            override fun translationSourcesJson(parsesJson: String): String? =
                runCatching { nativeSourceParseTranslationSources(parsesJson) }.getOrNull()

            override fun hlsLadderJson(body: String, masterUrl: String): String? =
                runCatching { nativeSourceParseHlsLadder(body, masterUrl) }.getOrNull()

            override fun ladderJson(fileField: String): String? =
                runCatching { nativeSourceParseLadder(fileField) }.getOrNull()
        }
        GenericEmbedNative.provider = object : GenericEmbedNative.Provider {
            override fun parseJson(
                sourceName: String,
                dubIdPrefix: String,
                embedUrl: String,
                html: String,
                headersJson: String
            ): String? = runCatching {
                nativeGenericEmbedParse(
                    sourceName, dubIdPrefix, embedUrl, html, headersJson
                )
            }.getOrNull()

            override fun collapsJson(
                typeName: String,
                headersJson: String,
                qualitiesJson: String,
                html: String
            ): String? = runCatching {
                nativeGenericEmbedCollaps(typeName, headersJson, qualitiesJson, html)
            }.getOrNull()

            override fun extractJson(html: String, embedUrl: String): String? =
                runCatching { nativeGenericEmbedExtract(html, embedUrl) }.getOrNull()
        }
        StreamProxyNative.provider = object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate? {
                val handle = runCatching { nativeProxyStart(host, port) }.getOrNull() ?: return null
                if (handle == 0L) return null
                val baseUrl = runCatching { nativeProxyBaseUrl(handle) }.getOrNull()
                if (baseUrl.isNullOrBlank()) {
                    runCatching { nativeProxyStop(handle) }
                    return null
                }
                return AndroidStreamProxyDelegate(
                    handle = handle,
                    baseUrl = baseUrl,
                    registerCall = { h, url, headersJson ->
                        nativeProxyRegister(h, url, headersJson)
                    },
                    unregisterCall = { h, idOrUrl -> nativeProxyUnregister(h, idOrUrl) },
                    stopCall = { h -> nativeProxyStop(h) }
                )
            }
        }
        Log.i(
            TAG,
            "Rust core подключён (turbo + Shiki + proxy + VideoCDN + Alloha + VideoHub + Collaps/Voidboost + HDRezka + Kodik + Stremio + AniStar + Smarthard + ShikimoriVideo + Anixart + Rutracker + AnimeCore + downloads + merge/rank + generic-embed)"
        )
    }


    @JvmStatic
    private external fun nativeTurboWindow(blob: String): String?

    @JvmStatic
    private external fun nativeTurboEntries(blob: String): ByteArray?

    @JvmStatic
    private external fun nativeTurboQualities(blob: String): ByteArray?

    @JvmStatic
    private external fun nativeShikiCreate(json: ByteArray): Long

    @JvmStatic
    private external fun nativeShikiMatch(handle: Long, query: String): String?

    @JvmStatic
    private external fun nativeShikiFree(handle: Long)

    @JvmStatic
    private external fun nativeProxyStart(host: String, port: Int): Long

    @JvmStatic
    private external fun nativeProxyBaseUrl(handle: Long): String?

    @JvmStatic
    private external fun nativeProxyRegister(handle: Long, url: String, headersJson: String?): String?

    @JvmStatic
    private external fun nativeProxyUnregister(handle: Long, idOrUrl: String): Boolean

    @JvmStatic
    private external fun nativeProxyStop(handle: Long)

    // --- VideoCDN -----------------------------------------------------------

    /** JSON-массив `[[quality, url], ...]`; null — Rust-ядро недоступно. */
    @JvmStatic
    private external fun nativeVideocdnParseQualityList(raw: String): String?

    /** JSON-объект `{translationId: {folderKey: {quality: url}}}`; null — ошибка. */
    @JvmStatic
    private external fun nativeVideocdnParseFiles(filesValue: String): String?

    /** JSON-пара `[season, episode]`; null — ключ без сезона/серии. */
    @JvmStatic
    private external fun nativeVideocdnParseFolderKey(key: String): String?

    // --- Alloha -------------------------------------------------------------

    /** JSON `SourceParse` по телу каталога; null — ошибка статуса/JSON. */
    @JvmStatic
    private external fun nativeAllohaParseCatalog(kinopoiskId: Int, json: String): String?

    /** true для защищённого iframe Alloha (`token_movie`/`stravers.live`). */
    @JvmStatic
    private external fun nativeAllohaIsIframe(url: String): Boolean

    /** `"не требуется"` -> `"Оригинал"`; остальное — trim без изменений. */
    @JvmStatic
    private external fun nativeAllohaNormalizeName(raw: String): String?

    // --- VideoHub -----------------------------------------------------------

    /** JSON `SourceParse` для сериала; null — фильм/ошибка JSON. */
    @JvmStatic
    private external fun nativeVideohubParsePlaylist(json: String, isSeries: Boolean): String?

    /** Упорядоченный JSON-объект `{quality: url}`; null — пустая лестница. */
    @JvmStatic
    private external fun nativeVideohubParseVideo(json: String): String?

    /** true для ссылки `videohub://` (регистр схемы не важен). */
    @JvmStatic
    private external fun nativeVideohubIsLazy(url: String): Boolean

    // --- Collaps / Voidboost ------------------------------------------------

    /** JSON `CollapsParse` (camelCase); null — нет makePlayer/ошибка. */
    @JvmStatic
    private external fun nativeCollapsParseMakePlayer(html: String): String?

    /** mpv EDL; `audio` может быть null (только видео). */
    @JvmStatic
    private external fun nativeCollapsEdl(video: String, audio: String?): String?

    /** JSON `VoidboostEmbed` (camelCase); пустые списки — валидный ответ. */
    @JvmStatic
    private external fun nativeVoidboostParseEmbed(html: String): String?

    /** Декодированный `file` blob; `""` — валидный «мусор». */
    @JvmStatic
    private external fun nativeVoidboostDecodeFile(raw: String): String?

    /** Упорядоченный JSON `{quality: url}`; `{}` — пустая лестница. */
    @JvmStatic
    private external fun nativeVoidboostParseQualityChunks(decoded: String): String?

    // --- HDRezka ------------------------------------------------------------

    /** JSON-массив SearchHit; null — нативный разбор недоступен. */
    @JvmStatic
    private external fun nativeHdrezkaSearchHits(base: String, html: String): String?

    /** JSON TitlePage (postId/translators/seasons/episodes); null — нет post id. */
    @JvmStatic
    private external fun nativeHdrezkaTitlePage(url: String, html: String): String?

    @JvmStatic
    private external fun nativeHdrezkaTranslators(html: String): String?

    @JvmStatic
    private external fun nativeHdrezkaPostId(html: String): String?

    @JvmStatic
    private external fun nativeHdrezkaDefaultTranslator(html: String): String?

    @JvmStatic
    private external fun nativeHdrezkaSeasons(html: String): String?

    @JvmStatic
    private external fun nativeHdrezkaEpisodes(html: String, season: Int): String?

    /** JSON `{playerUrl, ladder:[[quality,url],...]}`; null — нет потоков. */
    @JvmStatic
    private external fun nativeHdrezkaLadderFromUrl(raw: String): String?

    @JvmStatic
    private external fun nativeHdrezkaIsAnubis(html: String): Boolean

    /** JSON AnubisChallenge; null — нет/битый challenge. */
    @JvmStatic
    private external fun nativeHdrezkaAnubisChallenge(html: String): String?

    /** JSON `{nonce, hash}`; null — PoW не сошёлся за maxAttempts. */
    @JvmStatic
    private external fun nativeHdrezkaSolveAnubis(
        randomData: String,
        difficulty: Int,
        maxAttempts: Int
    ): String?

    @JvmStatic
    private external fun nativeHdrezkaAnubisPassUrl(
        base: String,
        basePrefix: String,
        id: String,
        hashHex: String,
        nonce: Long,
        redir: String,
        elapsedMs: Long
    ): String?

    // --- Kodik --------------------------------------------------------------

    /** JSON-массив кандидатов из `{results:[...]}`; null — ошибка JSON. */
    @JvmStatic
    private external fun nativeKodikParseCandidates(source: String): String?

    /** То же для уже выделенного JSON-массива items. */
    @JvmStatic
    private external fun nativeKodikAcceptedCandidates(
        requestJson: String,
        candidatesJson: String,
        origin: String
    ): String?

    @JvmStatic
    private external fun nativeKodikRank(
        requestJson: String,
        candidatesJson: String
    ): String?

    @JvmStatic
    private external fun nativeKodikNormalizeTitle(raw: String): String?

    @JvmStatic
    private external fun nativeKodikNormalizeImdb(raw: String?): String?

    // --- Stremio ------------------------------------------------------------

    /** JSON `{id,version,name,hasMovieStream,hasSeriesStream,hasSeriesMeta}`. */
    @JvmStatic
    private external fun nativeStremioManifest(raw: String): String?

    /** JSON-массив `{season,episode,title}`. */
    @JvmStatic
    private external fun nativeStremioMetaVideos(raw: String): String?

    /** JSON `{streams:[{label,url,headers,...}],total:skipped}`. */
    @JvmStatic
    private external fun nativeStremioStreams(raw: String): String?

    /** JSON-объект заголовков из `behaviorHints.proxyHeaders.request`. */
    @JvmStatic
    private external fun nativeStremioProxyHeaders(streamJson: String): String?

    // --- AniStar ------------------------------------------------------------

    /** JSON-массив эпизодов; null — нет playlst/объекта серии. */
    @JvmStatic
    private external fun nativeAniStarEpisodes(body: String, base: String): String?

    /** JSON-массив torrent-релизов. */
    @JvmStatic
    private external fun nativeAniStarTorrents(articleBody: String, base: String): String?

    // --- Smarthard ----------------------------------------------------------

    /** JSON-массив `{id,animeId,episode,kind,language,author,url}`. */
    @JvmStatic
    private external fun nativeSmarthardRecords(body: String): String?

    /** JSON-массив групп с `episodeRecords`/`episodeCandidates`. */
    @JvmStatic
    private external fun nativeSmarthardGroups(recordsJson: String): String?

    // --- ShikimoriVideo -----------------------------------------------------

    /** JSON `{title,items:[{vkId,voiceStudio,voiceType,season,episode}]}`. */
    @JvmStatic
    private external fun nativeShikimoriPlaylist(body: String): String?

    /** JSON-массив `[[quality,url],...]` из мастер-плейлиста. */
    @JvmStatic
    private external fun nativeShikimoriMasterVariants(
        masterBody: String,
        masterUrl: String
    ): String?

    // --- Anixart ------------------------------------------------------------

    @JvmStatic
    private external fun nativeAnixartDubbers(responseJson: String): String?

    @JvmStatic
    private external fun nativeAnixartSources(responseJson: String): String?

    @JvmStatic
    private external fun nativeAnixartSourcesUpdates(
        responseJson: String,
        dubberId: Int
    ): String?

    @JvmStatic
    private external fun nativeAnixartEpisodes(responseJson: String): String?

    @JvmStatic
    private external fun nativeAnixartTarget(
        responseJson: String,
        fallbackPosition: Int
    ): String?

    @JvmStatic
    private external fun nativeAnixartUnion(perSourceJson: String): String?

    @JvmStatic
    private external fun nativeAnixartOrderSources(sourcesJson: String): String?

    // --- Rutracker ----------------------------------------------------------

    @JvmStatic
    private external fun nativeRutrackerTracker(html: String, baseUrl: String): String?

    @JvmStatic
    private external fun nativeRutrackerUsername(html: String): String?

    @JvmStatic
    private external fun nativeRutrackerIsLogin(html: String): Boolean

    // --- Anime core (AniLiberty + Kodik) ------------------------------------

    @JvmStatic
    private external fun nativeAnimeAnilibertyEpisodes(releaseJson: String): String?

    @JvmStatic
    private external fun nativeAnimeAnilibertySkips(releaseJson: String): String?

    @JvmStatic
    private external fun nativeAnimeKodikTokens(body: String): String?

    @JvmStatic
    private external fun nativeAnimeKodikDecodeToken(value: String): String?

    @JvmStatic
    private external fun nativeAnimeKodikDecodeUrl(value: String): String?

    @JvmStatic
    private external fun nativeAnimeKodikLinks(body: String): String?

    @JvmStatic
    private external fun nativeAnimeKodikEpisodes(itemJson: String): String?

    // --- HLS downloads ------------------------------------------------------

    @JvmStatic
    private external fun nativeDownloadPickVariant(
        masterBody: String,
        baseUrl: String,
        preferredQuality: String?
    ): String?

    @JvmStatic
    private external fun nativeDownloadSegments(body: String, baseUrl: String): String?

    @JvmStatic
    private external fun nativeDownloadLocalPlaylist(
        initName: String?,
        writtenJson: String
    ): String?

    @JvmStatic
    private external fun nativeDownloadDecrypt(
        cipher: ByteArray,
        key: ByteArray,
        iv: ByteArray
    ): ByteArray?

    // --- SourceParse merge/rank ---------------------------------------------

    @JvmStatic
    private external fun nativeSourceParseMerge(parsesJson: String): String?

    @JvmStatic
    private external fun nativeSourceParseTranslationSources(parsesJson: String): String?

    @JvmStatic
    private external fun nativeSourceParseHlsLadder(
        body: String,
        masterUrl: String
    ): String?

    @JvmStatic
    private external fun nativeSourceParseLadder(fileField: String): String?

    // --- Generic embed ------------------------------------------------------

    @JvmStatic
    private external fun nativeGenericEmbedParse(
        sourceName: String,
        dubIdPrefix: String,
        embedUrl: String,
        html: String,
        headersJson: String
    ): String?

    @JvmStatic
    private external fun nativeGenericEmbedCollaps(
        typeName: String,
        headersJson: String,
        qualitiesJson: String,
        html: String
    ): String?

    @JvmStatic
    private external fun nativeGenericEmbedExtract(html: String, embedUrl: String): String?

}

/**
 * Android-делегат stream-прокси поверх opaque handle из Rust.
 *
 * [register], [unregister] и [close] могут прийти из разных потоков: FFI-вызов
 * держится под lock, поэтому [close] не освободит handle, пока [register] или
 * [unregister] ещё внутри вызова. Повторный [close] — no-op. Любой сбой JNI
 * (нет символа, паника, исключение) даёт null/false, и вызывающий уходит на
 * direct URL.
 */
private class AndroidStreamProxyDelegate(
    handle: Long,
    override val baseUrl: String,
    private val registerCall: (Long, String, String?) -> String?,
    private val unregisterCall: (Long, String) -> Boolean,
    private val stopCall: (Long) -> Unit,
) : StreamProxyNative.Delegate {
    private val lock = Any()
    private var handle = handle

    override fun register(url: String, headersJson: String?): String? {
        return synchronized(lock) {
            val current = handle
            if (current == 0L) return null
            // FFI выполняется под lock: close не освободит handle до возврата.
            runCatching { registerCall(current, url, headersJson) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        }
    }

    override fun unregister(idOrUrl: String) {
        synchronized(lock) {
            val current = handle
            if (current == 0L) return
            runCatching { unregisterCall(current, idOrUrl) }
        }
    }

    override fun close() {
        // Забираем handle под lock и обнуляем: после этого register не делает FFI.
        val current = synchronized(lock) {
            val value = handle
            handle = 0L
            value
        }
        if (current != 0L) {
            // stop вне lock: in-flight FFI уже завершился.
            runCatching { stopCall(current) }
        }
    }
}
