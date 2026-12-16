package slopsoft.slopify

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class DownloadRemoval(
    private val scope: CoroutineScope,
    private val storage: AppStorage,
) {
    var removing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun remove(
        id: String,
        onChange: (List<DownloadedTrack>) -> Unit,
    ) {
        if (removing) return
        removing = true
        error = null
        scope.launch {
            try {
                storage.removeDownload(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Не удалось удалить скачанный трек."
            } finally {
                removing = false
            }
            onChange(storage.downloads())
        }
    }
}

@Composable
internal fun OfflineLibrary(
    downloads: List<DownloadedTrack>,
    removal: DownloadRemoval,
    onChange: (List<DownloadedTrack>) -> Unit,
    onPlay: (List<DownloadedTrack>, Int) -> Unit,
    onRemove: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Скачанные треки")
        var query by rememberSaveable { mutableStateOf("") }
        val matches = remember(downloads, query) { downloads.filter { it.matches(query.trim()) } }
        if (downloads.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Трек, альбом или артист") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            if (matches.isEmpty()) Text("Среди скачанных треков ничего не найдено.")
        }
        removal.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (downloads.isEmpty()) {
            Text("Скачанных треков пока нет.")
        }
        LazyColumn {
            items(matches, key = DownloadedTrack::id) { entry ->
                ListItem(
                    headlineContent = { Text(entry.track.title) },
                    supportingContent = { Text("${entry.artist} · ${entry.album}") },
                    trailingContent = {
                        TextButton(enabled = !removal.removing, onClick = {
                            onRemove(entry.id)
                            removal.remove(entry.id, onChange)
                        }) { Text("Удалить") }
                    },
                    modifier = Modifier.clickable(onClickLabel = "Воспроизвести") { onPlay(matches, matches.indexOf(entry)) },
                )
            }
        }
    }
}

internal fun DownloadedTrack.matches(query: String): Boolean =
    track.title.contains(query, ignoreCase = true) ||
        album.contains(query, ignoreCase = true) ||
        artist.contains(query, ignoreCase = true)
