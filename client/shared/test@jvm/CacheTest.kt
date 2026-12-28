package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CacheTest {
    private val endpoint = Url("https://music.example.org/setup")
    private val cover = byteArrayOf(1, 2, 3)

    private fun withStorage(test: suspend (AppStorage, File) -> Unit) {
        val root = createTempDirectory("slopify-cache").toFile()
        try {
            runBlocking { test(openStorage(root), root) }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun openStorage(root: File) = AppStorage(AppFile(root.resolve("data")), AppFile(root.resolve("cache")), DesktopSessionVault)

    @Test
    fun sharedLimitPersistsAndShrinkingItEvictsOldestFiles() =
        withStorage { storage, root ->
            val mib = 1024L * 1024
            storage.cache.loadLimit()
            assertEquals(1024 * mib, storage.cache.limit)
            val dir = root.resolve("cache/audio").apply { mkdirs() }
            val oldest = dir.resolve("old.mp3")
            val recent = dir.resolve("recent.mp3")
            for (file in listOf(oldest, recent)) RandomAccessFile(file, "rw").use { it.setLength(80 * mib) }
            assertTrue(oldest.setLastModified(1000L))
            val preview = dir.resolve("preview-current.mp3").apply { writeText("playing") }
            storage.cache.albumCover(endpoint, "user", 1) { cover }
            storage.cache.saveLimit(128 * mib)
            assertEquals(CacheSize(80 * mib, cover.size.toLong()), storage.cache.size.first())
            assertTrue(recent.exists() && !oldest.exists())
            assertEquals("playing", preview.readText())
            val restored = openStorage(root)
            restored.cache.loadLimit()
            assertEquals(128 * mib, restored.cache.limit)
            restored.cache.saveLimit(8 * 1024 * mib)
            storage.cache.loadLimit()
            assertEquals(8 * 1024 * mib, storage.cache.limit)
            root.resolve("data/cache-settings.json").writeText("""{"audioBytes":268435456}""")
            storage.cache.loadLimit()
            assertEquals(256 * mib, storage.cache.limit)
            root.resolve("data/cache-settings.json").writeText("""{"totalBytes":-1}""")
            storage.cache.loadLimit()
            assertEquals(1024 * mib, storage.cache.limit)
        }

    @Test
    fun fullQueueBufferSurvivesServerDisconnectAndFallsBackAfterEviction() =
        withStorage { storage, _ ->
            val setup = SetupApi()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val payload = ByteArray(150_000) { it.toByte() }
            val requests = mutableListOf<String>()
            server.createContext("/") { exchange ->
                requests.add(exchange.requestURI.path)
                exchange.responseHeaders.add("ETag", "revision")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            server.start()
            val api = setup.session(setupEndpoint("http://127.0.0.1:${server.address.port}"), "token")
            try {
                val player = PlayerState()
                var loads = 0
                val songs =
                    (1..5).map { id ->
                        val url = Url("http://127.0.0.1:${server.address.port}/$id")
                        PlayerTrack(
                            "$id",
                            "",
                            "",
                            source =
                                TrackSource.Library(
                                    "$id",
                                    open = {
                                        loads++
                                        TrackAudio.Remote(url, "token", payload.size.toLong(), "revision") { _, _ -> byteArrayOf(42) }
                                    },
                                    store = { storage.cache.store("$id", it) { write -> api.download(it, write) } },
                                ),
                        )
                    }
                player.start(songs, 2)
                val entries = player.bufferTracks.map { BufferedTrack(it.source as TrackSource.Library, storage.cache) }
                val active = entries.first().audio() as TrackAudio.Remote
                for (entry in entries) entry.prefetch()
                server.stop(0)
                assertEquals(listOf("/3", "/4", "/2"), requests)
                assertEquals(
                    3L * payload.size,
                    storage.cache.size
                        .first()
                        .audio,
                )
                for (entry in entries) {
                    val local = entry.audio() as TrackAudio.Local
                    assertContentEquals(payload, File(local.path).readBytes())
                }
                assertEquals(3, loads)
                assertContentEquals(payload.copyOfRange(120_000, 120_010), active.readBuffered(120_000, 10))
                storage.cache.clear()
                assertEquals(active, entries.first().audio())
                assertContentEquals(byteArrayOf(42), active.readBuffered(0, 1))
            } finally {
                server.stop(0)
                setup.close()
            }
        }

    @Test
    fun keepsLyricsOnlyWithDownloads() =
        withStorage { storage, root ->
            val text = """{"duration":120,"synced":false,"text":"Verse"}"""
            assertEquals(text, storage.offline.lyrics("one") { text })
            assertNull(storage.offline.lyrics("one"))
            val downloads = root.resolve("data/downloads")
            downloads.mkdirs()
            downloads.resolve("one.json").writeText("{}")
            assertEquals(text, storage.offline.lyrics("one") { text })
            assertEquals(text, openStorage(root).offline.lyrics("one") { error("Offline") })
            storage.offline.removeDownload("one")
            assertNull(storage.offline.lyrics("one"))
        }

    @Test
    fun lyricsPreferencesDefaultToCenteredAndSurviveRestart() =
        withStorage { storage, root ->
            storage.settings.loadPlaybackSettings()
            assertEquals(LyricsPreferences(100, true), storage.settings.lyricsPreferences)
            storage.settings.saveLyricsPreferences(LyricsPreferences(130, false))
            storage.settings.saveCrossfade(3)
            val restored = openStorage(root)
            restored.settings.loadPlaybackSettings()
            assertEquals(LyricsPreferences(130, false), restored.settings.lyricsPreferences)
            root.resolve("data/lyrics-settings.json").writeText("""{"fontPercent":999,"centered":"invalid"}""")
            restored.settings.loadPlaybackSettings()
            assertEquals(LyricsPreferences(100, true), restored.settings.lyricsPreferences)
            assertEquals(3, restored.settings.crossfadeSeconds)
        }

    @Test
    fun restoresLocalCrossfadeAndRejectsInvalidDurations() =
        withStorage { storage, root ->
            storage.settings.loadPlaybackSettings()
            assertEquals(1, storage.settings.crossfadeSeconds)
            storage.settings.saveCrossfade(0)
            val restored = openStorage(root)
            restored.settings.loadPlaybackSettings()
            assertEquals(0, restored.settings.crossfadeSeconds)
            root.resolve("data/playback.json").writeText("""{"crossfadeSeconds":99}""")
            restored.settings.loadPlaybackSettings()
            assertEquals(1, restored.settings.crossfadeSeconds)
        }

    @Test
    fun twoOfflineTransfersCanReceiveAudioAtOnce() =
        withStorage { storage, root ->
            val setup = SetupApi()
            val workers = Executors.newFixedThreadPool(2)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val started = CountDownLatch(2)
            server.executor = workers
            server.createContext("/") { request ->
                started.countDown()
                val status = if (started.await(5, TimeUnit.SECONDS)) 200 else 503
                request.sendResponseHeaders(status, 1)
                request.responseBody.use {
                    it.write(
                        request.requestURI.path
                            .last()
                            .code,
                    )
                }
            }
            server.start()
            val api = setup.session(setupEndpoint("http://127.0.0.1:${server.address.port}"), "token")
            try {
                val album = LibraryAlbum(1, "Album", "Artist", 2026, false)
                TrackDownloads().collect(flowOf(1, 2)) { id ->
                    val url = Url("http://127.0.0.1:${server.address.port}/$id")
                    val audio = TrackAudio.Remote(url, "token", 1, null) { _, _ -> error("Unexpected range request") }
                    val artists = if (id == 2) listOf("Artist", "Guest, Jr.") else emptyList()
                    val track = LibraryTrack(id.toLong(), "Track $id", id, artists = artists)
                    storage.offline.save("$id", album, track, audio, storage.cache::copyAudio) { write ->
                        api.download(audio, write, DownloadProgress())
                    }
                }
                val downloads = storage.offline.downloads()
                assertEquals(listOf("1", "2"), downloads.map { it.id })
                assertEquals(listOf("Artist"), downloads.map { it.artist }.distinct())
                assertEquals(listOf("Artist", "Guest, Jr."), downloads.last().track.artists)
                for (id in 1..2) assertEquals("$id", root.resolve("data/downloads/$id.mp3").readText())
            } finally {
                server.stop(0)
                workers.shutdownNow()
                setup.close()
            }
        }

    @Test
    fun coversPersistAndAreScopedToServerUserAndAlbum() =
        withStorage { storage, root ->
            storage.cache.albumCover(endpoint, "user", 1) { cover }
            val reopened = openStorage(root)
            assertContentEquals(cover, reopened.cache.albumCover(endpoint, "user", 1) { error("Unexpected request") })
            assertNull(reopened.cache.albumCover(endpoint, "other", 1) { null })
            assertNull(reopened.cache.albumCover(endpoint, "user", 2) { null })
            assertNull(reopened.cache.albumCover(Url("https://other.example.org/setup"), "user", 1) { null })
            val file = root.resolve("cache/covers").listFiles()!!.single()
            assertTrue(file.setLastModified(1L))
            val updated = byteArrayOf(4, 5)
            assertContentEquals(updated, reopened.cache.albumCover(endpoint, "user", 1) { updated })
            assertEquals(CacheSize(0, 2), reopened.cache.size.first())
        }

    @Test
    fun coversCanExceedFormerLimitAndEvictAnOlderTrack() =
        withStorage { storage, root ->
            val mib = 1024L * 1024
            val dir = root.resolve("cache/covers").apply { mkdirs() }
            repeat(17) { index ->
                RandomAccessFile(dir.resolve("$index.cover"), "rw").use { it.setLength(4 * mib) }
            }
            val track = root.resolve("cache/audio").apply { mkdirs() }.resolve("old.mp3")
            RandomAccessFile(track, "rw").use { it.setLength(60 * mib) }
            assertTrue(track.setLastModified(1000L))
            storage.cache.saveLimit(128 * mib)
            assertEquals(
                128 * mib,
                storage.cache.size
                    .first()
                    .total,
            )
            storage.cache.albumCover(endpoint, "user", 1) { cover }
            assertTrue(!track.exists())
            assertEquals(CacheSize(0, 68 * mib + cover.size), storage.cache.size.first())
            assertContentEquals(cover, storage.cache.albumCover(endpoint, "user", 1) { error("Unexpected request") })
        }

    @Test
    fun audioAndConcurrentCoverWritesShareSpace() =
        withStorage { storage, root ->
            val limit = 128L * 1024 * 1024
            val dir = root.resolve("cache/covers").apply { mkdirs() }
            val oldest = dir.resolve("old.cover").apply { writeBytes(cover) }
            assertTrue(oldest.setLastModified(1000L))
            val track = root.resolve("cache/audio").apply { mkdirs() }.resolve("track.mp3")
            RandomAccessFile(track, "rw").use { it.setLength(limit - cover.size) }
            storage.cache.saveLimit(limit)
            val setup = SetupApi()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val started = CompletableDeferred<Unit>()
            val finish = CountDownLatch(1)
            server.createContext("/") { exchange ->
                started.complete(Unit)
                exchange.responseHeaders.add("ETag", "revision")
                exchange.sendResponseHeaders(if (finish.await(5, TimeUnit.SECONDS)) 200 else 503, 3)
                exchange.responseBody.use { it.write(cover) }
            }
            server.start()
            val api = setup.session(setupEndpoint("http://127.0.0.1:${server.address.port}"), "token")
            try {
                val url = Url("http://127.0.0.1:${server.address.port}/")
                val audio = TrackAudio.Remote(url, "token", 3, "revision") { _, _ -> error("Unexpected range request") }
                kotlinx.coroutines.coroutineScope {
                    val download = async { storage.cache.store("new", audio) { write -> api.download(audio, write) } }
                    started.await()
                    assertTrue(!oldest.exists())
                    assertTrue(track.exists())
                    storage.cache.albumCover(endpoint, "user", 1) { cover }
                    finish.countDown()
                    download.await()
                }
                assertEquals(CacheSize(3, 3), storage.cache.size.first())
            } finally {
                finish.countDown()
                server.stop(0)
                setup.close()
            }
        }

    @Test
    fun clearingRemovesCachedAudioAndCoversOnly() =
        withStorage { storage, root ->
            val audio = root.resolve("cache/audio").apply { mkdirs() }
            val saved = root.resolve("data/downloads").apply { mkdirs() }.resolve("saved.mp3")
            saved.writeText("saved")
            val preview = audio.resolve("preview-playing.mp3")
            preview.writeText("playing")
            audio.resolve("cached.mp3").writeText("audio")
            storage.cache.albumCover(endpoint, "user", 1) { cover }
            assertEquals(CacheSize(5, 3), storage.cache.size.first())
            storage.cache.clear()
            assertEquals(
                0L,
                storage.cache.size
                    .first()
                    .total,
            )
            assertEquals("saved", saved.readText())
            assertEquals("playing", preview.readText())
            assertNull(storage.cache.albumCover(endpoint, "user", 1) { null })
        }

    @Test
    fun clearingDuringCoverRequestDoesNotRestoreTheFile() =
        withStorage { storage, _ ->
            kotlinx.coroutines.coroutineScope {
                val started = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val request =
                    async {
                        storage.cache.albumCover(endpoint, "user", 1) {
                            started.complete(Unit)
                            finish.await()
                            cover
                        }
                    }
                started.await()
                storage.cache.clear()
                finish.complete(Unit)
                assertContentEquals(cover, request.await())
                assertEquals(
                    0L,
                    storage.cache.size
                        .first()
                        .total,
                )
            }
        }

    @Test
    fun legacyDownloadMatchesOnlyItsAccountSizeAndRevision() =
        withStorage { storage, root ->
            val dir = root.resolve("data/downloads").apply { mkdirs() }
            val id = AppFile(dir).hash("$endpoint\nuser\n7")
            dir.resolve("$id.mp3").writeBytes(cover)
            dir.resolve("$id.json").writeText(
                """{"trackId":7,"track":"Song","number":1,"album":"Album","artist":"Artist","size":3,"revision":"v1"}""",
            )
            val saved = storage.offline.downloads().single()
            assertEquals(7L, saved.track.id)
            assertNull(saved.albumId)

            fun audio(
                revision: String?,
                size: Long = 3,
            ) = TrackAudio.Remote(endpoint, "token", size, revision) { _, _ -> error("Offline") }
            assertEquals(saved.audio, storage.cache.cached(storage.trackId(endpoint, "user", 7), audio("v1")))
            assertNull(storage.cache.cached(storage.trackId(endpoint, "other", 7), audio("v1")))
            assertNull(storage.cache.cached(storage.trackId(Url("https://other.example.org"), "user", 7), audio("v1")))
            assertNull(storage.cache.cached(id, audio("v2")))
            assertNull(storage.cache.cached(id, audio(null)))
            assertNull(storage.cache.cached(id, audio("v1", 4)))
        }

    @Test
    fun clearingCacheDuringSavePreservesBothCopiedAndIncomingTracks() =
        withStorage { storage, root ->
            val album = LibraryAlbum(1, "Album", "Artist", 2026, false)
            val audio = TrackAudio.Remote(endpoint, "token", 3, "v1") { _, _ -> error("Offline") }
            storage.cache.store("one", audio) { write -> write(cover, cover.size) }
            storage.offline.save("one", album, LibraryTrack(1, "First", 1), audio, storage.cache::copyAudio) { error("Expected cache hit") }
            val preview = storage.previews.create()
            storage.previews.load(preview) { write -> write(cover, cover.size) }
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            kotlinx.coroutines.withTimeout(5000) {
                val save =
                    async {
                        storage.offline.save("two", album, LibraryTrack(2, "Second", 2), audio, storage.cache::copyAudio) { write ->
                            started.complete(Unit)
                            finish.await()
                            write(cover, cover.size)
                        }
                    }
                started.await()
                storage.cache.clear()
                assertEquals(
                    0L,
                    storage.cache.size
                        .first()
                        .total,
                )
                assertEquals(
                    "one",
                    storage.offline
                        .downloads()
                        .single()
                        .id,
                )
                assertContentEquals(cover, preview.readBytes())
                finish.complete(Unit)
                save.await()
            }
            val offline = openStorage(root).offline
            assertEquals(listOf("one", "two"), offline.downloads().map { it.id })
            for (saved in offline.downloads()) {
                assertContentEquals(cover, File(saved.audio.path).readBytes())
                offline.removeDownload(saved.id)
            }
            assertTrue(root.resolve("data/downloads").listFiles()!!.isEmpty())
        }
}
