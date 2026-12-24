package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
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
import io.ktor.http.URLProtocol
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

internal const val MAX_COVER_BYTES = 5 * 1024 * 1024
private const val MAX_PREVIEW_BYTES = 52 * 1024 * 1024

internal open class SetupError(
    message: String,
) : Exception(message)

internal class SessionExpired : Exception()

internal class AccountSession(
    val token: String,
    val isAdmin: Boolean,
    val username: String? = null,
) {
    init {
        if (token.length != 64 || token.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            throw SetupError("Сервер вернул некорректный токен сессии.")
        }
    }
}

internal data class LibraryAlbum(
    val id: Long,
    val title: String,
    val artist: String,
    val releaseYear: Int,
    val hasCover: Boolean,
    val artists: List<String> = listOf(artist),
    val revision: Long = 0,
    val artistPhotos: Map<String, Long> = emptyMap(),
    val guestArtists: List<String> = emptyList(),
) {
    val creditedArtists get() = artists + guestArtists
}

internal data class LibraryTrack(
    val id: Long,
    val title: String,
    val number: Int,
    val providers: Set<String> = emptySet(),
    val artists: List<String> = emptyList(),
) {
    fun credit(albumArtist: String) = if (artists.isEmpty()) albumArtist else artists.joinToString(", ")
}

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

internal fun setupEndpoint(address: String): Url {
    val base = address.trim().trimEnd('/')
    val url = runCatching { Url(base) }.getOrNull()
    if (url == null || !base.startsWith("${url.protocol.name}://", ignoreCase = true) ||
        base.any { it.isWhitespace() || it == '\\' || it.isISOControl() } ||
        url.host.isBlank() || url.user != null || url.password != null || '?' in base || '#' in base
    ) {
        throw SetupError("Введите адрес сервера, например https://music.example.org")
    }
    val localHttp = url.protocol == URLProtocol.HTTP && url.host in setOf("localhost", "127.0.0.1")
    if (url.protocol != URLProtocol.HTTPS && !localHttp) {
        throw SetupError("Для удалённого сервера нужен адрес с HTTPS.")
    }
    return Url("$base/setup")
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

internal class SetupApi {
    private val client =
        HttpClient {
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
            }
        }

    fun close() = client.close()

    suspend fun deviceRequest(
        endpoint: Url,
        token: String,
        action: String,
        body: JsonObject,
    ): JsonObject? {
        val response =
            client.post(apiEndpoint(endpoint, "/player/$action")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                timeout { requestTimeoutMillis = 4500 }
                setBody(body.toString())
            }
        return when (response.status) {
            HttpStatusCode.OK -> Json.parseToJsonElement(response.bodyAsText()).jsonObject
            HttpStatusCode.Accepted -> null
            HttpStatusCode.Unauthorized -> throw SessionExpired()
            else -> throw SetupError("Устройство недоступно.")
        }
    }

    suspend fun transferQueue(
        endpoint: Url,
        token: String,
        ids: JsonArray,
    ): List<Song> {
        val response =
            client.post(apiEndpoint(endpoint, "/player/queue")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                timeout { requestTimeoutMillis = 4500 }
                setBody(ids.toString())
            }
        if (response.status == HttpStatusCode.Unauthorized) throw SessionExpired()
        if (response.status != HttpStatusCode.OK) throw SetupError("Очередь недоступна.")
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray.map { song(it.jsonObject) }
    }

    suspend fun registrationRequired(endpoint: Url): Boolean {
        val response = client.get(endpoint)
        if (response.status != HttpStatusCode.OK) {
            throw SetupError("Сервер вернул HTTP ${response.status.value} при проверке настройки.")
        }
        val required = Json.parseToJsonElement(response.bodyAsText()).jsonObject["registration_required"]?.jsonPrimitive
        if (required == null || required.isString || required.content !in setOf("true", "false")) {
            throw SetupError("Сервер вернул неизвестный ответ на запрос настройки.")
        }
        return required.boolean
    }

    private fun apiEndpoint(
        setup: Url,
        path: String,
    ): Url = Url(setup.toString().removeSuffix("/setup") + path)

    suspend fun musicLogin(
        endpoint: Url,
        token: String,
        action: String,
        google: Boolean = false,
    ): MusicStatus {
        val response =
            client.post(apiEndpoint(endpoint, if (google) "/me/youtube" else "/me/yandex")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("action", action) }.toString())
            }
        if (response.status == HttpStatusCode.Unauthorized) throw SessionExpired()
        if (response.status == HttpStatusCode.NotFound) return MusicStatus("unsupported")
        if (response.status != HttpStatusCode.OK) return MusicStatus("unavailable")
        val data = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        return MusicStatus(
            data.getValue("state").jsonPrimitive.content,
            data.getValue("code").jsonPrimitive.content,
            data.getValue("interval").jsonPrimitive.int,
            data.getValue("remaining").jsonPrimitive.int,
        )
    }

    suspend fun editAlbum(
        endpoint: Url,
        token: String,
        album: LibraryAlbum,
        edit: AlbumEdit,
    ) {
        val body = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { edit.json(album.revision) }
        val result =
            client.post(apiEndpoint(endpoint, "/library/albums/${album.id}/edit")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                timeout { requestTimeoutMillis = 180_000 }
                setBody(body)
            }
        when (result.status.value) {
            204 -> return
            401 -> throw SessionExpired()
            403 -> throw SetupError("Только администратор может изменять библиотеку.")
            404 -> throw SetupError("Альбом не найден. Обновите библиотеку.")
            409 -> throw SetupError("Альбом изменился или путь к файлу занят. Обновите библиотеку и проверьте файлы.")
            413 -> throw SetupError("Слишком большой запрос. Обложка должна быть не больше 5 МиБ.")
            422 -> throw SetupError("Проверьте названия, номера треков, файлы MP3 и формат обложки.")
            else -> throw importError(result.status)
        }
    }

    suspend fun albums(
        endpoint: Url,
        token: String,
    ): List<LibraryAlbum> = libraryResponse(endpoint, token, "/library/albums").map { album(it.jsonObject) }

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

    suspend fun ratings(
        endpoint: Url,
        token: String,
    ): Map<Long, Boolean> =
        libraryResponse(endpoint, token, "/me/ratings").associate {
            val item = it.jsonObject
            item.getValue("id").jsonPrimitive.long to item.getValue("liked").jsonPrimitive.boolean
        }

    suspend fun rate(
        endpoint: Url,
        token: String,
        id: Long,
        liked: Boolean?,
    ) {
        val response =
            client.post(apiEndpoint(endpoint, "/me/ratings/$id")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(liked.toString())
            }
        if (response.status == HttpStatusCode.Unauthorized) throw SessionExpired()
        if (response.status != HttpStatusCode.NoContent) throw SetupError("Не удалось сохранить оценку.")
    }

    suspend fun likedSongs(
        endpoint: Url,
        token: String,
    ): List<Song> = libraryResponse(endpoint, token, "/me/liked").map { song(it.jsonObject) }

    suspend fun playlists(
        endpoint: Url,
        token: String,
    ): List<Playlist> =
        libraryResponse(endpoint, token, "/playlists").map {
            val fields = it.jsonObject
            Playlist(
                fields.getValue("id").jsonPrimitive.long,
                fields.getValue("name").jsonPrimitive.content,
                fields.getValue("owner").jsonPrimitive.content,
                fields.getValue("members").jsonArray.map { member -> member.jsonPrimitive.content },
            )
        }

    suspend fun songs(
        endpoint: Url,
        token: String,
        playlist: Long? = null,
    ): List<Song> = libraryResponse(endpoint, token, playlist?.let { "/playlists/$it" } ?: "/library/wave").map { song(it.jsonObject) }

    private fun song(item: JsonObject) = Song(album(item.getValue("album").jsonObject), libraryTrack(item))

    suspend fun searchLibrary(
        endpoint: Url,
        token: String,
        query: String,
    ): List<Song> = Json.parseToJsonElement(searchResults(endpoint, token, "/library/search", query)).jsonArray.map { song(it.jsonObject) }

    suspend fun changePlaylist(
        endpoint: Url,
        token: String,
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
        return when (response.status) {
            HttpStatusCode.OK -> {
                response.bodyAsText().toLong()
            }

            HttpStatusCode.NoContent -> {
                checkNotNull(id)
            }

            HttpStatusCode.Unauthorized -> {
                throw SessionExpired()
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
                throw SetupError("Не удалось изменить плейлист. HTTP ${response.status.value}.")
            }
        }
    }

    suspend fun search(
        endpoint: Url,
        token: String,
        query: String,
        collection: SearchTrack?,
    ): OnlineResults {
        val kind = collection?.id?.substringBefore('/') ?: "all"
        val value = collection?.id?.substringAfter('/') ?: query
        return onlineResults(searchResults(endpoint, token, "/search/online", value, kind))
    }

    private suspend fun searchResults(
        endpoint: Url,
        token: String,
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
        return when (response.status) {
            HttpStatusCode.OK -> response.bodyAsText()
            HttpStatusCode.NotFound -> throw SetupError("Поиск на этом сервере недоступен.")
            else -> throw importError(response.status)
        }
    }

    suspend fun providerPlaylists(
        endpoint: Url,
        token: String,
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
            if (response.status.value == 428) throw SetupError("Подключите сервис в настройках.")
            if (response.status != HttpStatusCode.OK) throw importError(response.status)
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
        endpoint: Url,
        token: String,
        track: SearchTrack,
        onProgress: (ImportProgress) -> Unit,
    ): LibraryAlbum = track.withFallback { id -> importRecording(endpoint, token, id, onProgress).album }

    suspend fun importRecording(
        endpoint: Url,
        token: String,
        id: String,
        onProgress: (ImportProgress) -> Unit = {},
    ): ImportedRecording {
        onProgress(ImportProgress())
        return client
            .preparePut(apiEndpoint(endpoint, "/library/imports/$id")) {
                bearerAuth(token)
                timeout {
                    requestTimeoutMillis = 170_000
                    socketTimeoutMillis = 170_000
                }
            }.execute { response ->
                when (response.status) {
                    HttpStatusCode.OK -> readImport(response.bodyAsChannel(), onProgress)
                    HttpStatusCode.NotFound -> throw TrackUnavailable()
                    else -> throw importError(response.status)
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
        endpoint: Url,
        token: String,
        track: SearchTrack,
        progress: DownloadProgress,
        write: (ByteArray, Int) -> Unit,
    ) = track.withFallback { id ->
        client
            .prepareGet(apiEndpoint(endpoint, "/search/$id/audio")) {
                bearerAuth(token)
                timeout {
                    requestTimeoutMillis = 170_000
                    socketTimeoutMillis = 170_000
                }
            }.execute { response ->
                when (response.status) {
                    HttpStatusCode.OK -> Unit
                    HttpStatusCode.NotFound -> throw TrackUnavailable()
                    else -> throw importError(response.status)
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

    suspend fun cover(
        endpoint: Url,
        token: String,
        albumId: Long,
    ): ByteArray? = cover(endpoint, token, "/library/albums/$albumId/cover")

    suspend fun artistPhoto(
        endpoint: Url,
        token: String,
        artistId: Long,
    ): ByteArray? = cover(endpoint, token, "/library/artists/$artistId/photo")

    suspend fun searchCover(
        endpoint: Url,
        token: String,
        track: SearchTrack,
    ): ByteArray? {
        if (track.id.startsWith("youtube_music/") ||
            track.id.startsWith("album/MPRE") ||
            track.artistPlaylist ||
            (track.kind == SearchKind.Artist && track.coverUrl.isEmpty())
        ) {
            return cover(endpoint, token, "/search/${track.id}/cover")
        }
        if (!yandexCover.matches(track.coverUrl)) return null
        return client.prepareGet(track.coverUrl).execute { response ->
            val length = response.headers[HttpHeaders.ContentLength]?.toIntOrNull()
            if (response.status != HttpStatusCode.OK || length == null || length !in 1..MAX_COVER_BYTES) return@execute null
            response.bodyAsChannel().readByteArray(length)
        }
    }

    private suspend fun cover(
        endpoint: Url,
        token: String,
        path: String,
    ): ByteArray? =
        client
            .prepareGet(apiEndpoint(endpoint, path)) { bearerAuth(token) }
            .execute { response ->
                if (response.status == HttpStatusCode.Unauthorized) throw SessionExpired()
                val length = response.headers[HttpHeaders.ContentLength]?.toIntOrNull()
                if (response.status != HttpStatusCode.OK || length == null || length !in 1..MAX_COVER_BYTES) {
                    return@execute null
                }
                response.bodyAsChannel().readByteArray(length)
            }

    suspend fun lyrics(
        endpoint: Url,
        token: String,
        id: Long,
    ): String? =
        client
            .prepareGet(apiEndpoint(endpoint, "/library/tracks/$id/lyrics")) {
                bearerAuth(token)
            }.execute { response ->
                when (response.status) {
                    HttpStatusCode.Unauthorized -> {
                        throw SessionExpired()
                    }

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

    suspend fun audio(
        endpoint: Url,
        token: String,
        trackId: Long,
    ): TrackAudio.Remote {
        val url = apiEndpoint(endpoint, "/library/tracks/$trackId/audio")
        val response = client.head(url) { bearerAuth(token) }
        if (response.status == HttpStatusCode.Unauthorized) throw SessionExpired()
        val size = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (response.status != HttpStatusCode.OK || size == null || size <= 0) {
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
                    if (part.status == HttpStatusCode.Unauthorized) throw SessionExpired()
                    if (part.status != HttpStatusCode.PartialContent || part.headers[HttpHeaders.ContentRange] != "bytes $range/$size") {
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
        client
            .prepareGet(audio.url) {
                bearerAuth(audio.token)
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = 15_000
                }
            }.execute { response ->
                if (response.status == HttpStatusCode.Unauthorized) throw SessionExpired()
                if (response.status != HttpStatusCode.OK ||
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

    suspend fun tracks(
        endpoint: Url,
        token: String,
        albumId: Long,
    ): List<LibraryTrack> =
        libraryResponse(endpoint, token, "/library/albums/$albumId/tracks").map {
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

    private suspend fun libraryResponse(
        endpoint: Url,
        token: String,
        path: String,
    ) = client.get(apiEndpoint(endpoint, path)) { bearerAuth(token) }.let { response ->
        when (response.status) {
            HttpStatusCode.OK -> Json.parseToJsonElement(response.bodyAsText()).jsonArray
            HttpStatusCode.Unauthorized -> throw SessionExpired()
            HttpStatusCode.NotFound -> throw SetupError("Запрошенный раздел больше недоступен.")
            else -> throw SetupError("Не удалось загрузить библиотеку. HTTP ${response.status.value}.")
        }
    }

    suspend fun login(
        endpoint: Url,
        username: String,
        password: String,
    ): AccountSession {
        val response =
            client.post(apiEndpoint(endpoint, "/session")) {
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("username", username)
                        put("password", password)
                    }.toString(),
                )
            }
        return when (response.status) {
            HttpStatusCode.Created -> {
                Json.parseToJsonElement(response.bodyAsText()).jsonObject.accountSession(username)
            }

            HttpStatusCode.Unauthorized -> {
                throw SetupError("Неверное имя пользователя или пароль.")
            }

            HttpStatusCode.TooManyRequests -> {
                throw SetupError("Сервер занят. Повторите вход чуть позже.")
            }

            else -> {
                throw SetupError("Сервер вернул HTTP ${response.status.value} при входе.")
            }
        }
    }

    private fun JsonObject.accountSession(username: String) =
        AccountSession(
            getValue("token").jsonPrimitive.content,
            this["is_admin"]?.jsonPrimitive?.boolean == true,
            username,
        )

    suspend fun issueQuickLogin(
        endpoint: Url,
        token: String,
    ): String {
        val response = client.post(apiEndpoint(endpoint, "/session/qr")) { bearerAuth(token) }
        return when (response.status) {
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

            HttpStatusCode.Unauthorized -> {
                throw SessionExpired()
            }

            HttpStatusCode.NotFound -> {
                throw SetupError("Обновите сервер Slopify для быстрого входа.")
            }

            else -> {
                throw SetupError("Не удалось создать QR для входа. HTTP ${response.status.value}.")
            }
        }
    }

    suspend fun quickLoginStatus(
        endpoint: Url,
        token: String,
        code: String,
    ): HttpStatusCode =
        client
            .post(apiEndpoint(endpoint, "/session/qr/status")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("code", code) }.toString())
            }.status

    suspend fun revokeQuickLogin(
        endpoint: Url,
        token: String,
        code: String,
    ) {
        val response =
            client.post(apiEndpoint(endpoint, "/session/qr/revoke")) {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("code", code) }.toString())
            }
        if (response.status != HttpStatusCode.NoContent) throw SetupError("Не удалось отозвать QR.")
    }

    suspend fun redeemQuickLogin(
        endpoint: Url,
        code: String,
    ): AccountSession {
        val response =
            client.post(apiEndpoint(endpoint, "/session/qr/redeem")) {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("code", code) }.toString())
            }
        return when (response.status) {
            HttpStatusCode.Created -> {
                val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val name = result.getValue("username").jsonPrimitive.content
                check(name.isNotBlank())
                result.accountSession(name)
            }

            HttpStatusCode.Unauthorized -> {
                throw SetupError("QR для входа недействителен или уже использован. Создайте новый.")
            }

            else -> {
                throw SetupError("Не удалось войти по QR. HTTP ${response.status.value}.")
            }
        }
    }

    suspend fun currentUsername(
        endpoint: Url,
        token: String,
    ): String {
        val response = client.get(apiEndpoint(endpoint, "/session")) { bearerAuth(token) }
        return when (response.status) {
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

            HttpStatusCode.Unauthorized -> {
                throw SessionExpired()
            }

            else -> {
                throw SetupError("Не удалось проверить сессию. HTTP ${response.status.value}.")
            }
        }
    }

    suspend fun logout(
        endpoint: Url,
        token: String,
    ) {
        val response = client.delete(apiEndpoint(endpoint, "/session")) { bearerAuth(token) }
        if (response.status != HttpStatusCode.NoContent && response.status != HttpStatusCode.Unauthorized) {
            throw SetupError("Сервер вернул HTTP ${response.status.value} при выходе.")
        }
    }

    suspend fun register(
        endpoint: Url,
        username: String,
        password: String,
        code: String,
        invited: Boolean = false,
    ): Boolean {
        val response =
            client.post(if (invited) apiEndpoint(endpoint, "/accounts") else endpoint) {
                contentType(ContentType.Application.Json)
                setBody(
                    buildJsonObject {
                        put("username", username)
                        put("password", password)
                        put("code", code)
                    }.toString(),
                )
            }
        return when (response.status) {
            HttpStatusCode.Created -> {
                true
            }

            HttpStatusCode.Conflict -> {
                if (invited) throw SetupError("Это имя пользователя уже занято.")
                false
            }

            HttpStatusCode.Forbidden -> {
                throw SetupError("Код недействителен, уже использован или истёк.")
            }

            HttpStatusCode.UnprocessableEntity -> {
                throw SetupError("Проверьте имя и длину пароля.")
            }

            HttpStatusCode.TooManyRequests -> {
                throw SetupError("Сервер занят. Повторите регистрацию чуть позже.")
            }

            else -> {
                throw SetupError("Сервер вернул HTTP ${response.status.value} при регистрации.")
            }
        }
    }

    suspend fun invite(
        endpoint: Url,
        token: String,
    ): String {
        val response = client.post(apiEndpoint(endpoint, "/invitations")) { bearerAuth(token) }
        return when (response.status) {
            HttpStatusCode.Created -> {
                Json
                    .parseToJsonElement(response.bodyAsText())
                    .jsonObject
                    .getValue("code")
                    .jsonPrimitive.content
            }

            HttpStatusCode.Unauthorized -> {
                throw SessionExpired()
            }

            HttpStatusCode.Forbidden -> {
                throw SetupError("Создавать приглашения может только администратор.")
            }

            else -> {
                throw SetupError("Сервер вернул HTTP ${response.status.value} при создании приглашения.")
            }
        }
    }
}
