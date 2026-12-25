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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal class PlaylistApi(
    private val client: HttpClient,
    private val endpoint: Url,
    private val token: String,
) {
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

    suspend fun playlistTracks(id: Long): List<Song> = client.libraryResponse(endpoint, token, "/playlists/$id").map { song(it.jsonObject) }

    suspend fun change(command: PlaylistCommand): Long =
        when (command) {
            is PlaylistCommand.Create -> send(null, "name", command.name)
            is PlaylistCommand.Rename -> send(command.id, "rename", command.name)
            is PlaylistCommand.Delete -> send(command.id, "delete", "")
            is PlaylistCommand.Invite -> send(command.id, "invite", command.username)
            is PlaylistCommand.Revoke -> send(command.id, "revoke", command.username)
            is PlaylistCommand.Add -> send(command.id, "add", command.track.toString())
            is PlaylistCommand.Remove -> send(command.id, "remove", command.track.toString())
            is PlaylistCommand.Move -> send(command.id, if (command.up) "up" else "down", command.track.toString())
        }

    private suspend fun send(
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
}
