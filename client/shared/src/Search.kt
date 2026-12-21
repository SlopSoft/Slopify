package slopsoft.slopify

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_download
import slopsoft.slopify.resources.ic_library
import slopsoft.slopify.resources.ic_play
import slopsoft.slopify.resources.ic_search
import slopsoft.slopify.resources.ic_yandex_music
import slopsoft.slopify.resources.ic_youtube_music
import androidx.compose.animation.core.RepeatMode as AnimationRepeatMode

private suspend fun importWithRetry(add: suspend () -> LibraryAlbum): LibraryAlbum {
    var busyDelay = 1_000L
    var retriedFetch = false
    while (true) {
        try {
            return add()
        } catch (busy: ImportBusy) {
            if (busyDelay > 8_000L) throw busy
            delay(busyDelay)
            busyDelay *= 2
        } catch (failure: RecordingFetchFailed) {
            if (retriedFetch) throw failure
            retriedFetch = true
            delay(1_000)
        }
    }
}

internal class SearchState(
    val scope: CoroutineScope,
    private val downloads: TrackDownloads = TrackDownloads(),
) {
    var request: Job? = null
    val expanded = mutableStateMapOf<SearchKind, Boolean>()
    var query by mutableStateOf("")
    var loadingCollection by mutableStateOf(false)
    val pending = mutableStateMapOf<String, SearchTrack>()
    val progress = mutableStateMapOf<String, ImportProgress>()
    var results by mutableStateOf<SearchResults?>(null)
    var collection by mutableStateOf<SearchTrack?>(null)
    var tracks by mutableStateOf<List<SearchTrack>?>(null)
    val added = mutableStateMapOf<String, LibraryAlbum>()
    var error by mutableStateOf<String?>(null)

    suspend fun importTracks(
        selection: List<SearchTrack>,
        add: suspend (SearchTrack) -> LibraryAlbum,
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
                    added[track.id] = importWithRetry { add(track) }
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

    fun closeCollection() {
        collection = null
        tracks = null
        error = null
    }
}

@Composable
internal fun Search(
    ratings: Ratings,
    state: SearchState,
    albums: List<LibraryAlbum>,
    albumCover: suspend (LibraryAlbum) -> ByteArray?,
    artistImages: ArtistImages,
    onArtist: (String) -> Unit,
    searchLibrary: suspend (String) -> List<Song>,
    playSongs: (List<Song>, Int) -> Unit,
    search: suspend (String, SearchTrack?) -> OnlineResults,
    add: suspend (List<SearchTrack>) -> Unit,
    loadCover: suspend (SearchTrack) -> ByteArray?,
    selectedPreview: String?,
    onPlay: (SearchTrack) -> Unit,
    onOpen: (LibraryAlbum) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val results = state.results
    val canSearch =
        state.query.isNotBlank() && !state.loadingCollection && (results?.loading != true || state.query.trim() != results.query)
    val thumbnails = remember { AlbumThumbnails() }
    val listState = key(results) { rememberLazyListState() }

    suspend fun runRequest(action: suspend () -> Unit) {
        state.error = null
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (failure: SetupError) {
            state.error = failure.message
        } catch (_: Exception) {
            state.error = "Не удалось связаться с сервером. Попробуйте ещё раз."
        }
    }

    fun download(selection: List<SearchTrack>) {
        state.scope.launch {
            runRequest { add(selection) }
        }
    }

    fun submit() {
        if (!canSearch) return
        focus.clearFocus()
        state.request?.cancel()
        state.closeCollection()
        state.expanded.clear()
        val submitted = SearchResults(state.query.trim())
        state.results = submitted
        state.request =
            state.scope.launch {
                runRequest { submitted.load(searchLibrary) { search(it, null) } }
            }
    }

    fun openCollection(item: SearchTrack) {
        if (state.loadingCollection || results == null) return
        state.loadingCollection = true
        state.scope.launch {
            try {
                runRequest {
                    val tracks = search(results.query, item).items
                    val matches = results.online.filter { it.fallback != null }.associateBy { it.id }
                    state.tracks = tracks.map { matches[it.id] ?: it }
                    state.collection = item
                }
            } finally {
                state.loadingCollection = false
            }
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Поиск")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = state.query,
                onValueChange = { if (it.length <= 150) state.query = it },
                label = { Text("Трек, альбом или артист") },
                shape = CircleShape,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                modifier = Modifier.weight(1f),
            )
            FilledIconButton(enabled = canSearch, onClick = { submit() }, modifier = Modifier.size(52.dp)) {
                Icon(painterResource(Res.drawable.ic_search), contentDescription = "Найти")
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (results == null) {
            EmptyMusic(Res.drawable.ic_search, "Найдите музыку", "Поиск в библиотеке, Яндекс Музыке и YouTube Music")
            return@Column
        }

        @Composable
        fun ResultRow(hit: SearchHit) {
            val online = (hit as? SearchHit.Online)?.item
            val song = (hit as? SearchHit.Track)?.song
            val album = (hit as? SearchHit.Album)?.album ?: song?.album
            val cover =
                when {
                    hit is SearchHit.Artist -> artistImages.image(hit.title, onSessionExpired, thumbnails)
                    album != null -> rememberCover(album.id to album.revision, { albumCover(album) }, onSessionExpired, thumbnails)
                    online != null -> rememberCover(online.id, { loadCover(online) }, onSessionExpired, thumbnails)
                    else -> null
                }

            fun open() {
                when (hit) {
                    is SearchHit.Track -> playSongs(results.songs, hit.index)
                    is SearchHit.Album -> onOpen(hit.album)
                    is SearchHit.Artist -> onArtist(hit.title)
                    is SearchHit.Online -> if (hit.kind == SearchKind.Track) onPlay(hit.item) else openCollection(hit.item)
                }
            }
            val playable = hit.kind == SearchKind.Track
            val enabled =
                when {
                    online == null -> true
                    playable -> selectedPreview != online.id
                    else -> !state.loadingCollection
                }
            ListItem(
                modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable(enabled = enabled, onClick = ::open),
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                leadingContent = {
                    if (playable) {
                        SearchPlayButton(hit.title, cover, enabled, ::open)
                    } else {
                        TrackArtwork(cover, Modifier.size(48.dp), if (hit.kind == SearchKind.Artist) 24 else 8)
                    }
                },
                supportingContent = {
                    Text(hit.subtitle, maxLines = if (playable) 1 else 2, overflow = TextOverflow.Ellipsis)
                },
                trailingContent = {
                    val release = song?.album ?: online?.let { state.added[it.id] }
                    if (release != null) {
                        Row {
                            IconButton(onClick = { onOpen(release) }) {
                                Icon(painterResource(Res.drawable.ic_library), "Открыть альбом")
                            }
                            if (song != null) RatingMenu(ratings, song.track)
                        }
                    } else if (online != null && playable) {
                        DownloadAction(online, state) { download(listOf(online)) }
                    }
                },
            ) { TrackTitle(hit.title, song?.track?.providers ?: online?.providers.orEmpty()) }
        }

        val collection = state.collection
        if (collection != null) {
            Text(collection.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (collection.artistPlaylist) Text("Плейлист артиста · ${collection.artist} · ${collection.source}")
            val tracks = state.tracks.orEmpty()
            if (collection.kind == SearchKind.Album && tracks.isNotEmpty()) {
                val count = tracks.count { it.id in state.added }
                val downloading = tracks.any { it.id in state.pending }
                Button(
                    enabled = !downloading && count < tracks.size,
                    onClick = { download(tracks) },
                ) {
                    Text(
                        when {
                            count == tracks.size -> if (collection.artistPlaylist) "Все треки в библиотеке" else "Альбом в библиотеке"
                            downloading -> "В библиотеке $count из ${tracks.size}"
                            count > 0 -> "Скачать оставшиеся (${tracks.size - count})"
                            collection.artistPlaylist -> "Скачать треки"
                            else -> "Скачать альбом"
                        },
                    )
                }
            }
            if (tracks.isEmpty()) Text("Ничего не найдено.")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(tracks, key = SearchTrack::id) { ResultRow(SearchHit.Online(it)) }
            }
            return@Column
        }

        val sections = remember(results, results.songs, results.online, albums) { results.sections(albums) }
        if (results.loading && sections.isEmpty()) {
            SearchPlaceholders()
            return@Column
        }
        val warnings = listOfNotNull(results.libraryError, results.onlineError)
        if (!results.loading && sections.isEmpty() && warnings.isEmpty()) {
            EmptyMusic(Res.drawable.ic_search, "Ничего не найдено", "Попробуйте другое название или имя артиста")
        }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(warnings) { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                for ((kind, hits) in sections) {
                    val expanded = state.expanded[kind] == true
                    val limit = if (kind == SearchKind.Track) 5 else 3
                    item(key = kind.name) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(kind.label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            if (hits.size > limit) {
                                TextButton(onClick = { state.expanded[kind] = !expanded }) {
                                    Text(if (expanded) "Свернуть" else "Показать все (${hits.size})")
                                }
                            }
                        }
                    }
                    items(if (expanded) hits else hits.take(limit), key = SearchHit::key) { ResultRow(it) }
                }
            }
            if (results.loading || state.loadingCollection) {
                val label = if (state.loadingCollection) "Загружаем треки" else "Ищем музыку"
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp).semantics { contentDescription = label },
                )
            }
        }
    }
}

@Composable
private fun SearchPlaceholders() {
    val colors = MaterialTheme.colorScheme
    val pulse = rememberInfiniteTransition(label = "Search")
    val opacity by pulse.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(850), AnimationRepeatMode.Reverse),
        label = "Placeholder opacity",
    )
    val tint = colors.primary.copy(alpha = 0.16f)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).semantics { contentDescription = "Ищем музыку" },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.padding(vertical = 12.dp).size(112.dp, 20.dp).background(tint, CircleShape))
        for (width in listOf(0.68f, 0.46f, 0.82f, 0.56f, 0.72f)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceContainerLow, RoundedCornerShape(14.dp))
                    .graphicsLayer { alpha = opacity }
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(40.dp).background(tint, RoundedCornerShape(8.dp)))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Box(
                        Modifier
                            .widthIn(max = 440.dp)
                            .fillMaxWidth(width)
                            .height(14.dp)
                            .background(tint, CircleShape),
                    )
                    Box(
                        Modifier
                            .widthIn(max = 360.dp)
                            .fillMaxWidth(0.42f)
                            .height(10.dp)
                            .background(tint, CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadAction(
    track: SearchTrack,
    state: SearchState,
    download: () -> Unit,
) {
    if (track.id in state.pending) {
        val progress = state.progress[track.id]
        val fraction = progress?.fraction
        Box(
            Modifier.size(48.dp).semantics { contentDescription = progress?.label ?: "В очереди" },
            contentAlignment = Alignment.Center,
        ) {
            if (fraction == null) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                CircularProgressIndicator(progress = { fraction }, modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
    } else {
        IconButton(onClick = download) {
            Icon(painterResource(Res.drawable.ic_download), "Добавить ${track.title} в библиотеку")
        }
    }
}

@Composable
private fun TrackTitle(
    title: String,
    providers: Set<String>,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if ("yandex_music" in providers) {
            Image(painterResource(Res.drawable.ic_yandex_music), "Яндекс Музыка", Modifier.size(20.dp))
        }
        if ("youtube_music" in providers) {
            Image(painterResource(Res.drawable.ic_youtube_music), "YouTube Music", Modifier.size(20.dp))
        }
        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SearchPlayButton(
    title: String,
    cover: ImageBitmap?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val play = painterResource(Res.drawable.ic_play)
    val description = "Воспроизвести $title"
    IconButton(onClick = onClick, enabled = enabled) {
        if (cover == null) {
            Icon(play, contentDescription = description)
        } else {
            Box(
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Image(cover, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.45f)))
                Icon(play, contentDescription = description, tint = Color.White.copy(alpha = if (enabled) 1f else 0.65f))
            }
        }
    }
}
