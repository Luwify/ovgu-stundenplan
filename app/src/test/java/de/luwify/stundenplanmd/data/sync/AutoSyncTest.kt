package de.luwify.stundenplanmd.data.sync

import de.luwify.stundenplanmd.core.model.Event
import de.luwify.stundenplanmd.core.model.Plan
import de.luwify.stundenplanmd.core.model.PlanZone
import de.luwify.stundenplanmd.core.share.ShareCodec
import de.luwify.stundenplanmd.core.share.ShareResult
import de.luwify.stundenplanmd.core.store.MyShare
import de.luwify.stundenplanmd.core.store.StoreOps
import de.luwify.stundenplanmd.core.store.StoredData
import de.luwify.stundenplanmd.core.sync.AutoUpdate
import de.luwify.stundenplanmd.core.sync.Base64Url
import de.luwify.stundenplanmd.core.sync.MailboxEnvelope
import de.luwify.stundenplanmd.core.sync.jvm.MailboxCrypto
import de.luwify.stundenplanmd.data.PlanRepository
import de.luwify.stundenplanmd.data.PlanStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

/** Two devices (sender, receiver) against an in-memory server that answers like the Worker. */
class AutoSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    /** The Worker's rules: id = SHA-256(token), ETag from the content, 404 when missing, tombstones; counts requests. */
    private class FakeServer : MailboxApi {
        val boxes = HashMap<String, ByteArray>()
        val tombstones = HashSet<String>()
        val requests = mutableListOf<String>()
        var offline = false
        var busy = false

        private fun etag(b: ByteArray) = Base64Url.encode(MailboxCrypto.sha256(b).copyOf(16))
        private fun authorized(id: String, token: String) =
            Base64Url.decode(token, 32)?.let { Base64Url.encode(MailboxCrypto.sha256(it)) == id } == true

        override suspend fun fetch(id: String, etag: String?): MailboxHttp.Fetch {
            requests += "GET $id ${etag ?: "-"}"
            if (offline) return MailboxHttp.Fetch.Failed(busy = false)
            if (busy) return MailboxHttp.Fetch.Failed(busy = true)
            val b = boxes[id] ?: return MailboxHttp.Fetch.Missing
            return if (etag == etag(b)) MailboxHttp.Fetch.NotModified else MailboxHttp.Fetch.Blob(b, etag(b))
        }

        override suspend fun put(id: String, token: String, blob: ByteArray): MailboxHttp.Write {
            requests += "PUT $id"
            if (offline) return MailboxHttp.Write.OFFLINE
            if (busy) return MailboxHttp.Write.BUSY
            if (!authorized(id, token)) return MailboxHttp.Write.REJECTED
            if (id in tombstones) return MailboxHttp.Write.GONE
            if (blob.size > MailboxEnvelope.MAX_BLOB) return MailboxHttp.Write.REJECTED
            boxes[id] = blob
            return MailboxHttp.Write.OK
        }

        override suspend fun delete(id: String, token: String): MailboxHttp.Write {
            requests += "DELETE $id"
            if (offline) return MailboxHttp.Write.OFFLINE
            if (!authorized(id, token)) return MailboxHttp.Write.REJECTED
            boxes.remove(id)
            tombstones += id
            return MailboxHttp.Write.OK
        }
    }

    private val server = FakeServer()
    private var clock = 1_793_700_000_000L

    private class Device(val repo: PlanRepository, val sync: AutoSync, val dir: File)

    private fun device(data: StoredData): Device {
        val dir = tmp.newFolder()
        PlanStore(File(dir, "plans")).write(data)
        val repo = PlanRepository(File(dir, "plans"))
        return Device(repo, AutoSync(repo, SyncStore(File(dir, "sync.json")), server) { clock }, dir).also {
            runBlocking { repo.load() }
            it.sync.start()
        }
    }

    private fun event(uid: String, title: String, day: Int = 12) = Event(
        uid, "$title (Prof)", title, listOf("Prof"), "Vorlesung (V)", null, "",
        LocalDateTime.parse("2026-10-${day}T09:00"), LocalDateTime.parse("2026-10-${day}T11:00"),
    )

    private val senderData = StoredData(
        plans = listOf(Plan(StoredData.ME, Instant.parse("2026-10-12T07:07:15Z"), "QIS-LSF HIS eG", listOf(event("900022000001", "Numerik")))),
        share = MyShare("0123456789abcdef", "Alex"),
    )

    private fun shareOf(d: Device): ByteArray {
        val data = d.repo.data.value!!
        val plan = StoreOps.mySharedPlan(data, data.share, LocalDate.now(PlanZone), Instant.ofEpochMilli(clock))!!
        return ShareCodec.file(AutoUpdate.forShare(data, plan))
    }

    private fun receive(file: ByteArray, receiveOn: Boolean = true): Device {
        val r = device(StoredData(share = MyShare("fedcba9876543210", "Sam")))
        runBlocking {
            if (receiveOn) r.repo.edit { AutoUpdate.setReceive(it, true) }
            r.repo.importFriend((ShareCodec.parse(file) as ShareResult.Ok).plan)
        }
        return r
    }

    @Test
    fun offMeansNoRequestAtAll() = runBlocking {
        val s = device(senderData)
        s.sync.sendNow()
        s.sync.fetchNow(force = true)
        assertTrue(server.requests.isEmpty())
        // A share without sending on carries no mailbox (file stays version 1).
        assertEquals(1, shareOf(s)[4].toInt())
    }

    @Test
    fun aChangeReachesTheFriendEncrypted() = runBlocking {
        val s = device(senderData)
        s.sync.enableSending()
        val mine = s.repo.data.value!!.share.mailbox!!
        assertTrue(mine.claimed)
        assertEquals(listOf("PUT ${mine.id}"), server.requests)
        // The server holds a blob, not the plan: neither the name nor a title is readable.
        val blob = server.boxes.getValue(mine.id)
        assertFalse(String(blob, Charsets.ISO_8859_1).contains("Numerik"))
        assertEquals(6, shareOf(s)[4].toInt())

        val r = receive(shareOf(s))
        assertEquals(mine.id, r.repo.data.value!!.mailboxes.getValue("0123456789abcdef").id)

        // The sender adds a course; the upload happens (debounce skipped by calling sendNow).
        clock += 60_000
        s.repo.edit { it.copy(plans = listOf(it.myPlan!!.copy(events = it.myPlan!!.events + event("900066000001", "Analysis", 13)))) }
        s.sync.sendNow()
        clock += 60_000
        r.sync.fetchNow(force = false)
        assertEquals(listOf("Numerik", "Analysis"), r.repo.data.value!!.planOf("0123456789abcdef")!!.events.map { it.title })
        val status = AutoUpdate.status(r.repo.data.value!!, r.sync.state.value, "0123456789abcdef")
        assertEquals(AutoUpdate.Kind.OK, status.kind)
        // Kept on disk: the friend's plan in data.json, the check in sync.json (no keys there).
        assertEquals(r.repo.data.value, PlanRepository(File(r.dir, "plans")).also { it.load() }.data.value)
        val syncJson = File(r.dir, "sync.json").readText()
        assertTrue(syncJson.contains(mine.id))
        assertFalse(syncJson.contains(r.repo.data.value!!.mailboxes.getValue("0123456789abcdef").key))

        // Not due again within 30 minutes; after that with the ETag: 304, nothing applied.
        server.requests.clear()
        r.sync.fetchNow(force = false)
        assertTrue(server.requests.isEmpty())
        clock += AutoUpdate.CHECK_EVERY_MS
        r.sync.fetchNow(force = false)
        assertEquals(1, server.requests.size)
        assertFalse(server.requests.single().endsWith(" -"))
    }

    @Test
    fun nothingChangedMeansNoUpload() = runBlocking {
        val s = device(senderData)
        s.sync.enableSending()
        server.requests.clear()
        clock += 86_400_000L
        s.sync.sendNow()
        s.repo.edit { it.copy(courseSettings = it.courseSettings) }
        s.sync.sendNow()
        assertTrue(server.requests.isEmpty())
        clock += AutoUpdate.REFRESH_AFTER_MS
        s.sync.sendNow()
        assertEquals(1, server.requests.size)
    }

    @Test
    fun offlineAndBusy() = runBlocking {
        val s = device(senderData)
        server.offline = true
        s.sync.enableSending()
        assertFalse(s.repo.data.value!!.share.mailbox!!.claimed)
        assertFalse(AutoUpdate.shareable(s.repo.data.value!!))
        assertEquals(1, shareOf(s)[4].toInt()) // no mailbox in shares until the first upload went through
        assertEquals(0, s.sync.state.value.uploadFailures)
        server.offline = false
        server.busy = true
        s.sync.sendNow()
        assertEquals(1, s.sync.state.value.uploadFailures)
        server.busy = false
        s.sync.sendNow() // still in the back-off
        assertFalse(s.repo.data.value!!.share.mailbox!!.claimed)
        clock += 60_000
        s.sync.sendNow()
        assertTrue(s.repo.data.value!!.share.mailbox!!.claimed)
        assertEquals(0, s.sync.state.value.uploadFailures)
    }

    @Test
    fun turningOffDeletesTheMailboxAndResetMovesIt() = runBlocking {
        val s = device(senderData)
        s.sync.enableSending()
        val first = s.repo.data.value!!.share.mailbox!!.id
        val r = receive(shareOf(s))

        s.sync.resetAccess()
        val second = s.repo.data.value!!.share.mailbox!!.id
        assertNotNull(server.boxes[second])
        assertNull(server.boxes[first])
        // Remembered as deleted, without its token.
        assertEquals(listOf(first to true), s.repo.data.value!!.retiredMailboxes.map { it.id to it.done })
        assertTrue(s.repo.data.value!!.retiredMailboxes.all { it.token.isEmpty() })

        // The friend with the old key: missing, gone after an hour.
        r.sync.fetchNow(force = true)
        clock += AutoUpdate.GONE_AFTER_MS
        r.sync.fetchNow(force = true)
        assertEquals(AutoUpdate.Kind.GONE, AutoUpdate.status(r.repo.data.value!!, r.sync.state.value, "0123456789abcdef").kind)

        // Off while offline: deleted later.
        val secondToken = s.repo.data.value!!.share.mailbox!!.token
        server.offline = true
        s.sync.disableSending()
        assertNull(s.repo.data.value!!.share.mailbox)
        assertEquals(listOf(first to true, second to false), s.repo.data.value!!.retiredMailboxes.map { it.id to it.done })
        assertNotNull(server.boxes[second])
        server.offline = false
        s.sync.sendNow()
        assertNull(server.boxes[second])
        assertTrue(s.repo.data.value!!.retiredMailboxes.all { it.done })
        // No write token of a deleted mailbox is left in the stored data.
        assertFalse(File(s.dir, "plans/data.json").readText().contains(secondToken))
    }

    @Test
    fun aResetOnAnotherDeviceStopsThisOne() = runBlocking {
        // Two phones with the same backup: the same mailbox and token.
        val a = device(senderData)
        a.sync.enableSending()
        val shared = a.repo.data.value!!
        val b = device(shared)
        val old = shared.share.mailbox!!.id
        b.sync.resetAccess()
        assertTrue(old in server.tombstones)
        // A's next upload gets 410: sending goes off there, the page says why, nothing is recreated.
        val subject = de.luwify.stundenplanmd.core.model.Subjects.build(shared.myEvents, shared.courseSettings).first()
        a.repo.edit { it.copy(courseSettings = de.luwify.stundenplanmd.core.model.Subjects.setStyle(it.courseSettings, subject, "N", 0x00aa00)) }
        a.sync.sendNow()
        val after = a.repo.data.value!!
        assertFalse(after.autoUpdates.send)
        assertNull(after.share.mailbox)
        assertTrue(a.sync.state.value.sendStopped)
        assertNull(server.boxes[old])
        assertEquals(old, after.retiredMailboxes.single { it.done }.id)
        // Turning it on again makes a new mailbox; the flag clears with its first upload.
        a.sync.enableSending()
        assertNotNull(server.boxes[a.repo.data.value!!.share.mailbox!!.id])
        assertFalse(a.sync.state.value.sendStopped)
    }

    @Test
    fun restoringAnOlderBackupKeepsTheResetMailbox() = runBlocking {
        val s = device(senderData)
        s.sync.enableSending()
        val backup = s.repo.data.value!! // holds mailbox 1 and its token
        s.sync.resetAccess()
        val current = s.repo.data.value!!.share.mailbox!!
        s.repo.replaceAll(backup, null)
        // Mailbox 2 stays in use; mailbox 1 stays deleted, its token isn't adopted again.
        assertEquals(current.id, s.repo.data.value!!.share.mailbox!!.id)
        assertTrue(AutoUpdate.toDelete(s.repo.data.value!!).isEmpty())
        // The next change goes to mailbox 2; nothing ever writes mailbox 1 again.
        server.requests.clear()
        val subject = de.luwify.stundenplanmd.core.model.Subjects.build(backup.myEvents, backup.courseSettings).first()
        s.repo.edit { it.copy(courseSettings = de.luwify.stundenplanmd.core.model.Subjects.setStyle(it.courseSettings, subject, "R", 0x0000aa)) }
        s.sync.sendNow()
        assertEquals(listOf("PUT ${current.id}"), server.requests)
        assertNull(server.boxes[backup.share.mailbox!!.id])
    }

    @Test
    fun aForgedOrForeignBlobIsNeverApplied() = runBlocking {
        val s = device(senderData)
        s.sync.enableSending()
        val r = receive(shareOf(s))
        val before = r.repo.data.value!!
        val id = s.repo.data.value!!.share.mailbox!!.id
        // The server swaps in a blob under another key, with a newer seq.
        server.boxes[id] = MailboxCrypto.sealBlob(Base64Url.decode(id)!!, ByteArray(32), clock + 10_000, ByteArray(10))
        r.sync.fetchNow(force = true)
        assertEquals(before.planOf("0123456789abcdef"), r.repo.data.value!!.planOf("0123456789abcdef"))
        assertEquals(AutoUpdate.Kind.BROKEN, AutoUpdate.status(r.repo.data.value!!, r.sync.state.value, "0123456789abcdef").kind)
        // Receiving off: no request at all.
        server.requests.clear()
        r.repo.edit { AutoUpdate.setReceive(it, false) }
        r.sync.fetchNow(force = true)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun theBlobHoldsExactlyMyQrShare() = runBlocking {
        val s = device(senderData)
        s.sync.enableSending()
        val m = s.repo.data.value!!.share.mailbox!!
        val opened = MailboxCrypto.openBlob(Base64Url.decode(m.id)!!, Base64Url.decode(m.key)!!, server.boxes.getValue(m.id))!!
        val data = s.repo.data.value!!
        val qr = ShareCodec.qrPayload(StoreOps.mySharedPlan(data, data.share, LocalDate.now(PlanZone), Instant.ofEpochMilli(clock))!!)
        assertArrayEquals(qr, opened.payload)
        assertEquals(m.seq, opened.seq)
    }
}
