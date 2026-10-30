package hd.kinoshka.app.data.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сезонная/видовая развязка названий: спешлы и сиквелы не должны играть базовый сезон. */
class TitleMatchingSeasonTest {

    private fun conflict(a: String, b: String): Boolean {
        val na = TitleMatching.normalizeTitle(a)
        val nb = TitleMatching.normalizeTitle(b)
        val ia = TitleMatching.parseSeasonKind(na)
        val ib = TitleMatching.parseSeasonKind(nb)
        return TitleMatching.seasonKindConflict(ia.season, ia.kind, ib.season, ib.kind)
    }

    @Test
    fun `cyberpunk season two does not match first season`() {
        assertTrue(conflict("Cyberpunk: Edgerunners 2", "Cyberpunk: Edgerunners"))
        assertFalse(conflict("Cyberpunk: Edgerunners 2", "Cyberpunk: Edgerunners 2"))
    }

    @Test
    fun `specials do not match base tv season`() {
        assertTrue(conflict("Nukitashi the Animation Specials", "Nukitashi the Animation"))
        assertFalse(conflict("Nukitashi the Animation", "Nukitashi the Animation"))
    }

    @Test
    fun `anistar style picker rejects the first season for a sequel query`() {
        val items = listOf(
            TitleMatching.CandidateView("s1", "Киберпанк: Бегущие по краю"),
            TitleMatching.CandidateView("s2", "Киберпанк: Бегущие по краю 2")
        )
        assertTrue(
            TitleMatching.pickBest(items, "Киберпанк: Бегущие по краю 2") == "s2"
        )
    }
}
