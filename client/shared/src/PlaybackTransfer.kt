package slopsoft.slopify

import kotlin.math.abs
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal const val TRANSFER_POLL_MS = 80L

private sealed interface TransferState {
    val id: Long

    class Offering(
        val queue: QueueOffer,
    ) : TransferState {
        override val id get() = queue.id
    }

    class Waiting(
        override val id: Long,
        val follow: String?,
    ) : TransferState

    class Receiving(
        override val id: Long,
        val seek: TimeMark? = null,
    ) : TransferState

    class Positioned(
        override val id: Long,
    ) : TransferState

    class Accepted(
        override val id: Long,
    ) : TransferState
}

internal class PlaybackTransfer(
    private val clock: TimeSource = TimeSource.Monotonic,
    private val loadQueue: suspend (QueueOffer, DevicePlayback) -> List<PlayerTrack>,
) {
    private var state: TransferState? = null
    private var cancelled: Long? = null
    val active get() = state?.id

    fun report(): TransferReport =
        when (val current = state) {
            is TransferState.Offering -> TransferReport(offer = current.queue)
            is TransferState.Receiving, is TransferState.Positioned -> TransferReport(receiving = current.id)
            is TransferState.Accepted -> TransferReport(receiving = current.id, accepted = current.id)
            else -> TransferReport(cancel = cancelled)
        }

    private val preparing get() = state is TransferState.Receiving || state is TransferState.Positioned

    fun disconnected(player: PlayerState) {
        if (preparing) fail(player)
    }

    fun fail(player: PlayerState) {
        cancelled = active
        reset(player)
    }

    private fun reset(player: PlayerState) {
        if (preparing) active?.let(player::release)
        state = null
    }

    suspend fun update(
        event: TransferEvent?,
        peers: List<RemoteDevice>,
        self: String?,
        player: PlayerState,
        local: PlayerControls?,
        select: (String?) -> Unit,
    ) {
        cancelled = null
        if (event == null) {
            // A third controller can miss Follow if the source has already released its revision.
            val follow = (state as? TransferState.Waiting)?.follow
            val destination = peers.firstOrNull { it.id == follow && it.playback?.revision == active }
            val interrupted = active != null && destination == null
            reset(player)
            if (destination != null) select(destination.id)
            if (interrupted) throw SetupError("Перенос прерван.")
            return
        }
        val (id, source, target, revision) = event.request
        if (active != id) {
            reset(player)
            state = TransferState.Waiting(id, null)
        }
        when (event.phase) {
            TransferPhase.Offer -> {
                require(player.request?.revision == revision)
                val queue = player.offer(id) ?: throw SetupError("Эту очередь нельзя перенести.")
                state = TransferState.Offering(queue)
            }

            TransferPhase.Prepare -> {
                val playback = checkNotNull(peers.find { it.id == source }?.playback)
                require(playback.revision == revision)
                prepare(event, playback, player, local)
            }

            TransferPhase.Wait -> {
                state = TransferState.Waiting(id, target.takeIf { self != source && self != target })
            }

            TransferPhase.Finish -> {
                state = null
                if (player.request?.revision != revision) return
                player.release(revision)
                select(target)
            }

            TransferPhase.Follow -> {
                state = null
                select(target)
            }

            TransferPhase.Done -> {
                state = null
            }
        }
    }

    private suspend fun prepare(
        event: TransferEvent,
        source: DevicePlayback,
        player: PlayerState,
        local: PlayerControls?,
    ) {
        val id = event.request.id
        val current = state
        if (current is TransferState.Waiting) {
            val offer = requireNotNull(event.queue)
            require(offer.id == id)
            val before = player.request
            val tracks = loadQueue(offer, source)
            require(player.request === before)
            player.receive(tracks, offer, source)
            state = TransferState.Receiving(id)
            return
        }
        require(player.request?.revision == id && local?.error == null)
        if (local == null || !local.canSeek) return
        val playing = source.status == PlaybackStatus.Playing
        if (current is TransferState.Receiving) {
            val target = (event.position + if (playing) TRANSFER_POLL_MS else 0L).coerceIn(0, local.progress.durationMillis - 1)
            if (current.seek == null) {
                local.seek(target)
                state = TransferState.Receiving(id, clock.markNow())
                return
            }
            val actual = local.sample?.invoke() ?: local.progress
            require(player.request?.revision == id)
            if (actual.durationMillis <= 0 || abs(actual.positionMillis - event.position) > 350) {
                check(current.seek.elapsedNow().inWholeSeconds < 4)
                if (actual.durationMillis > 0) local.seek(target)
                return
            }
            state = TransferState.Positioned(id)
        }
        if ((local.status == PlaybackStatus.Playing) != playing) {
            local.toggle()
            return
        }
        state = TransferState.Accepted(id)
    }
}
