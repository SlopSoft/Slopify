package slopsoft.slopify

internal enum class RepeatMode { Off, All, One }

// Positions identify occurrences, even when two slots refer to the same track instance.
internal data class PlaybackQueue(
    val tracks: List<PlayerTrack> = emptyList(),
    val order: List<Int> = tracks.indices.toList(),
    val index: Int = 0,
    val wave: Boolean = false,
    val shuffled: Boolean = false,
    val repeat: RepeatMode = if (wave) RepeatMode.All else RepeatMode.Off,
) {
    val current get() = tracks[order[index]]
    val canNext get() = index < order.lastIndex || repeat == RepeatMode.All
    val canPrevious get() = index > 0 || repeat == RepeatMode.All

    private fun neighbor(step: Int) = tracks[order[(index + step).mod(order.size)]]

    val upcoming: PlayerTrack?
        get() =
            when {
                repeat == RepeatMode.One -> current
                canNext -> neighbor(1)
                else -> null
            }

    val bufferTracks: List<PlayerTrack>
        get() {
            if (order.isEmpty()) return emptyList()
            return listOfNotNull(
                current,
                if (canNext) neighbor(1) else null,
                if (canPrevious) neighbor(-1) else null,
            ).filter { it.cacheId != null }.distinctBy { it.cacheId }
        }

    fun move(step: Int): PlaybackQueue? {
        val target = index + step
        if (order.isEmpty() || (target !in order.indices && repeat != RepeatMode.All)) return null
        return copy(index = target.mod(order.size))
    }

    fun advance() = if (repeat == RepeatMode.One) this else move(1)

    fun cycleRepeat(): PlaybackQueue {
        if (order.isEmpty()) return this
        val modes = RepeatMode.entries
        return copy(repeat = modes[(repeat.ordinal + 1) % modes.size])
    }

    fun shuffle(): PlaybackQueue {
        val position = order.getOrNull(index) ?: return this
        val original = tracks.indices.toList()
        return if (shuffled) {
            copy(order = original, index = position, shuffled = false)
        } else {
            copy(order = listOf(position) + (original - position).shuffled(), index = 0, shuffled = true)
        }
    }

    fun without(remove: (PlayerTrack) -> Boolean): PlaybackQueue {
        val kept = tracks.indices.filterNot { remove(tracks[it]) }
        if (kept.size == tracks.size) return this
        if (kept.isEmpty()) return PlaybackQueue()
        val positions = kept.withIndex().associate { it.value to it.index }
        val before = order.take(index).count { it in positions }
        return copy(
            tracks = kept.map(tracks::get),
            order = order.mapNotNull(positions::get),
            index = before % kept.size,
        )
    }
}
