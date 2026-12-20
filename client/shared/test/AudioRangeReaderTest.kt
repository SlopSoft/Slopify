package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class AudioRangeReaderTest {
    @Test
    fun jumpsFetchSmallRangesAndSequentialReadsReuseData() {
        val data = ByteArray(500_000) { it.toByte() }
        val requests = mutableListOf<Pair<Long, Int>>()
        val reader =
            AudioRangeReader(data.size.toLong()) { start, count ->
                requests.add(start to count)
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
        assertEquals(
            listOf(0L to 16384, 300_123L to 16384, 316_507L to 65536, 123L to 16384, 499_996L to 4),
            requests,
        )
    }
}
