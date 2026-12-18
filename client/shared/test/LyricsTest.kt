package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsTest {
    @Test
    fun handlesRepeatedLinesOffsetsAndSeekingBackwards() {
        val lyrics =
            checkNotNull(
                parseLyrics(
                    """{"duration":100,"synced":true,"text":"[offset:+100]\n[00:04.5][00:01.20] А\n[00:03.123] Б\n[00:03.123] В"}""",
                ),
            )
        assertEquals(listOf(1100L, 3023L, 4400L), lyrics.lines.map { it.time })
        assertEquals("Б\nВ", lyrics.lines[1].text)
        assertEquals(-1, lyrics.active(1099))
        assertEquals(2, lyrics.active(4400))
        assertEquals(1, lyrics.active(3023))
        assertEquals(0, lyrics.active(3022))
        assertTrue(lyrics.timed(101_000))
        assertFalse(lyrics.timed(104_000))
        assertFalse(lyrics.timed(0))
    }

    @Test
    fun plainLyricsRemainReadableWithoutSeeking() {
        val lyrics = checkNotNull(parseLyrics("""{"duration":90,"synced":false,"text":"А\n\nБ"}"""))
        assertEquals(listOf("А", "", "Б"), lyrics.lines.map { it.text })
        assertFalse(lyrics.timed(90_000))
    }
}
