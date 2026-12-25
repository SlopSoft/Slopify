package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RatingsTest {
    @Test
    fun switchesAndClearsRatingsOnlyAfterSuccessfulWrites() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val api = SetupApi()
        val changes = mutableListOf<String>()
        server.createContext("/me/ratings") { request ->
            request.use {
                if (request.requestHeaders.getFirst("Authorization") != "Bearer token") {
                    request.sendResponseHeaders(401, -1)
                } else if (request.requestMethod == "GET" && request.requestURI.path == "/me/ratings") {
                    request.sendResponseHeaders(200, 0)
                    request.responseBody.write("""[{"id":7,"liked":false}]""".encodeToByteArray())
                } else if (request.requestMethod != "POST" || request.requestHeaders.getFirst("Content-Type") != "application/json") {
                    request.sendResponseHeaders(400, -1)
                } else {
                    changes += request.requestBody.bufferedReader().readText()
                    request.sendResponseHeaders(if (request.requestURI.path == "/me/ratings/7") 204 else 401, -1)
                }
            }
        }
        server.start()
        try {
            val endpoint = setupEndpoint("http://127.0.0.1:${server.address.port}")
            var expired = false
            val ratings =
                runBlocking {
                    val state = Ratings(this, api, endpoint, "token") { expired = true }
                    state.refresh()
                    assertEquals(false, state[7])
                    state.toggle(7, true)
                    state.toggle(7, true)
                    state.toggle(7, false)
                    state.toggle(8, true)
                    state
                }
            assertEquals(listOf("true", "null", "false", "true"), changes)
            assertEquals(false, ratings[7])
            assertNull(ratings[8])
            assertEquals(true, expired)
        } finally {
            api.close()
            server.stop(0)
        }
    }
}
