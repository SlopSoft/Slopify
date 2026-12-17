package slopsoft.slopify

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

internal fun Modifier.soundWaves(color: Color) =
    drawWithCache {
        val w = size.width
        val h = size.height
        val lines =
            List(20) { index ->
                val t = index / 19f
                Path().apply {
                    moveTo(w * 0.26f, h * 0.58f)
                    cubicTo(w * 0.48f, h * (0.6f - t * 0.46f), w * 0.54f, h * (1.38f - t), w * 0.72f, h * 0.5f)
                    cubicTo(w * 0.84f, h * (t - 0.08f), w * 0.89f, h * (t - 0.24f), w, h * (0.62f - t * 0.44f))
                }
            }
        val ink = Brush.horizontalGradient(listOf(Color.Transparent, color.copy(alpha = 0.08f), color.copy(alpha = 0.85f)))
        val stroke = Stroke(width = 1.dp.toPx())
        onDrawBehind { lines.forEach { drawPath(it, ink, style = stroke) } }
    }

@Composable
internal fun Modifier.musicPanel(): Modifier {
    val colors = MaterialTheme.colorScheme
    val gradient =
        Brush
            .linearGradient(
                listOf(
                    colors.primary.copy(alpha = 0.20f).compositeOver(colors.surface),
                    colors.onSurface.copy(alpha = 0.06f).compositeOver(colors.surface),
                ),
            )
    return background(gradient, RoundedCornerShape(20.dp))
}

@Composable
internal fun MusicBadge(icon: DrawableResource) {
    val colors = MaterialTheme.colorScheme
    Icon(
        painterResource(icon),
        contentDescription = null,
        tint = colors.primary,
        modifier = Modifier.size(40.dp).background(colors.primary.copy(alpha = 0.13f), CircleShape).padding(10.dp),
    )
}

@Composable
internal fun EmptyMusic(
    icon: DrawableResource,
    title: String,
    hint: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(88.dp)
                .background(
                    Brush.linearGradient(listOf(colors.surfaceContainerHighest, colors.surfaceContainerLow, colors.surfaceContainerHigh)),
                    CircleShape,
                ).drawWithCache {
                    val groove = Stroke(1.dp.toPx())
                    onDrawBehind {
                        repeat(5) {
                            drawCircle(colors.onSurface.copy(alpha = 0.09f), (25 + it * 4).dp.toPx(), style = groove)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) { MusicBadge(icon) }
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        if (hint != null) {
            Text(hint, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
    }
}
