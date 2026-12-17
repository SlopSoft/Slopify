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
