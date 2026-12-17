package slopsoft.slopify

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OnlineSearchTest {
    private val response = """
        {"unavailable":"","results":[
          {"id":"artist/1","title":"Artist","source":"Яндекс Музыка"},
          {"id":"album/2","title":"Album","artist":"Artist","source":"Яндекс Музыка"},
          {"id":"yandex/3-2","fallback":"youtube/abcdefghijk","title":"Song","artist":"Artist","source":"Яндекс Музыка"}
        ]}
        """

    @Test
    fun albumImportContinuesAfterUnavailableTrackAndRetriesOnlyMissingTracks() {
        runBlocking {
            val state = SearchState(this)
            val song = onlineResults(response).items.last()
            val tracks = listOf(song, song.copy(id = "yandex/4-2"), song.copy(id = "yandex/5-2"))
            val album = LibraryAlbum(1, "Album", "Artist", 2026, false)
            val requested = mutableListOf<String>()
            assertFailsWith<SetupError> {
                state.importTracks(tracks) {
                    assertEquals(it.id, state.adding)
                    requested += it.id
                    if (it == tracks[1]) throw TrackUnavailable()
                    album
                }
            }
            assertEquals(tracks.map { it.id }, requested)
            assertEquals(null, state.adding)
            requested.clear()
            state.importTracks(tracks) {
                requested += it.id
                album
            }
            assertEquals(listOf(tracks[1].id), requested)
            assertEquals(tracks.associate { it.id to album }, state.added.toMap())
            assertEquals(null, state.adding)
        }
    }

    @Test
    fun albumImportStopsWhenSessionExpires() {
        runBlocking {
            val state = SearchState(this)
            val song = onlineResults(response).items.last()
            assertFailsWith<SessionExpired> {
                state.importTracks(listOf(song, song.copy(id = "yandex/4-2"))) {
                    assertEquals(song, it)
                    throw SessionExpired()
                }
            }
            assertEquals(null, state.adding)
        }
    }

    @Test
    fun separatesCollectionsFromTracksAndRejectsUnsafeRoutes() {
        val results = onlineResults(response)
        assertEquals(listOf(SearchKind.Artist, SearchKind.Album, SearchKind.Track), results.items.map { it.kind })
        assertFailsWith<IllegalArgumentException> { onlineResults(response.replace("artist/1", "../setup")) }
    }

    @Test
    fun mergedTrackKeepsBothPlatformsWhenUsingFallback() {
        val track = onlineResults(response).items.last()
        assertEquals(setOf("yandex_music", "youtube"), track.providers)
        runBlocking {
            track.withFallback { if (it == track.id) throw TrackUnavailable() }
        }
        assertEquals(setOf("yandex_music", "youtube"), track.providers)
        assertEquals(setOf("yandex_music"), track.copy(fallback = null).providers)
        assertEquals(setOf("youtube"), track.copy(id = "youtube/abcdefghijk", fallback = null).providers)
    }

    @Test
    fun onlyRetriesMissingFullAudio() {
        val track = onlineResults(response).items.last()
        runBlocking {
            assertEquals(track.id, track.withFallback { it })
            val used = track.withFallback { if (it == track.id) throw TrackUnavailable() else it }
            assertEquals("youtube/abcdefghijk", used)
            assertFailsWith<SessionExpired> { track.withFallback { if (it == track.id) throw SessionExpired() else it } }
            assertFailsWith<SetupError> { track.withFallback { throw TrackUnavailable() } }
        }
    }
}
