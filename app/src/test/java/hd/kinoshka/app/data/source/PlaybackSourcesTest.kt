package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.AnimeSourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSourcesTest {

    @Test
    fun `all ids are unique uppercase`() {
        val ids = PlaybackSources.ALL.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertTrue(ids.all { it == it.uppercase() })
    }

    @Test
    fun `picker lists only reference known sources`() {
        val known = PlaybackSources.ALL.map { it.id }.toSet()
        assertTrue(known.containsAll(PlaybackSources.ANIME_IDS))
        assertTrue(known.containsAll(PlaybackSources.MOVIE_IDS))
        assertTrue(known.containsAll(PlaybackSources.ADULT_IDS))
    }

    @Test
    fun `movie picker covers kodik and the no-vpn direct providers`() {
        // Dead/VPN-only providers stay in the registry (and in Settings), but the picker no
        // longer auto-loads them: it only races the sources that work without a VPN.
        assertEquals(
            listOf(
                PlaybackSources.KODIK,
                PlaybackSources.RUTUBE,
                PlaybackSources.COLLAPS,
                PlaybackSources.ALLOHA,
                PlaybackSources.VIDEOHUB,
                PlaybackSources.FILMIX
            ),
            PlaybackSources.MOVIE_IDS
        )
    }

    @Test
    fun `ddbb source names map to registry ids`() {
        assertEquals(PlaybackSources.TURBO, PlaybackSources.ddbbSourceNameToId("Turbo"))
        assertEquals(PlaybackSources.TURBO, PlaybackSources.ddbbSourceNameToId("turbo"))
        assertEquals(PlaybackSources.VIDEOCDN, PlaybackSources.ddbbSourceNameToId("VideoCDN"))
        assertEquals(PlaybackSources.COLLAPS, PlaybackSources.ddbbSourceNameToId("Collaps"))
        assertEquals(PlaybackSources.VOIDBOOST, PlaybackSources.ddbbSourceNameToId("Voidboost"))
        assertEquals(PlaybackSources.ALLOHA, PlaybackSources.ddbbSourceNameToId("Alloha"))
        assertEquals(PlaybackSources.VIDEOHUB, PlaybackSources.ddbbSourceNameToId("VideoHub"))
        assertEquals(PlaybackSources.FILMIX, PlaybackSources.ddbbSourceNameToId("Filmix"))
        assertEquals(PlaybackSources.FILMIX, PlaybackSources.ddbbSourceNameToId("filmix"))
        assertEquals(null, PlaybackSources.ddbbSourceNameToId("unknown-host"))
    }

    @Test
    fun `anime picker covers anixart`() {
        assertTrue(PlaybackSources.ANIME_IDS.contains(PlaybackSources.ANIXART))
        assertNotNull(PlaybackSources.info(PlaybackSources.ANIXART))
        assertEquals("Anixart", PlaybackSources.displayName("anixart"))
    }

    @Test
    fun `display names fall back to raw id`() {
        assertEquals("Kodik", PlaybackSources.displayName("kodik"))
        assertEquals("Turbo", PlaybackSources.displayName("TURBO"))
        assertNotNull(PlaybackSources.info(PlaybackSources.SHIKIMORI))
    }

    @Test
    fun `movie sources map to their own player source type`() {
        assertEquals(AnimeSourceType.KODIK, PlaybackSources.animeSourceTypeFor("KODIK"))
        assertEquals(AnimeSourceType.TURBO, PlaybackSources.animeSourceTypeFor("turbo"))
        assertEquals(AnimeSourceType.HDREZKA, PlaybackSources.animeSourceTypeFor("HDREZKA"))
        assertEquals(AnimeSourceType.VIDEOCDN, PlaybackSources.animeSourceTypeFor("videocdn"))
        assertEquals(AnimeSourceType.COLLAPS, PlaybackSources.animeSourceTypeFor("Collaps"))
        assertEquals(AnimeSourceType.VOIDBOOST, PlaybackSources.animeSourceTypeFor("voidboost"))
        assertEquals(AnimeSourceType.FILMIX, PlaybackSources.animeSourceTypeFor("filmix"))
        assertEquals(AnimeSourceType.FILMIX, PlaybackSources.animeSourceTypeFor("FILMIX"))
        // Web-only embeds and unknown ids keep the generic DDBB chip.
        assertEquals(AnimeSourceType.ALLOHA, PlaybackSources.animeSourceTypeFor("ALLOHA"))
        assertEquals(AnimeSourceType.DDBB, PlaybackSources.animeSourceTypeFor("nope"))
    }

    @Test
    fun `dub ids resolve to their provider source type`() {
        assertEquals(AnimeSourceType.TURBO, PlaybackSources.animeSourceTypeForDubId("turbo|dubljaz"))
        assertEquals(AnimeSourceType.HDREZKA, PlaybackSources.animeSourceTypeForDubId("hdrezka"))
        assertEquals(AnimeSourceType.COLLAPS, PlaybackSources.animeSourceTypeForDubId("collaps"))
        assertEquals(AnimeSourceType.COLLAPS, PlaybackSources.animeSourceTypeForDubId("collaps:3"))
        assertEquals(AnimeSourceType.VIDEOCDN, PlaybackSources.animeSourceTypeForDubId("videocdn|12"))
        assertEquals(AnimeSourceType.ALLOHA, PlaybackSources.animeSourceTypeForDubId("alloha|80"))
        assertEquals(AnimeSourceType.VOIDBOOST, PlaybackSources.animeSourceTypeForDubId("voidboost|anisat"))
        assertEquals(AnimeSourceType.FILMIX, PlaybackSources.animeSourceTypeForDubId("filmix|Дубляж"))
        assertEquals(AnimeSourceType.DDBB, PlaybackSources.animeSourceTypeForDubId("tt0133093"))
        assertEquals(AnimeSourceType.DDBB, PlaybackSources.animeSourceTypeForDubId(""))
    }

    @Test
    fun `sources count label pluralizes`() {
        assertEquals("1 источник", PlaybackSources.sourcesCountLabel(1))
        assertEquals("2 источника", PlaybackSources.sourcesCountLabel(2))
        assertEquals("4 источника", PlaybackSources.sourcesCountLabel(4))
        assertEquals("5 источников", PlaybackSources.sourcesCountLabel(5))
        assertEquals("8 источников", PlaybackSources.sourcesCountLabel(8))
        assertEquals("11 источников", PlaybackSources.sourcesCountLabel(11))
        assertEquals("21 источник", PlaybackSources.sourcesCountLabel(21))
    }
}
