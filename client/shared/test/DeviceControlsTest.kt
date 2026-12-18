package slopsoft.slopify

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeviceControlsTest {
    @Test
    fun remoteButtonsUseTheHostsQueueAndTrackRevision() {
        val player = PlayerState()
        val tracks =
            listOf("First", "Second").map { title ->
                PlayerTrack(title, "Artist", "Album", load = { _, _ -> error("Remote playback must not load audio") })
            }
        player.start(tracks)
        var toggles = 0
        var position = 0L
        val local =
            PlayerControls(
                PlaybackStatus.Playing,
                PlaybackProgress(4200, 120000),
                null,
                toggle = { toggles++ },
                seek = { position = it },
                player = player,
            )
        val request = checkNotNull(player.request)
        val device =
            RemoteDevice(
                buildJsonObject {
                    put("id", "laptop")
                    put("name", "Ноутбук")
                    put("playback", playbackState(request, local))
                },
            )
        val remote =
            device.controls {
                assertEquals(JsonPrimitive("laptop"), it["target"])
                assertEquals(JsonPrimitive(request.revision), it["revision"])
                local.applyCommand(it)
            }
        assertEquals("First", device.title)
        assertEquals("Ноутбук", remote.deviceName)
        assertEquals(local.progress, remote.progress)
        remote.toggle()
        assertEquals(1, toggles)
        remote.seek(9000)
        assertEquals(9000L, position)
        val queue = checkNotNull(remote.player)
        queue.cycleRepeat()
        assertEquals(RepeatMode.All, player.repeatMode)
        queue.shuffle()
        assertTrue(player.shuffled)
        queue.move(1)
        assertEquals("Second", player.request?.track?.title)
    }
}
