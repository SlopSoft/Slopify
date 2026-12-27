package slopsoft.slopify

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow

internal open class RecordingError(
    message: String,
) : SetupError(message)

internal class TrackUnavailable : RecordingError("Полная версия трека недоступна.")

internal class ImportBusy : SetupError("Сервер занят. Попробуйте ещё раз чуть позже.")

internal class RecordingFetchFailed : RecordingError("Сервис сейчас недоступен.")

internal suspend fun importWithRetry(
    wait: suspend (Long) -> Unit,
    add: suspend () -> LibraryAlbum,
): LibraryAlbum {
    var busyDelay = 1_000L
    var retriedFetch = false
    while (true) {
        try {
            return add()
        } catch (busy: ImportBusy) {
            if (busyDelay > 8_000L) throw busy
            wait(busyDelay)
            busyDelay *= 2
        } catch (failure: RecordingFetchFailed) {
            if (retriedFetch) throw failure
            retriedFetch = true
            wait(1_000)
        }
    }
}

internal class SearchImports(
    private val downloads: TrackDownloads = TrackDownloads(),
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    val pending = mutableStateMapOf<String, SearchTrack>()
    val progress = mutableStateMapOf<String, ImportProgress>()
    val added = mutableStateMapOf<String, LibraryAlbum>()

    suspend fun importTracks(
        selection: List<SearchTrack>,
        add: suspend (SearchTrack, (ImportProgress) -> Unit) -> LibraryAlbum,
    ) {
        val queue = selection.distinctBy { it.id }.filter { it.id !in added && it.id !in pending }
        if (queue.isEmpty()) return
        pending.putAll(queue.associateBy { it.id })
        var unavailable = 0
        var busy: ImportBusy? = null
        try {
            downloads.collect(queue.asFlow()) { track ->
                if (busy != null) return@collect
                progress[track.id] = ImportProgress()
                try {
                    added[track.id] = importWithRetry(wait) { add(track) { progress[track.id] = it } }
                } catch (failure: ImportBusy) {
                    // Let the other active request finish before offering a retry.
                    busy = failure
                } catch (failure: RecordingError) {
                    if (selection.size == 1) throw failure
                    unavailable++
                } finally {
                    progress.remove(track.id)
                }
            }
            busy?.let { throw it }
            if (unavailable > 0) throw SetupError("Не удалось скачать треков: $unavailable из ${queue.size}.")
        } finally {
            queue.forEach { pending.remove(it.id) }
        }
    }
}
