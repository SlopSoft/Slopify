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
import kotlin.random.Random

internal fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

internal fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long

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
    val transferable = json["supports_transfer"]?.jsonPrimitive?.boolean == true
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
    libraryTrack: (Song) -> PlayerTrack,
    previewTrack: (SearchTrack) -> PlayerTrack,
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
    private val transfer =
        PlaybackTransfer { queue, source ->
            if ("preview" in queue) {
                listOf(previewTrack(previewFromQueue(queue, source)))
            } else {
                api.transferQueue(endpoint, token, queue.getValue("tracks").jsonArray).map(libraryTrack)
            }
        }
    var self by mutableStateOf<String?>(null)
        private set
    var transferring by mutableStateOf(false)
        private set

    fun transferTo(
        target: String,
        player: PlayerState,
    ) {
        val source = remote?.id ?: self ?: return
        val revision = remote?.playback?.number("revision") ?: player.request?.revision ?: return
        val request =
            buildJsonObject {
                put("source", source)
                put("target", target)
                put("revision", revision)
                put("id", Random.nextLong())
            }
        transferring = true
        error = null
        scope.launch {
            try {
                api.deviceRequest(endpoint, token, "transfer", request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expired()
            } catch (_: Exception) {
                error = "Не удалось начать перенос. Проверьте подключение обоих устройств."
                transferring = false
            }
        }
    }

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
                val sampled =
                    if (transfer.active != null && local?.canSeek == true) {
                        local.sample
                            ?.invoke()
                            ?.takeIf { it.durationMillis > 0 }
                            ?.let { local.copy(progress = it) } ?: local
                    } else {
                        local
                    }
                val body =
                    buildJsonObject {
                        put("name", name)
                        transfer.report(this)
                        put("playback", if (request != null && sampled?.player != null) playbackState(request, sampled) else JsonNull)
                    }
                val result = checkNotNull(api.deviceRequest(endpoint, token, "sync", body))
                connected = true
                self = result["self"]?.jsonPrimitive?.content
                peers = result.getValue("devices").jsonArray.map { RemoteDevice(it.jsonObject) }
                if (selected == null && player.request == null) selected = peers.firstOrNull { it.playing }?.id
                if (!selected.isNullOrEmpty() && remote == null) selected = null
                val event = result["transfer"] as? JsonObject
                try {
                    transfer.update(event, peers, self, player, controls().takeIf { request === player.request }, ::select)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (expired: SessionExpired) {
                    throw expired
                } catch (failure: Exception) {
                    transfer.fail(player)
                    error = (failure as? SetupError)?.message ?: "Не удалось перенести воспроизведение."
                }
                transferring = transfer.active != null
                val incoming = result.getValue("commands").jsonArray
                incoming.forEach {
                    if (request != null && request === player.request && it.jsonObject.number("revision") == request.revision) {
                        controls()?.applyCommand(it.jsonObject)
                    }
                }
                // Publish changes promptly, and poll less often when there is no remote player.
                delay(
                    when {
                        transferring || event != null -> TRANSFER_POLL_MS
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
                transfer.disconnected(player)
                peers = emptyList()
                connected = false
                transferring = false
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
    player: PlayerState,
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
                val self = devices.self
                val source = devices.remote
                val canTransfer =
                    if (source != null) {
                        source.transferable && source.playback?.text("status") in listOf("Playing", "Paused")
                    } else {
                        player.request != null && local?.canSeek == true && devices.peers.any { it.transferable }
                    }
                if (devices.transferring) {
                    Text("Переносим воспроизведение…", color = MaterialTheme.colorScheme.primary)
                } else if (self != null && canTransfer) {
                    Text("Перенести воспроизведение", style = MaterialTheme.typography.titleSmall)
                    if (source != null) {
                        TextButton(onClick = { devices.transferTo(self, player) }) { Text("На это устройство") }
                    }
                    devices.peers.filter { it.transferable && it.id != source?.id }.forEach { peer ->
                        TextButton(onClick = { devices.transferTo(peer.id, player) }) { Text("На устройство «${peer.name}»") }
                    }
                }
                Text("Управлять без переноса", style = MaterialTheme.typography.titleSmall)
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
                } else if (devices.peers.isEmpty()) {
                    Text("Откройте приложение на другом устройстве в этом аккаунте.")
                } else {
                    Text("Звук останется на выбранном устройстве.")
                }
                devices.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = { devices.dialog = false }) { Text("Закрыть") } },
    )
}
