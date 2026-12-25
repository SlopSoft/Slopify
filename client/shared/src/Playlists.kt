package slopsoft.slopify

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_library
import slopsoft.slopify.resources.ic_like
import slopsoft.slopify.resources.ic_more
import slopsoft.slopify.resources.ic_pin
import slopsoft.slopify.resources.ic_play

// Database playlist IDs start at 1. This local selection never goes to /playlists/{id}.
internal const val LIKED = 0L

private enum class PlaylistDialog { Create, Rename, Invite, Delete }

@Composable
internal fun Playlists(
    api: PlaylistApi,
    username: String,
    pins: PlaylistPins,
    importer: PlaylistImport,
    ratings: Ratings,
    selected: Long?,
    adding: LibraryTrack?,
    onSelect: (Long?) -> Unit,
    onAdded: () -> Unit,
    onPlay: (List<Song>, Int) -> Unit,
    onSave: (List<Song>) -> Unit,
    onAdd: (LibraryTrack) -> Unit,
    loadCover: suspend (LibraryAlbum) -> ByteArray?,
    isSaved: (LibraryTrack) -> Boolean,
    saving: List<SavingTrack>,
    downloadError: String?,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var lists by remember { mutableStateOf(emptyList<Playlist>()) }
    var songs by remember { mutableStateOf(emptyList<Song>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<PlaylistDialog?>(null) }
    var input by remember { mutableStateOf("") }
    val liked = selected == LIKED
    val favorites = Playlist(LIKED, "Мне нравится", username, emptyList())
    val current = if (liked) favorites else lists.find { it.id == selected }
    var refresh by remember { mutableStateOf(0) }

    suspend fun perform(action: suspend () -> Unit) {
        busy = true
        error = null
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (failure: SetupError) {
            error = failure.message
        } catch (_: Exception) {
            error = "Не удалось связаться с сервером."
        } finally {
            busy = false
        }
    }

    fun runAction(action: suspend () -> Unit) {
        if (!busy) scope.launch { perform(action) }
    }

    suspend fun reload() {
        if (liked) {
            ratings.refresh()
            songs = api.likedSongs()
            return
        }
        lists = api.playlists()
        pins.reconcile(lists)
        if (selected != null) {
            songs = emptyList()
            if (lists.none { it.id == selected }) throw SetupError("Плейлист недоступен.")
            songs = api.playlistTracks(selected)
        }
    }

    fun change(command: PlaylistCommand) {
        dialog = null
        runAction {
            val result = api.change(command)
            when (command) {
                is PlaylistCommand.Delete -> {
                    pins.remove(command.id)
                    onSelect(null)
                }

                is PlaylistCommand.Create -> {
                    if (adding == null) {
                        onSelect(result)
                    } else {
                        api.change(PlaylistCommand.Add(result, adding.id))
                        onAdded()
                    }
                }

                is PlaylistCommand.Add -> {
                    onAdded()
                }

                is PlaylistCommand.Remove, is PlaylistCommand.Move -> {
                    songs = api.playlistTracks(result)
                }

                is PlaylistCommand.Invite, is PlaylistCommand.Revoke, is PlaylistCommand.Rename -> {
                    reload()
                }
            }
        }
    }

    fun prompt(action: PlaylistDialog) {
        input = if (action == PlaylistDialog.Rename) current?.name.orEmpty() else ""
        dialog = action
    }

    LaunchedEffect(selected, importer.completed, refresh, if (liked) ratings.revision else 0) {
        perform { reload() }
    }
    dialog?.let { action ->
        val title =
            when (action) {
                PlaylistDialog.Invite -> "Дать доступ к редактированию"
                PlaylistDialog.Rename -> "Переименовать плейлист"
                PlaylistDialog.Delete -> "Удалить «${current?.name}»?"
                else -> "Новый плейлист"
            }
        val canConfirm = !busy && (action == PlaylistDialog.Delete || input.isNotBlank())

        fun confirm() {
            if (!canConfirm) return
            val value = input.trim()
            val command =
                when (action) {
                    PlaylistDialog.Create -> PlaylistCommand.Create(value)
                    PlaylistDialog.Delete -> PlaylistCommand.Delete(checkNotNull(selected))
                    PlaylistDialog.Invite -> PlaylistCommand.Invite(checkNotNull(selected), value)
                    PlaylistDialog.Rename -> PlaylistCommand.Rename(checkNotNull(selected), value)
                }
            change(command)
        }

        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(title) },
            text = {
                if (action == PlaylistDialog.Delete) {
                    Text("Треки останутся в библиотеке.")
                } else {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { if (it.length <= 100) input = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { confirm() }),
                        label = { Text(if (action == PlaylistDialog.Invite) "Имя пользователя" else "Название") },
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = canConfirm, onClick = ::confirm) {
                    Text(
                        when (action) {
                            PlaylistDialog.Delete -> "Удалить"
                            PlaylistDialog.Invite -> "Дать доступ"
                            else -> "Сохранить"
                        },
                    )
                }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } },
        )
    }

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            if (current == null) {
                ScreenTitle(if (adding == null) "Плейлисты" else "Добавить в плейлист")
                adding?.let { Text(it.title) }
                if (adding == null && selected == null) {
                    ImportControls(importer, enabled = !busy)
                }
                Row {
                    if (selected == null) {
                        Button(onClick = { prompt(PlaylistDialog.Create) }, enabled = !busy) { Text("Создать плейлист") }
                    }
                    TextButton(onClick = { refresh++ }, enabled = !busy) { Text("Обновить") }
                }
            } else {
                val album = songs.firstOrNull { it.album.hasCover }?.album
                val cover = album?.let { rememberCover(it.id, { loadCover(it) }, onSessionExpired) }
                val colors = MaterialTheme.colorScheme
                Column(
                    Modifier.fillMaxWidth().musicPanel().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        TrackArtwork(cover, Modifier.size(84.dp), 14)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ScreenTitle(current.name)
                            Text(current.owner, style = MaterialTheme.typography.titleSmall)
                            Text("Треков · ${songs.size}", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (songs.isNotEmpty()) {
                            Button(onClick = { onPlay(songs, 0) }) {
                                Icon(painterResource(Res.drawable.ic_play), null)
                                Text("Слушать")
                            }
                            DownloadButton(
                                "плейлист",
                                songs.all { isSaved(it.track) },
                                saving.isNotEmpty(),
                                saving.firstOrNull { current -> songs.any { it.track.id == current.id } }?.progress,
                            ) {
                                onSave(songs)
                            }
                        }
                        Box(Modifier.weight(1f))
                        ActionMenu("Действия с плейлистом", !busy) { close ->
                            DropdownMenuItem(text = { Text("Обновить") }, onClick = {
                                close()
                                refresh++
                            })
                            PinActions(pins, current, close)
                            if (!liked && current.owner == username) {
                                DropdownMenuItem(text = { Text("Пригласить") }, onClick = {
                                    close()
                                    prompt(PlaylistDialog.Invite)
                                })
                                DropdownMenuItem(text = { Text("Переименовать") }, onClick = {
                                    close()
                                    prompt(PlaylistDialog.Rename)
                                })
                                DropdownMenuItem(text = { Text("Удалить плейлист", color = colors.error) }, onClick = {
                                    close()
                                    prompt(PlaylistDialog.Delete)
                                })
                            }
                        }
                    }
                }
                downloadError?.let { Text(it, color = colors.error) }
            }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        if (selected == null) {
            items(pins.ordered(if (adding == null) listOf(favorites) + lists else lists), key = Playlist::id) { list ->
                ListItem(
                    trailingContent = {
                        if (adding == null) {
                            ActionMenu("Действия с плейлистом «${list.name}»", pins.ready) { close ->
                                PinActions(pins, list, close)
                            }
                        }
                    },
                    leadingContent = {
                        MusicBadge(
                            when {
                                pins.entries.any { it.id == list.id } -> Res.drawable.ic_pin
                                list.id == LIKED -> Res.drawable.ic_like
                                else -> Res.drawable.ic_library
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    supportingContent = { Text(if (list.members.isEmpty()) "Личный" else "Совместный · ${list.owner}") },
                    modifier =
                        Modifier.clip(RoundedCornerShape(14.dp)).clickable(enabled = !busy) {
                            if (adding == null) onSelect(list.id) else change(PlaylistCommand.Add(list.id, adding.id))
                        },
                ) { Text(list.name) }
            }
        } else if (current != null) {
            items(current.members) { member ->
                ListItem(
                    trailingContent = {
                        if (!liked && current.owner == username) {
                            TextButton(onClick = { change(PlaylistCommand.Revoke(current.id, member)) }, enabled = !busy) {
                                Text("Убрать доступ")
                            }
                        }
                    },
                ) { Text(member) }
            }
            if (songs.isEmpty() && !busy && error == null) {
                item {
                    Text(if (liked) "Нажмите на сердце в плеере, чтобы добавить трек." else "Откройте альбом и нажмите «+» рядом с треком.")
                }
            }
            itemsIndexed(songs, key = { _, song -> song.track.id }) { index, song ->
                val colors = MaterialTheme.colorScheme
                val id = song.track.id
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceContainerLow)
                        .clickable(onClickLabel = "Воспроизвести") { onPlay(songs, index) }
                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${index + 1}",
                        Modifier.padding(end = 12.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(song.track.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        Text(
                            song.track.credit(song.album.artist),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    TrackActions(song, isSaved(song.track), saving, onAdd, onSave)
                    ActionMenu("Действия с треком «${song.track.title}»", !busy) { close ->
                        RatingActions(ratings, song.track.id, close)
                        if (liked) return@ActionMenu
                        if (index > 0) {
                            DropdownMenuItem(text = { Text("Вверх") }, onClick = {
                                close()
                                change(PlaylistCommand.Move(current.id, id, up = true))
                            })
                        }
                        if (index < songs.lastIndex) {
                            DropdownMenuItem(text = { Text("Вниз") }, onClick = {
                                close()
                                change(PlaylistCommand.Move(current.id, id, up = false))
                            })
                        }
                        DropdownMenuItem(text = { Text("Убрать из плейлиста", color = colors.error) }, onClick = {
                            close()
                            change(PlaylistCommand.Remove(current.id, id))
                        })
                    }
                }
            }
        }
    }
}

@Composable
internal fun RatingMenu(
    ratings: Ratings,
    track: LibraryTrack,
) {
    ActionMenu("Оценить «${track.title}»", true) { close ->
        RatingActions(ratings, track.id, close)
    }
}

@Composable
private fun ActionMenu(
    label: String,
    enabled: Boolean,
    content: @Composable (close: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled) {
            Icon(painterResource(Res.drawable.ic_more), label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            content { expanded = false }
        }
    }
}

@Composable
private fun PinActions(
    pins: PlaylistPins,
    playlist: Playlist,
    close: () -> Unit,
) {
    val index = pins.entries.indexOfFirst { it.id == playlist.id }
    if (index >= 0) {
        PinnedActions(pins, playlist.id, index, close)
    } else {
        DropdownMenuItem(text = { Text("Закрепить") }, enabled = pins.ready, onClick = {
            close()
            pins.pin(playlist)
        })
    }
}

@Composable
private fun PinnedActions(
    pins: PlaylistPins,
    id: Long,
    index: Int,
    close: () -> Unit,
) {
    if (index > 0) {
        DropdownMenuItem(text = { Text("Вверх") }, onClick = {
            close()
            pins.move(id, -1)
        })
    }
    if (index < pins.entries.lastIndex) {
        DropdownMenuItem(text = { Text("Вниз") }, onClick = {
            close()
            pins.move(id, 1)
        })
    }
    DropdownMenuItem(text = { Text("Открепить") }, onClick = {
        close()
        pins.remove(id)
    })
}

@Composable
internal fun PinnedPlaylists(
    pins: PlaylistPins,
    selected: Long?,
    onSelect: (Long) -> Unit,
) {
    if (pins.entries.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Text(
        "Закреплённые",
        modifier = Modifier.padding(start = 12.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge,
        color = colors.onSurfaceVariant,
    )
    pins.entries.forEachIndexed { index, pin ->
        key(pin.id) {
            val active = pin.id == selected
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (active) colors.primary.copy(alpha = 0.15f) else colors.surface)
                    .clickable { onSelect(pin.id) }
                    .padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painterResource(if (pin.id == LIKED) Res.drawable.ic_like else Res.drawable.ic_library),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.primary,
                )
                Text(
                    pin.name,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                )
                ActionMenu("Действия с плейлистом «${pin.name}»", true) { close ->
                    PinnedActions(pins, pin.id, index, close)
                }
            }
        }
    }
}
