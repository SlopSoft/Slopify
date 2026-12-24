package slopsoft.slopify

import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaylistPinsTest {
    private val favorites = Playlist(LIKED, "Мне нравится", "user", emptyList())
    private val first = Playlist(1, "Первый", "user", emptyList())
    private val shared = Playlist(2, "Общий", "friend", listOf("user"))

    private fun withPins(test: suspend CoroutineScope.(AppStorage, AppFile) -> Unit) {
        val root = createTempDirectory("slopify-pins").toFile()
        try {
            val storage = AppStorage(AppFile(root.resolve("data")), AppFile(root.resolve("cache")), DesktopSessionVault)
            runBlocking { test(storage, storage.playlistPinsFile(Url("https://music.example.org"), "user")) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun persistsOrderedPinsAndSeparatesAccountsAndServers() =
        withPins { storage, file ->
            coroutineScope {
                val pins = PlaylistPins(file, this)
                pins.load()
                pins.pin(first)
                pins.pin(shared)
                pins.pin(first)
                pins.move(shared.id, -1)
                pins.move(shared.id, -1)
                pins.move(first.id, 1)
            }
            val pins = PlaylistPins(file, this)
            pins.load()
            assertEquals(listOf(2L, 1L), pins.entries.map { it.id })
            assertEquals(listOf(shared, first, favorites), pins.ordered(listOf(favorites, first, shared)))
            assertTrue(!storage.playlistPinsFile(Url("https://music.example.org"), "other").exists)
            assertTrue(!storage.playlistPinsFile(Url("https://other.example.org"), "user").exists)
        }

    @Test
    fun refreshKeepsFavoritesRenamesSharedAndRemovesDeletedPlaylists() =
        withPins { _, file ->
            val pins =
                coroutineScope {
                    PlaylistPins(file, this).apply {
                        load()
                        pin(first)
                        pin(shared)
                        pin(favorites)
                        move(shared.id, 1)
                        reconcile(listOf(shared.copy(name = "Новое название")))
                    }
                }
            assertNull(pins.error)
            assertEquals(listOf(PinnedPlaylist(LIKED, favorites.name), PinnedPlaylist(2, "Новое название")), pins.entries)
            coroutineScope {
                PlaylistPins(file, this).apply {
                    load()
                    remove(LIKED)
                }
            }
            val restored = PlaylistPins(file, this)
            restored.load()
            assertEquals(listOf(2L), restored.entries.map { it.id })
        }
}
