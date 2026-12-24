package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal data class PinnedPlaylist(
    val id: Long,
    val name: String,
)

internal class PlaylistPins(
    private val file: AppFile,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    var entries by mutableStateOf(emptyList<PinnedPlaylist>())
        private set
    var ready by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)

    suspend fun load() {
        lock.withLock {
            entries =
                withContext(Dispatchers.IO) {
                    if (!file.exists) return@withContext emptyList()
                    runCatching {
                        Json
                            .parseToJsonElement(file.readText())
                            .jsonArray
                            .map {
                                val item = it.jsonObject
                                PinnedPlaylist(item.getValue("id").jsonPrimitive.long, item.getValue("name").jsonPrimitive.content)
                            }.distinctBy { it.id }
                    }.getOrElse { emptyList() }
                }
            ready = true
        }
    }

    private fun update(change: (List<PinnedPlaylist>) -> List<PinnedPlaylist>) {
        scope.launch {
            lock.withLock {
                val next = change(entries)
                if (next == entries) return@withLock
                try {
                    withContext(Dispatchers.IO) {
                        val json =
                            buildJsonArray {
                                for (pin in next) {
                                    add(
                                        buildJsonObject {
                                            put("id", pin.id)
                                            put("name", pin.name)
                                        },
                                    )
                                }
                            }
                        file.writeText(json.toString())
                    }
                    entries = next
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error = "Не удалось сохранить закреплённые плейлисты."
                }
            }
        }
    }

    fun pin(playlist: Playlist) =
        update { pins ->
            if (pins.any { it.id == playlist.id }) pins else pins + PinnedPlaylist(playlist.id, playlist.name)
        }

    fun remove(id: Long) = update { pins -> pins.filterNot { it.id == id } }

    fun move(
        id: Long,
        step: Int,
    ) = update { pins ->
        val index = pins.indexOfFirst { it.id == id }
        val target = index + step
        if (index < 0 || target !in pins.indices) pins else pins.toMutableList().apply { add(target, removeAt(index)) }
    }

    fun reconcile(playlists: List<Playlist>) =
        update { pins ->
            val byId = playlists.associateBy { it.id }
            pins.mapNotNull { pin ->
                if (pin.id == LIKED) pin else byId[pin.id]?.let { pin.copy(name = it.name) }
            }
        }

    fun ordered(playlists: List<Playlist>): List<Playlist> {
        val byId = playlists.associateBy { it.id }.toMutableMap()
        return entries.mapNotNull { byId.remove(it.id) } + byId.values
    }
}
