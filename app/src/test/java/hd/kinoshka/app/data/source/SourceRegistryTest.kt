package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.diagnostics.PlaybackAttemptRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SourceRegistryTest {

    private var previousCustomInfos: List<PlaybackSourceInfo> = emptyList()

    @Before
    fun setUp() {
        previousCustomInfos = PlaybackSources.customSourceInfos
        PlaybackSources.setCustomSourceInfos(emptyList())
    }

    @After
    fun tearDown() {
        PlaybackSources.setCustomSourceInfos(previousCustomInfos)
    }

    @Test
    fun `every PlaybackSources ALL entry has descriptor matching info`() {
        for (info in PlaybackSources.ALL) {
            val descriptor = SourceRegistry.descriptor(info.id)
            assertNotNull("missing descriptor for ${info.id}", descriptor)
            descriptor!!
            assertEquals(info.id, descriptor.id)
            assertEquals(info.displayName, descriptor.displayName)
            assertEquals(info.categories, descriptor.categories)
            assertEquals(info.needsVpn, descriptor.needsVpn)
            assertFalse("${info.id} must not be legacy", descriptor.legacy)
            assertTrue("${info.id} enabled by default", descriptor.enabledByDefault)

            val lower = SourceRegistry.descriptor(info.id.lowercase())
            assertEquals(info.id, lower?.id)
            assertEquals(descriptor, lower)
        }
    }

    @Test
    fun `built in descriptors include legacy veoveo and have unique ids`() {
        val builtIns = SourceRegistry.builtInDescriptors()
        assertEquals(24, builtIns.size)
        assertEquals(builtIns.size, builtIns.map { it.id }.distinct().size)
        assertEquals(24, SourceRegistry.all().size)

        val allIds = PlaybackSources.ALL.map { it.id }.toSet()
        assertEquals(allIds + PlaybackSources.VEOVEO, builtIns.map { it.id }.toSet())

        val veoveo = SourceRegistry.descriptor("veoveo")
        assertNotNull(veoveo)
        veoveo!!
        assertEquals(PlaybackSources.VEOVEO, veoveo.id)
        assertTrue(veoveo.legacy)
        assertFalse(veoveo.enabledByDefault)
        assertEquals(SupportTier.D, veoveo.supportTier)
        assertEquals(SourceImplementation.KOTLIN, veoveo.implementation)
        assertFalse(veoveo.needsVpn)
        assertEquals(setOf(SourceCategory.FILMS), veoveo.categories)
        assertTrue(veoveo.capabilities.isEmpty())
        assertEquals("self", veoveo.dependencyGroup)
    }

    @Test
    fun `implementations match ownership document`() {
        val rustIds = setOf(
            PlaybackSources.KODIK,
            PlaybackSources.SHIKIMORI,
            PlaybackSources.ANILIBERTY,
            PlaybackSources.ANISTAR,
            PlaybackSources.ANIXART,
            PlaybackSources.SMARTHARD,
            PlaybackSources.COLLAPS,
            PlaybackSources.VOIDBOOST,
            PlaybackSources.VIDEOCDN,
            PlaybackSources.ALLOHA,
            PlaybackSources.VIDEOHUB,
            PlaybackSources.HDREZKA
        )
        for (info in PlaybackSources.ALL) {
            val expected = if (info.id in rustIds) SourceImplementation.RUST else SourceImplementation.KOTLIN
            assertEquals(info.id, expected, SourceRegistry.implementationFor(info.id))
            assertEquals(info.id, expected.label, PlaybackAttemptRuntime.implementationFor(info.id))
        }
        assertEquals(SourceImplementation.RUST, SourceRegistry.implementationFor("kodik"))
        assertEquals(SourceImplementation.KOTLIN, SourceRegistry.implementationFor("rutube"))
        assertEquals(SourceImplementation.KOTLIN, SourceRegistry.implementationFor("filmix"))
        assertEquals(SourceImplementation.KOTLIN, SourceRegistry.implementationFor("hentai_hentflix"))
        assertEquals(SourceImplementation.KOTLIN, SourceRegistry.implementationFor("veoveo"))
        assertNull(SourceRegistry.implementationFor("SOMETHING_UNKNOWN"))
    }

    @Test
    fun `support tiers match release plan`() {
        val tierA = listOf(
            PlaybackSources.KODIK, PlaybackSources.SHIKIMORI, PlaybackSources.ANILIBERTY,
            PlaybackSources.ANISTAR, PlaybackSources.ANIXART, PlaybackSources.ALLOHA,
            PlaybackSources.COLLAPS, PlaybackSources.VIDEOHUB, PlaybackSources.RUTUBE,
            PlaybackSources.HENTAI_HENTFLIX
        )
        val tierB = listOf(
            PlaybackSources.ANILIB, PlaybackSources.SMARTHARD, PlaybackSources.HENTAI_HENTAIDREAM
        )
        val tierC = listOf(
            PlaybackSources.TURBO, PlaybackSources.VOIDBOOST,
            PlaybackSources.HDREZKA, PlaybackSources.FILMIX,
            PlaybackSources.HENTAI_ALLHENTAI, PlaybackSources.HENTAI_HANIME1,
            PlaybackSources.HENTAI_OPPAI, PlaybackSources.HENTAI_BESTHENTAI
        )
        val tierD = listOf(PlaybackSources.VEOVEO, PlaybackSources.VIDEOCDN, PlaybackSources.HENTAI_HENTAIZ)

        for (id in tierA) assertEquals(id, SupportTier.A, SourceRegistry.supportTier(id))
        for (id in tierB) assertEquals(id, SupportTier.B, SourceRegistry.supportTier(id))
        for (id in tierC) assertEquals(id, SupportTier.C, SourceRegistry.supportTier(id))
        for (id in tierD) assertEquals(id, SupportTier.D, SourceRegistry.supportTier(id))
        assertNull(SourceRegistry.supportTier("SOMETHING_UNKNOWN"))

        val covered = (tierA + tierB + tierC + tierD).toSet()
        assertEquals(SourceRegistry.builtInDescriptors().map { it.id }.toSet(), covered)
    }

    @Test
    fun `dependency groups map to shared pipelines and webmaster has three ids`() {
        assertEquals(
            listOf(PlaybackSources.VIDEOCDN, PlaybackSources.COLLAPS, PlaybackSources.VOIDBOOST),
            SourceRegistry.dependencyGroupIds("webmaster")
        )
        assertEquals("webmaster", SourceRegistry.dependencyGroup(PlaybackSources.VIDEOCDN))
        assertEquals("webmaster", SourceRegistry.dependencyGroup(PlaybackSources.COLLAPS))
        assertEquals("webmaster", SourceRegistry.dependencyGroup(PlaybackSources.VOIDBOOST))

        assertEquals("kodik", SourceRegistry.dependencyGroup(PlaybackSources.KODIK))
        assertEquals("shikimori_video", SourceRegistry.dependencyGroup(PlaybackSources.SHIKIMORI))
        assertEquals("anime_core", SourceRegistry.dependencyGroup(PlaybackSources.ANILIBERTY))
        assertEquals("anixart", SourceRegistry.dependencyGroup(PlaybackSources.ANIXART))
        assertEquals("anistar", SourceRegistry.dependencyGroup(PlaybackSources.ANISTAR))
        assertEquals("alloha", SourceRegistry.dependencyGroup(PlaybackSources.ALLOHA))
        assertEquals("videohub", SourceRegistry.dependencyGroup(PlaybackSources.VIDEOHUB))
        assertEquals("hdrezka", SourceRegistry.dependencyGroup(PlaybackSources.HDREZKA))
        assertEquals("filmix", SourceRegistry.dependencyGroup(PlaybackSources.FILMIX))
        assertEquals("smarthard", SourceRegistry.dependencyGroup(PlaybackSources.SMARTHARD))
        assertEquals("self", SourceRegistry.dependencyGroup(PlaybackSources.TURBO))
        assertEquals("self", SourceRegistry.dependencyGroup(PlaybackSources.RUTUBE))
        assertEquals("self", SourceRegistry.dependencyGroup(PlaybackSources.ANILIB))
        assertEquals("adult", SourceRegistry.dependencyGroup(PlaybackSources.HENTAI_HENTFLIX))
        assertEquals("adult", SourceRegistry.dependencyGroup(PlaybackSources.HENTAI_ALLHENTAI))
        assertNull(SourceRegistry.dependencyGroup("SOMETHING_UNKNOWN"))

        assertEquals(listOf(PlaybackSources.KODIK), SourceRegistry.dependencyGroupIds("kodik"))
        assertEquals(
            setOf(PlaybackSources.HENTAI_ALLHENTAI, PlaybackSources.HENTAI_HENTAIDREAM,
                PlaybackSources.HENTAI_HENTAIZ, PlaybackSources.HENTAI_HANIME1, PlaybackSources.HENTAI_OPPAI,
                PlaybackSources.HENTAI_HENTFLIX, PlaybackSources.HENTAI_BESTHENTAI),
            SourceRegistry.dependencyGroupIds("adult").toSet()
        )
    }

    @Test
    fun `capabilities are consistent with categories pilots and specifics`() {
        val kodik = SourceRegistry.capabilities(PlaybackSources.KODIK)
        assertTrue(kodik.containsAll(setOf(
            SourceCapability.MOVIES, SourceCapability.SERIES, SourceCapability.ANIME,
            SourceCapability.SEARCH_BY_EXTERNAL_ID, SourceCapability.SEARCH_BY_TITLE,
            SourceCapability.MULTIPLE_TRANSLATIONS, SourceCapability.MULTIPLE_QUALITIES,
            SourceCapability.SUBTITLES, SourceCapability.CAST, SourceCapability.DOWNLOAD,
            SourceCapability.LIVE_HEALTH_CHECK
        )))
        assertFalse(SourceCapability.REQUIRES_AUTH in kodik)

        val rutube = SourceRegistry.capabilities(PlaybackSources.RUTUBE)
        assertTrue(SourceCapability.MOVIES in rutube)
        assertFalse(SourceCapability.SERIES in rutube)
        assertTrue(SourceCapability.LIVE_HEALTH_CHECK in rutube)

        val hdrezka = SourceRegistry.capabilities(PlaybackSources.HDREZKA)
        assertTrue(SourceCapability.REQUIRES_AUTH in hdrezka)
        assertFalse(SourceCapability.LIVE_HEALTH_CHECK in hdrezka)

        val filmix = SourceRegistry.capabilities(PlaybackSources.FILMIX)
        assertTrue(SourceCapability.REQUIRES_AUTH in filmix)
        assertTrue(SourceCapability.MOVIES in filmix)
        assertTrue(SourceCapability.SERIES in filmix)
        assertTrue(SourceCapability.MULTIPLE_TRANSLATIONS in filmix)
        assertTrue(SourceCapability.MULTIPLE_QUALITIES in filmix)
        assertFalse(SourceCapability.LIVE_HEALTH_CHECK in filmix)

        val hrentflix = SourceRegistry.capabilities(PlaybackSources.HENTAI_HENTFLIX)
        assertTrue(SourceCapability.SUBTITLES in hrentflix)
        assertTrue(SourceCapability.LIVE_HEALTH_CHECK in hrentflix)
        assertTrue(SourceCapability.MULTIPLE_QUALITIES in hrentflix)
        assertFalse(SourceCapability.CAST in hrentflix)

        val allHentai = SourceRegistry.capabilities(PlaybackSources.HENTAI_ALLHENTAI)
        assertFalse(SourceCapability.SUBTITLES in allHentai)
        assertFalse(SourceCapability.LIVE_HEALTH_CHECK in allHentai)
        assertTrue(SourceCapability.DOWNLOAD in allHentai)

        val pilots = SourceRegistry.builtInDescriptors()
            .filter { SourceCapability.LIVE_HEALTH_CHECK in it.capabilities }
            .map { it.id }
            .toSet()
        assertEquals(
            setOf(
                PlaybackSources.KODIK, PlaybackSources.ANIXART, PlaybackSources.RUTUBE,
                PlaybackSources.ALLOHA, PlaybackSources.COLLAPS, PlaybackSources.ANILIBERTY,
                PlaybackSources.ANISTAR, PlaybackSources.HENTAI_HENTFLIX
            ),
            pilots
        )

        val subtitles = SourceRegistry.builtInDescriptors()
            .filter { SourceCapability.SUBTITLES in it.capabilities }
            .map { it.id }
            .toSet()
        assertEquals(
            setOf(
                PlaybackSources.KODIK, PlaybackSources.SHIKIMORI,
                PlaybackSources.SMARTHARD, PlaybackSources.HENTAI_HENTFLIX
            ),
            subtitles
        )

        assertTrue(SourceRegistry.capabilities("SOMETHING_UNKNOWN").isEmpty())
    }

    @Test
    fun `custom descriptors are resolved dynamically and tier D`() {
        PlaybackSources.setCustomSourceInfos(
            listOf(
                PlaybackSources.customInfo(
                    CustomSource(
                        id = "CUSTOM_FILMS",
                        name = "My Films",
                        urlTemplate = "https://example.invalid/embed/{kp}",
                        categories = setOf(SourceCategory.FILMS)
                    )
                ),
                PlaybackSources.customInfo(
                    CustomSource(
                        id = "CUSTOM_ADULT",
                        name = "My Adult",
                        urlTemplate = "https://example.invalid/embed/{kp}",
                        categories = setOf(SourceCategory.ADULT)
                    )
                )
            )
        )

        val films = SourceRegistry.descriptor("custom_films")
        assertNotNull(films)
        films!!
        assertEquals("CUSTOM_FILMS", films.id)
        assertEquals("My Films", films.displayName)
        assertEquals(SourceImplementation.CUSTOM, films.implementation)
        assertEquals(SupportTier.D, films.supportTier)
        assertEquals("custom", films.dependencyGroup)
        assertEquals(setOf(SourceCategory.FILMS), films.categories)
        assertFalse(films.needsVpn)
        assertTrue(SourceCapability.MOVIES in films.capabilities)
        assertTrue(SourceCapability.SEARCH_BY_TITLE in films.capabilities)
        assertFalse(SourceCapability.CAST in films.capabilities)
        assertFalse(SourceCapability.LIVE_HEALTH_CHECK in films.capabilities)
        assertFalse(SourceRegistry.isAdult("CUSTOM_FILMS"))

        val adult = SourceRegistry.descriptor("CUSTOM_ADULT")
        assertNotNull(adult)
        assertEquals(SourceImplementation.CUSTOM, adult!!.implementation)
        assertTrue(SourceCapability.SEARCH_BY_TITLE in adult.capabilities)
        assertTrue(SourceRegistry.isAdult("CUSTOM_ADULT"))

        assertEquals(2, SourceRegistry.customDescriptors().size)
        assertEquals(26, SourceRegistry.all().size)
        assertEquals(listOf("CUSTOM_FILMS", "CUSTOM_ADULT"), SourceRegistry.dependencyGroupIds("custom"))

        // Unregistered CUSTOM_* ids and legacy "CUSTOM" still resolve to a generic custom descriptor.
        val generic = SourceRegistry.descriptor("custom_unregistered")
        assertNotNull(generic)
        assertEquals(SourceImplementation.CUSTOM, generic!!.implementation)
        assertEquals(SupportTier.D, generic.supportTier)
        assertEquals("custom", generic.dependencyGroup)
        assertTrue(SourceCapability.MOVIES in generic.capabilities)
        assertNotNull(SourceRegistry.descriptor("CUSTOM"))
        assertEquals("Custom", SourceRegistry.implementationFor("CUSTOM")?.label)
        assertEquals("Custom", PlaybackAttemptRuntime.implementationFor("CUSTOM"))

        assertNull(SourceRegistry.descriptor("SOMETHING_UNKNOWN"))
        assertTrue(SourceRegistry.capabilities("SOMETHING_UNKNOWN").isEmpty())
    }

    @Test
    fun `runtime implementation and adult checks stay in parity with registry`() {
        PlaybackSources.setCustomSourceInfos(
            listOf(
                PlaybackSources.customInfo(
                    CustomSource(
                        id = "CUSTOM_ADULT",
                        name = "My Adult",
                        urlTemplate = "https://example.invalid/embed/{kp}",
                        categories = setOf(SourceCategory.ADULT)
                    )
                )
            )
        )

        val ids = PlaybackSources.ALL.map { it.id } + listOf(
            PlaybackSources.VEOVEO,
            "hentai_hentflix",
            "HENTAI_UNKNOWN",
            "CUSTOM_ADULT",
            "CUSTOM_UNREGISTERED",
            "CUSTOM",
            "SOMETHING_UNKNOWN",
            ""
        )
        for (id in ids) {
            assertEquals(
                "adult parity for '$id'",
                SourceRegistry.isAdult(id),
                PlaybackAttemptRuntime.isAdultSource(id)
            )
            val expectedImpl = SourceRegistry.implementationFor(id)?.label ?: "Kotlin"
            assertEquals(
                "implementation parity for '$id'",
                expectedImpl,
                PlaybackAttemptRuntime.implementationFor(id)
            )
        }
        assertTrue(SourceRegistry.isAdult("SMARTHARD"))
        assertTrue(SourceRegistry.isAdult("ANISTAR"))
        assertFalse(SourceRegistry.isAdult("KODIK"))
        assertTrue(PlaybackAttemptRuntime.isAdultSource("HENTAI_UNKNOWN"))
    }
}
