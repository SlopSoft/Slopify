package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SetupValidationTest {
    @Test
    fun onlyActualFocusLossOrSubmissionStartsValidation() {
        var name = ""
        val field = FieldValidation { usernameError(name, true) }
        field.focusChanged(false)
        field.focusChanged(true)
        assertFalse(field.checked)
        assertNull(field.error)
        field.focusChanged(false)
        assertTrue(field.checked)
        assertEquals("Введите имя пользователя.", field.error)
        name = "Анна"
        assertTrue(field.check())
        assertNull(field.error)
        name = ""
        assertFalse(field.check())
    }

    @Test
    fun addressUsesConnectionRules() {
        assertNotNull(addressError(" "))
        assertNotNull(addressError("http://music.example.org"))
        assertNotNull(addressError("https://user@music.example.org"))
        assertNull(addressError("http://127.0.0.1:8067"))
        assertNull(addressError("https://music.example.org/"))
    }

    @Test
    fun usernameCountsUnicodeCharactersAfterTrimming() {
        assertNotNull(usernameError("  ", true))
        assertNotNull(usernameError("A\tB", true))
        assertNotNull(usernameError(" 🎧🎧 ", true))
        assertNull(usernameError(" 🎧🎧🎧 ", true))
        assertNull(usernameError("🎧".repeat(32), true))
        assertNotNull(usernameError("я".repeat(33), true))
        assertNull(usernameError("я", false))
        assertNull(usernameError("я".repeat(64), false))
        assertNotNull(usernameError("я".repeat(65), false))
    }

    @Test
    fun minimumPasswordLengthOnlyAppliesToRegistration() {
        assertNotNull(passwordError("", false))
        assertNull(passwordError("short", false))
        assertNotNull(passwordError("🎧".repeat(15), true))
        assertNull(passwordError("🎧".repeat(16), true))
        assertNull(passwordError("🎧".repeat(128), true))
        assertNotNull(passwordError("a".repeat(129), true))
        assertNotNull(passwordError("a".repeat(129), false))
    }

    @Test
    fun registrationRequiresCompleteCode() {
        val code = "12345678-abcd-4567-89ab-0123456789ab"
        assertNull(codeError(" $code "))
        assertNotNull(codeError(""))
        assertNotNull(codeError(code.dropLast(1)))
        assertNotNull(codeError(code.replace('-', '0')))
    }
}
