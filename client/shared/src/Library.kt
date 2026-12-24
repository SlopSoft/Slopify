package slopsoft.slopify

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_add
import slopsoft.slopify.resources.ic_check
import slopsoft.slopify.resources.ic_download
import slopsoft.slopify.resources.ic_library
import slopsoft.slopify.resources.ic_play

@Composable
internal fun ArtistLine(
    names: List<String>,
    linked: Boolean = true,
    onArtist: (String) -> Unit,
) {
    if (names.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        names.forEachIndexed { index, name ->
            if (index > 0) Text(", ", color = colors.onSurfaceVariant)
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (linked) colors.primary else colors.onSurfaceVariant,
                maxLines = 1,
                modifier = if (linked) Modifier.clickable(onClickLabel = "Открыть артиста") { onArtist(name) } else Modifier,
            )
        }
    }
}

internal class SavingTrack(
    val id: Long,
    val artist: String? = null,
) {
    val progress = DownloadProgress()
}

internal class ArtistImages(
    albums: List<LibraryAlbum>,
    private val loadPhoto: suspend (Long) -> ByteArray?,
    private val loadCover: suspend (LibraryAlbum) -> ByteArray?,
) {
    private val photos = mutableMapOf<String, Long>()
    private val covers = mutableMapOf<String, LibraryAlbum>()

    init {
        val byRelease = compareBy<LibraryAlbum>({ it.releaseYear }, { it.id })
        for (album in albums) {
            photos.putAll(album.artistPhotos)
            if (!album.hasCover) continue
            for (name in album.creditedArtists) {
                val previous = covers[name]
                if (previous == null || byRelease.compare(album, previous) > 0) covers[name] = album
            }
        }
    }

    val hasMissingPhotos = albums.any { album -> album.creditedArtists.any { it !in photos } }

    suspend fun load(name: String): ByteArray? {
        val photo = photos[name]?.let { loadPhoto(it) }
        return photo ?: covers[name]?.let { loadCover(it) }
    }

    @Composable
    fun image(
        name: String,
        onSessionExpired: () -> Unit,
        thumbnails: AlbumThumbnails? = null,
    ): ImageBitmap? {
        val album = covers[name]
        val id = photos[name]?.let { "photo/$it" } ?: album?.let { it.id to it.revision } ?: return null
        return rememberCover(id, { load(name) }, onSessionExpired, thumbnails)
    }
}

internal fun List<LibraryAlbum>.artistNames(): List<String> = flatMap { it.creditedArtists }.distinct().sortedBy { it.lowercase() }

internal fun List<LibraryAlbum>.albumsByArtist(artist: String): List<LibraryAlbum> =
    filter { artist in it.creditedArtists }.sortedByDescending { it.releaseYear }

internal fun List<LibraryAlbum>.artistSongs(
    artist: String,
    loadTracks: suspend (Long) -> List<LibraryTrack>,
): Flow<Song> =
    flow {
        for (album in this@artistSongs) {
            for (track in loadTracks(album.id)) {
                if (artist in album.artists || artist in track.artists) emit(Song(album, track))
            }
        }
    }

@Composable
internal fun LibraryHeader(
    onDownloads: () -> Unit,
    onPlaylists: (() -> Unit)? = null,
    onWave: (() -> Unit)? = null,
    waveLoading: Boolean = false,
    waveError: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Библиотека")
        WaveButton(waveLoading, onWave)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LibraryShortcut("Плейлисты", Res.drawable.ic_library, Modifier.weight(1f), onPlaylists)
            LibraryShortcut("Скачанные", Res.drawable.ic_download, Modifier.weight(1f), onDownloads)
        }
        waveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("Артисты", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun Library(
    albums: List<LibraryAlbum>?,
    artist: String?,
    error: String?,
    thumbnails: AlbumThumbnails,
    artistImages: ArtistImages,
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
    saving: List<SavingTrack>,
    artistSaved: Boolean,
    downloadError: String?,
    onSaveArtist: (String, List<LibraryAlbum>) -> Unit,
) {
    if (artist == null) {
        val artists = remember(albums) { albums?.artistNames() }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(236.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LibraryHeader(onDownloads, onPlaylists, onWave, waveLoading, waveError)
                    val colors = MaterialTheme.colorScheme
                    when {
                        error != null -> {
                            Text(error, color = colors.error)
                            TextButton(onClick = onRetry) { Text("Повторить") }
                        }

                        artists == null -> {
                            CircularProgressIndicator()
                        }

                        artists.isEmpty() -> {
                            EmptyMusic(
                                Res.drawable.ic_library,
                                "В библиотеке пока нет альбомов",
                                "Добавьте музыку через онлайн-поиск",
                            )
                        }
                    }
                }
            }
            if (artists != null && error == null) {
                items(artists, key = { it }) { name ->
                    ArtistCard(name, artistImages.image(name, onSessionExpired, thumbnails)) { onArtist(name) }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TrackArtwork(artistImages.image(artist, onSessionExpired), Modifier.size(112.dp), 56)
            ScreenTitle(artist)
        }
        val releases = remember(albums, artist) { albums?.albumsByArtist(artist) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Альбомы", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (!releases.isNullOrEmpty() && error == null) {
                val progress = saving.firstOrNull { it.artist == artist }?.progress
                TextButton(enabled = saving.isEmpty() && !artistSaved, onClick = { onSaveArtist(artist, releases) }) {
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
        if (downloadError != null) Text(downloadError, color = MaterialTheme.colorScheme.error)
        when {
            error != null -> {
                Text(error, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry) { Text("Повторить") }
            }

            releases == null -> {
                CircularProgressIndicator()
            }

            releases.isEmpty() -> {
                EmptyMusic(Res.drawable.ic_library, "У артиста пока нет альбомов")
            }

            else -> {
                val listState = rememberLazyListState()
                PrefetchAlbumCovers(listState, releases, thumbnails, loadCover, onSessionExpired)
                LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(releases, key = LibraryAlbum::id) { album ->
                        ListItem(
                            supportingContent = { Text("${album.artist} · ${album.releaseYear}") },
                            leadingContent = {
                                val cover = rememberCover(album.id to album.revision, { loadCover(album) }, onSessionExpired, thumbnails)
                                TrackArtwork(cover, Modifier.size(56.dp), 12)
                            },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClickLabel = "Открыть альбом") { onAlbum(album) },
                        ) { Text(album.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryShortcut(
    label: String,
    icon: DrawableResource,
    modifier: Modifier,
    onClick: (() -> Unit)?,
) {
    Row(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.085f))
            .clickable(role = Role.Button, enabled = onClick != null) { onClick?.invoke() }
            .heightIn(min = 50.dp)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.labelLarge)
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
            key(album.id, album.revision) { rememberCover(album.id to album.revision, { loadCover(album) }, onSessionExpired, thumbnails) }
        }
    }
}

@Composable
internal fun AlbumScreen(
    ratings: Ratings,
    album: LibraryAlbum,
    editAlbum: (suspend (AlbumEdit) -> Unit)?,
    onArtist: (String) -> Unit,
    loadTracks: suspend () -> List<LibraryTrack>,
    loadCover: suspend () -> ByteArray?,
    isSaved: (LibraryTrack) -> Boolean,
    saving: List<SavingTrack>,
    downloadError: String?,
    onSave: (List<Song>) -> Unit,
    onAdd: (LibraryTrack) -> Unit,
    onPlay: (List<LibraryTrack>, Int) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val cover = rememberCover(album.id to album.revision, loadCover, onSessionExpired)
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
        Row(
            Modifier.fillMaxWidth().musicPanel().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TrackArtwork(cover, Modifier.size(84.dp), 14)
            Column(Modifier.weight(1f)) {
                ScreenTitle(album.title)
                ArtistLine(album.artists, onArtist = onArtist)
                Text(album.releaseYear.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            entries?.takeIf { it.isNotEmpty() }?.let { tracks ->
                DownloadButton(
                    "альбом",
                    tracks.all(isSaved),
                    saving.isNotEmpty(),
                    saving.firstOrNull { current -> tracks.any { it.id == current.id } }?.progress,
                ) {
                    onSave(tracks.map { Song(album, it) })
                }
            }
        }
        if (editAlbum != null) {
            entries?.let { tracks ->
                var editing by remember(album) { mutableStateOf(false) }
                TextButton(onClick = { editing = true }) { Text("Изменить альбом и треки") }
                if (editing) AlbumEditor(album, tracks, cover, editAlbum, onSessionExpired) { editing = false }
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
                            leadingContent = { Text(track.number.toString()) },
                            supportingContent =
                                if (track.artists.isEmpty()) {
                                    null
                                } else {
                                    { Text(track.credit(album.artist), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                },
                            trailingContent = {
                                Row {
                                    TrackActions(Song(album, track), isSaved(track), saving, onAdd, onSave)
                                    RatingMenu(ratings, track)
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClickLabel = "Воспроизвести") { onPlay(tracks, tracks.indexOf(track)) },
                        ) { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }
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
    saving: List<SavingTrack>,
    onAdd: (LibraryTrack) -> Unit,
    onSave: (List<Song>) -> Unit,
) {
    val track = song.track
    Row {
        IconButton(onClick = { onAdd(track) }) {
            Icon(painterResource(Res.drawable.ic_add), "Добавить «${track.title}» в плейлист")
        }
        val progress = saving.firstOrNull { it.id == track.id }?.progress
        DownloadButton("«${track.title}»", saved, progress != null || saving.size >= 2, progress) { onSave(listOf(song)) }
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

@Composable
private fun ArtistCard(
    name: String,
    image: ImageBitmap?,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(colors.onSurface.copy(alpha = 0.065f))
            .clickable(onClickLabel = "Открыть артиста") { onClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TrackArtwork(image, Modifier.size(46.dp), 23)
        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun WaveButton(
    waveLoading: Boolean,
    onWave: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .musicPanel()
            .soundWaves(colors.primary)
            .clickable(role = Role.Button, enabled = onWave != null && !waveLoading) { onWave?.invoke() }
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            painterResource(Res.drawable.ic_play),
            contentDescription = null,
            tint = colors.onPrimary,
            modifier = Modifier.size(44.dp).background(colors.primary, CircleShape).padding(10.dp),
        )
        Text(
            if (waveLoading) "Запуск…" else "Волна",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
    }
}
