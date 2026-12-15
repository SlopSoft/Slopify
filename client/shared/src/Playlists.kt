package slopsoft.slopify

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class Song(
    val album: LibraryAlbum,
    val track: LibraryTrack,
)

internal data class Playlist(
    val id: Long,
    val name: String,
    val owner: String,
    val members: List<String>,
)

@Composable
internal fun Playlists(
    api: SetupApi,
    endpoint: Url,
    token: String,
    username: String,
    selected: Long?,
    adding: LibraryTrack?,
    onSelect: (Long?) -> Unit,
    onAdded: () -> Unit,
    onPlay: (List<Song>, Int) -> Unit,
    onSave: (List<Song>) -> Unit,
    saving: Boolean,
    downloadError: String?,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var lists by remember { mutableStateOf(emptyList<Playlist>()) }
    var songs by remember { mutableStateOf(emptyList<Song>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var input by remember { mutableStateOf("") }
    val current = lists.find { it.id == selected }

    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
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
    }

    suspend fun reload() {
        lists = api.playlists(endpoint, token)
        if (selected != null) {
            songs = emptyList()
            if (lists.none { it.id == selected }) throw SetupError("Плейлист недоступен.")
            songs = api.songs(endpoint, token, selected)
        }
    }

    fun change(
        action: String,
        value: String,
        id: Long? = selected,
    ) {
        dialog = null
        runAction {
            val result = api.changePlaylist(endpoint, token, id, action, value)
            when (action) {
                "delete" -> {
                    onSelect(null)
                }

                "name" -> {
                    if (adding == null) {
                        onSelect(result)
                    } else {
                        api.changePlaylist(endpoint, token, result, "add", adding.id.toString())
                        onAdded()
                    }
                }

                "add" -> {
                    onAdded()
                }

                "remove", "up", "down" -> {
                    songs = api.songs(endpoint, token, result)
                }

                else -> {
                    reload()
                }
            }
        }
    }

    fun prompt(action: String) {
        input = if (action == "rename") current?.name.orEmpty() else ""
        dialog = action
    }

    LaunchedEffect(selected) { runAction { reload() } }
    dialog?.let { action ->
        val title =
            when (action) {
                "invite" -> "Дать доступ к редактированию"
                "rename" -> "Переименовать плейлист"
                "delete" -> "Удалить «${current?.name}»?"
                else -> "Новый плейлист"
            }
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(title) },
            text = {
                if (action == "delete") {
                    Text("Треки останутся в библиотеке.")
                } else {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { if (it.length <= 100) input = it },
                        singleLine = true,
                        label = { Text(if (action == "invite") "Имя пользователя" else "Название") },
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = action == "delete" || input.isNotBlank(), onClick = { change(action, input.trim()) }) {
                    Text(
                        when (action) {
                            "delete" -> "Удалить"
                            "invite" -> "Дать доступ"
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
            ScreenTitle(current?.name ?: if (adding == null) "Плейлисты" else "Добавить в плейлист")
            adding?.let { Text(it.title) }
            Row {
                if (selected == null) {
                    TextButton(onClick = { prompt("name") }, enabled = !busy) { Text("Создать плейлист") }
                }
                TextButton(onClick = { runAction { reload() } }, enabled = !busy) { Text("Обновить") }
                if (busy) CircularProgressIndicator()
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        if (selected == null) {
            items(lists, key = Playlist::id) { list ->
                ListItem(
                    headlineContent = { Text(list.name) },
                    supportingContent = { Text(if (list.members.isEmpty()) "Личный" else "Совместный · ${list.owner}") },
                    modifier =
                        Modifier.clickable(enabled = !busy) {
                            if (adding == null) onSelect(list.id) else change("add", adding.id.toString(), list.id)
                        },
                )
            }
        } else if (current != null) {
            item {
                Text("Владелец · ${current.owner}")
                if (current.owner == username) {
                    Row {
                        TextButton(onClick = { prompt("invite") }, enabled = !busy) { Text("Пригласить") }
                        TextButton(onClick = { prompt("rename") }, enabled = !busy) { Text("Переименовать") }
                        TextButton(onClick = { prompt("delete") }, enabled = !busy) { Text("Удалить") }
                    }
                }
            }
            items(current.members) { member ->
                ListItem(
                    headlineContent = { Text(member) },
                    trailingContent = {
                        if (current.owner == username) {
                            TextButton(onClick = { change("revoke", member) }, enabled = !busy) { Text("Убрать доступ") }
                        }
                    },
                )
            }
            item {
                if (songs.isEmpty() && !busy) Text("Откройте альбом и нажмите «В плейлист» у трека.")
                if (songs.isNotEmpty()) {
                    Row {
                        TextButton(onClick = { onPlay(songs, 0) }) { Text("Слушать") }
                        TextButton(onClick = { onSave(songs) }, enabled = !saving) {
                            Text(if (saving) "Скачивается…" else "Скачать плейлист")
                        }
                    }
                    downloadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            itemsIndexed(songs, key = { _, song -> song.track.id }) { index, song ->
                val id = song.track.id.toString()
                ListItem(
                    headlineContent = { Text(song.track.title) },
                    overlineContent = { Text(song.album.artist) },
                    supportingContent = {
                        Row {
                            TextButton(onClick = { change("up", id) }, enabled = !busy && index > 0) { Text("Вверх") }
                            TextButton(onClick = { change("down", id) }, enabled = !busy && index < songs.lastIndex) { Text("Вниз") }
                            TextButton(onClick = { change("remove", id) }, enabled = !busy) { Text("Убрать") }
                        }
                    },
                    modifier = Modifier.clickable { onPlay(songs, index) },
                )
            }
        }
    }
}
