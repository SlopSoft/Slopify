package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class PlayerState(
    private val onStart: () -> Unit = {},
) : QueueControls {
    var request by mutableStateOf<PlaybackRequest?>(null)
        private set
    private val history = WaveHistory()
    private var preparedWave by mutableStateOf(emptyList<PlayerTrack>())
    val waveSuggestion get() = preparedWave.firstOrNull()
    private var queue by mutableStateOf(PlaybackQueue())
    override val shuffled get() = queue.shuffled
    override val repeatMode get() = queue.repeat
    override val canNext get() = queue.canNext
    override val canPrevious get() = queue.canPrevious
    val upcoming get() = queue.upcoming
    val bufferTracks get() = queue.bufferTracks

    fun prepareWave(tracks: List<PlayerTrack>) {
        if (request == null) preparedWave = history.order(tracks)
    }

    fun play(track: PlayerTrack) {
        if (track === waveSuggestion) {
            startOrdered(preparedWave, 0, true)
        } else {
            start(listOf(track))
        }
    }

    fun start(
        tracks: List<PlayerTrack>,
        at: Int = 0,
        wave: Boolean = false,
    ) {
        if (at !in tracks.indices) return
        startOrdered(if (wave && at == 0) history.order(tracks) else tracks, at, wave)
    }

    private fun startOrdered(
        tracks: List<PlayerTrack>,
        at: Int,
        wave: Boolean,
    ) {
        onStart()
        preparedWave = emptyList()
        select(PlaybackQueue(tracks, index = at, wave = wave))
    }

    fun offer(id: Long): QueueOffer? {
        val track = request?.track ?: return null
        if (track.previewId != null) return QueueOffer.Preview(id, track.previewId, track.fallbackId)
        if (queue.tracks.size !in 1..MAX_TRANSFER_TRACKS) return null
        val ids = queue.tracks.map { it.libraryId ?: return null }
        return QueueOffer.Library(id, ids, queue.order, queue.index, queue.wave)
    }

    fun receive(
        tracks: List<PlayerTrack>,
        offer: QueueOffer,
        source: DevicePlayback,
    ) {
        when (offer) {
            is QueueOffer.Library -> require(tracks.map { it.libraryId } == offer.tracks)
            is QueueOffer.Preview -> require(tracks.single().previewId == offer.recording)
        }
        val library = offer as? QueueOffer.Library
        val received =
            PlaybackQueue(
                tracks,
                library?.order ?: listOf(0),
                library?.index ?: 0,
                wave = library?.wave == true,
                shuffled = source.shuffle,
                repeat = source.repeat,
            )
        onStart()
        preparedWave = emptyList()
        select(received, PlaybackRequest(received.current, offer.id, startPaused = true))
    }

    fun release(revision: Long) {
        if (request?.revision != revision) return
        request = null
        queue = PlaybackQueue()
    }

    private fun select(
        next: PlaybackQueue,
        prepared: PlaybackRequest? = null,
    ) {
        queue = next
        history.record(next.current)
        request = prepared?.takeIf { it.track === next.current } ?: PlaybackRequest(next.current)
    }

    override fun move(step: Int) {
        queue.move(step)?.let { select(it) }
    }

    fun ended(
        finished: PlaybackRequest,
        prepared: PlaybackRequest? = null,
    ) {
        if (request !== finished) return
        queue.advance()?.let { select(it, prepared) }
    }

    override fun cycleRepeat() {
        queue = queue.cycleRepeat()
    }

    override fun shuffle() {
        queue = queue.shuffle()
    }

    fun waveDislikes(rating: (Long) -> Boolean?): Set<Long> =
        (if (queue.wave) queue.tracks else preparedWave).mapNotNull { it.libraryId }.filter { rating(it) == false }.toSet()

    fun excludeFromWave(ids: Set<Long>) {
        if (ids.isEmpty()) return
        if (!queue.wave) {
            preparedWave = preparedWave.filterNot { it.libraryId in ids }
            return
        }
        val current = request ?: return
        val filtered = queue.without { it.libraryId in ids }
        when {
            filtered.tracks.isEmpty() -> release(current.revision)
            current.track.libraryId in ids -> select(filtered)
            else -> queue = filtered
        }
    }

    fun removeDownload(id: String) {
        val current = request ?: return
        if (current.track.downloadId == id) {
            release(current.revision)
        } else {
            queue = queue.without { it.downloadId == id }
        }
    }
}
