package de.luwify.stundenplanmd.core.share

import de.luwify.stundenplanmd.core.compat.CompatProbe
import de.luwify.stundenplanmd.core.Fixture
import de.luwify.stundenplanmd.core.model.ManualCourse
import de.luwify.stundenplanmd.core.model.PersonalChange
import de.luwify.stundenplanmd.core.store.MyShare
import de.luwify.stundenplanmd.core.store.StoreEdits
import de.luwify.stundenplanmd.core.store.StoreOps
import de.luwify.stundenplanmd.core.store.StoredData
import de.luwify.stundenplanmd.core.sync.MailboxRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/** "Notizen teilen": notes on my own changes and manual courses go into shares only while it is on (format 6). */
class ShareNotesTest {
    private val today = LocalDate.of(2026, 11, 3)

    private fun data(): StoredData {
        var d = CompatProbe.imported(Fixture.text).copy(share = MyShare("5eed00005eed0001", "Alex"))
        val occ = d.mySchedule().occurrences
        d = d.copy(
            personalChanges = listOf(
                PersonalChange(occ[0].ref.uid, occ[0].ref.date, series = true, title = occ[0].event.title, note = "Skript mitbringen"),
                PersonalChange(occ[5].ref.uid, occ[5].ref.date, title = occ[5].event.title, note = "Klausurthemen", room = "K99-001"),
                PersonalChange(occ[9].ref.uid, occ[9].ref.date, title = occ[9].event.title, st = true),
            ),
            manualCourses = listOf(
                ManualCourse(
                    id = "manual-5eed00005eed00aa", title = "Lerngruppe", room = "Bibliothek", note = "Raum 2 im Erdgeschoss",
                    rhythm = ManualCourse.Rhythm.WEEKLY, startDate = LocalDate.of(2026, 10, 19), endDate = LocalDate.of(2027, 2, 5),
                    start = LocalTime.of(18, 0), end = LocalTime.of(19, 30),
                ),
            ),
        )
        return d
    }

    private fun shared(d: StoredData) = StoreOps.mySharedPlan(d, d.share, today, CompatProbe.NOW)!!

    private fun ok(r: ShareResult) = (r as ShareResult.Ok).plan

    @Test
    fun offByDefaultNotesStayOnThePhone() {
        val d = data()
        assertEquals(false, d.share.withNotes)
        val plan = shared(d)
        assertTrue(plan.changes.none { it.note != null })
        assertEquals(2, plan.changes.size) // the note-only series change has nothing else to send
        assertEquals("", plan.events.single { it.isManual }.notes)
        // So the QR stays version 4 and the file the lowest version older apps read.
        assertEquals(4, ShareCodec.qrPayload(plan)[0].toInt())
        assertEquals(2, ShareCodec.file(plan)[ShareCodec.FILE_MAGIC.size].toInt())
    }

    @Test
    fun turnedOnNotesTravelInVersion6AndArriveWithTheirChanges() {
        val d = StoreEdits.setShareNotes(data(), true)
        val plan = shared(d)
        assertEquals(setOf("Skript mitbringen", "Klausurthemen", null), plan.changes.map { it.note }.toSet())
        assertEquals("Raum 2 im Erdgeschoss", plan.events.single { it.isManual }.notes)
        for (bytes in listOf(ShareCodec.qrPayload(plan), ShareCodec.file(plan).drop(ShareCodec.FILE_MAGIC.size).toByteArray())) {
            assertEquals(ShareCodec.MAILBOX_VERSION, bytes[0].toInt())
            val back = ok(ShareCodec.decode(bytes))
            assertNull(back.mailbox)
            assertEquals(plan.changes.map { it.copy(title = "") }, back.changes)
            assertEquals("Raum 2 im Erdgeschoss", back.events.single { it.isManual }.notes)
        }
        // The QR text and its frames carry them too.
        assertEquals(plan.changes.map { it.note }, ok(ShareCodec.parse(ShareCodec.qrText(plan))).changes.map { it.note })
    }

    @Test
    fun notesAndAMailboxTogether() {
        val plan = shared(StoreEdits.setShareNotes(data(), true))
        val mailbox = MailboxRef(1, ByteArray(MailboxRef.ID_BYTES) { it.toByte() }, ByteArray(MailboxRef.KEY_BYTES) { (it * 7).toByte() }, seq = 1_796_000_000_000)
        val back = ok(ShareCodec.decode(ShareCodec.qrPayload(plan.copy(mailbox = mailbox))))
        assertEquals(mailbox, back.mailbox)
        assertEquals(plan.changes.map { it.note }, back.changes.map { it.note })
        // A mailbox without notes: the changes come without them, as before.
        val plain = shared(data()).copy(mailbox = mailbox)
        val back2 = ok(ShareCodec.decode(ShareCodec.qrPayload(plain)))
        assertEquals(mailbox, back2.mailbox)
        assertTrue(back2.changes.none { it.note != null })
    }

    @Test
    fun notesNeedOwnChangesSharedToo() {
        val d = StoreEdits.setShareChanges(StoreEdits.setShareNotes(data(), true), false)
        val plan = shared(d)
        assertTrue(plan.changes.isEmpty())
        assertTrue(plan.events.none { it.isManual })
        assertEquals(1, ShareCodec.file(plan)[ShareCodec.FILE_MAGIC.size].toInt())
    }

    @Test
    fun aFriendsNotesAreForwardedAsTheySharedThem() {
        val plan = shared(StoreEdits.setShareNotes(data(), true))
        val friend = ok(ShareCodec.parse(ShareCodec.file(plan)))
        val again = ok(ShareCodec.parse(ShareCodec.file(friend)))
        assertEquals(friend.changes, again.changes)
    }

    @Test
    fun unknownExtensionsAreRefused() {
        // Without notes and mailbox the extension byte (0) is the body's last byte; a bit no reader knows is refused.
        val body = ShareCodec.Body.write(shared(data()), complete = true, legacy = false, layout = ShareCodec.MAILBOX_VERSION)
        assertEquals(0, body.last().toInt())
        assertTrue(ShareCodec.Body.read(body, ShareCodec.MAILBOX_VERSION).changes.isNotEmpty())
        body[body.size - 1] = 4
        val e = assertThrows(IllegalArgumentException::class.java) { ShareCodec.Body.read(body, ShareCodec.MAILBOX_VERSION) }
        assertEquals("extensions", e.message)
    }
}
