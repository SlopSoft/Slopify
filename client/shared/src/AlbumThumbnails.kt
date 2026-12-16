package slopsoft.slopify

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val THUMBNAIL_SIZE = 160
private const val MAX_THUMBNAILS = 64

// Only the list uses these cropped images. The album and player keep the original artwork.
internal class AlbumThumbnails {
    private val images = linkedMapOf<Any, ImageBitmap>()
    private val decoder = Dispatchers.Default.limitedParallelism(2)

    operator fun get(id: Any): ImageBitmap? = images[id]

    fun retain(
        id: Any,
        image: ImageBitmap,
    ) {
        images.remove(id)
        images[id] = image
        if (images.size > MAX_THUMBNAILS) images.remove(images.keys.first())
    }

    suspend fun decode(bytes: ByteArray): ImageBitmap =
        withContext(decoder) {
            val source = decodeThumbnailSource(bytes, THUMBNAIL_SIZE)
            val side = minOf(source.width, source.height)
            val size = minOf(side, THUMBNAIL_SIZE)
            val result = ImageBitmap(size, size)
            Canvas(result).drawImageRect(
                image = source,
                srcOffset = IntOffset((source.width - side) / 2, (source.height - side) / 2),
                srcSize = IntSize(side, side),
                dstSize = IntSize(size, size),
                paint = Paint().apply { filterQuality = FilterQuality.Low },
            )
            result.prepareToDraw()
            result
        }
}

internal expect fun decodeThumbnailSource(
    bytes: ByteArray,
    size: Int,
): ImageBitmap
