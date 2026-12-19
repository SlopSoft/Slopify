package slopsoft.slopify

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.time.TimeSource

internal const val TRANSFER_POLL_MS = 80L

internal class PlaybackTransfer(
    private val loadQueue: suspend (JsonObject, JsonObject) -> List<PlayerTrack>,
) {
    var active: Long? = null
        private set
    private var following: String? = null
    private var offer: JsonObject? = null
    private var receiving: Long? = null
    private var accepted: Long? = null
    private var cancel: Long? = null
    private var seekStarted: TimeSource.Monotonic.ValueTimeMark? = null
    private var started = false

    fun report(body: JsonObjectBuilder) {
        body.put("supports_transfer", true)
        offer?.let { body.put("offer", it) }
        receiving?.let { body.put("receiving", it) }
        accepted?.let { body.put("accepted", it) }
        cancel?.let { body.put("cancel", it) }
    }

    private fun reset() {
        active = null
        following = null
        offer = null
        receiving = null
        accepted = null
        cancel = null
        seekStarted = null
        started = false
    }

    fun disconnected(player: PlayerState) {
        if (receiving != null && accepted == null) fail(player)
    }

    fun fail(player: PlayerState) {
        val id = active
        receiving?.let(player::release)
        reset()
        cancel = id
    }

    suspend fun update(
        event: JsonObject?,
        peers: List<RemoteDevice>,
        self: String?,
        player: PlayerState,
        local: PlayerControls?,
        select: (String?) -> Unit,
    ) {
        if (event == null) {
            // The source may have already cleared the transfer before a third controller polls again.
            val destination = peers.firstOrNull { it.id == following && it.playback != null && it.playback.number("revision") == active }
            if (destination != null) select(destination.id)
            val interrupted = active != null && destination == null
            if (interrupted && accepted == null) receiving?.let(player::release)
            reset()
            if (interrupted) throw SetupError("Перенос прерван.")
            return
        }
        val id = event.number("id")
        if (active != id) {
            if (accepted == null) receiving?.let(player::release)
            reset()
        }
        active = id
        offer = null
        when (event.text("phase")) {
            "offer" -> {
                require(player.request?.revision == event.number("revision"))
                offer = player.offer(id) ?: throw SetupError("Эту очередь нельзя перенести.")
            }

            "prepare" -> {
                val source = checkNotNull(peers.find { it.id == event.text("source") }?.playback)
                if (receiving != id) {
                    val before = player.request
                    val queue = event.getValue("queue").jsonObject
                    val tracks = loadQueue(queue, source)
                    require(player.request === before)
                    player.receive(id, tracks, queue, source)
                    receiving = id
                    return
                }
                require(player.request?.revision == id && local?.error == null)
                if (local == null || !local.canSeek) return
                val playing = source.text("status") == "Playing"
                if (!started) {
                    val position = event.number("position")
                    // The paused destination resumes only after checking the seek on the next sync.
                    val seekTo = (position + if (playing) TRANSFER_POLL_MS else 0L).coerceAtMost(local.progress.durationMillis - 1)
                    if (seekStarted == null) {
                        local.seek(seekTo)
                        seekStarted = TimeSource.Monotonic.markNow()
                        return
                    }
                    val actual = local.sample?.invoke() ?: local.progress
                    if (actual.durationMillis <= 0 || abs(actual.positionMillis - position) > 350) {
                        check(checkNotNull(seekStarted).elapsedNow().inWholeSeconds < 4)
                        if (actual.durationMillis > 0) local.seek(seekTo)
                        return
                    }
                    started = true
                }
                if ((local.status == PlaybackStatus.Playing) != playing) {
                    local.toggle()
                    return
                }
                accepted = id
            }

            "wait" -> {
                if (self != event.text("source") && self != event.text("target")) following = event.text("target")
            }

            "finish", "follow" -> {
                if (event.text("phase") == "finish") {
                    if (player.request?.revision != event.number("revision")) return
                    player.release(event.number("revision"))
                }
                select(event.text("target"))
                reset()
            }

            "done" -> {
                reset()
            }
        }
    }
}

internal fun previewFromQueue(
    queue: JsonObject,
    source: JsonObject,
): SearchTrack {
    val id = queue.text("preview")
    require(onlineId.matches(id) && (id.startsWith("youtube_music/") || id.startsWith("yandex/")))
    val fallback = queue["fallback"]?.jsonPrimitive?.content
    require(fallback == null || (fallback.startsWith("youtube_music/") && onlineId.matches(fallback)))
    return SearchTrack(id, source.text("title"), source.text("artist"), source.text("album"), fallback = fallback)
}
