package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePut
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readLineStrict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

private const val MAX_PREVIEW_BYTES = 52 * 1024 * 1024

internal enum class SearchKind(
    val label: String,
) {
    Track("Треки"),
    Album("Альбомы"),
    Artist("Артисты"),
}

internal data class OnlineResults(
    val items: List<SearchTrack>,
    val unavailable: String,
)

internal data class SearchTrack(
    val id: String,
    val title: String,
    val artist: String,
    val source: String,
    val album: String = "",
    val coverUrl: String = "",
    val fallback: String? = null,
) {
    val artistPlaylist = id.startsWith("album/VLPL")

    val providers =
        buildSet {
            if (id.startsWith("yandex/")) add("yandex_music")
            if (id.startsWith("youtube_music/") || fallback != null) add("youtube_music")
        }

    val kind =
        when (id.substringBefore('/')) {
            "artist" -> SearchKind.Artist
            "album" -> SearchKind.Album
            else -> SearchKind.Track
        }
}

internal fun onlineResults(body: String): OnlineResults {
    val root = Json.parseToJsonElement(body).jsonObject
    val items =
        root.getValue("results").jsonArray.map { element ->
            val item = element.jsonObject

            fun field(name: String) = item[name]?.jsonPrimitive?.content.orEmpty()
            val id = field("id")
            require(onlineId.matches(id))
            SearchTrack(
                id,
                field("title"),
                field("artist"),
                field("source"),
                field("album"),
                field("cover_url"),
                field("fallback").takeIf { id.startsWith("yandex/") && it.startsWith("youtube_music/") && onlineId.matches(it) },
            )
        }
    return OnlineResults(items, root.getValue("unavailable").jsonPrimitive.content)
}

internal val onlineId =
    Regex(
        "youtube_music/[A-Za-z0-9_-]{11}|yandex/[0-9]{1,32}-[0-9]{1,32}|(artist|album)/[0-9]{1,32}|" +
            "artist/UC[A-Za-z0-9_-]{22}|album/MPRE[A-Za-z0-9_-]{1,60}|album/VLPL[A-Za-z0-9_-]{32}",
    )
private val yandexCover = Regex("https://(avatars|music-avatars[.]music)[.]yandex[.]net/get-music-content/[a-zA-Z0-9._/-]+/600x600")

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

internal open class RecordingError(
    message: String,
) : SetupError(message)

internal class TrackUnavailable : RecordingError("Полная версия трека недоступна.")

internal class ImportBusy : SetupError("Сервер занят. Попробуйте ещё раз чуть позже.")

internal class RecordingFetchFailed : RecordingError("Сервис сейчас недоступен.")

internal suspend fun <T> SearchTrack.withFallback(action: suspend (String) -> T): T {
    for (candidate in listOfNotNull(id, fallback)) {
        try {
            return action(candidate)
        } catch (_: TrackUnavailable) {
            continue
        }
    }
    throw TrackUnavailable()
}

internal data class ImportProgress(
    val received: Long = 0,
    val total: Long = 0,
    val processing: Boolean = false,
) {
    val fraction = if (!processing && total > 0) (received.toDouble() / total).coerceIn(0.0, 1.0).toFloat() else null

    val label =
        when {
            processing -> "Обработка аудио"
            fraction != null -> "${(fraction * 100).toInt()} %"
            received > 0 -> "${received / 1024} КиБ"
            else -> "Подготовка загрузки"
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

    private fun album(fields: JsonObject) =
        LibraryAlbum(
            fields.getValue("id").jsonPrimitive.long,
            fields.getValue("title").jsonPrimitive.content,
            fields.getValue("artist").jsonPrimitive.content,
            fields.getValue("release_year").jsonPrimitive.int,
            fields.getValue("has_cover").jsonPrimitive.boolean,
            fields["artists"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().ifEmpty {
                listOf(fields.getValue("artist").jsonPrimitive.content)
            },
            fields["revision"]?.jsonPrimitive?.long ?: 0,
            fields["artist_photos"]?.jsonObject?.mapValues { it.value.jsonPrimitive.long }.orEmpty(),
            fields["guest_artists"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        )

    val ratings = RatingsApi(client, endpoint, token)

    suspend fun likedSongs(): List<Song> = client.libraryResponse(endpoint, token, "/me/liked").map { song(it.jsonObject) }

    suspend fun playlists(): List<Playlist> =
        client.libraryResponse(endpoint, token, "/playlists").map {
            val fields = it.jsonObject
            Playlist(
                fields.getValue("id").jsonPrimitive.long,
                fields.getValue("name").jsonPrimitive.content,
                fields.getValue("owner").jsonPrimitive.content,
                fields.getValue("members").jsonArray.map { member -> member.jsonPrimitive.content },
            )
        }

    suspend fun songs(playlist: Long? = null): List<Song> =
        client.libraryResponse(endpoint, token, playlist?.let { "/playlists/$it" } ?: "/library/wave").map { song(it.jsonObject) }

    private fun song(item: JsonObject) = Song(album(item.getValue("album").jsonObject), libraryTrack(item))

    suspend fun searchLibrary(query: String): List<Song> =
        Json.parseToJsonElement(searchResults("/library/search", query)).jsonArray.map { song(it.jsonObject) }

    suspend fun changePlaylist(
        id: Long?,
        action: String,
        value: String,
    ): Long {
        val path = if (id == null) "/playlists" else "/playlists/$id"
        val response =
            client.post(apiEndpoint(endpoint, path)) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put(action, value) }.toString())
            }
        return when (response.sessionStatus) {
            HttpStatusCode.OK -> {
                response.bodyAsText().toLong()
            }

            HttpStatusCode.NoContent -> {
                checkNotNull(id)
            }

            HttpStatusCode.Conflict -> {
                throw SetupError(
                    when (action) {
                        "invite" -> "Пользователь не найден или уже имеет доступ."
                        "add" -> "Трек уже добавлен или недоступен."
                        else -> "Плейлист изменился. Обновите список."
                    },
                )
            }

            HttpStatusCode.NotFound, HttpStatusCode.Forbidden -> {
                throw SetupError("Плейлист недоступен.")
            }

            else -> {
                throw SetupError("Не удалось изменить плейлист. HTTP ${response.sessionStatus.value}.")
            }
        }
    }

    suspend fun search(
        query: String,
        collection: SearchTrack?,
    ): OnlineResults {
        val kind = collection?.id?.substringBefore('/') ?: "all"
        val value = collection?.id?.substringAfter('/') ?: query
        return onlineResults(searchResults("/search/online", value, kind))
    }

    private suspend fun searchResults(
        path: String,
        query: String,
        kind: String? = null,
    ): String {
        val fields =
            buildJsonObject {
                put("query", query)
                if (kind != null) put("kind", kind)
                if (kind == "all") put("artist_playlists", "true")
            }
        val response =
            client.post(apiEndpoint(endpoint, path)) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(fields.toString())
            }
        return when (response.sessionStatus) {
            HttpStatusCode.OK -> response.bodyAsText()
            HttpStatusCode.NotFound -> throw SetupError("Поиск на этом сервере недоступен.")
            else -> throw importError(response.sessionStatus)
        }
    }

    suspend fun providerPlaylists(
        provider: String,
        playlist: String = "",
    ): ProviderPlaylists {
        val lists = mutableListOf<ProviderPlaylist>()
        val tracks = mutableListOf<String>()
        val pages = mutableSetOf<String>()
        var page = ""
        var unavailable = 0
        do {
            if (!pages.add(page) || pages.size > 200) throw SetupError("Не удалось получить весь список.")
            val body =
                buildJsonObject {
                    put("provider", provider)
                    put("playlist", playlist)
                    put("page", page)
                }
            val response =
                client.post(apiEndpoint(endpoint, "/me/playlists")) {
                    bearerAuth(token)
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
            if (response.sessionStatus.value == 428) throw SetupError("Подключите сервис в настройках.")
            if (response.sessionStatus != HttpStatusCode.OK) throw importError(response.sessionStatus)
            val data = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            for (entry in data.getValue("playlists").jsonArray) {
                val fields = entry.jsonObject
                lists +=
                    ProviderPlaylist(
                        provider,
                        fields.getValue("id").jsonPrimitive.content,
                        fields
                            .getValue("name")
                            .jsonPrimitive.content
                            .filterNot { it.isISOControl() }
                            .trim()
                            .ifBlank { "Плейлист" },
                        fields.getValue("count").jsonPrimitive.int,
                    )
            }
            for (entry in data.getValue("tracks").jsonArray) {
                val id = entry.jsonPrimitive.content
                require(onlineId.matches(id) && (id.startsWith("youtube_music/") || id.startsWith("yandex/")))
                tracks += id
            }
            unavailable += data.getValue("unavailable").jsonPrimitive.int
            page = data.getValue("next").jsonPrimitive.content
        } while (page.isNotEmpty())
        return ProviderPlaylists(lists, tracks, unavailable)
    }

    suspend fun importTrack(
        track: SearchTrack,
        onProgress: (ImportProgress) -> Unit,
    ): LibraryAlbum = track.withFallback { id -> importRecording(id, onProgress).album }

    suspend fun importRecording(
        id: String,
        onProgress: (ImportProgress) -> Unit = {},
    ): ImportedRecording {
        onProgress(ImportProgress())
        return client
            .preparePut(apiEndpoint(endpoint, "/library/imports/$id")) {
                bearerAuth(token)
                importTimeout()
            }.execute { response ->
                when (response.sessionStatus) {
                    HttpStatusCode.OK -> readImport(response.bodyAsChannel(), onProgress)
                    HttpStatusCode.NotFound -> throw TrackUnavailable()
                    else -> throw importError(response.sessionStatus)
                }
            }
    }

    private suspend fun readImport(
        channel: ByteReadChannel,
        onProgress: (ImportProgress) -> Unit,
    ): ImportedRecording {
        while (true) {
            val line = channel.readLineStrict(16_384) ?: throw SetupError("Загрузка прервалась.")
            val event = Json.parseToJsonElement(line).jsonObject
            event["album"]?.let { return ImportedRecording(album(it.jsonObject), event["track_id"]?.jsonPrimitive?.long) }
            event["error"]?.let {
                val status = HttpStatusCode.fromValue(it.jsonPrimitive.int)
                if (status == HttpStatusCode.NotFound) throw TrackUnavailable()
                throw importError(status)
            }
            onProgress(
                ImportProgress(
                    event.getValue("received").jsonPrimitive.long,
                    event.getValue("total").jsonPrimitive.long,
                    event.getValue("processing").jsonPrimitive.boolean,
                ),
            )
        }
    }

    suspend fun downloadSearchAudio(
        track: SearchTrack,
        progress: DownloadProgress,
        write: (ByteArray, Int) -> Unit,
    ) = track.withFallback { id ->
        client
            .prepareGet(apiEndpoint(endpoint, "/search/$id/audio")) {
                bearerAuth(token)
                importTimeout()
            }.execute { response ->
                when (response.sessionStatus) {
                    HttpStatusCode.OK -> Unit
                    HttpStatusCode.NotFound -> throw TrackUnavailable()
                    else -> throw importError(response.sessionStatus)
                }
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                val size = response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
                if (size > MAX_PREVIEW_BYTES) throw SetupError("Аудиофайл слишком большой.")
                var total = 0
                progress.update(0, size)
                while (true) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    total += count
                    if (total > MAX_PREVIEW_BYTES) throw SetupError("Аудиофайл слишком большой.")
                    write(buffer, count)
                    progress.update(total.toLong(), size)
                }
                if (size > 0 && total.toLong() != size) throw SetupError("Загрузка аудиофайла прервалась.")
                if (total == 0) throw SetupError("Аудиофайл недоступен.")
            }
    }

    private fun importError(status: HttpStatusCode): Exception =
        when (status) {
            HttpStatusCode.Unauthorized -> SessionExpired()
            HttpStatusCode.Conflict -> RecordingError("В библиотеке уже есть релиз с таким названием, исполнителем и годом.")
            HttpStatusCode.TooManyRequests -> ImportBusy()
            HttpStatusCode.BadGateway -> RecordingFetchFailed()
            HttpStatusCode.ServiceUnavailable -> SetupError("Сервис сейчас недоступен.")
            HttpStatusCode.GatewayTimeout -> SetupError("Сервер не успел обработать запрос. Попробуйте ещё раз.")
            else -> SetupError("Не удалось обработать запрос. HTTP ${status.value}.")
        }

    suspend fun cover(albumId: Long): ByteArray? = cover("/library/albums/$albumId/cover")

    suspend fun artistPhoto(artistId: Long): ByteArray? = cover("/library/artists/$artistId/photo")

    suspend fun searchCover(track: SearchTrack): ByteArray? {
        if (track.id.startsWith("youtube_music/") ||
            track.id.startsWith("album/MPRE") ||
            track.artistPlaylist ||
            (track.kind == SearchKind.Artist && track.coverUrl.isEmpty())
        ) {
            return cover("/search/${track.id}/cover")
        }
        if (!yandexCover.matches(track.coverUrl)) return null
        return client.prepareGet(track.coverUrl).execute { response ->
            val length = response.headers[HttpHeaders.ContentLength]?.toIntOrNull()
            if (response.status != HttpStatusCode.OK || length == null || length !in 1..MAX_COVER_BYTES) return@execute null
            response.bodyAsChannel().readByteArray(length)
        }
    }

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

    private fun libraryTrack(track: JsonObject) =
        LibraryTrack(
            track.getValue("id").jsonPrimitive.long,
            track.getValue("title").jsonPrimitive.content,
            track.getValue("track_number").jsonPrimitive.int,
            track["providers"]
                ?.jsonArray
                ?.map { it.jsonPrimitive.content }
                ?.toSet()
                .orEmpty(),
            track["artists"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
        )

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
