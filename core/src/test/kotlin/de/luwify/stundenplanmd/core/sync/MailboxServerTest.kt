package de.luwify.stundenplanmd.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MailboxServerTest {
    private val id = Base64Url.encode(ByteArray(32) { it.toByte() })

    @Test
    fun onlyABareHttpsOrigin() {
        assertEquals("https://stundenplan-mailbox.luwify.workers.dev", MailboxServer.of("https://stundenplan-mailbox.luwify.workers.dev")!!.origin)
        assertEquals("https://example.org", MailboxServer.of("https://example.org/")!!.origin)
        for (bad in listOf(
            "http://example.org", "https://example.org/path", "https://example.org:8443", "https://user@example.org",
            "https://example.org?x=1", "https://example.org#f", "https://localhost", "https://Example.org", "ftp://example.org",
            "https://.example.org", "https://example", "", "https://exa mple.org", "https://example.org/v1/m/",
        )) {
            assertNull(bad, MailboxServer.of(bad))
        }
    }

    @Test
    fun plainHttpOnlyToThisMachine() {
        assertEquals("http://127.0.0.1:8787", MailboxServer.of("http://127.0.0.1:8787")!!.origin)
        assertEquals("http://localhost", MailboxServer.of("http://localhost/")!!.origin)
        assertNull(MailboxServer.of("http://127.0.0.1:99999"))
        assertNull(MailboxServer.of("http://192.168.2.1:8787"))
        assertNull(MailboxServer.of("http://127.0.0.1.example.org"))
    }

    @Test
    fun urls() {
        val s = MailboxServer.of("https://example.org")!!
        assertEquals("https://example.org/v1/m/$id", s.url(id))
        assertEquals("https://example.org/v1/m/$id?etag=abc_-1", s.url(id, "abc_-1"))
        assertEquals("https://example.org/v1/m/$id", s.url(id, "a&b=c"))
        assertThrows(IllegalArgumentException::class.java) { s.url("../x") }
        assertThrows(IllegalArgumentException::class.java) { s.url(id.dropLast(1)) }
        assertEquals("abc", MailboxServer.etag("\"abc\""))
        assertEquals("abc", MailboxServer.etag("W/\"abc\""))
        assertNull(MailboxServer.etag("\"a b\""))
        assertNull(MailboxServer.etag(null))
    }
}
