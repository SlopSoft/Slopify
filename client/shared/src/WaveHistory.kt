package slopsoft.slopify

private const val TRACK_WINDOW = 20
private const val ARTIST_WINDOW = 3

private class WaveEntry(
    track: PlayerTrack,
) {
    val id = track.libraryId
    val artists = (track.album?.artists ?: listOf(track.artist)).map { it.trim().lowercase() }.toSet()

    fun overlaps(other: WaveEntry) = artists.any(other.artists::contains)
}

internal class WaveHistory {
    private val recent = ArrayDeque<WaveEntry>()

    fun record(track: PlayerTrack) {
        if (recent.size == TRACK_WINDOW) recent.removeFirst()
        recent.addLast(WaveEntry(track))
    }

    // Keep the server's weighted order as the tie-breaker. Relax the oldest
    // restriction first when a small library runs out of fresh choices.
    fun order(tracks: List<PlayerTrack>): List<PlayerTrack> {
        val remaining = tracks.map { it to WaveEntry(it) }.toMutableList()
        val counts =
            remaining
                .flatMap { it.second.artists }
                .groupingBy { it }
                .eachCount()
                .toMutableMap()
        val lastTracks = recent.takeLast(minOf(TRACK_WINDOW, tracks.size / 2))
        val lastArtists = recent.takeLast(ARTIST_WINDOW).toMutableList()
        val firstArtists = mutableListOf<WaveEntry>()
        return buildList {
            while (remaining.isNotEmpty()) {
                val next =
                    remaining.minBy { (_, entry) ->
                        val track = lastTracks.indexOfLast { it.id == entry.id }
                        if (track >= 0) return@minBy ARTIST_WINDOW + track

                        // Consider both sides of the loop near the end of the queue.
                        val last = lastArtists.indexOfLast(entry::overlaps)
                        val previous = if (last < 0) ARTIST_WINDOW + 1 else lastArtists.size - last
                        val first = firstArtists.indexOfFirst(entry::overlaps)
                        val wrap = if (first < 0) ARTIST_WINDOW + 1 else remaining.size + first
                        val gap = minOf(previous, wrap)

                        // Spread a dominant artist before only their songs remain.
                        val dominant = entry.artists.any { counts.getValue(it) * 2 > remaining.size }
                        if (dominant && gap > 1) -ARTIST_WINDOW - 2 else -gap
                    }
                remaining.remove(next)
                next.second.artists.forEach { counts[it] = counts.getValue(it) - 1 }
                add(next.first)
                if (firstArtists.size < ARTIST_WINDOW) firstArtists.add(next.second)
                if (lastArtists.size == ARTIST_WINDOW) lastArtists.removeAt(0)
                lastArtists.add(next.second)
            }
        }
    }
}
