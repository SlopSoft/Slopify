package slopsoft.slopify

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_download
import slopsoft.slopify.resources.ic_play

internal class SearchState(
    val scope: CoroutineScope,
) {
    var library by mutableStateOf(true)
    var songs by mutableStateOf<List<Song>?>(null)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var adding by mutableStateOf<String?>(null)
    var results by mutableStateOf<List<SearchTrack>?>(null)
    var added by mutableStateOf(emptyMap<String, LibraryAlbum>())
    var error by mutableStateOf<String?>(null)
}

@Composable
internal fun Search(
    state: SearchState,
    searchLibrary: suspend (String) -> List<Song>,
    playSongs: (List<Song>, Int) -> Unit,
    search: suspend (String) -> List<SearchTrack>,
    add: suspend (String) -> LibraryAlbum,
    loadCover: suspend (String) -> ByteArray?,
    selectedPreview: String?,
    onPlay: (SearchTrack) -> Unit,
    onOpen: (LibraryAlbum) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val canSearch = state.query.isNotBlank() && !state.searching && state.adding == null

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

    fun submit() {
        if (!canSearch) return
        val submitted = state.query.trim()
        focus.clearFocus()
        state.searching = true
        state.results = null
        state.songs = null
        state.scope.launch {
            try {
                runRequest {
                    if (state.library) {
                        state.songs = searchLibrary(submitted)
                    } else {
                        state.results = search(submitted)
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
                    selected = state.library == library,
                    enabled = !state.searching && state.adding == null,
                    onClick = {
                        if (state.library != library) {
                            state.library = library
                            state.error = null
                            state.songs = null
                            state.results = null
                        }
                    },
                    label = { Text(if (library) "Библиотека" else "YouTube") },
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
                label = { Text(if (state.library) "Трек, альбом или артист" else "Поиск на YouTube") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                modifier = Modifier.weight(1f),
            )
            Button(enabled = canSearch, onClick = ::submit) { Text("Найти") }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.searching) {
            CircularProgressIndicator()
        }
        state.songs?.let { songs ->
            if (songs.isEmpty()) Text("В библиотеке ничего не найдено.")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(songs, key = { _, song -> song.track.id }) { index, song ->
                    ListItem(
                        headlineContent = { Text(song.track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text("${song.album.artist} · ${song.album.title}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        leadingContent = { Icon(painterResource(Res.drawable.ic_play), contentDescription = null) },
                        trailingContent = { TextButton(onClick = { onOpen(song.album) }) { Text("Альбом") } },
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier =
                            Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Воспроизвести") {
                                playSongs(songs, index)
                            },
                    )
                }
            }
        }
        state.results?.let { tracks ->
            if (tracks.isEmpty()) {
                Text("Подходящих треков не найдено.")
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(tracks, key = SearchTrack::id) { track ->
                    ListItem(
                        headlineContent = { Text(track.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text("${track.artist} · ${track.source}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)),
                        leadingContent = {
                            val cover = rememberCover(track.id, { loadCover(track.id) }, onSessionExpired)
                            SearchPlayButton(track.title, cover, enabled = selectedPreview != track.id) { onPlay(track) }
                        },
                        trailingContent = {
                            val album = state.added[track.id]
                            if (album != null) {
                                TextButton(onClick = { onOpen(album) }) { Text("Открыть") }
                            } else {
                                IconButton(enabled = state.adding == null, onClick = {
                                    state.adding = track.id
                                    state.scope.launch {
                                        try {
                                            runRequest { state.added = state.added + (track.id to add(track.id)) }
                                        } finally {
                                            state.adding = null
                                        }
                                    }
                                }) {
                                    if (state.adding == track.id) {
                                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            painterResource(Res.drawable.ic_download),
                                            contentDescription = "Добавить ${track.title} в библиотеку",
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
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
