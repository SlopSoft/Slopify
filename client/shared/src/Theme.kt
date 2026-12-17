package slopsoft.slopify

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.input.ImeAction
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
    var background by rememberSaveable { mutableStateOf(colors.background.hexColor()) }
    var accent by rememberSaveable { mutableStateOf(colors.accent.hexColor()) }
    val backgroundValue = background.parseColor()
    val accentValue = accent.parseColor()
    val updated = if (backgroundValue != null && accentValue != null) ThemeColors(backgroundValue, accentValue) else null

    val canSave = !saving && updated != null && updated != colors

    fun save() {
        if (canSave) onSave(updated)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = background,
            onValueChange = { background = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Цвет фона") },
            placeholder = { Text(defaults.background.hexColor()) },
            shape = RoundedCornerShape(14.dp),
            leadingIcon = { ColorSample(backgroundValue) },
            isError = backgroundValue == null,
            keyboardOptions = KeyboardOptions(imeAction = if (canSave) ImeAction.Done else ImeAction.Next),
            keyboardActions = KeyboardActions(onDone = { save() }),
            singleLine = true,
            enabled = !saving,
        )
        OutlinedTextField(
            value = accent,
            onValueChange = { accent = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Акцентный цвет") },
            placeholder = { Text(defaults.accent.hexColor()) },
            shape = RoundedCornerShape(14.dp),
            leadingIcon = { ColorSample(accentValue) },
            isError = accentValue == null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
            singleLine = true,
            enabled = !saving,
        )
        if (updated == null) {
            Text("Введите цвет в формате #RRGGBB.", color = MaterialTheme.colorScheme.error)
        }
        if (saveError) {
            Text("Не удалось сохранить цвета.", color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = ::save, enabled = canSave) { Text(if (saving) "Сохранение…" else "Сохранить") }
            TextButton(enabled = !saving, onClick = {
                background = defaults.background.hexColor()
                accent = defaults.accent.hexColor()
            }) { Text("По умолчанию") }
        }
    }
}

private fun Int.hexColor(): String = "#" + toString(16).padStart(6, '0').uppercase()

private fun String.parseColor(): Int? =
    trim()
        .removePrefix("#")
        .takeIf { it.length == 6 }
        ?.toIntOrNull(16)
        ?.takeIf { it in 0..0xFFFFFF }

@Composable
private fun ColorSample(value: Int?) {
    if (value == null) return
    Box(
        Modifier
            .size(24.dp)
            .background(Color(value or 0xFF000000.toInt()), CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), CircleShape),
    )
}
