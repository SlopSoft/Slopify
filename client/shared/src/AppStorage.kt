package slopsoft.slopify

import androidx.compose.runtime.Composable
import io.ktor.http.Url
import kotlinx.coroutines.sync.Mutex

internal class AppStorage(
    private val dataDir: AppFile,
    cacheDir: AppFile,
    vault: SessionVault,
) {
    val settings = AppSettings(dataDir)
    val sessions = SessionStore(dataDir.resolve("connection.json"), vault)

    fun deviceFile(
        endpoint: Url,
        username: String,
    ): AppFile = dataDir.resolve("device-${dataDir.hash("$endpoint\n$username")}.txt")

    fun playlistPinsFile(
        endpoint: Url,
        username: String,
    ): AppFile = dataDir.resolve("playlist-pins-${dataDir.hash("$endpoint\n$username")}.json")

    fun trackId(
        endpoint: Url,
        username: String,
        trackId: Long,
    ): String = dataDir.hash("$endpoint\n$username\n$trackId")

    // Serialize audio changes across both stores. Cache operations acquire their own lock second.
    private val audioMutex = Mutex()
    private val audioDir = cacheDir.resolve("audio")
    val offline = OfflineTracks(dataDir.resolve("downloads"), audioMutex)
    val previews = PreviewFiles(audioDir)
    val cache =
        MediaCache(audioDir, cacheDir.resolve("covers"), dataDir.resolve("cache-settings.json"), audioMutex, offline::findSavedAudio)

    suspend fun loadPlaybackSettings() {
        cache.loadLimit()
        settings.loadPlaybackSettings()
    }

    suspend fun save(
        id: String,
        album: LibraryAlbum,
        track: LibraryTrack,
        audio: TrackAudio.Remote,
        download: suspend ((ByteArray, Int) -> Unit) -> Unit,
    ) = offline.save(id, album, track, audio, { cache.copyAudio(id, audio, it) }, download)
}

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
