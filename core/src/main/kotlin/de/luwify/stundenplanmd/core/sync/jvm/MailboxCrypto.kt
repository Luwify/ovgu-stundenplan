package de.luwify.stundenplanmd.core.sync.jvm

import de.luwify.stundenplanmd.core.sync.MailboxEnvelope
import de.luwify.stundenplanmd.core.sync.MailboxRef
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The mailbox cryptography on the JVM (Android: Conscrypt/BoringSSL behind javax.crypto): AES-256-GCM with a 96-bit
 * random nonce and a 128-bit tag, SHA-256, SecureRandom. JVM only (not in the JS build; the web app uses WebCrypto,
 * `jsMain` `WebMailboxCrypto`, and the compat tests check that both give the same bytes).
 */
object MailboxCrypto {
    // Lint's TrulyRandom (the PRNG of Android 4.3 and older; minSdk is 26) is ignored for this file in core/lint.xml.
    private val random = SecureRandom()
    private const val TAG_BITS = MailboxEnvelope.TAG_BYTES * 8

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** A new mailbox: write token, its id (SHA-256 of the token) and the content key, all from the CSPRNG. */
    fun newMailbox(): NewMailbox {
        val token = randomBytes(MailboxRef.TOKEN_BYTES)
        return NewMailbox(token, sha256(token), randomBytes(MailboxRef.KEY_BYTES))
    }

    class NewMailbox(val token: ByteArray, val id: ByteArray, val key: ByteArray)

    /** AES-256-GCM: ciphertext followed by the tag. A fresh cipher per call, so no nonce is ever reused by an instance. */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == MailboxRef.KEY_BYTES && nonce.size == MailboxEnvelope.NONCE_BYTES) { "key or nonce size" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /** The plaintext, or null when the tag doesn't verify (wrong key, other mailbox or seq, any byte changed). */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (key.size != MailboxRef.KEY_BYTES || nonce.size != MailboxEnvelope.NONCE_BYTES || sealed.size < MailboxEnvelope.TAG_BYTES) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(sealed)
        } catch (e: AEADBadTagException) {
            null
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    /** The blob for [payload] in mailbox [id] with [seq], under [key] with a random nonce ([nonce] only for tests). */
    fun sealBlob(id: ByteArray, key: ByteArray, seq: Long, payload: ByteArray, nonce: ByteArray = randomBytes(MailboxEnvelope.NONCE_BYTES)): ByteArray =
        MailboxEnvelope.assemble(seq, nonce, seal(key, nonce, MailboxEnvelope.aad(id, seq), MailboxEnvelope.pad(payload)))

    class Opened(val seq: Long, val payload: ByteArray)

    /** The payload and seq of a [blob] from mailbox [id], or null unless it parses, verifies and unpads. */
    fun openBlob(id: ByteArray, key: ByteArray, blob: ByteArray): Opened? {
        val parsed = MailboxEnvelope.parse(blob) ?: return null
        val plaintext = open(key, parsed.nonce, MailboxEnvelope.aad(id, parsed.seq), parsed.sealed) ?: return null
        return MailboxEnvelope.unpad(plaintext)?.let { Opened(parsed.seq, it) }
    }
}
