package slopsoft.slopify

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_download
import slopsoft.slopify.resources.ic_play
import slopsoft.slopify.resources.ic_search
import slopsoft.slopify.resources.ic_yandex_music
import slopsoft.slopify.resources.ic_youtube_music

internal class SearchState(
    val scope: CoroutineScope,
    private val downloads: TrackDownloads = TrackDownloads(),
) {
    var library by mutableStateOf(true)
    var songs by mutableStateOf<List<Song>?>(null)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    val pending = mutableStateMapOf<String, SearchTrack>()
    val progress = mutableStateMapOf<String, ImportProgress>()
    var results by mutableStateOf<OnlineResults?>(null)
    var kind by mutableStateOf(SearchKind.Track)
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
        try {
            downloads.collect(queue.asFlow()) { track ->
                progress[track.id] = ImportProgress()
                try {
                    added[track.id] = add(track)
                } catch (failure: TrackUnavailable) {
                    if (selection.size == 1) throw failure
                    unavailable++
                } finally {
                    progress.remove(track.id)
                }
            }
            if (unavailable > 0) throw SetupError("Недоступно треков: $unavailable из ${selection.size}.")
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
    val canSearch = state.query.isNotBlank() && !state.searching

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

    fun submit(collection: SearchTrack? = null) {
        if (state.searching || (collection == null && !canSearch)) return
        val submitted = state.query.trim()
        focus.clearFocus()
        state.searching = true
        state.closeCollection()
        if (collection == null) state.results = null
        state.songs = null
        state.scope.launch {
            try {
                runRequest {
                    if (state.library) {
                        state.songs = searchLibrary(submitted)
                    } else {
                        val results = search(submitted, collection)
                        if (collection == null) {
                            state.results = results
                            state.kind =
                                SearchKind.entries.firstOrNull { kind -> results.items.any { it.kind == kind } } ?: SearchKind.Track
                        } else {
                            state.collection = collection
                            val matches =
                                state.results
                                    ?.items
                                    .orEmpty()
                                    .filter { it.fallback != null }
                                    .associateBy { it.id }
                            state.tracks = results.items.map { matches[it.id] ?: it }
                        }
                    }
                }
            } finally {
                state.searching = false
            }
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Поиск")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (library in listOf(true, false)) {
                FilterChip(
                    shape = CircleShape,
                    colors =
                        FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    selected = state.library == library,
                    enabled = !state.searching,
                    onClick = {
                        if (state.library != library) {
                            state.library = library
                            state.closeCollection()
                            state.songs = null
                            state.results = null
                        }
                    },
                    label = { Text(if (library) "Библиотека" else "Онлайн") },
                )
            }
        }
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
        for ((id, progress) in state.progress) {
            val current = state.pending[id] ?: continue
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(current.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(progress.label)
            }
            progress.fraction?.let { value ->
                LinearProgressIndicator(progress = { value }, modifier = Modifier.fillMaxWidth())
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.searching) {
            CircularProgressIndicator()
        }
        if (!state.searching && state.songs == null && state.results == null && state.error == null && state.progress.isEmpty()) {
            EmptyMusic(
                Res.drawable.ic_search,
                if (state.library) "Поиск в библиотеке" else "Поиск онлайн",
                "Введите название трека, альбома или имя артиста",
            )
        }
        state.songs?.let { songs ->
            if (songs.isEmpty()) Text("В библиотеке ничего не найдено.")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(songs, key = { _, song -> song.track.id }) { index, song ->
                    ListItem(
                        supportingContent = {
                            Text("${song.album.artist} · ${song.album.title}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        leadingContent = { MusicBadge(Res.drawable.ic_play) },
                        trailingContent = {
                            Row {
                                TextButton(onClick = { onOpen(song.album) }) { Text("Альбом") }
                                RatingMenu(ratings, song.track)
                            }
                        },
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier =
                            Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Воспроизвести") {
                                playSongs(songs, index)
                            },
                    ) { TrackTitle(song.track.title, song.track.providers) }
                }
            }
        }
        state.results?.takeUnless { state.searching }?.let { results ->
            val collection = state.collection
            if (collection == null) {
                if (results.unavailable.isNotBlank()) Text("Сервис «${results.unavailable}» недоступен.")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (kind in SearchKind.entries) {
                        FilterChip(
                            shape = CircleShape,
                            colors =
                                FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            selected = kind == state.kind,
                            onClick = { state.kind = kind },
                            enabled = results.items.any { it.kind == kind },
                            label = { Text(kind.label) },
                        )
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = state::closeCollection) { Text("К результатам") }
                    Text(collection.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            val tracks = state.tracks ?: results.items.filter { it.kind == state.kind }
            if (collection?.kind == SearchKind.Album && tracks.isNotEmpty()) {
                val count = tracks.count { it.id in state.added }
                val downloading = tracks.any { it.id in state.pending }
                Button(
                    enabled = !downloading && count < tracks.size,
                    onClick = { download(tracks) },
                ) {
                    Text(
                        when {
                            count == tracks.size -> "Альбом в библиотеке"
                            downloading -> "В библиотеке $count из ${tracks.size}"
                            count > 0 -> "Скачать оставшиеся (${tracks.size - count})"
                            else -> "Скачать альбом"
                        },
                    )
                }
            }
            if (tracks.isEmpty()) Text("Ничего не найдено.")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(tracks, key = SearchTrack::id) { track ->
                    if (track.kind != SearchKind.Track) {
                        ListItem(
                            supportingContent = { Text(listOf(track.artist, track.source).filter { it.isNotBlank() }.joinToString(" · ")) },
                            trailingContent = { Text("Треки", color = MaterialTheme.colorScheme.primary) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { submit(track) },
                        ) { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        return@items
                    }
                    ListItem(
                        supportingContent = {
                            val subtitle = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ")
                            Text(subtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)),
                        leadingContent = {
                            val cover = rememberCover(track.id, { loadCover(track) }, onSessionExpired)
                            SearchPlayButton(track.title, cover, enabled = selectedPreview != track.id) { onPlay(track) }
                        },
                        trailingContent = {
                            val album = state.added[track.id]
                            if (album != null) {
                                TextButton(onClick = { onOpen(album) }) { Text("Открыть") }
                            } else {
                                IconButton(enabled = track.id !in state.pending, onClick = { download(listOf(track)) }) {
                                    val fraction = state.progress[track.id]?.fraction
                                    if (fraction != null) {
                                        CircularProgressIndicator(
                                            progress = { fraction },
                                            modifier = Modifier.size(24.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            painterResource(Res.drawable.ic_download),
                                            contentDescription = "Добавить ${track.title} в библиотеку",
                                        )
                                    }
                                }
                            }
                        },
                    ) { TrackTitle(track.title, track.providers) }
                }
            }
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
