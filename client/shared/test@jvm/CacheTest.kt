package slopsoft.slopify

import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.RandomAccessFile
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
    fun fullCoverCacheEvictsOldestFilesFirst() =
        withStorage { cache, root ->
            val dir = root.resolve("cache/covers").apply { mkdirs() }
            val files =
                List(16) { index ->
                    dir.resolve("$index.cover").apply {
                        RandomAccessFile(this, "rw").use { it.setLength(4L * 1024 * 1024) }
                        assertTrue(setLastModified((index + 1) * 1000L))
                    }
                }
            cache.albumCover(endpoint, "user", 1) { cover }
            assertTrue(!files.first().exists())
            assertTrue(files.last().exists())
            assertTrue(cache.cacheSize.first().covers <= 64L * 1024 * 1024)
            assertContentEquals(cover, cache.albumCover(endpoint, "user", 1) { error("Unexpected request") })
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
