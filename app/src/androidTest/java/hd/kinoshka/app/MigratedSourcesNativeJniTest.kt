package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import hd.kinoshka.app.data.source.AnimeCoreNative
import hd.kinoshka.app.data.source.AnixartNative
import hd.kinoshka.app.data.source.AnixartVideoResolver
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.DdbbStreamResolver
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** JNI smoke/parity для Anixart, Rutracker, anime-core и download-ядра. */
@RunWith(AndroidJUnit4::class)
class MigratedSourcesNativeJniTest {

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "Rust core / JNI последних срезов недоступен",
            AnixartNative.provider != null &&
                RutrackerNative.provider != null &&
                AnimeCoreNative.provider != null &&
                DownloadNative.provider != null &&
                SourceParseNative.provider != null &&
                GenericEmbedNative.provider != null
        )
    }

    @Test
    fun genericEmbedCollapsDecode() {
        requireNative()
        val movie = "makePlayer({title:\"Фильм\",source:{hls:\"https://c/master.m3u8\"," +
            "audio:{names:[\"Многоголосый\"]}}});"
        val series = "<html><script>makePlayer({title:\"Шоу\",playlist:{seasons:[{season:1," +
            "episodes:[{episode:1,hls:\"https://c/e1.m3u8\",title:\"Начало\"," +
            "audio:{names:[\"Дубляж\"]},cc:[]}]}]}});</script>"
        val headers = mapOf("Referer" to "https://api.delivembd.ws/", "User-Agent" to "UA")
        val url = "https://api.delivembd.ws/embed/kp/301"

        val nativeMovie = DdbbStreamResolver.parseGenericEmbed(
            "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, movie, headers
        )
        val nativeSeries = DdbbStreamResolver.parseGenericEmbed(
            "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, series, headers
        )
        assertNotNull(nativeMovie)
        assertEquals("https://c/master.m3u8", nativeMovie!!.url)
        assertEquals("Многоголосый", nativeMovie.voiceRows.single().first)
        assertNotNull(nativeSeries)
        assertEquals(1, nativeSeries!!.tracks.size)
        assertEquals("custom|CUSTOM_TEST|collaps:0", nativeSeries.tracks[0].dubId)
        assertEquals(0, nativeSeries.tracks[0].audioTrackIndex)

        val saved = GenericEmbedNative.provider
        val kotlinMovie = try {
            GenericEmbedNative.provider = null
            DdbbStreamResolver.parseGenericEmbed(
                "CUSTOM_TEST", "custom|CUSTOM_TEST|", url, movie, headers
            )
        } finally {
            GenericEmbedNative.provider = saved
        }
        assertEquals(kotlinMovie, nativeMovie)
    }

    @Test
    fun sourceParseMergeAndLadderDecode() {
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
            voiceRows = listOf("Original" to "https://v/o.mp4"),
            tracks = listOf(
                DdbbEpisodeTrack("videocdn|1", "Netflix", 1, 2, null, "https://v/s1e2.mp4")
            ),
            ladders = mapOf("https://v/x1080.mp4" to mapOf("1080p" to "https://v/x1080.mp4"))
        )
        val merged = DdbbStreamResolver.mergeSourceParses(listOf(turbo, videocdn))
        assertEquals(listOf("Дубляж", "МVO", "Original"), merged.voiceRows.map { it.first })
        assertEquals(2, merged.tracks.size)
        assertEquals(mapOf("User-Agent" to "UA"), merged.headersByUrl["https://v/x1080.mp4"])
        assertEquals(
            mapOf("Дубляж" to "Turbo", "МVO" to "Turbo", "Original" to "VideoCDN"),
            DdbbStreamResolver.translationSources(listOf(turbo, videocdn))
        )

        val master = """#EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480
            /480/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
            /1080/index.m3u8"""
        val ladder = DdbbStreamResolver.parseHlsVariantLadder(
            master, "https://cdn.example/master.m3u8"
        )
        assertEquals(listOf("1080p", "480p"), ladder.keys.toList())
        assertEquals("https://cdn.example/1080/index.m3u8", ladder["1080p"])
    }

    @Test
    fun anixartAndRutrackerDecode() {
        requireNative()
        val dubbers = AnixartNative.parseDubbers(JSONObject("""{"code":0,"types":[
            {"id":2,"name":"AniDUB","view_count":100},
            {"id":1,"name":"","is_sub":true,"view_count":500,"pinned":true}]}"""))
        assertNotNull(dubbers)
        assertEquals(listOf(1, 2), dubbers!!.map { it.id })
        assertTrue(dubbers[0].isSub)

        val episodes = AnixartNative.parseEpisodes(JSONObject("""{"code":0,"episodes":[
            {"position":2,"name":"","url":"https://x/2","iframe":true},
            {"position":1,"name":"Первая","url":"https://x/1"}]}"""))
        assertNotNull(episodes)
        assertEquals(listOf(1, 2), episodes!!.map { it.position })
        assertEquals("Серия", episodes[1].name)

        val united = AnixartVideoResolver.unionEpisodes(
            listOf(
                listOf(AnixartVideoResolver.Episode(1, "Серия", "https://kodik/1/720p", true)),
                listOf(AnixartVideoResolver.Episode(1, "1 серия", "https://sibnet/1", false))
            )
        )
        assertEquals("1 серия", united.episodes.single().name)
        assertEquals("720p", united.bestQuality[1])

        val page = """<tr class="hl-tr">
            <td><a class="tLink" href="viewtopic.php?t=111">Матрица (1999) [1080p]</a></td>
            <td><a href="dl.php?t=111">2.45&nbsp;GB</a></td>
            <td><b class="seedmed">123</b></td><td><b class="leechmed">4</b></td>
            </tr>"""
        val links = RutrackerResolver.parseTrackerPage(page, "https://rutracker.org")
        assertEquals(1, links.size)
        assertEquals("1080p", links[0].quality)
        assertEquals("https://rutracker.org/forum/dl.php?t=111", links[0].torrentUrl)
        assertNull(RutrackerResolver.parseUsername(page))
        assertFalse(RutrackerResolver.isLoginPage(page))
        assertTrue(RutrackerResolver.isLoginPage("""<input name="login_username" />"""))
    }

    @Test
    fun animeCoreDecodesAnilibertyAndKodik() {
        requireNative()
        val release = JSONObject("""{"episodes":[
            {"ordinal":2,"name":"Вторая","hls_1080":"https://x/2"},
            {"ordinal":1,"name_english":"First","hls_720":"https://x/1",
             "opening":{"start":5,"stop":95},"ending":{"start":1400,"stop":1490},"duration":1500}]}""")
        val episodes = AnimeCoreNative.anilibertyEpisodes(release)
        assertNotNull(episodes)
        assertEquals(listOf(1, 2), episodes!!.map { it.number })
        assertEquals("First", episodes[0].title)
        assertEquals("1080p", episodes[1].maxQuality)
        val skips = AnimeCoreNative.anilibertySkips(release)
        assertNotNull(skips)
        assertEquals(5, skips!![1]?.opening?.startSec)
        assertEquals(1500, skips[1]?.sourceDurationSec)

        val b64 = java.util.Base64.getEncoder()
        val token = b64.encodeToString("hello".toByteArray()).reversed() +
            b64.encodeToString("world".toByteArray()).reversed()
        assertEquals("helloworld", AnimeCoreNative.decodeKodikToken(token))

        val item = JSONObject("""{"seasons":{"1":{"episodes":{"1":{"link":"https://x/s1e1"}}},
            "2":{"episodes":{"3":"https://x/s2e3"}}}}""")
        val kodik = AnimeCoreNative.kodikEpisodes(item)
        assertNotNull(kodik)
        assertEquals(listOf(1, 3), kodik!!.map { it.number })
        assertEquals("Сезон 2, Серия 3", kodik[1].title)
    }

    @Test
    fun downloadPlannerAndAesDecode() {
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
        val json = DownloadNative.segmentsJson(media, "https://cdn.example/1080/index.m3u8")
        assertNotNull(json)
        val segments = JSONArray(json!!)
        assertEquals(1, segments.length())
        val seg = segments.getJSONObject(0)
        assertEquals("https://cdn.example/1080/seg.ts", seg.getString("url"))
        assertEquals("bytes=10-59", seg.getString("rangeHeader"))
        assertEquals("https://cdn.example/1080/init.mp4", seg.getString("mapUrl"))

        val playlist = DownloadNative.localPlaylist(null, listOf("seg_0000.ts" to 4.0))
        assertNotNull(playlist)
        assertTrue(playlist!!.contains("#EXT-X-TARGETDURATION:5"))

        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16) { (15 - it).toByte() }
        val plain = "hello native download".toByteArray()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(plain)
        assertArrayEquals(plain, DownloadNative.decrypt(cipher, key, iv))
    }
}
