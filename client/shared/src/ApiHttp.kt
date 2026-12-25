package slopsoft.slopify

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

internal fun createHttpClient() =
    HttpClient {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 15_000 }
    }

internal val HttpResponse.sessionStatus: HttpStatusCode
    get() = if (status == HttpStatusCode.Unauthorized) throw SessionExpired() else status

internal fun HttpRequestBuilder.deviceTimeout() = timeout { requestTimeoutMillis = 4500 }

internal fun HttpRequestBuilder.editTimeout() = timeout { requestTimeoutMillis = 180_000 }

internal fun HttpRequestBuilder.importTimeout() =
    timeout {
        requestTimeoutMillis = 170_000
        socketTimeoutMillis = 170_000
    }

internal fun HttpRequestBuilder.audioTimeout() =
    timeout {
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = 15_000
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

internal fun apiEndpoint(
    setup: Url,
    path: String,
): Url = Url(setup.toString().removeSuffix("/setup") + path)

internal suspend fun HttpClient.libraryResponse(
    endpoint: Url,
    token: String,
    path: String,
) = get(apiEndpoint(endpoint, path)) { bearerAuth(token) }.let { response ->
    when (response.sessionStatus) {
        HttpStatusCode.OK -> Json.parseToJsonElement(response.bodyAsText()).jsonArray
        HttpStatusCode.NotFound -> throw SetupError("Запрошенный раздел больше недоступен.")
        else -> throw SetupError("Не удалось загрузить библиотеку. HTTP ${response.sessionStatus.value}.")
    }
}
