package hd.kinoshka.app.data.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Контракт JSON/строк между Rust C ABI и [WebmasterNative]: декодирование,
 * порядок и обработка «нативного ответа нет» без реальной `.so` (JVM unit test).
 */
class WebmasterNativeTest {

    private var saved: WebmasterNative.Provider? = null

    @Before
    fun saveProvider() {
        saved = WebmasterNative.provider
    }

    @After
    fun restoreProvider() {
        WebmasterNative.provider = saved
    }

    private fun install(provider: WebmasterNative.Provider) {
        WebmasterNative.provider = provider
    }

    private fun provider(
        collaps: String? = null,
        edl: String? = null,
        embed: String? = null,
        decodedFile: String? = null,
        chunks: String? = null,
    ) = object : WebmasterNative.Provider {
        override fun collapsParseMakePlayerJson(html: String): String? = collaps
        override fun collapsEdl(videoUrl: String, audioUrl: String?): String? = edl
        override fun voidboostParseEmbedJson(html: String): String? = embed
        override fun voidboostDecodeFile(raw: String): String? = decodedFile
        override fun voidboostParseQualityChunksJson(decoded: String): String? = chunks
    }

    @Test
    fun `collaps json decodes series audio order and titles`() {
        install(
            provider(
                collaps = """
                    {"seasons":[{"number":1,"episodes":[
                      {"number":2,"hls":"https://c/e2.m3u8","title":"Второй",
                       "audioNames":["Первый","Второй"],"audioOrder":[3,1],"mp4":null}
                    ]}],
                    "movieHls":null,"movieAudio":[],"movieMp4":null,
                    "playerUrl":null,"mp4":null}
                """.trimIndent()
            )
        )

        val parse = WebmasterNative.parseCollapsMakePlayer("<html/>")
        val episode = parse!!.seasons[0].episodes[0]
        assertEquals(1, parse.seasons[0].number)
        assertEquals(2, episode.number)
        assertEquals("https://c/e2.m3u8", episode.hls)
        assertEquals("Второй", episode.title)
        assertEquals(listOf("Первый", "Второй"), episode.audioNames)
        assertEquals(listOf(3, 1), episode.audioOrder)
        assertNull(episode.mp4)
        assertNull(parse.movieHls)
    }

    @Test
    fun `collaps broken json yields null so caller can fall back`() {
        install(provider(collaps = "{not json"))
        assertNull(WebmasterNative.parseCollapsMakePlayer("<html/>"))

        install(
            object : WebmasterNative.Provider {
                override fun collapsParseMakePlayerJson(html: String): String? =
                    error("boom")
                override fun collapsEdl(videoUrl: String, audioUrl: String?): String? = null
                override fun voidboostParseEmbedJson(html: String): String? = null
                override fun voidboostDecodeFile(raw: String): String? = null
                override fun voidboostParseQualityChunksJson(decoded: String): String? = null
            }
        )
        assertNull(WebmasterNative.parseCollapsMakePlayer("<html/>"))
    }

    @Test
    fun `collaps edl returns native string and empty native answer stays empty`() {
        install(provider(edl = "edl://native"))
        assertEquals("edl://native", WebmasterNative.collapsEdl("https://v", null))

        install(provider(edl = ""))
        assertEquals("", WebmasterNative.collapsEdl("https://v", "https://a"))
    }

    @Test
    fun `voidboost embed json decodes voices seasons and episodes`() {
        install(
            provider(
                embed = """
                    {"voices":[{"token":"abc","name":"Дубляж"}],
                     "seasons":[1,2],"episodes":[{"number":1,"title":"Серия 1"},{"number":2,"title":null}]}
                """.trimIndent()
            )
        )

        val embed = WebmasterNative.parseVoidboostEmbed("<html/>")!!
        assertEquals(1, embed.voices.size)
        assertEquals("abc", embed.voices[0].token)
        assertEquals("Дубляж", embed.voices[0].name)
        assertEquals(listOf(1, 2), embed.seasons)
        assertEquals(listOf(1, 2), embed.episodes.map { it.number })
        assertNull(embed.episodes[1].title)
    }

    @Test
    fun `voidboost decode treats empty native result as valid`() {
        install(provider(decodedFile = ""))
        assertEquals("", WebmasterNative.decodeVoidboostFile("garbage"))

        install(provider(decodedFile = "decoded"))
        assertEquals("decoded", WebmasterNative.decodeVoidboostFile("raw"))
    }

    @Test
    fun `voidboost chunks preserve native order and empty object is valid`() {
        install(
            provider(chunks = """{"1080p":"https://a/1.mp4","720p":"https://a/2.mp4"}""")
        )
        val ladder = WebmasterNative.parseVoidboostQualityChunks("ignored")!!
        assertEquals(listOf("1080p", "720p"), ladder.keys.toList())
        assertEquals("https://a/2.mp4", ladder["720p"])

        install(provider(chunks = "{}"))
        val empty = WebmasterNative.parseVoidboostQualityChunks("ignored")
        assertTrue(empty != null && empty.isEmpty())
    }
}
