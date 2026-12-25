package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
          {"id":"yandex/3-2","fallback":"youtube_music/abcdefghijk","title":"Song","artist":"Artist","source":"Яндекс Музыка"}
        ]}
        """

    @Test
    fun twoSlotsAreSharedByAlbumIndividualAndOfflineDownloads() {
        runBlocking {
            withTimeout(5000) {
                val slots = TrackDownloads()
                val state = SearchState(this, slots)
                val song = onlineResults(response).items.last()
                val tracks = (1..4).map { song.copy(id = "yandex/$it-2") }
                val started = Channel<String>(Channel.UNLIMITED)
                val gates = tracks.associate { it.id to CompletableDeferred<Unit>() }

                suspend fun download(track: SearchTrack): LibraryAlbum {
                    started.send(track.id)
                    gates.getValue(track.id).await()
                    return LibraryAlbum(1, "Album", "Artist", 2026, false)
                }

                launch { state.importTracks(tracks.take(3), ::download) }
                assertEquals(tracks[0].id, started.receive())
                assertEquals(tracks[1].id, started.receive())
                assertEquals(2, state.progress.size)
                launch { state.importTracks(listOf(tracks[0], tracks[3]), ::download) }
                launch { slots.collect(flowOf("offline")) { started.send(it) } }
                gates.getValue(tracks[1].id).complete(Unit)
                assertEquals(tracks[2].id, started.receive())
                assertEquals(setOf(tracks[0].id, tracks[2].id), state.progress.keys.toSet())
                gates.getValue(tracks[2].id).complete(Unit)
                assertEquals(tracks[3].id, started.receive())
                gates.getValue(tracks[3].id).complete(Unit)
                assertEquals("offline", started.receive())
                gates.getValue(tracks[0].id).complete(Unit)
            }
        }
    }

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
                    api.session(endpoint, "token").importTrack(track) {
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
    fun addingAnAlbumAfterOneTrackImportsOnlyTheRemainingTracks() {
        runBlocking {
            val state = SearchState(this)
            val song = onlineResults(response).items.last()
            val tracks = (1..5).map { song.copy(id = "yandex/$it-2", fallback = null) }
            val album = LibraryAlbum(1, "Album", "Artist", 2026, false)
            val requested = mutableListOf<String>()

            suspend fun add(track: SearchTrack): LibraryAlbum {
                requested += track.id
                return album
            }

            state.importTracks(listOf(tracks[2]), ::add)
            state.importTracks(tracks, ::add)
            state.importTracks(tracks, ::add)
            assertEquals(tracks.map { it.id }.sorted(), requested.sorted())
            assertEquals(tracks.associate { it.id to album }, state.added.toMap())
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
                    assertEquals(it, state.pending[it.id])
                    requested += it.id
                    if (it == tracks[1]) throw TrackUnavailable()
                    album
                }
            }
            assertEquals(tracks.map { it.id }, requested)
            assertEquals(0, state.progress.size)
            assertEquals(0, state.pending.size)
            requested.clear()
            state.importTracks(tracks) {
                requested += it.id
                album
            }
            assertEquals(listOf(tracks[1].id), requested)
            assertEquals(tracks.associate { it.id to album }, state.added.toMap())
            assertEquals(0, state.progress.size)
            assertEquals(0, state.pending.size)
        }
    }

    @Test
    fun albumRetriesBusyAndFailedRequestsWithoutCancellingOtherTracks() {
        runBlocking {
            val state = SearchState(this)
            val song = onlineResults(response).items.last()
            val tracks = (1..4).map { song.copy(id = "youtube_music/abcdefghij$it", fallback = null) }
            val attempts = mutableMapOf<String, Int>()
            val album = LibraryAlbum(1, "Album", "Artist", 2026, false)
            val failure =
                assertFailsWith<SetupError> {
                    state.importTracks(tracks) { track ->
                        val attempt = attempts.getOrElse(track.id) { 0 } + 1
                        attempts[track.id] = attempt
                        if (track == tracks[0]) throw RecordingFetchFailed()
                        if (track == tracks[1] && attempt == 1) throw ImportBusy()
                        album
                    }
                }
            assertEquals("Не удалось скачать треков: 1 из 4.", failure.message)
            assertEquals(listOf(2, 2, 1, 1), tracks.map { attempts[it.id] })
            assertEquals(tracks.drop(1).map { it.id }.toSet(), state.added.keys.toSet())
            assertEquals(0, state.pending.size)
            assertEquals(0, state.progress.size)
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
            assertEquals(0, state.progress.size)
            assertEquals(0, state.pending.size)
        }
    }

    @Test
    fun separatesCollectionsFromTracksAndRejectsUnsafeRoutes() {
        val results = onlineResults(response)
        assertEquals(listOf(SearchKind.Artist, SearchKind.Album, SearchKind.Track), results.items.map { it.kind })
        val song = """{"id":"youtube_music/abcdefghijk","title":"Song","source":"YouTube Music"}"""
        assertEquals(setOf("youtube_music"), onlineResults("""{"unavailable":"","results":[$song]}""").items.single().providers)
        assertFailsWith<IllegalArgumentException> { onlineResults(response.replace("artist/1", "../setup")) }
    }

    @Test
    fun youtubeCollectionsUseTypedBrowseIds() {
        val body = response.replace("artist/1", "artist/UCQB9NNm7dgfuGWzBHI86mVw").replace("album/2", "album/MPREb_nIXBtlD5Ypv")
        assertEquals(listOf(SearchKind.Artist, SearchKind.Album, SearchKind.Track), onlineResults(body).items.map { it.kind })
        val playlist = body.replace("Яндекс Музыка", "YouTube Music").replace("MPREb_nIXBtlD5Ypv", "VLPL5S2j3s2lDU7x3owkkD3S6VJM2F-7FOM3")
        val item = onlineResults(playlist).items[1]
        assertEquals(SearchKind.Album, item.kind)
        assertEquals("Artist · Плейлист артиста · YouTube Music", SearchHit.Online(item).subtitle)
        assertFailsWith<IllegalArgumentException> { onlineResults(playlist.replace("VLPL", "VLPLx")) }
        assertFailsWith<IllegalArgumentException> { onlineResults(body.replace("album/MPRE", "artist/MPRE")) }
        assertFailsWith<IllegalArgumentException> { onlineResults(body.replace("album/MPRE", "album/MPRE../")) }
    }

    @Test
    fun mergedTrackKeepsBothPlatformsWhenUsingFallback() {
        val track = onlineResults(response).items.last()
        assertEquals(setOf("yandex_music", "youtube_music"), track.providers)
        runBlocking {
            track.withFallback { if (it == track.id) throw TrackUnavailable() }
        }
        assertEquals(setOf("yandex_music", "youtube_music"), track.providers)
        assertEquals(setOf("yandex_music"), track.copy(fallback = null).providers)
        assertEquals(setOf("youtube_music"), track.copy(id = "youtube_music/abcdefghijk", fallback = null).providers)
    }

    @Test
    fun onlyRetriesMissingFullAudio() {
        val track = onlineResults(response).items.last()
        runBlocking {
            assertEquals(track.id, track.withFallback { it })
            val used = track.withFallback { if (it == track.id) throw TrackUnavailable() else it }
            assertEquals("youtube_music/abcdefghijk", used)
            assertFailsWith<SessionExpired> { track.withFallback { if (it == track.id) throw SessionExpired() else it } }
            assertFailsWith<SetupError> { track.withFallback { throw TrackUnavailable() } }
        }
    }
}
