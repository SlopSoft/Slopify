package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal class RatingsApi(
    private val client: HttpClient,
    private val endpoint: Url,
    private val token: String,
) {
    suspend fun ratings(): Map<Long, Boolean> =
        client.libraryResponse(endpoint, token, "/me/ratings").associate {
            val item = it.jsonObject
            item.getValue("id").jsonPrimitive.long to item.getValue("liked").jsonPrimitive.boolean
        }

    suspend fun rate(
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
}
