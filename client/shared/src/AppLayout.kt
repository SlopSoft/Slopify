package slopsoft.slopify

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_library
import slopsoft.slopify.resources.ic_search
import slopsoft.slopify.resources.ic_settings
import slopsoft.slopify.resources.slopify_icon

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
    onSessionExpired: () -> Unit = {},
    tab: AppTab? = null,
    onTab: (AppTab) -> Unit = {},
    onBack: (() -> Unit)? = null,
    onOpen: (PlayerTrack, PlayerDestination) -> Unit,
    content: @Composable () -> Unit,
) {
    val track = player.request?.track ?: suggestedTrack
    val controls = track?.let { rememberPlayerControls(player, it, storage, onSessionExpired) }
    val cover = track?.let { rememberCover(it, it.cover, onSessionExpired) }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(track != null) {
        if (track == null) expanded = false
    }
    LocalBackHandler.current(expanded || onBack != null) {
        if (expanded) expanded = false else onBack?.invoke()
    }

    AnimatedContent(
        targetState = expanded && track != null,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            if (targetState) {
                (slideInVertically(tween(320)) { it } togetherWith fadeOut(tween(320), targetAlpha = 0.65f))
                    .apply { targetContentZIndex = 1f }
            } else {
                fadeIn(tween(260), initialAlpha = 0.65f) togetherWith slideOutVertically(tween(260)) { it }
            }
        },
        label = "Player expansion",
    ) { showPlayer ->
        if (showPlayer) {
            if (track != null && controls != null) {
                Surface(Modifier.fillMaxSize()) {
                    PlayerScreen(track, cover, controls, desktop, onCollapse = { expanded = false }) { destination ->
                        expanded = false
                        onOpen(track, destination)
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                BrandBar()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (desktop && tab != null) {
                        DesktopNav(tab, onTab)
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                    }
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                        content()
                    }
                }
                if (track != null && controls != null) {
                    MiniPlayer(
                        track,
                        cover,
                        controls,
                        onExpand = { expanded = true },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = if (desktop) 16.dp else 8.dp, vertical = 6.dp),
                    )
                }
                if (!desktop && tab != null) {
                    MobileNav(tab, onTab)
                }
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
        Image(painterResource(Res.drawable.slopify_icon), contentDescription = null, modifier = Modifier.size(34.dp))
        Text("Slopify", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun BrandBar() {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Brand(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp))
    }
}

@Composable
private fun DesktopNav(
    tab: AppTab,
    onTab: (AppTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .width(196.dp)
            .fillMaxHeight()
            .background(colors.surfaceContainerLow)
            .verticalScroll(rememberScrollState())
            .padding(12.dp)
            .selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppTab.entries.forEach { item ->
            val selected = tab == item
            val tint = if (selected) colors.primary else colors.onSurfaceVariant
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selected) colors.surfaceContainerHigh else Color.Transparent)
                    .selectable(selected = selected, role = Role.Tab, onClick = { onTab(item) })
                    .padding(horizontal = 12.dp, vertical = 13.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(item.icon), contentDescription = null, tint = tint)
                Text(item.label, color = tint, style = MaterialTheme.typography.titleSmall)
            }
        }
    }
}

@Composable
private fun MobileNav(
    tab: AppTab,
    onTab: (AppTab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    NavigationBar(
        modifier = Modifier.fillMaxWidth(),
        containerColor = colors.surfaceContainerLow,
    ) {
        AppTab.entries.forEach { item ->
            NavigationBarItem(
                selected = tab == item,
                onClick = { onTab(item) },
                icon = { Icon(painterResource(item.icon), contentDescription = null) },
                label = { Text(item.label) },
                colors =
                    NavigationBarItemDefaults.colors(
                        selectedIconColor = colors.primary,
                        selectedTextColor = colors.onSurface,
                        indicatorColor = colors.surfaceContainerHigh,
                    ),
            )
        }
    }
}
