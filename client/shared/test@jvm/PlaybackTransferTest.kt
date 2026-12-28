package slopsoft.slopify

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class PlaybackTransferTest {
    private val first = PlayerTrack("Song", "Artist", "Album", libraryId = 12)
    private val second = PlayerTrack("Second", "Artist", "Album", libraryId = 19)
    private val tracks = listOf(first, second, first)
    private val player = PlayerState()
    private val sender = PlayerState().apply { start(tracks, 2) }
    private val request = checkNotNull(sender.request)
    private val transfer = TransferRequest(42, "a", "b", request.revision)
    private val progress = PlaybackProgress(2500, 10000)
    private val controls = PlayerControls(PlaybackStatus.Paused, progress, null, {}, {}, sender)
    private val source = RemoteDevice("a", "Linux", true, playbackState(request, controls))
    private val offer = checkNotNull(sender.offer(42))
    private val clock = TestTimeSource()
    private val machine = PlaybackTransfer(clock) { _, _ -> tracks }
    private var selected: String? = null

    private suspend fun prepare(local: PlayerControls? = null) {
        val event = TransferEvent(transfer, TransferPhase.Prepare, offer.takeIf { local == null }, progress.positionMillis)
        machine.update(event, listOf(source), "b", player, local) { selected = it }
    }

    @Test
    fun acceptsTheLimitAndRejectsBadPositionsBeforeChangingPlayback() {
        val full = List(4096) { first }
        player.start(full, full.lastIndex)
        player.shuffle()
        val queue = checkNotNull(player.offer(42)) as QueueOffer.Library
        assertEquals(4095, queue.order.first())
        assertEquals(queue, queue.json().queueOffer())
        assertFailsWith<IllegalArgumentException> { queue.copy(order = List(4096) { 0 }) }
        assertFailsWith<IllegalArgumentException> { queue.copy(index = 4096) }
        assertFailsWith<IllegalArgumentException> { queue.copy(tracks = queue.tracks + 12L, order = queue.order + 4096) }
        val original = player.request
        assertFailsWith<IllegalArgumentException> { player.receive(tracks, queue, checkNotNull(source.playback)) }
        assertSame(original, player.request)
        player.start(full + first)
        assertNull(player.offer(42))
    }

    @Test
    fun waitsForSeekAndKeepsAcceptedPlaybackAcrossDisconnect() =
        runBlocking {
            var sought = -1L
            val local = controls.copy(seek = { sought = it }, player = player)
            prepare()
            assertTrue(checkNotNull(player.request).startPaused)
            assertEquals(42L, machine.report().receiving)
            prepare(local)
            assertEquals(2500L, sought)
            assertNull(machine.report().accepted)
            prepare(local)
            assertEquals(42L, machine.report().accepted)
            machine.disconnected(player)
            assertEquals(42L, player.request?.revision)
            machine.update(TransferEvent(transfer, TransferPhase.Done), emptyList(), "b", player, local) {}
            assertNull(machine.active)
        }

    @Test
    fun seekTimeoutAndDisconnectReleaseOnlyPendingRevisions() =
        runBlocking {
            val local = controls.copy(progress = PlaybackProgress(0, 10000))
            prepare()
            prepare(local)
            clock += 4.seconds
            assertFailsWith<IllegalStateException> { prepare(local) }
            machine.fail(player)
            assertEquals(42L, machine.report().cancel)
            assertNull(player.request)
            prepare()
            player.play(second)
            machine.disconnected(player)
            assertSame(second, player.request?.track)
        }

    @Test
    fun staleFinishAndCommandLeaveNewTrackPlaying() =
        runBlocking {
            machine.update(TransferEvent(transfer, TransferPhase.Offer), emptyList(), "a", sender, controls) {}
            assertEquals(offer, machine.report().offer)
            sender.play(second)
            val current = checkNotNull(sender.request)
            machine.update(TransferEvent(transfer, TransferPhase.Finish), emptyList(), "a", sender, controls) { selected = it }
            assertNull(selected)
            assertSame(current, sender.request)
            controls.applyCommand(DeviceCommand(request.revision, DeviceAction.Repeat), current)
            assertEquals(RepeatMode.Off, sender.repeatMode)
        }

    @Test
    fun controllerCanMissFollowAndStillSelectTheDestination() =
        runBlocking {
            val target = RemoteDevice("b", "Phone", true, checkNotNull(source.playback).copy(revision = 42))
            machine.update(TransferEvent(transfer, TransferPhase.Wait), emptyList(), "c", player, null) {}
            machine.update(null, listOf(target), "c", player, null) { selected = it }
            assertEquals("b", selected)
        }

    @Test
    fun readsWireCommandsAndPreviewWithoutRequiringLibraryIds() {
        val response =
            Json
                .parseToJsonElement(
                    """{"self":"b","devices":[],"commands":[{"action":"seek","revision":5,"position":120}],
                    "transfer":{"phase":"prepare","id":9,"source":"a","target":"b","revision":5,"position":120,
                    "queue":{"id":9,"preview":"yandex/3-2","fallback":"youtube_music/abcdefghijk"}}}""",
                ).jsonObject
                .deviceSync()
        assertEquals(DeviceCommand(5, DeviceAction.Seek, 120), response.commands.single())
        val preview = checkNotNull(response.transfer?.queue) as QueueOffer.Preview
        assertEquals("yandex/3-2", preview.recording.path)
        assertEquals(preview, preview.json().queueOffer())
    }
}
