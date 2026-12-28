package slopsoft.slopify

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_collapse
import slopsoft.slopify.resources.ic_devices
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
    desktop: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val verticalPadding = if (desktop) 3.dp else 1.dp
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerHigh,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().playerSwipe(sheet).padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier =
                        Modifier
                            .weight(1f)
                            .clickable(role = Role.Button, onClickLabel = "Открыть плеер", onClick = { sheet.settle(true) })
                            .padding(start = 8.dp, top = verticalPadding, bottom = verticalPadding, end = 4.dp),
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
            PlaybackSlider(track, controls, compact = true)
        }
    }
}

internal sealed interface PlayerDestination {
    data object Album : PlayerDestination

    data class Artist(
        val name: String,
    ) : PlayerDestination
}

// Balance the visible gaps around the credits, including the slider's touch padding.
private val artworkToCredits = 22.dp

@Composable
internal fun PlayerScreen(
    track: PlayerTrack,
    cover: ImageBitmap?,
    controls: PlayerControls,
    desktop: Boolean,
    sheet: PlayerSheet,
    devices: Devices?,
    ratings: Ratings?,
    lyricsPreferences: LyricsPreferences,
    loadLyrics: suspend (PlayerTrack) -> String?,
    onSessionExpired: () -> Unit,
    onOpen: (PlayerDestination) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val available = track.libraryId != null || track.downloadId != null
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = desktop && maxWidth - 48.dp >= 660.dp
        var showLyrics by remember(wide, available) { mutableStateOf(false) }
        val lyrics = remember(track, wide, !wide && showLyrics) { LyricsState() }
        if (available && (wide || showLyrics)) {
            LaunchedEffect(lyrics, lyrics.retry) {
                lyrics.fetch({ loadLyrics(track) }, onSessionExpired)
                if (wide) showLyrics = lyrics.song != null
            }
        }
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
                    IconButton(onClick = { sheet.settle(false) }, modifier = Modifier.padding(start = 12.dp, top = 4.dp)) {
                        Icon(painterResource(Res.drawable.ic_collapse), contentDescription = "Свернуть плеер")
                    }
                    val actions: @Composable () -> Unit = {
                        PlayerActions(
                            ratings,
                            track.libraryId,
                            devices,
                            controls.deviceName,
                            lyricsAvailable = available && (!wide || lyrics.song != null || lyrics.failed),
                            showLyrics = showLyrics,
                            retryLyrics = wide && lyrics.failed,
                        ) {
                            if (wide && lyrics.failed) lyrics.retry++ else showLyrics = !showLyrics
                        }
                    }
                    if (controls.deviceName != null) {
                        devices?.error?.let { Text(it, color = colors.error, modifier = Modifier.align(Alignment.CenterHorizontally)) }
                    }
                    if (wide) {
                        BoxWithConstraints(
                            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            WidePlayer(
                                track,
                                cover,
                                controls,
                                onOpen,
                                lyrics,
                                lyricsPreferences,
                                showLyrics,
                                scroll,
                                minOf(maxWidth, 1040.dp),
                                maxHeight,
                                actions,
                            )
                        }
                    } else {
                        if (showLyrics) {
                            LyricsPanel(track, controls, lyrics, lyricsPreferences, Modifier.weight(1f).fillMaxWidth())
                        } else {
                            BoxWithConstraints(
                                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                val artworkSize = minOf(maxWidth, (maxHeight - 184.dp).coerceIn(160.dp, 420.dp))
                                Column(
                                    Modifier
                                        .widthIn(max = 460.dp)
                                        .fillMaxWidth()
                                        .verticalScroll(scroll)
                                        .padding(vertical = 8.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(artworkToCredits),
                                ) {
                                    TrackArtwork(cover, Modifier.size(artworkSize))
                                    PlayerDetails(track, controls, onOpen, Modifier.fillMaxWidth())
                                }
                            }
                        }
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            PlaybackButtons(controls)
                            actions()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerActions(
    ratings: Ratings?,
    libraryId: Long?,
    devices: Devices?,
    deviceName: String?,
    lyricsAvailable: Boolean,
    showLyrics: Boolean,
    retryLyrics: Boolean,
    onLyrics: () -> Unit,
) {
    val canRate = ratings != null && libraryId != null
    val hasTools = lyricsAvailable || devices != null
    if (!canRate && !hasTools) return
    val colors = MaterialTheme.colorScheme
    val group = Modifier.background(colors.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(50))
    Row(
        Modifier.widthIn(max = 380.dp).fillMaxWidth(),
        horizontalArrangement = if (canRate && hasTools) Arrangement.SpaceBetween else Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (ratings != null && libraryId != null) {
            Row(group) { RatingActions(ratings, libraryId) }
        }
        if (hasTools) {
            Row(Modifier.padding(start = if (canRate) 12.dp else 0.dp).then(group), verticalAlignment = Alignment.CenterVertically) {
                if (lyricsAvailable) {
                    IconButton(onClick = onLyrics) {
                        Icon(
                            painterResource(Res.drawable.ic_lyrics),
                            when {
                                retryLyrics -> "Повторить загрузку текста"
                                showLyrics -> "Скрыть текст"
                                else -> "Текст песни"
                            },
                            tint = if (showLyrics) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                }
                if (devices != null) {
                    if (deviceName == null) {
                        IconButton(onClick = { devices.dialog = true }) {
                            Icon(painterResource(Res.drawable.ic_devices), "Устройства", tint = colors.onSurfaceVariant)
                        }
                    } else {
                        TextButton(onClick = { devices.dialog = true }) {
                            Icon(painterResource(Res.drawable.ic_devices), "Устройства")
                            Text(deviceName, Modifier.padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WidePlayer(
    track: PlayerTrack,
    cover: ImageBitmap?,
    controls: PlayerControls,
    onOpen: (PlayerDestination) -> Unit,
    lyrics: LyricsState,
    lyricsPreferences: LyricsPreferences,
    showLyrics: Boolean,
    scroll: ScrollState,
    width: Dp,
    height: Dp,
    actions: @Composable () -> Unit,
) {
    val fraction = animateFloatAsState(if (showLyrics) 1f else 0f, tween(500, easing = LinearEasing))
    val lyricsGap = width * 0.14f
    val playerWidth = minOf((width - lyricsGap) / 2, 410.dp)
    val lyricsWidth = width - playerWidth - lyricsGap
    Box(Modifier.width(width).fillMaxSize()) {
        Layout(
            content = {
                TrackArtwork(cover, Modifier.fillMaxSize())
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PlayerDetails(track, controls, onOpen, Modifier.fillMaxWidth())
                    PlaybackButtons(controls)
                    actions()
                }
            },
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll),
        ) { children, constraints ->
            val w = constraints.maxWidth
            val h = height.roundToPx()
            val gap = 40.dp.roundToPx()
            val column = playerWidth.roundToPx()
            val large = minOf((h - 40.dp.roundToPx()).coerceIn(240.dp.roundToPx(), 380.dp.roundToPx()), (w * 0.48f).toInt())
            val detailsWidth = minOf(w - gap - large, 420.dp.roundToPx())
            val start = (w - large - gap - detailsWidth) / 2
            // Make room below the cover before sliding the controls across.
            val vertical = FastOutSlowInEasing.transform((fraction.value / 0.53f).coerceIn(0f, 1f))
            val horizontal = FastOutSlowInEasing.transform(((fraction.value - 0.35f) / 0.65f).coerceIn(0f, 1f))
            // Reserve room for the controls in short windows. Long titles can still scroll.
            val stackWidth = minOf(column, (height - 308.dp).coerceAtLeast(280.dp).roundToPx())
            val stackLeft = (column - stackWidth) / 2
            val details = children[1].measure(Constraints.fixedWidth(lerp(detailsWidth, stackWidth, horizontal)))
            val spacing = artworkToCredits.roundToPx()
            val side = lerp(large, stackWidth, vertical)
            val artwork = children[0].measure(Constraints.fixed(side, side))
            val closed = maxOf(h, maxOf(large, details.height) + 40.dp.roundToPx())
            val stack = stackWidth + spacing + details.height
            val top = (h - stack).coerceAtLeast(0) / 2
            layout(w, lerp(closed, maxOf(h, stack), vertical)) {
                artwork.placeRelative(lerp(start, stackLeft, vertical), lerp((closed - large) / 2, top, vertical))
                details
                    .placeRelative(
                        lerp(start + large + gap, stackLeft, horizontal),
                        lerp((closed - details.height) / 2, top + stackWidth + spacing, vertical),
                    )
            }
        }
        if (showLyrics || fraction.value > 0f) {
            Crossfade(
                targetState = lyrics.song,
                modifier =
                    Modifier.align(Alignment.CenterEnd).width(lyricsWidth).graphicsLayer {
                        alpha = ((fraction.value - 0.68f) / 0.32f).coerceIn(0f, 1f)
                        translationX = (1f - alpha) * 32.dp.toPx()
                    },
                animationSpec = tween(180),
            ) { song ->
                if (song != null) {
                    LyricsLines(
                        song,
                        controls.takeIf { song === lyrics.song },
                        lyricsPreferences,
                        Modifier.fillMaxSize().padding(vertical = 20.dp),
                        wide = true,
                    )
                } else if (lyrics.loading) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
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
            ArtistLine(track.artists, linked) { name -> onOpen(PlayerDestination.Artist(name)) }
        }
        PlaybackSlider(track, controls, compact = false)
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
private fun PlaybackSlider(
    track: PlayerTrack,
    controls: PlayerControls,
    compact: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val progress = controls.progress
    val duration = progress.durationMillis
    var dragPosition by remember(track, controls.deviceName, controls.canSeek) { mutableStateOf<Float?>(null) }
    val position = dragPosition?.toLong() ?: progress.positionMillis.coerceIn(0L, duration)
    val modifier = if (compact) Modifier.padding(horizontal = 12.dp).height(20.dp) else Modifier
    Column {
        val slider = remember(track, duration) { SliderState(trackRange = 0f..duration.coerceAtLeast(1).toFloat()) }
        slider.value = position.toFloat()
        Slider(
            state = slider,
            track = {
                SliderDefaults.Track(
                    it,
                    modifier = if (compact) Modifier.height(4.dp) else Modifier,
                    enabled = controls.canSeek,
                )
            },
            onValueChange = { dragPosition = it },
            onValueChangeFinished = {
                dragPosition?.let { controls.seek(it.toLong()) }
                dragPosition = null
            },
            enabled = controls.canSeek,
            modifier = modifier.fillMaxWidth().semantics { contentDescription = "Позиция воспроизведения" },
        )
        if (!compact) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(playbackTime(position), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                Text(
                    if (duration > 0) playbackTime(duration) else "–:––",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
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

private val RepeatMode.label: String
    get() =
        when (this) {
            RepeatMode.Off -> "Выкл."
            RepeatMode.All -> "Все"
            RepeatMode.One -> "Один"
        }
