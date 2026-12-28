package slopsoft.slopify

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long

private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean

internal fun QueueOffer.json() =
    buildJsonObject {
        put("id", id)
        when (this@json) {
            is QueueOffer.Preview -> {
                put("preview", recording.path)
                fallback?.let { put("fallback", it.path) }
            }

            is QueueOffer.Library -> {
                putJsonArray("tracks") { tracks.forEach { add(it) } }
                putJsonArray("order") { order.forEach { add(it) } }
                put("index", index)
                if (wave) put("wave", true)
            }
        }
    }

internal fun JsonObject.queueOffer(): QueueOffer {
    val id = number("id")
    if ("preview" in this) {
        return QueueOffer.Preview(
            id,
            RecordingRef(text("preview")),
            this["fallback"]?.let { requireNotNull(fallbackRecording(it.jsonPrimitive.content)) },
        )
    }
    return QueueOffer.Library(
        id,
        getValue("tracks").jsonArray.map { it.jsonPrimitive.long },
        getValue("order").jsonArray.map { it.jsonPrimitive.int },
        getValue("index").jsonPrimitive.int,
        this["wave"]?.jsonPrimitive?.boolean ?: false,
    )
}

internal fun DevicePlayback.json() =
    buildJsonObject {
        put("revision", revision)
        put("title", title.take(512))
        put("artist", artist.take(512))
        put("album", album.take(512))
        put("cover", cover)
        put("status", status.name)
        put("position", progress.positionMillis.coerceAtLeast(0))
        put("duration", progress.durationMillis.coerceAtLeast(0))
        put("next", next)
        put("previous", previous)
        put("shuffle", shuffle)
        put("repeat", repeat.name)
    }

private fun JsonObject.playback() =
    DevicePlayback(
        number("revision"),
        text("title"),
        text("artist"),
        text("album"),
        number("cover"),
        PlaybackStatus.valueOf(text("status")),
        PlaybackProgress(number("position"), number("duration")),
        flag("next"),
        flag("previous"),
        flag("shuffle"),
        RepeatMode.valueOf(text("repeat")),
    )

internal fun DeviceCommand.json(target: String) =
    buildJsonObject {
        put("target", target)
        put("revision", revision)
        put("action", action.name.lowercase())
        put("position", position)
    }

internal fun TransferRequest.json() =
    buildJsonObject {
        put("id", id)
        put("source", source)
        put("target", target)
        put("revision", revision)
    }

private fun JsonObject.event() =
    TransferEvent(
        TransferRequest(number("id"), text("source"), text("target"), number("revision")),
        TransferPhase.valueOf(text("phase").replaceFirstChar { it.uppercase() }),
        (this["queue"] as? JsonObject)?.queueOffer(),
        this["position"]?.jsonPrimitive?.long ?: 0,
    )

internal fun TransferReport.json(
    name: String,
    playback: DevicePlayback?,
) = buildJsonObject {
    put("name", name)
    put("supports_transfer", true)
    put("playback", playback?.json() ?: JsonNull)
    offer?.let { put("offer", it.json()) }
    receiving?.let { put("receiving", it) }
    accepted?.let { put("accepted", it) }
    cancel?.let { put("cancel", it) }
}

internal fun JsonObject.deviceSync() =
    DeviceSync(
        this["self"]?.jsonPrimitive?.content,
        getValue("devices").jsonArray.map {
            val peer = it.jsonObject
            RemoteDevice(
                peer.text("id"),
                peer.text("name"),
                peer["supports_transfer"]?.jsonPrimitive?.boolean == true,
                (peer["playback"] as? JsonObject)?.playback(),
            )
        },
        getValue("commands").jsonArray.map {
            val command = it.jsonObject
            DeviceCommand(
                command.number("revision"),
                DeviceAction.valueOf(command.text("action").replaceFirstChar { it.uppercase() }),
                command["position"]?.jsonPrimitive?.long ?: 0,
            )
        },
        (this["transfer"] as? JsonObject)?.event(),
    )
