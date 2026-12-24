package slopsoft.slopify

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress

internal actual val desktopGoogleLogin: DesktopGoogleLogin? = ::loginWithBrowser

private fun HttpExchange.reply(status: Int) {
    responseHeaders.set("Cache-Control", "no-store")
    responseHeaders.set("Referrer-Policy", "no-referrer")
    responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
    val message = if (status == 200) "Вернитесь в Slopify для проверки подключения. Эту вкладку можно закрыть." else "Invalid request"
    val bytes = message.encodeToByteArray()
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private suspend fun loginWithBrowser(
    request: suspend (String) -> MusicStatus,
    open: (String) -> Unit,
): MusicStatus {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 4)
    val port = server.address.port
    val result = CompletableDeferred<String?>()
    try {
        val pending = request("desktop:$port")
        if (pending.state != "pending") return pending
        require(pending.code.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        val params = Url(pending.code).parameters
        require(params["redirect_uri"] == "http://127.0.0.1:$port")
        val state = checkNotNull(params["state"])
        require(Regex("[a-zA-Z0-9_-]{43}").matches(state))
        server.createContext("/") { exchange ->
            exchange.use {
                val query = it.requestURI.rawQuery.orEmpty()
                if (it.requestMethod != "GET" || it.requestURI.rawPath != "/" ||
                    it.requestHeaders.getFirst("Host") != "127.0.0.1:$port" || query.length > 4096
                ) {
                    it.reply(400)
                    return@use
                }
                val fields = runCatching { parseQueryString(query) }.getOrNull()
                if (fields == null || fields.getAll("state") != listOf(state)) {
                    it.reply(400)
                    return@use
                }
                val code = fields.getAll("code")?.singleOrNull()
                if (code.isNullOrBlank() && fields["error"] == null) {
                    it.reply(400)
                    return@use
                }
                it.reply(200)
                result.complete(if (fields["error"] == null) code else null)
            }
        }
        server.start()
        open(pending.code)
        val code = withTimeoutOrNull(600_000) { result.await() } ?: return request("cancel")
        return request("complete:$state:$code")
    } finally {
        server.stop(0)
    }
}
