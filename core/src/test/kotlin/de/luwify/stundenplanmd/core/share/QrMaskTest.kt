package de.luwify.stundenplanmd.core.share

import de.luwify.stundenplanmd.core.share.jvm.QrMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrMaskTest {
    /**
     * A share shown as one code on a phone (2026-12-02, test copy with made-up data, format 6 of that day's branch: it
     * no longer parses, only its QR matrix matters; the mailbox in it is deleted). ZXing chose mask 4, the old check
     * read it at 3 px, but nothing read it at the 6 px the phone showed it at; the matrix equals the screenshot's.
     */
    private val device = javaClass.getResource("/qr/device-mask4-unreadable-at-6px.txt")!!.readText()

    @Test
    fun theCodeFromThePhoneGetsAMaskThatReadsAtEverySize() {
        val default = QrMask.encode(device)!!
        assertEquals(33, default.version.versionNumber)
        assertEquals(4, default.maskPattern)
        val each = QrMask.readsEach(default, device)
        assertTrue("read at 3 px, as the old check did", each[3 - QrImages.MIN_CELL])
        assertFalse("not at 6 px, as on the phone", each[6 - QrImages.MIN_CELL])
        val pick = QrMask.readable(device)!!
        assertNotEquals(4, pick.maskPattern)
        assertEquals(0, pick.maskPattern) // the first mask that reads from every image (pinned: the web must agree)
        assertEquals(List(QrImages.COUNT) { true }, QrMask.readsEach(pick, device))
    }

    @Test
    fun imagesCoverEveryModuleSizeAndACameraLikeOne() {
        var x = 0x2545F491L
        val dark = BooleanArray(21 * 21) { x = x * 6364136223846793005L + 1442695040888963407L; (x ushr 33) and 1L == 1L }
        for (cell in QrImages.MIN_CELL..QrImages.MAX_CELL) {
            val img = QrImages.image(dark, 21, cell - QrImages.MIN_CELL)
            assertEquals((21 + 8) * cell, img.side)
            assertEquals(setOf(0, 255), img.pixels.map { it.toInt() and 0xff }.toSet())
        }
        val camera = QrImages.image(dark, 21, QrImages.COUNT - 1)
        assertEquals((21 + 8) * 5 * 3 / 5, camera.side)
        val values = camera.pixels.map { it.toInt() and 0xff }
        assertTrue(values.min() >= 32 && values.max() <= 223)
        assertTrue("grey edges", values.toSet().size > 10)
    }
}
