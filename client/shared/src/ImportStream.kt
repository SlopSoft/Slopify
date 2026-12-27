package slopsoft.slopify

import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLineStrict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal fun importError(status: HttpStatusCode): Exception =
    when (status) {
        HttpStatusCode.Unauthorized -> SessionExpired()
        HttpStatusCode.Conflict -> RecordingError("В библиотеке уже есть релиз с таким названием, исполнителем и годом.")
        HttpStatusCode.TooManyRequests -> ImportBusy()
        HttpStatusCode.BadGateway -> RecordingFetchFailed()
        HttpStatusCode.ServiceUnavailable -> SetupError("Сервис сейчас недоступен.")
        HttpStatusCode.GatewayTimeout -> SetupError("Сервер не успел обработать запрос. Попробуйте ещё раз.")
        else -> SetupError("Не удалось обработать запрос. HTTP ${status.value}.")
    }

internal suspend fun readImport(channel: ByteReadChannel): ImportEvent {
    val line = channel.readLineStrict(16_384) ?: throw SetupError("Загрузка прервалась.")
    val event = Json.parseToJsonElement(line).jsonObject
    event["album"]?.let {
        return ImportedRecording(album(it.jsonObject), event["track_id"]?.jsonPrimitive?.long?.let(::CatalogTrackId))
    }
    event["error"]?.let {
        val status = HttpStatusCode.fromValue(it.jsonPrimitive.int)
        if (status == HttpStatusCode.NotFound) throw TrackUnavailable()
        throw importError(status)
    }
    return ImportProgress(
        event.getValue("received").jsonPrimitive.long,
        event.getValue("total").jsonPrimitive.long,
        event.getValue("processing").jsonPrimitive.boolean,
    )
}

internal suspend fun receiveImport(
    channel: ByteReadChannel,
    onProgress: (ImportProgress) -> Unit,
): ImportedRecording {
    while (true) {
        when (val event = readImport(channel)) {
            is ImportedRecording -> return event
            is ImportProgress -> onProgress(event)
        }
    }
}
