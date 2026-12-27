package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

internal sealed interface TrackAudio {
    data class Local(
        val path: String,
    ) : TrackAudio

    class Remote(
        val url: Url,
        val token: String,
        val size: Long,
        val revision: String?,
        val read: suspend (start: Long, count: Int) -> ByteArray,
    ) : TrackAudio {
        @Volatile
        var cachedFile: AppFile? = null

        suspend fun readBuffered(
            start: Long,
            count: Int,
        ): ByteArray = cachedFile?.readRange(start, count) ?: read(start, count)
    }
}

internal class SessionApi(
    private val client: HttpClient,
    val endpoint: Url,
    private val token: String,
) {
    suspend fun deviceRequest(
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

    suspend fun transferQueue(ids: JsonArray): List<Song> {
        val response =
            client.post(apiEndpoint(endpoint, "/player/queue")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                deviceTimeout()
                setBody(ids.toString())
            }
        if (response.sessionStatus != HttpStatusCode.OK) throw SetupError("Очередь недоступна.")
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray.map { song(it.jsonObject) }
    }

    suspend fun musicLogin(
        action: String,
        google: Boolean = false,
    ): MusicStatus {
        val response =
            client.post(apiEndpoint(endpoint, if (google) "/me/youtube" else "/me/yandex")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("action", action) }.toString())
            }
        if (response.sessionStatus == HttpStatusCode.NotFound) return MusicStatus("unsupported")
        if (response.sessionStatus != HttpStatusCode.OK) return MusicStatus("unavailable")
        val data = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        return MusicStatus(
            data.getValue("state").jsonPrimitive.content,
            data.getValue("code").jsonPrimitive.content,
            data.getValue("interval").jsonPrimitive.int,
            data.getValue("remaining").jsonPrimitive.int,
        )
    }

    suspend fun editAlbum(
        album: LibraryAlbum,
        edit: AlbumEdit,
    ) {
        val body = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { edit.json(album.revision) }
        val result =
            client.post(apiEndpoint(endpoint, "/library/albums/${album.id}/edit")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                editTimeout()
                setBody(body)
            }
        when (result.sessionStatus.value) {
            204 -> return
            403 -> throw SetupError("Только администратор может изменять библиотеку.")
            404 -> throw SetupError("Альбом не найден. Обновите библиотеку.")
            409 -> throw SetupError("Альбом изменился или путь к файлу занят. Обновите библиотеку и проверьте файлы.")
            413 -> throw SetupError("Слишком большой запрос. Обложка должна быть не больше 5 МиБ.")
            422 -> throw SetupError("Проверьте названия, номера треков, файлы MP3 и формат обложки.")
            else -> throw importError(result.status)
        }
    }

    suspend fun albums(): List<LibraryAlbum> = client.libraryResponse(endpoint, token, "/library/albums").map { album(it.jsonObject) }

    val search = SearchApi(client, endpoint, token, ::cover)
    val playlistApi = PlaylistApi(client, endpoint, token)
    val ratings = RatingsApi(client, endpoint, token)

    suspend fun wave(): List<Song> = client.libraryResponse(endpoint, token, "/library/wave").map { song(it.jsonObject) }

    suspend fun cover(albumId: Long): ByteArray? = cover("/library/albums/$albumId/cover")

    suspend fun artistPhoto(artistId: Long): ByteArray? = cover("/library/artists/$artistId/photo")

    private suspend fun cover(path: String): ByteArray? =
        client
            .prepareGet(apiEndpoint(endpoint, path)) { bearerAuth(token) }
            .execute { response ->
                val length = response.headers[HttpHeaders.ContentLength]?.toIntOrNull()
                if (response.sessionStatus != HttpStatusCode.OK || length == null || length !in 1..MAX_COVER_BYTES) {
                    return@execute null
                }
                response.bodyAsChannel().readByteArray(length)
            }

    suspend fun lyrics(id: Long): String? =
        client
            .prepareGet(apiEndpoint(endpoint, "/library/tracks/$id/lyrics")) {
                bearerAuth(token)
            }.execute { response ->
                when (response.sessionStatus) {
                    HttpStatusCode.OK -> {
                        val length = response.headers[HttpHeaders.ContentLength]?.toIntOrNull()
                        if (length == null || length !in 1..MAX_LYRICS_BYTES) throw SetupError("Некорректный ответ сервера.")
                        response
                            .bodyAsChannel()
                            .readByteArray(length)
                            .decodeToString()
                            .takeUnless { it == "null" }
                    }

                    else -> {
                        throw SetupError("Не удалось загрузить текст.")
                    }
                }
            }

    suspend fun audio(trackId: Long): TrackAudio.Remote {
        val url = apiEndpoint(endpoint, "/library/tracks/$trackId/audio")
        val response = client.head(url) { bearerAuth(token) }
        val size = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (response.sessionStatus != HttpStatusCode.OK || size == null || size <= 0) {
            throw SetupError("Аудиофайл недоступен.")
        }
        val revision = response.headers[HttpHeaders.ETag]
        return TrackAudio.Remote(url, token, size, revision) { start, count ->
            val range = "$start-${start + count - 1}"
            client
                .prepareGet(url) {
                    bearerAuth(token)
                    header(HttpHeaders.Range, "bytes=$range")
                }.execute { part ->
                    if (part.sessionStatus != HttpStatusCode.PartialContent ||
                        part.headers[HttpHeaders.ContentRange] != "bytes $range/$size"
                    ) {
                        throw SetupError("Сервер не вернул запрошенный диапазон аудио.")
                    }
                    part.bodyAsChannel().readByteArray(count)
                }
        }
    }

    suspend fun download(
        audio: TrackAudio.Remote,
        write: (ByteArray, Int) -> Unit,
        progress: DownloadProgress? = null,
    ) {
        require(audio.token == token && audio.url.toString().startsWith(endpoint.toString().removeSuffix("/setup") + "/"))
        client
            .prepareGet(audio.url) {
                bearerAuth(token)
                audioTimeout()
            }.execute { response ->
                if (response.sessionStatus != HttpStatusCode.OK ||
                    response.headers[HttpHeaders.ContentLength]?.toLongOrNull() != audio.size ||
                    response.headers[HttpHeaders.ETag] != audio.revision
                ) {
                    throw SetupError("Не удалось загрузить аудиофайл. Попробуйте ещё раз.")
                }
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                var remaining = audio.size
                progress?.update(0, audio.size)
                while (remaining > 0) {
                    val count = channel.readAvailable(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count < 0) throw SetupError("Загрузка аудиофайла прервалась.")
                    write(buffer, count)
                    remaining -= count
                    progress?.update(audio.size - remaining, audio.size)
                }
            }
    }

    suspend fun tracks(albumId: Long): List<LibraryTrack> =
        client.libraryResponse(endpoint, token, "/library/albums/$albumId/tracks").map {
            libraryTrack(it.jsonObject)
        }

    suspend fun issueQuickLogin(): String {
        val response = client.post(apiEndpoint(endpoint, "/session/qr")) { bearerAuth(token) }
        return when (response.sessionStatus) {
            HttpStatusCode.Created -> {
                val code =
                    Json
                        .parseToJsonElement(response.bodyAsText())
                        .jsonObject
                        .getValue("code")
                        .jsonPrimitive.content
                if (codeError(code) != null) throw SetupError("Сервер вернул некорректный код входа.")
                code
            }

            HttpStatusCode.NotFound -> {
                throw SetupError("Обновите сервер Slopify для быстрого входа.")
            }

            else -> {
                throw SetupError("Не удалось создать QR для входа. HTTP ${response.sessionStatus.value}.")
            }
        }
    }

    suspend fun quickLoginStatus(code: String): HttpStatusCode =
        client
            .post(apiEndpoint(endpoint, "/session/qr/status")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("code", code) }.toString())
            }.sessionStatus

    suspend fun revokeQuickLogin(code: String) {
        val response =
            client.post(apiEndpoint(endpoint, "/session/qr/revoke")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("code", code) }.toString())
            }
        if (response.sessionStatus != HttpStatusCode.NoContent) throw SetupError("Не удалось отозвать QR.")
    }

    suspend fun currentUsername(): String {
        val response = client.get(apiEndpoint(endpoint, "/session")) { bearerAuth(token) }
        return when (response.sessionStatus) {
            HttpStatusCode.OK -> {
                val name =
                    Json
                        .parseToJsonElement(response.bodyAsText())
                        .jsonObject
                        .getValue("username")
                        .jsonPrimitive
                check(name.isString && name.content.isNotBlank())
                name.content
            }

            else -> {
                throw SetupError("Не удалось проверить сессию. HTTP ${response.sessionStatus.value}.")
            }
        }
    }

    suspend fun logout() {
        val response = client.delete(apiEndpoint(endpoint, "/session")) { bearerAuth(token) }
        if (response.status != HttpStatusCode.NoContent && response.status != HttpStatusCode.Unauthorized) {
            throw SetupError("Сервер вернул HTTP ${response.sessionStatus.value} при выходе.")
        }
    }

    suspend fun invite(): String {
        val response = client.post(apiEndpoint(endpoint, "/invitations")) { bearerAuth(token) }
        return when (response.sessionStatus) {
            HttpStatusCode.Created -> {
                Json
                    .parseToJsonElement(response.bodyAsText())
                    .jsonObject
                    .getValue("code")
                    .jsonPrimitive.content
            }

            HttpStatusCode.Forbidden -> {
                throw SetupError("Создавать приглашения может только администратор.")
            }

            else -> {
                throw SetupError("Сервер вернул HTTP ${response.sessionStatus.value} при создании приглашения.")
            }
        }
    }
}
