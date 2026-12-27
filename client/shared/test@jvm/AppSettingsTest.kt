package slopsoft.slopify

import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class AppSettingsTest {
    @Test
    fun readsExistingFilesAndFallsBackPerField() {
        val dir = createTempDirectory("slopify-settings").toFile()
        try {
            runBlocking {
                val settings = AppSettings(AppFile(dir))
                settings.loadPlaybackSettings()
                assertEquals(ThemeColors(0, 0xFF963F), settings.theme())
                assertEquals(1, settings.crossfadeSeconds)
                assertEquals(LyricsPreferences(100, true), settings.lyricsPreferences)

                dir.resolve("theme.json").writeText("""{"background":42,"accent":12}""")
                dir.resolve("playback.json").writeText("""{"crossfadeSeconds":3}""")
                dir.resolve("lyrics-settings.json").writeText("""{"fontPercent":130,"centered":false}""")
                settings.loadPlaybackSettings()
                assertEquals(ThemeColors(42, 12), settings.theme())
                assertEquals(3, settings.crossfadeSeconds)
                assertEquals(LyricsPreferences(130, false), settings.lyricsPreferences)

                dir.resolve("theme.json").writeText("""{"background":-1,"accent":42}""")
                assertEquals(ThemeColors(0, 42), settings.theme())
                settings.saveTheme(ThemeColors(42, 12))
                assertEquals(ThemeColors(42, 12), settings.theme())
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
