package slopsoft.slopify

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

internal class TrackDownloads {
    private val slots = Semaphore(2)

    suspend fun <T> collect(
        tracks: Flow<T>,
        download: suspend (T) -> Unit,
    ) = coroutineScope {
        tracks.collect { track ->
            // Apply backpressure before launching so even large albums only need two workers.
            ensureActive()
            slots.acquire()
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    download(track)
                } finally {
                    slots.release()
                }
            }
        }
    }
}
