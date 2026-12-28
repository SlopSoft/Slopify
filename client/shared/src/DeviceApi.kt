package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal class DeviceApi(
    private val client: HttpClient,
    private val endpoint: Url,
    private val token: String,
) {
    suspend fun sync(
        name: String,
        playback: DevicePlayback?,
        report: TransferReport,
    ): DeviceSync = checkNotNull(deviceRequest("sync", report.json(name, playback))).deviceSync()

    suspend fun send(
        target: String,
        command: DeviceCommand,
    ) {
        deviceRequest("command", command.json(target))
    }

    suspend fun transfer(request: TransferRequest) {
        deviceRequest("transfer", request.json())
    }

    private suspend fun deviceRequest(
        action: String,
        body: JsonObject,
    ): JsonObject? {
        val response =
            client.post(apiEndpoint(endpoint, "/player/$action")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                deviceTimeout()
                setBody(body.toString())
            }
        return when (response.sessionStatus) {
            HttpStatusCode.OK -> Json.parseToJsonElement(response.bodyAsText()).jsonObject
            HttpStatusCode.Accepted -> null
            else -> throw SetupError("Устройство недоступно.")
        }
    }

    suspend fun queue(ids: List<Long>): List<Song> {
        val response =
            client.post(apiEndpoint(endpoint, "/player/queue")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                deviceTimeout()
                setBody(JsonArray(ids.map(::JsonPrimitive)).toString())
            }
        if (response.sessionStatus != HttpStatusCode.OK) throw SetupError("Очередь недоступна.")
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray.map { song(it.jsonObject) }
    }
}
