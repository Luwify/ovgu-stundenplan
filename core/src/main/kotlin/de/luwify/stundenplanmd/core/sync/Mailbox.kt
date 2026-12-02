package de.luwify.stundenplanmd.core.sync

import kotlin.io.encoding.Base64

// Automatic plan updates: an end-to-end encrypted mailbox per sender on a small server (worker/). The formats here are
// shared by the Android app and the web app; the AES-256-GCM call itself is the platform's (javax.crypto on the JVM,
// WebCrypto in the browser), so this file holds no cryptography of its own: framing, padding and checks only.

/**
 * A mailbox as a share carries it: [server] (1 = the server the app is built with; unknown ones are imported but never
 * contacted, so a share can't send an app to another host), [id] = SHA-256 of the owner's write token (what the server
 * stores the blob under), [key] = the AES-256 key of the blobs, [seq] = the sender's last upload when the share was made
 * (the plan in the share is at least that new, so the receiver never applies an older blob; 0 in the refs the app
 * builds for its own crypto calls). The write token is not in shares: only the owner's devices (and backups) hold it,
 * and the server sees it as the Bearer of the owner's writes (it stores only its hash, the id).
 */
class MailboxRef(val server: Int, id: ByteArray, key: ByteArray, val seq: Long = 0) {
    val id: ByteArray = id.copyOf()
    val key: ByteArray = key.copyOf()

    init {
        require(server in 0..255) { "mailbox server" }
        require(id.size == ID_BYTES && key.size == KEY_BYTES) { "mailbox size" }
        require(seq >= 0) { "mailbox seq" }
    }

    /** The mailbox id as the server's URL path has it. */
    val idText: String get() = Base64Url.encode(id)

    override fun equals(other: Any?): Boolean =
        other is MailboxRef && other.server == server && other.id.contentEquals(id) && other.key.contentEquals(key) && other.seq == seq

    override fun hashCode(): Int = 31 * (31 * (31 * server + id.contentHashCode()) + key.contentHashCode()) + seq.hashCode()

    /** The same mailbox (server, id, key), whatever [seq]. */
    fun sameMailbox(other: MailboxRef): Boolean = other.server == server && other.id.contentEquals(id) && other.key.contentEquals(key)

    /** Never prints the key. */
    override fun toString(): String = "MailboxRef(server=$server, id=$idText, seq=$seq)"

    companion object {
        /** The server the app is built with (worker/, its URL is a build setting). */
        const val SERVER = 1
        const val ID_BYTES = 32
        const val KEY_BYTES = 32
        const val TOKEN_BYTES = 32
    }
}

/** base64url without padding (RFC 4648 §5), canonical only: anything that doesn't re-encode to itself is rejected. */
object Base64Url {
    private val codec = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun encode(bytes: ByteArray): String = codec.encode(bytes)

    fun decode(text: String): ByteArray? {
        val bytes = try {
            codec.decode(text)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { encode(it) == text }
    }

    /** [text] decoded to exactly [size] bytes, else null. */
    fun decode(text: String, size: Int): ByteArray? = decode(text)?.takeIf { it.size == size }
}

/**
 * A mailbox blob, as the server stores it:
 * ```
 * "SPMB" | version 1 | seq (u64, big-endian) | nonce (12 bytes) | AES-256-GCM(key, nonce, aad, plaintext) = ciphertext ‖ tag (16)
 * aad       = "SPMB" | version | seq | mailbox id (32 bytes)
 * plaintext = payload length (u32, big-endian) | payload | zeros up to a multiple of 1 KiB
 * ```
 * [seq] is the upload time in milliseconds, strictly increasing per mailbox; the tag covers it (through the aad), so the
 * server can't change it, and receivers apply only a higher one (no rollback to an older blob). The mailbox id in the
 * aad binds a blob to its mailbox. The padding hides small changes of the plan's size. The payload is a share payload
 * ([de.luwify.stundenplanmd.core.share.ShareCodec.qrPayload]: format 4, or 6 when it carries notes) without a mailbox.
 */
object MailboxEnvelope {
    val MAGIC = byteArrayOf(0x53, 0x50, 0x4d, 0x42) // "SPMB"
    const val VERSION = 1
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    const val PAD = 1024

    /** The server's limit (worker/). */
    const val MAX_BLOB = 64 * 1024
    const val HEADER_BYTES = 4 + 1 + 8
    private const val MIN_BLOB = HEADER_BYTES + NONCE_BYTES + PAD + TAG_BYTES

    /** Largest payload that still fits [MAX_BLOB]. */
    const val MAX_PAYLOAD = (MAX_BLOB - HEADER_BYTES - NONCE_BYTES - TAG_BYTES) / PAD * PAD - 4

    fun header(seq: Long): ByteArray {
        require(seq > 0) { "seq" }
        val out = ByteArray(HEADER_BYTES)
        MAGIC.copyInto(out)
        out[4] = VERSION.toByte()
        for (i in 0 until 8) out[5 + i] = (seq ushr (56 - 8 * i)).toByte()
        return out
    }

    /** The additional authenticated data of a blob in mailbox [id] with [seq]. */
    fun aad(id: ByteArray, seq: Long): ByteArray {
        require(id.size == MailboxRef.ID_BYTES) { "mailbox id" }
        return header(seq) + id
    }

    /** [payload] with its length in front, zero-padded to a multiple of [PAD]. */
    fun pad(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "payload too large" }
        val size = (4 + payload.size + PAD - 1) / PAD * PAD
        val out = ByteArray(size)
        val n = payload.size
        out[0] = (n ushr 24).toByte(); out[1] = (n ushr 16).toByte(); out[2] = (n ushr 8).toByte(); out[3] = n.toByte()
        payload.copyInto(out, 4)
        return out
    }

    /** The payload of a decrypted [plaintext], or null when length or padding are not as [pad] writes them. */
    fun unpad(plaintext: ByteArray): ByteArray? {
        if (plaintext.size < PAD || plaintext.size % PAD != 0) return null
        val n = ((plaintext[0].toInt() and 0xff) shl 24) or ((plaintext[1].toInt() and 0xff) shl 16) or
            ((plaintext[2].toInt() and 0xff) shl 8) or (plaintext[3].toInt() and 0xff)
        if (n < 0 || 4 + n > plaintext.size || (4 + n + PAD - 1) / PAD * PAD != plaintext.size) return null
        for (i in 4 + n until plaintext.size) if (plaintext[i].toInt() != 0) return null
        return plaintext.copyOfRange(4, 4 + n)
    }

    /** The blob: header, [nonce], [sealed] (ciphertext with the tag at the end, as javax.crypto and WebCrypto give it). */
    fun assemble(seq: Long, nonce: ByteArray, sealed: ByteArray): ByteArray {
        require(nonce.size == NONCE_BYTES) { "nonce" }
        require(sealed.size >= PAD + TAG_BYTES && (sealed.size - TAG_BYTES) % PAD == 0) { "sealed size" }
        return header(seq) + nonce + sealed
    }

    class Parsed(val seq: Long, val nonce: ByteArray, val sealed: ByteArray)

    /** The parts of a [blob], or null when it isn't one (wrong magic or version, impossible size). Nothing is trusted yet. */
    fun parse(blob: ByteArray): Parsed? {
        if (blob.size < MIN_BLOB || blob.size > MAX_BLOB) return null
        if (!blob.copyOfRange(0, 4).contentEquals(MAGIC) || blob[4].toInt() != VERSION) return null
        var seq = 0L
        for (i in 0 until 8) seq = (seq shl 8) or (blob[5 + i].toLong() and 0xff)
        if (seq <= 0) return null
        val sealed = blob.copyOfRange(HEADER_BYTES + NONCE_BYTES, blob.size)
        if ((sealed.size - TAG_BYTES) % PAD != 0) return null
        return Parsed(seq, blob.copyOfRange(HEADER_BYTES, HEADER_BYTES + NONCE_BYTES), sealed)
    }
}
