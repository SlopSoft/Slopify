package slopsoft.slopify

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InviteLinksTest {
    @Test
    fun forwardsLinksToRunningWindow() {
        if (!System.getProperty("os.name").startsWith("Linux")) return
        val root = Files.createTempDirectory("invites")
        try {
            InviteLinks(root).use { first ->
                assertTrue(first.start("cold"))
                runBlocking {
                    withTimeout(5000) {
                        assertEquals("cold", first.invitations.first())
                        InviteLinks(root).use { second -> assertFalse(second.start("warm")) }
                        assertEquals("warm", first.invitations.first())
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
