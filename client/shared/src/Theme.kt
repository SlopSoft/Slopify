package slopsoft.slopify

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun ThemeColors.scheme(): ColorScheme {
    val surface = Color(background or 0xFF000000.toInt())
    val primary = Color(accent or 0xFF000000.toInt())
    val light = surface.luminance() > 0.179f
    val foreground = if (light) Color.Black else Color.White
    val defaults = if (light) lightColorScheme() else darkColorScheme()
    return defaults.copy(
        background = surface,
        surface = surface,
        surfaceContainerLow = lerp(surface, foreground, 0.035f),
        surfaceContainer = lerp(surface, foreground, 0.055f),
        surfaceContainerHigh = lerp(surface, foreground, 0.09f),
        surfaceContainerHighest = lerp(surface, foreground, 0.14f),
        surfaceTint = primary,
        onBackground = foreground,
        onSurface = foreground,
        onSurfaceVariant = lerp(surface, foreground, 0.72f),
        primary = primary,
        onPrimary = if (primary.luminance() > 0.179f) Color.Black else Color.White,
    )
}

@Composable
internal fun ThemeColorFields(
    colors: ThemeColors,
    saving: Boolean,
    saveError: Boolean,
    onSave: (ThemeColors) -> Unit,
) {
    val defaults = ThemeColors()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ColorSetting("Цвет фона", colors.background, !saving) { onSave(colors.copy(background = it)) }
        ColorSetting("Акцентный цвет", colors.accent, !saving) { onSave(colors.copy(accent = it)) }
        if (saveError) {
            Text("Не удалось сохранить цвета.", color = MaterialTheme.colorScheme.error)
        }
        TextButton(enabled = !saving && colors != defaults, onClick = { onSave(defaults) }) {
            Text("По умолчанию")
        }
    }
}

internal fun Int.hexColor(): String = "#" + toString(16).padStart(6, '0').uppercase()

internal fun String.parseColor(): Int? =
    trim()
        .removePrefix("#")
        .takeIf { it.length == 6 && it.all { digit -> digit in "0123456789abcdefABCDEF" } }
        ?.toIntOrNull(16)

@Composable
private fun ColorSetting(
    label: String,
    rgb: Int,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var showWheel by rememberSaveable { mutableStateOf(false) }
    if (showWheel) {
        ColorWheelDialog(label, rgb, onDismiss = { showWheel = false }) {
            onChange(it)
            showWheel = false
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Выбрать цвет") { showWheel = true }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ColorSample(rgb)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Box(Modifier.size(32.dp).background(Brush.sweepGradient(wheelColors), CircleShape))
    }
}

@Composable
internal fun ColorSample(value: Int) {
    Box(
        Modifier
            .size(32.dp)
            .background(Color(value or 0xFF000000.toInt()), CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), CircleShape),
    )
}
