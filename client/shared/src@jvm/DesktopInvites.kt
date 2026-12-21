package slopsoft.slopify

import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage

private val clipboard get() = Toolkit.getDefaultToolkit().systemClipboard

internal class QrImage(
    qr: InviteQr,
) : Transferable {
    private val image =
        BufferedImage(qr.width, qr.width, BufferedImage.TYPE_INT_RGB).apply {
            setRGB(0, 0, width, height, qr.pixels(), 0, width)
        }

    override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor

    override fun getTransferData(flavor: DataFlavor): Image {
        if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
        return image
    }
}

@Composable
internal actual fun InviteActions(
    invite: Invitation,
    qr: InviteQr?,
) {
    var status by remember { mutableStateOf("") }

    fun copy(content: Transferable) {
        status =
            try {
                clipboard.setContents(content, null)
                "Скопировано"
            } catch (_: Exception) {
                "Буфер обмена недоступен"
            }
    }
    Button(enabled = qr != null, onClick = { qr?.let { copy(QrImage(it)) } }) { Text("Копировать QR") }
    TextButton(onClick = { copy(StringSelection(invite.link)) }) { Text("Копировать ссылку") }
    if (status.isNotEmpty()) Text(status)
}

internal fun readImage(image: Image): String? {
    val width = image.getWidth(null)
    val height = image.getHeight(null)
    if (width !in 1..8192 || height !in 1..8192) return null
    val scale = minOf(1.0, 2048.0 / maxOf(width, height))
    val rgb = BufferedImage((width * scale).toInt(), (height * scale).toInt(), BufferedImage.TYPE_INT_RGB)
    val graphics = rgb.createGraphics()
    try {
        graphics.drawImage(image, 0, 0, rgb.width, rgb.height, null)
    } finally {
        graphics.dispose()
    }
    return decodeQr(rgb.width, rgb.height, rgb.getRGB(0, 0, rgb.width, rgb.height, null, 0, rgb.width))
}

class InvitationPasteHandler {
    internal var action: (() -> Boolean)? = null

    fun paste(): Boolean = action?.invoke() == true
}

val LocalInvitationPaste = staticCompositionLocalOf { InvitationPasteHandler() }

@Composable
internal actual fun InviteInput(
    enabled: Boolean,
    receive: (text: String, fromImage: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(receive)
    var reading by remember { mutableStateOf(false) }

    fun tryPaste(): Boolean {
        if (!enabled || reading) return false
        try {
            val content = clipboard.getContents(null) ?: return false
            if (content.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                val text = (content.getTransferData(DataFlavor.stringFlavor) as String).trim()
                if (text.startsWith("slopify://")) {
                    current(text, false)
                    return true
                }
            }
            if (!content.isDataFlavorSupported(DataFlavor.imageFlavor)) return false
            reading = true
            scope.launch {
                val result =
                    withContext(Dispatchers.IO) {
                        runCatching { readImage(content.getTransferData(DataFlavor.imageFlavor) as Image) }.getOrNull()
                    }
                reading = false
                current(result.orEmpty(), true)
            }
            return true
        } catch (_: Exception) {
            return false
        }
    }
    val handler = LocalInvitationPaste.current
    DisposableEffect(handler, enabled) {
        handler.action = ::tryPaste
        onDispose { handler.action = null }
    }
    OutlinedButton(enabled = enabled && !reading, onClick = { if (!tryPaste()) current("", false) }) {
        Text(if (reading) "Распознавание…" else "Вставить QR или ссылку")
    }
}

internal actual typealias InviteQr = JvmInviteQr

internal actual fun encodeInvite(link: String): InviteQr = encodeJvmInvite(link)
