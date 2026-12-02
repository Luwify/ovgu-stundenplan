package de.luwify.stundenplanmd.data.sync

import de.luwify.stundenplanmd.core.model.PlanZone
import de.luwify.stundenplanmd.core.store.StoredData
import de.luwify.stundenplanmd.core.sync.AutoUpdate
import de.luwify.stundenplanmd.core.sync.SyncState
import de.luwify.stundenplanmd.core.sync.jvm.MailboxCrypto
import de.luwify.stundenplanmd.data.PlanRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * The automatic plan updates while the app runs (process-wide in `AppContainer`; no background job, like the updater).
 * The rules are `:core` [AutoUpdate]; this does the I/O:
 * - Sending: [DEBOUNCE][AutoUpdate.DEBOUNCE_MS] after any change of the stored data an upload is due when what my share
 *   holds changed ([AutoUpdate.upload] decides); at once when the app goes to the background ([onBackground]) and on
 *   every start/foreground (a missed upload, the 30-day refresh). Failed uploads back off (1 min .. 1 h) and retry.
 * - Receiving: friends' mailboxes on every foreground, each at most every 30 min ([AutoUpdate.due]); [checkNow] forces.
 * - Mailboxes I turned off or replaced are deleted on the server ([deleteRetired]).
 * Nothing here runs while both switches are off: no request at all.
 */
class AutoSync(
    private val plans: PlanRepository,
    private val store: SyncStore,
    private val http: MailboxApi,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // Nothing here may take the app down: a failure ends that one step (the next foreground tries again).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> })
    private val _state = MutableStateFlow(SyncState())

    /** Device-local: last checks, gone/broken mailboxes, upload back-off. */
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val _checking = MutableStateFlow(false)

    /** A check of friends' mailboxes runs ("Jetzt prüfen" shows progress). */
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private val stateLock = Mutex()
    private val sendLock = Mutex()
    private val fetchLock = Mutex()
    private var pending: Job? = null
    private var started = false
    private val ready = CompletableDeferred<Unit>()

    /** Once per process: loads the state and watches the stored data for changes to upload. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            _state.value = withContext(Dispatchers.IO) { store.read() }
            plans.load()
            ready.complete(Unit)
            plans.data.filterNotNull().distinctUntilChanged().collect { data ->
                if (data.autoUpdates.send || AutoUpdate.toDelete(data).isNotEmpty()) schedule(AutoUpdate.DEBOUNCE_MS)
            }
        }
    }

    /** The app came to the foreground: send what is due, check friends' mailboxes that are due. */
    fun onForeground() {
        scope.launch {
            sendNow()
            fetchNow(force = false)
        }
    }

    /** The app went to the background: don't wait for the debounce. */
    fun onBackground() {
        pending?.cancel()
        scope.launch { sendNow() }
    }

    /** "Jetzt prüfen": every friend's mailbox ([personId] only that friend's), gone ones too. */
    fun checkNow(personId: String? = null) {
        scope.launch { fetchNow(force = true, only = personId) }
    }

    /** Sends after [delayMs]; a later call replaces the wait. Only the wait is cancelled, never a running upload. */
    private fun schedule(delayMs: Long) {
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            scope.launch { sendNow() }
        }
    }

    // ---- Sending ------------------------------------------------------------------------------------------------

    /** Turns sending on: a new mailbox (unless there is one) and its first upload at once. */
    suspend fun enableSending() {
        val m = MailboxCrypto.newMailbox()
        plans.edit { AutoUpdate.enableSending(it, m.token, m.id, m.key) }
        sendNow(force = true)
    }

    /** Turns sending off: the mailbox is forgotten here and deleted on the server (now, or when back online). */
    suspend fun disableSending() {
        plans.edit { AutoUpdate.disableSending(it) }
        sendNow()
    }

    /** "Zugang zurücksetzen": a new mailbox and key; the old mailbox is deleted. */
    suspend fun resetAccess() {
        val m = MailboxCrypto.newMailbox()
        plans.edit { AutoUpdate.resetAccess(it, m.token, m.id, m.key) }
        sendNow(force = true)
    }

    /** Uploads my share if it is due, then deletes retired mailboxes. One at a time (KV: one write per second per key). */
    suspend fun sendNow(force: Boolean = false) = sendLock.withLock {
        ready.await()
        plans.data.value?.let { guarded { upload(it, force) } }
        plans.data.value?.let { deleteRetired(it) }
    }

    /** Runs [step]; an unexpected error skips it instead of failing the caller (cancellation still propagates). */
    private suspend fun guarded(step: suspend () -> Unit) {
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Skipped; nothing is recorded, so the next run tries it again.
        }
    }

    private suspend fun upload(data: StoredData, force: Boolean) {
        val at = now()
        val up = AutoUpdate.upload(data, _state.value, LocalDate.now(PlanZone), at, force) ?: return
        val blob = withContext(Dispatchers.Default) { MailboxCrypto.sealBlob(up.id, up.key, up.seq, up.payload) }
        when (http.put(up.idText, up.token, blob)) {
            MailboxHttp.Write.OK -> {
                plans.edit { AutoUpdate.uploaded(it, up, now()) }
                updateState { AutoUpdate.uploadSucceeded(it) }
            }
            // Offline: no back-off; the next change, foreground or background tries again.
            MailboxHttp.Write.OFFLINE -> Unit
            // Deleted (reset or turned off on another device with the same keys): sending goes off, the page says why.
            MailboxHttp.Write.GONE -> {
                plans.edit { AutoUpdate.mailboxDeleted(it, up.idText) }
                updateState { AutoUpdate.uploadGone(it) }
            }
            MailboxHttp.Write.BUSY, MailboxHttp.Write.REJECTED -> {
                val next = updateState { AutoUpdate.uploadFailed(it, at) }
                schedule(AutoUpdate.backoff(next.uploadFailures))
            }
        }
    }

    private suspend fun deleteRetired(data: StoredData) {
        for (r in AutoUpdate.toDelete(data)) guarded {
            val done = when (http.delete(r.id, r.token)) {
                // REJECTED: the token doesn't fit (can't happen for my own); retrying would never help.
                MailboxHttp.Write.OK, MailboxHttp.Write.REJECTED, MailboxHttp.Write.GONE -> true
                MailboxHttp.Write.BUSY, MailboxHttp.Write.OFFLINE -> false
            }
            if (done) plans.edit { AutoUpdate.retiredDone(it, r.id) }
        }
    }

    // ---- Receiving ----------------------------------------------------------------------------------------------

    /** Checks the friends' mailboxes that are due ([force]: all; [only]: that friend's). */
    suspend fun fetchNow(force: Boolean, only: String? = null) = fetchLock.withLock {
        ready.await()
        val start = plans.data.value ?: return@withLock
        val due = AutoUpdate.due(start, _state.value, now(), force).filter { only == null || it.personId == only }
        if (due.isEmpty()) return@withLock
        _checking.value = true
        try {
            for (d in due) guarded {
                val ref = start.mailboxes[d.personId]?.takeIf { it.id == d.id }?.ref() ?: return@guarded
                when (val r = http.fetch(d.id, d.etag)) {
                    is MailboxHttp.Fetch.Blob -> {
                        val opened = withContext(Dispatchers.Default) { MailboxCrypto.openBlob(ref.id, ref.key, r.bytes) }
                        var received: AutoUpdate.Received? = null
                        // Applied to the stored data as it is now (under the repository's lock), like a re-import.
                        plans.edit { current ->
                            AutoUpdate.received(current, _state.value, d.personId, d.id, opened?.seq ?: 0, opened?.payload, r.etag, now())
                                .also { received = it }.data
                        }
                        received?.state?.checks?.get(d.id)?.let { check -> updateState { it.copy(checks = it.checks + (d.id to check)) } }
                    }
                    MailboxHttp.Fetch.NotModified -> updateState { AutoUpdate.notModified(it, d.id, now()) }
                    MailboxHttp.Fetch.Missing -> updateState { AutoUpdate.missing(it, d.id, now()) }
                    is MailboxHttp.Fetch.Failed -> updateState { AutoUpdate.failed(it, d.id, now(), r.busy) }
                }
            }
            plans.data.value?.let { data -> updateState { AutoUpdate.prune(it, data) } }
        } finally {
            _checking.value = false
        }
    }

    private suspend fun updateState(f: (SyncState) -> SyncState): SyncState = stateLock.withLock {
        val next = f(_state.value)
        if (next != _state.value) {
            _state.value = next
            withContext(Dispatchers.IO) { runCatching { store.write(next) } }
        }
        next
    }
}
