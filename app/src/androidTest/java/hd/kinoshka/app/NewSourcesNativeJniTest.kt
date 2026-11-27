package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.source.AniStarNative
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.ShikimoriVideoNative
import hd.kinoshka.app.data.source.SmarthardApi
import hd.kinoshka.app.data.source.SmarthardNative
import hd.kinoshka.app.data.source.StremioAddonResolver
import hd.kinoshka.app.data.source.StremioNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** JNI smoke/parity для Stremio, AniStar, Smarthard и ShikimoriVideo. */
@RunWith(AndroidJUnit4::class)
class NewSourcesNativeJniTest {

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "Rust core / JNI new-source providers недоступны",
            StremioNative.provider != null &&
                AniStarNative.provider != null &&
                SmarthardNative.provider != null &&
                ShikimoriVideoNative.provider != null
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

    @Test
    fun stremioManifestMetaAndStreamsMatchKotlin() {
        requireNative()
        val manifest = """{"id":"com.ex","version":"1","name":"Ex",
            "resources":["stream"],"types":["movie"],"idPrefixes":["tt"]}"""
        assertEquals(
            stremioOnly { StremioAddonResolver.parseManifest(manifest) },
            StremioAddonResolver.parseManifest(manifest)
        )
        val meta = """{"meta":{"videos":[{"season":1,"episode":2,"title":"B"},
            {"season":1,"episode":1,"title":"A"}]}}"""
        assertEquals(
            stremioOnly { StremioAddonResolver.parseMetaVideos(meta) },
            StremioAddonResolver.parseMetaVideos(meta)
        )
        val streams = """{"streams":[
            {"url":"https://cdn.example/1080.mp4","name":"Addon","title":"1080p",
             "behaviorHints":{"proxyHeaders":{"request":{"Referer":"https://ref/"}}}},
            {"infoHash":"abc"},{"name":"Broken"}]}"""
        val native = StremioAddonResolver.parseStreams(streams)
        assertEquals(stremioOnly { StremioAddonResolver.parseStreams(streams) }, native)
        assertEquals(1, native.first.size)
        assertEquals(2, native.second)
        assertEquals("https://ref/", native.first[0].headers["Referer"])
    }

    @Test
    fun aniStarEpisodesAndTorrentsDecode() {
        requireNative()
        val body = """<script>var playlst=[
            {title:"Серия 1",media_id:"1",
             files_mp4:[{title:"1080",file:"https://cdn.example/1/1080.mp4"},
                        {title:"720",file:"https://cdn.example/1/720.mp4"}]},
            {title:"Серия 2",media_id:"2",
             files:[{title:"360",file:"https://cdn.example/2/360.m3u8"}]}]</script>"""
        val episodes = AniStarNative.episodes(body, "https://v31.astar.bz")
        assertNotNull(episodes)
        assertEquals(2, episodes!!.size)
        assertEquals(1, episodes[0].number)
        assertEquals("1080p", episodes[0].bestQuality)
        assertEquals(2, episodes[0].qualities.size)

        val article = """<div class="download">
            <a href="/engine/download.php?id=7">Скачать торрент</a>
            <a href="magnet:?xt=urn:btih:abc">magnet</a></div>"""
        val torrents = AniStarNative.torrents(article, "https://v31.astar.bz")
        assertNotNull(torrents)
        assertTrue(torrents!!.isNotEmpty())
        assertTrue(torrents.any { it.magnet != null })
    }

    @Test
    fun smarthardAndShikimoriVideoDecode() {
        requireNative()
        val records = listOf(
            SmarthardApi.SmarthardRecord(1, 10, 1, "озвучка", "russian", "AniDUB", "https://sibnet.ru/shell.php?videoid=1"),
            SmarthardApi.SmarthardRecord(2, 10, 1, "озвучка", "russian", "AniDUB", "https://cdn.example/1.mp4")
        )
        val groups = SmarthardApi.groupRecords(records)
        assertEquals(1, groups.size)
        assertEquals(1, groups[0].episodeRecords.size)
        assertEquals("https://cdn.example/1.mp4", groups[0].episodeRecords.getValue(1).url)

        val playlist = """{"titleName":"Наруто","items":[
            {"vkId":"vk1","voiceStudio":"AniDUB","voiceType":"Многоголосый","season":1,"episode":1}]}"""
        val parsed = ShikimoriVideoNative.parsePlaylist(playlist)
        assertNotNull(parsed)
        assertEquals("Наруто", parsed!!.first)
        assertEquals("vk1", parsed.second.single().vkId)

        val master = """#EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720
            /720/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1920x1080
            /1080/index.m3u8"""
        val variants = ShikimoriVideoNative.parseMasterVariants(
            master, "https://cdn.example/master.m3u8"
        )
        assertNotNull(variants)
        assertEquals(2, variants!!.size)
        assertEquals("https://cdn.example/1080/index.m3u8", variants["1080p"])
    }
}
