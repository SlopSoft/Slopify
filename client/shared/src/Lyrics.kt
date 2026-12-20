package slopsoft.slopify

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.math.abs

private const val LINE_TRANSITION_MS = 420
internal const val MAX_LYRICS_BYTES = 640 * 1024
private val timestamp = Regex("""\[(\d{1,3}):([0-5]\d)(?:\.(\d{1,3}))?\]""")
private val offset = Regex("""\[offset:([+-]?\d{1,8})\]""", RegexOption.IGNORE_CASE)

internal val lyricsFontRange = 70..150

internal data class LyricsPreferences(
    val fontPercent: Int = 100,
    val centered: Boolean = true,
) {
    init {
        require(fontPercent in lyricsFontRange)
    }
}

internal data class LyricLine(
    val time: Long,
    val text: String,
)

internal data class Lyrics(
    val duration: Long,
    val lines: List<LyricLine>,
) {
    fun active(position: Long): Int {
        val index = lines.binarySearchBy(position) { it.time }
        return if (index >= 0) index else -index - 2
    }

    fun timed(durationMillis: Long) = lines.first().time >= 0 && durationMillis > 0 && abs(durationMillis - duration) <= 2500
}

internal fun parseLyrics(body: String): Lyrics? {
    val data = Json.parseToJsonElement(body).jsonObject
    val text =
        data
            .getValue("text")
            .jsonPrimitive.content
            .trim()
    if (text.isEmpty()) return null
    val synced = data.getValue("synced").jsonPrimitive.boolean
    val duration = data.getValue("duration").jsonPrimitive.long * 1000
    val shift =
        offset
            .find(text)
            ?.groupValues
            ?.get(1)
            ?.toLong() ?: 0L
    val lines = mutableListOf<LyricLine>()
    if (synced) {
        for (line in text.lineSequence()) {
            val tags = timestamp.findAll(line).take(16).toList()
            if (tags.isEmpty()) continue
            val words = line.substring(tags.last().range.last + 1).trim()
            for (tag in tags) {
                val (minutes, seconds, fraction) = tag.destructured
                val time = minutes.toLong() * 60000 + seconds.toLong() * 1000 + fraction.padEnd(3, '0').toLong()
                lines.add(LyricLine((time - shift).coerceAtLeast(0), words))
            }
        }
    }
    if (lines.none { it.text.isNotBlank() }) {
        return Lyrics(duration, text.lines().map { LyricLine(-1, it) })
    }
    val ordered =
        lines
            .groupBy { it.time }
            .map { (time, group) ->
                LyricLine(
                    time,
                    group
                        .map { it.text }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .joinToString("\n"),
                )
            }.sortedBy { it.time }
    return Lyrics(duration, ordered)
}

internal class LyricsState {
    var song by mutableStateOf<Lyrics?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set
    var retry by mutableStateOf(0)

    suspend fun fetch(
        load: suspend () -> String?,
        onSessionExpired: () -> Unit,
    ) {
        loading = true
        failed = false
        try {
            val body = load()
            song = withContext(Dispatchers.Default) { body?.let(::parseLyrics) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
}

@Composable
internal fun LyricsPanel(
    track: PlayerTrack,
    controls: PlayerControls,
    state: LyricsState,
    preferences: LyricsPreferences,
    modifier: Modifier,
) = key(track) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(track.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(track.artist, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val song = state.song
        if (song == null) {
            Column(
                Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                when {
                    state.loading -> {
                        CircularProgressIndicator()
                    }

                    state.failed -> {
                        Text("Не удалось загрузить текст.")
                        TextButton(onClick = { state.retry++ }) { Text("Повторить") }
                    }

                    else -> {
                        Text("Текст недоступен.")
                    }
                }
            }
        } else {
            LyricsLines(song, controls, preferences, Modifier.weight(1f))
        }
    }
}

@Composable
internal fun LyricsLines(
    song: Lyrics,
    controls: PlayerControls?,
    preferences: LyricsPreferences,
    modifier: Modifier,
    wide: Boolean = false,
) = key(song) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        val timed = controls != null && song.timed(controls.progress.durationMillis)
        val active = if (timed) song.active(controls.progress.positionMillis) else -1
        val type = MaterialTheme.typography
        val base =
            when {
                !wide -> type.titleLarge
                timed -> type.headlineLarge
                else -> type.headlineMedium
            }
        val factor = preferences.fontPercent / 100f
        val style = base.copy(fontSize = base.fontSize * factor, lineHeight = base.lineHeight * factor)
        val state = rememberLazyListState()
        LaunchedEffect(active, timed) {
            if (!timed) return@LaunchedEffect
            val target = active.coerceAtLeast(0)
            val item = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
            if (wide && item != null) {
                state.animateScrollBy(item.offset.toFloat(), tween(LINE_TRANSITION_MS))
            } else {
                state.animateScrollToItem(target)
            }
        }
        BoxWithConstraints(Modifier.widthIn(max = 680.dp).weight(1f).fillMaxWidth()) {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = state,
                contentPadding =
                    when {
                        !timed -> PaddingValues(vertical = 20.dp)
                        wide -> PaddingValues(top = maxHeight * 0.4f, bottom = maxHeight * 0.6f)
                        else -> PaddingValues(vertical = maxHeight * 0.4f)
                    },
            ) {
                itemsIndexed(song.lines) { index, line ->
                    val highlight by animateFloatAsState(
                        targetValue = if (index == active) 1f else 0f,
                        animationSpec = tween(LINE_TRANSITION_MS),
                    )
                    // Keep line breaks and scroll offsets stable while the active line grows.
                    val scale =
                        if (wide && timed) {
                            val resting = type.headlineMedium.fontSize.value / type.headlineLarge.fontSize.value
                            Modifier.graphicsLayer {
                                if (!preferences.centered) transformOrigin = TransformOrigin(0f, 0.5f)
                                scaleX = resting + (1f - resting) * highlight
                                scaleY = scaleX
                            }
                        } else {
                            Modifier
                        }
                    Text(
                        line.text,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = timed && controls.canSeek && line.text.isNotBlank()) {
                                    controls?.seek?.invoke(line.time)
                                }.padding(vertical = 8.dp)
                                .then(scale),
                        color = if (timed) lerp(colors.onSurfaceVariant, colors.primary, highlight) else colors.onSurface,
                        textAlign = if (preferences.centered) TextAlign.Center else TextAlign.Start,
                        style = style,
                        fontWeight = if (timed) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
        if (!timed) {
            Text(
                "Без синхронизации",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}
