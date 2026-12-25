package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class Ratings(
    private val scope: CoroutineScope,
    private val read: suspend () -> Map<Long, Boolean>,
    private val write: suspend (Long, Boolean?) -> Unit,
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
            val current = read()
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
                val next = nextRating(values[id], liked)
                write(id, next)
                if (next == null) values.remove(id) else values[id] = next
                revision++
            }
        }
    }
}
