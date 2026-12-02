package de.luwify.stundenplanmd.core.sync

import de.luwify.stundenplanmd.core.share.ShareCodec
import de.luwify.stundenplanmd.core.share.ShareResult
import de.luwify.stundenplanmd.core.share.SharedPlan
import de.luwify.stundenplanmd.core.store.StoreOps
import de.luwify.stundenplanmd.core.store.StoredData
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.util.zip.CRC32

/** The two switches of "Automatische Updates" (both off until the user turns them on). */
@Serializable
data class AutoUpdates(
    /** "Meinen Plan automatisch aktualisieren": my plan goes to my mailbox after my changes. */
    val send: Boolean = false,
    /** "Pläne von Freunden automatisch abrufen": friends' mailboxes are checked when the app comes to the front. */
    val receive: Boolean = false,
)

/**
 * My mailbox (base64url): [token] = the write token (only here and in my backups), [id] = SHA-256(token), [key] = the
 * content key (also in every share made "mit automatischen Updates"). [seq] = the last upload's seq; [uploadedCrc] and
 * [uploadedSize] fingerprint what was uploaded (export day left out), [uploadedAt] when (ms). [claimed]: an upload got
 * through, so shares may carry the mailbox.
 */
@Serializable
data class OwnMailbox(
    val token: String,
    val id: String,
    val key: String,
    val seq: Long = 0,
    val uploadedCrc: Long? = null,
    val uploadedSize: Int = 0,
    val uploadedAt: Long? = null,
    val claimed: Boolean = false,
) {
    fun ref(): MailboxRef = MailboxRef(MailboxRef.SERVER, bytes(id), bytes(key))

    override fun toString(): String = "OwnMailbox(id=$id, seq=$seq, claimed=$claimed)"
}

/**
 * A friend's mailbox, from their share: [lastSeq] = seq of the plan shown (the last blob applied, or the seq the share
 * carried when it was imported by hand; also "aktualisiert vor ...": the sender's upload time). Only a blob with a
 * higher seq is applied, so the server can't put an older plan back.
 */
@Serializable
data class FriendMailbox(
    val server: Int = MailboxRef.SERVER,
    val id: String,
    val key: String,
    val lastSeq: Long = 0,
) {
    fun ref(): MailboxRef = MailboxRef(server, bytes(id), bytes(key))

    override fun toString(): String = "FriendMailbox(server=$server, id=$id, lastSeq=$lastSeq)"
}

/**
 * A mailbox of mine that was turned off or replaced: deleted on the server at the next chance, then kept as [done]
 * (without the token) so a restored backup or an undo never brings it back ([AutoUpdate.keepingMailboxes]).
 */
@Serializable
data class RetiredMailbox(val id: String, val token: String, val done: Boolean = false) {
    override fun toString(): String = "RetiredMailbox(id=$id, done=$done)"
}

/**
 * Device-local state of the automatic updates (not in the stored data or backups: Android `files/plans/sync.json`,
 * web IndexedDB): per friend mailbox id the last check, and the upload's failures for the back-off.
 */
@Serializable
data class SyncState(
    val checks: Map<String, MailboxCheck> = emptyMap(),
    val uploadFailures: Int = 0,
    val uploadFailedAt: Long? = null,
    /** The server said my mailbox was deleted (410, e.g. reset on another device): sending went off; the page says why. */
    val sendStopped: Boolean = false,
)

/**
 * The last check of one friend mailbox: [lastCheck] (ms), the server's [etag]; [missingSince] = first 404 of a run;
 * [gone] after a second 404 at least [AutoUpdate.GONE_AFTER_MS] later; [broken] = the blob didn't decrypt or decode.
 */
@Serializable
data class MailboxCheck(
    val lastCheck: Long = 0,
    val etag: String? = null,
    /**
     * The friend's [FriendMailbox.lastSeq] the [etag] belongs to. The ETag is sent only while they still match: an undo
     * or a restored backup can put an older plan (and lastSeq) back, and a 304 must not keep it there.
     */
    val etagSeq: Long = 0,
    val missingSince: Long? = null,
    val gone: Boolean = false,
    val broken: Boolean = false,
)

private fun bytes(b64: String): ByteArray = requireNotNull(Base64Url.decode(b64)) { "base64url" }

/**
 * The rules of the automatic updates, pure (the Android app and the web app do the I/O and the AES-GCM calls).
 * Sending: [enableSending], [upload] (what to upload, if anything) and [uploaded]; shares get the mailbox through
 * [forShare]. Receiving: [due] (which mailboxes to check), then [notModified], [missing], [failed] or [received].
 */
object AutoUpdate {
    /** Upload this long after the last change (and at once when the app goes to the background). */
    const val DEBOUNCE_MS = 10_000L

    /** A friend's mailbox is checked at most this often (unless the user asks). */
    const val CHECK_EVERY_MS = 30 * 60_000L

    /** Unchanged plans are uploaded again after this, so the server's 180-day expiry never hits a mailbox in use. */
    const val REFRESH_AFTER_MS = 30L * 24 * 60 * 60_000L

    /** A mailbox is gone after a second 404 at least this long after the first (KV takes up to a minute to agree). */
    const val GONE_AFTER_MS = 60 * 60_000L

    /** Longest wait after failed uploads. */
    const val MAX_BACKOFF_MS = 60 * 60_000L

    /** Deleted mailboxes remembered (newest), so they never come back. */
    const val MAX_DONE_RETIRED = 20

    /**
     * [data] without mailbox entries that aren't well-formed (wrong sizes, not canonical base64url, negative seq), so
     * no later step throws on them; my own mailbox dropped that way turns sending off (the switch makes a new one).
     * Every decode of stored data and backups goes through this: a backup file is untrusted input.
     */
    fun sanitized(data: StoredData): StoredData {
        fun ok(b64: String, size: Int) = Base64Url.decode(b64, size) != null
        val own = data.share.mailbox
        val ownOk = own == null || (ok(own.token, MailboxRef.TOKEN_BYTES) && ok(own.id, MailboxRef.ID_BYTES) &&
            ok(own.key, MailboxRef.KEY_BYTES) && own.seq >= 0)
        val friends = data.mailboxes.filterValues {
            it.server in 0..255 && ok(it.id, MailboxRef.ID_BYTES) && ok(it.key, MailboxRef.KEY_BYTES) && it.lastSeq >= 0
        }
        val retired = data.retiredMailboxes.filter { ok(it.id, MailboxRef.ID_BYTES) && (it.done || ok(it.token, MailboxRef.TOKEN_BYTES)) }
        if (ownOk && friends.size == data.mailboxes.size && retired.size == data.retiredMailboxes.size) return data
        return data.copy(
            share = if (ownOk) data.share else data.share.copy(mailbox = null),
            autoUpdates = if (ownOk) data.autoUpdates else data.autoUpdates.copy(send = false),
            mailboxes = friends,
            retiredMailboxes = retired,
        )
    }

    // ---- Sending ------------------------------------------------------------------------------------------------

    /** Sending needs my share identity (id and name), as any share does. */
    fun canSend(data: StoredData): Boolean = data.share.id != null && data.share.name != null

    /**
     * Turns sending on with a new mailbox ([token], [id] = SHA-256(token), [key], from the platform's CSPRNG); an
     * existing mailbox is kept. It is used in shares once the first upload went through ([OwnMailbox.claimed]).
     */
    fun enableSending(data: StoredData, token: ByteArray, id: ByteArray, key: ByteArray): StoredData {
        val mailbox = data.share.mailbox ?: newMailbox(token, id, key)
        return data.copy(autoUpdates = data.autoUpdates.copy(send = true), share = data.share.copy(mailbox = mailbox))
    }

    /** Turns sending off: the mailbox is forgotten and queued for deletion on the server. */
    fun disableSending(data: StoredData): StoredData =
        retire(data).copy(autoUpdates = data.autoUpdates.copy(send = false))

    /**
     * "Zugang zurücksetzen": a new mailbox and key, the old one deleted. Whoever had the old key gets no more updates;
     * friends who should keep them scan or open a new share.
     */
    fun resetAccess(data: StoredData, token: ByteArray, id: ByteArray, key: ByteArray): StoredData {
        val retired = retire(data)
        return retired.copy(share = retired.share.copy(mailbox = newMailbox(token, id, key)))
    }

    fun setReceive(data: StoredData, on: Boolean): StoredData =
        if (data.autoUpdates.receive == on) data else data.copy(autoUpdates = data.autoUpdates.copy(receive = on))

    /** A retired mailbox was deleted on the server (or was already gone): remembered without its token. */
    fun retiredDone(data: StoredData, id: String): StoredData =
        data.copy(retiredMailboxes = capped(data.retiredMailboxes.map { if (it.id == id) RetiredMailbox(id, "", done = true) else it }))

    /** Retired mailboxes still to delete on the server (not the one in use, should an old state have put it back). */
    fun toDelete(data: StoredData): List<RetiredMailbox> =
        data.retiredMailboxes.filter { !it.done && it.id != data.share.mailbox?.id }

    /**
     * The server says my mailbox [id] was deleted (410: turned off or reset on another device with the same keys, or
     * from an older copy of this one): sending goes off and the mailbox is remembered as deleted; turning sending on
     * again makes a new one. Pair with [uploadGone].
     */
    fun mailboxDeleted(data: StoredData, id: String): StoredData {
        val mine = data.share.mailbox?.takeIf { it.id == id }
        val retired = capped(data.retiredMailboxes.filterNot { it.id == id } + RetiredMailbox(id, "", done = true))
        return if (mine == null) data.copy(retiredMailboxes = retired)
        else data.copy(share = data.share.copy(mailbox = null), autoUpdates = data.autoUpdates.copy(send = false), retiredMailboxes = retired)
    }

    fun uploadGone(state: SyncState): SyncState = state.copy(uploadFailures = 0, uploadFailedAt = null, sendStopped = true)

    /**
     * [next] (a restored backup, or the earlier state an undo puts back) with my mailboxes as this device has them:
     * the mailbox in use here stays (a different one in [next] is retired), retired lists are merged (deleted wins),
     * and a mailbox retired here is never taken over. Without one here, [next]'s is adopted (a new phone, a reinstall).
     * So a reset or "off" holds whatever is restored, and no mailbox is left behind undeleted.
     */
    fun keepingMailboxes(current: StoredData, next: StoredData): StoredData {
        val byId = LinkedHashMap<String, RetiredMailbox>()
        for (r in current.retiredMailboxes + next.retiredMailboxes) {
            val old = byId[r.id]
            byId[r.id] = if (old == null) r else if (old.done || r.done) RetiredMailbox(r.id, "", done = true) else old
        }
        val mine = current.share.mailbox
        val theirs = next.share.mailbox
        return if (mine != null) {
            if (theirs != null && theirs.id != mine.id && theirs.id !in byId) byId[theirs.id] = RetiredMailbox(theirs.id, theirs.token)
            next.copy(
                share = next.share.copy(mailbox = mine),
                autoUpdates = next.autoUpdates.copy(send = current.autoUpdates.send),
                retiredMailboxes = capped(byId.values.toList()),
            )
        } else {
            val retiredHere = theirs != null && theirs.id in byId
            next.copy(
                share = if (retiredHere) next.share.copy(mailbox = null) else next.share,
                autoUpdates = if (retiredHere) next.autoUpdates.copy(send = false) else next.autoUpdates,
                retiredMailboxes = capped(byId.values.toList()),
            )
        }
    }

    /** At most [MAX_DONE_RETIRED] deleted ones (the newest); pending ones all stay. */
    private fun capped(list: List<RetiredMailbox>): List<RetiredMailbox> {
        val done = list.count { it.done }
        if (done <= MAX_DONE_RETIRED) return list
        var drop = done - MAX_DONE_RETIRED
        return list.filter { r -> !(r.done && drop > 0).also { if (it) drop-- } }
    }

    private fun newMailbox(token: ByteArray, id: ByteArray, key: ByteArray): OwnMailbox {
        require(token.size == MailboxRef.TOKEN_BYTES && id.size == MailboxRef.ID_BYTES && key.size == MailboxRef.KEY_BYTES) { "mailbox size" }
        return OwnMailbox(Base64Url.encode(token), Base64Url.encode(id), Base64Url.encode(key))
    }

    private fun retire(data: StoredData): StoredData {
        val old = data.share.mailbox ?: return data
        return data.copy(
            share = data.share.copy(mailbox = null),
            retiredMailboxes = data.retiredMailboxes.filterNot { it.id == old.id } + RetiredMailbox(old.id, old.token),
        )
    }

    /** [plan] (my share) with my mailbox, when sending is on and the mailbox is claimed; else unchanged. */
    fun forShare(data: StoredData, plan: SharedPlan): SharedPlan {
        val mailbox = data.share.mailbox?.takeIf { data.autoUpdates.send && it.claimed } ?: return plan
        val ref = mailbox.ref()
        return plan.copy(mailbox = MailboxRef(ref.server, ref.id, ref.key, mailbox.seq))
    }

    /** What importing [shared] does to the automatic updates for that friend (the import dialog says it). */
    enum class ImportEffect {
        /** No mailbox before or after, or the same one. */
        NONE,

        /** The share brings a mailbox; there was none. */
        SUBSCRIBES,

        /** The friend had a mailbox and the share has none: their automatic updates end. */
        ENDS,

        /** The share brings another mailbox than the friend's: updates come from it from now on. */
        NEW_SOURCE,
    }

    fun importEffect(data: StoredData, shared: SharedPlan): ImportEffect {
        val old = data.mailboxes[shared.personId]
        val ref = shared.mailbox
        return when {
            old == null -> if (ref == null) ImportEffect.NONE else ImportEffect.SUBSCRIBES
            ref == null -> ImportEffect.ENDS
            old.server == ref.server && old.id == ref.idText && old.key == Base64Url.encode(ref.key) -> ImportEffect.NONE
            else -> ImportEffect.NEW_SOURCE
        }
    }

    /** Whether shares can carry my mailbox now (sending on, first upload done): the share screens' switch shows then. */
    fun shareable(data: StoredData): Boolean = data.autoUpdates.send && data.share.mailbox?.claimed == true

    /**
     * An upload to do: blob parts for mailbox [idText] ([id], [key]) with [token]; [payload] = my share (format 4, or 6
     * with my notes; never a mailbox) to seal with [seq]; [crc]/[size] = its fingerprint for [uploaded].
     */
    class Upload(
        val idText: String,
        val token: String,
        val seq: Long,
        val payload: ByteArray,
        val crc: Long,
        val size: Int,
        private val idBytes: ByteArray,
        private val keyBytes: ByteArray,
    ) {
        val id: ByteArray get() = idBytes.copyOf()
        val key: ByteArray get() = keyBytes.copyOf()
        override fun toString(): String = "Upload(id=$idText, seq=$seq, size=${payload.size})"
    }

    /**
     * What to upload now, or null: sending off, no mailbox, nothing to share, or nothing changed since the last upload
     * (and that was less than [REFRESH_AFTER_MS] ago), or still in the back-off after failures ([force]: ignore it).
     */
    fun upload(data: StoredData, state: SyncState, today: LocalDate, nowMs: Long, force: Boolean = false): Upload? {
        if (!data.autoUpdates.send) return null
        val mailbox = data.share.mailbox ?: return null
        val shared = StoreOps.mySharedPlan(data, data.share, today, Instant.ofEpochMilli(nowMs)) ?: return null
        val failedAt = state.uploadFailedAt
        if (!force && failedAt != null && nowMs < failedAt + backoff(state.uploadFailures)) return null
        val (crc, size) = fingerprint(shared)
        val uploadedAt = mailbox.uploadedAt
        val due = !mailbox.claimed || crc != mailbox.uploadedCrc || size != mailbox.uploadedSize || uploadedAt == null ||
            nowMs - uploadedAt >= REFRESH_AFTER_MS
        if (!due) return null
        val payload = ShareCodec.qrPayload(shared)
        if (payload.size > MailboxEnvelope.MAX_PAYLOAD) return null
        val seq = maxOf(nowMs, mailbox.seq + 1)
        return Upload(mailbox.id, mailbox.token, seq, payload, crc, size, bytes(mailbox.id), bytes(mailbox.key))
    }

    /** The plan as uploaded, without the export day (which changes daily and alone is no reason to upload). */
    private fun fingerprint(shared: SharedPlan): Pair<Long, Int> {
        val body = ShareCodec.qrPayload(shared.copy(exportedOn = shared.planDate, mailbox = null))
        return CRC32().apply { update(body) }.value to body.size
    }

    /** [upload] got through: remembered, and the mailbox may go into shares. A mailbox replaced meanwhile stays as it is. */
    fun uploaded(data: StoredData, upload: Upload, nowMs: Long): StoredData {
        val mailbox = data.share.mailbox?.takeIf { it.id == upload.idText } ?: return data
        val next = mailbox.copy(seq = upload.seq, uploadedCrc = upload.crc, uploadedSize = upload.size, uploadedAt = nowMs, claimed = true)
        return data.copy(share = data.share.copy(mailbox = next))
    }

    fun uploadSucceeded(state: SyncState): SyncState = state.copy(uploadFailures = 0, uploadFailedAt = null, sendStopped = false)

    fun uploadFailed(state: SyncState, nowMs: Long): SyncState =
        state.copy(uploadFailures = (state.uploadFailures + 1).coerceAtMost(20), uploadFailedAt = nowMs)

    /** 1, 2, 4, ... minutes, at most an hour. */
    fun backoff(failures: Int): Long =
        if (failures <= 0) 0 else minOf(MAX_BACKOFF_MS, 60_000L shl (failures - 1).coerceAtMost(10))

    // ---- Receiving ----------------------------------------------------------------------------------------------

    /** A friend mailbox to fetch: GET `/v1/m/<id>` with `?etag=` when [etag] is set. */
    class Due(val personId: String, val id: String, val etag: String?) {
        override fun toString(): String = "Due($personId, $id)"
    }

    /**
     * The friends' mailboxes to check now: receiving on, the friend still there, on the app's server, not gone, and
     * last checked [CHECK_EVERY_MS] ago or more. [force] ("Jetzt prüfen"): all of them, gone ones too.
     */
    fun due(data: StoredData, state: SyncState, nowMs: Long, force: Boolean = false): List<Due> {
        if (!data.autoUpdates.receive) return emptyList()
        return data.people.filter { !it.isMe }.mapNotNull { person ->
            val m = data.mailboxes[person.id]?.takeIf { it.server == MailboxRef.SERVER } ?: return@mapNotNull null
            val check = state.checks[m.id] ?: MailboxCheck()
            val wanted = force || (!check.gone && nowMs - check.lastCheck >= CHECK_EVERY_MS)
            if (wanted) Due(person.id, m.id, check.etag.takeIf { check.etagSeq == m.lastSeq }) else null
        }
    }

    /** Drops the checks of mailboxes no friend has any more. */
    fun prune(state: SyncState, data: StoredData): SyncState {
        val ids = data.mailboxes.values.mapTo(HashSet()) { it.id }
        return if (state.checks.keys.all { it in ids }) state else state.copy(checks = state.checks.filterKeys { it in ids })
    }

    private fun check(state: SyncState, id: String, f: (MailboxCheck) -> MailboxCheck): SyncState =
        state.copy(checks = state.checks + (id to f(state.checks[id] ?: MailboxCheck())))

    /** 304: nothing new. */
    fun notModified(state: SyncState, id: String, nowMs: Long): SyncState =
        check(state, id) { it.copy(lastCheck = nowMs, missingSince = null, gone = false) }

    /** 404: missing now; gone when it was missing at least [GONE_AFTER_MS] before too. */
    fun missing(state: SyncState, id: String, nowMs: Long): SyncState = check(state, id) {
        val since = it.missingSince ?: nowMs
        it.copy(lastCheck = nowMs, etag = null, missingSince = since, gone = nowMs - since >= GONE_AFTER_MS)
    }

    /**
     * No answer (offline: [busy] false, nothing recorded, so the next foreground tries again) or the server is busy
     * (429/503, [busy]): checked, so it waits [CHECK_EVERY_MS].
     */
    fun failed(state: SyncState, id: String, nowMs: Long, busy: Boolean): SyncState =
        if (!busy) state else check(state, id) { it.copy(lastCheck = nowMs) }

    enum class Outcome {
        /** The friend's plan changed. */
        UPDATED,

        /** Applied, but nothing visible changed (or the subscription changed meanwhile). */
        UNCHANGED,

        /** An older or the same blob than the one applied (the server may not roll a plan back). */
        STALE,

        /** Didn't decrypt, unpad or decode, or isn't this friend's plan: nothing applied. */
        BROKEN,
    }

    class Received(val data: StoredData, val state: SyncState, val outcome: Outcome)

    /**
     * A 200 for [personId]'s mailbox [id]: [payload] is what decrypted and unpadded (null: it didn't), [seq] the blob's.
     * Applied like a share of theirs ([StoreOps.importFriend]: my name for them, colors, favorite, order, rhythms and
     * hiding stay), only when [seq] is newer than the plan shown and the plan is theirs.
     */
    fun received(data: StoredData, state: SyncState, personId: String, id: String, seq: Long, payload: ByteArray?, etag: String?, nowMs: Long): Received {
        val m = data.mailboxes[personId]?.takeIf { it.id == id } ?: return Received(data, state, Outcome.UNCHANGED)
        fun record(broken: Boolean, etagSeq: Long = m.lastSeq) = check(state, id) {
            it.copy(lastCheck = nowMs, etag = if (broken) null else etag, etagSeq = etagSeq, missingSince = null, gone = false, broken = broken)
        }
        if (payload == null) return Received(data, record(true), Outcome.BROKEN)
        // STALE: the ETag of an older blob than mine would only skip that one again; the next newer blob has another.
        if (seq <= m.lastSeq) return Received(data, record(false), Outcome.STALE)
        val plan = (ShareCodec.decode(payload) as? ShareResult.Ok)?.plan
        if (plan == null || plan.personId != personId || plan.mailbox != null) return Received(data, record(true), Outcome.BROKEN)
        val imported = StoreOps.importFriend(data, plan, Instant.ofEpochMilli(nowMs)) as? StoreOps.FriendResult.Imported
            ?: return Received(data, record(true), Outcome.BROKEN)
        // The blob's plan has no mailbox (importFriend would end the subscription): the mailbox stays, now at [seq].
        val next = imported.data.copy(mailboxes = imported.data.mailboxes + (personId to m.copy(lastSeq = seq)))
        val changed = comparable(data, personId) != comparable(next, personId)
        return Received(next, record(false, etagSeq = seq), if (changed) Outcome.UPDATED else Outcome.UNCHANGED)
    }

    /** What a friend's update can visibly change: their shared name and the plan, without import time and export day. */
    private fun comparable(data: StoredData, personId: String): Any? =
        data.person(personId)?.name to data.planOf(personId)?.copy(importedAt = Instant.EPOCH, exportedOn = null)

    // ---- Status -------------------------------------------------------------------------------------------------

    enum class Kind {
        /** No mailbox (a share without updates, an .ics friend) or one on another server. */
        NONE,

        /** Has a mailbox, but receiving is off. */
        OFF,

        /** Not fetched yet. */
        WAITING,
        OK,
        GONE,
        BROKEN,
    }

    /** A friend's update status: [updatedAt] = sender's upload time of the plan shown (ms), [lastCheck] (ms). */
    class Status(val kind: Kind, val updatedAt: Long?, val lastCheck: Long?)

    fun status(data: StoredData, state: SyncState, personId: String): Status {
        val m = data.mailboxes[personId]?.takeIf { it.server == MailboxRef.SERVER } ?: return Status(Kind.NONE, null, null)
        val check = state.checks[m.id]
        val updatedAt = m.lastSeq.takeIf { it > 0 }
        val kind = when {
            !data.autoUpdates.receive -> Kind.OFF
            check?.gone == true -> Kind.GONE
            check?.broken == true -> Kind.BROKEN
            updatedAt == null -> Kind.WAITING
            else -> Kind.OK
        }
        return Status(kind, updatedAt, check?.lastCheck?.takeIf { it > 0 })
    }
}
