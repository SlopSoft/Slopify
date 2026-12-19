package slopsoft.slopify

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SleepInhibitorTest {
    @Test
    fun releasesOnPlaybackInterruptionAndClose() =
        runBlocking {
            withTimeout(5000) {
                val status = MutableStateFlow(PlaybackStatus.Loading)
                val held = Channel<Boolean>(Channel.UNLIMITED)
                val observer =
                    launch {
                        inhibitSleepDuringPlayback(status) {
                            held.trySend(true)
                            AutoCloseable { held.trySend(false) }
                        }
                    }
                for (state in PlaybackStatus.entries - PlaybackStatus.Playing) {
                    status.value = PlaybackStatus.Playing
                    assertTrue(held.receive())
                    status.value = state
                    assertFalse(held.receive())
                }
                status.value = PlaybackStatus.Playing
                assertTrue(held.receive())
                observer.cancelAndJoin()
                assertFalse(held.receive())
            }
        }
}
