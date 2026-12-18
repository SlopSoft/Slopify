package slopsoft.slopify

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.io.encoding.Base64

const val COVER_LIMIT = MAX_COVER_BYTES
typealias CoverPicker = @Composable (receive: (() -> ByteArray) -> Unit) -> () -> Unit

val LocalCoverPicker = staticCompositionLocalOf<CoverPicker> { error("Cover picker unavailable") }

internal data class AlbumEdit(
    val title: String,
    val artists: List<String>,
    val year: Int,
    val tracks: List<LibraryTrack>,
    val removed: List<Long>,
    val cover: ByteArray?,
) {
    fun json(revision: Long) =
        buildJsonObject {
            put("revision", revision)
            put("title", title)
            put("year", year)
            putJsonArray("artists") { artists.forEach { add(it) } }
            putJsonArray("removed") { removed.forEach { add(it) } }
            putJsonArray("tracks") {
                tracks.forEach { track ->
                    add(
                        buildJsonObject {
                            put("id", track.id)
                            put("title", track.title.trim())
                            put("number", track.number)
                        },
                    )
                }
            }
            cover?.let { put("cover", Base64.encode(it)) }
        }.toString()
}

internal fun List<LibraryTrack>.swapTracks(
    first: Int,
    second: Int,
): List<LibraryTrack> =
    toMutableList().apply {
        val a = this[first]
        val b = this[second]
        this[first] = b.copy(number = a.number)
        this[second] = a.copy(number = b.number)
    }

@Composable
internal fun AlbumEditor(
    album: LibraryAlbum,
    original: List<LibraryTrack>,
    currentCover: ImageBitmap?,
    save: suspend (AlbumEdit) -> Unit,
    expired: () -> Unit,
    close: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf(album.title) }
    var year by remember { mutableStateOf(album.releaseYear.toString()) }
    var artists by remember { mutableStateOf(album.artists.joinToString("\n")) }
    var tracks by remember { mutableStateOf(original) }
    var cover by remember { mutableStateOf<ByteArray?>(null) }
    var preview by remember { mutableStateOf<ImageBitmap?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<AlbumEdit?>(null) }
    val choose =
        LocalCoverPicker.current { read ->
            scope.launch {
                busy = true
                error = null
                try {
                    val data = withContext(Dispatchers.IO) { read() }
                    require(data.size in 1..COVER_LIMIT)
                    preview = AlbumThumbnails().decode(data)
                    cover = data
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error = "Выберите JPEG, PNG или WebP до 5 МиБ."
                } finally {
                    busy = false
                }
            }
        }

    fun submit(edit: AlbumEdit) {
        busy = true
        error = null
        confirm = null
        scope.launch {
            try {
                save(edit)
                close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expired()
            } catch (failure: Exception) {
                error = (failure as? SetupError)?.message ?: "Не удалось подтвердить сохранение. Обновите библиотеку."
            } finally {
                busy = false
            }
        }
    }

    fun prepare(remaining: List<LibraryTrack>) {
        val retained = remaining.mapTo(mutableSetOf()) { it.id }
        val removed = original.map { it.id }.filterNot { it in retained }
        val names =
            artists
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        val number = year.toIntOrNull()
        if (remaining.isNotEmpty() &&
            (title.isBlank() || names.isEmpty() || number == null || number !in 1..9999 || remaining.any { it.title.isBlank() })
        ) {
            error = "Укажите исполнителя, год и все названия."
            return
        }
        val edit =
            if (remaining.isEmpty()) {
                AlbumEdit(album.title, album.artists, album.releaseYear, remaining, removed, null)
            } else {
                AlbumEdit(title.trim(), names, checkNotNull(number), remaining, removed, cover)
            }
        if (removed.isEmpty()) submit(edit) else confirm = edit
    }

    val pending = confirm
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (pending.tracks.isEmpty()) "Удалить альбом «${album.title}»?" else "Удалить треки и сохранить изменения?") },
            text = {
                Text(
                    "С сервера и из всех плейлистов будут удалены треки (${pending.removed.size}). Отменить удаление нельзя.",
                )
            },
            confirmButton = { TextButton(onClick = { submit(pending) }) { Text("Удалить", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Назад") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("Редактор альбома") },
        text = {
            Column {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TrackArtwork(preview ?: currentCover, Modifier.size(56.dp), 10)
                            TextButton(enabled = !busy, onClick = choose) { Text("Сменить обложку") }
                        }
                    }
                    item {
                        OutlinedTextField(title, { title = it }, enabled = !busy, singleLine = true, label = { Text("Название альбома") })
                    }
                    item {
                        OutlinedTextField(artists, { artists = it }, enabled = !busy, label = { Text("Исполнители, по одному в строке") })
                    }
                    item {
                        OutlinedTextField(
                            year,
                            { year = it.filter { c -> c in '0'..'9' }.take(4) },
                            enabled = !busy,
                            singleLine = true,
                            label = { Text("Год выпуска") },
                        )
                    }
                    itemsIndexed(tracks, key = { _, track -> track.id }) { index, track ->
                        Column {
                            OutlinedTextField(track.title, { value ->
                                tracks = tracks.toMutableList().apply { set(index, track.copy(title = value)) }
                            }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, label = {
                                Text("Трек ${track.number}")
                            })
                            Row {
                                TextButton(enabled = !busy && index > 0, onClick = { tracks = tracks.swapTracks(index, index - 1) }) {
                                    Text("Выше")
                                }
                                TextButton(enabled = !busy && index < tracks.lastIndex, onClick = {
                                    tracks =
                                        tracks.swapTracks(
                                            index,
                                            index + 1,
                                        )
                                }) { Text("Ниже") }
                                TextButton(enabled = !busy, onClick = { tracks = tracks - track }) {
                                    Text("Убрать", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                    item {
                        if (tracks.size < original.size) Text("К удалению: ${original.size - tracks.size}")
                        TextButton(enabled = !busy, onClick = { prepare(emptyList()) }) {
                            Text("Удалить альбом", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { prepare(tracks) }) { Text(if (busy) "Подождите…" else "Сохранить") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Отмена") } },
    )
}
