package hd.kinoshka.app.data.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Регрессионные тесты на общих фикстурах для Collaps (embed/master) и VideoCDN
 * (`id="files"` payload). Только чистые парсеры, без сети; нативные провайдеры
 * принудительно отключены, чтобы проверялась Kotlin-ветка.
 */
class CollapsFixtureTest {

    private var savedWebmasterProvider: WebmasterNative.Provider? = null
    private var savedVideocdnProvider: VideocdnNative.Provider? = null

    @Before
    fun forceKotlinParsers() {
        savedWebmasterProvider = WebmasterNative.provider
        savedVideocdnProvider = VideocdnNative.provider
        WebmasterNative.provider = null
        VideocdnNative.provider = null
    }

    @After
    fun restoreProviders() {
        WebmasterNative.provider = savedWebmasterProvider
        VideocdnNative.provider = savedVideocdnProvider
    }

    private fun fixture(path: String) = SourceFixtureLoader.text(path)

    private fun collapsDubTracks(episode: WebmasterStreamSources.CollapsEpisode): List<Pair<Int, String>> {
        val names = episode.audioNames.ifEmpty { listOf("Collaps") }
        val order = episode.audioOrder.takeIf { it.size == names.size } ?: names.indices.toList()
        return names.mapIndexed { index, name -> (order.getOrNull(index) ?: index) to name }
    }

    @Test
    fun `collaps series embed fixture parses seasons episodes audio order and mp4`() {
        val html = fixture("sources/collaps/embed_series.html")
        val parseOrNull = WebmasterStreamSources.parseCollapsMakePlayer(html)

        assertNotNull(parseOrNull)
        val parse = parseOrNull!!
        assertNull(parse.movieHls)
        assertEquals(2, parse.seasons.size)
        assertEquals(listOf(1, 2), parse.seasons.map { it.number })

        val season1 = parse.seasons[0]
        assertEquals(2, season1.episodes.size)
        assertEquals(listOf(1, 2), season1.episodes.map { it.number })
        assertFalse("Эпизод с не-http hls должен быть пропущен",
            season1.episodes.any { it.title == "Серия 3 (служебная)" })

        val s1e1 = season1.episodes[0]
        assertEquals("https://cdn.fixture.invalid/collaps/s1e1/master.m3u8", s1e1.hls)
        assertEquals("Серия 1 \"Начало\" [пилот]", s1e1.title)
        assertEquals(listOf("Озвучка A", "Озвучка B"), s1e1.audioNames)
        assertEquals(listOf(1, 0), s1e1.audioOrder)
        assertEquals("https://cdn.fixture.invalid/collaps/s1e1/1080.mp4", s1e1.mp4)

        val s1e2 = season1.episodes[1]
        assertEquals("https://cdn.fixture.invalid/collaps/s1e2/master.m3u8", s1e2.hls)
        assertEquals("Серия 2 {продолжение}", s1e2.title)
        assertEquals(listOf("Озвучка A"), s1e2.audioNames)
        assertTrue(s1e2.audioOrder.isEmpty())
        assertEquals(
            "https://cdn.fixture.invalid/collaps/s1e2/720.mp4?token=fixture&quality=720",
            s1e2.mp4
        )

        val season2 = parse.seasons[1]
        assertEquals(2, season2.episodes.size)
        assertEquals(listOf(1, 2), season2.episodes.map { it.number })

        val s2e1 = season2.episodes[0]
        assertEquals("https://cdn.fixture.invalid/collaps/s2e1/master.m3u8", s2e1.hls)
        assertEquals("Серия 1 (сезон 2)", s2e1.title)
        assertEquals(listOf("Озвучка B"), s2e1.audioNames)
        assertEquals(listOf(2), s2e1.audioOrder)
        assertNull(s2e1.mp4)

        val s2e2 = season2.episodes[1]
        assertEquals("https://cdn.fixture.invalid/collaps/s2e2/master.m3u8", s2e2.hls)
        assertEquals("Серия \"2\" [финал]", s2e2.title)
        assertEquals(listOf("Озвучка A", "Озвучка B", "Озвучка C"), s2e2.audioNames)
        assertEquals(listOf(0, 2, 1), s2e2.audioOrder)
        assertEquals("https://cdn.fixture.invalid/collaps/s2e2/1080.mp4", s2e2.mp4)

        // resolveCollaps maps each display name to its real master rendition via audio.order.
        assertEquals(listOf(1 to "Озвучка A", 0 to "Озвучка B"), collapsDubTracks(s1e1))
        assertEquals(listOf(2 to "Озвучка B"), collapsDubTracks(s2e1))
        assertEquals(
            listOf(0 to "Озвучка A", 2 to "Озвучка B", 1 to "Озвучка C"),
            collapsDubTracks(s2e2)
        )
    }

    @Test
    fun `collaps broken embed fixture returns null without throwing`() {
        val html = fixture("sources/collaps/embed_broken.html")
        assertTrue("Фикстура должна содержать незавершённый вызов", html.contains("makePlayer({"))
        assertNull(WebmasterStreamSources.parseCollapsMakePlayer(html))
        assertNull(WebmasterStreamSources.parseCollapsMakePlayer(""))
    }

    @Test
    fun `collaps master fixture prefers audio0 first duplicate variant and resolves relative uris`() {
        val masterUrl = "https://cdn.fixture.invalid/collaps/master/master_multi_audio.m3u8"
        val master = fixture("sources/collaps/master_multi_audio.m3u8")
        val parsed = WebmasterStreamSources.parseCollapsMaster(masterUrl, master)

        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/collaps/master/audio/ru.m3u8",
                "https://cdn.fixture.invalid/collaps/master/audio/audio_en.m3u8",
                "https://cdn.fixture.invalid/collaps/shared/audio_orig.m3u8"
            ),
            parsed.audioUris
        )
        assertEquals(listOf("1080p", "720p"), parsed.variants.keys.toList())
        assertEquals(
            "https://cdn.fixture.invalid/collaps/cdnr/1080p/index.m3u8",
            parsed.variants["1080p"]
        )
        assertEquals(
            "https://cdn.fixture.invalid/collaps/master/video/720p/index.m3u8",
            parsed.variants["720p"]
        )
        assertFalse(parsed.audioUris.any { it.contains("failover") || it.contains("subs") })

        val ladderOrNull = WebmasterStreamSources.buildCollapsMasterLadder(masterUrl, master, audioIndex = 1)
        assertNotNull(ladderOrNull)
        val ladder = ladderOrNull!!
        assertEquals(listOf("1080p", "720p"), ladder.keys.toList())
        assertTrue(ladder.values.all { it.isNotBlank() })

        val video1080 = "https://cdn.fixture.invalid/collaps/cdnr/1080p/index.m3u8"
        val audioSecond = "https://cdn.fixture.invalid/collaps/master/audio/audio_en.m3u8"
        val expected1080 = "edl://%" + video1080.toByteArray(Charsets.UTF_8).size + "%" + video1080 +
            ";!new_stream;%" + audioSecond.toByteArray(Charsets.UTF_8).size + "%" + audioSecond
        assertEquals(expected1080, ladder["1080p"])
        assertFalse("Второй (failover) URL того же разрешения не должен победить",
            ladder["1080p"]!!.contains("x-bc"))
        assertFalse(ladder["1080p"]!!.contains("audio/ru.m3u8"))

        val fallback = WebmasterStreamSources.buildCollapsMasterLadder(masterUrl, master, audioIndex = 99)!!
        val audioFirst = "https://cdn.fixture.invalid/collaps/master/audio/ru.m3u8"
        assertTrue(fallback["1080p"]!!.contains(audioFirst))
        assertTrue(fallback["720p"]!!.contains(audioFirst))
        assertFalse(fallback.values.any { it.contains(audioSecond) })
    }

    @Test
    fun `collaps master without audio0 falls back to all audio groups and skips failover`() {
        val multiUrl = "https://cdn.fixture.invalid/hls/multi-audio/master.m3u8"
        val multi = fixture("manifests/master_multi_audio.m3u8")
        val parsed = WebmasterStreamSources.parseCollapsMaster(multiUrl, multi)
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/hls/multi-audio/audio_ru.m3u8",
                "https://cdn.fixture.invalid/hls/multi-audio/audio_en.m3u8",
                "https://cdn.fixture.invalid/hls/multi-audio/audio_orig.m3u8"
            ),
            parsed.audioUris
        )
        assertEquals(listOf("720p", "1080p"), parsed.variants.keys.toList())

        val thirdAudio = WebmasterStreamSources.buildCollapsMasterLadder(multiUrl, multi, 2)!!
        assertEquals(listOf("1080p", "720p"), thirdAudio.keys.toList())
        assertTrue(
            thirdAudio["1080p"]!!.contains(
                "https://cdn.fixture.invalid/hls/multi-audio/audio_orig.m3u8"
            )
        )
        assertFalse(thirdAudio.values.any { it.contains("audio_ru.m3u8") })

        val firstAudio = WebmasterStreamSources.buildCollapsMasterLadder(multiUrl, multi, 0)!!
        assertTrue(
            firstAudio["1080p"]!!.contains(
                "https://cdn.fixture.invalid/hls/multi-audio/audio_ru.m3u8"
            )
        )

        val outOfRange = WebmasterStreamSources.buildCollapsMasterLadder(multiUrl, multi, 99)!!
        assertTrue(
            outOfRange["1080p"]!!.contains(
                "https://cdn.fixture.invalid/hls/multi-audio/audio_ru.m3u8"
            )
        )

        val basicUrl = "https://cdn.fixture.invalid/hls/basic/master.m3u8"
        val basic = fixture("manifests/master_basic.m3u8")
        val basicParsed = WebmasterStreamSources.parseCollapsMaster(basicUrl, basic)
        assertTrue(basicParsed.audioUris.isEmpty())
        assertEquals(listOf("720p", "1080p"), basicParsed.variants.keys.toList())
        val basicLadder = WebmasterStreamSources.buildCollapsMasterLadder(basicUrl, basic, 0)!!
        assertEquals(listOf("1080p", "720p"), basicLadder.keys.toList())
        assertEquals("https://cdn.fixture.invalid/hls/basic/1080p/index.m3u8", basicLadder["1080p"])
        assertEquals("https://cdn.fixture.invalid/hls/basic/720p/index.m3u8", basicLadder["720p"])

        // Primary group renamed: failover groups must still be skipped.
        val failoverMaster = listOf(
            "#EXTM3U",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"failover-backup\",URI=\"https://cdn.fixture.invalid/fail/ru.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",URI=\"https://cdn.fixture.invalid/main/ru.m3u8\"",
            "#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720",
            "https://cdn.fixture.invalid/video/720p.m3u8"
        ).joinToString("\n")
        val failoverParsed = WebmasterStreamSources.parseCollapsMaster(
            "https://cdn.fixture.invalid/failover-master.m3u8",
            failoverMaster
        )
        assertEquals(listOf("https://cdn.fixture.invalid/main/ru.m3u8"), failoverParsed.audioUris)
    }

    @Test
    fun `collaps invalid master fixtures yield empty variants and null ladder`() {
        val masterUrl = "https://cdn.fixture.invalid/collaps/master/master_invalid.m3u8"
        val broken = fixture("sources/collaps/master_invalid.m3u8")
        val parsed = WebmasterStreamSources.parseCollapsMaster(masterUrl, broken)
        assertTrue(parsed.variants.isEmpty())
        assertTrue(parsed.audioUris.isEmpty())
        assertNull(WebmasterStreamSources.buildCollapsMasterLadder(masterUrl, broken, 0))

        val garbageUrl = "https://cdn.fixture.invalid/hls/invalid/master.m3u8"
        val garbage = fixture("manifests/master_invalid.m3u8")
        val garbageParsed = WebmasterStreamSources.parseCollapsMaster(garbageUrl, garbage)
        assertTrue(garbageParsed.variants.isEmpty())
        assertNull(WebmasterStreamSources.buildCollapsMasterLadder(garbageUrl, garbage, 0))
    }

    @Test
    fun `videocdn movie embed fixture extracts files value and parses translation ladders`() {
        val html = fixture("sources/collaps/webmaster_files_movie.html")
        val filesValue = WebmasterStreamSources.extractVideocdnFilesValue(html)
        assertNotNull(filesValue)
        val extracted = filesValue!!
        assertTrue(extracted.startsWith("{&quot;0&quot;:&quot;&quot;"))

        val files = WebmasterStreamSources.parseVideocdnFiles(extracted)
        assertEquals(setOf("615", "616"), files.perTranslation.keys)
        assertFalse(files.perTranslation.containsKey("0"))

        val by615 = files.perTranslation["615"]!!
        assertEquals(setOf<String?>(null), by615.keys)
        assertEquals(
            linkedMapOf(
                "1080p" to "https://cdn.fixture.invalid/a/1080.mp4",
                "720p" to "https://cdn.fixture.invalid/a/720.mp4"
            ),
            by615[null]
        )
        val ladder615 = by615[null]!!
        assertEquals(listOf("1080p", "720p"), ladder615.keys.toList())
        assertFalse(ladder615.values.any { it.contains("alt.fixture.invalid") })
        assertTrue(ladder615.values.all { it.startsWith("https://") })

        val by616 = files.perTranslation["616"]!!
        assertEquals(setOf<String?>(null), by616.keys)
        assertEquals(
            linkedMapOf("720p" to "https://cdn.fixture.invalid/b/720.mp4"),
            by616[null]
        )
    }

    @Test
    fun `videocdn series fixture parses folder ladders and broken fixture yields empty result`() {
        val seriesValue = fixture("sources/collaps/webmaster_files_series.json")
        val files = WebmasterStreamSources.parseVideocdnFiles(seriesValue)
        assertEquals(setOf("615", "616"), files.perTranslation.keys)

        val by615 = files.perTranslation["615"]!!
        assertNull(by615[null])
        assertEquals(3, by615.size)
        assertEquals(listOf("1_1", "1_2", "2_1"), by615.keys.map { it.toString() })
        assertEquals(
            linkedMapOf(
                "1080p" to "https://cdn.fixture.invalid/series/s1e1/1080.mp4",
                "720p" to "https://cdn.fixture.invalid/series/s1e1/720.mp4"
            ),
            by615["1_1"]
        )
        assertEquals(
            linkedMapOf("1080p" to "https://cdn.fixture.invalid/series/s1e2/1080.mp4"),
            by615["1_2"]
        )
        assertEquals(
            linkedMapOf("1080p" to "https://cdn.fixture.invalid/series/s2e1/1080.mp4"),
            by615["2_1"]
        )
        assertFalse(by615["2_1"]!!.values.any { it.contains("alt.fixture.invalid") })

        val by616 = files.perTranslation["616"]!!
        assertNull(by616[null])
        assertEquals(
            linkedMapOf("720p" to "https://cdn.fixture.invalid/series/alt/s1e1/720.mp4"),
            by616["1_1"]
        )

        val brokenValue = fixture("sources/collaps/webmaster_files_broken.json")
        assertTrue(WebmasterStreamSources.parseVideocdnFiles(brokenValue).perTranslation.isEmpty())
    }

    @Test
    fun `collaps movie embed and picker headers build non-empty 1080p ladder with user agent`() {
        val html = fixture("sources/collaps/embed_movie.html")
        val parseOrNull = WebmasterStreamSources.parseCollapsMakePlayer(html)
        assertNotNull(parseOrNull)
        val parse = parseOrNull!!
        assertTrue(parse.seasons.isEmpty())
        assertEquals("https://cdn.fixture.invalid/collaps/movie/master.m3u8", parse.movieHls)
        assertEquals(listOf("Озвучка A", "Озвучка B"), parse.movieAudio)
        assertEquals(
            "https://cdn.fixture.invalid/collaps/movie/1080.mp4?token=fixture&quality=1080",
            parse.movieMp4
        )
        assertFalse(parse.movieMp4!!.contains("\\/"))
        assertFalse(parse.movieMp4!!.contains("\\u0026"))

        // ensureCollapsUserAgent: add when missing, keep an existing UA in any casing.
        val bare = mapOf("Referer" to "https://cdn.fixture.invalid/")
        val withUa = WebmasterStreamSources.ensureCollapsUserAgent(bare)
        val uaEntry = withUa.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
        assertNotNull(uaEntry)
        assertTrue(uaEntry!!.value.isNotBlank())
        assertEquals(2, withUa.size)
        assertEquals(mapOf("Referer" to "https://cdn.fixture.invalid/"), bare)

        val customLower = mapOf(
            "user-agent" to "FixtureUA/1.0",
            "Referer" to "https://cdn.fixture.invalid/"
        )
        val keptLower = WebmasterStreamSources.ensureCollapsUserAgent(customLower)
        assertEquals(customLower, keptLower)
        assertEquals(1, keptLower.keys.count { it.equals("User-Agent", ignoreCase = true) })
        assertEquals(
            "FixtureUA/1.0",
            keptLower.entries.first { it.key.equals("user-agent", ignoreCase = true) }.value
        )

        val customUpper = mapOf("User-Agent" to "FixtureUA/2.0")
        assertEquals(customUpper, WebmasterStreamSources.ensureCollapsUserAgent(customUpper))
        assertEquals(1, WebmasterStreamSources.ensureCollapsUserAgent(mapOf("USER-AGENT" to "FixtureUA/3.0")).size)

        val master = fixture("sources/collaps/master_multi_audio.m3u8")
        val masterUrl = parse.movieHls!!
        val ladderOrNull = WebmasterStreamSources.buildCollapsMasterLadder(masterUrl, master, audioIndex = 0)
        assertNotNull(ladderOrNull)
        val ladder = ladderOrNull!!
        assertTrue(ladder.isNotEmpty())
        assertTrue(ladder.values.all { it.isNotBlank() })
        assertEquals(listOf("1080p", "720p"), ladder.keys.toList())
        assertEquals("1080p", ladder.keys.first())
        assertTrue(ladder["1080p"]!!.startsWith("edl://"))
        assertTrue(
            ladder["1080p"]!!.contains("https://cdn.fixture.invalid/collaps/cdnr/1080p/index.m3u8")
        )
        // Relative audio URI resolves against the movie master URL passed to the ladder builder.
        assertTrue(
            ladder["1080p"]!!.contains("https://cdn.fixture.invalid/collaps/movie/audio/ru.m3u8")
        )
        assertTrue(withUa.keys.any { it.equals("User-Agent", ignoreCase = true) })
    }
}
