package slopsoft.slopify

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_dislike
import slopsoft.slopify.resources.ic_like

internal class Ratings(
    private val scope: CoroutineScope,
    private val api: SetupApi,
    private val endpoint: Url,
    private val token: String,
    private val onSessionExpired: () -> Unit,
) {
    private val lock = Mutex()
    private val values = mutableStateMapOf<Long, Boolean>()
    var revision by mutableStateOf(0)
        private set
    var error by mutableStateOf<String?>(null)

    operator fun get(id: Long) = values[id]

    suspend fun refresh() {
        lock.withLock {
            val current = api.ratings(endpoint, token)
            values.clear()
            values.putAll(current)
        }
    }

    fun runAction(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                onSessionExpired()
            } catch (_: Exception) {
                error = "Не удалось обновить оценки треков. Проверьте подключение к серверу."
            }
        }
    }

    fun toggle(
        id: Long,
        liked: Boolean,
    ) {
        runAction {
            lock.withLock {
                val next = liked.takeUnless { values[id] == it }
                api.rate(endpoint, token, id, next)
                if (next == null) values.remove(id) else values[id] = next
                revision++
            }
        }
    }
}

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
