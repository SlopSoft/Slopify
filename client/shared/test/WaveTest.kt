package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class WaveTest {
    private fun song(
        id: Long,
        vararg artists: String,
    ): PlayerTrack {
        val album = LibraryAlbum(id, "Album", artists.joinToString(), 2026, false, artists.toList())
        return PlayerTrack("$id", album.artist, album.title, { _, _ -> error("unexpected load") }, libraryId = id, album = album)
    }

    @Test
    fun playingSuggestionStartsTheOrderedWaveAndContinuesAfterEachTrack() {
        val player = PlayerState()
        val tracks = listOf(song(1, "B"), song(2, "A"), song(3, "A"))
        player.prepareWave(tracks)
        assertNull(player.request)
        assertSame(tracks[1], player.waveSuggestion)

        player.play(checkNotNull(player.waveSuggestion))
        assertNull(player.waveSuggestion)
        assertEquals(RepeatMode.All, player.repeatMode)
        for (track in listOf(tracks[1], tracks[0], tracks[2])) {
            assertSame(track, player.request?.track)
            player.ended(checkNotNull(player.request))
        }
        assertSame(tracks[1], player.request?.track)
    }

    @Test
    fun pendingWaveRespectsDislikesAndDoesNotReplaceManualPlayback() {
        val player = PlayerState()
        val tracks = listOf(song(1, "A"), song(2, "B"), song(3, "C"))
        player.prepareWave(tracks)
        player.excludeFromWave(player.waveDislikes { it != 1L })
        assertSame(tracks[1], player.waveSuggestion)

        player.play(tracks[2])
        player.prepareWave(tracks)
        assertNull(player.waveSuggestion)
        assertSame(tracks[2], player.request?.track)
        assertNull(player.upcoming)
    }

    @Test
    fun separatesArtistsIncludingCollaborations() {
        val tracks =
            listOf(song(1, "A"), song(2, "B", "a"), song(3, "C"), song(4, "D"), song(5, "E"), song(6, "F"), song(7, "G"), song(8, "H"))
        val ordered = WaveHistory().order(tracks)
        assertEquals(listOf(1L, 3L, 4L, 5L, 2L, 6L, 7L, 8L), ordered.map { it.libraryId })
    }

    @Test
    fun spreadsDominantArtistAndKeepsEveryTrack() {
        val tracks = listOf(song(1, "B"), song(2, "C"), song(3, "A"), song(4, "A"), song(5, "A"))
        val ordered = WaveHistory().order(tracks)
        assertEquals(listOf("A", "B", "A", "C", "A"), ordered.map { it.artist })
        assertEquals(tracks.toSet(), ordered.toSet())
    }

    @Test
    fun restartingDefersRecentlyPlayedTracksEvenWithOneArtist() {
        val player = PlayerState()
        val tracks = (1L..40L).map { song(it, "A") }
        player.start(tracks, wave = true)
        repeat(19) { player.ended(checkNotNull(player.request)) }
        player.start(tracks, wave = true)
        for (track in tracks.drop(20)) {
            assertSame(track, player.request?.track)
            player.move(1)
        }
    }

    @Test
    fun dislikesAlsoApplyAfterTransferAndCannotReturnOnWrap() {
        val tracks = listOf(song(1, "A"), song(2, "B"), song(3, "C"))
        val source = PlayerState()
        source.start(tracks, wave = true)
        val controls = PlayerControls(PlaybackStatus.Playing, PlaybackProgress(0, 90000), null, {}, {}, source)
        val player = PlayerState()
        player.receive(42, tracks, checkNotNull(source.offer(42)), playbackState(checkNotNull(source.request), controls))
        player.excludeFromWave(player.waveDislikes { it == 2L })
        assertSame(tracks[1], player.request?.track)
        assertSame(tracks[1], player.upcoming)
        player.excludeFromWave(setOf(2L))
        assertNull(player.request)
        assertNull(player.upcoming)
        player.start(tracks)
        player.excludeFromWave(setOf(1L))
        assertSame(tracks.first(), player.request?.track)
    }
}
