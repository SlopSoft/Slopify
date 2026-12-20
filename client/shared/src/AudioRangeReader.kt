package slopsoft.slopify

internal class AudioRangeReader(
    private val length: Long,
    private val read: (Long, Int) -> ByteArray,
) {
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
            // Start at the requested byte after a jump. Amortize HTTP overhead on sequential reads.
            val limit = if (block.isNotEmpty() && position == end) 64 * 1024 else 16 * 1024
            block = read(position, minOf(length - position, limit.toLong()).toInt())
            blockStart = position
        }
        val index = (position - blockStart).toInt()
        val count = minOf(size, block.size - index)
        block.copyInto(buffer, offset, index, index + count)
        return count
    }
}
