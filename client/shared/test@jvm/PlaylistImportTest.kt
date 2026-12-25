package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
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
        val source = ProviderPlaylists(emptyList(), listOf("7", "missing", "7", "alias", "broken", "2"), 1)
        val count =
            runBlocking {
                importPlaylist(
                    source,
                    resolve = {
                        when (it) {
                            "missing" -> throw TrackUnavailable()
                            "broken" -> throw RecordingError("Unavailable")
                            "alias" -> 7L
                            else -> it.toLong()
                        }
                    },
                    add = { added += it },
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
}
