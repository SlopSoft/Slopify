package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlaylistImportTest {
    @Test
    fun distinguishesUnconfiguredGoogleLoginFromMissingServerSupport() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val api = SetupApi()
        var configuredRoute = true
        server.createContext("/me/youtube") { request ->
            val response = """{"state":"disabled","code":"","interval":0,"remaining":0}"""
            request.sendResponseHeaders(if (configuredRoute) 200 else 404, 0)
            request.responseBody.use { it.write(response.encodeToByteArray()) }
        }
        server.start()
        try {
            val endpoint = setupEndpoint("http://127.0.0.1:${server.address.port}")
            runBlocking {
                assertEquals("disabled", api.session(endpoint, "token").musicLogin("status", google = true).state)
                configuredRoute = false
                assertEquals("unsupported", api.session(endpoint, "token").musicLogin("status", google = true).state)
            }
        } finally {
            api.close()
            server.stop(0)
        }
    }

    @Test
    fun keepsOrderAndSkipsMissingAndDuplicateRecordings() {
        val added = mutableListOf<Long>()
        val source = ProviderPlaylists(emptyList(), listOf(7, 3, 7, 4, 5, 2).map { RecordingRef("yandex/$it-1") }, 1)
        val count =
            runBlocking {
                importPlaylist(
                    source,
                    resolve = {
                        when (it.path) {
                            "yandex/3-1" -> throw TrackUnavailable()
                            "yandex/5-1" -> throw RecordingError("Unavailable")
                            "yandex/4-1", "yandex/7-1" -> CatalogTrackId(7)
                            else -> CatalogTrackId(2)
                        }
                    },
                    add = { added += it.value },
                    progress = { _, _ -> },
                )
            }
        assertEquals(2, count)
        assertEquals(listOf(7L, 2L), added)
        assertFailsWith<SessionExpired> {
            runBlocking { importPlaylist(source, { throw SessionExpired() }, {}, { _, _ -> }) }
        }
    }

    @Test
    fun readsAllPagesAndAddsTheCatalogTrackInsteadOfTheAlbum() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val api = SetupApi()
        val changes = mutableListOf<String>()
        server.createContext("/") { request ->
            val body = request.requestBody.bufferedReader().readText()
            val result =
                when (request.requestURI.path) {
                    "/me/playlists" -> {
                        if ("page2" in body) {
                            """{"playlists":[],"tracks":["youtube_music/abcdefghijk"],"unavailable":0,"next":""}"""
                        } else {
                            """{"playlists":[],"tracks":[],"unavailable":1,"next":"page2"}"""
                        }
                    }

                    "/library/imports/youtube_music/abcdefghijk" -> {
                        """{"track_id":19,"album":{"id":7,"title":"A","artist":"B","release_year":2026,"has_cover":false}}""" + "\n"
                    }

                    "/playlists" -> {
                        "12"
                    }

                    "/playlists/12" -> {
                        changes += body
                        "12"
                    }

                    else -> {
                        error("Unexpected request")
                    }
                }
            request.sendResponseHeaders(200, 0)
            request.responseBody.use { it.write(result.encodeToByteArray()) }
        }
        server.start()
        try {
            val endpoint = setupEndpoint("http://127.0.0.1:${server.address.port}")
            runBlocking {
                val importer = PlaylistImport(this, api.session(endpoint, "token"), TrackDownloads(), {}, {})
                importer.start(ProviderPlaylist("youtube_music", "PL", "Songs", 2))
                importer.job?.join()
                assertEquals(1, importer.completed)
                assertEquals(listOf("""{"add":"19"}"""), changes)
            }
        } finally {
            api.close()
            server.stop(0)
        }
    }

    @Test
    fun cancellationStopsResolvingAndKeepsAlreadyAddedTracks() {
        val source = ProviderPlaylists(emptyList(), (1..3).map { RecordingRef("yandex/$it-2") }, 0)
        val added = mutableListOf<Long>()
        var attempts = 0
        assertFailsWith<CancellationException> {
            runBlocking {
                importPlaylist(
                    source,
                    resolve = {
                        if (++attempts == 2) throw CancellationException()
                        CatalogTrackId(19)
                    },
                    add = { added += it.value },
                    progress = { _, _ -> },
                )
            }
        }
        assertEquals(2, attempts)
        assertEquals(listOf(19L), added)
    }

    @Test
    fun noPlaylistIsCreatedUntilTheServerReturnsACatalogTrackId() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val api = SetupApi()
        val requests = mutableListOf<String>()
        server.createContext("/") { request ->
            val path = request.requestURI.path
            requests += path
            val result =
                when (path) {
                    "/me/playlists" -> """{"playlists":[],"tracks":["yandex/1-2","yandex/3-2"],"unavailable":0,"next":""}"""
                    "/library/imports/yandex/1-2" -> """{"error":404}""" + "\n"
                    else -> """{"album":{"id":7,"title":"A","artist":"B","release_year":2026,"has_cover":false}}""" + "\n"
                }
            request.sendResponseHeaders(200, 0)
            request.responseBody.use { it.write(result.encodeToByteArray()) }
        }
        server.start()
        try {
            val endpoint = setupEndpoint("http://127.0.0.1:${server.address.port}")
            runBlocking {
                val importer = PlaylistImport(this, api.session(endpoint, "token"), TrackDownloads(), {}, {})
                importer.start(ProviderPlaylist("yandex_music", "3", "Songs", 2))
                importer.job?.join()
                assertEquals(listOf("/me/playlists", "/library/imports/yandex/1-2", "/library/imports/yandex/3-2"), requests)
                assertEquals("Обновите сервер Slopify. Добавлено треков: 0.", importer.message)
            }
        } finally {
            api.close()
            server.stop(0)
        }
    }
}
