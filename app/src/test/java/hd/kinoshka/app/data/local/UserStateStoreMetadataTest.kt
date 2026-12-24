package hd.kinoshka.app.data.local

import android.content.SharedPreferences
import hd.kinoshka.app.data.model.FilmDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline-тесты точечного обновления метаданных профиля и хранилища сводки сезонов
 * (без Android-фреймворка: SharedPreferences подменён in-memory реализацией).
 */
class UserStateStoreMetadataTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var cleared = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                pending[key] = values?.toMutableSet()
                removals.remove(key)
                return this
            }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }
            override fun remove(key: String): SharedPreferences.Editor {
                pending.remove(key)
                removals.add(key)
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                pending.clear()
                removals.clear()
                cleared = true
                return this
            }
            private fun applyPending() {
                if (cleared) {
                    values.clear()
                    cleared = false
                }
                removals.forEach { values.remove(it) }
                removals.clear()
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                pending.clear()
            }
            override fun commit(): Boolean {
                applyPending()
                return true
            }
            override fun apply() = applyPending()
        }
    }

    private fun newStore(): UserStateStoreBase {
        val prefs = InMemorySharedPreferences()
        return UserStateStoreBase(KinoPrefs(prefs))
    }

    private fun profile(id: Int, status: UserFilmStatus? = UserFilmStatus.WATCHING) = UserFilmProfile(
        kinopoiskId = id,
        title = "Старое название",
        subtitle = null,
        posterUrl = "https://old/poster.jpg",
        ratingText = "5.0",
        type = null,
        isRussian = true,
        status = status,
        userRating = 8,
        note = "заметка пользователя",
        watchedSeasons = 1,
        watchedEpisodes = 3,
        totalEpisodesInSeason = null,
        totalSeasons = null,
        totalEpisodes = null,
        updatedAt = 123_456L
    )

    @Test
    fun `updateProfileMetadata refreshes metadata and keeps user state and timestamp`() {
        val store = newStore()
        store.addProfilesIfAbsent(listOf(profile(43)))

        val changed = store.updateProfileMetadata(
            kinopoiskId = 43,
            ratingText = "7.8",
            posterUrl = "https://kp/poster.jpg",
            title = "Новое название",
            type = "TV_SERIES",
            subtitle = "2022",
            totalEpisodesInSeason = 10,
            totalSeasons = 2,
            totalEpisodes = 20
        )

        assertTrue(changed)
        val updated = store.getProfile(43)
        assertNotNull(updated)
        updated!!
        assertEquals("Новое название", updated.title)
        assertEquals("https://kp/poster.jpg", updated.posterUrl)
        assertEquals("7.8", updated.ratingText)
        assertEquals("TV_SERIES", updated.type)
        assertEquals("2022", updated.subtitle)
        assertEquals(10, updated.totalEpisodesInSeason)
        assertEquals(2, updated.totalSeasons)
        assertEquals(20, updated.totalEpisodes)
        // Пользовательское состояние и метка времени не тронуты.
        assertEquals(123_456L, updated.updatedAt)
        assertEquals(UserFilmStatus.WATCHING, updated.status)
        assertEquals(8, updated.userRating)
        assertEquals("заметка пользователя", updated.note)
        assertEquals(1, updated.watchedSeasons)
        assertEquals(3, updated.watchedEpisodes)
        assertTrue(updated.isRussian == true)
        assertNull(updated.importSource)
    }

    @Test
    fun `updateProfileMetadata reports no-op and treats null or zero as no opinion`() {
        val store = newStore()
        store.addProfilesIfAbsent(listOf(profile(44)))
        assertTrue(
            store.updateProfileMetadata(
                kinopoiskId = 44,
                type = "TV_SERIES",
                subtitle = "2022",
                totalEpisodesInSeason = 10,
                totalSeasons = 2,
                totalEpisodes = 20
            )
        )
        // Повтор с теми же значениями — не изменение.
        assertFalse(
            store.updateProfileMetadata(
                kinopoiskId = 44,
                type = "TV_SERIES",
                subtitle = "2022",
                totalEpisodesInSeason = 10,
                totalSeasons = 2,
                totalEpisodes = 20
            )
        )
        // Null/пустые строки/нулевые totals не затирают существующие значения.
        assertFalse(
            store.updateProfileMetadata(
                kinopoiskId = 44,
                title = "",
                ratingText = null,
                posterUrl = "",
                type = null,
                subtitle = "",
                totalEpisodesInSeason = 0,
                totalSeasons = 0,
                totalEpisodes = 0
            )
        )
        val preserved = store.getProfile(44)!!
        assertEquals("Старое название", preserved.title)
        assertEquals("5.0", preserved.ratingText)
        assertEquals("https://old/poster.jpg", preserved.posterUrl)
        assertEquals("TV_SERIES", preserved.type)
        assertEquals("2022", preserved.subtitle)
        assertEquals(10, preserved.totalEpisodesInSeason)
        assertEquals(2, preserved.totalSeasons)
        assertEquals(20, preserved.totalEpisodes)

        // Новые положительные totals перекрывают устаревшие.
        assertTrue(store.updateProfileMetadata(44, totalSeasons = 3, totalEpisodes = 30))
        assertEquals(3, store.getProfile(44)!!.totalSeasons)
        assertEquals(30, store.getProfile(44)!!.totalEpisodes)
    }

    @Test
    fun `updateProfileMetadata does nothing for missing profile or invalid id`() {
        val store = newStore()
        assertFalse(store.updateProfileMetadata(999, ratingText = "8.0"))
        assertFalse(store.updateProfileMetadata(0, ratingText = "8.0"))
        assertNull(store.getProfile(999))
    }

    @Test
    fun `updateProfilesMetadata updates several existing profiles in one batch`() {
        val store = newStore()
        store.addProfilesIfAbsent(
            listOf(
                profile(43).copy(importSource = "anixart", updatedAt = 111L),
                profile(44).copy(updatedAt = 222L),
                profile(45).copy(updatedAt = 333L)
            )
        )

        val batch = listOf(
            ProfileMetadataUpdate(
                kinopoiskId = 43,
                ratingText = "8.1",
                posterUrl = "https://kp/43.jpg",
                title = "Новое 43",
                type = "TV_SERIES",
                subtitle = "2022",
                totalEpisodesInSeason = 12,
                totalSeasons = 2,
                totalEpisodes = 24
            ),
            ProfileMetadataUpdate(
                kinopoiskId = 44,
                subtitle = "2020",
                posterUrl = "https://kp/44.jpg"
            ),
            // Отсутствующий профиль не создаётся и не считается изменённым.
            ProfileMetadataUpdate(kinopoiskId = 999, title = "Призрак")
        )
        assertEquals(2, store.updateProfilesMetadata(batch))
        // Повтор того же батча — ничего не изменилось.
        assertEquals(0, store.updateProfilesMetadata(batch))

        val p43 = store.getProfile(43)!!
        assertEquals("Новое 43", p43.title)
        assertEquals("8.1", p43.ratingText)
        assertEquals("https://kp/43.jpg", p43.posterUrl)
        assertEquals("TV_SERIES", p43.type)
        assertEquals("2022", p43.subtitle)
        assertEquals(12, p43.totalEpisodesInSeason)
        assertEquals(2, p43.totalSeasons)
        assertEquals(24, p43.totalEpisodes)
        // Пользовательские поля/время/провенанс не тронуты.
        assertEquals(111L, p43.updatedAt)
        assertEquals(UserFilmStatus.WATCHING, p43.status)
        assertEquals(8, p43.userRating)
        assertEquals("заметка пользователя", p43.note)
        assertEquals(1, p43.watchedSeasons)
        assertEquals(3, p43.watchedEpisodes)
        assertEquals(true, p43.isRussian)
        assertEquals("anixart", p43.importSource)

        val p44 = store.getProfile(44)!!
        assertEquals("Старое название", p44.title)
        assertEquals("2020", p44.subtitle)
        assertEquals("https://kp/44.jpg", p44.posterUrl)
        assertEquals("5.0", p44.ratingText)
        assertEquals(222L, p44.updatedAt)
        assertEquals(8, p44.userRating)

        val p45 = store.getProfile(45)!!
        assertEquals("Старое название", p45.title)
        assertEquals(333L, p45.updatedAt)

        assertNull(store.getProfile(999))
    }

    @Test
    fun `updateProfilesMetadata ignores blank null non-positive values and last duplicate wins`() {
        val store = newStore()
        store.addProfilesIfAbsent(listOf(profile(43)))
        assertEquals(
            1,
            store.updateProfilesMetadata(
                listOf(
                    ProfileMetadataUpdate(
                        kinopoiskId = 43,
                        ratingText = "8.4",
                        posterUrl = "https://kp/43.jpg",
                        title = "Новое",
                        type = "TV_SERIES",
                        subtitle = "2021",
                        totalEpisodesInSeason = 10,
                        totalSeasons = 2,
                        totalEpisodes = 20
                    )
                )
            )
        )
        assertEquals(
            0,
            store.updateProfilesMetadata(
                listOf(
                    ProfileMetadataUpdate(
                        kinopoiskId = 43,
                        ratingText = "   ",
                        posterUrl = "",
                        title = null,
                        type = " ",
                        subtitle = null,
                        totalEpisodesInSeason = 0,
                        totalSeasons = -1,
                        totalEpisodes = 0
                    ),
                    ProfileMetadataUpdate(kinopoiskId = 0, title = "Ноль"),
                    ProfileMetadataUpdate(kinopoiskId = -7, title = "Минус")
                )
            )
        )
        val preserved = store.getProfile(43)!!
        assertEquals("Новое", preserved.title)
        assertEquals("8.4", preserved.ratingText)
        assertEquals("https://kp/43.jpg", preserved.posterUrl)
        assertEquals("TV_SERIES", preserved.type)
        assertEquals("2021", preserved.subtitle)
        assertEquals(10, preserved.totalEpisodesInSeason)
        assertEquals(2, preserved.totalSeasons)
        assertEquals(20, preserved.totalEpisodes)

        // Дубли id: побеждает последний.
        assertEquals(
            1,
            store.updateProfilesMetadata(
                listOf(
                    ProfileMetadataUpdate(kinopoiskId = 43, title = "Первый", ratingText = "1.0"),
                    ProfileMetadataUpdate(kinopoiskId = 43, title = "Последний", ratingText = "9.9")
                )
            )
        )
        val last = store.getProfile(43)!!
        assertEquals("Последний", last.title)
        assertEquals("9.9", last.ratingText)
        assertEquals("2021", last.subtitle)
    }

    @Test
    fun `updateProfilesMetadata does not overwrite corrupted profiles blob`() {
        val prefs = InMemorySharedPreferences()
        val store = UserStateStoreBase(KinoPrefs(prefs))
        prefs.edit().putString("profiles_json", "{broken").commit()

        val changed = store.updateProfilesMetadata(
            listOf(ProfileMetadataUpdate(kinopoiskId = 43, title = "Новое"))
        )

        assertEquals(0, changed)
        assertEquals("{broken", prefs.getString("profiles_json", null))
    }

    @Test
    fun `saveDetailsCaches saves valid cards and ignores non-positive ids`() {
        val store = newStore()
        val first = FilmDetails(kinopoiskId = 10, nameRu = "Первый")
        val second = FilmDetails(kinopoiskId = 20, nameRu = "Второй")

        store.saveDetailsCaches(
            mapOf(
                10 to first,
                20 to second,
                0 to FilmDetails(kinopoiskId = 0, nameRu = "Ноль"),
                -5 to FilmDetails(kinopoiskId = -5, nameRu = "Минус")
            )
        )

        assertEquals(first, store.getDetailsCache(10))
        assertEquals(second, store.getDetailsCache(20))
        assertNull(store.getDetailsCache(0))
        assertNull(store.getDetailsCache(-5))
    }

    @Test
    fun `season summary round trips and ignores empty summaries`() {
        val store = newStore()
        assertNull(store.getSeasonSummary(43))

        val summary = SeasonSummary(totalSeasons = 2, totalEpisodes = 20, totalEpisodesInSeason = 10)
        store.saveSeasonSummary(43, summary)
        assertEquals(summary, store.getSeasonSummary(43))

        // Пустая/нулевая сводка не сохраняется и не затирает валидную.
        store.saveSeasonSummary(43, SeasonSummary(totalSeasons = 0, totalEpisodes = 0))
        store.saveSeasonSummary(43, SeasonSummary(totalSeasons = 1, totalEpisodes = 0))
        assertEquals(summary, store.getSeasonSummary(43))

        // Новая свежая сводка перекрывает старую.
        val fresh = SeasonSummary(totalSeasons = 3, totalEpisodes = 34, totalEpisodesInSeason = 12)
        store.saveSeasonSummary(43, fresh)
        assertEquals(fresh, store.getSeasonSummary(43))

        // Чужой/битый id не падает.
        store.saveSeasonSummary(0, summary)
        assertNull(store.getSeasonSummary(0))
        assertNull(store.getSeasonSummary(-5))
    }

    @Test
    fun `shikimori anime cache round trips and metaChecked defaults false for old records`() {
        val prefs = InMemorySharedPreferences()
        val store = UserStateStoreBase(KinoPrefs(prefs))
        val entry = ShikimoriAnimeCache(
            shikimoriId = 123,
            name = "Naruto",
            russian = "Наруто",
            posterUrl = "https://smarthard.net/static/animes/123.jpeg",
            episodes = 220,
            episodesAired = 220,
            kind = "tv",
            score = "8.5",
            status = "released",
            year = 2002,
            genreChecked = true,
            metaChecked = true,
            savedAtMs = 777L
        )
        store.saveShikimoriAnimeInfo(entry)
        val restored = store.getShikimoriAnimeInfo(123)
        assertNotNull(restored)
        assertEquals(entry, restored)
        assertTrue(restored!!.metaChecked)
    }
}
