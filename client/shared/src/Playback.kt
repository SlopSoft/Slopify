package slopsoft.slopify

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive

internal enum class PlaybackStatus {
    Loading,
    Playing,
    Paused,
    Ended,
    Failed,
    Unavailable,
    Expired,
}

internal data class PlaybackProgress(
    val positionMillis: Long = 0,
    val durationMillis: Long = 0,
)

internal interface Playback {
    val status: StateFlow<PlaybackStatus>

    fun play(audio: TrackAudio)

    fun pause()

    fun resume()

    fun seek(positionMillis: Long)

    suspend fun progress(): PlaybackProgress

    fun close()
}

internal expect fun createPlayback(): Playback

internal class PlayerTrack(
    val title: String,
    val artist: String,
    val collection: String,
    val load: suspend (AppFile?) -> TrackAudio,
    val cover: suspend () -> ByteArray? = { null },
    val cache: suspend (TrackAudio.Remote) -> Unit = {},
    val previewId: String? = null,
    val downloadId: String? = null,
)

internal class PlaybackRequest(val track: PlayerTrack)

internal class PlayerState {
    var request by mutableStateOf<PlaybackRequest?>(null)
        private set

    fun play(track: PlayerTrack) {
        request = PlaybackRequest(track)
    }

    fun removeDownload(id: String) {
        if (request?.track?.downloadId == id) request = null
    }
}

internal data class PlayerControls(
    val status: PlaybackStatus?,
    val progress: PlaybackProgress,
    val error: String?,
    val toggle: () -> Unit,
    val seek: (Long) -> Unit,
) {
    val canSeek: Boolean
        get() = progress.durationMillis > 0 && (status == PlaybackStatus.Playing || status == PlaybackStatus.Paused)
}

@Composable
internal fun rememberPlayerControls(
    player: PlayerState,
    track: PlayerTrack,
    storage: AppStorage,
    onSessionExpired: () -> Unit,
): PlayerControls {
    val request = player.request
    return if (request == null) {
        PlayerControls(null, PlaybackProgress(), null, { player.play(track) }, {})
    } else {
        key(request) {
            activePlayerControls(request.track, storage, onSessionExpired) { player.play(request.track) }
        }
    }
}

@Composable
private fun activePlayerControls(
    track: PlayerTrack,
    storage: AppStorage,
    onSessionExpired: () -> Unit,
    onReplay: () -> Unit,
): PlayerControls {
    val playback = remember { createPlayback() }
    val file = remember { track.previewId?.let { storage.previewFile() } }
    val expireSession by rememberUpdatedState(onSessionExpired)
    DisposableEffect(playback) {
        onDispose {
            playback.close()
            file?.delete()
        }
    }

    val status by playback.status.collectAsState()
    var loadError by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(PlaybackProgress()) }

    LaunchedEffect(playback) {
        try {
            val audio = track.load(file)
            playback.play(audio)
            if (audio is TrackAudio.Remote) {
                try {
                    track.cache(audio)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Streaming stays available when writing the optional cache fails.
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            expireSession()
        } catch (failure: SetupError) {
            loadError = failure.message
        } catch (_: Exception) {
            loadError = "Не удалось открыть аудиофайл."
        }
    }

    LaunchedEffect(status) {
        when (status) {
            PlaybackStatus.Expired -> expireSession()
            PlaybackStatus.Ended -> progress = progress.copy(positionMillis = progress.durationMillis)
            PlaybackStatus.Playing, PlaybackStatus.Paused -> {
                while (isActive) {
                    progress = playback.progress()
                    delay(350)
                }
            }
            else -> Unit
        }
    }

    val failure =
        loadError ?: when (status) {
            PlaybackStatus.Failed -> "Не удалось воспроизвести трек."
            PlaybackStatus.Unavailable -> "GStreamer или его плагины недоступны."
            else -> null
        }
    return PlayerControls(
        status = status,
        progress = progress,
        error = failure,
        toggle = when {
            failure != null || status == PlaybackStatus.Ended -> onReplay
            status == PlaybackStatus.Playing -> playback::pause
            status == PlaybackStatus.Paused -> playback::resume
            else -> ({})
        },
        seek = { position ->
            val target = position.coerceIn(0, progress.durationMillis)
            playback.seek(target)
            progress = progress.copy(positionMillis = target)
        },
    )
}
