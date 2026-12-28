package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class PlayerStateTest {
    private val player = PlayerState()
    private val tracks =
        listOf("a", "b", "c").map {
            PlayerTrack(it, "Artist", "Album", load = { _, _ -> error("Unexpected audio request") }, downloadId = it)
        }

    @Test
    fun buffersOnlyDistinctLibraryNeighborsInPlaybackOrder() {
        val songs =
            (1..5).map { id ->
                PlayerTrack("$id", "", "", load = { _, _ -> error("Unexpected load") }, cacheId = "$id")
            }

        fun ids() = player.bufferTracks.map { it.cacheId }
        player.start(songs)
        assertEquals(listOf("1", "2"), ids())
        player.move(1)
        assertEquals(listOf("2", "3", "1"), ids())
        player.move(-1)
        player.cycleRepeat()
        assertEquals(listOf("1", "2", "5"), ids())
        player.move(-1)
        assertEquals(listOf("5", "1", "4"), ids())
        player.cycleRepeat()
        assertEquals(listOf("5", "4"), ids())
        player.shuffle()
        assertEquals("5", ids().first())
        assertEquals(2, ids().size)
        player.start(listOf(songs[0], songs[1], songs[0]), 1)
        assertEquals(listOf("2", "1"), ids())
        player.start(tracks)
        assertEquals(emptyList(), ids())
    }

    @Test
    fun advancesOnceAndStopsAtEnd() {
        player.start(tracks, 1)
        val second = checkNotNull(player.request)
        player.ended(second)
        player.ended(second)
        assertSame(tracks.last(), player.request?.track)
        val last = checkNotNull(player.request)
        player.ended(last)
        assertSame(last, player.request)
        assertFalse(player.canNext)
        player.move(-1)
        assertSame(second.track, player.request?.track)
    }

    @Test
    fun promotesOnlyTheExpectedTrack() {
        player.start(tracks)
        val prepared = PlaybackRequest(checkNotNull(player.upcoming))
        player.ended(checkNotNull(player.request), prepared)
        assertSame(prepared, player.request)
        val stale = PlaybackRequest(checkNotNull(player.upcoming))
        player.cycleRepeat()
        player.cycleRepeat()
        player.ended(prepared, stale)
        assertSame(prepared.track, player.request?.track)
        assertNotSame(prepared, player.request)
    }

    @Test
    fun waveWrapsAndRepeatOneRestarts() {
        player.start(tracks, 2, wave = true)
        player.ended(checkNotNull(player.request))
        val first = checkNotNull(player.request)
        assertSame(tracks.first(), first.track)
        player.cycleRepeat()
        player.ended(first)
        assertNotSame(first, player.request)
        assertSame(first.track, player.request?.track)
        player.move(1)
        assertSame(tracks[1], player.request?.track)
    }

    @Test
    fun shufflePreservesPlaybackAndRemovedTracksStayOut() {
        player.start(tracks, 1)
        val current = player.request
        player.shuffle()
        assertSame(current, player.request)
        player.removeDownload("a")
        player.shuffle()
        assertFalse(player.canPrevious)
        player.move(1)
        assertSame(tracks.last(), player.request?.track)
        assertFalse(player.canNext)
    }

    @Test
    fun unshufflePreservesTheSelectedOccurrenceEvenForTheSameInstance() {
        val repeated = tracks.first()
        player.start(listOf(repeated, tracks[1], repeated, tracks[2]), 2)
        val current = player.request
        player.shuffle()
        player.shuffle()
        assertSame(current, player.request)
        assertSame(tracks[2], player.upcoming)
        player.move(-1)
        assertSame(tracks[1], player.request?.track)
    }
}
