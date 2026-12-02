package de.luwify.stundenplanmd.core.sync

/**
 * The mailbox server of a build ([origin] = `https://host`, no path): the only address the automatic updates contact.
 * A share carries only the server byte ([MailboxRef.SERVER]), never an address, so a crafted share can't make the app
 * contact another host. Plain http is allowed only to 127.0.0.1/localhost (debug builds, tests against a local server).
 */
class MailboxServer private constructor(val origin: String) {
    /** `/v1/m/<id>` for a canonical id; `?etag=` only with a plausible ETag (the Worker's: base64url). */
    fun url(id: String, etag: String? = null): String {
        require(Base64Url.decode(id, MailboxRef.ID_BYTES) != null) { "mailbox id" }
        val e = etag?.takeIf { ETAG.matches(it) }
        return "$origin/v1/m/$id" + (e?.let { "?etag=$it" } ?: "")
    }

    override fun toString(): String = origin

    companion object {
        private val ORIGIN = Regex("""(https)://([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+)/?""")
        private val LOCAL = Regex("""(http)://(127\.0\.0\.1|localhost)(:\d{1,5})?/?""")
        private val ETAG = Regex("""[A-Za-z0-9_-]{1,64}""")

        /** The server at [url] (`https://host`, a trailing slash allowed), or null for anything else. */
        fun of(url: String): MailboxServer? {
            val text = url.trim()
            ORIGIN.matchEntire(text)?.let { return MailboxServer("https://${it.groupValues[2]}") }
            LOCAL.matchEntire(text)?.let { m ->
                val port = m.groupValues[3].drop(1).toIntOrNull()
                if (port != null && port !in 1..65535) return null
                return MailboxServer("http://${m.groupValues[2]}${m.groupValues[3]}")
            }
            return null
        }

        /** An ETag header value without its quotes, if it is one the server makes. */
        fun etag(header: String?): String? = header?.trim()?.removePrefix("W/")?.removeSurrounding("\"")?.takeIf { ETAG.matches(it) }
    }
}
