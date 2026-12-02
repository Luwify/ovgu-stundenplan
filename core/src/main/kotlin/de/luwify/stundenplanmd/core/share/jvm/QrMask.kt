package de.luwify.stundenplanmd.core.share.jvm

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.WriterException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import com.google.zxing.qrcode.encoder.QRCode
import de.luwify.stundenplanmd.core.share.QrImages

/**
 * The mask of a single shared QR code (level L), the same decision as web/src/qr.ts `readableQr`: the default mask if
 * ZXing reads it back from every [QrImages] image (HybridBinarizer, TRY_HARDER, no pure-image shortcut: as the app's
 * camera scanner), else the first other mask (0..7) that does; if none reads from all, the one that reads from the
 * most (the default first, then 0..7). JVM only (ZXing-Java, as in the app); the app and the web tools call it.
 */
object QrMask {
    /** The smallest code for [text] with [mask] (null: ZXing's choice), null if it doesn't fit (version 40). */
    fun encode(text: String, mask: Int? = null): QRCode? = try {
        if (mask == null) Encoder.encode(text, ErrorCorrectionLevel.L)
        else Encoder.encode(text, ErrorCorrectionLevel.L, mapOf(EncodeHintType.QR_MASK_PATTERN to mask))
    } catch (e: WriterException) {
        null
    }

    /** The code to show for [text] ([default] = its default-mask code, if already made); null if it doesn't fit. */
    fun readable(text: String, default: QRCode? = encode(text)): QRCode? {
        default ?: return null
        val candidates = listOf(default) + (0..7).filter { it != default.maskPattern }.map { encode(text, it)!! }
        candidates.firstOrNull { reads(it, text, stopAtFailure = true) == QrImages.COUNT }?.let { return it }
        // None reads from every image: the one that reads from the most (the first of them).
        return candidates.maxBy { reads(it, text) }
    }

    /** How many [QrImages] images of [code] read back as [text]; [stopAtFailure]: the count up to the first failure. */
    fun reads(code: QRCode, text: String, stopAtFailure: Boolean = false): Int {
        val (dark, size) = matrix(code)
        var count = 0
        for (i in 0 until QrImages.COUNT) {
            if (readsImage(QrImages.image(dark, size, i), text)) count++ else if (stopAtFailure) return count
        }
        return count
    }

    /** Per image whether it reads back (for tests and the tools). */
    fun readsEach(code: QRCode, text: String): List<Boolean> {
        val (dark, size) = matrix(code)
        return List(QrImages.COUNT) { readsImage(QrImages.image(dark, size, it), text) }
    }

    fun matrix(code: QRCode): Pair<BooleanArray, Int> {
        val m = code.matrix
        return BooleanArray(m.width * m.height) { m.get(it % m.width, it / m.width).toInt() == 1 } to m.width
    }

    fun readsImage(image: QrImages.Gray, text: String): Boolean {
        val argb = IntArray(image.pixels.size) { val v = image.pixels[it].toInt() and 0xff; (0xff shl 24) or (v shl 16) or (v shl 8) or v }
        val source = RGBLuminanceSource(image.side, image.side, argb)
        return try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.TRY_HARDER to true)).text == text
        } catch (_: ReaderException) {
            false
        }
    }
}
