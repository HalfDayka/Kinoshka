package hd.kinoshka.app.data.source

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import hd.kinoshka.app.data.streamproxy.StreamProxyNative
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

/**
 * Загрузчик нативного Rust-ядра для desktop.
 *
 * Библиотека ищется в нескольких предсказуемых местах: env/property (для
 * CI и упаковки), рядом с исходниками (обычный `gradlew :desktopApp:run`),
 * в build-каталоге cargo и внутри jar (`native/<os>-<arch>/`). Если ничего
 * не найдено — приложение продолжает работать на Kotlin-фолбэке; это не
 * ошибка запуска.
 */
object DesktopRustCore {
    private const val LIB_BASE = "kino_core"

    private interface KinoCore : Library {
        fun kino_turbo_window(blob: String): Pointer?
        fun kino_turbo_entries_bin(blob: String, outLen: IntByReference): Pointer?
        fun kino_turbo_qualities_bin(blob: String, outLen: IntByReference): Pointer?
        fun kino_shiki_index_create(json: ByteArray, len: Int): Pointer?
        fun kino_shiki_index_match(handle: Pointer, queryJson: String): Pointer?
        fun kino_shiki_index_free(handle: Pointer)
        fun kino_proxy_start(host: String, port: Int, outPort: IntByReference): Pointer?
        fun kino_proxy_base_url(proxy: Pointer): Pointer?
        fun kino_proxy_register(proxy: Pointer, url: String, headersJson: String?): Pointer?
        fun kino_proxy_unregister(proxy: Pointer, idOrUrl: String): Int
        fun kino_proxy_stop(proxy: Pointer)
        fun kino_videocdn_parse_quality_list(raw: String): Pointer?
        fun kino_videocdn_parse_files(filesValue: String): Pointer?
        fun kino_videocdn_parse_folder_key(key: String): Pointer?
        fun kino_alloha_parse_catalog(kinopoiskId: Int, json: String): Pointer?
        fun kino_alloha_is_iframe(url: String): Int
        fun kino_alloha_normalize_name(raw: String): Pointer?
        fun kino_videohub_parse_playlist(json: String, isSeries: Int): Pointer?
        fun kino_videohub_parse_video(json: String): Pointer?
        fun kino_videohub_is_lazy(url: String): Int
        fun kino_collaps_parse_make_player(html: String): Pointer?
        fun kino_collaps_edl(video: String, audio: String?): Pointer?
        fun kino_voidboost_parse_embed(html: String): Pointer?
        fun kino_voidboost_decode_file(raw: String): Pointer?
        fun kino_voidboost_parse_quality_chunks(decoded: String): Pointer?
        fun kino_hdrezka_search_hits(base: String, html: String): Pointer?
        fun kino_hdrezka_title_page(url: String, html: String): Pointer?
        fun kino_hdrezka_translators(html: String): Pointer?
        fun kino_hdrezka_post_id(html: String): Pointer?
        fun kino_hdrezka_default_translator(html: String): Pointer?
        fun kino_hdrezka_seasons(html: String): Pointer?
        fun kino_hdrezka_episodes(html: String, season: Int): Pointer?
        fun kino_hdrezka_ladder_from_url(raw: String): Pointer?
        fun kino_hdrezka_is_anubis(html: String): Int
        fun kino_hdrezka_anubis_challenge(html: String): Pointer?
        fun kino_hdrezka_solve_anubis(randomData: String, difficulty: Int, maxAttempts: Int): Pointer?
        fun kino_hdrezka_anubis_pass_url(
            base: String,
            basePrefix: String,
            id: String,
            hashHex: String,
            nonce: Long,
            redir: String,
            elapsedMs: Long
        ): Pointer?
        fun kino_kodik_parse_candidates(source: String): Pointer?
        fun kino_kodik_accepted_candidates(
            requestJson: String,
            candidatesJson: String,
            origin: String
        ): Pointer?
        fun kino_kodik_rank(requestJson: String, candidatesJson: String): Pointer?
        fun kino_kodik_normalize_title(raw: String): Pointer?
        fun kino_kodik_normalize_imdb(raw: String?): Pointer?
        fun kino_stremio_manifest(raw: String): Pointer?
        fun kino_stremio_meta_videos(raw: String): Pointer?
        fun kino_stremio_streams(raw: String): Pointer?
        fun kino_stremio_proxy_headers(streamJson: String): Pointer?
        fun kino_anistar_episodes(body: String, base: String): Pointer?
        fun kino_anistar_torrents(articleBody: String, base: String): Pointer?
        fun kino_smarthard_records(body: String): Pointer?
        fun kino_smarthard_groups(recordsJson: String): Pointer?
        fun kino_shikimori_playlist(body: String): Pointer?
        fun kino_shikimori_master_variants(masterBody: String, masterUrl: String): Pointer?
        fun kino_anixart_dubbers(responseJson: String): Pointer?
        fun kino_anixart_sources(responseJson: String): Pointer?
        fun kino_anixart_sources_updates(responseJson: String, dubberId: Int): Pointer?
        fun kino_anixart_episodes(responseJson: String): Pointer?
        fun kino_anixart_target(responseJson: String, fallbackPosition: Int): Pointer?
        fun kino_anixart_union(perSourceJson: String): Pointer?
        fun kino_anixart_order_sources(sourcesJson: String): Pointer?
        fun kino_rutracker_tracker(html: String, baseUrl: String): Pointer?
        fun kino_rutracker_username(html: String): Pointer?
        fun kino_rutracker_is_login(html: String): Int
        fun kino_anime_aniliberty_episodes(releaseJson: String): Pointer?
        fun kino_anime_aniliberty_skips(releaseJson: String): Pointer?
        fun kino_anime_kodik_tokens(body: String): Pointer?
        fun kino_anime_kodik_decode_token(value: String): Pointer?
        fun kino_anime_kodik_decode_url(value: String): Pointer?
        fun kino_anime_kodik_links(body: String): Pointer?
        fun kino_anime_kodik_episodes(itemJson: String): Pointer?
        fun kino_download_pick_variant(
            masterBody: String,
            baseUrl: String,
            preferredQuality: String?
        ): Pointer?
        fun kino_download_segments(body: String, baseUrl: String): Pointer?
        fun kino_download_local_playlist(initName: String?, writtenJson: String): Pointer?
        fun kino_download_aes_decrypt(
            cipher: ByteArray,
            cipherLen: Int,
            key: ByteArray,
            iv: ByteArray,
            outLen: IntByReference
        ): Pointer?
        fun kino_source_parse_merge(parsesJson: String): Pointer?
        fun kino_source_parse_translation_sources(parsesJson: String): Pointer?
        fun kino_source_parse_hls_ladder(body: String, masterUrl: String): Pointer?
        fun kino_source_parse_ladder(fileField: String): Pointer?
        fun kino_generic_embed_parse(
            sourceName: String,
            dubIdPrefix: String,
            embedUrl: String,
            html: String,
            headersJson: String
        ): Pointer?
        fun kino_generic_embed_collaps(
            typeName: String,
            headersJson: String,
            qualitiesJson: String,
            html: String
        ): Pointer?
        fun kino_generic_embed_extract(html: String, embedUrl: String): Pointer?
        fun kino_bytes_free(ptr: Pointer, len: Int)
        fun kino_string_free(ptr: Pointer)
    }

    @Volatile
    private var library: KinoCore? = null

    @Volatile
    private var installed = false

    /** true, если нативная библиотека реально загружена и провайдеры активны. */
    val isLoaded: Boolean get() = library != null

    /** Подключает Rust-провайдеры. Идемпотентно; вызывать до первых резолвов. */
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        if (
            System.getenv("KINO_RUST_DISABLE") == "1" ||
            System.getProperty("kino.rust.disable") == "true"
        ) {
            println("[Kino] Rust core отключён (KINO_RUST_DISABLE / kino.rust.disable)")
            return
        }
        val lib = loadLibrary() ?: return

        DdbbTurboNative.windowProvider = { blob ->
            callString(lib) { it.kino_turbo_window(blob) }
        }
        DdbbTurboNative.entriesProvider = { blob ->
            callBytes(lib) { l, len -> l.kino_turbo_entries_bin(blob, len) }
                ?.let(DdbbTurboBinaryCodec::decodeEntries)
        }
        DdbbTurboNative.qualitiesProvider = { blob ->
            callBytes(lib) { l, len -> l.kino_turbo_qualities_bin(blob, len) }
                ?.let(DdbbTurboBinaryCodec::decodePairs)
        }
        ShikiIndexNative.provider = object : ShikiIndexNative.Provider {
            override fun parse(jsonBytes: ByteArray): ShikiIndexNative.Delegate? {
                val ptr = runCatching {
                    lib.kino_shiki_index_create(jsonBytes, jsonBytes.size)
                }.getOrNull() ?: return null
                val handle = Pointer.nativeValue(ptr)
                return NativeShikiDelegate(
                    handle = handle,
                    matchJson = { h, query ->
                        callString(lib) { it.kino_shiki_index_match(Pointer(h), query) }
                    },
                    free = { h -> runCatching { lib.kino_shiki_index_free(Pointer(h)) } }
                )
            }
        }
        VideocdnNative.provider = object : VideocdnNative.Provider {
            override fun parseQualityListJson(raw: String): String? =
                callString(lib) { it.kino_videocdn_parse_quality_list(raw) }

            override fun parseFilesJson(filesValue: String): String? =
                callString(lib) { it.kino_videocdn_parse_files(filesValue) }

            override fun parseFolderKeyJson(key: String): String? =
                callString(lib) { it.kino_videocdn_parse_folder_key(key) }
        }
        AllohaNative.provider = object : AllohaNative.Provider {
            override fun parseCatalogJson(kinopoiskId: Int, catalogJson: String): String? =
                callString(lib) { it.kino_alloha_parse_catalog(kinopoiskId, catalogJson) }

            override fun isIframe(url: String): Boolean? =
                runCatching { lib.kino_alloha_is_iframe(url) != 0 }.getOrNull()

            override fun normalizeName(raw: String): String? =
                callString(lib) { it.kino_alloha_normalize_name(raw) }
        }
        VideoHubNative.provider = object : VideoHubNative.Provider {
            override fun parsePlaylistJson(json: String, isSeries: Boolean): String? =
                callString(lib) {
                    it.kino_videohub_parse_playlist(json, if (isSeries) 1 else 0)
                }

            override fun parseVideoJson(json: String): String? =
                callString(lib) { it.kino_videohub_parse_video(json) }

            override fun isLazyLink(url: String): Boolean? =
                runCatching { lib.kino_videohub_is_lazy(url) != 0 }.getOrNull()
        }
        WebmasterNative.provider = object : WebmasterNative.Provider {
            override fun collapsParseMakePlayerJson(html: String): String? =
                callString(lib) { it.kino_collaps_parse_make_player(html) }

            override fun collapsEdl(videoUrl: String, audioUrl: String?): String? =
                callString(lib) { it.kino_collaps_edl(videoUrl, audioUrl) }

            override fun voidboostParseEmbedJson(html: String): String? =
                callString(lib) { it.kino_voidboost_parse_embed(html) }

            override fun voidboostDecodeFile(raw: String): String? =
                callString(lib) { it.kino_voidboost_decode_file(raw) }

            override fun voidboostParseQualityChunksJson(decoded: String): String? =
                callString(lib) { it.kino_voidboost_parse_quality_chunks(decoded) }
        }
        HdrezkaNative.provider = object : HdrezkaNative.Provider {
            override fun searchHitsJson(base: String, html: String): String? =
                callString(lib) { it.kino_hdrezka_search_hits(base, html) }

            override fun titlePageJson(url: String, html: String): String? =
                callString(lib) { it.kino_hdrezka_title_page(url, html) }

            override fun translatorsJson(html: String): String? =
                callString(lib) { it.kino_hdrezka_translators(html) }

            override fun postId(html: String): String? =
                callString(lib) { it.kino_hdrezka_post_id(html) }

            override fun defaultTranslator(html: String): String? =
                callString(lib) { it.kino_hdrezka_default_translator(html) }

            override fun seasonsJson(html: String): String? =
                callString(lib) { it.kino_hdrezka_seasons(html) }

            override fun episodesJson(html: String, season: Int): String? =
                callString(lib) { it.kino_hdrezka_episodes(html, season) }

            override fun ladderFromUrlJson(raw: String): String? =
                callString(lib) { it.kino_hdrezka_ladder_from_url(raw) }

            override fun isAnubisChallenge(html: String): Boolean? =
                runCatching { lib.kino_hdrezka_is_anubis(html) != 0 }.getOrNull()

            override fun anubisChallengeJson(html: String): String? =
                callString(lib) { it.kino_hdrezka_anubis_challenge(html) }

            override fun solveAnubisJson(
                randomData: String,
                difficulty: Int,
                maxAttempts: Int
            ): String? = callString(lib) {
                it.kino_hdrezka_solve_anubis(randomData, difficulty, maxAttempts)
            }

            override fun anubisPassUrl(
                base: String,
                basePrefix: String,
                id: String,
                hashHex: String,
                nonce: Long,
                redir: String,
                elapsedMs: Long
            ): String? = callString(lib) {
                it.kino_hdrezka_anubis_pass_url(
                    base, basePrefix, id, hashHex, nonce, redir, elapsedMs
                )
            }
        }
        KodikNative.provider = object : KodikNative.Provider {
            override fun parseCandidatesJson(itemsJson: String): String? =
                callString(lib) { it.kino_kodik_parse_candidates(itemsJson) }

            override fun acceptedCandidatesJson(
                requestJson: String,
                candidatesJson: String,
                origin: String
            ): String? = callString(lib) {
                it.kino_kodik_accepted_candidates(requestJson, candidatesJson, origin)
            }

            override fun rankJson(requestJson: String, candidatesJson: String): String? =
                callString(lib) { it.kino_kodik_rank(requestJson, candidatesJson) }

            override fun normalizeTitle(raw: String): String? =
                callString(lib) { it.kino_kodik_normalize_title(raw) }

            override fun normalizeImdb(raw: String?): String? =
                callString(lib) { it.kino_kodik_normalize_imdb(raw) }
        }
        StremioNative.provider = object : StremioNative.Provider {
            override fun manifestJson(raw: String): String? =
                callString(lib) { it.kino_stremio_manifest(raw) }

            override fun metaVideosJson(raw: String): String? =
                callString(lib) { it.kino_stremio_meta_videos(raw) }

            override fun streamsJson(raw: String): String? =
                callString(lib) { it.kino_stremio_streams(raw) }

            override fun proxyHeadersJson(streamJson: String): String? =
                callString(lib) { it.kino_stremio_proxy_headers(streamJson) }
        }
        AniStarNative.provider = object : AniStarNative.Provider {
            override fun episodesJson(body: String, base: String): String? =
                callString(lib) { it.kino_anistar_episodes(body, base) }

            override fun torrentsJson(articleBody: String, base: String): String? =
                callString(lib) { it.kino_anistar_torrents(articleBody, base) }
        }
        SmarthardNative.provider = object : SmarthardNative.Provider {
            override fun recordsJson(body: String): String? =
                callString(lib) { it.kino_smarthard_records(body) }

            override fun groupsJson(recordsJson: String): String? =
                callString(lib) { it.kino_smarthard_groups(recordsJson) }
        }
        ShikimoriVideoNative.provider = object : ShikimoriVideoNative.Provider {
            override fun playlistJson(body: String): String? =
                callString(lib) { it.kino_shikimori_playlist(body) }

            override fun masterVariantsJson(masterBody: String, masterUrl: String): String? =
                callString(lib) { it.kino_shikimori_master_variants(masterBody, masterUrl) }
        }
        AnixartNative.provider = object : AnixartNative.Provider {
            override fun dubbersJson(responseJson: String): String? =
                callString(lib) { it.kino_anixart_dubbers(responseJson) }

            override fun sourcesJson(responseJson: String): String? =
                callString(lib) { it.kino_anixart_sources(responseJson) }

            override fun sourcesUpdatesJson(responseJson: String, dubberId: Int): String? =
                callString(lib) { it.kino_anixart_sources_updates(responseJson, dubberId) }

            override fun episodesJson(responseJson: String): String? =
                callString(lib) { it.kino_anixart_episodes(responseJson) }

            override fun targetEpisodeJson(
                responseJson: String,
                fallbackPosition: Int
            ): String? = callString(lib) {
                it.kino_anixart_target(responseJson, fallbackPosition)
            }

            override fun unionEpisodesJson(perSourceJson: String): String? =
                callString(lib) { it.kino_anixart_union(perSourceJson) }

            override fun orderSourcesJson(sourcesJson: String): String? =
                callString(lib) { it.kino_anixart_order_sources(sourcesJson) }
        }
        RutrackerNative.provider = object : RutrackerNative.Provider {
            override fun trackerJson(html: String, baseUrl: String): String? =
                callString(lib) { it.kino_rutracker_tracker(html, baseUrl) }

            override fun username(html: String): String? =
                callString(lib) { it.kino_rutracker_username(html) }

            override fun isLoginPage(html: String): Boolean? =
                runCatching { lib.kino_rutracker_is_login(html) != 0 }.getOrNull()
        }
        AnimeCoreNative.provider = object : AnimeCoreNative.Provider {
            override fun anilibertyEpisodesJson(releaseJson: String): String? =
                callString(lib) { it.kino_anime_aniliberty_episodes(releaseJson) }

            override fun anilibertySkipsJson(releaseJson: String): String? =
                callString(lib) { it.kino_anime_aniliberty_skips(releaseJson) }

            override fun kodikTokensJson(body: String): String? =
                callString(lib) { it.kino_anime_kodik_tokens(body) }

            override fun kodikDecodeToken(value: String): String? =
                callString(lib) { it.kino_anime_kodik_decode_token(value) }

            override fun kodikDecodeUrl(value: String): String? =
                callString(lib) { it.kino_anime_kodik_decode_url(value) }

            override fun kodikLinksJson(body: String): String? =
                callString(lib) { it.kino_anime_kodik_links(body) }

            override fun kodikEpisodesJson(itemJson: String): String? =
                callString(lib) { it.kino_anime_kodik_episodes(itemJson) }
        }
        DownloadNative.provider = object : DownloadNative.Provider {
            override fun pickVariant(
                masterBody: String,
                baseUrl: String,
                preferredQuality: String?
            ): String? = callString(lib) {
                it.kino_download_pick_variant(masterBody, baseUrl, preferredQuality)
            }

            override fun segmentsJson(body: String, baseUrl: String): String? =
                callString(lib) { it.kino_download_segments(body, baseUrl) }

            override fun localPlaylist(initName: String?, writtenJson: String): String? =
                callString(lib) { it.kino_download_local_playlist(initName, writtenJson) }

            override fun decrypt(cipher: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? =
                callBytes(lib) { library, length ->
                    library.kino_download_aes_decrypt(
                        cipher,
                        cipher.size,
                        key,
                        iv,
                        length
                    )
                }
        }
        SourceParseNative.provider = object : SourceParseNative.Provider {
            override fun mergeJson(parsesJson: String): String? =
                callString(lib) { it.kino_source_parse_merge(parsesJson) }

            override fun translationSourcesJson(parsesJson: String): String? =
                callString(lib) { it.kino_source_parse_translation_sources(parsesJson) }

            override fun hlsLadderJson(body: String, masterUrl: String): String? =
                callString(lib) { it.kino_source_parse_hls_ladder(body, masterUrl) }

            override fun ladderJson(fileField: String): String? =
                callString(lib) { it.kino_source_parse_ladder(fileField) }
        }
        GenericEmbedNative.provider = object : GenericEmbedNative.Provider {
            override fun parseJson(
                sourceName: String,
                dubIdPrefix: String,
                embedUrl: String,
                html: String,
                headersJson: String
            ): String? = callString(lib) {
                it.kino_generic_embed_parse(
                    sourceName, dubIdPrefix, embedUrl, html, headersJson
                )
            }

            override fun collapsJson(
                typeName: String,
                headersJson: String,
                qualitiesJson: String,
                html: String
            ): String? = callString(lib) {
                it.kino_generic_embed_collaps(typeName, headersJson, qualitiesJson, html)
            }

            override fun extractJson(html: String, embedUrl: String): String? =
                callString(lib) { it.kino_generic_embed_extract(html, embedUrl) }
        }
        StreamProxyNative.provider = object : StreamProxyNative.Provider {
            override fun start(host: String, port: Int): StreamProxyNative.Delegate? {
                val outPort = IntByReference(0)
                val ptr = runCatching {
                    lib.kino_proxy_start(host, port, outPort)
                }.getOrNull() ?: return null
                val baseUrl = callString(lib) { it.kino_proxy_base_url(ptr) }
                if (baseUrl.isNullOrBlank()) {
                    runCatching { lib.kino_proxy_stop(ptr) }
                    return null
                }
                return NativeStreamProxyDelegate(
                    handle = Pointer.nativeValue(ptr),
                    baseUrl = baseUrl,
                    registerCall = { handle, url, headersJson ->
                        callString(lib) {
                            it.kino_proxy_register(Pointer(handle), url, headersJson)
                        }
                    },
                    unregisterCall = { handle, idOrUrl ->
                        // Старая DLL без символа не должна ломать prepare:
                        // Rust всё равно подчистит маршрут по TTL/cap.
                        runCatching { lib.kino_proxy_unregister(Pointer(handle), idOrUrl) }
                    },
                    stopCall = { handle ->
                        runCatching { lib.kino_proxy_stop(Pointer(handle)) }
                    }
                )
            }
        }
        // Публикуем library последней: isLoaded=true должен означать, что все
        // провайдеры уже назначены и готовы к использованию из других потоков.
        library = lib
        println(
            "[Kino] Rust core подключён (VideoCDN/Alloha/VideoHub/Collaps/Voidboost/HDRezka/Kodik/Stremio/AniStar/Smarthard/ShikimoriVideo/Anixart/Rutracker/AnimeCore/downloads/merge/generic-embed): " +
                (libraryPath ?: "java.library.path")
        )
    }

    private var libraryPath: String? = null

    /**
     * Путь уже загруженной kino_core (null — загружена через java.library.path).
     * Нужен второму JNA-фасаду (kino-mpv), чтобы не извлекать и не грузить
     * вторую копию DLL в тот же процесс.
     */
    internal val loadedLibraryPath: String? get() = libraryPath

    private fun callString(lib: KinoCore, call: (KinoCore) -> Pointer?): String? {
        val ptr = runCatching { call(lib) }.getOrNull() ?: return null
        return try {
            ptr.getString(0, "UTF-8")
        } finally {
            runCatching { lib.kino_string_free(ptr) }
        }
    }

    private fun callBytes(
        lib: KinoCore,
        call: (KinoCore, IntByReference) -> Pointer?
    ): ByteArray? {
        val length = IntByReference(0)
        val ptr = runCatching { call(lib, length) }.getOrNull() ?: return null
        val size = length.value
        return try {
            if (size <= 0) ByteArray(0) else ptr.getByteArray(0, size)
        } finally {
            runCatching { lib.kino_bytes_free(ptr, size) }
        }
    }

    private fun loadLibrary(): KinoCore? {
        val name = libraryFileName()
        val explicit = System.getenv("KINO_CORE_LIB")
            ?: System.getProperty("kino.core.lib")
        val candidates = buildList {
            explicit?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            add(File("rust/target/release/$name"))
            add(File("../rust/target/release/$name"))
            add(File("build/rust-target/release/$name"))
            add(File("../desktopApp/build/rust-target/release/$name"))
            add(File(System.getProperty("user.home"), ".kino-desktop/native/$name"))
        }
        // JNA по умолчанию кодирует Java String/platform encoding; для
        // Shiki-запросов с кириллицей нужен явный UTF-8.
        val options = mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")
        for (file in candidates) {
            if (!file.isFile) continue
            runCatching { Native.load(file.absolutePath, KinoCore::class.java, options) }
                .onSuccess {
                    libraryPath = file.absolutePath
                    return it
                }
                .onFailure {
                    println("[Kino] Не удалось загрузить ${file.absolutePath}: ${it.message}")
                }
        }

        // Упакованное приложение: библиотека лежит в jar рядом с ресурсами.
        val resource = "/native/${osTag()}-${archTag()}/$name"
        val bundled = DesktopRustCore::class.java.getResourceAsStream(resource)
        if (bundled != null) {
            runCatching {
                val dir = Files.createTempDirectory("kino-rust").toFile()
                val target = File(dir, name)
                bundled.use { input ->
                    Files.copy(input, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                Native.load(target.absolutePath, KinoCore::class.java, options).also {
                    libraryPath = target.absolutePath
                }
            }.onSuccess { return it }
                .onFailure { println("[Kino] Не удалось загрузить bundled $resource: ${it.message}") }
        }

        // Последний шанс: библиотека уже в java.library.path.
        return runCatching { Native.load(LIB_BASE, KinoCore::class.java, options) }
            .onSuccess {
                libraryPath = null
                println("[Kino] Rust core найден в java.library.path")
            }
            .onFailure {
                println("[Kino] Rust core не найден (${it.message}); используется Kotlin-фолбэк")
            }
            .getOrNull()
    }

    private fun libraryFileName(): String = when {
        osTag() == "windows" -> "$LIB_BASE.dll"
        osTag() == "macos" -> "lib$LIB_BASE.dylib"
        else -> "lib$LIB_BASE.so"
    }

    private fun osTag(): String {
        val os = System.getProperty("os.name").lowercase(Locale.ROOT)
        return when {
            os.contains("win") -> "windows"
            os.contains("mac") || os.contains("darwin") -> "macos"
            else -> "linux"
        }
    }

    private fun archTag(): String {
        val arch = System.getProperty("os.arch").lowercase(Locale.ROOT)
        return when {
            arch.contains("aarch64") || arch.contains("arm64") -> "arm64"
            arch.contains("arm") -> "arm"
            else -> "x64"
        }
    }
}

/**
 * Desktop-делегат stream-прокси поверх opaque handle из Rust.
 *
 * [register], [unregister] и [close] могут прийти из разных потоков: FFI-вызов
 * держится под lock, а handle освобождается только после того, как lock забран
 * уже после завершения вызова. Поэтому stop не может освободить handle между
 * проверкой и FFI — все действия сериализованы lock'ом. Повторный [close] — no-op.
 */
private class NativeStreamProxyDelegate(
    handle: Long,
    override val baseUrl: String,
    private val registerCall: (Long, String, String?) -> String?,
    private val unregisterCall: (Long, String) -> Unit,
    private val stopCall: (Long) -> Unit,
) : StreamProxyNative.Delegate {
    private val lock = Any()
    private var handle = handle

    override fun register(url: String, headersJson: String?): String? {
        return synchronized(lock) {
            val current = handle
            if (current == 0L) return null
            // FFI выполняется под lock: close не освободит handle до возврата.
            registerCall(current, url, headersJson)
        }
    }

    override fun unregister(idOrUrl: String) {
        synchronized(lock) {
            val current = handle
            if (current == 0L) return
            unregisterCall(current, idOrUrl)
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
            // stop вне lock: register уже завершился и держать его не нужно.
            stopCall(current)
        }
    }
}
