package slopsoft.slopify

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrossfadeTest {
    private val current = TestPlayback(PlaybackStatus.Playing)
    private val next = TestPlayback(PlaybackStatus.Paused)
    private val fade = Crossfade(current, next, 1)

    @Test
    fun mixesAndPromotesWithoutRestarting() =
        runBlocking {
            fade.update(PlaybackProgress(9000, 10000))
            assertEquals(0f, next.gain)
            fade.update(PlaybackProgress(9000, 10000))
            fade.update(PlaybackProgress(9500, 10000))
            assertEquals(0.5f, current.gain)
            assertEquals(0.5f, next.gain)
            fade.pause()
            assertEquals(PlaybackStatus.Paused, next.status.value)
            fade.update(PlaybackProgress(9500, 10000))
            assertTrue(fade.promote())
            assertEquals(1f, next.gain)
        }

    @Test
    fun keepsFullVolumeUntilReadyAndRecoversOnFailure() =
        runBlocking {
            next.status.value = PlaybackStatus.Loading
            fade.update(PlaybackProgress(9200, 10000))
            assertEquals(1f, current.gain)
            assertFalse(fade.promote())
            next.status.value = PlaybackStatus.Paused
            fade.update(PlaybackProgress(9400, 10000))
            fade.update(PlaybackProgress(9500, 10000))
            fade.update(PlaybackProgress(9750, 10000))
            assertEquals(0.5f, current.gain)
            next.status.value = PlaybackStatus.Failed
            fade.update(PlaybackProgress(9800, 10000))
            assertEquals(1f, current.gain)
            assertFalse(fade.promote())
        }

    @Test
    fun preloadsFiveSecondsBeforeTheTransition() {
        assertFalse(PlaybackProgress().shouldPreload(0))
        assertFalse(PlaybackProgress(4999, 10000).shouldPreload(0))
        assertTrue(PlaybackProgress(5000, 10000).shouldPreload(0))
        assertTrue(PlaybackProgress(4000, 10000).shouldPreload(1))
    }

    @Test
    fun resumesPreparedTrackOnlyAtTheEndWithoutCrossfade() =
        runBlocking {
            val transition = Crossfade(current, next, 0)
            assertFalse(transition.update(PlaybackProgress(9999, 10000)))
            assertEquals(PlaybackStatus.Paused, next.status.value)
            assertEquals(1f, current.gain)
            assertTrue(transition.promote())
            assertEquals(PlaybackStatus.Playing, next.status.value)
            assertEquals(1f, next.gain)
        }

    @Test
    fun skipsUnreadyTrackWithoutCrossfade() {
        next.status.value = PlaybackStatus.Loading
        assertFalse(Crossfade(current, next, 0).promote())
        assertEquals(PlaybackStatus.Loading, next.status.value)
    }

    @Test
    fun protectsShortTracks() =
        runBlocking {
            Crossfade(current, next, 10).update(PlaybackProgress(100, 1000))
            Crossfade(current, next, 10).update(PlaybackProgress(14000, 20000))
            assertEquals(PlaybackStatus.Paused, next.status.value)
        }

    private class TestPlayback(
        initial: PlaybackStatus,
    ) : Playback {
        override val status = MutableStateFlow(initial)
        var gain = 1f

        override fun volume(level: Float) {
            gain = level
        }

        override fun pause() {
            status.value = PlaybackStatus.Paused
        }

        override fun resume() {
            status.value = PlaybackStatus.Playing
        }

        override suspend fun progress() = PlaybackProgress(0, 10000)

        override fun play(
            audio: TrackAudio,
            paused: Boolean,
        ) = error("Unexpected restart")

        override fun seek(positionMillis: Long) = error("Unexpected seek")

        override fun close() = Unit
    }
}
