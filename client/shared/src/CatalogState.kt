package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class CatalogState(
    private val load: suspend () -> List<LibraryAlbum>,
    private val expired: () -> Unit,
) {
    var albums by mutableStateOf<List<LibraryAlbum>?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var revision by mutableStateOf(0)
        private set
    var photoRevision by mutableStateOf(0)
        private set

    fun refresh() {
        revision++
    }

    fun edited() {
        albums = null
        refresh()
    }

    fun refreshPhotos() {
        photoRevision++
    }

    suspend fun reload() {
        error = null
        try {
            val result = load()
            currentCoroutineContext().ensureActive()
            albums = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            expired()
        } catch (failure: Exception) {
            error = (failure as? SetupError)?.message ?: "Не удалось загрузить библиотеку."
        }
    }
}

internal class WaveState(
    private val player: PlayerState,
    private val load: suspend () -> List<PlayerTrack>,
    private val expired: () -> Unit,
) {
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var unavailable by mutableStateOf(false)
        private set

    suspend fun play(expandPlayer: () -> Unit) {
        val suggestion = player.waveSuggestion
        if (suggestion != null) {
            player.play(suggestion)
            expandPlayer()
        } else {
            request(expandPlayer)
        }
    }

    suspend fun prepare() {
        if (player.request == null) request(null)
    }

    private suspend fun request(expandPlayer: (() -> Unit)?) {
        val previous = player.request
        loading = true
        error = null
        unavailable = false
        try {
            val tracks = load()
            currentCoroutineContext().ensureActive()
            if (player.request !== previous) return
            if (expandPlayer == null) {
                player.prepareWave(tracks)
            } else if (tracks.isEmpty()) {
                error = "Нет треков для «Волны». Добавьте музыку или снимите дизлайки."
            } else {
                player.start(tracks, wave = true)
                expandPlayer()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            expired()
        } catch (_: Exception) {
            unavailable = true
            if (expandPlayer != null) error = "Не удалось запустить Волну."
        } finally {
            loading = false
        }
    }
}
