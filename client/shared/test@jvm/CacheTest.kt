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
            runBlocking { test(storage(root), root) }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun storage(root: File) = AppStorage(AppFile(root.resolve("data")), AppFile(root.resolve("cache")), DesktopSessionVault)

    @Test
    fun sharedLimitPersistsAndShrinkingItEvictsOldestFiles() =
        withStorage { settings, root ->
            val mib = 1024L * 1024
            settings.loadPlaybackSettings()
            assertEquals(1024 * mib, settings.cacheLimit)
            val dir = root.resolve("cache/audio").apply { mkdirs() }
            val oldest = dir.resolve("old.mp3")
            val recent = dir.resolve("recent.mp3")
            for (file in listOf(oldest, recent)) RandomAccessFile(file, "rw").use { it.setLength(80 * mib) }
            assertTrue(oldest.setLastModified(1000L))
            val preview = dir.resolve("preview-current.mp3").apply { writeText("playing") }
            settings.albumCover(endpoint, "user", 1) { cover }
            settings.saveCacheLimit(128 * mib)
            assertEquals(CacheSize(80 * mib, cover.size.toLong()), settings.cacheSize.first())
            assertTrue(recent.exists() && !oldest.exists())
            assertEquals("playing", preview.readText())
            val restored = storage(root)
            restored.loadPlaybackSettings()
            assertEquals(128 * mib, restored.cacheLimit)
            restored.saveCacheLimit(8 * 1024 * mib)
            settings.loadPlaybackSettings()
            assertEquals(8 * 1024 * mib, settings.cacheLimit)
            root.resolve("data/cache-settings.json").writeText("""{"audioBytes":268435456}""")
            settings.loadPlaybackSettings()
            assertEquals(256 * mib, settings.cacheLimit)
            root.resolve("data/cache-settings.json").writeText("""{"totalBytes":-1}""")
            settings.loadPlaybackSettings()
            assertEquals(1024 * mib, settings.cacheLimit)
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
                            cacheId = "$id",
                            load = { _, _ ->
                                loads++
                                TrackAudio.Remote(url, "token", payload.size.toLong(), "revision") { _, _ -> byteArrayOf(42) }
                            },
                            cache = { storage.cache("$id", it, api) },
                        )
                    }
                player.start(songs, 2)
                val entries = player.bufferTracks.map { BufferedTrack(it, storage) }
                val active = entries.first().audio() as TrackAudio.Remote
                for (entry in entries) entry.prefetch()
                server.stop(0)
                assertEquals(listOf("/3", "/4", "/2"), requests)
                assertEquals(3L * payload.size, storage.cacheSize.first().audio)
                for (entry in entries) {
                    val local = entry.audio() as TrackAudio.Local
                    assertContentEquals(payload, File(local.path).readBytes())
                }
                assertEquals(3, loads)
                assertContentEquals(payload.copyOfRange(120_000, 120_010), active.readBuffered(120_000, 10))
                storage.clearCache()
                assertEquals(active, entries.first().audio())
                assertContentEquals(byteArrayOf(42), active.readBuffered(0, 1))
            } finally {
                server.stop(0)
                setup.close()
            }
        }

    @Test
    fun keepsLyricsOnlyWithDownloads() =
        withStorage { settings, root ->
            val text = """{"duration":120,"synced":false,"text":"Verse"}"""
            assertEquals(text, settings.lyrics("one") { text })
            assertNull(settings.lyrics("one"))
            val downloads = root.resolve("data/downloads")
            downloads.mkdirs()
            downloads.resolve("one.json").writeText("{}")
            assertEquals(text, settings.lyrics("one") { text })
            assertEquals(text, storage(root).lyrics("one") { error("Offline") })
            settings.removeDownload("one")
            assertNull(settings.lyrics("one"))
        }

    @Test
    fun lyricsPreferencesDefaultToCenteredAndSurviveRestart() =
        withStorage { storage, root ->
            storage.loadPlaybackSettings()
            assertEquals(LyricsPreferences(100, true), storage.settings.lyricsPreferences)
            storage.settings.saveLyricsPreferences(LyricsPreferences(130, false))
            storage.settings.saveCrossfade(3)
            val restored = storage(root)
            restored.loadPlaybackSettings()
            assertEquals(LyricsPreferences(130, false), restored.settings.lyricsPreferences)
            root.resolve("data/lyrics-settings.json").writeText("""{"fontPercent":999,"centered":"invalid"}""")
            restored.loadPlaybackSettings()
            assertEquals(LyricsPreferences(100, true), restored.settings.lyricsPreferences)
            assertEquals(3, restored.settings.crossfadeSeconds)
        }

    @Test
    fun restoresLocalCrossfadeAndRejectsInvalidDurations() =
        withStorage { storage, root ->
            storage.loadPlaybackSettings()
            assertEquals(1, storage.settings.crossfadeSeconds)
            storage.settings.saveCrossfade(0)
            val restored = storage(root)
            restored.loadPlaybackSettings()
            assertEquals(0, restored.settings.crossfadeSeconds)
            root.resolve("data/playback.json").writeText("""{"crossfadeSeconds":99}""")
            restored.loadPlaybackSettings()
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
                    storage.save("$id", album, track, audio, api, DownloadProgress())
                }
                val downloads = storage.downloads()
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
        withStorage { cache, root ->
            cache.albumCover(endpoint, "user", 1) { cover }
            val reopened = storage(root)
            assertContentEquals(cover, reopened.albumCover(endpoint, "user", 1) { error("Unexpected request") })
            assertNull(reopened.albumCover(endpoint, "other", 1) { null })
            assertNull(reopened.albumCover(endpoint, "user", 2) { null })
            assertNull(reopened.albumCover(Url("https://other.example.org/setup"), "user", 1) { null })
            val file = root.resolve("cache/covers").listFiles()!!.single()
            assertTrue(file.setLastModified(1L))
            val updated = byteArrayOf(4, 5)
            assertContentEquals(updated, reopened.albumCover(endpoint, "user", 1) { updated })
            assertEquals(CacheSize(0, 2), reopened.cacheSize.first())
        }

    @Test
    fun coversCanExceedFormerLimitAndEvictAnOlderTrack() =
        withStorage { cache, root ->
            val mib = 1024L * 1024
            val dir = root.resolve("cache/covers").apply { mkdirs() }
            repeat(17) { index ->
                RandomAccessFile(dir.resolve("$index.cover"), "rw").use { it.setLength(4 * mib) }
            }
            val track = root.resolve("cache/audio").apply { mkdirs() }.resolve("old.mp3")
            RandomAccessFile(track, "rw").use { it.setLength(60 * mib) }
            assertTrue(track.setLastModified(1000L))
            cache.saveCacheLimit(128 * mib)
            assertEquals(128 * mib, cache.cacheSize.first().total)
            cache.albumCover(endpoint, "user", 1) { cover }
            assertTrue(!track.exists())
            assertEquals(CacheSize(0, 68 * mib + cover.size), cache.cacheSize.first())
            assertContentEquals(cover, cache.albumCover(endpoint, "user", 1) { error("Unexpected request") })
        }

    @Test
    fun audioAndConcurrentCoverWritesShareSpace() =
        withStorage { cache, root ->
            val limit = 128L * 1024 * 1024
            val dir = root.resolve("cache/covers").apply { mkdirs() }
            val oldest = dir.resolve("old.cover").apply { writeBytes(cover) }
            assertTrue(oldest.setLastModified(1000L))
            val track = root.resolve("cache/audio").apply { mkdirs() }.resolve("track.mp3")
            RandomAccessFile(track, "rw").use { it.setLength(limit - cover.size) }
            cache.saveCacheLimit(limit)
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
                    val download = async { cache.cache("new", audio, api) }
                    started.await()
                    assertTrue(!oldest.exists())
                    assertTrue(track.exists())
                    cache.albumCover(endpoint, "user", 1) { cover }
                    finish.countDown()
                    download.await()
                }
                assertEquals(CacheSize(3, 3), cache.cacheSize.first())
            } finally {
                finish.countDown()
                server.stop(0)
                setup.close()
            }
        }

    @Test
    fun clearingRemovesCachedAudioAndCoversOnly() =
        withStorage { cache, root ->
            val audio = root.resolve("cache/audio").apply { mkdirs() }
            val saved = root.resolve("data/downloads").apply { mkdirs() }.resolve("saved.mp3")
            saved.writeText("saved")
            val preview = audio.resolve("preview-playing.mp3")
            preview.writeText("playing")
            audio.resolve("cached.mp3").writeText("audio")
            cache.albumCover(endpoint, "user", 1) { cover }
            assertEquals(CacheSize(5, 3), cache.cacheSize.first())
            cache.clearCache()
            assertEquals(0L, cache.cacheSize.first().total)
            assertEquals("saved", saved.readText())
            assertEquals("playing", preview.readText())
            assertNull(cache.albumCover(endpoint, "user", 1) { null })
        }

    @Test
    fun clearingDuringCoverRequestDoesNotRestoreTheFile() =
        withStorage { cache, _ ->
            kotlinx.coroutines.coroutineScope {
                val started = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val request =
                    async {
                        cache.albumCover(endpoint, "user", 1) {
                            started.complete(Unit)
                            finish.await()
                            cover
                        }
                    }
                started.await()
                cache.clearCache()
                finish.complete(Unit)
                assertContentEquals(cover, request.await())
                assertEquals(0L, cache.cacheSize.first().total)
            }
        }
}
