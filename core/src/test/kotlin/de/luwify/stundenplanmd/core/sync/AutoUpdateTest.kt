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
        // The sender's last upload seq travels too (u64, the full range of a non-negative Long).
        val ref = MailboxRef(MailboxRef.SERVER, m.id, m.key, Long.MAX_VALUE - 3)
        val plan = friendPlan(mailbox = ref)
        val qr = ShareCodec.qrPayload(plan)
        assertEquals(6, qr[0].toInt())
        val file = ShareCodec.file(plan)
        assertEquals(6, file[4].toInt())
        for (r in listOf(ShareCodec.decode(qr), ShareCodec.parse(file), ShareCodec.parse(ShareCodec.qrText(plan)))) {
            val back = (r as ShareResult.Ok).plan
            assertEquals(ref, back.mailbox)
            assertEquals(Long.MAX_VALUE - 3, back.mailbox!!.seq)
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
        // A negative seq can't exist (the decoder's require gives Broken, as for any malformed field).
        assertTrue(runCatching { MailboxRef(MailboxRef.SERVER, m.id, m.key, -1) }.isFailure)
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
        val shared = AutoUpdate.forShare(d1, StoreOps.mySharedPlan(d1, d1.share, today, Instant.ofEpochMilli(now))!!).mailbox!!
        assertEquals(m.key.toList(), shared.key.toList())
        assertEquals(up.seq, shared.seq) // the plan in this share is at least as new as that upload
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
        assertEquals(listOf(RetiredMailbox(Base64Url.encode(m.id), "", done = true)), AutoUpdate.retiredDone(off, Base64Url.encode(m.id)).retiredMailboxes)
        assertTrue(AutoUpdate.toDelete(AutoUpdate.retiredDone(off, Base64Url.encode(m.id))).isEmpty())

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

    @Test
    fun aRestoreOrUndoNeverRevivesARetiredMailbox() {
        val (d0, m1) = sending()
        val withM1 = AutoUpdate.uploaded(d0, AutoUpdate.upload(d0, SyncState(), today, now)!!, now)
        val id1 = Base64Url.encode(m1.id)
        // Reset (M2), M1 deleted on the server; then the old backup (M1) is restored.
        val m2 = MailboxCrypto.newMailbox()
        val reset = AutoUpdate.retiredDone(AutoUpdate.resetAccess(withM1, m2.token, m2.id, m2.key), id1)
        val restored = AutoUpdate.keepingMailboxes(reset, withM1)
        assertEquals(Base64Url.encode(m2.id), restored.share.mailbox!!.id)
        assertTrue(restored.autoUpdates.send)
        assertTrue(AutoUpdate.toDelete(restored).isEmpty()) // M1 is already deleted, M2 in use
        assertEquals(listOf(RetiredMailbox(id1, "", done = true)), restored.retiredMailboxes)

        // Turned off here, then an undo to the state before: still off, M1 never comes back (deleted or pending).
        val off = AutoUpdate.disableSending(withM1)
        for (here in listOf(off, AutoUpdate.retiredDone(off, id1))) {
            val undone = AutoUpdate.keepingMailboxes(here, withM1)
            assertNull(undone.share.mailbox)
            assertFalse(undone.autoUpdates.send)
            assertEquals(listOf(id1), undone.retiredMailboxes.map { it.id })
        }

        // A device with a mailbox restores a backup with another live one: that one gets deleted, not orphaned.
        val other = sending().first.let { AutoUpdate.uploaded(it, AutoUpdate.upload(it, SyncState(), today, now)!!, now) }
        val merged = AutoUpdate.keepingMailboxes(withM1, other)
        assertEquals(id1, merged.share.mailbox!!.id)
        assertEquals(listOf(other.share.mailbox!!.id), AutoUpdate.toDelete(merged).map { it.id })

        // A new phone (no mailbox, nothing retired) adopts the backup's: it keeps updating the same friends.
        val adopted = AutoUpdate.keepingMailboxes(mine(), withM1)
        assertEquals(withM1.share.mailbox, adopted.share.mailbox)
        assertTrue(adopted.autoUpdates.send)
    }

    @Test
    fun theServerDeletingMyMailboxTurnsSendingOff() {
        val (d0, m) = sending()
        val id = Base64Url.encode(m.id)
        val gone = AutoUpdate.mailboxDeleted(d0, id)
        assertFalse(gone.autoUpdates.send)
        assertNull(gone.share.mailbox)
        assertEquals(listOf(RetiredMailbox(id, "", done = true)), gone.retiredMailboxes)
        assertTrue(AutoUpdate.uploadGone(SyncState()).sendStopped)
        assertFalse(AutoUpdate.uploadSucceeded(AutoUpdate.uploadGone(SyncState())).sendStopped)
        // A 410 for a mailbox no longer mine changes only the retired list.
        val n = MailboxCrypto.newMailbox()
        val other = AutoUpdate.mailboxDeleted(d0, Base64Url.encode(n.id))
        assertEquals(d0.share.mailbox, other.share.mailbox)
        // Deleted ones are remembered up to a limit, the newest; pending ones always stay.
        var many = d0
        repeat(AutoUpdate.MAX_DONE_RETIRED + 5) { i -> many = AutoUpdate.mailboxDeleted(many, Base64Url.encode(ByteArray(32) { i.toByte() })) }
        assertEquals(AutoUpdate.MAX_DONE_RETIRED, many.retiredMailboxes.size)
        assertEquals(Base64Url.encode(ByteArray(32) { (AutoUpdate.MAX_DONE_RETIRED + 4).toByte() }), many.retiredMailboxes.last().id)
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
        assertEquals(FriendMailbox(MailboxRef.SERVER, ref.idText, Base64Url.encode(ref.key), lastSeq = ref.seq), d.mailboxes[friendId])
        assertEquals(listOf(friendId), AutoUpdate.due(d, SyncState(), now).map { it.personId })
        assertEquals(AutoUpdate.Kind.WAITING, AutoUpdate.status(d, SyncState(), friendId).kind)
        assertEquals(AutoUpdate.Kind.OFF, AutoUpdate.status(AutoUpdate.setReceive(d, false), SyncState(), friendId).kind)
        assertTrue(AutoUpdate.due(AutoUpdate.setReceive(d, false), SyncState(), now).isEmpty())
        // A later share without a mailbox ends the subscription (the dialog says so); so does removing the friend.
        assertEquals(AutoUpdate.ImportEffect.ENDS, AutoUpdate.importEffect(d, friendPlan()))
        assertNull(import(d, friendPlan()).mailboxes[friendId])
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
        // An older share of the same mailbox opened by hand (made after their upload now + 1): its plan is shown, at
        // that seq, so the next check fetches without the ETag and applies the newer blob again.
        val older = MailboxRef(ref.server, ref.id, ref.key, now + 1)
        assertEquals(AutoUpdate.ImportEffect.NONE, AutoUpdate.importEffect(r.data, friendPlan(mailbox = older)))
        val manual = import(r.data, friendPlan(mailbox = older))
        assertEquals(now + 1, manual.mailboxes[friendId]!!.lastSeq)
        val due = AutoUpdate.due(manual, r.state, now + AutoUpdate.CHECK_EVERY_MS + 10).single()
        assertNull(due.etag)
        val again = AutoUpdate.received(manual, r.state, friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan(drop = 2)), "e1", now + 20)
        assertEquals(AutoUpdate.Outcome.UPDATED, again.outcome)
        assertEquals(read(friendPlan(drop = 2)).events, again.data.planOf(friendId)!!.events)
    }

    @Test
    fun aServerCantRollANewSubscriptionBack() {
        // The share was made after the upload at now + 100: an older blob the server kept is never applied.
        val m = MailboxCrypto.newMailbox()
        val ref = MailboxRef(MailboxRef.SERVER, m.id, m.key, now + 100)
        val d = AutoUpdate.setReceive(import(mine(), friendPlan(mailbox = ref)), true)
        for (seq in listOf(now + 50, now + 100)) {
            val r = AutoUpdate.received(d, SyncState(), friendId, ref.idText, seq, ShareCodec.qrPayload(friendPlan(drop = 4)), "e", now)
            assertEquals(AutoUpdate.Outcome.STALE, r.outcome)
            assertEquals(d, r.data)
        }
        val newer = AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 101, ShareCodec.qrPayload(friendPlan(drop = 4)), "e", now)
        assertEquals(AutoUpdate.Outcome.UPDATED, newer.outcome)
    }

    @Test
    fun aForgedShareLosesTheFriendAtTheirNextRealShare() {
        // Someone else's file with Tom's id and their own mailbox (they hold its token): it subscribes Tom's entry.
        val (real, _, realRef) = subscribed()
        val forger = MailboxCrypto.newMailbox()
        val forged = friendPlan(name = "Tom (fake)", mailbox = MailboxRef(MailboxRef.SERVER, forger.id, forger.key, now))
        // The dialog says the update source changes.
        assertEquals(AutoUpdate.ImportEffect.NEW_SOURCE, AutoUpdate.importEffect(real, forged))
        val hijacked = import(real, forged)
        assertEquals(Base64Url.encode(forger.id), hijacked.mailboxes[friendId]!!.id)
        // Tom's next real share by hand without updates: the forged mailbox is gone, nothing puts it back.
        assertEquals(AutoUpdate.ImportEffect.ENDS, AutoUpdate.importEffect(hijacked, friendPlan()))
        val plain = import(hijacked, friendPlan())
        assertNull(plain.mailboxes[friendId])
        assertTrue(AutoUpdate.due(plain, SyncState(), now, force = true).isEmpty())
        // Or with updates: his mailbox again (the dialog said "new source").
        assertEquals(AutoUpdate.ImportEffect.NEW_SOURCE, AutoUpdate.importEffect(hijacked, friendPlan(mailbox = realRef)))
        assertEquals(realRef.idText, import(hijacked, friendPlan(mailbox = realRef)).mailboxes[friendId]!!.id)
        // A first share with a mailbox subscribes; none before and after: nothing to say.
        assertEquals(AutoUpdate.ImportEffect.SUBSCRIBES, AutoUpdate.importEffect(mine(), forged))
        assertEquals(AutoUpdate.ImportEffect.NONE, AutoUpdate.importEffect(mine(), friendPlan()))
    }

    @Test
    fun malformedMailboxesFromABackupAreDropped() {
        val (d0, _) = sending()
        val (sub, _, ref) = subscribed()
        val d = d0.copy(
            people = sub.people, plans = sub.plans,
            mailboxes = sub.mailboxes + ("00000000000000bb" to FriendMailbox(id = "AAAA", key = "AAAA")),
            retiredMailboxes = listOf(RetiredMailbox("AAAA", "AAAA")),
            autoUpdates = AutoUpdates(send = true, receive = true),
        )
        val bad = d.copy(share = d.share.copy(mailbox = d.share.mailbox!!.copy(token = "not base64!")))
        val text = de.luwify.stundenplanmd.core.store.BackupFormat.encode(
            bad, null, de.luwify.stundenplanmd.core.store.ThemeBackup("system", "system", 0x7839D0, false, ""), "system", de.luwify.stundenplanmd.core.store.UpdatesBackup(),
        )
        val back = (de.luwify.stundenplanmd.core.store.BackupFormat.decode(text) as de.luwify.stundenplanmd.core.store.BackupFileResult.Ok).backup.data
        assertEquals(mapOf(friendId to sub.mailboxes.getValue(friendId)), back.mailboxes)
        assertTrue(back.retiredMailboxes.isEmpty())
        assertNull(back.share.mailbox)
        assertFalse(back.autoUpdates.send) // my mailbox was unusable: sending is off, turning it on makes a new one
        assertTrue(back.autoUpdates.receive)
        // Nothing of what follows throws on it.
        assertEquals(listOf(ref.idText), AutoUpdate.due(back, SyncState(), now).map { it.id })
        assertNull(AutoUpdate.upload(back, SyncState(), today, now))
        // Well-formed data comes through unchanged.
        val good = d.copy(retiredMailboxes = emptyList(), mailboxes = sub.mailboxes)
        assertTrue(good === AutoUpdate.sanitized(good))
    }

    @Test
    fun anUndoThatPutsAnOlderPlanBackIsFetchedAgain() {
        val (d, _, ref) = subscribed()
        val r = AutoUpdate.received(d, SyncState(), friendId, ref.idText, now + 5, ShareCodec.qrPayload(friendPlan(drop = 2)), "e1", now + 10)
        val later = now + AutoUpdate.CHECK_EVERY_MS + 10
        assertEquals("e1", AutoUpdate.due(r.data, r.state, later).single().etag)
        // Undo of some edit made before the update: the stored data from before it, the device-local state stays.
        val undone = d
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
