package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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
                    val remote = api.session(endpoint, "token").ratings
                    val state = Ratings(this, remote::ratings, remote::rate) { expired = true }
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

    @Test
    fun failedWriteKeepsPreviousValueAndRevision() {
        val ratings =
            runBlocking {
                val state = Ratings(this, { mapOf(1L to true) }, { _, _ -> error("write failed") }) {}
                state.refresh()
                state.toggle(1, false)
                state
            }
        assertEquals(true, ratings[1])
        assertEquals(0, ratings.revision)
        assertNotNull(ratings.error)
    }

    @Test
    fun toggleWaitsForConcurrentRefresh() {
        val writes = mutableListOf<Boolean?>()
        val ratings =
            runBlocking {
                val started = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val state =
                    Ratings(this, {
                        started.complete(Unit)
                        finish.await()
                        mapOf(1L to true)
                    }, { _, liked -> writes.add(liked) }) {}
                launch { state.refresh() }
                started.await()
                state.toggle(1, true)
                finish.complete(Unit)
                state
            }
        assertEquals(listOf<Boolean?>(null), writes)
        assertNull(ratings[1])
        assertEquals(1, ratings.revision)
    }
}
