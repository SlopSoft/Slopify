package slopsoft.slopify

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class ImportedRecording(
    val album: LibraryAlbum,
    val trackId: Long?,
)

internal data class ProviderPlaylist(
    val provider: String,
    val id: String,
    val name: String,
    val count: Int,
)

internal data class ProviderPlaylists(
    val lists: List<ProviderPlaylist>,
    val tracks: List<String>,
    val unavailable: Int,
)

internal suspend fun importPlaylist(
    source: ProviderPlaylists,
    resolve: suspend (String) -> Long?,
    add: suspend (Long) -> Unit,
    progress: (Int, Int) -> Unit,
): Int {
    val added = mutableSetOf<Long>()
    val tracks = source.tracks.distinct()
    for ((index, id) in tracks.withIndex()) {
        progress(index + 1, tracks.size)
        val track =
            try {
                resolve(id)
            } catch (_: RecordingError) {
                null
            }
        if (track != null && added.add(track)) add(track)
    }
    return added.size
}

internal class PlaylistImport(
    private val scope: CoroutineScope,
    private val api: SetupApi,
    private val endpoint: Url,
    private val token: String,
    private val downloads: TrackDownloads,
    val expired: () -> Unit,
    private val refresh: () -> Unit,
) {
    var completed by mutableStateOf(0)
        private set
    var message by mutableStateOf("")
        private set
    var job by mutableStateOf<Job?>(null)
        private set

    suspend fun lists(provider: String) = api.providerPlaylists(endpoint, token, provider).lists

    fun start(list: ProviderPlaylist) {
        if (job != null) return
        message = "Получаем треки…"
        job =
            scope.launch {
                var added = 0
                try {
                    val source = api.providerPlaylists(endpoint, token, list.provider, list.id)
                    val total = source.tracks.size + source.unavailable
                    var playlist: Long? = null
                    importPlaylist(
                        source,
                        resolve = {
                            downloads.downloadOne { api.importRecording(endpoint, token, it).trackId }
                                ?: throw SetupError("Обновите сервер Slopify.")
                        },
                        add = {
                            val target = playlist ?: api.changePlaylist(endpoint, token, null, "name", list.name).also { playlist = it }
                            api.changePlaylist(endpoint, token, target, "add", it.toString())
                            added++
                        },
                        progress = { index, count -> message = "«${list.name}» · Трек $index из $count" },
                    )
                    message =
                        if (added == 0) {
                            "«${list.name}» не создан. Нет доступных треков из $total."
                        } else {
                            "«${list.name}» · Добавлено $added из $total. Пропущено из-за ошибок, недоступности или повторов: ${total - added}."
                        }
                } catch (cancelled: CancellationException) {
                    message = "Импорт остановлен. Добавлено треков: $added."
                    throw cancelled
                } catch (_: SessionExpired) {
                    expired()
                } catch (failure: Exception) {
                    message = "${(failure as? SetupError)?.message ?: "Ошибка импорта."} Добавлено треков: $added."
                } finally {
                    completed++
                    refresh()
                    job = null
                }
            }
    }
}

@Composable
internal fun ImportControls(
    importer: PlaylistImport,
    enabled: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    val job = importer.job
    if (importer.message.isNotEmpty()) Text(importer.message)
    if (job != null) {
        TextButton(onClick = { job.cancel() }) { Text("Остановить импорт") }
    } else {
        TextButton(enabled = enabled, onClick = { open = true }) { Text("Импортировать плейлист") }
    }
    if (!open) return
    var provider by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<ProviderPlaylist?>(null) }
    var lists by remember(provider) { mutableStateOf(emptyList<ProviderPlaylist>()) }
    var status by remember(provider) { mutableStateOf("Загружаем плейлисты…") }
    LaunchedEffect(provider) {
        if (provider.isEmpty()) return@LaunchedEffect
        try {
            lists = importer.lists(provider)
            status = if (lists.isEmpty()) "Плейлистов нет." else ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            importer.expired()
        } catch (failure: Exception) {
            status = (failure as? SetupError)?.message ?: "Не удалось получить плейлисты. Проверьте подключение в настройках."
        }
    }
    val list = selected
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(list?.name ?: "Импорт плейлиста") },
        text = {
            when {
                provider.isEmpty() -> {
                    Column {
                        TextButton(onClick = { provider = "yandex_music" }) { Text("Яндекс Музыка") }
                        TextButton(onClick = { provider = "youtube_music" }) { Text("YouTube Music") }
                    }
                }

                list != null -> {
                    Column {
                        if (list.count > 0) Text("Треков: ${list.count}")
                        if (list.provider == "yandex_music" && list.id == "likes") {
                            Text("Оценки треков в Slopify не изменятся.")
                        }
                        Text("Новый плейлист будет личным. Загруженные треки станут доступны всем пользователям сервера.")
                    }
                }

                status.isNotEmpty() -> {
                    Text(status)
                }

                else -> {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(lists) { entry ->
                            TextButton(modifier = Modifier.fillMaxWidth(), onClick = { selected = entry }) {
                                Text(if (entry.count > 0) "${entry.name} · ${entry.count}" else entry.name)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (list != null) {
                TextButton(onClick = {
                    open = false
                    importer.start(list)
                }) { Text("Импортировать") }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                when {
                    list != null -> selected = null
                    provider.isNotEmpty() -> provider = ""
                    else -> open = false
                }
            }) { Text(if (provider.isEmpty()) "Отмена" else "Назад") }
        },
    )
}
