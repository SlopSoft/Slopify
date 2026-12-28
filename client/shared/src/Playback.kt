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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.random.Random

internal enum class PlaybackStatus {
    Loading,
    Playing,
    Paused,
    Ended,
    Failed,
    Unavailable,
    Expired,
}

internal class DownloadProgress {
    var fraction by mutableStateOf<Float?>(null)
        private set

    fun update(
        received: Long,
        size: Long,
    ) {
        if (size <= 0) return
        val value = (received.toDouble() / size).coerceIn(0.0, 1.0).toFloat()
        val previous = fraction
        if (previous == null || value - previous >= 0.01f || received == size) fraction = value
    }
}

internal data class PlaybackProgress(
    val positionMillis: Long = 0,
    val durationMillis: Long = 0,
)

internal interface Playback {
    val status: StateFlow<PlaybackStatus>

    fun play(
        audio: TrackAudio,
        paused: Boolean = false,
    )

    fun volume(level: Float)

    fun pause()

    fun resume()

    fun seek(positionMillis: Long)

    suspend fun progress(): PlaybackProgress

    fun close()
}

internal expect fun createPlayback(cacheLimit: Long): Playback

internal class PlayerTrack(
    val title: String,
    val artist: String,
    val collection: String,
    val load: suspend (AppFile?, DownloadProgress) -> TrackAudio,
    val cover: suspend () -> ByteArray? = { null },
    val cacheId: String? = null,
    val cache: suspend (TrackAudio.Remote) -> Unit = {},
    val libraryId: Long? = null,
    val previewId: RecordingRef? = null,
    val fallbackId: RecordingRef? = null,
    val downloadId: String? = null,
    val album: LibraryAlbum? = null,
    val downloadedAlbumId: Long? = null,
    val artists: List<String> = album?.artists ?: listOfNotNull(artist.takeIf { it.isNotBlank() }),
    val albumArtist: String = album?.artist ?: artist,
)

internal class PlaybackRequest(
    val track: PlayerTrack,
    val revision: Long = Random.nextLong(),
    val startPaused: Boolean = false,
)

internal interface QueueControls {
    val shuffled: Boolean
    val repeatMode: RepeatMode
    val canNext: Boolean
    val canPrevious: Boolean

    fun move(step: Int)

    fun cycleRepeat()

    fun shuffle()
}

internal data class PlayerControls(
    val status: PlaybackStatus?,
    val progress: PlaybackProgress,
    val error: String?,
    val toggle: () -> Unit,
    val seek: (Long) -> Unit,
    val player: QueueControls? = null,
    val deviceName: String? = null,
    val sample: (suspend () -> PlaybackProgress)? = null,
    val download: DownloadProgress? = null,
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
    val request = player.request ?: return PlayerControls(null, PlaybackProgress(), null, { player.play(track) }, {})
    var progress by remember(request) { mutableStateOf(PlaybackProgress()) }
    var seekVersion by remember(request) { mutableStateOf(0) }
    val seconds = storage.settings.crossfadeSeconds
    val upcoming = if (progress.shouldPreload(seconds)) player.upcoming else null
    val next = remember(request, upcoming, seconds, seekVersion) { upcoming?.let { PlaybackRequest(it) } }

    val buffer = rememberQueueBuffer(player, storage)

    // Keep the prepared decoder alive when its request moves to the front.
    val slots =
        listOfNotNull(request, next).map { item ->
            key(item) { rememberSlot(item, storage, buffer[item.track.cacheId], item !== request, onSessionExpired) }
        }
    val current = slots.first()
    val playback = current.playback
    val status by key(playback) { playback.status.collectAsState() }
    val fade = remember(current, next) { slots.getOrNull(1)?.let { Crossfade(playback, it.playback, seconds) } }
    DisposableEffect(fade) {
        onDispose { fade?.restoreVolume() }
    }
    val expireSession by rememberUpdatedState(onSessionExpired)
    LaunchedEffect(request, status, fade) {
        when (status) {
            PlaybackStatus.Expired -> {
                expireSession()
            }

            PlaybackStatus.Ended -> {
                progress = progress.copy(positionMillis = progress.durationMillis)
                val prepared = next?.takeIf { player.request === request && player.upcoming === it.track && fade?.promote() == true }
                player.ended(request, prepared)
            }

            PlaybackStatus.Playing, PlaybackStatus.Paused -> {
                if (status == PlaybackStatus.Paused) fade?.pause()
                while (isActive) {
                    val version = seekVersion
                    val sample = playback.progress()
                    if (version != seekVersion) continue
                    val mixing = sample.durationMillis > 0 && status == PlaybackStatus.Playing && fade?.update(sample) == true
                    if (version != seekVersion) continue
                    // Sample the volume ramp more frequently than the visible progress bar.
                    if (sample.durationMillis > 0 && (!mixing || abs(sample.positionMillis - progress.positionMillis) >= 300)) {
                        progress = sample
                    }
                    delay(if (mixing) 25 else 350)
                }
            }

            else -> {
                fade?.pause()
            }
        }
    }

    val failure =
        current.loadError ?: when (status) {
            PlaybackStatus.Failed -> "Не удалось воспроизвести трек."
            PlaybackStatus.Unavailable -> "GStreamer или его плагины недоступны."
            else -> null
        }
    return PlayerControls(
        status = status,
        download = current.download,
        player = player,
        sample = playback::progress,
        progress = progress,
        error = failure,
        toggle =
            when {
                failure != null || status == PlaybackStatus.Ended -> ({ player.move(0) })
                status == PlaybackStatus.Playing -> playback::pause
                status == PlaybackStatus.Paused -> playback::resume
                else -> ({})
            },
        seek = { position ->
            val target = position.coerceIn(0, progress.durationMillis)
            seekVersion++
            playback.seek(target)
            progress = progress.copy(positionMillis = target)
        },
    )
}

// Keep the validated revision while a track stays in the queue window. Recheck the
// file on every play because the user can clear the disk cache at any time.
internal class BufferedTrack(
    private val track: PlayerTrack,
    private val storage: AppStorage,
) {
    private val lock = Mutex()
    private var loaded: TrackAudio? = null

    suspend fun audio(): TrackAudio {
        val source =
            lock.withLock {
                loaded ?: track.load(null, DownloadProgress()).also { loaded = it }
            }
        if (source is TrackAudio.Local) return source
        check(source is TrackAudio.Remote)
        return storage.cache.cached(checkNotNull(track.cacheId), source) ?: source
    }

    suspend fun prefetch() {
        try {
            val source = audio()
            if (source is TrackAudio.Remote) track.cache(source)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Foreground playback can retry the metadata request or stream without the cache.
        }
    }
}

@Composable
private fun rememberQueueBuffer(
    player: PlayerState,
    storage: AppStorage,
): Map<String, BufferedTrack> {
    val downloads = remember { Mutex() }
    return player.bufferTracks.associate { track ->
        val id = checkNotNull(track.cacheId)
        key(id) {
            val entry = remember { BufferedTrack(track, storage) }
            // Serialize full downloads, but let playback start without waiting for them.
            LaunchedEffect(entry) { downloads.withLock { entry.prefetch() } }
            id to entry
        }
    }
}

private class PlaybackSlot(
    val playback: Playback,
) {
    val download = DownloadProgress()
    var loadError by mutableStateOf<String?>(null)
}

@Composable
private fun rememberSlot(
    request: PlaybackRequest,
    storage: AppStorage,
    buffered: BufferedTrack?,
    standby: Boolean,
    onSessionExpired: () -> Unit,
): PlaybackSlot {
    val slot = remember { PlaybackSlot(createPlayback(storage.cache.limit)) }
    val playback = slot.playback
    val track = request.track
    val file = remember { track.previewId?.let { storage.previews.create() } }
    val expireSession by rememberUpdatedState(onSessionExpired)
    DisposableEffect(playback) {
        onDispose {
            playback.close()
            file?.delete()
        }
    }

    LaunchedEffect(playback) {
        try {
            val audio = buffered?.audio() ?: track.load(file, slot.download)
            playback.play(audio, standby || request.startPaused)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            expireSession()
        } catch (failure: SetupError) {
            slot.loadError = failure.message
        } catch (_: Exception) {
            slot.loadError = "Не удалось открыть аудиофайл."
        }
    }

    return slot
}
