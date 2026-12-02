package de.luwify.stundenplanmd.core.sync

import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import kotlin.js.Promise

/**
 * The mailbox cryptography in the browser (and Node, for the tests): WebCrypto's AES-GCM (256-bit key, 96-bit nonce,
 * 128-bit tag), SHA-256 and getRandomValues. The same construction as the JVM's `sync.jvm.MailboxCrypto`; the compat
 * tests check that both give the same bytes. WebCrypto is asynchronous, so everything here returns a Promise.
 */
object WebMailboxCrypto {
    private val crypto: dynamic get() = js("globalThis.crypto")

    private fun ByteArray.view(): Int8Array = unsafeCast<Int8Array>()
    private fun ArrayBuffer.bytes(): ByteArray = Int8Array(this).unsafeCast<ByteArray>()

    /** [n] bytes from the CSPRNG (crypto.getRandomValues). */
    fun randomBytes(n: Int): ByteArray {
        val out = Int8Array(n)
        crypto.getRandomValues(out)
        return out.unsafeCast<ByteArray>()
    }

    fun sha256(bytes: ByteArray): Promise<ByteArray> =
        (crypto.subtle.digest("SHA-256", bytes.view()) as Promise<ArrayBuffer>).then { it.bytes() }

    class NewMailbox(val token: ByteArray, val id: ByteArray, val key: ByteArray)

    /** A new mailbox: write token, its id (SHA-256 of the token) and the content key. */
    fun newMailbox(): Promise<NewMailbox> {
        val token = randomBytes(MailboxRef.TOKEN_BYTES)
        val key = randomBytes(MailboxRef.KEY_BYTES)
        return sha256(token).then { id -> NewMailbox(token, id, key) }
    }

    /** A non-extractable AES-GCM CryptoKey for [usage]. */
    private fun aesKey(key: ByteArray, usage: String): Promise<Any> {
        require(key.size == MailboxRef.KEY_BYTES) { "key size" }
        val algorithm: dynamic = js("({})")
        algorithm.name = "AES-GCM"
        return crypto.subtle.importKey("raw", key.view(), algorithm, false, arrayOf(usage)).unsafeCast<Promise<Any>>()
    }

    private fun encrypt(k: Any, nonce: ByteArray, aad: ByteArray, data: ByteArray): Promise<ArrayBuffer> =
        crypto.subtle.encrypt(params(nonce, aad), k, data.view()).unsafeCast<Promise<ArrayBuffer>>()

    private fun decrypt(k: Any, nonce: ByteArray, aad: ByteArray, data: ByteArray): Promise<ArrayBuffer> =
        crypto.subtle.decrypt(params(nonce, aad), k, data.view()).unsafeCast<Promise<ArrayBuffer>>()

    private fun params(nonce: ByteArray, aad: ByteArray): dynamic {
        val p: dynamic = js("({})")
        p.name = "AES-GCM"
        p.iv = nonce.view()
        p.additionalData = aad.view()
        p.tagLength = MailboxEnvelope.TAG_BYTES * 8
        return p
    }

    /** AES-256-GCM: ciphertext followed by the tag (WebCrypto's layout, the same as javax.crypto's). */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): Promise<ByteArray> {
        require(nonce.size == MailboxEnvelope.NONCE_BYTES) { "nonce size" }
        return aesKey(key, "encrypt").then<Promise<ArrayBuffer>> { k -> encrypt(k, nonce, aad, plaintext) }
            .unsafeCast<Promise<ArrayBuffer>>().then { it.bytes() }
    }

    /** The plaintext, or null when the tag doesn't verify (WebCrypto's OperationError) or the sizes are wrong. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): Promise<ByteArray?> {
        if (key.size != MailboxRef.KEY_BYTES || nonce.size != MailboxEnvelope.NONCE_BYTES || sealed.size < MailboxEnvelope.TAG_BYTES) {
            return Promise.resolve(null)
        }
        return aesKey(key, "decrypt").then<Promise<ArrayBuffer>> { k -> decrypt(k, nonce, aad, sealed) }
            .unsafeCast<Promise<ArrayBuffer>>().then<ByteArray?> { it.bytes() }.catch { null }
    }

    /** The blob for [payload] in mailbox [id] with [seq], under [key] with a random nonce ([nonce] only for tests). */
    fun sealBlob(id: ByteArray, key: ByteArray, seq: Long, payload: ByteArray, nonce: ByteArray = randomBytes(MailboxEnvelope.NONCE_BYTES)): Promise<ByteArray> =
        seal(key, nonce, MailboxEnvelope.aad(id, seq), MailboxEnvelope.pad(payload)).then { MailboxEnvelope.assemble(seq, nonce, it) }

    class Opened(val seq: Long, val payload: ByteArray)

    /** The payload and seq of a [blob] from mailbox [id], or null unless it parses, verifies and unpads. */
    fun openBlob(id: ByteArray, key: ByteArray, blob: ByteArray): Promise<Opened?> {
        val parsed = MailboxEnvelope.parse(blob) ?: return Promise.resolve(null)
        return open(key, parsed.nonce, MailboxEnvelope.aad(id, parsed.seq), parsed.sealed).then { plain ->
            plain?.let { MailboxEnvelope.unpad(it) }?.let { Opened(parsed.seq, it) }
        }
    }
}
