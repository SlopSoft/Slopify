package slopsoft.slopify

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AccessStateTest {
    private class Vault : SessionVault {
        val values = mutableMapOf<String, String>()
        var locked = false
        var removals = 0

        override fun store(value: String): String {
            val id = values.size.toString()
            values[id] = value
            return id
        }

        override fun read(reference: String): String {
            check(!locked)
            return values.getValue(reference)
        }

        override fun remove(reference: String) {
            removals++
            values.remove(reference)
        }
    }

    private val token = "a".repeat(64)

    private fun withState(test: suspend (AccessState, SessionStore, Vault) -> Unit) {
        val root = createTempDirectory("slopify-access").toFile()
        val api = SetupApi()
        val vault = Vault()
        val sessions = SessionStore(AppFile(root.resolve("connection.json")), vault)
        try {
            runBlocking {
                val scope = CoroutineScope(coroutineContext + SupervisorJob())
                try {
                    withTimeout(5000) { test(AccessState(api, sessions, scope), sessions, vault) }
                } finally {
                    scope.cancel()
                }
            }
        } finally {
            api.close()
            root.deleteRecursively()
        }
    }

    private suspend fun AccessState.settled() {
        while (busy) delay(1)
    }

    @Test
    fun offlineRestoreAndSimultaneousExpiryCannotEndTheNextSession() =
        withState { state, sessions, vault ->
            val address = "http://127.0.0.1:1"
            sessions.save(address, AccountSession(token, true, "Alice"))
            state.restore()
            state.offline = true
            state.settled()
            assertTrue(state.offline)
            state.offline = false
            val old = assertNotNull(state.session)
            val polling = old.scope.launch { awaitCancellation() }
            state.expire(old)
            state.expire(old)
            state.settled()
            assertTrue(polling.isCancelled)
            assertEquals(1, vault.removals)
            assertEquals(address, sessions.load()?.address)
            assertNull(sessions.load()?.secret)
            assertEquals(SetupStep.Configured, state.step)
            sessions.save(address, AccountSession("b".repeat(64), false, "Bob"))
            state.restore()
            state.settled()
            val current = assertNotNull(state.session)
            state.expire(old)
            assertSame(current, state.session)
            assertEquals("Bob", current.username)
        }

    @Test
    fun lockedVaultAllowsOfflineAccessAndRetry() =
        withState { state, sessions, vault ->
            sessions.save("https://music.example.org", AccountSession(token, false, "Bob"))
            vault.locked = true
            state.restore()
            state.settled()
            assertNull(state.session)
            assertNotNull(state.error)
            assertTrue(state.restoredConnection)
            assertEquals(SetupStep.Restore, state.step)
            vault.locked = false
            state.restore()
            state.settled()
            assertEquals("Bob", state.session?.username)
        }

    @Test
    fun upgradesLegacySessionAndHandlesLogoutDuringAnOutstandingRequest() =
        withState { state, sessions, _ ->
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val methods = mutableListOf<String>()
            server.createContext("/prefix/session") { request ->
                request.use {
                    if (request.requestHeaders.getFirst("Authorization") != "Bearer $token") {
                        request.sendResponseHeaders(401, -1)
                    } else {
                        methods.add(request.requestMethod)
                        if (request.requestMethod == "GET") {
                            request.sendResponseHeaders(200, 0)
                            request.responseBody.write("""{"username":"Alice"}""".encodeToByteArray())
                        } else {
                            request.sendResponseHeaders(204, -1)
                        }
                    }
                }
            }
            server.start()
            try {
                val address = "http://127.0.0.1:${server.address.port}/prefix"
                sessions.save(address, AccountSession(token, false))
                state.restore()
                state.settled()
                assertEquals("Alice", sessions.unlock(checkNotNull(sessions.load())).username)
                val active = assertNotNull(state.session)
                val job = active.scope.launch { awaitCancellation() }
                state.logout(active)
                state.settled()
                assertTrue(job.isCancelled)
                assertEquals(listOf("GET", "DELETE"), methods)
                assertNull(state.session)
                assertNull(sessions.load()?.secret)
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun neverFollowsRedirectsOrSendsCredentialsToAnotherEndpoint() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val api = SetupApi()
        val paths = mutableListOf<String>()
        server.createContext("/") { request ->
            request.use {
                paths.add(request.requestURI.path)
                request.responseHeaders.add("Location", "/elsewhere")
                request.sendResponseHeaders(302, -1)
            }
        }
        server.start()
        try {
            val address = "http://127.0.0.1:${server.address.port}"
            val remote = api.session(setupEndpoint("$address/prefix"), token)
            runBlocking {
                assertFailsWith<SetupError> { remote.albums() }
                val other = TrackAudio.Remote(setupEndpoint(address), token, 1, null) { _, _ -> error("unused") }
                assertFailsWith<IllegalArgumentException> { remote.download(other, { _, _ -> }) }
            }
            assertEquals(listOf("/prefix/library/albums"), paths)
        } finally {
            api.close()
            server.stop(0)
        }
    }
}
