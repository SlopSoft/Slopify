package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private const val DEFAULT_CACHE_LIMIT = 1024L * 1024 * 1024
internal val cacheLimits = listOf(128, 256, 512, 1024, 2048, 4096, 8192).map { it * 1024L * 1024 }

internal data class CacheSize(
    val audio: Long,
    val covers: Long,
) {
    val total get() = audio + covers
}

internal class MediaCache(
    private val audioDir: AppFile,
    private val coverDir: AppFile,
    private val cacheSettings: AppFile,
    private val audioMutex: Mutex,
    private val findSavedAudio: (String, TrackAudio.Remote) -> AppFile?,
) {
    private val cacheMutex = Mutex()
    private var cacheBytes: Long? = null
    private var pendingAudio: Pair<String, Long>? = null
    var coverGeneration by mutableLongStateOf(0L)
        private set
    private val cacheChanges = MutableStateFlow(0L)
    var limit by mutableLongStateOf(DEFAULT_CACHE_LIMIT)
        private set

    private fun audioFiles() = audioDir.children().filter { it.name.endsWith(".mp3") && !it.name.startsWith("preview-") }

    private fun coverFiles() = coverDir.children().filter { it.name.endsWith(".cover") }

    val size =
        cacheChanges.map {
            withContext(Dispatchers.IO) {
                CacheSize(audioFiles().sumOf(AppFile::size), coverFiles().sumOf(AppFile::size))
            }
        }

    suspend fun clear() =
        withContext(Dispatchers.IO) {
            audioMutex.withLock {
                cacheMutex.withLock {
                    coverGeneration++
                    cacheBytes = null
                    try {
                        var failed = false
                        for (file in audioFiles() + coverFiles()) {
                            if (!file.delete() && file.exists) failed = true
                        }
                        check(!failed) { "Could not clear cache" }
                    } finally {
                        cacheChanges.update { it + 1 }
                    }
                }
            }
        }

    suspend fun albumCover(
        endpoint: Url,
        username: String,
        albumId: Long,
        revision: Long = 0,
        load: suspend () -> ByteArray?,
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            val key = coverDir.hash("$endpoint\n$username\n$albumId" + if (revision == 0L) "" else "\n$revision")
            val file = coverDir.resolve("$key.cover")
            val generation =
                cacheMutex.withLock {
                    if (file.size in 1..MAX_COVER_BYTES.toLong() &&
                        Clock.System.now().toEpochMilliseconds() - file.modified < 7.days.inWholeMilliseconds
                    ) {
                        runCatching { file.readBytes() }.getOrNull()?.let { return@withContext it }
                    }
                    coverGeneration
                }
            val bytes = load() ?: return@withContext null
            if (bytes.size !in 1..MAX_COVER_BYTES) return@withContext bytes
            cacheMutex.withLock {
                // A request started before a manual clear must not repopulate the cache.
                if (generation != coverGeneration) return@withLock
                try {
                    val used = makeRoom(bytes.size.toLong(), file) ?: return@withLock
                    file.write { write -> write(bytes, bytes.size) }
                    cacheBytes = used + bytes.size
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed cache write must not hide a downloaded cover.
                    cacheBytes = null
                } finally {
                    cacheChanges.update { it + 1 }
                }
            }
            bytes
        }

    // Called under cacheMutex. Only rescan on pressure, when changing the limit, or
    // after an audio transfer. The OS may have removed files since the last count.
    private fun makeRoom(
        incoming: Long,
        replacing: AppFile? = null,
    ): Long? {
        val pending = pendingAudio
        val available = limit - (pending?.second ?: 0L) - incoming
        if (available < 0) return null
        if (replacing != null) {
            val estimate = cacheBytes?.minus(replacing.size)
            if (estimate != null && estimate <= available) return estimate
        }
        val files = (audioFiles() + coverFiles()).filterNot { it.name == replacing?.name || it.name == pending?.first }
        var used = files.sumOf(AppFile::size)
        if (used > available) {
            for (file in files.sortedBy(AppFile::modified)) {
                val size = file.size
                if (file.delete()) used -= size
                if (used <= available) break
            }
            cacheChanges.update { it + 1 }
        }
        cacheBytes = used + (replacing?.size ?: 0L)
        return used.takeIf { it <= available }
    }

    suspend fun cached(
        id: String,
        audio: TrackAudio.Remote,
    ): TrackAudio.Local? =
        withContext(Dispatchers.IO) {
            val file = findCache(id, audio) ?: findSavedAudio(id, audio)
            file?.let { TrackAudio.Local(it.absolutePath) }
        }

    suspend fun saveLimit(bytes: Long) {
        require(bytes in cacheLimits)
        withContext(Dispatchers.IO) {
            audioMutex.withLock {
                cacheMutex.withLock {
                    cacheSettings.writeText(buildJsonObject { put("totalBytes", bytes) }.toString())
                    limit = bytes
                    checkNotNull(makeRoom(0)) { "Could not reduce cache" }
                }
            }
        }
    }

    suspend fun store(
        id: String,
        audio: TrackAudio.Remote,
        download: suspend ((ByteArray, Int) -> Unit) -> Unit,
    ) {
        if (audio.revision == null) return
        withContext(Dispatchers.IO) {
            audioMutex.withLock {
                if (audio.size > limit) return@withLock
                val existing = findCache(id, audio) ?: findSavedAudio(id, audio)
                if (existing != null) {
                    audio.cachedFile = existing
                    return@withLock
                }
                val target = cacheFile(id, audio)
                // Reserve the space without blocking cover requests on a network download.
                cacheMutex.withLock {
                    cacheBytes = makeRoom(audio.size, target) ?: return@withContext
                    pendingAudio = target.name to audio.size
                }
                try {
                    target.write(download)
                    audio.cachedFile = target
                } finally {
                    withContext(NonCancellable) {
                        cacheMutex.withLock {
                            pendingAudio = null
                            cacheBytes = null
                            cacheChanges.update { it + 1 }
                        }
                    }
                }
            }
        }
    }

    suspend fun loadLimit() {
        withContext(Dispatchers.IO) {
            audioMutex.withLock {
                cacheMutex.withLock {
                    val values = readStorageJson(cacheSettings)
                    val saved = (values.string("totalBytes") ?: values.string("audioBytes"))?.toLongOrNull()
                    limit = saved?.takeIf { it in cacheLimits } ?: DEFAULT_CACHE_LIMIT
                    makeRoom(0)
                }
            }
        }
    }

    // The caller holds audioMutex while checking the offline copy and copying the cached file.
    suspend fun copyAudio(
        id: String,
        audio: TrackAudio.Remote,
        target: AppFile,
    ): Boolean =
        cacheMutex.withLock copy@{
            val existing = findCache(id, audio) ?: return@copy false
            target.copyFrom(existing)
            true
        }

    private fun findCache(
        id: String,
        audio: TrackAudio.Remote,
    ): AppFile? =
        audio.revision?.let {
            cacheFile(id, audio).takeIf { it.exists && it.size == audio.size }?.also { it.touch() }
        }

    private fun cacheFile(
        id: String,
        audio: TrackAudio.Remote,
    ): AppFile = audioDir.resolve("$id-${audioDir.hash(audio.revision.orEmpty())}.mp3")
}
