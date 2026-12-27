package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class CatalogApiTest {
    @Test
    fun legacyAndGuestCreditsAreConsistentAcrossAllSongRoutes() {
        val album = """{"id":1,"title":"Album","artist":"Group","release_year":2026,"has_cover":false}"""
        val single = """{"id":2,"title":"Song","track_number":1,"album":$album}"""
        val guest = """{"id":3,"title":"Duet","track_number":2,"artists":["Group","Guest"],"album":$album}"""
        val routes = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val setup = SetupApi()
        server.createContext("/") { exchange ->
            exchange.use {
                val path = exchange.requestURI.path
                routes.add("${exchange.requestMethod} $path")
                val body = if (path == "/library/albums") "[$album]" else "[$single,$guest]"
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write(body.encodeToByteArray())
            }
        }
        server.start()
        try {
            val api = setup.session(setupEndpoint("http://127.0.0.1:${server.address.port}"), "token")
            runBlocking {
                val release = LibraryAlbum(1, "Album", "Group", 2026, false)
                val songs =
                    listOf(
                        Song(release, LibraryTrack(2, "Song", 1)),
                        Song(release, LibraryTrack(3, "Duet", 2, artists = listOf("Group", "Guest"))),
                    )
                assertEquals(listOf(release), api.albums())
                assertEquals(songs.map { it.track }, api.tracks(1))
                assertEquals(songs, api.wave())
                assertEquals(songs, api.playlistApi.playlistTracks(8))
                assertEquals(songs, api.playlistApi.likedSongs())
                assertEquals(songs, api.search.library("Group"))
                assertEquals(songs, api.transferQueue(JsonArray(listOf(JsonPrimitive(2), JsonPrimitive(3)))))
            }
            assertEquals(
                listOf(
                    "GET /library/albums",
                    "GET /library/albums/1/tracks",
                    "GET /library/wave",
                    "GET /playlists/8",
                    "GET /me/liked",
                    "POST /library/search",
                    "POST /player/queue",
                ),
                routes,
            )
        } finally {
            setup.close()
            server.stop(0)
        }
    }

    @Test
    fun playlistCommandsKeepTheOriginalWireFormat() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val setup = SetupApi()
        val requests = mutableListOf<String>()
        server.createContext("/") { exchange ->
            exchange.use {
                val path = exchange.requestURI.path
                requests.add("${exchange.requestMethod} $path " + exchange.requestBody.bufferedReader().readText())
                if (path == "/playlists") {
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write("7".encodeToByteArray())
                } else {
                    exchange.sendResponseHeaders(204, -1)
                }
            }
        }
        server.start()
        try {
            val api = setup.session(setupEndpoint("http://127.0.0.1:${server.address.port}"), "token").playlistApi
            runBlocking {
                val id = api.change(PlaylistCommand.Create("Mix"))
                assertEquals(7L, id)
                api.change(PlaylistCommand.Rename(id, "New"))
                api.change(PlaylistCommand.Invite(id, "bob"))
                api.change(PlaylistCommand.Add(id, 3))
                api.change(PlaylistCommand.Move(id, 3, up = true))
                api.change(PlaylistCommand.Move(id, 3, up = false))
                api.change(PlaylistCommand.Remove(id, 3))
                api.change(PlaylistCommand.Revoke(id, "bob"))
                api.change(PlaylistCommand.Delete(id))
            }
            assertEquals(
                listOf(
                    """POST /playlists {"name":"Mix"}""",
                    """POST /playlists/7 {"rename":"New"}""",
                    """POST /playlists/7 {"invite":"bob"}""",
                    """POST /playlists/7 {"add":"3"}""",
                    """POST /playlists/7 {"up":"3"}""",
                    """POST /playlists/7 {"down":"3"}""",
                    """POST /playlists/7 {"remove":"3"}""",
                    """POST /playlists/7 {"revoke":"bob"}""",
                    """POST /playlists/7 {"delete":""}""",
                ),
                requests,
            )
        } finally {
            setup.close()
            server.stop(0)
        }
    }
}
