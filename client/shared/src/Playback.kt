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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
    val load: suspend (AppFile?, DownloadProgress) -> TrackAudio,
    val cover: suspend () -> ByteArray? = { null },
    val cache: suspend (TrackAudio.Remote) -> Unit = {},
    val libraryId: Long? = null,
    val previewId: String? = null,
    val fallbackId: String? = null,
    val downloadId: String? = null,
    val album: LibraryAlbum? = null,
    val downloadedAlbumId: Long? = null,
)

internal class PlaybackRequest(
    val track: PlayerTrack,
    val revision: Long = Random.nextLong(),
    val startPaused: Boolean = false,
)

internal enum class RepeatMode(
    val label: String,
) {
    Off("Выкл."),
    All("Все"),
    One("Один"),
}

internal interface QueueControls {
    val shuffled: Boolean
    val repeatMode: RepeatMode
    val canNext: Boolean
    val canPrevious: Boolean

    fun move(step: Int)

    fun cycleRepeat()

    fun shuffle()
}

internal class PlayerState(
    private val onStart: () -> Unit = {},
) : QueueControls {
    var request by mutableStateOf<PlaybackRequest?>(null)
        private set
    private var original = emptyList<PlayerTrack>()
    private var queue by mutableStateOf(original)
    private var index by mutableStateOf(0)
    override var shuffled by mutableStateOf(false)
        private set
    override var repeatMode by mutableStateOf(RepeatMode.Off)
        private set

    override val canNext get() = index < queue.lastIndex || repeatMode == RepeatMode.All
    override val canPrevious get() = index > 0 || repeatMode == RepeatMode.All

    fun play(track: PlayerTrack) = start(listOf(track))

    fun start(
        tracks: List<PlayerTrack>,
        at: Int = 0,
        wave: Boolean = false,
    ) {
        if (at !in tracks.indices) return
        onStart()
        original = tracks
        queue = tracks
        shuffled = false
        repeatMode = if (wave) RepeatMode.All else RepeatMode.Off
        select(at)
    }

    fun offer(id: Long): JsonObject? {
        val track = request?.track ?: return null
        if (track.previewId != null) {
            return buildJsonObject {
                put("id", id)
                put("preview", track.previewId)
                track.fallbackId?.let { put("fallback", it) }
            }
        }
        if (original.size !in 1..4096 || original.any { it.libraryId == null }) return null
        val positions = original.indices.groupBy { original[it] }.mapValues { ArrayDeque(it.value) }
        return buildJsonObject {
            put("id", id)
            putJsonArray("tracks") { original.forEach { add(checkNotNull(it.libraryId)) } }
            putJsonArray("order") { queue.forEach { add(positions.getValue(it).removeFirst()) } }
            put("index", index)
        }
    }

    fun receive(
        id: Long,
        tracks: List<PlayerTrack>,
        offer: JsonObject,
        source: JsonObject,
    ) {
        val order = offer["order"]?.jsonArray?.map { it.jsonPrimitive.int } ?: listOf(0)
        val at = offer["index"]?.jsonPrimitive?.int ?: 0
        require(order.sorted() == tracks.indices.toList() && at in tracks.indices)
        val mode = RepeatMode.valueOf(source.getValue("repeat").jsonPrimitive.content)
        onStart()
        original = tracks
        queue = order.map(tracks::get)
        index = at
        shuffled = source.getValue("shuffle").jsonPrimitive.content == "true"
        repeatMode = mode
        request = PlaybackRequest(queue[index], id, startPaused = true)
    }

    fun release(revision: Long) {
        if (request?.revision != revision) return
        request = null
        queue = emptyList()
        original = emptyList()
        index = 0
        shuffled = false
        repeatMode = RepeatMode.Off
    }

    private fun select(at: Int) {
        index = at
        request = PlaybackRequest(queue[at])
    }

    override fun move(step: Int) {
        val target = index + step
        if (target in queue.indices || repeatMode == RepeatMode.All) select(target.mod(queue.size))
    }

    fun ended(finished: PlaybackRequest) {
        if (request !== finished) return
        if (repeatMode == RepeatMode.One) select(index) else move(1)
    }

    override fun cycleRepeat() {
        val modes = RepeatMode.entries
        repeatMode = modes[(repeatMode.ordinal + 1) % modes.size]
    }

    override fun shuffle() {
        val current = request?.track ?: return
        shuffled = !shuffled
        queue = if (shuffled) listOf(current) + (original - current).shuffled() else original
        index = queue.indexOf(current)
    }

    fun removeDownload(id: String) {
        val current = request?.track ?: return
        if (current.downloadId == id) {
            request = null
            original = emptyList()
            queue = original
        } else {
            original = original.filterNot { it.downloadId == id }
            queue = queue.filterNot { it.downloadId == id }
            index = queue.indexOf(current)
        }
    }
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
    val request = player.request
    return if (request == null) {
        PlayerControls(null, PlaybackProgress(), null, { player.play(track) }, {})
    } else {
        key(request) {
            activePlayerControls(request, storage, onSessionExpired, { player.ended(request) }) { player.move(0) }
                .copy(player = player)
        }
    }
}

@Composable
private fun activePlayerControls(
    request: PlaybackRequest,
    storage: AppStorage,
    onSessionExpired: () -> Unit,
    onEnded: () -> Unit,
    onReplay: () -> Unit,
): PlayerControls {
    val track = request.track
    val playback = remember { createPlayback() }
    val download = remember { DownloadProgress() }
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
            val audio = track.load(file, download)
            playback.play(audio, request.startPaused)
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
            PlaybackStatus.Expired -> {
                expireSession()
            }

            PlaybackStatus.Ended -> {
                progress = progress.copy(positionMillis = progress.durationMillis)
                onEnded()
            }

            PlaybackStatus.Playing, PlaybackStatus.Paused -> {
                while (isActive) {
                    progress = playback.progress()
                    delay(350)
                }
            }

            else -> {}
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
        download = download,
        sample = playback::progress,
        progress = progress,
        error = failure,
        toggle =
            when {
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
