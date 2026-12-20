package slopsoft.slopify

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

private const val DEFAULT_CACHE_LIMIT = 1024L * 1024 * 1024
internal val audioCacheLimits = listOf(128, 256, 512, 1024, 2048, 4096, 8192).map { it * 1024L * 1024 }

private const val COVER_CACHE_LIMIT = 64L * 1024 * 1024

internal data class CacheSize(
    val audio: Long,
    val covers: Long,
) {
    val total get() = audio + covers
}

internal class AppStorage(
    private val dataDir: AppFile,
    cacheDir: AppFile,
    vault: SessionVault,
) {
    val sessions = SessionStore(dataDir.resolve("connection.json"), vault)

    fun deviceFile(
        endpoint: Url,
        username: String,
    ): AppFile = dataDir.resolve("device-${dataDir.hash("$endpoint\n$username")}.txt")

    private val downloadDir = dataDir.resolve("downloads")
    private val audioDir = cacheDir.resolve("audio")
    private val coverDir = cacheDir.resolve("covers")
    private val mutex = Mutex()
    private val coverMutex = Mutex()
    private var coverBytes: Long? = null
    var coverGeneration by mutableLongStateOf(0L)
        private set
    private val cacheChanges = MutableStateFlow(0L)
    private val cacheSettings = dataDir.resolve("cache-settings.json")
    var audioCacheLimit by mutableLongStateOf(DEFAULT_CACHE_LIMIT)
        private set

    private fun audioFiles() = audioDir.children().filter { it.name.endsWith(".mp3") && !it.name.startsWith("preview-") }

    private fun coverFiles() = coverDir.children().filter { it.name.endsWith(".cover") }

    val cacheSize =
        cacheChanges.map {
            withContext(Dispatchers.IO) {
                CacheSize(audioFiles().sumOf(AppFile::size), coverFiles().sumOf(AppFile::size))
            }
        }

    suspend fun clearCache() =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                coverMutex.withLock {
                    coverGeneration++
                    coverBytes = null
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
                coverMutex.withLock {
                    if (file.size in 1..MAX_COVER_BYTES.toLong() &&
                        Clock.System.now().toEpochMilliseconds() - file.modified < 7.days.inWholeMilliseconds
                    ) {
                        runCatching { file.readBytes() }.getOrNull()?.let { return@withContext it }
                    }
                    coverGeneration
                }
            val bytes = load() ?: return@withContext null
            if (bytes.size !in 1..MAX_COVER_BYTES) return@withContext bytes
            coverMutex.withLock {
                // A request started before a manual clear must not repopulate the cache.
                if (generation != coverGeneration) return@withLock
                try {
                    val used = makeRoomForCover(file, bytes.size)
                    if (used + bytes.size <= COVER_CACHE_LIMIT) {
                        file.write { write -> write(bytes, bytes.size) }
                        coverBytes = used + bytes.size
                    } else {
                        coverBytes = null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A failed cache write must not hide a downloaded cover.
                    coverBytes = null
                } finally {
                    cacheChanges.update { it + 1 }
                }
            }
            bytes
        }

    private fun makeRoomForCover(
        file: AppFile,
        size: Int,
    ): Long {
        val estimate = coverBytes?.minus(file.size)
        if (estimate != null && estimate + size <= COVER_CACHE_LIMIT) return estimate

        // Recount before eviction because the OS can remove cached files independently.
        val others = coverFiles().filterNot { it.name == file.name }
        var used = others.sumOf(AppFile::size)
        if (used + size > COVER_CACHE_LIMIT) {
            for (old in others.sortedBy(AppFile::modified)) {
                val removed = old.size
                if (old.delete()) used -= removed
                if (used + size <= COVER_CACHE_LIMIT * 9 / 10) break
            }
        }
        return used
    }

    fun trackId(
        endpoint: Url,
        username: String,
        trackId: Long,
    ): String = dataDir.hash("$endpoint\n$username\n$trackId")

    fun previewFile(): AppFile = audioDir.resolve("preview-${Random.nextLong().toString(16)}.mp3")

    suspend fun loadPreview(
        file: AppFile,
        download: suspend ((ByteArray, Int) -> Unit) -> Unit,
    ): TrackAudio.Local =
        try {
            withContext(Dispatchers.IO) {
                file.write(download)
                TrackAudio.Local(file.absolutePath)
            }
        } catch (failure: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { file.delete() }
            throw failure
        }

    suspend fun cached(
        id: String,
        audio: TrackAudio.Remote,
    ): TrackAudio.Local? =
        withContext(Dispatchers.IO) {
            val file = findCache(id, audio) ?: findSavedAudio(id, audio)
            file?.let { TrackAudio.Local(it.absolutePath) }
        }

    suspend fun saveAudioCacheLimit(bytes: Long) {
        require(bytes in audioCacheLimits)
        withContext(Dispatchers.IO) {
            mutex.withLock {
                cacheSettings.writeText(buildJsonObject { put("audioBytes", bytes) }.toString())
                audioCacheLimit = bytes
                check(trimAudioCache(bytes)) { "Could not reduce audio cache" }
            }
        }
    }

    private fun trimAudioCache(limit: Long): Boolean {
        val files = audioFiles()
        val initialSize = files.sumOf(AppFile::size)
        if (initialSize <= limit) return true
        var used = initialSize
        for (file in files.sortedBy(AppFile::modified)) {
            val size = file.size
            if (file.delete()) used -= size
            if (used <= limit) break
        }
        if (used != initialSize) cacheChanges.update { it + 1 }
        return used <= limit
    }

    suspend fun cache(
        id: String,
        audio: TrackAudio.Remote,
        api: SetupApi,
    ) {
        if (audio.revision == null) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (audio.size > audioCacheLimit) return@withLock
                val existing = findCache(id, audio) ?: findSavedAudio(id, audio)
                if (existing != null) {
                    audio.cachedFile = existing
                    return@withLock
                }
                if (trimAudioCache(audioCacheLimit - audio.size)) {
                    val target = cacheFile(id, audio)
                    target.write { write -> api.download(audio, write) }
                    audio.cachedFile = target
                    cacheChanges.update { it + 1 }
                }
            }
        }
    }

    suspend fun save(
        id: String,
        album: LibraryAlbum,
        track: LibraryTrack,
        audio: TrackAudio.Remote,
        api: SetupApi,
        progress: DownloadProgress,
    ) {
        withContext(Dispatchers.IO) {
            val target = downloadDir.resolve("$id.mp3")
            val copied =
                mutex.withLock {
                    if (readDownload(id) != null) return@withContext
                    val existing = findCache(id, audio) ?: return@withLock false
                    target.copyFrom(existing)
                    true
                }
            // Each track has its own atomic temporary file. Only cache access needs the shared lock.
            if (!copied) target.write { write -> api.download(audio, write, progress) }
            mutex.withLock {
                try {
                    val details =
                        buildJsonObject {
                            put("trackId", track.id)
                            put("track", track.title)
                            put("number", track.number)
                            put("album", album.title)
                            put("albumId", album.id)
                            put("artist", album.artist)
                            put("artists", JsonArray(track.artists.ifEmpty { album.artists }.map(::JsonPrimitive)))
                            put("size", audio.size)
                            put("revision", audio.revision)
                        }
                    downloadDir.resolve("$id.json").writeText(details.toString())
                } catch (failure: Exception) {
                    target.delete()
                    throw failure
                }
            }
        }
    }

    suspend fun downloads(): List<DownloadedTrack> =
        withContext(Dispatchers.IO) {
            downloadDir
                .children()
                .filter { it.name.endsWith(".json") }
                .mapNotNull { readDownload(it.name.removeSuffix(".json")) }
                .sortedWith(compareBy(DownloadedTrack::artist, DownloadedTrack::album, { it.track.number }, { it.track.title }))
        }

    suspend fun lyrics(
        id: String,
        load: suspend () -> String? = { null },
    ): String? =
        withContext(Dispatchers.IO) {
            val file = downloadDir.resolve("$id.lyrics")
            mutex.withLock {
                if (file.size in 1..MAX_LYRICS_BYTES.toLong()) {
                    runCatching { file.readText() }.getOrNull()?.let { return@withContext it }
                }
            }
            val result = load() ?: return@withContext null
            mutex.withLock {
                if (downloadDir.resolve("$id.json").exists) {
                    try {
                        file.writeText(result)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A storage failure should not hide lyrics during playback.
                    }
                }
            }
            result
        }

    suspend fun removeDownload(id: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                for (extension in listOf("lyrics", "json", "mp3")) {
                    val file = downloadDir.resolve("$id.$extension")
                    check(file.delete() || !file.exists) { "Could not remove local download" }
                }
            }
        }
    }

    private val playbackSettings = dataDir.resolve("playback.json")
    var crossfadeSeconds by mutableIntStateOf(1)
        private set

    private val lyricsSettings = dataDir.resolve("lyrics-settings.json")
    var lyricsPreferences by mutableStateOf(LyricsPreferences())
        private set

    suspend fun loadPlaybackSettings() {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val saved = readJson(cacheSettings).string("audioBytes")?.toLongOrNull()
                audioCacheLimit = saved?.takeIf { it in audioCacheLimits } ?: DEFAULT_CACHE_LIMIT
                trimAudioCache(audioCacheLimit)
            }
        }
        lyricsPreferences =
            withContext(Dispatchers.IO) {
                val values = readJson(lyricsSettings)
                val defaults = LyricsPreferences()
                LyricsPreferences(
                    values.string("fontPercent")?.toIntOrNull()?.takeIf { it in lyricsFontRange } ?: defaults.fontPercent,
                    values.string("centered")?.toBooleanStrictOrNull() ?: defaults.centered,
                )
            }
        crossfadeSeconds =
            withContext(Dispatchers.IO) {
                readJson(playbackSettings).string("crossfadeSeconds")?.toIntOrNull()?.takeIf { it in 0..MAX_CROSSFADE_SECONDS } ?: 1
            }
    }

    suspend fun saveLyricsPreferences(preferences: LyricsPreferences) {
        withContext(Dispatchers.IO) {
            val values =
                buildJsonObject {
                    put("fontPercent", preferences.fontPercent)
                    put("centered", preferences.centered)
                }
            lyricsSettings.writeText(values.toString())
        }
        lyricsPreferences = preferences
    }

    suspend fun saveCrossfade(seconds: Int) {
        require(seconds in 0..MAX_CROSSFADE_SECONDS)
        withContext(Dispatchers.IO) {
            playbackSettings.writeText(buildJsonObject { put("crossfadeSeconds", seconds) }.toString())
        }
        crossfadeSeconds = seconds
    }

    suspend fun theme(): ThemeColors =
        withContext(Dispatchers.IO) {
            val defaults = ThemeColors()
            val values = readJson(dataDir.resolve("theme.json"))
            ThemeColors(
                background = values.color("background") ?: defaults.background,
                accent = values.color("accent") ?: defaults.accent,
            )
        }

    suspend fun saveTheme(colors: ThemeColors) {
        withContext(Dispatchers.IO) {
            val values =
                buildJsonObject {
                    put("background", colors.background)
                    put("accent", colors.accent)
                }
            dataDir.resolve("theme.json").writeText(values.toString())
        }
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

    private fun findSavedAudio(
        id: String,
        audio: TrackAudio.Remote,
    ): AppFile? {
        val revision = audio.revision ?: return null
        val file = downloadDir.resolve("$id.mp3")
        if (file.size != audio.size) return null
        val details = readJson(downloadDir.resolve("$id.json"))
        return file.takeIf { details.string("revision") == revision }
    }

    private fun readDownload(id: String): DownloadedTrack? {
        val file = downloadDir.resolve("$id.mp3")
        if (!file.exists || file.size <= 0) return null
        val values = readJson(downloadDir.resolve("$id.json"))
        if (values.string("size")?.toLongOrNull() != file.size) return null
        return DownloadedTrack(
            id = id,
            track =
                LibraryTrack(
                    id = values.string("trackId")?.toLongOrNull() ?: return null,
                    title = values.string("track") ?: return null,
                    number = values.string("number")?.toIntOrNull() ?: return null,
                    artists = (values["artists"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                ),
            album = values.string("album") ?: return null,
            albumId = values.string("albumId")?.toLongOrNull(),
            artist = values.string("artist") ?: return null,
            audio = TrackAudio.Local(file.absolutePath),
        )
    }

    private fun readJson(file: AppFile): JsonObject =
        runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { JsonObject(emptyMap()) }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.color(key: String): Int? = string(key)?.toIntOrNull()?.takeIf { it in 0..0xFFFFFF }
}

internal data class DownloadedTrack(
    val id: String,
    val track: LibraryTrack,
    val album: String,
    val artist: String,
    val audio: TrackAudio.Local,
    val albumId: Long? = null,
)

internal data class ThemeColors(
    val background: Int = 0x000000,
    val accent: Int = 0xFF963F,
)

internal expect class AppFile {
    val name: String
    val absolutePath: String
    val size: Long
    val modified: Long
    val exists: Boolean

    fun resolve(name: String): AppFile

    fun children(): List<AppFile>

    fun touch()

    fun delete(): Boolean

    fun hash(value: String): String

    fun readText(): String

    fun readBytes(): ByteArray

    fun readRange(
        start: Long,
        count: Int,
    ): ByteArray?

    suspend fun writeText(value: String)

    suspend fun copyFrom(source: AppFile)

    suspend fun write(body: suspend ((ByteArray, Int) -> Unit) -> Unit)
}

@Composable
internal expect fun rememberAppStorage(): AppStorage
