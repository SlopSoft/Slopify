package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun importReportsBytesBeforeTheServerFinishes() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val api = SetupApi()
        val received = CountDownLatch(1)
        val track = onlineResults(response).items.last()
        server.createContext("/library/imports/${track.id}") { request ->
            request.responseHeaders.add("Content-Type", "application/x-ndjson")
            request.sendResponseHeaders(200, 0)
            request.responseBody.bufferedWriter().use { writer ->
                writer.appendLine("""{"received":1024,"total":4096,"processing":false}""")
                writer.flush()
                if (received.await(5, TimeUnit.SECONDS)) {
                    writer.appendLine("""{"received":2048,"total":0,"processing":false}""")
                    writer.appendLine("""{"received":0,"total":0,"processing":true}""")
                    writer.appendLine("""{"album":{"id":7,"title":"A","artist":"B","release_year":2026,"has_cover":false}}""")
                }
            }
        }
        server.start()
        try {
            val updates = mutableListOf<ImportProgress>()
            val endpoint = setupEndpoint("http://127.0.0.1:${server.address.port}")
            val result =
                runBlocking {
                    api.importTrack(endpoint, "token", track) {
                        updates += it
                        if (it.fraction == 0.25f) received.countDown()
                    }
                }
            assertEquals(7L, result.id)
            assertEquals(listOf("Подготовка загрузки", "25 %", "2 КиБ", "Обработка аудио"), updates.map { it.label })
        } finally {
            api.close()
            server.stop(0)
        }
    }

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
                    assertEquals(it, state.adding)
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
