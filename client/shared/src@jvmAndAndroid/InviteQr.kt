package slopsoft.slopify

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter

internal class JvmInviteQr(
    val side: Int,
    val dark: BooleanArray,
)

internal fun encodeJvmInvite(link: String): JvmInviteQr {
    val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0)
    val side = matrix.width
    return JvmInviteQr(side, BooleanArray(side * side) { matrix[it % side, it / side] })
}

internal val JvmInviteQr.width get() = side * 12

internal fun JvmInviteQr.pixels() =
    IntArray(width * width) {
        if (dark[it / width / 12 * side + it % width / 12]) 0xff000000.toInt() else -1
    }

internal fun decodeQr(
    width: Int,
    height: Int,
    pixels: IntArray,
) = decodeQr(RGBLuminanceSource(width, height, pixels))

internal fun decodeQr(source: LuminanceSource): String? =
    try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
