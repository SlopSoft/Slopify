package slopsoft.slopify

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun shouldExpandPlayer(
    fraction: Float,
    velocityDpPerSecond: Float,
    wasExpanded: Boolean,
): Boolean =
    when {
        velocityDpPerSecond <= -900f -> true
        velocityDpPerSecond >= 900f -> false
        fraction == 0.5f -> !wasExpanded
        else -> fraction > 0.5f
    }

internal class PlayerSheet(
    private val scope: CoroutineScope,
) {
    var height = 0
    var expanded by mutableStateOf(false)
        private set
    var moving by mutableStateOf(false)
        private set
    var fraction by mutableFloatStateOf(0f)
        private set
    private var animation: Job? = null

    fun drag(deltaY: Float) {
        moving = true
        val start = if (expanded) 1f else 0f
        fraction = (start - deltaY / height).coerceIn(0f, 1f)
    }

    fun settle(open: Boolean) {
        animation?.cancel()
        expanded = open
        val target = if (open) 1f else 0f
        val duration = ((if (open) 320 else 260) * abs(target - fraction)).roundToInt()
        moving = true
        animation =
            scope.launch {
                animate(fraction, target, animationSpec = tween(duration)) { value, _ -> fraction = value }
                moving = false
            }
    }
}

internal fun Modifier.playerSwipe(
    sheet: PlayerSheet,
    scroll: ScrollState? = null,
): Modifier =
    pointerInput(sheet, scroll) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (sheet.moving || sheet.height == 0 || scroll?.canScrollBackward == true) return@awaitEachGesture
            var dragging = false
            val velocity = VelocityTracker()
            velocity.addPointerInputChange(down)
            var target = sheet.expanded
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    velocity.addPointerInputChange(change)
                    val delta = change.position - down.position
                    if (!dragging && delta.getDistance() > viewConfiguration.touchSlop) {
                        val distance = if (sheet.expanded) delta.y else -delta.y
                        if (distance <= abs(delta.x)) {
                            if (!sheet.expanded) change.consume()
                            break
                        }
                        dragging = true
                    }
                    if (dragging) {
                        change.consume()
                        sheet.drag(delta.y)
                    }
                    if (!change.pressed) {
                        if (dragging) {
                            val speed = velocity.calculateVelocity().y / density
                            target = shouldExpandPlayer(sheet.fraction, speed, sheet.expanded)
                        }
                        break
                    }
                }
            } finally {
                if (dragging) sheet.settle(target)
            }
        }
    }
