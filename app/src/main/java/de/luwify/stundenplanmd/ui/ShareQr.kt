package de.luwify.stundenplanmd.ui

import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import com.google.zxing.qrcode.encoder.QRCode
import de.luwify.stundenplanmd.core.share.QrImages
import de.luwify.stundenplanmd.core.share.jvm.QrMask
import kotlin.math.floor

/** How the share screen shows a plan: one code, or the animated frames ([de.luwify.stundenplanmd.core.share.ShareFrames]). */
enum class QrMode(val key: String) {
    SINGLE("single"),
    ANIMATED("animated");

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key }
    }
}

/**
 * Building the codes of the share screen (level L, alphanumeric: the text is `SPMD:` + Base45). One code is shown up
 * to [MAX_SINGLE_VERSION] (denser ones are hard to scan from a phone screen), larger plans are animated unless the
 * user chose otherwise.
 */
object ShareQr {
    const val MAX_SINGLE_VERSION = 20
    /** Frames per second of the animation: about two camera analyses per frame, so few are missed. */
    const val FPS = 6

    /** Module size and origin (px) of a [width]-module code with a 4-module quiet zone in a square of [side] px. */
    data class Layout(val cell: Float, val origin: Float)

    /**
     * Whole pixels for both, so no module edge falls inside a pixel: an edge at x.5 is drawn antialiased from both
     * sides and leaves a light seam between dark modules, which ZXing's binarizer (and jsQR) can't read past. The
     * origin needs it too: half the leftover space is a half pixel whenever the leftover is odd.
     */
    fun layout(side: Float, width: Int): Layout {
        val cell = floor(side / (width + 8))
        return Layout(cell, floor((side - cell * width) / 2))
    }

    /** The smallest code for [text], null if it doesn't fit (version 40). */
    fun code(text: String): QRCode? = try {
        Encoder.encode(text, ErrorCorrectionLevel.L)
    } catch (e: WriterException) {
        null
    }

    /** The default: one code when it fits up to [MAX_SINGLE_VERSION], else animated. */
    fun autoMode(single: QRCode?): QrMode =
        if (single != null && single.version.versionNumber <= MAX_SINGLE_VERSION) QrMode.SINGLE else QrMode.ANIMATED

    /** What is shown: the user's choice, but never one code that doesn't fit at all. */
    fun mode(chosen: QrMode?, single: QRCode?): QrMode = when {
        single == null -> QrMode.ANIMATED
        else -> chosen ?: autoMode(single)
    }

    /**
     * [code] with a mask ZXing reads back at every module size from 2 to 8 px and from a camera-like image
     * ([de.luwify.stundenplanmd.core.share.jvm.QrMask], the web decides the same): some masks trip the finder/alignment
     * detection at some scales even on perfect images (one read at 3 px but not at the 6 px a phone showed it at).
     */
    fun readable(text: String, code: QRCode): QRCode = QrMask.readable(text, code) ?: code

    /** [code] reads back as [text] from every [de.luwify.stundenplanmd.core.share.QrImages] image. */
    fun readsBack(code: QRCode, text: String): Boolean = QrMask.reads(code, text, stopAtFailure = true) == QrImages.COUNT
}
