package de.luwify.stundenplanmd.core.sync

import de.luwify.stundenplanmd.core.sync.jvm.MailboxCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailboxTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private val key = ByteArray(32) { (0x80 + it).toByte() }
    private val token = ByteArray(32) { it.toByte() }
    private val id = MailboxCrypto.sha256(token)
    private val payload = "SPMD payload".encodeToByteArray()

    /** Test cases 13, 14 and 16 of the GCM specification (McGrew/Viega), AES-256; the JS test checks the same. */
    @Test
    fun gcmTestVectors() {
        assertEquals("530f8afbc74536b9a963b4f1c4cb738b", hex(MailboxCrypto.seal(ByteArray(32), ByteArray(12), ByteArray(0), ByteArray(0))))
        assertEquals(
            "cea7403d4d606b6e074ec5d3baf39d18d0d1c8a799996bf0265b98b5d48ab919",
            hex(MailboxCrypto.seal(ByteArray(32), ByteArray(12), ByteArray(0), ByteArray(16))),
        )
        val sealed = MailboxCrypto.seal(
            hex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308"),
            hex("cafebabefacedbaddecaf888"),
            hex("feedfacedeadbeeffeedfacedeadbeefabaddad2"),
            hex("d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a721c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39"),
        )
        assertEquals(
            "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662" +
                "76fc6ece0f4e1768cddf8853bb2d551b",
            hex(sealed),
        )
    }

    @Test
    fun sha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(MailboxCrypto.sha256("abc".encodeToByteArray())))
    }

    @Test
    fun sealAndOpen() {
        val blob = MailboxCrypto.sealBlob(id, key, 1793700000123, payload)
        assertEquals(MailboxEnvelope.HEADER_BYTES + 12 + 1024 + 16, blob.size)
        assertArrayEquals("SPMB".encodeToByteArray() + byteArrayOf(1), blob.copyOfRange(0, 5))
        val opened = MailboxCrypto.openBlob(id, key, blob)
        assertNotNull(opened)
        assertEquals(1793700000123, opened!!.seq)
        assertArrayEquals(payload, opened.payload)
    }

    @Test
    fun everyByteIsCovered() {
        val blob = MailboxCrypto.sealBlob(id, key, 1793700000123, payload)
        for (i in blob.indices) {
            val t = blob.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertNull("byte $i", MailboxCrypto.openBlob(id, key, t))
        }
        assertNull(MailboxCrypto.openBlob(id.copyOf().also { it[31] = (it[31].toInt() xor 1).toByte() }, key, blob))
        assertNull(MailboxCrypto.openBlob(id, key.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }, blob))
        assertNull(MailboxCrypto.openBlob(id, key, blob.copyOf(blob.size - 1)))
        assertNull(MailboxCrypto.openBlob(id, key, blob + ByteArray(1024)))
    }

    @Test
    fun aBlobCantBeMovedToAnotherSeq() {
        // Changing the seq in the header (e.g. a server replaying an old blob as new) breaks the tag.
        val blob = MailboxCrypto.sealBlob(id, key, 1000, payload)
        val moved = MailboxEnvelope.header(2000) + blob.copyOfRange(MailboxEnvelope.HEADER_BYTES, blob.size)
        assertEquals(2000L, MailboxEnvelope.parse(moved)!!.seq)
        assertNull(MailboxCrypto.openBlob(id, key, moved))
    }

    @Test
    fun noncesAreFreshAndMailboxesRandom() {
        val a = MailboxCrypto.sealBlob(id, key, 1, payload)
        val b = MailboxCrypto.sealBlob(id, key, 1, payload)
        assertFalse(a.copyOfRange(13, 25).contentEquals(b.copyOfRange(13, 25)))
        val m = MailboxCrypto.newMailbox()
        assertArrayEquals(MailboxCrypto.sha256(m.token), m.id)
        assertEquals(32, m.key.size)
        assertFalse(m.token.contentEquals(MailboxCrypto.newMailbox().token))
        assertFalse(m.token.contentEquals(m.key))
    }

    @Test
    fun padding() {
        for (n in listOf(0, 1, 1019, 1020, 1021, 4000, MailboxEnvelope.MAX_PAYLOAD)) {
            val p = ByteArray(n) { (it * 7).toByte() }
            val padded = MailboxEnvelope.pad(p)
            assertEquals(0, padded.size % 1024)
            assertTrue(padded.size >= n + 4 && padded.size < n + 4 + 1024)
            assertArrayEquals(p, MailboxEnvelope.unpad(padded))
        }
        assertEquals(1024, MailboxEnvelope.pad(ByteArray(1020)).size)
        assertEquals(2048, MailboxEnvelope.pad(ByteArray(1021)).size)
        // A blob of the largest payload stays within the server's 64 KiB.
        assertTrue(MailboxCrypto.sealBlob(id, key, 1, ByteArray(MailboxEnvelope.MAX_PAYLOAD)).size <= MailboxEnvelope.MAX_BLOB)
        val padded = MailboxEnvelope.pad(payload)
        assertNull(MailboxEnvelope.unpad(padded.copyOf().also { it[1023] = 1 })) // padding not zero
        assertNull(MailboxEnvelope.unpad(padded.copyOf().also { it[2] = 9 })) // length beyond the block
        assertNull(MailboxEnvelope.unpad(padded.copyOf(1000)))
        assertNull(MailboxEnvelope.unpad(ByteArray(2048).also { it[3] = 4 })) // a short payload in two blocks
    }

    @Test
    fun parseRefusesWhatIsNoBlob() {
        val blob = MailboxCrypto.sealBlob(id, key, 1, payload)
        assertNotNull(MailboxEnvelope.parse(blob))
        assertNull(MailboxEnvelope.parse(blob.copyOf().also { it[0] = 'X'.code.toByte() }))
        assertNull(MailboxEnvelope.parse(blob.copyOf().also { it[4] = 2 }))
        assertNull(MailboxEnvelope.parse(MailboxEnvelope.header(1).copyOf().also { it[5] = 0x80.toByte() } + blob.copyOfRange(13, blob.size))) // seq < 0
        assertNull(MailboxEnvelope.parse(blob.copyOf(100)))
        assertNull(MailboxEnvelope.parse(blob + ByteArray(5)))
        assertNull(MailboxEnvelope.parse(ByteArray(MailboxEnvelope.MAX_BLOB + 1)))
    }

    @Test
    fun base64UrlIsCanonical() {
        val s = Base64Url.encode(id)
        assertEquals(43, s.length)
        assertArrayEquals(id, Base64Url.decode(s, 32))
        val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val alias = s.dropLast(1) + abc[abc.indexOf(s.last()) + 1]
        assertNull(Base64Url.decode(alias))
        assertNull(Base64Url.decode("$s="))
        assertNull(Base64Url.decode(s.replace(s[0], '+')))
        assertNull(Base64Url.decode(s, 31))
    }

    @Test
    fun theKeyIsNeverPrinted() {
        val ref = MailboxRef(1, id, key)
        assertFalse(ref.toString().contains(Base64Url.encode(key)))
        val own = AutoUpdate.enableSending(de.luwify.stundenplanmd.core.store.StoredData(), token, id, key).share.mailbox!!
        assertFalse(own.toString().contains(own.token))
        assertFalse(own.toString().contains(own.key))
    }
}
