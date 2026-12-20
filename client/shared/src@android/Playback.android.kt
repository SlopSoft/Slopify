package slopsoft.slopify

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.FileInputStream
import java.io.IOException

internal actual fun createPlayback(): Playback = AndroidPlayback()

private class AndroidPlayback : Playback {
    override val status = MutableStateFlow(PlaybackStatus.Loading)
    private var player: MediaPlayer? = null
    private var source: RangeAudioSource? = null

    override fun play(
        audio: TrackAudio,
        paused: Boolean,
    ) {
        val data = (audio as? TrackAudio.Remote)?.let(::RangeAudioSource)
        source = data
        val media = MediaPlayer()
        player = media
        try {
            media.setAudioAttributes(
                AudioAttributes
                    .Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            media.setOnPreparedListener {
                if (!paused) it.start()
                status.value = if (paused) PlaybackStatus.Paused else PlaybackStatus.Playing
            }
            media.setOnCompletionListener { status.value = PlaybackStatus.Ended }
            media.setOnErrorListener { _, _, _ ->
                status.value = if (data?.expired == true) PlaybackStatus.Expired else PlaybackStatus.Failed
                true
            }
            when (audio) {
                is TrackAudio.Local -> FileInputStream(audio.path).use { media.setDataSource(it.fd) }
                is TrackAudio.Remote -> media.setDataSource(checkNotNull(data))
            }
            media.prepareAsync()
        } catch (_: Exception) {
            close()
            status.value = if (data?.expired == true) PlaybackStatus.Expired else PlaybackStatus.Failed
        }
    }

    override fun volume(level: Float) {
        if (status.value == PlaybackStatus.Playing || status.value == PlaybackStatus.Paused) {
            player?.setVolume(level, level)
        }
    }

    override fun pause() {
        if (status.value != PlaybackStatus.Playing) return
        player?.pause()
        status.value = PlaybackStatus.Paused
    }

    override fun resume() {
        if (status.value != PlaybackStatus.Paused) return
        player?.start()
        status.value = PlaybackStatus.Playing
    }

    override fun seek(positionMillis: Long) {
        player?.seekTo(positionMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    override suspend fun progress(): PlaybackProgress {
        val media = player ?: return PlaybackProgress()
        if (status.value != PlaybackStatus.Playing && status.value != PlaybackStatus.Paused) return PlaybackProgress()
        return PlaybackProgress(media.currentPosition.toLong(), media.duration.toLong())
    }

    override fun close() {
        source?.close()
        source = null
        player?.release()
        player = null
    }
}

private class RangeAudioSource(
    private val audio: TrackAudio.Remote,
) : MediaDataSource() {
    private val requests = Job()
    private val reader = AudioRangeReader(audio.size) { start, count -> runBlocking(requests) { audio.read(start, count) } }

    @Volatile
    var expired = false
        private set

    override fun getSize(): Long = audio.size

    @Synchronized
    override fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        size: Int,
    ): Int {
        try {
            return reader.readAt(position, buffer, offset, size)
        } catch (_: SessionExpired) {
            expired = true
            throw IOException("Audio session expired")
        } catch (failure: Exception) {
            throw IOException("Audio range unavailable", failure)
        }
    }

    override fun close() {
        requests.cancel()
    }
}
