package slopsoft.slopify

internal const val MAX_CROSSFADE_SECONDS = 10

internal fun PlaybackProgress.shouldPreload(crossfadeSeconds: Int): Boolean =
    durationMillis > 0 && durationMillis - positionMillis <= crossfadeSeconds * 1000L + 5000

internal class Crossfade(
    private val current: Playback,
    private val next: Playback,
    seconds: Int,
) {
    private val duration = seconds * 1000L
    private var overlap = 0L
    private var started = false

    suspend fun update(progress: PlaybackProgress): Boolean {
        if (duration == 0L) return false
        val remaining = progress.durationMillis - progress.positionMillis
        val window = minOf(duration, progress.durationMillis / 2)
        if (remaining <= 0 || remaining > window + 350) return false
        if (remaining > window) return true
        when (next.status.value) {
            PlaybackStatus.Paused -> {
                if (!started) {
                    val length = next.progress().durationMillis
                    if (length <= 0 || remaining > length / 2) return true
                    next.volume(0f)
                    started = true
                }
                next.resume()
            }

            PlaybackStatus.Playing -> {
                // Shorten the ramp if the next decoder needed extra time to start.
                if (overlap == 0L) overlap = remaining
                val outgoing = (remaining.toFloat() / overlap).coerceIn(0f, 1f)
                next.volume(1f - outgoing)
                current.volume(outgoing)
            }

            else -> {
                restoreVolume()
            }
        }
        return true
    }

    fun pause() {
        if (started) next.pause()
    }

    fun restoreVolume() {
        if (overlap > 0) current.volume(1f)
        overlap = 0
    }

    fun promote(): Boolean {
        if (duration == 0L) {
            if (next.status.value != PlaybackStatus.Paused) return false
            next.resume()
            return true
        }
        if (!started || next.status.value != PlaybackStatus.Playing) return false
        next.volume(1f)
        return true
    }
}
