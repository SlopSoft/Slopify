package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SessionStoreTest {
    private val server = Connection("https://music.example.org/slopify/")
    private val session = AccountSession("ab".repeat(32), true, "Иван")

    @Test
    fun restoresTokenAndRoleForOriginalServer() {
        val restored = server.decode(session.encode(server.endpoint))
        assertEquals(session.token, restored.token)
        assertTrue(restored.isAdmin)
        assertEquals(session.username, restored.username)
    }

    @Test
    fun acceptsLegacySessionsWithoutUsername() {
        val legacy = AccountSession(session.token, false)
        val restored = server.decode(legacy.encode(server.endpoint))
        assertEquals(null, restored.username)
        assertEquals(legacy.token, restored.token)
    }

    @Test
    fun rejectsChangedHostOrPath() {
        val saved = session.encode(server.endpoint)
        assertFailsWith<IllegalStateException> { Connection("https://other.example.org/slopify").decode(saved) }
        assertFailsWith<IllegalStateException> { Connection("https://music.example.org/other").decode(saved) }
    }

    @Test
    fun rejectsInvalidCredentialsAndInsecureRemoteUrls() {
        assertFailsWith<SetupError> { AccountSession("ab".repeat(31), false) }
        assertFailsWith<SetupError> { AccountSession("z".repeat(64), false) }
        assertFailsWith<SetupError> { Connection("http://music.example.org") }
    }
}
