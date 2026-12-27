package slopsoft.slopify

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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
    private val online = SearchTrack(onlineReference("yandex/1-1"), "Море", "Волны", "Яндекс Музыка")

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
            val albums = (1..5).map { SearchTrack(onlineReference("album/$it"), "Плохие манеры", "Другой", "Яндекс Музыка") }
            val release = SearchTrack(onlineReference("album/MPREb_nIXBtlD5Ypv"), "Плохие манеры", "Сметана band", "YouTube Music")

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

    @Test
    fun cancellationStopsBothSourcesAndClearsLoading() =
        runBlocking {
            val results = SearchResults("море")
            val library = CompletableDeferred<Unit>()
            val network = CompletableDeferred<Unit>()
            val job =
                launch {
                    results.load(
                        {
                            library.complete(Unit)
                            awaitCancellation()
                        },
                        {
                            network.complete(Unit)
                            awaitCancellation()
                        },
                    )
                }
            library.await()
            network.await()
            job.cancelAndJoin()
            assertFalse(results.loading)
            assertEquals(null, results.libraryError)
            assertEquals(null, results.onlineError)
        }

    @Test
    fun collectionRetryKeepsFallbackAndClosesWithoutLosingResults() =
        runBlocking {
            val release = SearchTrack(CollectionRef("album/2"), "Album", "Artist", "Source")
            val merged = online.copy(fallback = RecordingRef("youtube_music/abcdefghijk"))
            var attempts = 0
            val state =
                SearchState(
                    CoroutineScope(coroutineContext + Dispatchers.Unconfined),
                    SearchImports(),
                    searchLibrary = { listOf(song) },
                    search = { query, ref ->
                        assertEquals("море", query)
                        if (ref == null) {
                            OnlineResults(listOf(release, merged), "")
                        } else {
                            assertEquals(release.ref, ref)
                            if (++attempts == 1) throw SetupError("Повторите запрос")
                            OnlineResults(listOf(online), "")
                        }
                    },
                    importTrack = { _, _ -> error("Unexpected import") },
                    expired = { error("Session expired") },
                    refresh = {},
                )
            state.query = " море "
            state.submit()
            val results = state.results
            state.openCollection(release)
            assertEquals("Повторите запрос", state.error)
            assertFalse(state.loadingCollection)
            state.openCollection(release)
            assertEquals(null, state.error)
            assertEquals(listOf(merged), state.collection?.tracks)
            state.closeCollection()
            assertEquals(null, state.collection)
            assertEquals(results, state.results)
        }
}
