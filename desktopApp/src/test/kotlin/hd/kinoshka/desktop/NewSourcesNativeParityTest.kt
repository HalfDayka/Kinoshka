package hd.kinoshka.desktop

import hd.kinoshka.app.data.source.AniStarNative
import hd.kinoshka.app.data.source.DesktopRustCore
import hd.kinoshka.app.data.source.ShikimoriVideoNative
import hd.kinoshka.app.data.source.SmarthardApi
import hd.kinoshka.app.data.source.SmarthardNative
import hd.kinoshka.app.data.source.StremioAddonResolver
import hd.kinoshka.app.data.source.StremioNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Desktop-JNA parity/golden для аниме/кастомных источников, перенесённых
 * после HDRezka/Kodik.
 */
class NewSourcesNativeParityTest {

    private fun requireNative() {
        DesktopRustCore.install()
        assumeTrue(
            "Rust core не собран — запустите :desktopApp:cargoBuild",
            DesktopRustCore.isLoaded
        )
    }

    private fun <T> stremioOnly(block: () -> T): T {
        val saved = StremioNative.provider
        StremioNative.provider = null
        return try {
            block()
        } finally {
            StremioNative.provider = saved
        }
    }

    private fun <T> smarthardOnly(block: () -> T): T {
        val saved = SmarthardNative.provider
        SmarthardNative.provider = null
        return try {
            block()
        } finally {
            SmarthardNative.provider = saved
        }
    }

    private val manifest = """
        {"id":"com.example.streams","version":"1.0.0","name":"Example Streams",
         "resources":["stream"],"types":["movie"],"idPrefixes":["tt"]}
    """.trimIndent()

    private val streams = """
        {"streams":[
          {"url":"https://cdn.example.com/matrix_1080p.mp4","name":"Example",
           "title":"1080p • Дубляж",
           "behaviorHints":{"proxyHeaders":{"request":{"Referer":"https://example.com/","X-Empty":""}}}},
          {"url":"https://cdn.example.com/matrix_720p.mp4","name":"Example"},
          {"infoHash":"abcdef","name":"Torrent"},
          {"name":"Broken"}
        ]}
    """.trimIndent()

    @Test
    fun `stremio manifest meta and streams match kotlin`() {
        requireNative()
        assertEquals(
            stremioOnly { StremioAddonResolver.parseManifest(manifest) },
            StremioAddonResolver.parseManifest(manifest)
        )
        val meta = """{"meta":{"videos":[
            {"season":1,"episode":2,"title":"Вторая"},
            {"season":0,"episode":1,"title":"Спешл"},
            {"season":1,"episode":1,"title":"Первая"}]}}"""
        assertEquals(
            stremioOnly { StremioAddonResolver.parseMetaVideos(meta) },
            StremioAddonResolver.parseMetaVideos(meta)
        )
        val native = StremioAddonResolver.parseStreams(streams)
        assertEquals(
            stremioOnly { StremioAddonResolver.parseStreams(streams) },
            native
        )
        assertEquals(2, native.first.size)
        assertEquals(2, native.second)
        assertEquals("Example • 1080p • Дубляж", native.first[0].label)
        assertEquals("https://example.com/", native.first[0].headers["Referer"])
    }

    @Test
    fun `anistar episodes and torrents decode from native`() {
        requireNative()
        val body = """
            <script>var playlst=[
             {title:"Серия 1",media_id:"101",
              files:[{title:"360",file:"https://sf2.an-media.org/hls/1/360.m3u8"}],
              files_mp4:[{title:"720",file:"https://sfhd.an-media.org/mp4/1/720.mp4"},
                         {title:"1080",file:"https://sfhd.an-media.org/mp4/1/1080.mp4"}]},
             {title:"Серия 2",media_id:"102",
              files:[{title:"360",file:"https://sf2.an-media.org/hls/2/360.m3u8"}]}
            ];</script>
        """.trimIndent()
        val episodes = AniStarNative.episodes(body, "https://v31.astar.bz")
        assertNotNull(episodes)
        assertEquals(2, episodes!!.size)
        assertEquals(listOf(1, 2), episodes.map { it.number })
        assertEquals("1080p", episodes[0].bestQuality)
        assertEquals(
            "https://sfhd.an-media.org/mp4/1/1080.mp4",
            episodes[0].bestUrl
        )
        assertEquals(3, episodes[0].qualities.size)

        val article = """
            <div class="download">
            <a href="/engine/download.php?id=7">Скачать торрент</a>
            <a href="magnet:?xt=urn:btih:abc">magnet</a>
            </div>
        """.trimIndent()
        val torrents = AniStarNative.torrents(article, "https://v31.astar.bz")
        assertNotNull(torrents)
        assertTrue(torrents!!.isNotEmpty())
        assertTrue(torrents.any { it.magnet != null })
    }

    @Test
    fun `smarthard grouping matches kotlin`() {
        requireNative()
        val records = listOf(
            SmarthardApi.SmarthardRecord(1, 10, 1, "озвучка", "russian", "AniDUB", "https://sibnet.ru/shell.php?videoid=1"),
            SmarthardApi.SmarthardRecord(2, 10, 1, "озвучка", "russian", "AniDUB", "https://cdn.example/1.mp4"),
            SmarthardApi.SmarthardRecord(3, 10, 2, "субтитры", "russian", "Subs", "https://sibnet.ru/shell.php?videoid=2")
        )
        val native = SmarthardApi.groupRecords(records)
        val kotlin = smarthardOnly { SmarthardApi.groupRecords(records) }
        assertEquals(kotlin.size, native.size)
        assertEquals(kotlin.map { it.translationId }, native.map { it.translationId })
        assertEquals(kotlin.map { it.episodeRecords.keys.toList() }, native.map { it.episodeRecords.keys.toList() })
        assertEquals(
            kotlin.map { it.episodeCandidates.mapValues { (_, rows) -> rows.map { row -> row.id } } },
            native.map { it.episodeCandidates.mapValues { (_, rows) -> rows.map { row -> row.id } } }
        )
        assertEquals("https://cdn.example/1.mp4", native[0].episodeRecords.getValue(1).url)
    }

    @Test
    fun `shikimori playlist and master variants decode from native`() {
        requireNative()
        val playlist = """
            {"titleName":"Наруто","items":[
              {"vkId":"vk1","voiceStudio":"AniDUB","voiceType":"Многоголосый","season":1,"episode":1},
              {"vkId":"","voiceStudio":"Broken"},
              {"vkId":"vk2","voiceStudio":"","voiceType":"Субтитры","episode":0}
            ]}
        """.trimIndent()
        val parsed = ShikimoriVideoNative.parsePlaylist(playlist)
        assertNotNull(parsed)
        assertEquals("Наруто", parsed!!.first)
        assertEquals(2, parsed.second.size)
        assertEquals("vk1", parsed.second[0].vkId)
        assertEquals(1, parsed.second[1].episode)

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720
            /720/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1920x1080
            1080/index.m3u8
        """.trimIndent()
        val variants = ShikimoriVideoNative.parseMasterVariants(
            master, "https://cdn.example/master.m3u8"
        )
        assertNotNull(variants)
        assertEquals(
            linkedMapOf(
                "720p" to "https://cdn.example/720/index.m3u8",
                "1080p" to "https://cdn.example/1080/index.m3u8"
            ),
            variants
        )
        assertFalse(variants!!.isEmpty())
    }
}
