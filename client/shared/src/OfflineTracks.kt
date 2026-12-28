package slopsoft.slopify

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal class OfflineTracks(
    private val downloadDir: AppFile,
    private val mutex: Mutex,
) {
    suspend fun save(
        id: String,
        album: LibraryAlbum,
        track: LibraryTrack,
        audio: TrackAudio.Remote,
        copyCached: suspend (String, TrackAudio.Remote, AppFile) -> Boolean,
        download: suspend ((ByteArray, Int) -> Unit) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            val target = downloadDir.resolve("$id.mp3")
            val copied =
                mutex.withLock {
                    if (readDownload(id) != null) return@withContext
                    copyCached(id, audio, target)
                }
            // Each track has its own atomic temporary file. Only cache access needs the shared lock.
            if (!copied) target.write(download)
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

    fun findSavedAudio(
        id: String,
        audio: TrackAudio.Remote,
    ): AppFile? {
        val revision = audio.revision ?: return null
        val file = downloadDir.resolve("$id.mp3")
        if (file.size != audio.size) return null
        val details = readStorageJson(downloadDir.resolve("$id.json"))
        return file.takeIf { details.string("revision") == revision }
    }

    private fun readDownload(id: String): DownloadedTrack? {
        val file = downloadDir.resolve("$id.mp3")
        if (!file.exists || file.size <= 0) return null
        val values = readStorageJson(downloadDir.resolve("$id.json"))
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
}

internal data class DownloadedTrack(
    val id: String,
    val track: LibraryTrack,
    val album: String,
    val artist: String,
    val audio: TrackAudio.Local,
    val albumId: Long? = null,
)
