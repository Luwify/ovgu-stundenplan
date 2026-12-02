package de.luwify.stundenplanmd.core.compat

import de.luwify.stundenplanmd.core.sync.MailboxEnvelope
import de.luwify.stundenplanmd.core.sync.WebMailboxCrypto
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The web's mailbox crypto (WebCrypto, [WebMailboxCrypto]) against the JVM's (javax.crypto, golden values from
 * CompatGolden.crypto): the same SHA-256, the same blob for the same key, nonce and payload, each opens the other's,
 * and nothing tampered opens. Plus the published AES-256-GCM test vectors.
 */
class MailboxCryptoTest {
    private val g = CompatGolden.crypto.toMap()
    private fun g(key: String) = g[key] ?: fail("no golden $key")
    private val payload get() = CompatProbe.unb64(g("payload"))
    private val id get() = CompatProbe.unb64(g("sha256:token"))
    private val key = CompatProbe.MAILBOX_KEY

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test
    fun sha256IsTheJvms(): Promise<*> =
        Promise.all(arrayOf(WebMailboxCrypto.sha256(CompatProbe.MAILBOX_TOKEN), WebMailboxCrypto.sha256(ByteArray(0)))).then { (t, e) ->
            assertEquals(g("sha256:token"), CompatProbe.b64(t))
            assertEquals(g("sha256:empty"), CompatProbe.b64(e))
            assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", e.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
        }

    @Test
    fun sealGivesTheJvmBlob(): Promise<*> =
        WebMailboxCrypto.sealBlob(id, key, CompatProbe.MAILBOX_SEQ, payload, CompatProbe.MAILBOX_NONCE).then { blob ->
            assertEquals(g("blob"), CompatProbe.b64(blob))
        }

    @Test
    fun opensTheJvmBlob(): Promise<*> =
        WebMailboxCrypto.openBlob(id, key, CompatProbe.unb64(g("blob"))).then { opened ->
            assertNotNull(opened)
            assertEquals(CompatProbe.MAILBOX_SEQ, opened.seq)
            assertContentEquals(payload, opened.payload)
        }

    @Test
    fun refusesWhatWasTamperedWith(): Promise<*> {
        val blob = CompatProbe.unb64(g("blob"))
        fun flipped(i: Int) = blob.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
        val otherId = id.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val otherKey = key.copyOf().also { it[31] = (it[31].toInt() xor 0x80).toByte() }
        // Header (seq), nonce, ciphertext, tag: each byte is covered.
        val positions = listOf(5, 12, MailboxEnvelope.HEADER_BYTES, MailboxEnvelope.HEADER_BYTES + 11, MailboxEnvelope.HEADER_BYTES + 12, blob.size / 2, blob.size - 17, blob.size - 1)
        val attempts = positions.map { WebMailboxCrypto.openBlob(id, key, flipped(it)) } +
            WebMailboxCrypto.openBlob(otherId, key, blob) +
            WebMailboxCrypto.openBlob(id, otherKey, blob) +
            WebMailboxCrypto.openBlob(id, key, blob.copyOf(blob.size - 1))
        return Promise.all(attempts.toTypedArray()).then { results -> results.forEachIndexed { i, r -> assertNull(r, "attempt $i opened") } }
    }

    @Test
    fun randomNoncesAndMailboxes(): Promise<*> = Promise.all(
        arrayOf(
            WebMailboxCrypto.sealBlob(id, key, 1, payload),
            WebMailboxCrypto.sealBlob(id, key, 1, payload),
        ),
    ).then { (a, b) ->
        assertFalse(a.contentEquals(b), "two seals with the same input must use different nonces")
        WebMailboxCrypto.newMailbox()
    }.then { m ->
        m.unsafeCast<WebMailboxCrypto.NewMailbox>().let { mb ->
            assertEquals(32, mb.token.size); assertEquals(32, mb.key.size)
            assertFalse(mb.token.contentEquals(mb.key))
            WebMailboxCrypto.sha256(mb.token).then { assertContentEquals(it, mb.id) }
        }
    }

    /** Test cases 13, 14 and 16 of the GCM specification (McGrew/Viega), AES-256. */
    @Test
    fun gcmTestVectors(): Promise<*> {
        val k16 = hex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
        val p16 = hex("d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a721c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39")
        val a16 = hex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        val iv16 = hex("cafebabefacedbaddecaf888")
        return Promise.all(
            arrayOf(
                WebMailboxCrypto.seal(ByteArray(32), ByteArray(12), ByteArray(0), ByteArray(0)),
                WebMailboxCrypto.seal(ByteArray(32), ByteArray(12), ByteArray(0), ByteArray(16)),
                WebMailboxCrypto.seal(k16, iv16, a16, p16),
            ),
        ).then { (t13, t14, t16) ->
            fun h(b: ByteArray) = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            assertEquals("530f8afbc74536b9a963b4f1c4cb738b", h(t13))
            assertEquals("cea7403d4d606b6e074ec5d3baf39d18" + "d0d1c8a799996bf0265b98b5d48ab919", h(t14))
            assertEquals(
                "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662" +
                    "76fc6ece0f4e1768cddf8853bb2d551b",
                h(t16),
            )
            assertTrue(true)
        }
    }
}
