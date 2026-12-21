package slopsoft.slopify

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal val wheelColors = (0..6).map { Color.hsv(it * 60f, 1f, 1f) }

internal data class WheelColor(
    val hue: Float,
    val saturation: Float,
    val brightness: Float,
) {
    fun rgb(): Int = Color.hsv(hue, saturation, brightness).toArgb() and 0xFFFFFF

    fun position(): Offset {
        val angle = hue * PI / 180
        return Offset(cos(angle).toFloat(), sin(angle).toFloat()) * saturation
    }
}

internal fun wheelColor(rgb: Int): WheelColor {
    val r = rgb shr 16 and 255
    val g = rgb shr 8 and 255
    val b = rgb and 255
    val high = maxOf(r, g, b)
    val range = (high - minOf(r, g, b)).toFloat()
    if (range == 0f) return WheelColor(0f, 0f, high / 255f)
    val sector =
        when (high) {
            r -> (g - b) / range
            g -> (b - r) / range + 2f
            else -> (r - g) / range + 4f
        }
    return WheelColor((sector * 60f + 360f) % 360f, range / high, high / 255f)
}

internal fun wheelHue(point: Offset): Float = (atan2(point.y, point.x) * (180 / PI).toFloat() + 360f) % 360f

@Composable
internal fun ColorWheelDialog(
    label: String,
    rgb: Int,
    onDismiss: () -> Unit,
    onChoose: (Int) -> Unit,
) {
    val initial = remember(rgb) { wheelColor(rgb) }
    var hue by rememberSaveable { mutableFloatStateOf(initial.hue) }
    var saturation by rememberSaveable { mutableFloatStateOf(initial.saturation) }
    var brightness by rememberSaveable { mutableFloatStateOf(initial.brightness) }
    val slider = remember { SliderState(value = brightness, trackRange = 0f..1f) }
    var hex by rememberSaveable { mutableStateOf(rgb.hexColor()) }
    val chosen = hex.parseColor()

    fun updateWheel(color: WheelColor) {
        hue = color.hue
        saturation = color.saturation
        brightness = color.brightness
        slider.value = brightness
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ColorSample(WheelColor(hue, saturation, brightness).rgb())
                OutlinedTextField(
                    value = hex,
                    onValueChange = { input ->
                        hex = input
                        input.parseColor()?.let { updateWheel(wheelColor(it)) }
                    },
                    label = { Text("HEX") },
                    placeholder = { Text("#RRGGBB") },
                    isError = chosen == null,
                    singleLine = true,
                )
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(label)
                if (chosen == null) Text("Введите шесть цифр HEX, например #FF963F.")
                ColorWheel(hue, saturation) { point ->
                    val color =
                        WheelColor(
                            wheelHue(point),
                            point.getDistance().coerceAtMost(1f),
                            if (brightness == 0f) 1f else brightness,
                        )
                    updateWheel(color)
                    hex = color.rgb().hexColor()
                }
                Text("Яркость ${(brightness * 100).roundToInt()}%")
                Slider(
                    state = slider,
                    onValueChange = {
                        val color = WheelColor(hue, saturation, it)
                        updateWheel(color)
                        hex = color.rgb().hexColor()
                    },
                    onValueChangeFinished = {},
                    modifier = Modifier.semantics { contentDescription = "Яркость" },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = chosen != null, onClick = { chosen?.let(onChoose) }) { Text("Выбрать") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

@Composable
private fun ColorWheel(
    hue: Float,
    saturation: Float,
    onPick: (Offset) -> Unit,
) {
    val gradient = remember { Brush.sweepGradient(wheelColors) }
    Canvas(
        Modifier
            .fillMaxWidth()
            .padding(12.dp)
            .aspectRatio(1f)
            .semantics { contentDescription = "Оттенок и насыщенность" }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val radius = size.width / 2f
                    val center = Offset(radius, radius)
                    if ((down.position - center).getDistance() > radius) return@awaitEachGesture
                    down.consume()
                    onPick((down.position - center) / radius)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        change.consume()
                        onPick((change.position - center) / radius)
                    }
                }
            },
    ) {
        val radius = size.minDimension / 2
        drawCircle(gradient)
        drawCircle(Brush.radialGradient(listOf(Color.White, Color.White.copy(alpha = 0f)), radius = radius))
        val marker = center + WheelColor(hue, saturation, 1f).position() * radius
        drawCircle(Color.Black, 9.dp.toPx(), marker, style = Stroke(4.dp.toPx()))
        drawCircle(Color.White, 9.dp.toPx(), marker, style = Stroke(2.dp.toPx()))
    }
}
