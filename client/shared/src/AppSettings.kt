package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class AppSettings(
    private val dataDir: AppFile,
) {
    private val playbackSettings = dataDir.resolve("playback.json")
    var crossfadeSeconds by mutableIntStateOf(1)
        private set

    private val lyricsSettings = dataDir.resolve("lyrics-settings.json")
    var lyricsPreferences by mutableStateOf(LyricsPreferences())
        private set

    suspend fun loadPlaybackSettings() {
        lyricsPreferences =
            withContext(Dispatchers.IO) {
                val values = readStorageJson(lyricsSettings)
                val defaults = LyricsPreferences()
                LyricsPreferences(
                    values.string("fontPercent")?.toIntOrNull()?.takeIf { it in lyricsFontRange } ?: defaults.fontPercent,
                    values.string("centered")?.toBooleanStrictOrNull() ?: defaults.centered,
                )
            }
        crossfadeSeconds =
            withContext(Dispatchers.IO) {
                readStorageJson(playbackSettings).string("crossfadeSeconds")?.toIntOrNull()?.takeIf { it in 0..MAX_CROSSFADE_SECONDS } ?: 1
            }
    }

    suspend fun saveLyricsPreferences(preferences: LyricsPreferences) {
        withContext(Dispatchers.IO) {
            val values =
                buildJsonObject {
                    put("fontPercent", preferences.fontPercent)
                    put("centered", preferences.centered)
                }
            lyricsSettings.writeText(values.toString())
        }
        lyricsPreferences = preferences
    }

    suspend fun saveCrossfade(seconds: Int) {
        require(seconds in 0..MAX_CROSSFADE_SECONDS)
        withContext(Dispatchers.IO) {
            playbackSettings.writeText(buildJsonObject { put("crossfadeSeconds", seconds) }.toString())
        }
        crossfadeSeconds = seconds
    }

    suspend fun theme(): ThemeColors =
        withContext(Dispatchers.IO) {
            val defaults = ThemeColors()
            val values = readStorageJson(dataDir.resolve("theme.json"))
            ThemeColors(
                background = values.color("background") ?: defaults.background,
                accent = values.color("accent") ?: defaults.accent,
            )
        }

    suspend fun saveTheme(colors: ThemeColors) {
        withContext(Dispatchers.IO) {
            val values =
                buildJsonObject {
                    put("background", colors.background)
                    put("accent", colors.accent)
                }
            dataDir.resolve("theme.json").writeText(values.toString())
        }
    }

    private fun JsonObject.color(key: String): Int? = string(key)?.toIntOrNull()?.takeIf { it in 0..0xFFFFFF }
}

internal data class ThemeColors(
    val background: Int = 0x000000,
    val accent: Int = 0xFF963F,
)
