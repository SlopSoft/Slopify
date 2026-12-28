package slopsoft.slopify

internal fun playbackState(
    request: PlaybackRequest,
    controls: PlayerControls,
): DevicePlayback {
    val track = request.track
    val player = checkNotNull(controls.player)
    return DevicePlayback(
        request.revision,
        track.title,
        track.artist,
        track.collection,
        track.album?.takeIf { it.hasCover }?.id ?: 0L,
        if (controls.error != null) PlaybackStatus.Failed else controls.status ?: PlaybackStatus.Loading,
        controls.progress,
        player.canNext,
        player.canPrevious,
        player.shuffled,
        player.repeatMode,
    )
}

internal fun PlayerControls.applyCommand(
    command: DeviceCommand,
    request: PlaybackRequest,
) {
    if (command.revision != request.revision) return
    when (command.action) {
        DeviceAction.Pause -> if (status == PlaybackStatus.Playing) toggle()
        DeviceAction.Play -> if (error != null || (status != PlaybackStatus.Playing && status != PlaybackStatus.Loading)) toggle()
        DeviceAction.Seek -> if (canSeek) seek(command.position)
        DeviceAction.Next -> if (player?.canNext == true) player.move(1)
        DeviceAction.Previous -> if (player?.canPrevious == true) player.move(-1)
        DeviceAction.Shuffle -> player?.shuffle()
        DeviceAction.Repeat -> player?.cycleRepeat()
    }
}

internal class RemoteDevice(
    val id: String,
    val name: String,
    val transferable: Boolean,
    val playback: DevicePlayback?,
) {
    val playing = playback?.status == PlaybackStatus.Playing
    val title = playback?.title

    fun track(loadCover: suspend (Long) -> ByteArray?): PlayerTrack {
        val state = checkNotNull(playback)
        return PlayerTrack(
            state.title,
            state.artist,
            state.album,
            cover = { state.cover.takeIf { it > 0 }?.let { loadCover(it) } },
        )
    }

    fun controls(send: (String, DeviceCommand) -> Unit): PlayerControls {
        val state = checkNotNull(playback)

        fun command(
            action: DeviceAction,
            position: Long = 0,
        ) = send(id, DeviceCommand(state.revision, action, position))

        val queue =
            object : QueueControls {
                override val shuffled = state.shuffle
                override val repeatMode = state.repeat
                override val canNext = state.next
                override val canPrevious = state.previous

                override fun move(step: Int) = command(if (step > 0) DeviceAction.Next else DeviceAction.Previous)

                override fun cycleRepeat() = command(DeviceAction.Repeat)

                override fun shuffle() = command(DeviceAction.Shuffle)
            }
        return PlayerControls(
            state.status,
            state.progress,
            if (state.status == PlaybackStatus.Failed) "Ошибка воспроизведения" else null,
            toggle = { command(if (playing) DeviceAction.Pause else DeviceAction.Play) },
            seek = { command(DeviceAction.Seek, it) },
            player = queue,
            deviceName = name,
        )
    }
}
