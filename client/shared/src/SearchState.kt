package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class SearchCollection(
    val item: SearchTrack,
    val tracks: List<SearchTrack>,
)

internal class SearchState(
    private val scope: CoroutineScope,
    val imports: SearchImports,
    private val searchLibrary: suspend (String) -> List<Song>,
    private val search: suspend (String, CollectionRef?) -> OnlineResults,
    private val importTrack: suspend (SearchTrack, (ImportProgress) -> Unit) -> LibraryAlbum,
    private val expired: () -> Unit,
    private val refresh: () -> Unit,
) {
    private var request: Job? = null
    val expanded = mutableStateMapOf<SearchKind, Boolean>()
    var query by mutableStateOf("")
    var results by mutableStateOf<SearchResults?>(null)
        private set
    var loadingCollection by mutableStateOf(false)
        private set
    var collection by mutableStateOf<SearchCollection?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    val canSearch: Boolean
        get() {
            val current = results
            return query.isNotBlank() && !loadingCollection && (current?.loading != true || query.trim() != current.query)
        }

    fun submit() {
        if (!canSearch) return
        request?.cancel()
        closeCollection()
        expanded.clear()
        val submitted = SearchResults(query.trim())
        results = submitted
        request = runRequest { submitted.load(searchLibrary) { search(it, null) } }
    }

    fun openCollection(item: SearchTrack) {
        val current = results ?: return
        val ref = item.ref as? CollectionRef ?: return
        if (loadingCollection) return
        loadingCollection = true
        runRequest {
            try {
                val tracks = search(current.query, ref).items
                val matches = current.online.filter { it.fallback != null }.associateBy { it.id }
                collection = SearchCollection(item, tracks.map { matches[it.id] ?: it })
            } finally {
                loadingCollection = false
            }
        }
    }

    fun closeCollection() {
        collection = null
        error = null
    }

    fun download(selection: List<SearchTrack>) {
        runRequest {
            val before = imports.added.size
            try {
                imports.importTracks(selection, importTrack)
            } finally {
                if (imports.added.size > before) refresh()
            }
        }
    }

    private fun runRequest(action: suspend () -> Unit) =
        scope.launch {
            error = null
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expired()
            } catch (failure: SetupError) {
                error = failure.message
            } catch (_: Exception) {
                error = "Не удалось связаться с сервером. Попробуйте ещё раз."
            }
        }
}
