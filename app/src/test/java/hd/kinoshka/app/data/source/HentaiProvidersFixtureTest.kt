package hd.kinoshka.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HentaiProvidersFixtureTest {

    private fun fixture(provider: String, name: String): String =
        SourceFixtureLoader.text("sources/$provider/$name")

    private val allHentaiBase = "https://allhentai.fixture.invalid"
    private val hentaiDreamBase = "https://hentaidream.fixture.invalid"
    private val oppaiBase = "https://oppai.fixture.invalid"

    // ============================ ALLHENTAI ============================

    @Test
    fun `allhentai search parses DLE articles and picks best title`() {
        val articles = HentaiStreamResolver.parseAllHentaiSearch(
            fixture("allhentai", "search_ok.html"),
            allHentaiBase
        )
        assertEquals(
            listOf(
                "/video/101-fixture-title-1.html" to "fixture title 1",
                "/video/102-fixture-title-2.html" to "fixture title 2"
            ),
            articles.map { it.path to it.label }
        )
        val candidates = articles.map {
            HentaiStreamResolver.CandidateView(
                it.path,
                "${it.label} ${HentaiStreamResolver.slugWords(it.path)}"
            )
        }
        assertEquals(
            "/video/101-fixture-title-1.html",
            HentaiStreamResolver.pickBest(candidates, "Fixture Title")
        )
        assertEquals(
            "/video/102-fixture-title-2.html",
            HentaiStreamResolver.pickBest(candidates, "Fixture Title 2")
        )
        assertNull(HentaiStreamResolver.pickBest(candidates, "Fixture Unknown"))

        assertTrue(
            HentaiStreamResolver.parseAllHentaiSearch(
                fixture("allhentai", "search_empty.html"),
                allHentaiBase
            ).isEmpty()
        )
        assertTrue(HentaiStreamResolver.parseAllHentaiSearch("", allHentaiBase).isEmpty())
    }

    @Test
    fun `allhentai article exposes playlist path and playlist parses episodes`() {
        assertEquals(
            "/pl/video/101/playlist.txt?a=fixture",
            HentaiStreamResolver.parsePlaylistPath(fixture("allhentai", "article_player.html"))
        )
        assertNull(HentaiStreamResolver.parsePlaylistPath(fixture("allhentai", "search_empty.html")))
        assertNull(HentaiStreamResolver.parsePlaylistPath("<html><body>no player</body></html>"))

        val episodes = HentaiStreamResolver.parsePlaylistEpisodes(
            fixture("allhentai", "playlist.txt")
        )
        assertEquals(
            listOf("Episode 1", "Episode 2", "Серия 3", "Episode 6"),
            episodes.map { it.label }
        )
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/allhentai/fixture-720p/1.mp4",
                "https://cdn.fixture.invalid/allhentai/fixture-1080p/2.mp4",
                "https://cdn.fixture.invalid/allhentai/fixture-3.mp4",
                "https://cdn.fixture.invalid/allhentai/fixture-720p-1080p/6.mp4"
            ),
            episodes.map { it.url }
        )
        assertEquals(listOf("720p", "1080p", null, "1080p"), episodes.map { it.maxQuality })

        assertTrue(HentaiStreamResolver.parsePlaylistEpisodes("not json").isEmpty())
        assertTrue(HentaiStreamResolver.parsePlaylistEpisodes("""{"not":"array"}""").isEmpty())
        assertTrue(HentaiStreamResolver.parsePlaylistEpisodes("").isEmpty())
    }

    @Test
    fun `allhentai playlist stream carries headers quality and playable episodes`() {
        val episodes = HentaiStreamResolver.parsePlaylistEpisodes(
            fixture("allhentai", "playlist.txt")
        )
        val stream = HentaiStreamResolver.buildPlaylistStream(episodes)!!
        assertEquals("https://cdn.fixture.invalid/allhentai/fixture-720p/1.mp4", stream.url)
        assertEquals(mapOf("User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT), stream.headers)
        assertEquals("720p", stream.quality)
        assertEquals("Episode 1", stream.title)
        assertEquals(4, stream.episodes.size)
        assertEquals("Episode 6", stream.episodes.last().label)
        assertEquals("1080p", stream.episodes.last().maxQuality)

        val playable = HentaiStreamResolver.playableHentaiStream(stream)!!
        assertEquals(stream.url, playable.url)
        assertEquals(mapOf("Auto" to stream.url), playable.qualities)
        assertEquals(episodes, playable.episodes)

        val single = HentaiStreamResolver.buildPlaylistStream(episodes.drop(1).take(1))!!
        assertEquals("Episode 2", single.title)
        assertEquals("1080p", single.quality)
        assertTrue(single.episodes.isEmpty())

        val auto = HentaiStreamResolver.buildPlaylistStream(
            listOf(
                HentaiEpisode(
                    "Серия 3",
                    "https://cdn.fixture.invalid/allhentai/fixture-3.mp4"
                )
            )
        )!!
        assertEquals("Auto", auto.quality)
        assertEquals("Серия 3", auto.title)

        assertNull(HentaiStreamResolver.buildPlaylistStream(emptyList()))
    }

    private fun atom(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        ByteBuffer.wrap(out).putInt(out.size).put(type.toByteArray(Charsets.US_ASCII))
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun tkhd(width: Int, height: Int, version: Int = 0): ByteArray {
        val payload = ByteArray(if (version == 1) 96 else 84)
        payload[0] = version.toByte()
        val tail = ByteBuffer.wrap(payload, payload.size - 8, 8)
        tail.putInt(width shl 16)
        tail.putInt(height shl 16)
        return atom("tkhd", payload)
    }

    @Test
    fun `mp4 probe height parses faststart tkhd atoms and rejects invalid ones`() {
        val faststart720 = atom("moov", atom("trak", tkhd(1280, 720)))
        assertEquals(720, HentaiStreamResolver.parseMp4VideoHeight(faststart720))

        val multiTrack = atom(
            "moov",
            atom("trak", tkhd(640, 480)) + atom("trak", tkhd(1920, 1080))
        )
        assertEquals(1080, HentaiStreamResolver.parseMp4VideoHeight(multiTrack))

        val version1 = atom("moov", atom("trak", tkhd(1280, 1080, version = 1)))
        assertEquals(1080, HentaiStreamResolver.parseMp4VideoHeight(version1))

        assertNull(
            HentaiStreamResolver.parseMp4VideoHeight(atom("moov", atom("trak", tkhd(50, 720))))
        )
        assertNull(
            HentaiStreamResolver.parseMp4VideoHeight(
                atom("moov", atom("trak", tkhd(1280, 720).copyOf(20)))
            )
        )
        assertNull(HentaiStreamResolver.parseMp4VideoHeight(ByteArray(0)))
    }

    // ============================ HENTAIDREAM ============================

    @Test
    fun `hentaidream search parses DLE articles on its own base`() {
        val articles = HentaiStreamResolver.parseAllHentaiSearch(
            fixture("hentaidream", "search_ok.html"),
            hentaiDreamBase
        )
        assertEquals(
            listOf(
                "/video/201-fixture-dream-1.html" to "fixture dream 1",
                "/video/202-fixture-dream-2.html" to "fixture dream 2"
            ),
            articles.map { it.path to it.label }
        )
        val candidates = articles.map {
            HentaiStreamResolver.CandidateView(
                it.path,
                "${it.label} ${HentaiStreamResolver.slugWords(it.path)}"
            )
        }
        assertEquals(
            "/video/201-fixture-dream-1.html",
            HentaiStreamResolver.pickBest(candidates, "Fixture Dream")
        )
        assertEquals(
            "/video/202-fixture-dream-2.html",
            HentaiStreamResolver.pickBest(candidates, "Fixture Dream 2")
        )
        assertTrue(
            HentaiStreamResolver.parseAllHentaiSearch(
                fixture("hentaidream", "search_empty.html"),
                hentaiDreamBase
            ).isEmpty()
        )
        // Same parser on the allhentai base: relative links still match, foreign absolute base is ignored.
        assertEquals(
            listOf("/video/202-fixture-dream-2.html"),
            HentaiStreamResolver.parseAllHentaiSearch(
                fixture("hentaidream", "search_ok.html"),
                allHentaiBase
            ).map { it.path }
        )
    }

    @Test
    fun `hentaidream article uses pl playlist path and parses playlist`() {
        assertEquals(
            "/pl/balancer.php?id=fixture&cat=1",
            HentaiStreamResolver.parsePlaylistPath(fixture("hentaidream", "article_player.html"))
        )
        assertNull(HentaiStreamResolver.parsePlaylistPath(fixture("hentaidream", "search_empty.html")))
        assertNull(
            HentaiStreamResolver.parsePlaylistPath(
                """<script>new Playerjs({file:"https://cdn.fixture.invalid/not-playlist.mp4"});</script>"""
            )
        )

        val episodes = HentaiStreamResolver.parsePlaylistEpisodes(
            fixture("hentaidream", "playlist.txt")
        )
        assertEquals(listOf("Episode 1", "Episode 2", "Серия 3"), episodes.map { it.label })
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/hentaidream/fixture-480p/1.mp4",
                "https://cdn.fixture.invalid/hentaidream/fixture-720p/2.mp4",
                "https://cdn.fixture.invalid/hentaidream/fixture-3.mp4"
            ),
            episodes.map { it.url }
        )
        assertEquals(listOf("480p", "720p", null), episodes.map { it.maxQuality })
        assertTrue(
            HentaiStreamResolver.parsePlaylistEpisodes(
                fixture("hentaidream", "article_player.html")
            ).isEmpty()
        )
    }

    @Test
    fun `hentaidream playlist stream builds headers and auto quality fallback`() {
        val episodes = HentaiStreamResolver.parsePlaylistEpisodes(
            fixture("hentaidream", "playlist.txt")
        )
        val stream = HentaiStreamResolver.buildPlaylistStream(episodes)!!
        assertEquals("https://cdn.fixture.invalid/hentaidream/fixture-480p/1.mp4", stream.url)
        assertEquals(mapOf("User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT), stream.headers)
        assertEquals("480p", stream.quality)
        assertEquals("Episode 1", stream.title)
        assertEquals(3, stream.episodes.size)

        val auto = HentaiStreamResolver.buildPlaylistStream(listOf(episodes.last()))!!
        assertEquals("Auto", auto.quality)
        assertEquals("Серия 3", auto.title)
        assertTrue(auto.episodes.isEmpty())

        val playable = HentaiStreamResolver.playableHentaiStream(auto)!!
        assertEquals(auto.url, playable.url)
        assertEquals(mapOf("Auto" to auto.url), playable.qualities)
    }

    @Test
    fun `hentaidream empty search and broken playlist degrade safely`() {
        assertTrue(
            HentaiStreamResolver.parseAllHentaiSearch(
                fixture("hentaidream", "search_empty.html"),
                hentaiDreamBase
            ).isEmpty()
        )
        assertTrue(HentaiStreamResolver.parsePlaylistEpisodes("[").isEmpty())
        assertTrue(
            HentaiStreamResolver.parsePlaylistEpisodes(
                """[{"title":"Broken","file":"/relative/x.mp4"}]"""
            ).isEmpty()
        )
        assertNull(HentaiStreamResolver.buildPlaylistStream(emptyList()))
        assertNull(
            HentaiStreamResolver.playableHentaiStream(
                HentaiStream(url = "https://page.fixture.invalid/embed/1")
            )
        )
    }

    // ============================ HENTAIZ ============================

    @Test
    fun `hentaiz search extracts article links and matches reduced translit tokens`() {
        val articles = HentaiStreamResolver.parseHentaizSearch(
            fixture("hentaiz", "search_articles.html")
        )
        assertEquals(
            listOf(
                "/123-fixture-series.html" to "fixture series",
                "/456-fikstura-seriya.html" to "fikstura seriya",
                "/789-other-fixture.html" to "other fixture"
            ),
            articles.map { it.path to it.label }
        )
        assertEquals(
            setOf("fikstura", "seria"),
            HentaiStreamResolver.reducedHentaizTokens("Фикстура Серия")
        )
        assertEquals(
            "/123-fixture-series.html",
            HentaiStreamResolver.pickHentaizArticle(
                fixture("hentaiz", "search_articles.html"),
                "Fixture Series"
            )?.path
        )
        assertEquals(
            "/456-fikstura-seriya.html",
            HentaiStreamResolver.pickHentaizArticle(
                fixture("hentaiz", "search_articles.html"),
                "Фикстура Серия"
            )?.path
        )
        assertEquals(
            "/789-other-fixture.html",
            HentaiStreamResolver.pickHentaizArticle(
                fixture("hentaiz", "search_articles.html"),
                "Other Fixture"
            )?.path
        )
        assertNull(
            HentaiStreamResolver.pickHentaizArticle(
                fixture("hentaiz", "search_articles.html"),
                "Fixture"
            )
        )
        assertNull(
            HentaiStreamResolver.pickHentaizArticle(
                fixture("hentaiz", "search_articles.html"),
                "Fixture Unknown"
            )
        )
        assertTrue(
            HentaiStreamResolver.parseHentaizSearch(
                fixture("hentaiz", "article_broken.html")
            ).isEmpty()
        )
        assertTrue(HentaiStreamResolver.parseHentaizSearch("").isEmpty())
    }

    @Test
    fun `hentaiz allData player parses translator ladder and skips invalid episodes`() {
        val track = HentaiStreamResolver.parseHentaizAllData(
            fixture("hentaiz", "article_player.html")
        )!!
        assertEquals("translator", track.key)
        assertEquals(listOf("Серия 1", "Серия 2", "Серия 4"), track.episodes.map { it.first })
        assertEquals(
            listOf(
                "360p" to "https://cdn.fixture.invalid/hentaiz/fixture-360p.mp4",
                "720p" to "https://cdn.fixture.invalid/hentaiz/fixture-720p.mp4"
            ),
            track.episodes[0].second
        )
        assertEquals(
            listOf("480p" to "https://cdn.fixture.invalid/hentaiz/fixture-480p.mp4"),
            track.episodes[1].second
        )
        assertEquals(
            listOf("Auto" to "https://cdn.fixture.invalid/hentaiz/fixture-auto.mp4"),
            track.episodes[2].second
        )
        assertEquals(
            listOf("1080p" to "https://cdn.fixture.invalid/hentaiz/sub-1080p.mp4"),
            HentaiStreamResolver.parseHentaizFile(
                "[1080p]https://cdn.fixture.invalid/hentaiz/sub-1080p.mp4"
            )
        )
        assertTrue(HentaiStreamResolver.parseHentaizFile("/relative/not-direct.mp4").isEmpty())
        assertTrue(HentaiStreamResolver.parseHentaizFile("").isEmpty())
    }

    @Test
    fun `hentaiz stream assembly picks per-episode best quality and headers`() {
        val path = "/123-fixture-series.html"
        val track = HentaiStreamResolver.parseHentaizAllData(
            fixture("hentaiz", "article_player.html")
        )
        val stream = HentaiStreamResolver.hentaizEntryToStream(path to track)!!
        assertEquals("https://cdn.fixture.invalid/hentaiz/fixture-720p.mp4", stream.url)
        assertEquals(
            linkedMapOf(
                "360p" to "https://cdn.fixture.invalid/hentaiz/fixture-360p.mp4",
                "720p" to "https://cdn.fixture.invalid/hentaiz/fixture-720p.mp4"
            ),
            stream.qualities
        )
        assertEquals("720p", stream.quality)
        assertEquals(path, stream.title)
        assertEquals(
            mapOf(
                "User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT,
                "Referer" to "https://ru.hentaiiz.org/"
            ),
            stream.headers
        )
        assertEquals(listOf("Серия 1", "Серия 2", "Серия 4"), stream.episodes.map { it.label })
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/hentaiz/fixture-720p.mp4",
                "https://cdn.fixture.invalid/hentaiz/fixture-480p.mp4",
                "https://cdn.fixture.invalid/hentaiz/fixture-auto.mp4"
            ),
            stream.episodes.map { it.url }
        )
        assertEquals(listOf("720p", "480p", null), stream.episodes.map { it.maxQuality })

        val singleTrack = HentaiStreamResolver.HentaizTrack(
            "original",
            listOf(
                "Серия 1" to listOf(
                    "480p" to "https://cdn.fixture.invalid/hentaiz/single-480p.mp4"
                )
            )
        )
        val single = HentaiStreamResolver.hentaizEntryToStream("/single.html" to singleTrack)!!
        assertEquals("480p", single.quality)
        assertEquals("/single.html", single.title)
        assertTrue(single.episodes.isEmpty())
        assertEquals(
            mapOf("480p" to "https://cdn.fixture.invalid/hentaiz/single-480p.mp4"),
            single.qualities
        )
    }

    @Test
    fun `hentaiz unsupported new player and broken allData yield null`() {
        assertNull(
            HentaiStreamResolver.parseHentaizAllData(
                fixture("hentaiz", "article_unsupported_player.html")
            )
        )
        assertNull(
            HentaiStreamResolver.parseHentaizAllData(
                fixture("hentaiz", "article_broken.html")
            )
        )
        assertNull(HentaiStreamResolver.parseHentaizAllData("<html><body>no player</body></html>"))
        assertNull(HentaiStreamResolver.parseHentaizAllData("const allData = {oops};"))
        assertNull(HentaiStreamResolver.parseHentaizAllData(""))

        assertNull(
            HentaiStreamResolver.hentaizEntryToStream(
                "/123-fixture-series.html" to null
            )
        )
        assertNull(
            HentaiStreamResolver.hentaizEntryToStream(
                "/empty.html" to HentaiStreamResolver.HentaizTrack("translator", emptyList())
            )
        )
    }

    @Test
    fun `hentaiz new player iife allData parses tracks and picks best streams`() {
        val track = HentaiStreamResolver.parseHentaizAllData(
            fixture("hentaiz", "article_new_player.html")
        )!!
        assertEquals("translator", track.key)
        assertEquals(listOf("Серия 1", "Серия 2"), track.episodes.map { it.first })
        assertEquals(
            listOf(
                "480p" to "https://cdn.fixture.invalid/hentaiz/new/fixture-01-480p.mp4",
                "720p" to "https://cdn.fixture.invalid/hentaiz/new/fixture-01-720p.mp4"
            ),
            track.episodes[0].second
        )
        assertEquals(
            listOf("1080p" to "https://cdn.fixture.invalid/hentaiz/new/fixture-02-1080p.mp4"),
            track.episodes[1].second
        )

        val path = "/10087-fixture-new-player.html"
        val stream = HentaiStreamResolver.hentaizEntryToStream(path to track)!!
        assertEquals("https://cdn.fixture.invalid/hentaiz/new/fixture-01-720p.mp4", stream.url)
        assertEquals(
            linkedMapOf(
                "480p" to "https://cdn.fixture.invalid/hentaiz/new/fixture-01-480p.mp4",
                "720p" to "https://cdn.fixture.invalid/hentaiz/new/fixture-01-720p.mp4"
            ),
            stream.qualities
        )
        assertEquals("720p", stream.quality)
        assertEquals(path, stream.title)
        assertEquals(
            mapOf(
                "User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT,
                "Referer" to "https://ru.hentaiiz.org/"
            ),
            stream.headers
        )
        assertEquals(listOf("Серия 1", "Серия 2"), stream.episodes.map { it.label })
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/hentaiz/new/fixture-01-720p.mp4",
                "https://cdn.fixture.invalid/hentaiz/new/fixture-02-1080p.mp4"
            ),
            stream.episodes.map { it.url }
        )
        assertEquals(listOf("720p", "1080p"), stream.episodes.map { it.maxQuality })
        assertEquals(stream.url, HentaiStreamResolver.playableHentaiStream(stream)!!.url)
    }

    @Test
    fun `hentaiz allData accepts script variants and quality maps`() {
        val letTrack = HentaiStreamResolver.parseHentaizAllData(
            """
            <script>
            window.pl = null;
            (function() {
              let allData = {
                "subtitles": [
                  {"title": "Суб 1", "file": "[720p]https://cdn.fixture.invalid/hentaiz/let-720p.mp4"}
                ],
                "original": [
                  {"title": "Ориг 1", "file": "https://cdn.fixture.invalid/hentaiz/let-auto.mp4"}
                ]
              };
            })();
            </script>
            """.trimIndent()
        )!!
        assertEquals("subtitles", letTrack.key)
        assertEquals(
            listOf("720p" to "https://cdn.fixture.invalid/hentaiz/let-720p.mp4"),
            letTrack.episodes.single().second
        )

        val varTrack = HentaiStreamResolver.parseHentaizAllData(
            """<script>var allData = {"player":[{"title":"P1","file":"[1080p]https://cdn.fixture.invalid/hentaiz/var-1080p.mp4"}]};</script>"""
        )!!
        assertEquals("player", varTrack.key)
        assertEquals(
            listOf("1080p" to "https://cdn.fixture.invalid/hentaiz/var-1080p.mp4"),
            varTrack.episodes.single().second
        )

        val qualityMapTrack = HentaiStreamResolver.parseHentaizAllData(
            """<script>const allData = {"original":[{"title":"Map","qualities":{"480":"https://cdn.fixture.invalid/hentaiz/map-480p.mp4","1080p":"https://cdn.fixture.invalid/hentaiz/map-1080p.mp4"}}]};</script>"""
        )!!
        assertEquals(
            mapOf(
                "480p" to "https://cdn.fixture.invalid/hentaiz/map-480p.mp4",
                "1080p" to "https://cdn.fixture.invalid/hentaiz/map-1080p.mp4"
            ),
            qualityMapTrack.episodes.single().second.toMap()
        )
        val mapStream = HentaiStreamResolver.hentaizEntryToStream(
            "/map.html" to qualityMapTrack
        )!!
        assertEquals("https://cdn.fixture.invalid/hentaiz/map-1080p.mp4", mapStream.url)
        assertEquals("1080p", mapStream.quality)

        val fileMapTrack = HentaiStreamResolver.parseHentaizAllData(
            """<script>const allData = {"player":[{"file":{"720p":"https://cdn.fixture.invalid/hentaiz/filemap-720p.mp4"}}]};</script>"""
        )!!
        assertEquals("Серия 1", fileMapTrack.episodes.single().first)
        assertEquals(
            listOf("720p" to "https://cdn.fixture.invalid/hentaiz/filemap-720p.mp4"),
            fileMapTrack.episodes.single().second
        )

        val fallback = HentaiStreamResolver.parseHentaizAllData(
            """<script>const allData = {"translator":[], "subtitles":[{"file":"invalid"}], "original":[{"title":" ","file":"https://cdn.fixture.invalid/hentaiz/fallback-auto.mp4"}]};</script>"""
        )!!
        assertEquals("original", fallback.key)
        assertEquals("Серия 1", fallback.episodes.single().first)
        assertEquals(
            listOf("Auto" to "https://cdn.fixture.invalid/hentaiz/fallback-auto.mp4"),
            fallback.episodes.single().second
        )
    }

    @Test
    fun `hentaiz allData extraction handles nested braces and braces in strings`() {
        val track = HentaiStreamResolver.parseHentaizAllData(
            """<script>const allData = {"original":[{"title":"Серия }; 1","file":"[720p]https://cdn.fixture.invalid/hentaiz/brace-720p.mp4","meta":{"x":"};"}},{"title":"Серия 2","file":"[480p]https://cdn.fixture.invalid/hentaiz/brace-480p.mp4"}]};</script>"""
        )!!
        assertEquals(listOf("Серия }; 1", "Серия 2"), track.episodes.map { it.first })
        assertEquals(
            listOf("720p" to "https://cdn.fixture.invalid/hentaiz/brace-720p.mp4"),
            track.episodes[0].second
        )

        val recovered = HentaiStreamResolver.parseHentaizAllData(
            """<script>const allData = {oops}; const allData = {"original":[{"title":"Серия 1","file":"[720p]https://cdn.fixture.invalid/hentaiz/recovered-720p.mp4"}]};</script>"""
        )!!
        assertEquals(
            listOf("720p" to "https://cdn.fixture.invalid/hentaiz/recovered-720p.mp4"),
            recovered.episodes.single().second
        )

        assertNull(
            HentaiStreamResolver.parseHentaizAllData(
                """<script>const allData = {"original":[{"title":"Серия 1","file":"[720p]https://cdn.fixture.invalid/hentaiz/truncated.mp4""""
            )
        )
    }

    @Test
    fun `hentaiz search candidates keep relevance order and skip single token queries`() {
        val body = """
            <a href="/456-fikstura-seriya.html">First</a>
            <a href="/457-fikstura-seriya-vtoraya.html">Second</a>
            <a href="/458-drugaya-fikstura.html">Other</a>
        """.trimIndent()
        assertEquals(
            listOf("/456-fikstura-seriya.html", "/457-fikstura-seriya-vtoraya.html"),
            HentaiStreamResolver.hentaizArticleCandidates(body, "Фикстура Серия")
                .map { it.path }
        )
        assertEquals(
            "/456-fikstura-seriya.html",
            HentaiStreamResolver.pickHentaizArticle(body, "Фикстура Серия")?.path
        )
        assertTrue(HentaiStreamResolver.hentaizArticleCandidates(body, "Фикстура").isEmpty())
    }

    // ============================ HANIME1 ============================

    @Test
    fun `hanime1 search parses cards and unescapes titles`() {
        val items = HentaiStreamResolver.parseH1Search(fixture("hanime1", "search_ok.html"))
        assertEquals(
            listOf(
                HentaiStreamResolver.H1Item("101", "Fixture Title 1 & More"),
                HentaiStreamResolver.H1Item("102", "Fixture \"Quoted\" 'Title'"),
                HentaiStreamResolver.H1Item("103", "Short"),
                HentaiStreamResolver.H1Item("106", "Fixture Title 2")
            ),
            items
        )
        assertTrue(
            HentaiStreamResolver.parseH1Search(fixture("hanime1", "watch_empty.html")).isEmpty()
        )
        assertTrue(HentaiStreamResolver.parseH1Search("").isEmpty())
        assertTrue(
            HentaiStreamResolver.parseH1Search(
                """<div class="video-item-container" title="No id"></div>"""
            ).isEmpty()
        )
    }

    @Test
    fun `hanime1 watch page builds quality ladder and picks preferred rendition`() {
        val stream = HentaiStreamResolver.parseH1Stream(fixture("hanime1", "watch_sources.html"))!!
        assertEquals(listOf("480p", "720p", "1080p", "240p"), stream.qualities.keys.toList())
        assertEquals(
            "https://vdownload.fixture.invalid/h1/fixture-480p.mp4?token=fixture",
            stream.qualities["480p"]
        )
        assertEquals(
            "https://vdownload.fixture.invalid/h1/fixture-720p-first.mp4?token=fixture",
            stream.qualities["720p"]
        )
        assertEquals(
            "https://vdownload.fixture.invalid/h1/fixture-1080p.mp4?token=fixture",
            stream.qualities["1080p"]
        )
        assertEquals(
            "https://vdownload.fixture.invalid/h1/fixture-240p.mp4",
            stream.qualities["240p"]
        )
        assertEquals("1080p", stream.quality)
        assertEquals(stream.qualities["1080p"], stream.url)
        assertEquals(mapOf("User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT), stream.headers)
        assertEquals("", stream.title)
        assertTrue(stream.episodes.isEmpty())

        val fallback = HentaiStreamResolver.parseH1Stream(
            """<source src="https://cdn.fixture.invalid/h1/360.mp4" type="video/mp4" size="360">""" +
                """<source src="https://cdn.fixture.invalid/h1/540.mp4" type="video/mp4" size="540">"""
        )!!
        assertEquals("540p", fallback.quality)
        assertEquals("https://cdn.fixture.invalid/h1/540.mp4", fallback.url)
        assertEquals(listOf("360p", "540p"), fallback.qualities.keys.toList())
    }

    @Test
    fun `hanime1 series split recognizes suffixes and plans siblings`() {
        assertEquals("fixture series" to 7, HentaiStreamResolver.h1SeriesSplit("fixture series 7"))
        assertEquals("fixture series" to 7, HentaiStreamResolver.h1SeriesSplit("fixture series7"))
        assertEquals(
            "fixture series" to 7,
            HentaiStreamResolver.h1SeriesSplit("fixture series 第7話")
        )
        assertEquals("fixture series" to 12, HentaiStreamResolver.h1SeriesSplit("fixture series 12"))
        assertNull(HentaiStreamResolver.h1SeriesSplit("fixture 2024"))
        assertNull(HentaiStreamResolver.h1SeriesSplit("fixture series"))
        assertNull(HentaiStreamResolver.h1SeriesSplit("fixture series 1234"))

        val items = HentaiStreamResolver.parseH1Search(fixture("hanime1", "search_series.html"))
        assertEquals(16, items.size)
        val matched = items.first { it.id == "207" }
        val plan = HentaiStreamResolver.planH1Series(items, matched)!!
        assertEquals("fixture series", plan.base)
        assertEquals(5, plan.currentNum)
        assertEquals(
            listOf(
                1 to "201",
                2 to "202",
                3 to "204",
                4 to "205",
                6 to "208",
                7 to "209",
                8 to "210",
                9 to "211",
                10 to "212"
            ),
            plan.siblings
        )

        val unsuffixed = HentaiStreamResolver.planH1Series(
            items,
            items.first { it.id == "215" }
        )!!
        assertEquals("fixture series", unsuffixed.base)
        assertEquals(1, unsuffixed.currentNum)
        assertEquals(
            listOf(
                1 to "201",
                2 to "202",
                3 to "204",
                4 to "205",
                5 to "207",
                6 to "208",
                7 to "209",
                8 to "210",
                9 to "211"
            ),
            unsuffixed.siblings
        )
        assertNull(
            HentaiStreamResolver.planH1Series(
                items,
                HentaiStreamResolver.H1Item("999", "X")
            )
        )
    }

    @Test
    fun `hanime1 watch without mp4 sources degrades to null`() {
        assertNull(HentaiStreamResolver.parseH1Stream(fixture("hanime1", "watch_empty.html")))
        assertNull(HentaiStreamResolver.parseH1Stream(""))
        assertNull(
            HentaiStreamResolver.parseH1Stream(
                """<source src="https://cdn.fixture.invalid/h1/master.m3u8" type="application/x-mpegURL" size="720">"""
            )
        )
        assertNull(
            HentaiStreamResolver.parseH1Stream(
                """<source src="/relative/fixture.mp4" type="video/mp4" size="720">"""
            )
        )
        assertNull(
            HentaiStreamResolver.parseH1Stream(
                """<source src="https://cdn.fixture.invalid/h1/zero.mp4" type="video/mp4" size="0">"""
            )
        )
    }

    // ============================ OPPAI ============================

    @Test
    fun `oppai catalog parses entries and picks best title`() {
        val entries = HentaiStreamResolver.parseOppaiCatalog(
            fixture("oppai", "catalog_page.html"),
            oppaiBase
        )
        assertEquals(
            listOf(
                HentaiStreamResolver.OppaiEntry("fixture-title-1", "Fixture Title 1"),
                HentaiStreamResolver.OppaiEntry("fixture-title-2", "Fixture & More"),
                HentaiStreamResolver.OppaiEntry("fixture-title-3", "Fixture Third")
            ),
            entries
        )
        val candidates = entries.map {
            HentaiStreamResolver.CandidateView(
                it.slug,
                "${it.name} ${HentaiStreamResolver.slugWords("/${it.slug}")}"
            )
        }
        assertEquals(
            "fixture-title-1",
            HentaiStreamResolver.pickBest(candidates, "Fixture Title")
        )
        assertEquals(
            "fixture-title-2",
            HentaiStreamResolver.pickBest(candidates, "Fixture Title 2")
        )
        assertEquals(
            "fixture-title-3",
            HentaiStreamResolver.pickBest(candidates, "Fixture Third")
        )
        assertNull(HentaiStreamResolver.pickBest(candidates, "Fixture Unknown"))
        assertTrue(HentaiStreamResolver.parseOppaiCatalog("<html></html>", oppaiBase).isEmpty())
        assertTrue(HentaiStreamResolver.parseOppaiCatalog("", oppaiBase).isEmpty())
    }

    @Test
    fun `oppai watch page extracts progressive mp4 and exposes only 720p`() {
        val body = fixture("oppai", "watch_page.html")
        assertTrue(body.contains("r-1080"))
        assertTrue(body.contains("r-4k"))
        val src = HentaiStreamResolver.parseOppaiSource(body)!!
        assertEquals(
            "https://cdn.fixture.invalid/oppai/Fixture%20Title%201/E01.mp4?token=fixture",
            src
        )
        val stream = HentaiStreamResolver.buildOppaiStream("fixture-title-1", src)
        assertEquals(src, stream.url)
        assertEquals(linkedMapOf("720p" to src), stream.qualities)
        assertFalse(stream.qualities.containsKey("1080p"))
        assertFalse(stream.qualities.containsKey("4k"))
        assertEquals("720p", stream.quality)
        assertEquals("fixture title 1", stream.title)
        assertEquals(
            mapOf(
                "User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT,
                "Referer" to "https://oppai.stream/"
            ),
            stream.headers
        )
        assertEquals(stream, HentaiStreamResolver.playableHentaiStream(stream))
    }

    @Test
    fun `oppai js fallback extracts raw mp4 url`() {
        val src = HentaiStreamResolver.parseOppaiSource(
            fixture("oppai", "watch_js_fallback.html")
        )
        assertEquals(
            "https://cdn.fixture.invalid/oppai/fixture-js/Fixture%20Clip.mp4?token=fixture",
            src
        )
        val stream = HentaiStreamResolver.buildOppaiStream("fixture-js", src!!)
        assertEquals("fixture js", stream.title)
        assertEquals("720p", stream.quality)
        assertEquals(src, stream.url)
    }

    @Test
    fun `oppai watch page without progressive source returns null`() {
        assertNull(
            HentaiStreamResolver.parseOppaiSource(
                fixture("oppai", "watch_no_source.html")
            )
        )
        assertNull(HentaiStreamResolver.parseOppaiSource(""))
        assertNull(
            HentaiStreamResolver.parseOppaiSource(
                """<script>vsource["r-1080"] = "https://cdn.fixture.invalid/oppai/fixture/E01_dash.mpd";</script>"""
            )
        )
    }

    // ============================ BESTHENTAI ============================

    @Test
    fun `besthentai search parses hits joins titles and normalizes quality`() {
        val hits = HentaiStreamResolver.parseBestHentaiSearch(
            fixture("besthentai", "search_ok.json")
        )
        assertEquals(6, hits.size)
        assertEquals(
            listOf(
                "Fixture Title 1 Fixture Series",
                "Fixture Title 1",
                "Fixture Title 2",
                "Fixture Missing Quality",
                "Fixture Series Only",
                "Fixture Empty Series Object"
            ),
            hits.map { it.title }
        )
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/besthentai/fixture-720p/index.m3u8?token=fixture",
                "https://cdn.fixture.invalid/besthentai/fixture-1080p/index.m3u8",
                "https://cdn.fixture.invalid/besthentai/fixture-auto/index.m3u8",
                "https://cdn.fixture.invalid/besthentai/fixture-480p/index.m3u8",
                "https://cdn.fixture.invalid/besthentai/fixture-series/index.m3u8",
                "https://cdn.fixture.invalid/besthentai/fixture-empty-series/index.m3u8"
            ),
            hits.map { it.url }
        )
        assertEquals(
            listOf("720p", "1080p", "Auto", "Auto", "480p", "360p"),
            hits.map { it.quality }
        )
    }

    @Test
    fun `besthentai stream assembly carries hls quality and headers`() {
        val hits = HentaiStreamResolver.parseBestHentaiSearch(
            fixture("besthentai", "search_ok.json")
        )
        val hit = hits[1]
        val stream = HentaiStreamResolver.buildBestHentaiStream(hit)
        assertEquals("https://cdn.fixture.invalid/besthentai/fixture-1080p/index.m3u8", stream.url)
        assertEquals(
            linkedMapOf("1080p" to "https://cdn.fixture.invalid/besthentai/fixture-1080p/index.m3u8"),
            stream.qualities
        )
        assertEquals("1080p", stream.quality)
        assertEquals("Fixture Title 1", stream.title)
        assertEquals(
            mapOf(
                "User-Agent" to HentaiStreamResolver.HENTAI_USER_AGENT,
                "Referer" to "https://hanime.tv/"
            ),
            stream.headers
        )
        assertTrue(stream.episodes.isEmpty())

        val auto = HentaiStreamResolver.buildBestHentaiStream(hits[2])
        assertEquals("Auto", auto.quality)
        assertEquals(mapOf("Auto" to hits[2].url), auto.qualities)
        assertEquals(auto, HentaiStreamResolver.playableHentaiStream(auto))
    }

    @Test
    fun `besthentai empty broken and changed responses yield no hits`() {
        assertTrue(
            HentaiStreamResolver.parseBestHentaiSearch(
                fixture("besthentai", "search_empty.json")
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseBestHentaiSearch(
                fixture("besthentai", "search_broken.json")
            ).isEmpty()
        )
        assertTrue(
            HentaiStreamResolver.parseBestHentaiSearch(
                fixture("besthentai", "search_changed_format.json")
            ).isEmpty()
        )
        assertTrue(HentaiStreamResolver.parseBestHentaiSearch("{}").isEmpty())
        assertTrue(HentaiStreamResolver.parseBestHentaiSearch("""{"hits":null}""").isEmpty())
        assertTrue(HentaiStreamResolver.parseBestHentaiSearch("").isEmpty())
        assertNull(HentaiStreamResolver.pickBestHentaiHit(emptyList(), "Fixture Title"))
    }

    @Test
    fun `besthentai hit picking prefers exact title and falls back to top hit`() {
        val hits = HentaiStreamResolver.parseBestHentaiSearch(
            fixture("besthentai", "search_ok.json")
        )
        assertEquals(
            "https://cdn.fixture.invalid/besthentai/fixture-1080p/index.m3u8",
            HentaiStreamResolver.pickBestHentaiHit(hits, "Fixture Title 1")?.url
        )
        assertEquals(
            "https://cdn.fixture.invalid/besthentai/fixture-auto/index.m3u8",
            HentaiStreamResolver.pickBestHentaiHit(hits, "Fixture Title 2")?.url
        )
        assertEquals(
            "https://cdn.fixture.invalid/besthentai/fixture-series/index.m3u8",
            HentaiStreamResolver.pickBestHentaiHit(hits, "Fixture Series Only")?.url
        )
        // No title match: fall back to the first search hit.
        assertEquals(
            "https://cdn.fixture.invalid/besthentai/fixture-720p/index.m3u8?token=fixture",
            HentaiStreamResolver.pickBestHentaiHit(hits, "Fixture Unknown")?.url
        )
    }
}
