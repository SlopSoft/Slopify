package slopsoft.slopify

import androidx.compose.ui.graphics.ImageBitmap
import org.jetbrains.compose.resources.decodeToImageBitmap

internal actual fun decodeThumbnailSource(
    bytes: ByteArray,
    size: Int,
): ImageBitmap = bytes.decodeToImageBitmap()
