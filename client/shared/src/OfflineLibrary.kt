package slopsoft.slopify

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_download
import slopsoft.slopify.resources.ic_play

internal class DownloadRemoval(
    private val scope: CoroutineScope,
    private val offline: OfflineTracks,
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
                offline.removeDownload(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Не удалось удалить скачанный трек."
            } finally {
                removing = false
            }
            onChange(offline.downloads())
        }
    }
}

internal data class DownloadPage(
    val artist: String,
    val album: String?,
    val albumId: Long?,
) {
    fun includes(entry: DownloadedTrack): Boolean {
        if (album == null) return entry.artist == artist || artist in entry.track.artists
        if (entry.artist != artist) return false
        return entry.album == album && (albumId == null || entry.albumId == null || entry.albumId == albumId)
    }
}

internal fun PlayerTrack.downloadPage(destination: PlayerDestination) =
    when (destination) {
        PlayerDestination.Album -> DownloadPage(albumArtist, collection, downloadedAlbumId)
        is PlayerDestination.Artist -> DownloadPage(destination.name, null, null)
    }

@Composable
internal fun OfflineLibrary(
    downloads: List<DownloadedTrack>,
    page: DownloadPage?,
    removal: DownloadRemoval,
    onChange: (List<DownloadedTrack>) -> Unit,
    onPlay: (List<DownloadedTrack>, Int) -> Unit,
    onRemove: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle(page?.album ?: page?.artist ?: "Скачанные треки")
        if (page?.album != null) Text(page.artist)

        var query by rememberSaveable(page) { mutableStateOf("") }
        val matches =
            remember(downloads, query, page) {
                val term = query.trim()
                downloads.filter { (page == null || page.includes(it)) && it.matches(term) }
            }
        if (downloads.isNotEmpty()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Трек, альбом или артист") },
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            if (matches.isEmpty()) Text("Среди скачанных треков ничего не найдено.")
        }
        removal.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (downloads.isEmpty()) {
            EmptyMusic(Res.drawable.ic_download, "Скачанных треков пока нет")
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(matches, key = DownloadedTrack::id) { entry ->
                ListItem(
                    leadingContent = { MusicBadge(Res.drawable.ic_play) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    supportingContent = {
                        Text("${entry.track.credit(entry.artist)} · ${entry.album}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    trailingContent = {
                        TextButton(enabled = !removal.removing, onClick = {
                            onRemove(entry.id)
                            removal.remove(entry.id, onChange)
                        }) { Text("Удалить") }
                    },
                    modifier =
                        Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Воспроизвести") {
                            onPlay(matches, matches.indexOf(entry))
                        },
                ) { Text(entry.track.title) }
            }
        }
    }
}

internal fun DownloadedTrack.matches(query: String): Boolean =
    track.title.contains(query, ignoreCase = true) ||
        album.contains(query, ignoreCase = true) ||
        artist.contains(query, ignoreCase = true) ||
        track.artists.any { it.contains(query, ignoreCase = true) }
