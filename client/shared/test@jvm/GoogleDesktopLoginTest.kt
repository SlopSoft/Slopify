package slopsoft.slopify

import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import java.net.HttpURLConnection
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GoogleDesktopLoginTest {
    private val state = "a".repeat(43)

    private fun pending(port: String) =
        MusicStatus(
            "pending",
            "https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A$port&state=$state",
        )

    @Test
    fun acceptsOnlyTheExpectedStateAndSendsCodeToSlopify() {
        val actions = mutableListOf<String>()
        val status =
            runBlocking {
                checkNotNull(desktopGoogleLogin)({ action ->
                    actions += action
                    if (action.startsWith("desktop:")) pending(action.substringAfter(':')) else MusicStatus("connected")
                }) { url ->
                    val redirect = Url(url).parameters["redirect_uri"]

                    fun callback(value: String): Int {
                        val connection = URI.create("$redirect/?state=$value&code=4%2Ftest").toURL().openConnection() as HttpURLConnection
                        connection.readTimeout = 3000
                        return connection.responseCode.also { connection.disconnect() }
                    }
                    assertEquals(400, callback("unrelated"))
                    assertEquals(200, callback(state))
                }
            }
        assertEquals("connected", status.state)
        assertEquals(2, actions.size)
        assertEquals("complete:$state:4/test", actions.last())
    }

    @Test
    fun rejectsRedirectToAnotherListener() {
        assertFailsWith<IllegalArgumentException> {
            runBlocking { checkNotNull(desktopGoogleLogin)({ pending("1") }) { error("Unexpected browser launch") } }
        }
    }
}
