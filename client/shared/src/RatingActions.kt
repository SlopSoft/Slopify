package slopsoft.slopify

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_dislike
import slopsoft.slopify.resources.ic_like

@Composable
internal fun RatingError(ratings: Ratings) {
    val message = ratings.error ?: return
    AlertDialog(
        onDismissRequest = { ratings.error = null },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = {
                ratings.error = null
                ratings.runAction { ratings.refresh() }
            }) { Text("Загрузить оценки") }
        },
        dismissButton = { TextButton(onClick = { ratings.error = null }) { Text("Закрыть") } },
    )
}

@Composable
internal fun RatingActions(
    ratings: Ratings,
    id: Long,
    close: (() -> Unit)? = null,
) {
    for (liked in listOf(true, false)) {
        val active = ratings[id] == liked
        val label =
            when {
                active && liked -> "Снять лайк"
                active -> "Снять дизлайк"
                liked -> "Нравится"
                else -> "Не нравится"
            }
        val click = {
            close?.invoke()
            ratings.toggle(id, liked)
        }
        val icon: @Composable () -> Unit = {
            Icon(
                painterResource(if (liked) Res.drawable.ic_like else Res.drawable.ic_dislike),
                if (close == null) label else null,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (close == null) {
            IconButton(onClick = click, content = icon)
        } else {
            DropdownMenuItem(text = { Text(label) }, leadingIcon = icon, onClick = click)
        }
    }
}
