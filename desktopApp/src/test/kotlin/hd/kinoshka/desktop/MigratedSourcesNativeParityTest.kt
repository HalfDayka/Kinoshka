package hd.kinoshka.desktop

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import hd.kinoshka.app.data.source.AnimeCoreNative
import hd.kinoshka.app.data.source.AnixartNative
import hd.kinoshka.app.data.source.AnixartVideoResolver
import hd.kinoshka.app.data.source.DdbbStreamResolver
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.DownloadNative
import hd.kinoshka.app.data.source.GenericEmbedNative
import hd.kinoshka.app.data.source.RutrackerNative
import hd.kinoshka.app.data.source.RutrackerResolver
import hd.kinoshka.app.data.source.SourceParseNative
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Desktop-JNA parity/golden для последних источников и download-ядра. */
class MigratedSourcesNativeParityTest {

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded
        )
    }

    // --- Anixart ---

    private val dubbersJson = """
        {"code":0,"types":[
          {"id":2,"name":"AniDUB","is_sub":false,"view_count":100},
          {"id":1,"name":"","is_sub":true,"view_count":500,"pinned":true},
          {"id":0,"name":"Broken"}
        ]}
    """.trimIndent()

    @Test
    fun `anixart dubbers sources episodes and target decode`() {
        requireNative()
        val dubbers = AnixartNative.parseDubbers(JSONObject(dubbersJson))
        assertNotNull(dubbers)
        assertEquals(listOf(1, 2), dubbers!!.map { it.id })
        assertEquals("Озвучка 1", dubbers[0].name)
        assertTrue(dubbers[0].isSub)

        val sourcesJson = """{"code":0,"sources":[
            {"id":7,"name":"Kodik"},{"id":1,"name":"Sibnet"},
            {"id":3,"name":"Источник 3 (не работает)"}]}"""
        val sources = AnixartNative.parseSources(JSONObject(sourcesJson))
        assertNotNull(sources)
        assertEquals(listOf(7, 1), sources!!.map { it.id })

        val episodesJson = """{"code":0,"episodes":[
            {"position":2,"name":"","url":"https://x/2","iframe":true},
            {"position":1,"name":"Первая","url":"https://x/1"},
            {"position":1,"name":"дубль","url":"https://x/dup"}]}"""
        val episodes = AnixartNative.parseEpisodes(JSONObject(episodesJson))
        assertNotNull(episodes)
        assertEquals(listOf(1, 2), episodes!!.map { it.position })
        assertEquals("Первая", episodes[0].name)
        assertEquals("Серия", episodes[1].name)
        assertTrue(episodes[1].iframe)

        val target = AnixartNative.parseTargetEpisode(
            JSONObject("""{"code":0,"episode":{"position":3,"name":"","url":"https://x/t","iframe":true}}"""),
            1
        )
        assertNotNull(target)
        assertEquals(3, target!!.position)
        assertEquals("Серия", target.name)

        val kodik = listOf(
            AnixartVideoResolver.Episode(1, "Серия", "https://kodikplayer.com/seria/1/abc/720p", true),
            AnixartVideoResolver.Episode(2, "Серия", "https://kodikplayer.com/seria/2/def/720p", true)
        )
        val sibnet = listOf(
            AnixartVideoResolver.Episode(1, "1 серия", "https://video.sibnet.ru/shell.php?videoid=1", false)
        )
        val united = AnixartVideoResolver.unionEpisodes(listOf(kodik, sibnet))
        assertEquals(listOf(1, 2), united.episodes.map { it.position })
        assertEquals("1 серия", united.episodes[0].name)
        assertEquals("720p", united.bestQuality[1])
    }

    // --- Rutracker ---

    private val trackerPage = """
        <table id="tor-tbl"><tbody>
        <tr class="hl-tr">
          <td class="row1"><a class="tLink" href="viewtopic.php?t=111">Матрица / The Matrix (1999) [1080p, HEVC]</a></td>
          <td class="row1"><a href="dl.php?t=111">2.45&nbsp;GB</a></td>
          <td class="row1"><b class="seedmed">123</b></td>
          <td class="row1"><b class="leechmed">4</b></td>
        </tr>
        <tr class="hl-tr">
          <td class="row1"><a class="tLink" href="./viewtopic.php?t=222"><span>Интерстеллар</span> (2014) 720p</a></td>
          <td class="row1"><a href="./dl.php?t=222">1.4 GB</a></td>
          <td class="row1 seedmed"><span class="seedmed">7</span></td>
          <td class="row1"><span class="leechmed">0</span></td>
        </tr>
        </tbody></table>
    """.trimIndent()

    @Test
    fun `rutracker tracker matches kotlin fallback`() {
        requireNative()
        val native = RutrackerResolver.parseTrackerPage(trackerPage, "https://rutracker.org")
        val saved = RutrackerNative.provider
        val kotlin = try {
            RutrackerNative.provider = null
            RutrackerResolver.parseTrackerPage(trackerPage, "https://rutracker.org")
        } finally {
            RutrackerNative.provider = saved
        }
        assertEquals(kotlin, native)
        assertEquals(2, native.size)
        assertEquals("1080p", native[0].quality)
        assertEquals(123, native[0].seeders)
        assertEquals("HEVC", native[0].codec)
        assertEquals("https://rutracker.org/forum/dl.php?t=111", native[0].torrentUrl)

        val googleHtml = """<div class="topmenu"><a href="profile.php?mode=viewprofile&u=123">Кинолюбитель</a></div>"""
        assertEquals("Кинолюбитель", RutrackerResolver.parseUsername(googleHtml))
        assertNull(RutrackerResolver.parseUsername(trackerPage))
        assertTrue(
            RutrackerResolver.isLoginPage(
                """<input type="text" name="login_username" />"""
            )
        )
        assertFalse(RutrackerResolver.isLoginPage(trackerPage))
    }

    // --- Anime core ---

    @Test
    fun `anime core aniliberty and kodik decode`() {
        requireNative()
        val release = JSONObject("""{"episodes":[
            {"ordinal":2,"name":"Вторая","hls_1080":"https://x/2"},
            {"ordinal":1,"name":"","name_english":"First","hls_720":"https://x/1",
             "opening":{"start":5,"stop":95},"ending":{"start":1400,"stop":1490},"duration":1500},
            {"ordinal":1,"name":"дубль"}
        ]}""")
        val episodes = AnimeCoreNative.anilibertyEpisodes(release)
        assertNotNull(episodes)
        assertEquals(listOf(1, 2), episodes!!.map { it.number })
        assertEquals("First", episodes[0].title)
        assertEquals("720p", episodes[0].maxQuality)
        assertEquals("1080p", episodes[1].maxQuality)

        val skips = AnimeCoreNative.anilibertySkips(release)
        assertNotNull(skips)
        assertEquals(5, skips!![1]?.opening?.startSec)
        assertEquals(1500, skips[1]?.sourceDurationSec)

        // Two reversed base64 halves: "hello" + "world".
        val b64 = java.util.Base64.getEncoder()
        val token = b64.encodeToString("hello".toByteArray()).reversed() +
            b64.encodeToString("world".toByteArray()).reversed()
        assertEquals("helloworld", AnimeCoreNative.decodeKodikToken(token))

        val links = """{"links":{"720":{"src":"${rotBase64("https://cdn/720.m3u8")}"},
            "1080":"${rotBase64("https://cdn/1080.m3u8")}"}}"""
        val parsed = AnimeCoreNative.kodikLinks(links)
        assertNotNull(parsed)
        assertEquals("https://cdn/720.m3u8", parsed!!["720p"])
        assertTrue(parsed.containsKey("1080p"))

        val item = JSONObject("""{"seasons":{"1":{"episodes":{
            "1":{"link":"https://x/s1e1"}}},"2":{"episodes":{"3":"https://x/s2e3"}}}}""")
        val kodikEpisodes = AnimeCoreNative.kodikEpisodes(item)
        assertNotNull(kodikEpisodes)
        assertEquals(listOf(1, 3), kodikEpisodes!!.map { it.number })
        assertEquals("Сезон 2, Серия 3", kodikEpisodes[1].title)
    }

    /** Applies the inverse of Kodik's ROT+base64 scheme for a fixture. */
    private fun rotBase64(value: String, rot: Int = 5): String {
        val encoded = java.util.Base64.getEncoder().encodeToString(value.toByteArray())
        return encoded.map { ch ->
            when {
                ch in 'A'..'Z' -> ((ch - 'A' + rot) % 26 + 'A'.code).toChar()
                ch in 'a'..'z' -> ((ch - 'a' + rot) % 26 + 'a'.code).toChar()
                else -> ch
            }
        }.joinToString("")
    }

    // --- Generic embed ---

    private val collapsMovieHtml =
        "makePlayer({title:\"Фильм\",source:{hls:\"https://c/master.m3u8\",audio:{names:[\"Многоголосый\"]}}});"

    private val collapsSeriesHtml = "<html><script>\nmakePlayer({title:\"Шоу\",playlist:{seasons:[{season:1,episodes:[" +
        "{episode:1,hls:\"https://c/e1.m3u8\",title:\"Начало\",audio:{names:[\"Дубляж\"]},cc:[]}," +
        "{episode:2,hls:\"https://c/e2.m3u8\",title:\"Второй\",audio:{names:[\"Дубляж\"]}}]}]}});\n</script>"

    @Test
    fun `generic embed matches kotlin fallback`() {
        requireNative()
        val headers = mapOf("Referer" to "https://api.delivembd.ws/", "User-Agent" to "UA")
        val url = "https://api.delivembd.ws/embed/kp/301"

        val nativeMovie = DdbbStreamResolver.parseGenericEmbed(
            "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, collapsMovieHtml, headers
        )
        val nativeSeries = DdbbStreamResolver.parseGenericEmbed(
            "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, collapsSeriesHtml, headers
        )
        val saved = GenericEmbedNative.provider
        val kotlinMovie: hd.kinoshka.app.data.source.DdbbStreamResolver.SourceParse?
        val kotlinSeries: hd.kinoshka.app.data.source.DdbbStreamResolver.SourceParse?
        val kotlinExtract: Pair<Map<String, String>, Map<String, String>>?
        try {
            GenericEmbedNative.provider = null
            kotlinMovie = DdbbStreamResolver.parseGenericEmbed(
                "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, collapsMovieHtml, headers
            )
            kotlinSeries = DdbbStreamResolver.parseGenericEmbed(
                "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, collapsSeriesHtml, headers
            )
            kotlinExtract = DdbbStreamResolver.extractFromEmbed(collapsMovieHtml, url)
        } finally {
            GenericEmbedNative.provider = saved
        }
        assertEquals(kotlinMovie, nativeMovie)
        assertEquals(kotlinSeries, nativeSeries)
        assertNotNull(nativeMovie)
        assertEquals("https://c/master.m3u8", nativeMovie!!.url)
        assertEquals("Многоголосый", nativeMovie.voiceRows.single().first)
        assertNotNull(nativeSeries)
        assertEquals(2, nativeSeries!!.tracks.size)
        assertEquals("custom|CUSTOM_TEST|collaps:0", nativeSeries.tracks[0].dubId)
        assertEquals(0, nativeSeries.tracks[0].audioTrackIndex)
        val nativeExtract = GenericEmbedNative.extract(collapsMovieHtml, url)
        assertNotNull(nativeExtract)
        assertEquals(kotlinExtract!!.second, nativeExtract!!.second)
        assertEquals(kotlinExtract.first["Referer"], nativeExtract.first["Referer"])
    }

    // --- SourceParse merge/rank ---

    @Test
    fun `source parse merge and hls ladder match kotlin`() {
        requireNative()
        val turbo = DdbbStreamResolver.SourceParse(
            sourceName = "Turbo",
            url = "https://t/a1080.mp4",
            headers = mapOf("Referer" to "https://t/"),
            qualities = mapOf("Auto" to "https://t/a1080.mp4"),
            voiceRows = listOf("Дубляж" to "https://t/a1080.mp4", "МVO" to "https://t/b.mp4"),
            tracks = listOf(
                DdbbEpisodeTrack("turbo|dub", "Дубляж", 1, 1, null, "https://t/s1e1.mp4")
            ),
            ladders = mapOf("https://t/a1080.mp4" to mapOf("1080p" to "https://t/a1080.mp4"))
        )
        val videocdn = DdbbStreamResolver.SourceParse(
            sourceName = "VideoCDN",
            url = "https://v/x1080.mp4",
            headers = mapOf("User-Agent" to "UA"),
            qualities = mapOf("Auto" to "https://v/x1080.mp4"),
            voiceRows = listOf("Дубляж" to "https://v/x1080.mp4", "Original" to "https://v/o.mp4"),
            tracks = listOf(
                DdbbEpisodeTrack("turbo|dub", "Дубляж", 1, 1, null, "https://other/s1e1.mp4"),
                DdbbEpisodeTrack("videocdn|1", "Netflix", 1, 2, null, "https://v/s1e2.mp4")
            ),
            ladders = mapOf("https://v/x1080.mp4" to mapOf("1080p" to "https://v/x1080.mp4"))
        )
        val parses = listOf(turbo, videocdn)
        val native = DdbbStreamResolver.mergeSourceParses(parses)
        val saved = SourceParseNative.provider
        val kotlin = try {
            SourceParseNative.provider = null
            DdbbStreamResolver.mergeSourceParses(parses)
        } finally {
            SourceParseNative.provider = saved
        }
        assertEquals(kotlin, native)
        assertEquals(listOf("Дубляж", "МVO", "Original"), native.voiceRows.map { it.first })
        assertEquals(2, native.tracks.size)
        assertEquals("https://t/s1e1.mp4", native.tracks.first().playerUrl)
        assertEquals(mapOf("Referer" to "https://t/"), native.headersByUrl["https://t/a1080.mp4"])
        assertEquals(mapOf("User-Agent" to "UA"), native.headersByUrl["https://v/x1080.mp4"])

        assertEquals(
            mapOf("Дубляж" to "Turbo", "МVO" to "Turbo", "Original" to "VideoCDN"),
            DdbbStreamResolver.translationSources(parses)
        )

        val master = """#EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480
            480/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
            https://cdn.example/1080/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
            720/index.m3u8"""
        val ladder = DdbbStreamResolver.parseHlsVariantLadder(
            master, "https://cdn.example/path/master.m3u8"
        )
        assertEquals(listOf("1080p", "720p", "480p"), ladder.keys.toList())
        assertEquals("https://cdn.example/path/720/index.m3u8", ladder["720p"])
    }

    // --- Downloads ---

    @Test
    fun `download planner and aes decode`() {
        requireNative()
        val master = """#EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720
            /720/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1920x1080
            /1080/index.m3u8"""
        assertEquals(
            "https://cdn.example/1080/index.m3u8",
            DownloadNative.pickVariant(master, "https://cdn.example/master.m3u8", "1080p")
        )

        val media = """#EXTM3U
            #EXT-X-MEDIA-SEQUENCE:4
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090a0b0c0d0e0f
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="100@0"
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:50@10
            seg.ts
            #EXT-X-ENDLIST"""
        val segmentsJson = DownloadNative.segmentsJson(media, "https://cdn.example/1080/index.m3u8")
        assertNotNull(segmentsJson)
        val segments = JSONArray(segmentsJson!!)
        assertEquals(1, segments.length())
        val seg = segments.getJSONObject(0)
        assertEquals("https://cdn.example/1080/seg.ts", seg.getString("url"))
        assertEquals("bytes=10-59", seg.getString("rangeHeader"))
        assertEquals("https://cdn.example/1080/init.mp4", seg.getString("mapUrl"))
        assertEquals("bytes=0-99", seg.getString("mapRange"))
        assertEquals("https://cdn.example/1080/key.bin", seg.getJSONObject("key").getString("uri"))

        val playlist = DownloadNative.localPlaylist(
            null,
            listOf("seg_0000.ts" to 4.0, "seg_0001.ts" to 2.5)
        )
        assertNotNull(playlist)
        assertTrue(playlist!!.contains("#EXT-X-TARGETDURATION:5"))
        assertTrue(playlist.contains("#EXTINF:4.000"))
        assertTrue(playlist.contains("#EXT-X-ENDLIST"))

        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16) { (15 - it).toByte() }
        val plain = "hello native download".toByteArray()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(plain)
        assertArrayEquals(plain, DownloadNative.decrypt(cipher, key, iv))
    }
}
