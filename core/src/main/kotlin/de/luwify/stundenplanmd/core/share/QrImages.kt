package de.luwify.stundenplanmd.core.share

/**
 * The images a single QR code must read from before it is shown ([QrMask][de.luwify.stundenplanmd.core.share.jvm.QrMask]
 * on the JVM, `readableQr` in web/src/qr.ts): the code at every whole module size from [MIN_CELL] to [MAX_CELL] px,
 * and a camera-like copy (rendered at 5 px, blurred, downscaled to 60 % with area averaging, lower contrast), so a mask
 * that only reads at one scale is never chosen (seen on a phone: read at 3 px, not at the 6 px it was shown at).
 * Integer arithmetic only, so the JVM and the JS build give the same bytes and both pick the same mask.
 */
object QrImages {
    const val MIN_CELL = 2
    const val MAX_CELL = 8
    const val QUIET = 4

    /** How many images [image] makes: one per module size, then the camera-like one. */
    const val COUNT = MAX_CELL - MIN_CELL + 2

    /** A grey image, row by row, 0 = black, 255 = white (bytes read unsigned). */
    class Gray(val side: Int, val pixels: ByteArray) {
        operator fun get(x: Int, y: Int): Int = pixels[y * side + x].toInt() and 0xff
    }

    /** Image [index] (0 until [COUNT]) of the [size]-module code whose dark modules are [dark] (row by row). */
    fun image(dark: BooleanArray, size: Int, index: Int): Gray {
        require(dark.size == size * size) { "matrix" }
        require(index in 0 until COUNT) { "index" }
        return if (index < COUNT - 1) render(dark, size, MIN_CELL + index) else camera(dark, size)
    }

    /** [cell] px per module, the quiet zone around it. */
    fun render(dark: BooleanArray, size: Int, cell: Int): Gray {
        val side = (size + 2 * QUIET) * cell
        val px = ByteArray(side * side) { WHITE }
        for (r in 0 until size) for (c in 0 until size) if (dark[r * size + c]) {
            for (dy in 0 until cell) {
                val row = ((r + QUIET) * cell + dy) * side + (c + QUIET) * cell
                for (dx in 0 until cell) px[row + dx] = BLACK
            }
        }
        return Gray(side, px)
    }

    /**
     * As a phone camera sees a screen: 5 px per module, a 3×3 box blur, scaled to 3/5 (area average: each output pixel
     * is 5×5 samples of the image at three times its resolution, so module edges fall inside pixels), contrast 32–223.
     */
    fun camera(dark: BooleanArray, size: Int): Gray {
        val src = render(dark, size, 5)
        val n = src.side
        val blurred = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            var sum = 0
            for (dy in -1..1) for (dx in -1..1) {
                val sx = (x + dx).coerceIn(0, n - 1)
                val sy = (y + dy).coerceIn(0, n - 1)
                sum += src[sx, sy]
            }
            blurred[y * n + x] = (sum + 4) / 9
        }
        val side = n * 3 / 5
        val px = ByteArray(side * side)
        for (oy in 0 until side) for (ox in 0 until side) {
            var sum = 0
            for (sy in 0 until 5) for (sx in 0 until 5) sum += blurred[(5 * oy + sy) / 3 * n + (5 * ox + sx) / 3]
            val v = (sum + 12) / 25
            px[oy * side + ox] = (32 + v * 191 / 255).toByte()
        }
        return Gray(side, px)
    }

    private const val WHITE = 255.toByte()
    private const val BLACK = 0.toByte()
}
