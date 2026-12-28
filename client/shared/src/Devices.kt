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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

internal class Devices(
    private val api: SessionApi,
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
            when (queue) {
                is QueueOffer.Preview -> listOf(previewTrack(queue.track(source)))
                is QueueOffer.Library -> api.devices.queue(queue.tracks).map(libraryTrack)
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
        val revision = remote?.playback?.revision ?: player.request?.revision ?: return
        val request = TransferRequest(Random.nextLong(), source, target, revision)
        transferring = true
        error = null
        scope.launch {
            try {
                api.devices.transfer(request)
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

    fun send(
        target: String,
        command: DeviceCommand,
    ) {
        scope.launch {
            try {
                val sent =
                    withTimeoutOrNull(4500) {
                        commands.withLock { api.devices.send(target, command) }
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

    suspend fun cover(id: Long) = api.cover(id)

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
                val playback = if (request != null && sampled?.player != null) playbackState(request, sampled) else null
                val result = api.devices.sync(name, playback, transfer.report())
                connected = true
                self = result.self
                peers = result.devices
                if (selected == null && player.request == null) selected = peers.firstOrNull { it.playing }?.id
                if (!selected.isNullOrEmpty() && remote == null) selected = null
                val event = result.transfer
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
                val incoming = result.commands
                incoming.forEach {
                    if (request != null && request === player.request) {
                        controls()?.applyCommand(it, request)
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
                        source.transferable && source.playback?.status in listOf(PlaybackStatus.Playing, PlaybackStatus.Paused)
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
