package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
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
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val MAX_PREVIEW_BYTES = 52 * 1024 * 1024

private val yandexCover = Regex("https://(avatars|music-avatars[.]music)[.]yandex[.]net/get-music-content/[a-zA-Z0-9._/-]+/600x600")

internal fun onlineResults(body: String): OnlineResults {
    val root = Json.parseToJsonElement(body).jsonObject
    val items =
        root.getValue("results").jsonArray.map { element ->
            val item = element.jsonObject

            fun field(name: String) = item[name]?.jsonPrimitive?.content.orEmpty()
            val ref = onlineReference(field("id"))
            SearchTrack(
                ref,
                field("title"),
                field("artist"),
                field("source"),
                field("album"),
                field("cover_url"),
                if (ref is RecordingRef) ref.searchFallback(field("fallback")) else null,
            )
        }
    return OnlineResults(items, root.getValue("unavailable").jsonPrimitive.content)
}

internal class SearchApi(
    private val client: HttpClient,
    private val endpoint: Url,
    private val token: String,
    private val serverCover: suspend (String) -> ByteArray?,
) {
    suspend fun library(query: String): List<Song> =
        Json.parseToJsonElement(searchResults("/library/search", query)).jsonArray.map { song(it.jsonObject) }

    suspend fun online(
        query: String,
        collection: CollectionRef?,
    ): OnlineResults {
        val kind = collection?.type ?: "all"
        val value = collection?.key ?: query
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
        val tracks = mutableListOf<RecordingRef>()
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
                tracks += RecordingRef(entry.jsonPrimitive.content)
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
        id: RecordingRef,
        onProgress: (ImportProgress) -> Unit = {},
    ): ImportedRecording {
        onProgress(ImportProgress())
        return client
            .preparePut(apiEndpoint(endpoint, "/library/imports/${id.path}")) {
                bearerAuth(token)
                importTimeout()
            }.execute { response ->
                when (response.sessionStatus) {
                    HttpStatusCode.OK -> receiveImport(response.bodyAsChannel(), onProgress)
                    HttpStatusCode.NotFound -> throw TrackUnavailable()
                    else -> throw importError(response.sessionStatus)
                }
            }
    }

    suspend fun downloadPreview(
        track: SearchTrack,
        progress: DownloadProgress,
        write: (ByteArray, Int) -> Unit,
    ) = track.withFallback { id ->
        client
            .prepareGet(apiEndpoint(endpoint, "/search/${id.path}/audio")) {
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

    suspend fun cover(track: SearchTrack): ByteArray? {
        if (track.ref.proxyCover ||
            (track.kind == SearchKind.Artist && track.coverUrl.isEmpty())
        ) {
            return serverCover("/search/${track.id}/cover")
        }
        if (!yandexCover.matches(track.coverUrl)) return null
        return client.prepareGet(track.coverUrl).execute { response ->
            val length = response.headers[HttpHeaders.ContentLength]?.toIntOrNull()
            if (response.status != HttpStatusCode.OK || length == null || length !in 1..MAX_COVER_BYTES) return@execute null
            response.bodyAsChannel().readByteArray(length)
        }
    }
}
