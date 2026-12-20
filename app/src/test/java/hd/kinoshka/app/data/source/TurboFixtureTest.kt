package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.model.DdbbEpisodeTrack
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * Offline regression tests for the Turbo embed/config parsers in [DdbbStreamResolver],
 * the native bridge entry points and the binary codec, driven by synthetic fixtures in
 * `test-fixtures/sources/turbo/`.
 */
class TurboFixtureTest {

    private var savedWindowProvider: ((String) -> String?)? = null
    private var savedEntriesProvider: ((String) -> List<DdbbTurboNative.Entry>?)? = null
    private var savedQualitiesProvider: ((String) -> List<Pair<String, String>>?)? = null
    private var savedGenericProvider: GenericEmbedNative.Provider? = null
    private var savedSourceParseProvider: SourceParseNative.Provider? = null

    private val expectedHeaders = mapOf(
        "Referer" to "https://embed.fixture.invalid/",
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
    )

    @Before
    fun isolateKotlinParsers() {
        savedWindowProvider = DdbbTurboNative.windowProvider
        savedEntriesProvider = DdbbTurboNative.entriesProvider
        savedQualitiesProvider = DdbbTurboNative.qualitiesProvider
        savedGenericProvider = GenericEmbedNative.provider
        savedSourceParseProvider = SourceParseNative.provider
        DdbbTurboNative.windowProvider = null
        DdbbTurboNative.entriesProvider = null
        DdbbTurboNative.qualitiesProvider = null
        GenericEmbedNative.provider = null
        SourceParseNative.provider = null
    }

    @After
    fun restoreNativeProviders() {
        DdbbTurboNative.windowProvider = savedWindowProvider
        DdbbTurboNative.entriesProvider = savedEntriesProvider
        DdbbTurboNative.qualitiesProvider = savedQualitiesProvider
        GenericEmbedNative.provider = savedGenericProvider
        SourceParseNative.provider = savedSourceParseProvider
    }

    private fun fixture(name: String): String =
        SourceFixtureLoader.text("sources/turbo/$name")

    private fun <T> withFailingNativeProviders(block: () -> T): T {
        val savedWindow = DdbbTurboNative.windowProvider
        val savedEntries = DdbbTurboNative.entriesProvider
        val savedQualities = DdbbTurboNative.qualitiesProvider
        DdbbTurboNative.windowProvider = { null }
        DdbbTurboNative.entriesProvider = { emptyList() }
        DdbbTurboNative.qualitiesProvider = { emptyList() }
        return try {
            block()
        } finally {
            DdbbTurboNative.windowProvider = savedWindow
            DdbbTurboNative.entriesProvider = savedEntries
            DdbbTurboNative.qualitiesProvider = savedQualities
        }
    }

    private fun codecPayload(name: String): ByteArray {
        val root = JSONObject(fixture("codec_payloads.json"))
        return Base64.getDecoder().decode(root.getString(name))
    }

    @Test
    fun `movie embed fixture parses voices per-dub ladders headers and json config`() {
        val html = fixture("embed_movie_multi.html")
        val embedUrl = "https://embed.fixture.invalid/embed/movie/fixture-1"

        val blob = DdbbStreamResolver.turboBlob(html)
        assertNotNull(blob)
        val decoded = DdbbStreamResolver.decodeTurboConfig(blob!!)
        assertNotNull(decoded)
        assertTrue(decoded!!.trimStart().startsWith("{"))
        assertTrue(decoded.contains("\"file\""))
        assertTrue(decoded.contains("Fixture Studio"))

        val extracted = DdbbStreamResolver.extractFromEmbed(html, embedUrl)
        assertNotNull(extracted)
        val (headers, qualities) = extracted!!
        assertEquals(expectedHeaders, headers)
        assertEquals(
            listOf("240p", "720p", "1080p", "Auto", "480p"),
            qualities.keys.toList(),
        )
        assertEquals("https://cdn.fixture.invalid/turbo/movie/a/240.mp4", qualities["240p"])
        assertEquals("https://cdn.fixture.invalid/turbo/movie/a/720.mp4", qualities["720p"])
        assertEquals("https://cdn.fixture.invalid/turbo/movie/a/1080.mp4", qualities["1080p"])
        assertEquals("https://cdn.fixture.invalid/turbo/movie/a/master.m3u8", qualities["Auto"])
        assertEquals("https://cdn.fixture.invalid/turbo/movie/b/480.mp4", qualities["480p"])

        val parse = DdbbStreamResolver.parseGenericEmbed("Turbo", "", embedUrl, html, headers)
        assertNotNull(parse)
        parse!!
        assertEquals("Turbo", parse.sourceName)
        assertEquals("https://cdn.fixture.invalid/turbo/movie/a/1080.mp4", parse.url)
        assertEquals(headers, parse.headers)
        assertEquals(
            listOf("240p", "720p", "1080p", "Auto"),
            parse.qualities.keys.toList(),
        )
        assertEquals(
            listOf(
                "Fixture Studio (дубляж)" to "https://cdn.fixture.invalid/turbo/movie/a/1080.mp4",
                "Fixture Voice" to "https://cdn.fixture.invalid/turbo/movie/b/720.mp4",
                "Оригинал" to "https://cdn.fixture.invalid/turbo/movie/c/1080.mp4",
            ),
            parse.voiceRows,
        )
        assertTrue(parse.tracks.isEmpty())
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/turbo/movie/a/1080.mp4",
                "https://cdn.fixture.invalid/turbo/movie/b/720.mp4",
                "https://cdn.fixture.invalid/turbo/movie/c/1080.mp4",
            ),
            parse.ladders.keys.toList(),
        )
        assertEquals(
            mapOf(
                "240p" to "https://cdn.fixture.invalid/turbo/movie/a/240.mp4",
                "720p" to "https://cdn.fixture.invalid/turbo/movie/a/720.mp4",
                "1080p" to "https://cdn.fixture.invalid/turbo/movie/a/1080.mp4",
                "Auto" to "https://cdn.fixture.invalid/turbo/movie/a/master.m3u8",
            ),
            parse.ladders["https://cdn.fixture.invalid/turbo/movie/a/1080.mp4"],
        )
        assertEquals(
            mapOf(
                "480p" to "https://cdn.fixture.invalid/turbo/movie/b/480.mp4",
                "720p" to "https://cdn.fixture.invalid/turbo/movie/b/720.mp4",
                "Auto" to "https://cdn.fixture.invalid/turbo/movie/b/master.m3u8",
            ),
            parse.ladders["https://cdn.fixture.invalid/turbo/movie/b/720.mp4"],
        )

        // Empty native answers must fall back to the same Kotlin result.
        val fallback = withFailingNativeProviders {
            DdbbStreamResolver.parseGenericEmbed("Turbo", "", embedUrl, html, headers)
        }
        assertEquals(parse, fallback)
    }

    @Test
    fun `duplicate voices and qualities fixture collapses duplicate streams`() {
        val html = fixture("embed_movie_duplicates.html")
        val embedUrl = "https://embed.fixture.invalid/embed/movie/duplicates"

        val extracted = DdbbStreamResolver.extractFromEmbed(html, embedUrl)
        assertNotNull(extracted)
        val (headers, qualities) = extracted!!
        assertEquals(expectedHeaders, headers)
        assertEquals(listOf("720p", "1080p"), qualities.keys.toList())
        assertEquals("https://cdn.fixture.invalid/turbo/dup/a-720.mp4", qualities["720p"])
        assertEquals("https://cdn.fixture.invalid/turbo/dup/a-1080.mp4", qualities["1080p"])

        val parse = DdbbStreamResolver.parseGenericEmbed("Turbo", "", embedUrl, html, headers)
        assertNotNull(parse)
        parse!!
        assertEquals(
            listOf(
                "Same Studio (дубляж)" to "https://cdn.fixture.invalid/turbo/dup/a-1080.mp4",
                "Second Studio (дубляж)" to "https://cdn.fixture.invalid/turbo/dup/b-1080.mp4",
                "Third Studio (закадровая)" to "https://cdn.fixture.invalid/turbo/dup/c-720.mp4",
            ),
            parse.voiceRows,
        )
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/turbo/dup/a-1080.mp4",
                "https://cdn.fixture.invalid/turbo/dup/b-1080.mp4",
                "https://cdn.fixture.invalid/turbo/dup/c-720.mp4",
            ),
            parse.ladders.keys.toList(),
        )
        assertEquals(
            mapOf(
                "720p" to "https://cdn.fixture.invalid/turbo/dup/b-720.mp4",
                "1080p" to "https://cdn.fixture.invalid/turbo/dup/b-1080.mp4",
            ),
            parse.ladders["https://cdn.fixture.invalid/turbo/dup/b-1080.mp4"],
        )
        assertEquals(
            mapOf("720p" to "https://cdn.fixture.invalid/turbo/dup/c-720.mp4"),
            parse.ladders["https://cdn.fixture.invalid/turbo/dup/c-720.mp4"],
        )
        assertTrue(parse.tracks.isEmpty())
        assertFalse(parse.voiceRows.any { it.second.contains("dup.mp4") })
    }

    @Test
    fun `series embed fixture builds tracks dedupes collision and keeps ladders`() {
        val html = fixture("embed_series_multi.html")
        val embedUrl = "https://embed.fixture.invalid/embed/series/multi"

        val parse = DdbbStreamResolver.parseGenericEmbed("Turbo", "", embedUrl, html, expectedHeaders)
        assertNotNull(parse)
        parse!!
        assertEquals("Turbo", parse.sourceName)
        assertEquals(expectedHeaders, parse.headers)
        assertEquals("https://cdn.fixture.invalid/turbo/series/s1e1-dub-1080.mp4", parse.url)
        assertEquals(
            listOf(
                "Fixture Dub (дубляж)" to
                    "https://cdn.fixture.invalid/turbo/series/s1e1-dub-1080.mp4",
                "Fixture Voice" to
                    "https://cdn.fixture.invalid/turbo/series/s1e1-mvo-720.mp4",
                "Озвучка 1" to
                    "https://cdn.fixture.invalid/turbo/series/s1e4-orphan-480.mp4",
            ),
            parse.voiceRows,
        )
        assertEquals(
            mapOf(
                "720p" to "https://cdn.fixture.invalid/turbo/series/s1e1-dub-720.mp4",
                "1080p" to "https://cdn.fixture.invalid/turbo/series/s1e1-dub-1080.mp4",
            ),
            parse.qualities,
        )
        assertEquals(
            listOf(
                DdbbEpisodeTrack(
                    dubId = "turbo|fixture-dub-дубляж",
                    dubTitle = "Fixture Dub (дубляж)",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    title = "Начало",
                    playerUrl = "https://cdn.fixture.invalid/turbo/series/s1e1-dub-1080.mp4",
                ),
                DdbbEpisodeTrack(
                    dubId = "turbo|fixture-dub-дубляж",
                    dubTitle = "Fixture Dub (дубляж)",
                    seasonNumber = 1,
                    episodeNumber = 2,
                    title = "Продолжение",
                    playerUrl = "https://cdn.fixture.invalid/turbo/series/s1e2-dub-1080.mp4",
                ),
                DdbbEpisodeTrack(
                    dubId = "turbo|fixture-voice",
                    dubTitle = "Fixture Voice",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    title = "Начало",
                    playerUrl = "https://cdn.fixture.invalid/turbo/series/s1e1-mvo-720.mp4",
                ),
                DdbbEpisodeTrack(
                    dubId = "turbo|fixture-dub-дубляж",
                    dubTitle = "Fixture Dub (дубляж)",
                    seasonNumber = 2,
                    episodeNumber = 1,
                    title = "Финал",
                    playerUrl = "https://cdn.fixture.invalid/turbo/series/s2e1-dub-1080.mp4",
                ),
                DdbbEpisodeTrack(
                    dubId = "turbo|fixture-dub-дубляж",
                    dubTitle = "Fixture Dub (дубляж)",
                    seasonNumber = 1,
                    episodeNumber = 3,
                    title = "Третий",
                    playerUrl = "https://cdn.fixture.invalid/turbo/series/s1e3-dub-720.mp4",
                ),
            ),
            parse.tracks,
        )
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/turbo/series/s1e1-dub-1080.mp4",
                "https://cdn.fixture.invalid/turbo/series/s1e2-dub-1080.mp4",
                "https://cdn.fixture.invalid/turbo/series/s1e1-mvo-720.mp4",
                "https://cdn.fixture.invalid/turbo/series/s2e1-dub-1080.mp4",
                "https://cdn.fixture.invalid/turbo/series/s1e3-dub-720.mp4",
                "https://cdn.fixture.invalid/turbo/series/s1e4-orphan-480.mp4",
            ),
            parse.ladders.keys.toList(),
        )
        assertEquals(
            mapOf("480p" to "https://cdn.fixture.invalid/turbo/series/s1e4-orphan-480.mp4"),
            parse.ladders["https://cdn.fixture.invalid/turbo/series/s1e4-orphan-480.mp4"],
        )
    }

    @Test
    fun `missing fields fixture uses generic voice names and skips empty file`() {
        val html = fixture("config_missing_fields.html")
        val embedUrl = "https://embed.fixture.invalid/embed/movie/missing"

        val extracted = DdbbStreamResolver.extractFromEmbed(html, embedUrl)
        assertNotNull(extracted)
        val (headers, qualities) = extracted!!
        assertEquals(expectedHeaders, headers)
        assertEquals(
            listOf("720p", "480p", "1080p", "360p"),
            qualities.keys.toList(),
        )
        assertEquals("https://cdn.fixture.invalid/turbo/missing/first-720.mp4", qualities["720p"])
        assertEquals("https://cdn.fixture.invalid/turbo/missing/second-480.mp4", qualities["480p"])
        assertEquals("https://cdn.fixture.invalid/turbo/missing/second-1080.mp4", qualities["1080p"])
        assertEquals("https://cdn.fixture.invalid/turbo/missing/third-360.mp4", qualities["360p"])

        val parse = DdbbStreamResolver.parseGenericEmbed("Turbo", "", embedUrl, html, headers)
        assertNotNull(parse)
        parse!!
        assertEquals(
            listOf(
                "Озвучка 1" to "https://cdn.fixture.invalid/turbo/missing/first-720.mp4",
                "Озвучка 2" to "https://cdn.fixture.invalid/turbo/missing/second-1080.mp4",
                "Озвучка 3" to "https://cdn.fixture.invalid/turbo/missing/third-360.mp4",
            ),
            parse.voiceRows,
        )
        assertEquals("https://cdn.fixture.invalid/turbo/missing/first-720.mp4", parse.url)
        assertEquals(
            listOf(
                "https://cdn.fixture.invalid/turbo/missing/first-720.mp4",
                "https://cdn.fixture.invalid/turbo/missing/second-1080.mp4",
                "https://cdn.fixture.invalid/turbo/missing/third-360.mp4",
            ),
            parse.ladders.keys.toList(),
        )
        assertEquals(
            mapOf(
                "480p" to "https://cdn.fixture.invalid/turbo/missing/second-480.mp4",
                "1080p" to "https://cdn.fixture.invalid/turbo/missing/second-1080.mp4",
            ),
            parse.ladders["https://cdn.fixture.invalid/turbo/missing/second-1080.mp4"],
        )
        assertTrue(parse.tracks.isEmpty())
    }

    @Test
    fun `ladder fixture parses ordered qualities skips invalid rungs and picks best`() {
        val ladder = DdbbStreamResolver.parseLadder(fixture("ladder_multi_quality.txt"))
        assertEquals(
            listOf("2160p", "1080p", "720p", "480p", "360p", "Auto", "1080i"),
            ladder.keys.toList(),
        )
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/2160.mp4", ladder["2160p"])
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/1080.mp4", ladder["1080p"])
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/720.mp4", ladder["720p"])
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/480.mp4", ladder["480p"])
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/a.mp4", ladder["360p"])
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/master.m3u8", ladder["Auto"])
        assertEquals("https://cdn.fixture.invalid/turbo/ladder/1080i.mp4", ladder["1080i"])
        assertFalse(ladder.containsKey("240p"))
        assertFalse(ladder.containsKey("4k"))
        assertFalse(ladder.containsKey("Russian"))

        assertEquals(
            "2160p" to "https://cdn.fixture.invalid/turbo/ladder/2160.mp4",
            DdbbStreamResolver.bestOfLadder(ladder),
        )
        assertEquals(
            "Auto" to "https://cdn.fixture.invalid/turbo/ladder/auto-only.m3u8",
            DdbbStreamResolver.bestOfLadder(
                linkedMapOf(
                    "Auto" to "https://cdn.fixture.invalid/turbo/ladder/auto-only.m3u8",
                    "1080i" to "https://cdn.fixture.invalid/turbo/ladder/1080i.mp4",
                )
            ),
        )
        assertNull(DdbbStreamResolver.bestOfLadder(emptyMap()))
        assertTrue(DdbbStreamResolver.parseLadder("").isEmpty())
    }

    @Test
    fun `broken turbo fixture returns null and empty parser results`() {
        val html = fixture("config_broken.html")
        val blob = DdbbStreamResolver.turboBlob(html)
        assertNotNull(blob)
        assertNull(DdbbStreamResolver.decodeTurboConfig(blob!!))
        assertNull(
            DdbbStreamResolver.extractFromEmbed(
                html,
                "https://embed.fixture.invalid/embed/movie/broken",
            )
        )
        assertNull(
            DdbbStreamResolver.parseGenericEmbed(
                "Turbo",
                "",
                "https://embed.fixture.invalid/embed/movie/broken",
                html,
                expectedHeaders,
            )
        )
        assertTrue(DdbbStreamResolver.parseLadder("not a ladder").isEmpty())
    }

    @Test
    fun `changed format fixture returns null without throwing`() {
        val html = fixture("config_changed_format.html")
        val blob = DdbbStreamResolver.turboBlob(html)
        assertNotNull(blob)
        assertNull(DdbbStreamResolver.decodeTurboConfig(blob!!))
        assertNull(
            DdbbStreamResolver.extractFromEmbed(
                html,
                "https://embed.fixture.invalid/embed/movie/changed",
            )
        )
        assertNull(
            DdbbStreamResolver.parseGenericEmbed(
                "Turbo",
                "",
                "https://embed.fixture.invalid/embed/movie/changed",
                html,
                expectedHeaders,
            )
        )
    }

    @Test
    fun `binary codec fixture decodes entries and pairs and rejects malformed payloads`() {
        assertEquals(
            listOf(
                DdbbTurboNative.Entry(
                    rawTitle = "Fixture Dub A",
                    label = null,
                    ladder = listOf(
                        "1080p" to "https://cdn.fixture.invalid/turbo/codec/1080.mp4",
                        "720p" to "https://cdn.fixture.invalid/turbo/codec/720.mp4",
                    ),
                ),
                DdbbTurboNative.Entry(
                    rawTitle = "Fixture Dub B",
                    label = "S01E01 - Start",
                    ladder = listOf(
                        "Auto" to "https://cdn.fixture.invalid/turbo/codec/auto.m3u8",
                    ),
                ),
            ),
            DdbbTurboBinaryCodec.decodeEntries(codecPayload("entries_b64")),
        )
        assertEquals(
            listOf(
                "2160p" to "https://cdn.fixture.invalid/turbo/codec/p2160.mp4",
                "1080p" to "https://cdn.fixture.invalid/turbo/codec/p1080.mp4",
                "Auto" to "https://cdn.fixture.invalid/turbo/codec/p-index.m3u8",
            ),
            DdbbTurboBinaryCodec.decodePairs(codecPayload("pairs_b64")),
        )
        assertEquals(
            emptyList<DdbbTurboNative.Entry>(),
            DdbbTurboBinaryCodec.decodeEntries(codecPayload("empty_entries_b64")),
        )
        assertNull(DdbbTurboBinaryCodec.decodeEntries(codecPayload("truncated_entries_b64")))
        assertNull(DdbbTurboBinaryCodec.decodeEntries(codecPayload("oversized_entries_b64")))
        assertNull(DdbbTurboBinaryCodec.decodePairs(codecPayload("oversized_pairs_b64")))
        assertNull(DdbbTurboBinaryCodec.decodeEntries(byteArrayOf(1, 2, 3)))
        assertNull(DdbbTurboBinaryCodec.decodePairs(ByteArray(0)))
    }
}
