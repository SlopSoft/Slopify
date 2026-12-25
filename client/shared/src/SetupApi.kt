package slopsoft.slopify

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal const val MAX_COVER_BYTES = 5 * 1024 * 1024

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

internal class SetupApi {
    private val client = createHttpClient()

    fun close() = client.close()

    fun session(
        endpoint: Url,
        token: String,
    ) = SessionApi(client, endpoint, token)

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
}
