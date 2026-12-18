package slopsoft.slopify

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_collapse
import slopsoft.slopify.resources.ic_lyrics
import slopsoft.slopify.resources.ic_next
import slopsoft.slopify.resources.ic_note
import slopsoft.slopify.resources.ic_pause
import slopsoft.slopify.resources.ic_play
import slopsoft.slopify.resources.ic_previous
import slopsoft.slopify.resources.ic_repeat
import slopsoft.slopify.resources.ic_repeat_one
import slopsoft.slopify.resources.ic_replay
import slopsoft.slopify.resources.ic_shuffle
import slopsoft.slopify.resources.ic_up

@Composable
internal fun MiniPlayer(
    track: PlayerTrack,
    cover: ImageBitmap?,
    controls: PlayerControls,
    sheet: PlayerSheet,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val progress = controls.progress
    val fraction =
        if (progress.durationMillis > 0) {
            (progress.positionMillis.toFloat() / progress.durationMillis).coerceIn(0f, 1f)
        } else {
            0f
        }
    Surface(
        modifier = modifier.playerSwipe(sheet),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerHigh,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier =
                        Modifier
                            .weight(1f)
                            .clickable(role = Role.Button, onClickLabel = "Открыть плеер", onClick = { sheet.settle(true) })
                            .padding(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TrackArtwork(cover, Modifier.size(46.dp), 10)
                    Column(Modifier.weight(1f)) {
                        Text(
                            track.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            controls.message() ?: controls.deviceName?.let { "$it · ${track.artist}" } ?: track.artist,
                            color = if (controls.error == null) colors.onSurfaceVariant else colors.error,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(painterResource(Res.drawable.ic_up), contentDescription = null, tint = colors.onSurfaceVariant)
                }
                PlayerToggle(controls, expanded = false)
            }
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
        }
    }
}

internal sealed interface PlayerDestination {
    data object Album : PlayerDestination

    data class Artist(
        val name: String,
    ) : PlayerDestination
}

@Composable
internal fun PlayerScreen(
    track: PlayerTrack,
    cover: ImageBitmap?,
    controls: PlayerControls,
    desktop: Boolean,
    sheet: PlayerSheet,
    devices: Devices?,
    ratings: Ratings?,
    loadLyrics: suspend (PlayerTrack) -> String?,
    onSessionExpired: () -> Unit,
    onOpen: (PlayerDestination) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val available = track.libraryId != null || track.downloadId != null
    var showLyrics by remember(available) { mutableStateOf(false) }
    // Keep pointer coordinates fixed while the surface moves under the finger.
    Box(Modifier.fillMaxSize().then(if (showLyrics) Modifier else Modifier.playerSwipe(sheet, scroll))) {
        Surface(Modifier.fillMaxSize().graphicsLayer { translationY = size.height * (1f - sheet.fraction) }) {
            Column(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        listOf(colors.primary.copy(alpha = 0.16f), colors.surface.copy(alpha = 0f)),
                    ),
                ),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { sheet.settle(false) }) {
                        Icon(painterResource(Res.drawable.ic_collapse), contentDescription = "Свернуть плеер")
                    }
                    if (ratings != null && track.libraryId != null) {
                        Row { RatingActions(ratings, track.libraryId) }
                    }
                    if (available) {
                        IconButton(onClick = { showLyrics = !showLyrics }) {
                            Icon(
                                painterResource(Res.drawable.ic_lyrics),
                                if (showLyrics) "Скрыть текст" else "Текст песни",
                                tint = if (showLyrics) colors.primary else colors.onSurface,
                            )
                        }
                    }
                    if (devices != null) {
                        TextButton(onClick = { devices.dialog = true }) {
                            Text(controls.deviceName ?: "Устройства", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (controls.deviceName != null) {
                    devices?.error?.let { Text(it, color = colors.error, modifier = Modifier.align(Alignment.CenterHorizontally)) }
                }
                if (showLyrics) {
                    LyricsPanel(track, controls, loadLyrics, onSessionExpired, Modifier.weight(1f).fillMaxWidth())
                    PlaybackButtons(controls)
                    return@Column
                }
                BoxWithConstraints(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    val sideBySide = desktop && maxWidth >= 660.dp
                    val artworkSize =
                        if (sideBySide) {
                            minOf((maxHeight - 40.dp).coerceIn(240.dp, 380.dp), maxWidth * 0.48f)
                        } else {
                            minOf(maxWidth, (maxHeight - 250.dp).coerceIn(180.dp, 420.dp))
                        }
                    val minContentHeight = maxHeight
                    if (sideBySide) {
                        Row(
                            Modifier
                                .widthIn(max = 900.dp)
                                .fillMaxWidth()
                                .verticalScroll(scroll)
                                .heightIn(min = minContentHeight)
                                .padding(vertical = 20.dp),
                            horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TrackArtwork(cover, Modifier.size(artworkSize))
                            PlayerDetails(track, controls, onOpen, Modifier.widthIn(max = 420.dp).weight(1f))
                        }
                    } else {
                        Column(
                            Modifier
                                .widthIn(max = 460.dp)
                                .fillMaxWidth()
                                .verticalScroll(scroll)
                                .padding(top = 16.dp, bottom = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            TrackArtwork(cover, Modifier.size(artworkSize))
                            PlayerDetails(track, controls, onOpen, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TrackArtwork(
    cover: ImageBitmap?,
    modifier: Modifier,
    cornerRadius: Int = 20,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier =
            modifier.clip(RoundedCornerShape(cornerRadius.dp)).background(
                Brush.linearGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainerHigh)),
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) {
            Image(cover, contentDescription = null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(
                painterResource(Res.drawable.ic_note),
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.fillMaxSize(0.44f),
            )
        }
    }
}

@Composable
private fun PlayerDetails(
    track: PlayerTrack,
    controls: PlayerControls,
    onOpen: (PlayerDestination) -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val progress = controls.progress
    val duration = progress.durationMillis
    var dragPosition by remember(track) { mutableStateOf<Float?>(null) }
    val position = dragPosition?.toLong() ?: progress.positionMillis.coerceIn(0L, duration)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val linked = track.album != null || track.downloadId != null
            Text(
                track.title,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                modifier =
                    if (linked) {
                        Modifier.clickable(onClickLabel = "Открыть альбом") { onOpen(PlayerDestination.Album) }
                    } else {
                        Modifier
                    },
            )
            val artists = track.album?.artists ?: listOfNotNull(track.artist.takeIf { it.isNotBlank() })
            artists.forEach { name ->
                Text(
                    name,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (linked) colors.primary else colors.onSurfaceVariant,
                    modifier =
                        if (linked) {
                            Modifier.clickable(onClickLabel = "Открыть артиста") { onOpen(PlayerDestination.Artist(name)) }
                        } else {
                            Modifier
                        },
                )
            }
        }
        Column {
            val slider = remember(track, duration) { SliderState(trackRange = 0f..duration.coerceAtLeast(1).toFloat()) }
            slider.value = position.toFloat()
            Slider(
                state = slider,
                onValueChange = { dragPosition = it },
                onValueChangeFinished = {
                    dragPosition?.let { controls.seek(it.toLong()) }
                    dragPosition = null
                },
                enabled = controls.canSeek,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Позиция воспроизведения" },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(playbackTime(position), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                Text(
                    if (duration > 0) playbackTime(duration) else "–:––",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        PlaybackButtons(controls)
        controls.message()?.let {
            Text(
                it,
                color = if (controls.error == null) colors.onSurfaceVariant else colors.error,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun PlaybackButtons(controls: PlayerControls) {
    val player = controls.player
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.widthIn(max = 380.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { player?.shuffle() }, enabled = player != null) {
                Icon(
                    painterResource(Res.drawable.ic_shuffle),
                    contentDescription = if (player?.shuffled == true) "Воспроизводить по порядку" else "Перемешать",
                    tint = if (player?.shuffled == true) colors.primary else LocalContentColor.current,
                )
            }
            IconButton(onClick = { player?.move(-1) }, enabled = player?.canPrevious == true) {
                Icon(painterResource(Res.drawable.ic_previous), "Предыдущий трек", Modifier.size(32.dp))
            }
            PlayerToggle(controls, expanded = true)
            IconButton(onClick = { player?.move(1) }, enabled = player?.canNext == true) {
                Icon(painterResource(Res.drawable.ic_next), "Следующий трек", Modifier.size(32.dp))
            }
            IconButton(onClick = { player?.cycleRepeat() }, enabled = player != null) {
                val mode = player?.repeatMode ?: RepeatMode.Off
                Icon(
                    painterResource(if (mode == RepeatMode.One) Res.drawable.ic_repeat_one else Res.drawable.ic_repeat),
                    contentDescription = "Повтор · ${mode.label}",
                    tint = if (mode == RepeatMode.Off) LocalContentColor.current else colors.primary,
                )
            }
        }
    }
}

@Composable
internal fun DownloadIndicator(
    download: DownloadProgress?,
    modifier: Modifier = Modifier,
) {
    val fraction = download?.fraction
    if (fraction == null) {
        CircularProgressIndicator(modifier.size(20.dp), strokeWidth = 2.dp)
    } else {
        CircularProgressIndicator(
            progress = { fraction },
            modifier = modifier.size(20.dp),
            strokeWidth = 2.dp,
            trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f),
            gapSize = 0.dp,
        )
    }
}

@Composable
private fun PlayerToggle(
    controls: PlayerControls,
    expanded: Boolean,
) {
    val loading = controls.status == PlaybackStatus.Loading && controls.error == null
    val playing = controls.status == PlaybackStatus.Playing
    val replay = controls.error != null || controls.status == PlaybackStatus.Ended
    val icon =
        when {
            playing -> Res.drawable.ic_pause
            replay -> Res.drawable.ic_replay
            else -> Res.drawable.ic_play
        }
    val description =
        when {
            playing -> "Пауза"
            controls.error != null -> "Повторить попытку"
            replay -> "Воспроизвести снова"
            controls.status == PlaybackStatus.Paused -> "Продолжить"
            else -> "Воспроизвести"
        }
    val content: @Composable () -> Unit = {
        if (loading) {
            DownloadIndicator(controls.download)
        } else {
            Icon(painterResource(icon), contentDescription = description, modifier = Modifier.size(if (expanded) 32.dp else 24.dp))
        }
    }
    if (expanded) {
        FilledIconButton(onClick = controls.toggle, enabled = !loading, modifier = Modifier.size(68.dp), content = content)
    } else {
        IconButton(onClick = controls.toggle, enabled = !loading, content = content)
    }
}

private fun PlayerControls.message(): String? = error ?: if (status == PlaybackStatus.Loading) "Загрузка аудио…" else null

private fun playbackTime(milliseconds: Long): String {
    val seconds = milliseconds / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}
