package slopsoft.slopify

import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SaveTracksTest {
    private val album = LibraryAlbum(1, "Album", "Artist", 2026, false)
    private val first = Song(album, LibraryTrack(1, "First", 1))
    private val second = Song(album, LibraryTrack(2, "Second", 2))

    private fun withStorage(test: suspend CoroutineScope.(AppStorage) -> Unit) {
        val root = createTempDirectory("slopify-save").toFile()
        try {
            val storage = AppStorage(AppFile(root.resolve("data")), AppFile(root.resolve("cache")), DesktopSessionVault)
            runBlocking { withTimeout(5000) { test(storage) } }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun remote() =
        TrackAudio.Remote(Url("https://music.example.org/audio"), "token", 1, "v1") { _, _ -> error("Unexpected range request") }

    @Test
    fun keepsAudioAfterLyricsFailureAndSkipsRepeatedSaves() =
        withStorage { storage ->
            var requests = 0
            var saved = emptyList<DownloadedTrack>()
            var completed = false
            val saves =
                SaveTracks(
                    this,
                    TrackDownloads(),
                    storage.offline,
                    storage.cache,
                    Long::toString,
                    {
                        requests++
                        remote()
                    },
                    { _, write, progress ->
                        write(byteArrayOf(42), 1)
                        progress.update(1, 1)
                    },
                    { throw SetupError("Lyrics unavailable") },
                    { saved = it },
                    { error("Unexpected logout") },
                )
            saves.save(flowOf(first, first), emptySet(), "Artist") { completed = true }.join()
            assertTrue(completed)
            assertNull(saves.error)
            assertEquals(42, File(saved.single().audio.path).readBytes().single().toInt())
            saves.save(flowOf(first), setOf(saved.single().id)).join()
            assertEquals(1, requests)
            assertTrue(saves.saving.isEmpty())
        }

    @Test
    fun sharesSlotsWithImportsAndReleasesThemOnCancellation() =
        withStorage { storage ->
            val slots = TrackDownloads()
            val started = CompletableDeferred<Unit>()
            val importing = CompletableDeferred<Unit>()
            val importer =
                launch {
                    slots.downloadOne {
                        importing.complete(Unit)
                        awaitCancellation()
                    }
                }
            importing.await()
            val saves =
                SaveTracks(
                    this,
                    slots,
                    storage.offline,
                    storage.cache,
                    Long::toString,
                    { remote() },
                    { _, write, _ ->
                        write(byteArrayOf(42), 1)
                        started.complete(Unit)
                        awaitCancellation()
                    },
                    { null },
                    {},
                    { error("Unexpected logout") },
                )
            val pending = saves.save(flowOf(first, second), emptySet())
            started.await()
            assertEquals(listOf(1L), saves.saving.map { it.id })
            pending.cancelAndJoin()
            assertTrue(saves.saving.isEmpty())
            assertNull(saves.error)
            assertTrue(storage.offline.downloads().isEmpty())
            slots.downloadOne { importer.cancelAndJoin() }
        }

    @Test
    fun expiresSessionAfterPublishingSavedAudioIfLyricsRequestIsUnauthorized() =
        withStorage { storage ->
            var expired = false
            var saved = emptyList<DownloadedTrack>()
            val saves =
                SaveTracks(
                    this,
                    TrackDownloads(),
                    storage.offline,
                    storage.cache,
                    Long::toString,
                    { remote() },
                    { _, write, _ -> write(byteArrayOf(42), 1) },
                    { throw SessionExpired() },
                    { saved = it },
                    { expired = true },
                )
            saves.save(flowOf(first), emptySet()).join()
            assertTrue(expired)
            assertEquals(first.track.id, saved.single().track.id)
            assertTrue(saves.saving.isEmpty())
            assertNull(saves.error)
        }
}
