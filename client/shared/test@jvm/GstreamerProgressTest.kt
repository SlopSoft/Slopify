package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals

class GstreamerProgressTest {
    @Test
    fun ignoresUnknownPositionDuringSeekButAcceptsRealZero() {
        val duration = 90_000_000_000L
        assertEquals(PlaybackProgress(), gstreamerProgress(-1L, duration))
        assertEquals(PlaybackProgress(35000, 90000), gstreamerProgress(35_000_000_000L, duration))
        assertEquals(PlaybackProgress(0, 90000), gstreamerProgress(0L, duration))
    }
}
