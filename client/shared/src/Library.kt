package slopsoft.slopify

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_add
import slopsoft.slopify.resources.ic_check
import slopsoft.slopify.resources.ic_download

internal class SavingTrack(
    val id: Long?,
    val artist: String? = null,
) {
    val progress = DownloadProgress()
}

internal fun List<LibraryAlbum>.artistNames(): List<String> = map { it.artist }.distinct().sortedBy { it.lowercase() }

internal fun List<LibraryAlbum>.albumsByArtist(artist: String): List<LibraryAlbum> =
    filter { it.artist == artist }.sortedByDescending { it.releaseYear }

internal fun List<LibraryAlbum>.artistSongs(loadTracks: suspend (Long) -> List<LibraryTrack>): Flow<Song> =
    flow {
        for (album in this@artistSongs) {
            for (track in loadTracks(album.id)) emit(Song(album, track))
        }
    }

@Composable
internal fun Library(
    albums: List<LibraryAlbum>?,
    artist: String?,
    error: String?,
    thumbnails: AlbumThumbnails,
    loadCover: suspend (LibraryAlbum) -> ByteArray?,
    onSessionExpired: () -> Unit,
    onRetry: () -> Unit,
    onArtist: (String) -> Unit,
    onAlbum: (LibraryAlbum) -> Unit,
    onPlaylists: () -> Unit,
    onWave: () -> Unit,
    waveLoading: Boolean,
    waveError: String?,
    onDownloads: () -> Unit,
    saving: SavingTrack?,
    artistSaved: Boolean,
    downloadError: String?,
    onSaveArtist: (String, List<LibraryAlbum>) -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle(artist ?: "Библиотека")
        if (artist == null) {
            Row {
                TextButton(onClick = onWave, enabled = !waveLoading) { Text(if (waveLoading) "Запуск…" else "Волна") }
                TextButton(onClick = onPlaylists) { Text("Плейлисты") }
                TextButton(onClick = onDownloads) { Text("Скачанные") }
            }
            waveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        val releases = remember(albums, artist) { if (artist == null) albums else albums?.albumsByArtist(artist) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (artist == null) "Артисты" else "Альбомы", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (artist != null && !releases.isNullOrEmpty() && error == null) {
                val progress = saving?.takeIf { it.artist == artist }?.progress
                TextButton(enabled = saving == null && !artistSaved, onClick = { onSaveArtist(artist, releases) }) {
                    when {
                        progress != null -> {
                            DownloadIndicator(progress, Modifier.semantics { contentDescription = "Скачиваются треки артиста" })
                        }

                        artistSaved -> {
                            Text("Скачано")
                        }

                        else -> {
                            Text("Скачать всё")
                        }
                    }
                }
            }
        }
        if (artist != null && downloadError != null) Text(downloadError, color = MaterialTheme.colorScheme.error)
        when {
            error != null -> {
                Text(error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry) { Text("Повторить") }
            }

            releases == null -> {
                CircularProgressIndicator()
            }

            releases.isEmpty() -> {
                Text("В библиотеке пока нет альбомов.")
            }

            artist == null -> {
                val artists = remember(releases) { releases.artistNames() }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(artists, key = { it }) { name ->
                        ListItem(
                            headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClickLabel = "Открыть артиста") { onArtist(name) },
                        )
                    }
                }
            }

            else -> {
                val listState = rememberLazyListState()
                PrefetchAlbumCovers(listState, releases, thumbnails, loadCover, onSessionExpired)
                LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(releases, key = LibraryAlbum::id) { album ->
                        ListItem(
                            headlineContent = { Text(album.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text("${album.artist} · ${album.releaseYear}") },
                            leadingContent = {
                                val cover = rememberCover(album.id, { loadCover(album) }, onSessionExpired, thumbnails)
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
private fun PrefetchAlbumCovers(
    state: LazyListState,
    albums: List<LibraryAlbum>,
    thumbnails: AlbumThumbnails,
    loadCover: suspend (LibraryAlbum) -> ByteArray?,
    onSessionExpired: () -> Unit,
) {
    val nearby by remember(state) {
        derivedStateOf {
            val visible = state.layoutInfo.visibleItemsInfo
            when {
                visible.isEmpty() -> IntRange.EMPTY
                state.lastScrolledBackward -> (visible.first().index - 4) until visible.first().index
                else -> (visible.last().index + 1)..(visible.last().index + 4)
            }
        }
    }
    for (index in nearby) {
        val album = albums.getOrNull(index) ?: continue
        if (album.hasCover) {
            key(album.id) { rememberCover(album.id, { loadCover(album) }, onSessionExpired, thumbnails) }
        }
    }
}

@Composable
internal fun AlbumScreen(
    album: LibraryAlbum,
    onArtist: () -> Unit,
    loadTracks: suspend () -> List<LibraryTrack>,
    loadCover: suspend () -> ByteArray?,
    isSaved: (LibraryTrack) -> Boolean,
    saving: SavingTrack?,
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
            Column(Modifier.weight(1f)) {
                ScreenTitle(album.title)
                Row {
                    Text(
                        album.artist,
                        modifier = Modifier.weight(1f, fill = false).clickable(onClickLabel = "Открыть артиста", onClick = onArtist),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(" · ${album.releaseYear}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            entries?.takeIf { it.isNotEmpty() }?.let { tracks ->
                DownloadButton(
                    "альбом",
                    tracks.all(isSaved),
                    saving != null,
                    saving?.takeIf { current -> tracks.any { it.id == current.id } }?.progress,
                ) {
                    onSave(tracks.map { Song(album, it) })
                }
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
                    items(tracks, key = LibraryTrack::id) { track ->
                        ListItem(
                            headlineContent = { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingContent = { Text(track.number.toString()) },
                            trailingContent = {
                                TrackActions(Song(album, track), isSaved(track), saving, onAdd, onSave)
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
    thumbnails: AlbumThumbnails? = null,
): ImageBitmap? {
    var cover by remember(id, thumbnails) { mutableStateOf(thumbnails?.get(id)) }
    LaunchedEffect(id, thumbnails) {
        try {
            val image =
                cover ?: run {
                    val bytes = load() ?: return@LaunchedEffect
                    thumbnails?.decode(bytes) ?: withContext(Dispatchers.Default) { bytes.decodeToImageBitmap() }
                }
            thumbnails?.retain(id, image)
            cover = image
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

@Composable
internal fun TrackActions(
    song: Song,
    saved: Boolean,
    saving: SavingTrack?,
    onAdd: (LibraryTrack) -> Unit,
    onSave: (List<Song>) -> Unit,
) {
    val track = song.track
    Row {
        IconButton(onClick = { onAdd(track) }) {
            Icon(painterResource(Res.drawable.ic_add), "Добавить «${track.title}» в плейлист")
        }
        DownloadButton("«${track.title}»", saved, saving != null, saving?.takeIf { it.id == track.id }?.progress) { onSave(listOf(song)) }
    }
}

@Composable
internal fun DownloadButton(
    label: String,
    saved: Boolean,
    busy: Boolean,
    progress: DownloadProgress?,
    onClick: () -> Unit,
) {
    IconButton(enabled = !saved && !busy, onClick = onClick) {
        when {
            saved -> {
                Icon(painterResource(Res.drawable.ic_check), "Скачано · $label", tint = MaterialTheme.colorScheme.primary)
            }

            progress != null -> {
                DownloadIndicator(progress, Modifier.semantics { contentDescription = "Скачивается · $label" })
            }

            else -> {
                Icon(painterResource(Res.drawable.ic_download), "Скачать $label")
            }
        }
    }
}
