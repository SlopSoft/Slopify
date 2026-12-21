package slopsoft.slopify

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals

class ColorWheelTest {
    @Test
    fun hexInputAcceptsOnlyCompleteRgbValues() {
        assertEquals(0x00ABCD, "00aBcD".parseColor())
        assertEquals(0x00ABCD, " #00abcd ".parseColor())
        assertEquals("#00ABCD", 0x00ABCD.hexColor())
        for (invalid in listOf("", "#", "12345", "+12345", "FF000000", "#FF00GG")) {
            assertEquals(null, invalid.parseColor())
        }
    }

    @Test
    fun openingAndConfirmingPreservesRgb() {
        for (r in 0..255 step 17) {
            for (g in 0..255 step 17) {
                for (b in 0..255 step 17) {
                    val rgb = (r shl 16) or (g shl 8) or b
                    assertEquals(rgb, wheelColor(rgb).rgb())
                }
            }
        }
    }

    @Test
    fun markerMatchesTheSelectedColor() {
        for (rgb in listOf(0xFF963F, 0xFF0000, 0x00FF00, 0x0000FF, 0xA13BF9, 0xFF0088)) {
            val color = wheelColor(rgb)
            val point = color.position()
            assertEquals(color.hue, wheelHue(point), 0.001f)
            assertEquals(color.saturation, point.getDistance(), 0.001f)
        }
        assertEquals(Offset.Zero, wheelColor(0x858585).position())
        assertEquals(180f, wheelHue(Offset(-1f, 0f)))
    }
}
