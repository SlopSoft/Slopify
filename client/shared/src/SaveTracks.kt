package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SavingTrack(
    val id: Long,
    val artist: String? = null,
) {
    val progress = DownloadProgress()
}

internal class SaveTracks(
    private val scope: CoroutineScope,
    private val downloads: TrackDownloads,
    private val offline: OfflineTracks,
    private val cache: MediaCache,
    private val key: (Long) -> String,
    private val audio: suspend (Long) -> TrackAudio.Remote,
    private val download: suspend (TrackAudio.Remote, (ByteArray, Int) -> Unit, DownloadProgress) -> Unit,
    private val lyrics: suspend (Long) -> String?,
    private val onDownloadsChanged: (List<DownloadedTrack>) -> Unit,
    private val onSessionExpired: () -> Unit,
) {
    private val reload = Mutex()
    val saving = mutableStateListOf<SavingTrack>()
    var error by mutableStateOf<String?>(null)
        private set

    fun save(
        songs: Flow<Song>,
        savedIds: Set<String>,
        artist: String? = null,
        onComplete: () -> Unit = {},
    ): Job {
        error = null
        return scope.launch {
            try {
                saveBatch(songs, savedIds, artist)
                onComplete()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                onSessionExpired()
            } catch (failure: SetupError) {
                error = failure.message
            } catch (_: Exception) {
                error = "Не удалось сохранить трек на устройстве."
            }
        }
    }

    private suspend fun saveBatch(
        songs: Flow<Song>,
        savedIds: Set<String>,
        artist: String?,
    ) {
        val seen = mutableSetOf<Long>()
        try {
            downloads.collect(songs) { (album, track) ->
                val id = key(track.id)
                if (id in savedIds || !seen.add(track.id) || saving.any { it.id == track.id }) return@collect
                val current = SavingTrack(track.id, artist)
                saving.add(current)
                try {
                    val remote = audio(track.id)
                    offline.save(id, album, track, remote, cache::copyAudio) { write -> download(remote, write, current.progress) }
                    saveLyrics(id, track.id)
                } finally {
                    saving.remove(current)
                }
            }
        } finally {
            reload.withLock { onDownloadsChanged(offline.downloads()) }
        }
    }

    private suspend fun saveLyrics(
        id: String,
        trackId: Long,
    ) {
        try {
            offline.lyrics(id) { lyrics(trackId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expired: SessionExpired) {
            throw expired
        } catch (_: Exception) {
            // Keep the downloaded audio. Opening the lyrics can retry later.
        }
    }
}
