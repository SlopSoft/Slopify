package slopsoft.slopify

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

internal class AudioRangeReader(
    private val length: Long,
    private val read: suspend (Long, Int) -> ByteArray,
) {
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var next: Deferred<ByteArray>? = null
    private var blockStart = 0L
    private var block = ByteArray(0)

    fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        size: Int,
    ): Int {
        if (size == 0) return 0
        if (position >= length) return -1
        val end = blockStart + block.size
        if (position !in blockStart until end) {
            val pending = next
            block =
                if (position == end && pending != null) {
                    runBlocking { pending.await() }
                } else {
                    pending?.cancel()
                    runBlocking(requests.coroutineContext) { read(position, minOf(length - position, 16 * 1024L).toInt()) }
                }
            blockStart = position
            // Keep at most one range ahead while the decoder consumes the current block.
            val start = position + block.size
            next =
                if (start < length) {
                    requests.async { read(start, minOf(length - start, 64 * 1024L).toInt()) }
                } else {
                    null
                }
        }
        val index = (position - blockStart).toInt()
        val count = minOf(size, block.size - index)
        block.copyInto(buffer, offset, index, index + count)
        return count
    }

    fun close() {
        requests.cancel()
    }
}
