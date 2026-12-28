package slopsoft.slopify

internal const val MAX_TRANSFER_TRACKS = 4096

internal sealed interface QueueOffer {
    val id: Long

    data class Library(
        override val id: Long,
        val tracks: List<Long>,
        val order: List<Int>,
        val index: Int,
        val wave: Boolean,
    ) : QueueOffer {
        init {
            require(tracks.size in 1..MAX_TRANSFER_TRACKS && tracks.all { it > 0 })
            require(index in tracks.indices && order.size == tracks.size)
            val seen = BooleanArray(tracks.size)
            for (position in order) {
                require(position in tracks.indices && !seen[position])
                seen[position] = true
            }
        }
    }

    data class Preview(
        override val id: Long,
        val recording: RecordingRef,
        val fallback: RecordingRef?,
    ) : QueueOffer {
        fun track(source: DevicePlayback) = SearchTrack(recording, source.title, source.artist, source.album, fallback = fallback)
    }
}

internal data class DevicePlayback(
    val revision: Long,
    val title: String,
    val artist: String,
    val album: String,
    val cover: Long,
    val status: PlaybackStatus,
    val progress: PlaybackProgress,
    val next: Boolean,
    val previous: Boolean,
    val shuffle: Boolean,
    val repeat: RepeatMode,
)

internal enum class DeviceAction { Play, Pause, Seek, Next, Previous, Shuffle, Repeat }

internal data class DeviceCommand(
    val revision: Long,
    val action: DeviceAction,
    val position: Long = 0,
)

internal data class TransferRequest(
    val id: Long,
    val source: String,
    val target: String,
    val revision: Long,
)

internal enum class TransferPhase { Offer, Wait, Prepare, Finish, Follow, Done }

internal data class TransferEvent(
    val request: TransferRequest,
    val phase: TransferPhase,
    val queue: QueueOffer? = null,
    val position: Long = 0,
)

internal data class TransferReport(
    val offer: QueueOffer? = null,
    val receiving: Long? = null,
    val accepted: Long? = null,
    val cancel: Long? = null,
)

internal class DeviceSync(
    val self: String?,
    val devices: List<RemoteDevice>,
    val commands: List<DeviceCommand>,
    val transfer: TransferEvent?,
)
