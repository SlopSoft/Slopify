package slopsoft.slopify

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.clearSkikoComposeImplementation
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class AlbumThumbnailsTest {
    @Test
    @OptIn(InternalComposeUiApi::class)
    fun keepsSmallCroppedImagesAndEvictsLeastRecentlyDisplayedAlbum() {
        val bytes = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(1200, 800, BufferedImage.TYPE_INT_RGB), "jpg", bytes)
        val thumbnails = AlbumThumbnails()
        registerSkikoComposeImplementation()
        val image =
            try {
                runBlocking { thumbnails.decode(bytes.toByteArray()) }
            } finally {
                clearSkikoComposeImplementation()
            }
        assertEquals(160, image.width)
        assertEquals(160, image.height)
        for (id in 1L..64L) thumbnails.retain(id, image)
        thumbnails.retain(1L, image)
        thumbnails.retain(65L, image)
        assertSame(image, thumbnails[1L])
        assertNull(thumbnails[2L])
        assertSame(image, thumbnails[65L])
    }
}
