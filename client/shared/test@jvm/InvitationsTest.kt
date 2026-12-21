package slopsoft.slopify

import java.awt.Image
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InvitationsTest {
    private val code = "01234567-89ab-cdef-0123-456789abcdef"

    @Test
    fun quickLoginQrIsDistinctFromRegistration() {
        val server = "https://music.example:8443/path"
        val link = quickLoginLink(server, code)
        val qr = encodeInvite(link)
        val text = checkNotNull(decodeQr(qr.width, qr.width, qr.pixels()))
        val parsed = checkNotNull(parseQuickLogin(text))
        assertEquals(server, parsed.server)
        assertEquals(code, parsed.code)
        assertNull(parseInvitation(text))
        assertNull(parseQuickLogin(Invitation(server, code).link))
        assertNull(parseQuickLogin(quickLoginLink("http://remote", code)))
        assertNull(parseQuickLogin(link + "&code=$code"))
        assertNull(parseQuickLogin(link.dropLast(1)))
    }

    @Test
    fun qrRoundTripsToRegistration() {
        for (server in listOf("https://music.example:8443/path", "http://127.0.0.1:8067", "https://example.org/музыка")) {
            val invite = Invitation(server, code)
            val qr = encodeInvite(invite.link)
            val text = decodeQr(qr.width, qr.width, qr.pixels())
            assertEquals(invite.link, text)
            val parsed = checkNotNull(parseInvitation(checkNotNull(text)))
            assertEquals(server, parsed.server)
            assertEquals(code, parsed.code)
        }
    }

    @Test
    fun rejectsAmbiguousOrUnsafeInvitations() {
        val link = Invitation("https://example.org", code).link
        for (bad in listOf(
            link + "&code=$code",
            link + "#fragment",
            link.dropLast(1),
            link.replace("invite", "another"),
            link.replace("server=", "other="),
            "https://example.org",
            link + " ".repeat(4096),
        )) {
            assertNull(parseInvitation(bad))
        }
        for (bad in listOf(
            "http://remote",
            "https://user@host",
            "https:///path",
            "https://host?x",
            "https://host#fragment",
            "file:///tmp",
            "https://host\u202e.org",
            "https://host\n",
        )) {
            assertNull(parseInvitation(Invitation(bad, code).link))
        }
    }

    @Test
    fun desktopClipboardContainsReadableImage() {
        val link = Invitation("https://music.example", code).link
        val clipboard = Clipboard("test")
        clipboard.setContents(QrImage(encodeInvite(link)), null)
        assertEquals(link, readImage(clipboard.getData(DataFlavor.imageFlavor) as Image))
    }

    @Test
    fun ignoresBlankImage() {
        assertNull(decodeQr(400, 400, IntArray(400 * 400)))
    }
}
