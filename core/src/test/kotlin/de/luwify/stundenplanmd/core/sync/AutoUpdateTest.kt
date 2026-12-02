package de.luwify.stundenplanmd.core.sync

import de.luwify.stundenplanmd.core.Fixture
import de.luwify.stundenplanmd.core.ical.LsfImport
import de.luwify.stundenplanmd.core.model.Subjects
import de.luwify.stundenplanmd.core.share.Forwarding
import de.luwify.stundenplanmd.core.share.ShareCodec
import de.luwify.stundenplanmd.core.share.ShareResult
import de.luwify.stundenplanmd.core.share.SharedPlan
import de.luwify.stundenplanmd.core.store.Migrations
import de.luwify.stundenplanmd.core.store.MyShare
import de.luwify.stundenplanmd.core.store.StoreEdits
import de.luwify.stundenplanmd.core.store.StoreOps
import de.luwify.stundenplanmd.core.store.StoredData
import de.luwify.stundenplanmd.core.model.PlanZone
import de.luwify.stundenplanmd.core.sync.jvm.MailboxCrypto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class AutoUpdateTest {
    private val now = 1793700000000L
    private val today = LocalDate.of(2026, 11, 3)
    private val friendId = "00000000000000aa"

    private fun mine(): StoredData = StoreOps.importIcs(StoredData(), LsfImport.parse(Fixture.text), Instant.ofEpochMilli(now)).data
        .copy(share = MyShare("0123456789abcdef", "Alex"))

    private fun sending(data: StoredData = mine()): Pair<StoredData, MailboxCrypto.NewMailbox> {
        val m = MailboxCrypto.newMailbox()
        return AutoUpdate.enableSending(data, m.token, m.id, m.key) to m
    }

    private fun friendPlan(name: String = "Tom", drop: Int = 0, mailbox: MailboxRef? = null) = SharedPlan(
        personId = friendId, name = name, exportedOn = LocalDate.of(2026, 10, 30), planDate = LocalDate.of(2026, 10, 20),
        events = Fixture.events.filterIndexed { i, _ -> i % 3 != 0 }.drop(drop), settings = emptyMap(), complete = true, mailbox = mailbox,
    )

    /** [plan] as a receiver reads it (a share drops what has no effect, e.g. EXDATEs off the rhythm). */
    private fun read(plan: SharedPlan): SharedPlan = (ShareCodec.decode(ShareCodec.qrPayload(plan)) as ShareResult.Ok).plan

    private fun import(data: StoredData, plan: SharedPlan): StoredData =
        (StoreOps.importFriend(data, (ShareCodec.parse(ShareCodec.file(plan)) as ShareResult.Ok).plan, Instant.ofEpochMilli(now)) as StoreOps.FriendResult.Imported).data

    // ---- shares --------------------------------------------------------------------------------------------------

    @Test
    fun aShareWithAMailboxIsVersion6AsQrAndFile() {
        val m = MailboxCrypto.newMailbox()
        val ref = MailboxRef(MailboxRef.SERVER, m.id, m.key)
        val plan = friendPlan(mailbox = ref)
        val qr = ShareCodec.qrPayload(plan)
        assertEquals(6, qr[0].toInt())
        val file = ShareCodec.file(plan)
        assertEquals(6, file[4].toInt())
        for (r in listOf(ShareCodec.decode(qr), ShareCodec.parse(file), ShareCodec.parse(ShareCodec.qrText(plan)))) {
            val back = (r as ShareResult.Ok).plan
            assertEquals(ref, back.mailbox)
            assertEquals(read(plan.copy(mailbox = null)), back.copy(mailbox = null))
        }
        // Without a mailbox nothing changes: QR 4, file in the lowest version 1 to 3 (older apps read it).
        assertEquals(4, ShareCodec.qrPayload(plan.copy(mailbox = null))[0].toInt())
        assertEquals(1, ShareCodec.file(plan.copy(mailbox = null))[4].toInt())
        assertNull((ShareCodec.parse(ShareCodec.file(plan.copy(mailbox = null))) as ShareResult.Ok).plan.mailbox)
    }

    @Test
    fun brokenOrForeignVersion6IsRefused() {
        val m = MailboxCrypto.newMailbox()
        val qr = ShareCodec.qrPayload(friendPlan(mailbox = MailboxRef(MailboxRef.SERVER, m.id, m.key)))
        assertTrue(ShareCodec.decode(byteArrayOf(7) + qr.copyOfRange(1, qr.size)) is ShareResult.TooNew)
        assertTrue(ShareCodec.decode(byteArrayOf(5) + qr.copyOfRange(1, qr.size)) is ShareResult.TooNew) // a frame tag, as before
        // Version 6 claimed over a body without the mailbox section: truncated.
        val v4 = ShareCodec.qrPayload(friendPlan())
        assertTrue(ShareCodec.decode(byteArrayOf(6) + v4.copyOfRange(1, v4.size)) is ShareResult.Broken)
    }

    @Test
    fun forwardingNeverPassesAMailboxOn() {
        val m = MailboxCrypto.newMailbox()
        val d = import(mine(), friendPlan(mailbox = MailboxRef(MailboxRef.SERVER, m.id, m.key)))
        val fw = Forwarding.of(d.person(friendId)!!, d.planOf(friendId)!!, today, PlanZone)!!
        assertNull(fw.mailbox)
        assertEquals(1, ShareCodec.file(fw)[4].toInt())
    }

    // ---- sending -------------------------------------------------------------------------------------------------

    @Test
    fun offUntilTurnedOn() {
        val d = mine()
        assertEquals(AutoUpdates(send = false, receive = false), d.autoUpdates)
        assertNull(AutoUpdate.upload(d, SyncState(), today, now))
        assertTrue(AutoUpdate.due(d, SyncState(), now).isEmpty())
        assertTrue(AutoUpdate.canSend(d))
        assertFalse(AutoUpdate.canSend(StoredData()))
    }

    @Test
    fun uploadsWhatAQrShareHoldsAndOnlyWhenItChanged() {
        val (d0, m) = sending()
        val up = AutoUpdate.upload(d0, SyncState(), today, now)!!
        assertEquals(Base64Url.encode(m.id), up.idText)
        assertArrayEquals(m.key, up.key)
        assertEquals(now, up.seq)
        // Exactly my QR share, without a mailbox.
        val qr = ShareCodec.qrPayload(StoreOps.mySharedPlan(d0, d0.share, today, Instant.ofEpochMilli(now))!!)
        assertArrayEquals(qr, up.payload)
        assertEquals(4, up.payload[0].toInt())
        // Not in shares before the first upload got through.
        assertFalse(AutoUpdate.shareable(d0))
        assertNull(AutoUpdate.forShare(d0, StoreOps.mySharedPlan(d0, d0.share, today, Instant.ofEpochMilli(now))!!).mailbox)

        val d1 = AutoUpdate.uploaded(d0, up, now)
        assertTrue(AutoUpdate.shareable(d1))
        assertEquals(m.key.toList(), AutoUpdate.forShare(d1, StoreOps.mySharedPlan(d1, d1.share, today, Instant.ofEpochMilli(now))!!).mailbox!!.key.toList())
        // Nothing changed: nothing to upload, not even on another day (the export day doesn't count).
        assertNull(AutoUpdate.upload(d1, SyncState(), today, now + 60_000))
        assertNull(AutoUpdate.upload(d1, SyncState(), today.plusDays(3), now + 3 * 86_400_000L))
        // After 30 days the same plan goes up again (the server's expiry is 180 days).
        assertNotNull(AutoUpdate.upload(d1, SyncState(), today.plusDays(30), now + AutoUpdate.REFRESH_AFTER_MS))
        // A change of mine: due, with a higher seq even if the clock went back.
        val subject = Subjects.build(d1.myEvents, d1.courseSettings).first()
        val d2 = d1.copy(courseSettings = Subjects.setStyle(d1.courseSettings, subject, "XY", 0x123456))
        val up2 = AutoUpdate.upload(d2, SyncState(), today, now - 5_000)!!
        assertEquals(now + 1, up2.seq)
    }

    @Test
    fun failedUploadsBackOff() {
        val (d, _) = sending()
        val failed = AutoUpdate.uploadFailed(AutoUpdate.uploadFailed(SyncState(), now), now)
        assertEquals(2, failed.uploadFailures)
        assertNull(AutoUpdate.upload(d, failed, today, now + 60_000))
        assertNotNull(AutoUpdate.upload(d, failed, today, now + 120_000))
        assertNotNull(AutoUpdate.upload(d, failed, today, now, force = true))
        assertEquals(SyncState(), AutoUpdate.uploadSucceeded(failed))
        assertEquals(AutoUpdate.MAX_BACKOFF_MS, AutoUpdate.backoff(50))
        assertEquals(60_000L, AutoUpdate.backoff(1))
    }

    @Test
    fun turningOffOrResettingRetiresTheMailbox() {
        val (d0, m) = sending()
        val d1 = AutoUpdate.uploaded(d0, AutoUpdate.upload(d0, SyncState(), today, now)!!, now)
        val off = AutoUpdate.disableSending(d1)
        assertFalse(off.autoUpdates.send)
        assertNull(off.share.mailbox)
        assertEquals(listOf(RetiredMailbox(Base64Url.encode(m.id), Base64Url.encode(m.token))), off.retiredMailboxes)
        assertNull(AutoUpdate.upload(off, SyncState(), today, now))
        assertTrue(AutoUpdate.retiredDone(off, Base64Url.encode(m.id)).retiredMailboxes.isEmpty())

        val n = MailboxCrypto.newMailbox()
        val reset = AutoUpdate.resetAccess(d1, n.token, n.id, n.key)
        assertTrue(reset.autoUpdates.send)
        assertEquals(Base64Url.encode(n.id), reset.share.mailbox!!.id)
        assertFalse(reset.share.mailbox!!.claimed) // shares carry the new one only after its first upload
        assertEquals(1, reset.retiredMailboxes.size)
        // An upload of the old mailbox that finishes after the reset changes nothing.
        val late = AutoUpdate.upload(d1.copy(share = d1.share.copy(mailbox = d1.share.mailbox!!.copy(uploadedCrc = 1))), SyncState(), today, now)!!
        assertEquals(reset, AutoUpdate.uploaded(reset, late, now))
        // Turning it on again keeps nothing of the old mailbox.
        val again = AutoUpdate.enableSending(off, n.token, n.id, n.key)
        assertEquals(Base64Url.encode(n.id), again.share.mailbox!!.id)
    }

    // ---- receiving -----------------------------------------------------------------------------------------------

    private fun subscribed(): Triple<StoredData, MailboxCrypto.NewMailbox, MailboxRef> {
        val m = MailboxCrypto.newMailbox()
        val ref = MailboxRef(MailboxRef.SERVER, m.id, m.key)
        val d = AutoUpdate.setReceive(import(mine(), friendPlan(mailbox = ref)), true)
        return Triple(d, m, ref)
    }

    @Test
    fun aShareWithAMailboxSubscribes() {
        val (d, _, ref) = subscribed()
        assertEquals(FriendMailbox(MailboxRef.SERVER, ref.idText, Base64Url.encode(ref.key)), d.mailboxes[friendId])
        assertEquals(listOf(friendId), AutoUpdate.due(d, SyncState(), now).map { it.personId })
        assertEquals(AutoUpdate.Kind.WAITING, AutoUpdate.status(d, SyncState(), friendId).kind)
        assertEquals(AutoUpdate.Kind.OFF, AutoUpdate.status(AutoUpdate.setReceive(d, false), SyncState(), friendId).kind)
        assertTrue(AutoUpdate.due(AutoUpdate.setReceive(d, false), SyncState(), now).isEmpty())
        // A later share without a mailbox keeps the subscription; removing the friend ends it.
        val static = import(d, friendPlan())
        assertEquals(ref.idText, static.mailboxes[friendId]!!.id)
        assertTrue(StoreEdits.deleteFriend(d, friendId)!!.mailboxes.isEmpty())
        // A share with another mailbox (the friend reset access) replaces it.
        val n = MailboxCrypto.newMailbox()
        val moved = import(d, friendPlan(mailbox = MailboxRef(MailboxRef.SERVER, n.id, n.key)))
        assertEquals(Base64Url.encode(n.id), moved.mailboxes[friendId]!!.id)
        // Mailboxes on another server are kept but never contacted.
        val foreign = import(mine(), friendPlan(mailbox = MailboxRef(7, n.id, n.key)))
        assertTrue(AutoUpdate.due(AutoUpdate.setReceive(foreign, true), SyncState(), now).isEmpty())
        assertEquals(AutoUpdate.Kind.NONE, AutoUpdate.status(foreign, SyncState(), friendId).kind)
    }

    @Test
    fun anUpdateIsAppliedLikeAReimportKeepingMySettings() {
        val (d0, m, ref) = subscribed()
        // My local name, favorite and colors for the friend.
        val subject = Subjects.build(d0.eventsOf(friendId), d0.settingsOf(friendId)).first()
        val d = StoreEdits.setFavorite(StoreEdits.renameFriend(d0, friendId, "Tommy"), friendId, true).let {
            it.copy(friendSettings = it.friendSettings + (friendId to Subjects.setStyle(it.friendSettings[friendId].orEmpty(), subject, "Q", 0x00ff00)))
        }
        val update = friendPlan(name = "Tom B.", drop = 2)
        val blob = MailboxCrypto.sealBlob(m.id, m.key, now + 5, ShareCodec.qrPayload(update))
        val opened = MailboxCrypto.openBlob(ref.id, ref.key, blob)!!
        val r = AutoUpdate.received(d, SyncState(), friendId, ref.idText, opened.seq, opened.payload, "e1", now + 10)
        assertEquals(AutoUpdate.Outcome.UPDATED, r.outcome)
        val f = r.data.person(friendId)!!
        assertEquals("Tom B.", f.name)
        assertEquals("Tommy", f.displayName)
        assertTrue(f.favorite)
        assertEquals(read(update).events, r.data.planOf(friendId)!!.events)
        assertEquals(d.friendSettings[friendId], r.data.friendSettings[friendId])
        assertEquals(now + 5, r.data.mailboxes[friendId]!!.lastSeq)
        assertFalse(r.data.mailboxes[friendId]!!.reapply)
        assertEquals("e1", r.state.checks[ref.idText]!!.etag)
        val status = AutoUpdate.status(r.data, r.state, friendId)
        assertEquals(AutoUpdate.Kind.OK, status.kind)
        assertEquals(now + 5, status.updatedAt)
        assertEquals(now + 10, status.lastCheck)
        // Checked again only after 30 minutes, with the ETag.
        assertTrue(AutoUpdate.due(r.data, r.state, now + 60_000).isEmpty())
        assertEquals("e1", AutoUpdate.due(r.data, r.state, now + AutoUpdate.CHECK_EVERY_MS + 10).single().etag)
        assertEquals(1, AutoUpdate.due(r.data, r.state, now + 60_000, force = true).size)
        // The same blob again, or an older one (a server rolling back): not applied.
        assertEquals(AutoUpdate.Outcome.STALE, AutoUpdate.received(r.data, r.state, friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan()), "e0", now + 20).outcome)
        val old = AutoUpdate.received(r.data, r.state, friendId, ref.idText, now + 4, ShareCodec.qrPayload(friendPlan()), "e0", now + 20)
        assertEquals(AutoUpdate.Outcome.STALE, old.outcome)
        assertEquals(r.data, old.data)
        // A newer blob with the same plan: applied, nothing visible changed.
        val same = AutoUpdate.received(r.data, r.state, friendId, ref.idText, now + 6, ShareCodec.qrPayload(update.copy(exportedOn = today)), "e2", now + 30)
        assertEquals(AutoUpdate.Outcome.UNCHANGED, same.outcome)
        assertEquals(now + 6, same.data.mailboxes[friendId]!!.lastSeq)
    }

    @Test
    fun aManualImportLetsTheMailboxPlanBackIn() {
        val (d, _, ref) = subscribed()
        val r = AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan(drop = 2)), "e1", now + 10)
        // An older share file opened by hand: the next check fetches without the ETag and applies the same blob again.
        val manual = import(r.data, friendPlan())
        assertTrue(manual.mailboxes[friendId]!!.reapply)
        val due = AutoUpdate.due(manual, r.state, now + AutoUpdate.CHECK_EVERY_MS + 10).single()
        assertNull(due.etag)
        val again = AutoUpdate.received(manual, r.state, friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan(drop = 2)), "e1", now + 20)
        assertEquals(AutoUpdate.Outcome.UPDATED, again.outcome)
        assertEquals(read(friendPlan(drop = 2)).events, again.data.planOf(friendId)!!.events)
    }

    @Test
    fun anUndoThatPutsAnOlderPlanBackIsFetchedAgain() {
        val (d, _, ref) = subscribed()
        val r = AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan(drop = 2)), "e1", now + 10)
        val later = now + AutoUpdate.CHECK_EVERY_MS + 10
        assertEquals("e1", AutoUpdate.due(r.data, r.state, later).single().etag)
        // Undo of some edit made before the update: the stored data from before it, the device-local state stays.
        val undone = d.copy(mailboxes = d.mailboxes + (friendId to d.mailboxes.getValue(friendId).copy(reapply = false)))
        val due = AutoUpdate.due(undone, r.state, later).single()
        assertNull(due.etag)
        val again = AutoUpdate.received(undone, r.state, friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan(drop = 2)), "e1", later)
        assertEquals(AutoUpdate.Outcome.UPDATED, again.outcome)
        assertEquals("e1", AutoUpdate.due(again.data, again.state, later + AutoUpdate.CHECK_EVERY_MS).single().etag)
    }

    @Test
    fun nothingIsAppliedThatIsntTheirsOrDoesntDecrypt() {
        val (d, _, ref) = subscribed()
        // Didn't decrypt.
        val broken = AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 5, null, "e1", now)
        assertEquals(AutoUpdate.Outcome.BROKEN, broken.outcome)
        assertEquals(d, broken.data)
        assertEquals(AutoUpdate.Kind.BROKEN, AutoUpdate.status(d, broken.state, friendId).kind)
        // Another person's plan, garbage, a payload that carries a mailbox.
        val other = friendPlan().copy(personId = "00000000000000bb")
        for (payload in listOf(ShareCodec.qrPayload(other), ByteArray(40) { 4 }, ShareCodec.qrPayload(friendPlan(mailbox = ref)))) {
            val r = AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 5, payload, "e1", now)
            assertEquals(AutoUpdate.Outcome.BROKEN, r.outcome)
            assertEquals(d, r.data)
        }
        // My own plan in a friend's mailbox.
        val mineAsFriend = friendPlan().copy(personId = d.share.id!!)
        assertEquals(AutoUpdate.Outcome.BROKEN, AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 5, ShareCodec.qrPayload(mineAsFriend), null, now).outcome)
        // A blob for a mailbox the friend no longer has (replaced meanwhile): ignored.
        val r = AutoUpdate.received(d, SyncState(), friendId, "x".repeat(43), now + 5, ShareCodec.qrPayload(friendPlan(drop = 1)), null, now)
        assertEquals(AutoUpdate.Outcome.UNCHANGED, r.outcome)
        assertEquals(d, r.data)
        // A good blob later clears the broken state.
        val ok = AutoUpdate.received(d, broken.state, friendId, ref.idText, now + 6, ShareCodec.qrPayload(friendPlan(drop = 1)), "e2", now + 1)
        assertEquals(AutoUpdate.Kind.OK, AutoUpdate.status(ok.data, ok.state, friendId).kind)
    }

    @Test
    fun goneAfterTwoMissesAnHourApart() {
        val (d, _, ref) = subscribed()
        var s = AutoUpdate.missing(SyncState(), ref.idText, now)
        assertFalse(s.checks[ref.idText]!!.gone)
        s = AutoUpdate.missing(s, ref.idText, now + 30 * 60_000)
        assertFalse(s.checks[ref.idText]!!.gone)
        s = AutoUpdate.missing(s, ref.idText, now + AutoUpdate.GONE_AFTER_MS)
        assertTrue(s.checks[ref.idText]!!.gone)
        assertEquals(AutoUpdate.Kind.GONE, AutoUpdate.status(d, s, friendId).kind)
        // Gone mailboxes are left alone, unless the user asks.
        assertTrue(AutoUpdate.due(d, s, now + 10 * AutoUpdate.CHECK_EVERY_MS).isEmpty())
        assertEquals(1, AutoUpdate.due(d, s, now, force = true).size)
        // It answers again: not gone.
        assertFalse(AutoUpdate.notModified(s, ref.idText, now).checks[ref.idText]!!.gone)
        // Offline: nothing recorded (the next foreground tries again); a busy server waits for the next round.
        assertEquals(SyncState(), AutoUpdate.failed(SyncState(), ref.idText, now, busy = false))
        assertEquals(now, AutoUpdate.failed(SyncState(), ref.idText, now, busy = true).checks[ref.idText]!!.lastCheck)
        // Checks of removed friends are dropped.
        assertTrue(AutoUpdate.prune(s, StoreEdits.deleteFriend(d, friendId)!!).checks.isEmpty())
    }

    // ---- storage -------------------------------------------------------------------------------------------------

    @Test
    fun version8GetsTheSwitchesOffAndNoMailboxes() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val o = json.encodeToJsonElement(StoredData.serializer(), mine()) as JsonObject
        val v8 = JsonObject(o - "autoUpdates" - "mailboxes" - "retiredMailboxes" + ("version" to JsonPrimitive(8)))
        val read = json.decodeFromJsonElement(StoredData.serializer(), Migrations.migrate(v8))
        assertEquals(9, read.version)
        assertEquals(AutoUpdates(), read.autoUpdates)
        assertTrue(read.mailboxes.isEmpty())
        assertNull(read.share.mailbox)
        assertEquals(mine().copy(version = 9), read)
    }

    @Test
    fun keysSurviveTheStoredFormat() {
        val (d0, _) = sending()
        val d1 = AutoUpdate.uploaded(d0, AutoUpdate.upload(d0, SyncState(), today, now)!!, now)
        val (d2, _, _) = subscribed().let { (s, m, r) -> Triple(import(d1, friendPlan(mailbox = r)).let { AutoUpdate.setReceive(it, true) }, m, r) }
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val back = json.decodeFromString(StoredData.serializer(), json.encodeToString(StoredData.serializer(), d2))
        assertEquals(d2, back)
        assertNotEquals(null, back.share.mailbox?.token)
    }
}
