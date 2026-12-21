package slopsoft.slopify

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchResultsTest {
    private val album = LibraryAlbum(1, "Лето", "Море", 2026, false)
    private val song = Song(album, LibraryTrack(2, "Синее море", 1))
    private val online = SearchTrack("yandex/1-1", "Море", "Волны", "Яндекс Музыка")

    @Test
    fun combinesSourcesAndRanksExactTitlesFirst() =
        runBlocking {
            val results = SearchResults("море")
            results.load({ listOf(song) }, { OnlineResults(listOf(online), "") })
            val sections = results.sections(listOf(album, album.copy(id = 3)))
            assertEquals(listOf(SearchKind.Track, SearchKind.Artist), sections.keys.toList())
            assertEquals(listOf(online.id, "track/2"), sections.getValue(SearchKind.Track).map { it.key })
            assertEquals("Море", sections.getValue(SearchKind.Artist).single().title)
        }

    @Test
    fun showsMatchesFromBothCatalogsAndRanksArtistWithAlbum() =
        runBlocking {
            val albums = (1..5).map { SearchTrack("album/$it", "Плохие манеры", "Другой", "Яндекс Музыка") }
            val release = SearchTrack("album/MPREb_nIXBtlD5Ypv", "Плохие манеры", "Сметана band", "YouTube Music")

            suspend fun hits(query: String): List<SearchHit> {
                val results = SearchResults(query)
                results.load({ emptyList() }, { OnlineResults(albums + release, "") })
                return results.sections(emptyList()).getValue(SearchKind.Album)
            }
            assertEquals(release.id, hits("Плохие манеры")[1].key)
            assertEquals(release.id, hits("Сметана band Плохие манеры").first().key)
            assertEquals(release.id, hits("Плохие манеры Сметана band").first().key)
        }

    @Test
    fun libraryIsUsableWhileOnlineSearchIsPendingOrUnavailable() =
        runBlocking {
            val results = SearchResults("Лето")
            val waiting = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val job =
                launch {
                    results.load({ listOf(song) }, {
                        waiting.complete(Unit)
                        finish.await()
                        throw SetupError("Сервис недоступен.")
                    })
                }
            waiting.await()
            assertTrue(results.loading)
            assertEquals(listOf(song), results.songs)
            finish.complete(Unit)
            job.join()
            assertFalse(results.loading)
            assertTrue(results.onlineError.orEmpty().contains("Сервис недоступен"))
            assertEquals(listOf(SearchKind.Album, SearchKind.Track), results.sections(listOf(album)).keys.toList())
        }

    @Test
    fun onlineResultsSurviveLibraryFailureAndExpiredSessionsPropagate() {
        runBlocking {
            val results = SearchResults("море")
            results.load({ throw SetupError("Ошибка") }, { OnlineResults(listOf(online), "YouTube Music") })
            assertEquals(listOf(online), results.online)
            assertTrue(results.onlineError.orEmpty().contains("YouTube Music"))
            assertTrue(results.libraryError.orEmpty().contains("Ошибка"))
            assertFailsWith<SessionExpired> {
                SearchResults("море").load({ throw SessionExpired() }, { OnlineResults(emptyList(), "") })
            }
        }
    }
}
