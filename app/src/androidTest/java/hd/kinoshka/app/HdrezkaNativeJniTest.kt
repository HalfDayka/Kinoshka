package hd.kinoshka.app

import androidx.test.runner.AndroidJUnit4
import hd.kinoshka.app.data.model.MovieContentKind
import hd.kinoshka.app.data.source.KinoSourceNative
import hd.kinoshka.app.data.source.HdrezkaApi
import hd.kinoshka.app.data.source.HdrezkaNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * JNI parity для HDRezka: Rust-парсер и Kotlin-фолбэк обязаны возвращать
 * одинаковые модели на одних и тех же фикстурах.
 */
@RunWith(AndroidJUnit4::class)
class HdrezkaNativeJniTest {

    private val searchHtml = """
        <div class="b-content__inline_item" data-id="646" data-url="https://rezka.ag/series/thriller/646-vo-vse-tyazhkie-2008-latest.html">
        <div class="b-content__inline_item-cover"><a href="x"><img alt="Во все тяжкие" /></a></div>
        <div class="b-content__inline_item-link"><a href="x">Во все тяжкие</a><div>2008, США, Триллер</div></div></div>
        <div class="b-content__inline_item" data-id="32282" data-url="/films/drama/32282-el-camino-2019-latest.html">
        <div class="b-content__inline_item-link"><a href="x">El Camino: Во все тяжкие</a><div>2019, США, Драма</div></div></div>
    """.trimIndent()

    private val titleHtml = """
        <div data-post_id="646">
        <ul id="translators-list">
        <li><a data-translator_id="56" href="x">Дубляж</a></li>
        <li><a data-translator_id="1" href="y">лостфильм (LostFilm)</a></li>
        </ul>
        </div>
        <script>sof.tv.initCDNSeriesEvents(646, 565, 1, 1, false, 'rezka.ag', false, true, {});</script>
        <ul id="simple-seasons-tabs">
        <a data-tab_id="2" href="s2">Сезон 2</a>
        <a data-tab_id="1" href="s1">Сезон 1</a>
        </ul>
        <ul id="simple-episodes-list-1">
        <a data-episode_id="2" href="e2">Серия 2</a>
        <a data-episode_id="1" href="e1">Серия 1</a>
        </ul>
    """.trimIndent()

    private val ladderRaw =
        "[360p]https://s1/x/360.mp4:hls:manifest.m3u8 or https://s1/x/360b.mp4," +
            "[720p]https://s1/x/720.mp4:hls:manifest.m3u8," +
            "[1080p]https://s1/x/1080.mp4:hls:manifest.m3u8"

    private val anubisHtml = """
        <html><script id="anubis_base_prefix" type="application/json"></script>
        <script id="anubis_challenge" type="application/json">
        {"rules":{"algorithm":"fast","difficulty":2},"challenge":{"id":"01a0a5ec-74b2","randomData":"a7d06021fe48","difficulty":2,"spent":false}}
        </script></html>
    """.trimIndent()

    @Before
    fun installNativeCore() {
        KinoSourceNative.install()
    }

    private fun requireNative() {
        assumeTrue(
            "libkino_core.so / JNI HDRezka provider недоступен",
            HdrezkaNative.provider != null,
        )
    }

    private fun <T> kotlinOnly(block: () -> T): T {
        val saved = HdrezkaNative.provider
        HdrezkaNative.provider = null
        return try {
            block()
        } finally {
            HdrezkaNative.provider = saved
        }
    }

    @Test
    fun searchHitsMatchKotlinFallback() {
        requireNative()
        val native = HdrezkaApi.parseSearchHits("https://rezka.ag", searchHtml)
        val kotlin = kotlinOnly { HdrezkaApi.parseSearchHits("https://rezka.ag", searchHtml) }
        assertEquals(kotlin, native)
        assertEquals(2, native.size)
        assertEquals(MovieContentKind.SERIES, native[0].kind)
        assertEquals("https://rezka.ag/films/drama/32282-el-camino-2019-latest.html", native[1].url)
    }

    @Test
    fun titlePageMatchesKotlinFallback() {
        requireNative()
        val native = HdrezkaNative.titlePage("https://rezka.ag/series/x.html", titleHtml)
        assertNotNull(native)
        val expected = kotlinOnly {
            val seasons = HdrezkaApi.parseSeasons(titleHtml)
            HdrezkaApi.TitlePage(
                url = "https://rezka.ag/series/x.html",
                postId = HdrezkaApi.parsePostId(titleHtml)!!,
                translators = HdrezkaApi.parseTranslators(titleHtml),
                defaultTranslatorId = HdrezkaApi.parseDefaultTranslator(titleHtml),
                seasons = seasons,
                episodes = seasons.associateWith { HdrezkaApi.parseEpisodes(titleHtml, it) }
                    .filterValues { it.isNotEmpty() }
            )
        }
        assertEquals(expected, native)
        assertEquals(listOf(1, 2), native!!.seasons)
        assertEquals(2, native.episodes.getValue(1).size)
    }

    @Test
    fun ladderAndAnubisMatchKotlinFallback() {
        requireNative()
        assertEquals(
            kotlinOnly { HdrezkaApi.ladderFromUrl(ladderRaw) },
            HdrezkaApi.ladderFromUrl(ladderRaw)
        )
        assertEquals(
            kotlinOnly { HdrezkaApi.parseAnubisChallenge(anubisHtml) },
            HdrezkaApi.parseAnubisChallenge(anubisHtml)
        )
        assertTrue(HdrezkaApi.isAnubisChallenge(anubisHtml))
        assertFalse(HdrezkaApi.isAnubisChallenge("<html>ok</html>"))

        val nativeSolved = HdrezkaApi.solveAnubisNonce("a7d06021fe4835a3cbe62ab7c81d2e1", 2)!!
        val kotlinSolved = kotlinOnly {
            HdrezkaApi.solveAnubisNonce("a7d06021fe4835a3cbe62ab7c81d2e1", 2)!!
        }
        assertEquals(kotlinSolved, nativeSolved)
        assertEquals(64, nativeSolved.second.length)

        val args = listOf(
            "https://rezka.ag", "", "99", "deadbeef", 412L,
            "https://rezka.ag/films/x.html", 7L
        )
        val nativeUrl = HdrezkaApi.anubisPassUrl(
            args[0] as String, args[1] as String, args[2] as String, args[3] as String,
            args[4] as Long, args[5] as String, args[6] as Long
        )
        val kotlinUrl = kotlinOnly {
            HdrezkaApi.anubisPassUrl(
                args[0] as String, args[1] as String, args[2] as String, args[3] as String,
                args[4] as Long, args[5] as String, args[6] as Long
            )
        }
        assertEquals(kotlinUrl, nativeUrl)
    }
}
