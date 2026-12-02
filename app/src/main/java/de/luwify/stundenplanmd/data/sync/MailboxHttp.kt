package de.luwify.stundenplanmd.data.sync

import de.luwify.stundenplanmd.core.sync.MailboxEnvelope
import de.luwify.stundenplanmd.core.sync.MailboxServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The three mailbox requests ([MailboxHttp]; tests use an in-memory server). */
interface MailboxApi {
    suspend fun fetch(id: String, etag: String?): MailboxHttp.Fetch
    suspend fun put(id: String, token: String, blob: ByteArray): MailboxHttp.Write
    suspend fun delete(id: String, token: String): MailboxHttp.Write
}

/**
 * The mailbox requests of the automatic updates: GET, PUT and DELETE of `/v1/m/<id>` on the build's [server] only.
 * No redirects (anything but the expected codes is a failure), no caches, no cookies; User-Agent = app name and version,
 * as the updater's. The write token goes only into the Authorization header of PUT/DELETE of its own mailbox; keys
 * never leave the device (the body is the sealed blob).
 */
class MailboxHttp(private val server: MailboxServer, versionName: String) : MailboxApi {
    private val userAgent = "StundenplanMD/$versionName"

    sealed interface Fetch {
        class Blob(val bytes: ByteArray, val etag: String?) : Fetch
        data object NotModified : Fetch
        data object Missing : Fetch

        /** [busy]: the server answered, but not with the mailbox (429, 5xx, ...); false: no answer (offline). */
        data class Failed(val busy: Boolean) : Fetch
    }

    enum class Write {
        OK,

        /** The server refused it for good (400, 401, 403, 413): retrying the same request won't help. */
        REJECTED,

        /** Rate limit or server trouble (429, 5xx): try again later. */
        BUSY,

        /** 410: the mailbox was deleted (it is never written again). */
        GONE,

        /** No answer. */
        OFFLINE,
    }

    private fun open(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Cache-Control", "no-cache")
        }

    override suspend fun fetch(id: String, etag: String?): Fetch = withContext(Dispatchers.IO) {
        val c = open(server.url(id, etag), "GET")
        try {
            when (c.responseCode) {
                200 -> {
                    val bytes = c.inputStream.use { readCapped(it, MailboxEnvelope.MAX_BLOB) } ?: return@withContext Fetch.Failed(busy = true)
                    Fetch.Blob(bytes, MailboxServer.etag(c.getHeaderField("ETag")))
                }
                304 -> Fetch.NotModified
                404 -> Fetch.Missing
                else -> Fetch.Failed(busy = true)
            }
        } catch (_: IOException) {
            Fetch.Failed(busy = false)
        } finally {
            c.disconnect()
        }
    }

    override suspend fun put(id: String, token: String, blob: ByteArray): Write = write(id, token, "PUT", blob)

    override suspend fun delete(id: String, token: String): Write = write(id, token, "DELETE", null)

    private suspend fun write(id: String, token: String, method: String, body: ByteArray?): Write = withContext(Dispatchers.IO) {
        val c = open(server.url(id), method)
        try {
            c.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            when (val code = c.responseCode) {
                204, 200 -> Write.OK
                429 -> Write.BUSY
                410 -> Write.GONE
                in 500..599 -> Write.BUSY
                in 400..499 -> Write.REJECTED
                else -> if (code in 300..399) Write.REJECTED else Write.BUSY
            }
        } catch (_: IOException) {
            Write.OFFLINE
        } finally {
            c.disconnect()
        }
    }

    /** At most [max] bytes, or null when there is more. */
    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) return null
        }
        return out.toByteArray()
    }
}
