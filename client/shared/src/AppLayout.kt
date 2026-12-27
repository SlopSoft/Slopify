package slopsoft.slopify

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_library
import slopsoft.slopify.resources.ic_search
import slopsoft.slopify.resources.ic_settings

internal val LocalBackHandler = staticCompositionLocalOf<@Composable (Boolean, () -> Unit) -> Unit> { { _, _ -> } }

internal enum class AppTab(
    val label: String,
    val icon: DrawableResource,
) {
    Search("Поиск", Res.drawable.ic_search),
    Library("Библиотека", Res.drawable.ic_library),
    Settings("Настройки", Res.drawable.ic_settings),
}

@Composable
internal fun AppLayout(
    desktop: Boolean,
    storage: AppStorage,
    player: PlayerState,
    suggestedTrack: PlayerTrack?,
    devices: Devices? = null,
    ratings: Ratings? = null,
    loadLyrics: suspend (PlayerTrack) -> String? = { track -> track.downloadId?.let { storage.offline.lyrics(it) } },
    onSessionExpired: () -> Unit = {},
    tab: AppTab? = null,
    onTab: ((AppTab) -> Unit)? = null,
    desktopPlaylists: @Composable () -> Unit = {},
    onBack: (() -> Unit)? = null,
    onOpen: (PlayerTrack, PlayerDestination) -> Unit,
    content: @Composable (expandPlayer: () -> Unit) -> Unit,
) {
    val localTrack = player.request?.track ?: suggestedTrack
    val local = localTrack?.let { rememberPlayerControls(player, it, storage, onSessionExpired) }
    devices?.syncControls(player, local)
    if (devices?.dialog == true) DeviceDialog(devices, local, player)
    val remote = devices?.remote
    val track =
        if (remote != null) {
            remember(remote.id, remote.playback?.get("revision")) { remote.track(devices::cover) }
        } else {
            localTrack
        }
    val controls = if (remote != null) remote.controls(devices::send) else local
    val cover = track?.let { rememberCover(it, it.cover, onSessionExpired) }
    val scope = rememberCoroutineScope()
    val sheet = remember { PlayerSheet(scope) }
    LaunchedEffect(track == null) {
        if (track == null && (sheet.expanded || sheet.moving)) sheet.settle(false)
    }
    LocalBackHandler.current(sheet.expanded || (!desktop && onBack != null)) {
        if (sheet.expanded) sheet.settle(false) else onBack?.invoke()
    }

    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { sheet.height = it.height }) {
        if (!sheet.expanded || sheet.moving) {
            Column(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - 0.35f * sheet.fraction }) {
                if (!desktop || tab == null) Brand(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (desktop && tab != null) {
                        DesktopNav(tab, onTab, devices?.connected == true, desktopPlaylists)
                    }
                    val colors = MaterialTheme.colorScheme
                    val glow =
                        Brush
                            .verticalGradient(
                                listOf(colors.primary.copy(alpha = 0.11f), Color.Transparent),
                                endY = with(LocalDensity.current) { 320.dp.toPx() },
                            )
                    Box(Modifier.weight(1f).fillMaxHeight().background(glow), contentAlignment = Alignment.TopCenter) {
                        content { sheet.settle(true) }
                    }
                }
                if (track != null && controls != null) {
                    MiniPlayer(
                        track,
                        cover,
                        controls,
                        sheet = sheet,
                        desktop = desktop,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = if (desktop) 16.dp else 8.dp, vertical = 6.dp),
                    )
                }
                if (!desktop && tab != null) {
                    MobileNav(tab, onTab, devices?.connected == true)
                } else if (tab == null) {
                    ConnectionStatus(false, Modifier.padding(16.dp))
                }
            }
        }
        if ((sheet.expanded || sheet.moving) && track != null && controls != null) {
            PlayerScreen(
                track,
                cover,
                controls,
                desktop,
                sheet,
                devices,
                ratings,
                storage.settings.lyricsPreferences,
                loadLyrics,
                onSessionExpired,
            ) { destination ->
                sheet.settle(false)
                onOpen(track, destination)
            }
        }
    }
}

fun windowIcon(accent: Int = ThemeColors().accent): Painter {
    val colors = ThemeColors(accent = accent).scheme()
    return LogoPainter(colors.primary, colors.onPrimary)
}

private class LogoPainter(
    private val accent: Color,
    private val background: Color,
) : Painter() {
    override val intrinsicSize = Size(256f, 256f)

    override fun DrawScope.onDraw() {
        drawCircle(background)
        val border = size.minDimension / 38f
        drawCircle(accent, radius = (size.minDimension - border) / 2f, style = Stroke(border))
        inset(border * 2f) {
            scale(size.width / 180f, pivot = Offset.Zero) {
                fun stripe(
                    start: Float,
                    y: Float,
                    peak: Float,
                    width: Float,
                ) {
                    val path = Path()
                    path.moveTo(start, y)
                    path.quadraticTo(88f, peak, 178f - start, y + 2f)
                    drawPath(path, accent, style = Stroke(width, cap = StrokeCap.Round))
                }
                stripe(32f, 69f, 38f, 17f)
                stripe(40f, 97f, 72f, 15f)
                stripe(50f, 121f, 102f, 13f)
            }
        }
    }
}

@Composable
internal fun Brand(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val colors = MaterialTheme.colorScheme
        val logo = remember(colors.primary, colors.onPrimary) { LogoPainter(colors.primary, colors.onPrimary) }
        Image(logo, contentDescription = null, modifier = Modifier.size(38.dp))
        Text("Slopify", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun DesktopNav(
    tab: AppTab,
    onTab: ((AppTab) -> Unit)?,
    connected: Boolean,
    playlists: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .width(208.dp)
            .fillMaxHeight()
            .background(colors.surface)
            .padding(12.dp),
    ) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Brand(Modifier.padding(start = 12.dp, top = 14.dp, bottom = 26.dp))
            AppTab.entries.forEach { item ->
                val selected = tab == item
                val tint = if (selected) colors.onPrimary else colors.onSurfaceVariant
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) colors.primary else Color.Transparent)
                        .selectable(selected = selected, enabled = onTab != null, role = Role.Tab, onClick = { onTab?.invoke(item) })
                        .padding(horizontal = 12.dp, vertical = 13.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(item.icon), contentDescription = null, tint = tint)
                    Text(item.label, color = tint, style = MaterialTheme.typography.titleSmall)
                }
            }
            playlists()
        }
        ConnectionStatus(connected, Modifier.padding(12.dp))
    }
}

@Composable
private fun MobileNav(
    tab: AppTab,
    onTab: ((AppTab) -> Unit)?,
    connected: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    NavigationBar(
        modifier = Modifier.fillMaxWidth(),
        containerColor = colors.surfaceContainerLow,
    ) {
        ConnectionStatus(connected, Modifier.padding(start = 12.dp))
        AppTab.entries.forEach { item ->
            NavigationBarItem(
                selected = tab == item,
                enabled = onTab != null,
                onClick = { onTab?.invoke(item) },
                icon = { Icon(painterResource(item.icon), contentDescription = null) },
                label = { Text(item.label) },
                colors =
                    NavigationBarItemDefaults.colors(
                        selectedIconColor = colors.onPrimary,
                        selectedTextColor = colors.onSurface,
                        indicatorColor = colors.primary,
                    ),
            )
        }
    }
}

@Composable
private fun ConnectionStatus(
    connected: Boolean,
    modifier: Modifier,
) {
    val label = if (connected) "Сервер подключён" else "Сервер не подключён"
    val colors = MaterialTheme.colorScheme
    val tint = if (connected) colors.primary else colors.error
    Canvas(modifier.size(22.dp).semantics { contentDescription = label }) {
        val unit = size.minDimension / 24f
        drawCircle(tint, radius = 10f * unit, style = Stroke(2f * unit))

        fun line(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
        ) {
            drawLine(tint, Offset(x1, y1) * unit, Offset(x2, y2) * unit, 2f * unit, StrokeCap.Round)
        }
        if (connected) {
            line(7f, 12f, 10.5f, 15.5f)
            line(10.5f, 15.5f, 17f, 9f)
        } else {
            line(9f, 9f, 15f, 15f)
            line(9f, 15f, 15f, 9f)
        }
    }
}
