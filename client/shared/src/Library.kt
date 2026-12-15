package slopsoft.slopify

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap

@Composable
internal fun Library(
    albums: List<LibraryAlbum>?,
    error: String?,
    loadCover: suspend (LibraryAlbum) -> ByteArray?,
    onSessionExpired: () -> Unit,
    onRetry: () -> Unit,
    onAlbum: (LibraryAlbum) -> Unit,
    onPlaylists: () -> Unit,
    onWave: () -> Unit,
    waveLoading: Boolean,
    waveError: String?,
    onDownloads: () -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Библиотека")
        Row {
            TextButton(onClick = onWave, enabled = !waveLoading) { Text(if (waveLoading) "Запуск…" else "Волна") }
            TextButton(onClick = onPlaylists) { Text("Плейлисты") }
            TextButton(onClick = onDownloads) { Text("Скачанные") }
        }
        waveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        when {
            error != null -> {
                Text(error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry) { Text("Повторить") }
            }

            albums == null -> {
                CircularProgressIndicator()
            }

            albums.isEmpty() -> {
                Text("В библиотеке пока нет альбомов.")
            }

            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(albums, key = LibraryAlbum::id) { album ->
                        ListItem(
                            headlineContent = { Text(album.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text("${album.artist} · ${album.releaseYear}") },
                            leadingContent = {
                                val cover = rememberCover(album.id, { loadCover(album) }, onSessionExpired)
                                TrackArtwork(cover, Modifier.size(48.dp), 10)
                            },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClickLabel = "Открыть альбом") { onAlbum(album) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AlbumScreen(
    album: LibraryAlbum,
    loadTracks: suspend () -> List<LibraryTrack>,
    loadCover: suspend () -> ByteArray?,
    isSaved: (LibraryTrack) -> Boolean,
    saving: Long?,
    downloadError: String?,
    onSave: (List<Song>) -> Unit,
    onAdd: (LibraryTrack) -> Unit,
    onPlay: (List<LibraryTrack>, Int) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val cover = rememberCover(album.id, loadCover, onSessionExpired)
    var retry by remember(album.id) { mutableStateOf(0) }
    var entries by remember(album.id) { mutableStateOf<List<LibraryTrack>?>(null) }
    var error by remember(album.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(album.id, retry) {
        error = null
        try {
            entries = loadTracks()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (failure: SetupError) {
            error = failure.message
        } catch (_: Exception) {
            error = "Не удалось загрузить треки."
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TrackArtwork(cover, Modifier.size(76.dp), 12)
            Column {
                ScreenTitle(album.title)
                Text("${album.artist} · ${album.releaseYear}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        downloadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val failure = error
        val tracks = entries
        when {
            failure != null -> {
                Text(failure, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retry++ }) { Text("Повторить") }
            }

            tracks == null -> {
                CircularProgressIndicator()
            }

            tracks.isEmpty() -> {
                Text("В этом альбоме пока нет треков.")
            }

            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item {
                        TextButton(enabled = saving == null && !tracks.all(isSaved), onClick = { onSave(tracks.map { Song(album, it) }) }) {
                            Text(if (tracks.all(isSaved)) "Альбом скачан" else "Скачать альбом")
                        }
                    }
                    items(tracks, key = LibraryTrack::id) { track ->
                        ListItem(
                            headlineContent = { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingContent = { Text(track.number.toString()) },
                            supportingContent = {
                                TextButton(onClick = { onAdd(track) }) { Text("В плейлист") }
                            },
                            trailingContent = {
                                if (isSaved(track)) {
                                    Text("Скачан", style = MaterialTheme.typography.bodySmall)
                                } else {
                                    TextButton(enabled = saving == null, onClick = { onSave(listOf(Song(album, track))) }) {
                                        Text(if (saving == track.id) "Скачивается…" else "Скачать")
                                    }
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClickLabel = "Воспроизвести") { onPlay(tracks, tracks.indexOf(track)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberCover(
    id: Any,
    load: suspend () -> ByteArray?,
    onSessionExpired: () -> Unit,
): ImageBitmap? {
    var cover by remember(id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(id) {
        try {
            val bytes = load()
            cover = bytes?.let { withContext(Dispatchers.Default) { it.decodeToImageBitmap() } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (_: Exception) {
            cover = null
        }
    }
    return cover
}
