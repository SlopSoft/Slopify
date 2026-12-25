package slopsoft.slopify

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class CatalogStateTest {
    @Test
    fun lateWaveNeverReplacesManualPlayback() =
        runBlocking {
            val player = PlayerState()
            val manual = PlayerTrack("Manual", "", "", { _, _ -> error("unused") })
            val suggestion = PlayerTrack("Wave", "", "", { _, _ -> error("unused") })
            val started = CompletableDeferred<Unit>()
            val response = CompletableDeferred<List<PlayerTrack>>()
            val wave =
                WaveState(player, {
                    started.complete(Unit)
                    response.await()
                }, { error("unexpected expiry") })
            val job = launch { wave.play { error("must not expand") } }
            started.await()
            player.play(manual)
            response.complete(listOf(suggestion))
            job.join()
            assertSame(manual, player.request?.track)
            assertFalse(wave.loading)
            assertNull(wave.error)
        }

    @Test
    fun photoFailureKeepsTheLastCatalogAndEditInvalidatesIt() =
        runBlocking {
            val albums = listOf(LibraryAlbum(1, "A", "B", 2026, false))
            var fail = false
            val state = CatalogState({ if (fail) throw SetupError("offline") else albums }) { error("unexpected expiry") }
            state.reload()
            fail = true
            state.refreshPhotos()
            state.reload()
            assertEquals("offline", state.error)
            assertSame(albums, state.albums)
            assertEquals(0, state.revision)
            state.edited()
            assertNull(state.albums)
            assertEquals(1, state.revision)
            fail = false
            state.reload()
            assertNull(state.error)
        }
}
