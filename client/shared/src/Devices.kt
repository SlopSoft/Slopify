package slopsoft.slopify

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long

internal fun playbackState(
    request: PlaybackRequest,
    controls: PlayerControls,
): JsonObject {
    val track = request.track
    val player = checkNotNull(controls.player)
    return buildJsonObject {
        put("revision", request.revision)
        put("title", track.title.take(512))
        put("artist", track.artist.take(512))
        put("album", track.collection.take(512))
        put("cover", track.album?.takeIf { it.hasCover }?.id ?: 0L)
        put("status", if (controls.error != null) "Failed" else controls.status?.name ?: "Loading")
        put("position", controls.progress.positionMillis.coerceAtLeast(0))
        put("duration", controls.progress.durationMillis.coerceAtLeast(0))
        put("next", player.canNext)
        put("previous", player.canPrevious)
        put("shuffle", player.shuffled)
        put("repeat", player.repeatMode.name)
    }
}

internal fun PlayerControls.applyCommand(command: JsonObject) {
    when (command.text("action")) {
        "pause" -> if (status == PlaybackStatus.Playing) toggle()
        "play" -> if (error != null || (status != PlaybackStatus.Playing && status != PlaybackStatus.Loading)) toggle()
        "seek" -> if (canSeek) seek(command.number("position"))
        "next" -> if (player?.canNext == true) player.move(1)
        "previous" -> if (player?.canPrevious == true) player.move(-1)
        "shuffle" -> player?.shuffle()
        "repeat" -> player?.cycleRepeat()
    }
}

internal class RemoteDevice(
    json: JsonObject,
) {
    val id = json.text("id")
    val name = json.text("name")
    val playback = json["playback"] as? JsonObject
    val playing = playback?.text("status") == "Playing"
    val title = playback?.text("title")

    fun track(loadCover: suspend (Long) -> ByteArray?): PlayerTrack {
        val state = checkNotNull(playback)
        return PlayerTrack(
            state.text("title"),
            state.text("artist"),
            state.text("album"),
            load = { _, _ -> error("Remote audio stays on its device") },
            cover = { state.number("cover").takeIf { it > 0 }?.let { loadCover(it) } },
        )
    }

    fun controls(send: (JsonObject) -> Unit): PlayerControls {
        val state = checkNotNull(playback)

        fun command(
            action: String,
            position: Long = 0,
        ) {
            send(
                buildJsonObject {
                    put("target", id)
                    put("revision", state.number("revision"))
                    put("action", action)
                    put("position", position)
                },
            )
        }
        val queue =
            object : QueueControls {
                override val shuffled = state.getValue("shuffle").jsonPrimitive.boolean
                override val repeatMode = RepeatMode.valueOf(state.text("repeat"))
                override val canNext = state.getValue("next").jsonPrimitive.boolean
                override val canPrevious = state.getValue("previous").jsonPrimitive.boolean

                override fun move(step: Int) = command(if (step > 0) "next" else "previous")

                override fun cycleRepeat() = command("repeat")

                override fun shuffle() = command("shuffle")
            }
        val status = PlaybackStatus.valueOf(state.text("status"))
        return PlayerControls(
            status,
            PlaybackProgress(state.number("position"), state.number("duration")),
            if (status == PlaybackStatus.Failed) "Ошибка воспроизведения" else null,
            toggle = { command(if (playing) "pause" else "play") },
            seek = { command("seek", it) },
            player = queue,
            deviceName = name,
        )
    }
}

internal class Devices(
    private val api: SetupApi,
    private val endpoint: Url,
    private val token: String,
    private val file: AppFile,
    defaultName: String,
    private val scope: CoroutineScope,
    private val expired: () -> Unit,
) {
    var name by mutableStateOf(defaultName)
        private set
    var peers by mutableStateOf(emptyList<RemoteDevice>())
        private set

    // null follows the first playing peer. An empty ID explicitly selects this device.
    var selected by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var dialog by mutableStateOf(false)
    var connected by mutableStateOf(false)
        private set
    private val commands = Mutex()
    val remote get() = peers.find { it.id == selected && it.playback != null }

    fun select(id: String?) {
        selected = id ?: ""
        error = null
        dialog = false
    }

    fun rename(value: String) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { file.writeText(value.trim()) }
                name = value.trim()
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Не удалось сохранить имя."
            }
        }
    }

    fun send(command: JsonObject) {
        scope.launch {
            try {
                val sent =
                    withTimeoutOrNull(4500) {
                        commands.withLock { api.deviceRequest(endpoint, token, "command", command) }
                        true
                    }
                error = if (sent == true) null else "Нет подтверждения команды."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expired()
            } catch (_: Exception) {
                error = "Команда не доставлена."
            }
        }
    }

    suspend fun cover(id: Long) = api.cover(endpoint, token, id)

    suspend fun sync(
        player: PlayerState,
        controls: () -> PlayerControls?,
    ) {
        withContext(Dispatchers.IO) {
            runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 48 }
        }?.let { name = it }
        while (true) {
            try {
                val request = player.request
                val local = controls()
                val body =
                    buildJsonObject {
                        put("name", name)
                        put("playback", if (request != null && local?.player != null) playbackState(request, local) else JsonNull)
                    }
                val result = checkNotNull(api.deviceRequest(endpoint, token, "sync", body))
                connected = true
                peers = result.getValue("devices").jsonArray.map { RemoteDevice(it.jsonObject) }
                if (selected == null && player.request == null) selected = peers.firstOrNull { it.playing }?.id
                if (!selected.isNullOrEmpty() && remote == null) selected = null
                val incoming = result.getValue("commands").jsonArray
                incoming.forEach {
                    if (request != null && request === player.request && it.jsonObject.number("revision") == request.revision) {
                        controls()?.applyCommand(it.jsonObject)
                    }
                }
                // Publish changes promptly, and poll less often when there is no remote player.
                delay(
                    when {
                        incoming.isNotEmpty() -> 150L
                        peers.isEmpty() || (request == null && peers.none { it.playback != null }) -> 2500L
                        else -> 850L
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expired()
                return
            } catch (_: Exception) {
                peers = emptyList()
                connected = false
                delay(5000)
            }
        }
    }
}

@Composable
internal fun Devices.syncControls(
    player: PlayerState,
    controls: PlayerControls?,
) {
    val current by rememberUpdatedState(controls)
    LaunchedEffect(this, player) { sync(player) { current } }
}

@Composable
internal fun DeviceDialog(
    devices: Devices,
    local: PlayerControls?,
) {
    var name by remember(devices.name) { mutableStateOf(devices.name) }
    AlertDialog(
        onDismissRequest = { devices.dialog = false },
        title = { Text("Управление плеером") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 48 && it.none(Char::isISOControl)) name = it },
                    label = { Text("Имя этого устройства") },
                    singleLine = true,
                )
                TextButton(onClick = { devices.rename(name) }, enabled = name.isNotBlank() && name.trim() != devices.name) {
                    Text("Сохранить имя")
                }
                TextButton(onClick = { devices.select(null) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (devices.remote == null) "✓ Это устройство" else "Это устройство")
                }
                devices.peers.forEach { peer ->
                    TextButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = peer.playback != null,
                        onClick = {
                            if (local?.status == PlaybackStatus.Playing) local.toggle()
                            devices.select(peer.id)
                        },
                    ) {
                        val mark = if (peer.id == devices.selected) "✓ " else ""
                        Text("$mark${peer.name} · ${peer.title ?: "Нет трека"}")
                    }
                }
                if (!devices.connected) {
                    Text("Нет связи с устройствами.")
                } else if (devices.peers.none { it.playback != null }) {
                    Text("Запустите трек на другом устройстве в этом аккаунте.")
                } else {
                    Text("Звук останется на выбранном устройстве.")
                }
                devices.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = { devices.dialog = false }) { Text("Закрыть") } },
    )
}
