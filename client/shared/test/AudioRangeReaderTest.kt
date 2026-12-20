package slopsoft.slopify

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AudioRangeReaderTest {
    @Test
    fun jumpsFetchSmallRangesAndSequentialReadsReuseData() {
        val data = ByteArray(500_000) { it.toByte() }
        val requests = mutableListOf<Pair<Long, Int>>()
        val expected = listOf(0L, 300_123L, 316_507L, 123L, 499_996L)
        val reader =
            AudioRangeReader(data.size.toLong()) { start, count ->
                if (start in expected) requests.add(start to count)
                data.copyOfRange(start.toInt(), start.toInt() + count)
            }
        val buffer = ByteArray(10)

        fun checkRead(
            position: Long,
            expected: Int = 8,
        ) {
            assertEquals(expected, reader.readAt(position, buffer, 1, 8))
            val start = position.toInt()
            assertContentEquals(data.copyOfRange(start, start + expected), buffer.copyOfRange(1, 1 + expected))
        }
        checkRead(0)
        checkRead(300_123)
        checkRead(300_125)
        checkRead(300_123 + 16384 - 3L, 3)
        checkRead(300_123 + 16384L)
        checkRead(123)
        checkRead(499_996, 4)
        assertEquals(-1, reader.readAt(500_000, buffer, 0, 8))
        assertEquals(0, reader.readAt(500_000, buffer, 0, 0))
        reader.close()
        assertEquals(
            listOf(0L to 16384, 300_123L to 16384, 316_507L to 65536, 123L to 16384, 499_996L to 4),
            requests,
        )
    }

    @Test
    fun prefetchStartsBeforeTheBoundaryAndStopsOnSeekAndClose() =
        runBlocking {
            val started = List(2) { CompletableDeferred<Unit>() }
            val cancelled = List(2) { CompletableDeferred<Unit>() }
            val reader =
                AudioRangeReader(500_000) { start, count ->
                    if (start == 0L || start == 100_000L) return@AudioRangeReader ByteArray(count)
                    val index = if (start == 16384L) 0 else 1
                    started[index].complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled[index].complete(Unit)
                    }
                }
            try {
                withTimeout(5000) {
                    val buffer = ByteArray(1)
                    reader.readAt(0, buffer, 0, 1)
                    started[0].await()
                    reader.readAt(100_000, buffer, 0, 1)
                    cancelled[0].await()
                    started[1].await()
                }
            } finally {
                reader.close()
            }
            withTimeout(5000) { cancelled[1].await() }
        }
}
