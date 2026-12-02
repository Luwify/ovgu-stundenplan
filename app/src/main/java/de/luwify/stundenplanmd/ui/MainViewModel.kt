package de.luwify.stundenplanmd.ui

import de.luwify.stundenplanmd.data.toChoice
import de.luwify.stundenplanmd.core.store.StoredData
import de.luwify.stundenplanmd.core.store.MyShare
import de.luwify.stundenplanmd.core.store.UpdatesBackup
import de.luwify.stundenplanmd.core.store.DisplayBackup

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.luwify.stundenplanmd.StundenplanApp
import de.luwify.stundenplanmd.core.model.Course
import de.luwify.stundenplanmd.core.model.CourseSetting
import de.luwify.stundenplanmd.core.model.Hidden
import de.luwify.stundenplanmd.core.schedule.Hiding
import de.luwify.stundenplanmd.core.model.Subject
import de.luwify.stundenplanmd.core.model.Subjects
import de.luwify.stundenplanmd.core.schedule.Schedule
import de.luwify.stundenplanmd.core.schedule.Occurrence
import de.luwify.stundenplanmd.core.schedule.OccurrenceKey
import de.luwify.stundenplanmd.core.schedule.Timed
import de.luwify.stundenplanmd.core.schedule.Together
import de.luwify.stundenplanmd.core.schedule.DayPlan
import de.luwify.stundenplanmd.core.schedule.FreeGap
import de.luwify.stundenplanmd.core.schedule.FreeGaps
import de.luwify.stundenplanmd.core.schedule.OccurrenceRef
import de.luwify.stundenplanmd.core.schedule.OccurrenceValues
import de.luwify.stundenplanmd.core.schedule.Personal
import de.luwify.stundenplanmd.core.schedule.PersonalChanges
import de.luwify.stundenplanmd.core.schedule.ManualCourses
import de.luwify.stundenplanmd.core.model.ManualCourse
import de.luwify.stundenplanmd.core.model.WeekRhythm
import de.luwify.stundenplanmd.core.model.PersonalChange
import de.luwify.stundenplanmd.data.Backup
import de.luwify.stundenplanmd.AppLanguage
import de.luwify.stundenplanmd.data.BackupCodec
import de.luwify.stundenplanmd.data.BackupResult
import de.luwify.stundenplanmd.data.StoreRead
import de.luwify.stundenplanmd.data.IcsSource
import de.luwify.stundenplanmd.data.ImportOutcome
import de.luwify.stundenplanmd.core.store.IcsEntry
import de.luwify.stundenplanmd.core.store.StoreEdits
import de.luwify.stundenplanmd.data.IcsParse
import de.luwify.stundenplanmd.core.store.IcsRoute
import de.luwify.stundenplanmd.core.store.ImportRouting
import de.luwify.stundenplanmd.data.parseIcs
import de.luwify.stundenplanmd.core.schedule.AddedCourses
import de.luwify.stundenplanmd.core.schedule.FriendCourses
import de.luwify.stundenplanmd.core.schedule.Groups
import de.luwify.stundenplanmd.data.FriendImport
import de.luwify.stundenplanmd.core.model.PlanZone
import de.luwify.stundenplanmd.ui.theme.SubjectColors
import java.io.File
import java.time.LocalDate
import de.luwify.stundenplanmd.core.model.Person
import de.luwify.stundenplanmd.core.model.Plan
import de.luwify.stundenplanmd.core.share.Base45
import de.luwify.stundenplanmd.core.share.Forwarding
import de.luwify.stundenplanmd.core.share.ShareCodec
import de.luwify.stundenplanmd.core.share.ShareResult
import de.luwify.stundenplanmd.core.share.SharedPlan
import de.luwify.stundenplanmd.core.sync.AutoUpdate
import de.luwify.stundenplanmd.core.sync.MailboxRef
import de.luwify.stundenplanmd.data.settings.CustomThemeSpec
import de.luwify.stundenplanmd.data.settings.ThemeChoice
import de.luwify.stundenplanmd.data.settings.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** A plan (mine or a friend's) as the UI needs it. */
data class PlanUi(
    val person: Person,
    val schedule: Schedule,
    val subjects: List<Subject>,
    /** Course key -> subject. */
    val subjectOf: Map<String, Subject>,
    val importedAt: java.time.Instant?,
    /** The course settings shown (for a friend: my overrides, mine for shared courses, theirs). */
    val settings: Map<String, CourseSetting>,
    /** "Stand": my last import, or the day a friend imported their .ics. */
    val planDate: LocalDate?,
    /** Friend's plan: the day they shared it. */
    val exportedOn: LocalDate? = null,
    /** Occurrences attended together with others: their person ids ([StoredData.ME] = me). */
    val together: Map<OccurrenceKey, List<String>> = emptyMap(),
    /** Display names of friends by id. */
    val names: Map<String, String> = emptyMap(),
    /** Ids of my favorite friends. */
    val favorites: Set<String> = emptySet(),
    /** Rhythms I set by hand in this plan (appointment UID -> rhythm). */
    val rhythms: Map<String, WeekRhythm> = emptyMap(),
    /** My plan: appointment UIDs of the LSF courses added from another .ics. */
    val addedUids: Set<String> = emptySet(),
    /** Friend's plan shared by an older version; some dates after New Year may differ ([Plan.legacyShare]). */
    val legacyShare: Boolean = false,
    /** What I hid in this plan. */
    val hidden: List<Hidden> = emptyList(),
    /** Everyone else's schedule (in my plan: friends; in a friend's: me and the other friends), for free time together. */
    val others: List<Pair<String, Schedule>> = emptyList(),
) {
    val isEmpty: Boolean get() = schedule.events.isEmpty()
    val isMe: Boolean get() = person.isMe

    /** Who else attends [item] (person ids); empty for cancellations. */
    fun togetherWith(item: Timed): List<String> = (item as? Occurrence)?.let { together[OccurrenceKey.of(it)] }.orEmpty()

    /** At least one favorite friend attends [item]: the together icon turns red. */
    fun withFavorite(item: Timed): Boolean = togetherWith(item).any { it in favorites }

    /** Who is free together with me in each break of [day] ([FreeGaps.together]). */
    fun freeTogether(day: DayPlan): Map<FreeGap, List<String>> =
        if (day.gaps.isEmpty()) emptyMap() else FreeGaps.together(day.gaps, others.map { (id, s) -> id to s.day(day.date).gaps })

    companion object {
        /** Me and every friend, in drawer order (my plan first); each schedule is expanded once. */
        fun all(data: StoredData): List<PlanUi> {
            val schedules = data.plans.associate { it.personId to data.schedule(it) } + (StoredData.ME to data.mySchedule())
            val ids = listOf(StoredData.ME) + data.friends.map { it.id }
            return ids.map { of(data, it, schedules) }
        }

        fun of(data: StoredData, personId: String, schedules: Map<String, Schedule> = emptyMap()): PlanUi {
            val person = data.person(personId) ?: Person(StoredData.ME, "", isMe = true)
            val plan = data.planOf(person.id)
            val events = data.eventsOf(person.id)
            val settings = data.settingsOf(person.id, events)
            val subjects = Subjects.build(events, settings)
            val schedule = schedules[person.id] ?: if (person.isMe) data.mySchedule() else plan?.let(data::schedule) ?: Schedule(events, hiding = data.hidingOf(person.id, events))
            // In my plan: friends. In a friend's: me and the other friends.
            val others = data.people.filter { it.id != person.id }
                .mapNotNull { p -> (schedules[p.id] ?: data.planOf(p.id)?.let(data::schedule))?.let { p.id to it } }
            return PlanUi(
                person = person,
                schedule = schedule,
                subjects = subjects,
                subjectOf = subjects.flatMap { s -> s.courses.map { it.key to s } }.toMap(),
                importedAt = plan?.importedAt,
                settings = settings,
                planDate = if (person.isMe) plan?.importedAt?.atZone(PlanZone)?.toLocalDate() else plan?.planDate,
                exportedOn = plan?.exportedOn,
                together = Together.of(schedule, others),
                names = data.friends.associate { it.id to it.displayName },
                favorites = data.friends.filter { it.favorite }.map { it.id }.toSet(),
                rhythms = data.rhythmsOf(person.id),
                addedUids = if (person.isMe) data.addedUids else emptySet(),
                legacyShare = !person.isMe && plan?.legacyShare == true,
                hidden = data.hiddenOf(person.id),
                others = others,
            )
        }
    }
}

/** My QR code's text; [omitsDetails]: the file share has more (notes, ...). */
/** A plan's QR content (share format 4): [text] for one code, [payload] for the animated frames. */
class MyQr(val text: String, val payload: ByteArray)

/** A friend in the drawer: name, "Stand" and their schedule for the now-line. */
data class FriendEntry(val person: Person, val planDate: LocalDate?, val schedule: Schedule)

sealed interface UiMessage {
    /** [droppedAdded]: added courses the new plan has itself (removed from the added ones). */
    data class Imported(val events: Int, val previous: StoredData, val droppedAdded: Int = 0) : UiMessage

    /** Appointments of an .ics added to my plan; [duplicates]: the ones my plan already has (named in the notice). */
    data class CoursesAdded(val added: Int, val updated: Int, val duplicates: List<de.luwify.stundenplanmd.core.model.Event>, val previous: StoredData) : UiMessage
    data class AddedRemoved(val title: String, val previous: StoredData) : UiMessage
    data class AddedFromFriend(val title: String, val previous: StoredData) : UiMessage
    data object ImportFailed : UiMessage
    data object NotACalendar : UiMessage
    data object NoEvents : UiMessage

    /** The stored plan could not be read; the file was set aside as [keptAs]. */
    data class DataUnreadable(val keptAs: String?) : UiMessage
    data object BackupExported : UiMessage
    data object BackupFailed : UiMessage
    data object BackupNotABackup : UiMessage
    data object BackupTooNew : UiMessage
    data class BackupRestored(val previous: Snapshot) : UiMessage
    data class FriendImported(val name: String, val replaced: Boolean, val previous: StoredData) : UiMessage
    data object ShareOwn : UiMessage
    data class FriendDeleted(val name: String, val previous: StoredData) : UiMessage
    data object NoPlanToShare : UiMessage
    data object ShareFailed : UiMessage
    data object ShareTooNew : UiMessage
    data object ShareBroken : UiMessage

    /** A date cancelled for me ([cancelled]) or back again; undo restores [previous]. */
    /** Something hidden ([what] names it); undo restores [previous]. */
    data class Hid(val what: String, val previous: StoredData) : UiMessage
    data class ManualDeleted(val title: String, val previous: StoredData) : UiMessage
    data class CancelledForMe(val title: String, val date: LocalDate, val cancelled: Boolean, val previous: List<PersonalChange>) : UiMessage
}

/** An .ics read and waiting for the user's choice ([route]); counts are courses. */
data class PendingIcs(
    val text: String,
    val events: List<de.luwify.stundenplanmd.core.model.Event>,
    val source: String?,
    val route: IcsRoute,
    val currentCourses: Int,
    val incomingCourses: Int,
    val icsFriends: List<Person>,
)

/** A friend's plan read from a file or QR code, waiting for the user's confirmation. */
/**
 * A share waiting for confirmation. [offerReceive]: it carries a mailbox while receiving is off (the dialog offers to turn
 * it on); [updating]: it carries one and receiving is on (it will update itself); [effect]: what it does to the friend's
 * automatic updates (the dialog warns when they end or come from another mailbox than before).
 */
data class PendingFriend(
    val plan: SharedPlan,
    val existing: Person?,
    val existingPlan: Plan?,
    val offerReceive: Boolean = false,
    val updating: Boolean = false,
    val effect: AutoUpdate.ImportEffect = AutoUpdate.ImportEffect.NONE,
)

/** The automatic updates as the settings page shows them. */
data class AutoUpdatesUi(
    val send: Boolean,
    val receive: Boolean,
    /** Sending needs my share name (as any share). */
    val canSend: Boolean,
    /** My mailbox got its first upload (shares carry it). */
    val claimed: Boolean,
    /** Last upload (ms), null = none yet. */
    val uploadedAt: Long?,
    /** Failed uploads since the last good one. */
    val uploadFailures: Int,
    /** Friends whose plans can update themselves. */
    val friendsWithUpdates: Int,
    /** The server deleted my mailbox meanwhile (410): sending went off by itself. */
    val stopped: Boolean = false,
)

/** Everything a backup import replaces, kept for undo. */
data class Snapshot(
    val data: StoredData,
    val ics: String?,
    val theme: ThemeChoice,
    val language: AppLanguage? = null,
    val updates: de.luwify.stundenplanmd.core.store.UpdatesBackup? = null,
    val display: de.luwify.stundenplanmd.core.store.DisplayBackup? = null,
)

/** A backup file read and waiting for the user's confirmation. */
data class PendingBackup(val backup: Backup)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as StundenplanApp).container
    private val repo = container.plans
    val updates = container.updates
    private val customDraft = MutableStateFlow<CustomThemeSpec?>(null)

    /** Null until DataStore answered: the activity draws nothing until then, so there is no theme flash. */
    val theme: StateFlow<ThemeChoice?> = combine(container.theme.themeMode, container.theme.customTheme, customDraft) { mode, custom, draft ->
        ThemeChoice(mode, draft ?: custom)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val fitLandscape: StateFlow<Boolean> = container.theme.fitLandscape.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** Share screen: one code or animated, as last chosen; null = by size ([ShareQr.autoMode]). */
    val qrMode: StateFlow<QrMode?> = container.theme.qrMode.map { QrMode.fromKey(it) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setQrMode(mode: QrMode) {
        viewModelScope.launch { container.theme.setQrMode(mode.key) }
    }

    /** The user's choice for the Mensa MD banner; null = none yet. */
    val mensaBannerHidden: StateFlow<Boolean?> = container.theme.mensaBannerHidden.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val companion get() = container.companion

    fun setMensaBannerHidden(hidden: Boolean?) {
        viewModelScope.launch { container.theme.setMensaBannerHidden(hidden) }
    }

    fun setFitLandscape(on: Boolean) {
        viewModelScope.launch { container.theme.setFitLandscape(on) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { container.theme.setThemeMode(mode) }
    }

    /**
     * Changes the custom theme. [commit] false (slider moving) only updates the live preview; true saves it. The
     * draft is dropped only after the save, so the theme never jumps back for a frame.
     */
    fun setCustomTheme(spec: CustomThemeSpec, commit: Boolean = true) {
        customDraft.value = spec
        if (commit) {
            viewModelScope.launch {
                container.theme.setCustomTheme(spec)
                if (customDraft.value == spec) customDraft.value = null
            }
        }
    }

    /** Whose plan is shown: [StoredData.ME] or a friend's id. */
    private val _selected = MutableStateFlow(StoredData.ME)
    val selected: StateFlow<String> = _selected

    fun select(personId: String) {
        _selected.value = personId
    }

    /** Every plan in drawer order (mine first): the pages of the vertical pager. Empty while loading. */
    val pages: StateFlow<List<PlanUi>> = repo.data.filterNotNull().map { PlanUi.all(it) }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The plan shown (mine or the selected friend's; mine again when that friend is gone). Null while loading. */
    val plan: StateFlow<PlanUi?> = combine(pages, _selected) { pages, id ->
        pages.firstOrNull { it.person.id == id } ?: pages.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** My plan, for settings and backup. Null while loading. */
    val myPlan: StateFlow<PlanUi?> = pages.map { it.firstOrNull() }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val friends: StateFlow<List<FriendEntry>> = repo.data.filterNotNull().map { data ->
        data.friends.map { p -> data.planOf(p.id).let { FriendEntry(p, it?.planDate, it?.let(data::schedule) ?: Schedule(emptyList())) } }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Wall-clock time, updated at every full minute (now line, Today list). */
    val now: StateFlow<LocalDateTime> = flow {
        while (true) {
            val t = LocalDateTime.now()
            emit(t)
            delay(ChronoUnit.MILLIS.between(t, t.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)).coerceAtLeast(1))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LocalDateTime.now())

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private val _pendingBackup = MutableStateFlow<PendingBackup?>(null)
    val pendingBackup: StateFlow<PendingBackup?> = _pendingBackup

    init {
        viewModelScope.launch {
            container.theme.migrate()
            (repo.load() as? StoreRead.Unreadable)?.let { _messages.send(UiMessage.DataUnreadable(it.keptAs)) }
        }
    }

    /** Writes everything (plan, raw .ics, settings, theme) as one backup file to [uri]. */
    fun exportBackup(uri: Uri) {
        viewModelScope.launch {
            val ok = runCatching {
                val data = repo.data.value ?: error("not loaded")
                val language = AppLanguage.key(AppLanguage.current(getApplication()))
                val text = BackupCodec.encode(data, repo.readIcs(), theme.value ?: ThemeChoice(ThemeMode.SYSTEM), language, updates.backupState(), DisplayBackup(fitLandscape.value, mensaBannerHidden.value))
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.encodeToByteArray()) }
                }
            }.isSuccess
            _messages.send(if (ok) UiMessage.BackupExported else UiMessage.BackupFailed)
        }
    }

    /** Reads a backup file; the user confirms before anything is replaced. */
    fun readBackup(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } }.getOrNull()
            }
            when (val r = text?.let(BackupCodec::decode)) {
                null -> _messages.send(UiMessage.BackupFailed)
                is BackupResult.Ok -> _pendingBackup.value = PendingBackup(r.backup)
                BackupResult.NotABackup -> _messages.send(UiMessage.BackupNotABackup)
                BackupResult.TooNew -> _messages.send(UiMessage.BackupTooNew)
                is BackupResult.Broken -> _messages.send(UiMessage.BackupFailed)
            }
        }
    }

    fun cancelBackup() {
        _pendingBackup.value = null
    }

    fun confirmBackup() {
        val backup = _pendingBackup.value?.backup ?: return
        _pendingBackup.value = null
        viewModelScope.launch {
            val app = getApplication<Application>()
            val before = Snapshot(
                repo.data.value ?: StoredData(), repo.readIcs(), theme.value ?: ThemeChoice(ThemeMode.SYSTEM), AppLanguage.current(app),
                updates.backupState(), DisplayBackup(fitLandscape.value, mensaBannerHidden.value),
            )
            runCatching {
                repo.replaceAll(backup.data, backup.ics)
                container.theme.restore(backup.theme.toChoice())
                backup.updates?.let { updates.restore(it) }
                backup.display?.let { setDisplay(it) }
            }.onSuccess {
                _messages.send(UiMessage.BackupRestored(before))
                // Last: a different language recreates the activity (the restored data is saved by then).
                AppLanguage.fromKey(backup.language)?.let(::applyLanguage)
            }.onFailure { _messages.send(UiMessage.BackupFailed) }
        }
    }

    fun undoBackup(previous: Snapshot) {
        viewModelScope.launch {
            repo.replaceAll(previous.data, previous.ics)
            container.theme.restore(previous.theme)
            previous.updates?.let { updates.restore(it) }
            previous.display?.let {
                setDisplay(it)
                // A snapshot is made from the current state: no value there means "never chosen".
                container.theme.setMensaBannerHidden(it.mensaBannerHidden)
            }
            previous.language?.let(::applyLanguage)
        }
    }

    private suspend fun setDisplay(display: DisplayBackup) {
        container.theme.setFitLandscape(display.fitLandscape)
        display.mensaBannerHidden?.let { container.theme.setMensaBannerHidden(it) }
    }

    /** Sets the app language if it differs; before Android 13 the screen recreates the activity (see [recreate]). */
    private fun applyLanguage(language: AppLanguage) {
        val app = getApplication<Application>()
        if (AppLanguage.current(app) == language) return
        AppLanguage.set(app, language)
        if (android.os.Build.VERSION.SDK_INT < 33) _recreate.value = true
    }

    private val _recreate = MutableStateFlow(false)

    /** API < 33: the activity must be recreated to show a restored language; the screen resets this. */
    val recreate: StateFlow<Boolean> = _recreate

    fun recreated() {
        _recreate.value = false
    }

    private val _pendingFriend = MutableStateFlow<PendingFriend?>(null)
    val pendingFriend: StateFlow<PendingFriend?> = _pendingFriend

    /** A file opened with or shared to the app, or picked in the drawer: a friend's plan (SPMD) or an .ics (asks what to do). */
    fun import(uri: Uri) = importFrom(uri, IcsEntry.ELSEWHERE)

    /** The import in the settings (and the empty plan): an .ics replaces my plan (asks first if it looks like a part of it). */
    fun importOwn(uri: Uri) = importFrom(uri, IcsEntry.SETTINGS)

    private val _pendingIcs = MutableStateFlow<PendingIcs?>(null)
    val pendingIcs: StateFlow<PendingIcs?> = _pendingIcs

    private fun importFrom(uri: Uri, entry: IcsEntry) {
        viewModelScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val bytes = withContext(Dispatchers.IO) { IcsSource.readBytes(resolver, uri) }
            if (bytes == null) {
                _messages.send(UiMessage.ImportFailed)
                return@launch
            }
            if (ShareCodec.looksLikeShare(bytes)) {
                receiveShare(withContext(Dispatchers.Default) { ShareCodec.parse(bytes) })
                return@launch
            }
            val text = withContext(Dispatchers.Default) { IcsSource.text(bytes) }
            repo.load()
            val result = when (val p = runCatching { parseIcs(text) }.getOrNull()) {
                is IcsParse.Ok -> p.result
                IcsParse.NotACalendar -> return@launch _messages.send(UiMessage.NotACalendar)
                IcsParse.NoEvents -> return@launch _messages.send(UiMessage.NoEvents)
                null -> return@launch _messages.send(UiMessage.ImportFailed)
            }
            val data = repo.data.value ?: StoredData()
            when (val route = ImportRouting.route(entry, data, result.events)) {
                IcsRoute.ReplaceMine -> replaceMine(text)
                else -> _pendingIcs.value = PendingIcs(
                    text, result.events, result.source, route,
                    currentCourses = AddedCourses.courseCount(data.myPlan?.events.orEmpty()),
                    incomingCourses = AddedCourses.courseCount(result.events),
                    icsFriends = ImportRouting.icsFriends(data),
                )
            }
        }
    }

    private suspend fun replaceMine(text: String) {
        _messages.send(
            runCatching { repo.importIcs(text) }.fold(
                onSuccess = { r ->
                    when (r) {
                        is ImportOutcome.Imported -> UiMessage.Imported(r.events, r.previous, r.droppedAdded)
                        ImportOutcome.NotACalendar -> UiMessage.NotACalendar
                        ImportOutcome.NoEvents -> UiMessage.NoEvents
                    }
                },
                onFailure = { UiMessage.ImportFailed },
            ),
        )
    }

    fun cancelIcs() {
        _pendingIcs.value = null
    }

    /** "Plan ersetzen" (settings), or "Als meinen Plan importieren" while I have none. */
    fun icsReplaceMine() {
        val p = _pendingIcs.value ?: return
        _pendingIcs.value = null
        viewModelScope.launch { replaceMine(p.text) }
    }

    /** "Kurse zu meinem Plan hinzufügen". */
    fun icsAddCourses() {
        val p = _pendingIcs.value ?: return
        _pendingIcs.value = null
        viewModelScope.launch {
            val msg = runCatching { repo.addCourses(p.events) }.fold(
                onSuccess = { UiMessage.CoursesAdded(it.added, it.updated, it.duplicates, it.previous) },
                onFailure = { UiMessage.ImportFailed },
            )
            _messages.send(msg)
        }
    }

    /** "Als Freund hinzufügen": a new friend named [name], or an update of the .ics friend [existingId]. */
    fun icsAddFriend(name: String, existingId: String?) {
        val p = _pendingIcs.value ?: return
        _pendingIcs.value = null
        viewModelScope.launch {
            val msg = runCatching { repo.importIcsFriend(p.events, p.source, name, existingId, LocalDate.now(PlanZone)) }.fold(
                onSuccess = { UiMessage.FriendImported(it.person.displayName, it.replaced, it.previous) },
                onFailure = { UiMessage.ImportFailed },
            )
            _messages.send(msg)
        }
    }

    /** Removes the added group [item] belongs to from my plan; other groups of the course stay (undo in the snackbar). */
    fun removeAdded(item: Timed, title: String) {
        val schedule = myPlan.value?.schedule ?: return
        viewModelScope.launch {
            val previous = repo.removeAdded(Groups.of(schedule, item)) ?: return@launch
            _messages.send(UiMessage.AddedRemoved(title, previous))
        }
    }

    /** "Zu meinem Plan" in a friend's sheet: whether [item]'s group is in my plan already; null in my plan. */
    fun friendCourseState(personId: String, item: Timed): FriendCourses.State? {
        val data = repo.data.value ?: return null
        if (personId == StoredData.ME) return null
        val group = FriendCourses.group(data.planOf(personId)?.events.orEmpty(), item)
        return FriendCourses.state(group, data.myPlan?.events.orEmpty(), data.addedEvents, data.manualCourses)
    }

    /** Copies the group of the friend's [item] into my plan ([FriendCourses]); [color] = as shown in their plan (undo in the snackbar). */
    fun addFromFriend(personId: String, item: Timed, color: Int) {
        viewModelScope.launch {
            val data = repo.data.value ?: return@launch
            val group = FriendCourses.group(data.planOf(personId)?.events.orEmpty(), item)
            val previous = repo.addFromFriend(group, color) ?: return@launch
            _messages.send(UiMessage.AddedFromFriend(item.event.title, previous))
        }
    }

    /** Removes the group of the friend's [item] from my added courses again (undo in the snackbar). */
    fun removeFriendGroup(personId: String, item: Timed) {
        viewModelScope.launch {
            val data = repo.data.value ?: return@launch
            val group = FriendCourses.group(data.planOf(personId)?.events.orEmpty(), item).mapTo(HashSet()) { it.uid }
            val mine = myPlan.value?.schedule?.let { Groups.of(it, item) }.orEmpty()
            val previous = repo.removeAdded(group + mine) ?: return@launch
            _messages.send(UiMessage.AddedRemoved(item.event.title, previous))
        }
    }

    /** Removes every added appointment of [course] (all its groups) from my plan, from the subject editor (undo in the snackbar). */
    fun removeAddedCourse(course: Course) {
        viewModelScope.launch {
            val previous = repo.removeAdded(course.events.mapTo(HashSet()) { it.uid }) ?: return@launch
            _messages.send(UiMessage.AddedRemoved(course.title, previous))
        }
    }

    /** A scanned QR text. */
    fun importScanned(text: String) {
        viewModelScope.launch { receiveShare(withContext(Dispatchers.Default) { ShareCodec.parse(text) }) }
    }

    private suspend fun receiveShare(result: ShareResult) {
        repo.load()
        val data = repo.data.value ?: StoredData()
        when (result) {
            is ShareResult.Ok -> if (result.plan.personId == data.share.id) {
                _messages.send(UiMessage.ShareOwn)
            } else {
                val ours = result.plan.mailbox?.server == MailboxRef.SERVER
                _pendingFriend.value = PendingFriend(
                    result.plan, data.person(result.plan.personId), data.planOf(result.plan.personId),
                    offerReceive = ours && !data.autoUpdates.receive,
                    updating = ours && data.autoUpdates.receive,
                    effect = AutoUpdate.importEffect(data, result.plan),
                )
            }
            ShareResult.TooNew -> _messages.send(UiMessage.ShareTooNew)
            ShareResult.NotAShare, is ShareResult.Broken -> _messages.send(UiMessage.ShareBroken)
        }
    }

    fun cancelFriend() {
        _pendingFriend.value = null
    }

    /** [receive]: the dialog's "Automatische Updates empfangen" was ticked. */
    fun confirmFriend(receive: Boolean = false) {
        val pending = _pendingFriend.value ?: return
        _pendingFriend.value = null
        viewModelScope.launch {
            if (receive) repo.edit { AutoUpdate.setReceive(it, true) }
            val msg = runCatching { repo.importFriend(pending.plan) }.fold(
                onSuccess = { r ->
                    when (r) {
                        is FriendImport.Imported -> UiMessage.FriendImported(r.person.displayName, r.replaced, r.previous)
                        FriendImport.Own -> UiMessage.ShareOwn
                    }
                },
                onFailure = { UiMessage.ImportFailed },
            )
            _messages.send(msg)
        }
    }

    val sync get() = container.sync

    val autoUpdates: StateFlow<AutoUpdatesUi?> = combine(repo.data.filterNotNull(), container.sync.state) { data, state ->
        val m = data.share.mailbox
        AutoUpdatesUi(
            send = data.autoUpdates.send,
            receive = data.autoUpdates.receive,
            canSend = AutoUpdate.canSend(data),
            claimed = m?.claimed == true,
            uploadedAt = m?.uploadedAt,
            uploadFailures = state.uploadFailures,
            friendsWithUpdates = data.people.count { !it.isMe && data.mailboxes[it.id]?.server == MailboxRef.SERVER },
            stopped = state.sendStopped,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** A friend's update status (drawer, details dialog). */
    val updateStatus: StateFlow<Map<String, AutoUpdate.Status>> = combine(repo.data.filterNotNull(), container.sync.state) { data, state ->
        data.people.filter { !it.isMe }.associate { it.id to AutoUpdate.status(data, state, it.id) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val checkingUpdates: StateFlow<Boolean> get() = container.sync.checking

    /** Whether my shares can carry my mailbox now (the share screens show the switch). */
    fun canShareUpdates(): Boolean = repo.data.value?.let(AutoUpdate::shareable) == true

    fun setSendUpdates(on: Boolean) {
        viewModelScope.launch { if (on) container.sync.enableSending() else container.sync.disableSending() }
    }

    fun setReceiveUpdates(on: Boolean) {
        viewModelScope.launch {
            repo.edit { AutoUpdate.setReceive(it, on) }
            if (on) container.sync.fetchNow(force = true)
        }
    }

    fun resetUpdateAccess() {
        viewModelScope.launch { container.sync.resetAccess() }
    }

    fun checkUpdatesNow(personId: String? = null) = container.sync.checkNow(personId)

    /** My share identity (id made on first share); the name is asked before the first share. */
    val myShare: StateFlow<MyShare> = repo.data.filterNotNull().map { it.share }.stateIn(viewModelScope, SharingStarted.Eagerly, MyShare())

    suspend fun setShareName(name: String) {
        repo.shareIdentity(name)
    }

    /** My plan as shared: events, and short names and colors of every course as shown (automatic ones resolved). */
    suspend fun mySharedPlan(withUpdates: Boolean = false): SharedPlan? {
        // A share with my mailbox: upload a pending change first, so the friend's first check doesn't fetch an older
        // plan than the share holds (best effort; offline the share still works and the next upload follows).
        if (withUpdates) kotlinx.coroutines.withTimeoutOrNull(3_000) { container.sync.sendNow() }
        val identity = repo.shareIdentity()
        val data = repo.data.value ?: return null
        return withContext(Dispatchers.Default) {
            de.luwify.stundenplanmd.core.store.StoreOps.mySharedPlan(data, identity, LocalDate.now(PlanZone), java.time.Instant.now())
                // My mailbox only when the share asks for it ("mit automatischen Updates") and sending is on.
                ?.let { if (withUpdates) AutoUpdate.forShare(data, it) else it }
        }
    }

    /** A friend's plan passed on as they shared it ([Forwarding]); null for me or without events. */
    fun friendSharedPlan(id: String, name: String? = null): SharedPlan? {
        val data = repo.data.value ?: return null
        val person = data.person(id) ?: return null
        val plan = data.planOf(id) ?: return null
        return Forwarding.of(person, plan, LocalDate.now(PlanZone), PlanZone, name ?: person.name)
    }

    /** My plan as QR text, and whether the QR leaves out details the file has. */
    suspend fun myQr(withUpdates: Boolean = false): MyQr? = mySharedPlan(withUpdates)?.let { qr(it) }

    /** A friend's plan as QR text ([friendSharedPlan]). */
    suspend fun friendQr(id: String, name: String? = null): MyQr? = friendSharedPlan(id, name)?.let { qr(it) }

    private suspend fun qr(plan: SharedPlan) = withContext(Dispatchers.Default) {
        val payload = ShareCodec.qrPayload(plan)
        MyQr(ShareCodec.QR_PREFIX + Base45.encode(payload), payload)
    }

    /** Writes my plan as a share file into cache/share (for the share sheet); null on failure. */
    suspend fun writeShareFile(withUpdates: Boolean = false): File? = mySharedPlan(withUpdates)?.let { writeShareFile(it) }

    /** Writes a friend's plan as a share file ([friendSharedPlan]); null on failure. */
    suspend fun writeFriendShareFile(id: String, name: String? = null): File? = friendSharedPlan(id, name)?.let { writeShareFile(it) }

    private suspend fun writeShareFile(plan: SharedPlan): File? {
        return withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(getApplication<Application>().cacheDir, "share").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val safe = plan.name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifEmpty { "Stundenplan" }
                File(dir, "Stundenplan $safe.${ShareCodec.FILE_EXTENSION}").apply { writeBytes(ShareCodec.file(plan)) }
            }.getOrNull()
        }
    }

    fun undoImport(previous: StoredData) {
        viewModelScope.launch { repo.restore(previous) }
    }

    /**
     * Short name prefix and color of [subject], and the type parts of the short name in [typed] (course key -> part). In my
     * plan: my settings. In a friend's: my local overrides for them; nothing set = their defaults.
     */
    fun setSubjectStyle(subject: Subject, shortName: String?, color: Int?, typed: Map<String, String?> = emptyMap()) {
        val p = plan.value ?: return
        viewModelScope.launch { repo.edit { StoreEdits.setSubjectStyle(it, p.person.id, subject, shortName, color, typed) } }
    }

    /** Hides [item] in the plan shown; [what] names it in the snackbar (with undo). */
    fun hide(item: Hidden, what: String) {
        val p = plan.value ?: return
        viewModelScope.launch {
            val previous = repo.hide(p.person.id, item) ?: return@launch
            _messages.send(UiMessage.Hid(what, previous))
        }
    }

    /** Everything hidden, per person in drawer order (me first); people with nothing hidden are left out. */
    val hidden: StateFlow<List<Pair<Person, List<Hidden>>>> = repo.data.filterNotNull().map { data ->
        data.people.mapNotNull { p -> data.hiddenOf(p.id).takeIf { it.isNotEmpty() }?.let { p to it } }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun unhide(personId: String, item: Hidden) {
        viewModelScope.launch { repo.unhide(personId, item) }
    }

    /** My rhythm for a biweekly series in the plan shown (null = as the data says). */
    fun setRhythm(uid: String, rhythm: WeekRhythm?) {
        val p = plan.value ?: return
        viewModelScope.launch { repo.setRhythm(p.person.id, uid, rhythm) }
    }

    fun moveCourse(course: Course, target: String) {
        val p = plan.value ?: return
        viewModelScope.launch { repo.edit { StoreEdits.moveCourse(it, p.person.id, course, target) } }
    }

    /** Own changes no date of my plan matches any more (after a re-import): the cleanup list in the settings. */
    val orphans: StateFlow<List<PersonalChange>> = repo.data.filterNotNull()
        .map { PersonalChanges.orphans(it.myEvents, it.personalChanges) }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Saves note, s.t., room and time of [p] for that date only or, [series], for every later date of its series. */
    fun savePersonal(p: Personal, title: String, series: Boolean, desired: OccurrenceValues) {
        viewModelScope.launch {
            repo.updatePersonalChanges {
                if (series) PersonalChanges.setSeries(it, p, title, desired) else PersonalChanges.setSingle(it, p, title, desired)
            }
        }
    }

    fun setCancelledForMe(ref: OccurrenceRef, title: String, cancelled: Boolean) {
        viewModelScope.launch {
            val previous = repo.data.value?.personalChanges ?: return@launch
            repo.updatePersonalChanges { PersonalChanges.setCancelled(it, ref, title, cancelled) }
            _messages.send(UiMessage.CancelledForMe(title, ref.date, cancelled, previous))
        }
    }

    /**
     * "Termine auswählen": the new state of each changed date (takes place, shown as cancelled, or hidden). A date is
     * either cancelled for me or hidden, never both.
     */
    fun setDates(states: Map<Timed, DateState>, title: String) {
        if (states.isEmpty()) return
        viewModelScope.launch {
            repo.setDates(states, title)
        }
    }

    /** Deletes [change] (cleanup list); returns the changes before, for undo. */
    fun deleteChange(change: PersonalChange): List<PersonalChange>? {
        val previous = repo.data.value?.personalChanges ?: return null
        viewModelScope.launch { repo.updatePersonalChanges { PersonalChanges.remove(it, change) } }
        return previous
    }

    fun restorePersonal(previous: List<PersonalChange>) {
        viewModelScope.launch { repo.updatePersonalChanges { previous } }
    }

    /** Adds or replaces a manual course with its subject. */
    fun saveManual(edit: ManualEdit) {
        val p = myPlan.value ?: return
        viewModelScope.launch { repo.saveManual(edit.course, edit.setting(p)) }
    }

    fun deleteManual(id: String) {
        viewModelScope.launch {
            val title = repo.data.value?.manualCourses?.firstOrNull { it.id == id }?.title ?: return@launch
            val previous = repo.deleteManual(id) ?: return@launch
            _messages.send(UiMessage.ManualDeleted(title, previous))
        }
    }

    fun manualCourse(id: String): ManualCourse? = repo.data.value?.manualCourses?.firstOrNull { it.id == id }

    fun newManualId(): String = ManualCourse.newId(de.luwify.stundenplanmd.data.PersonIds.new())

    /** Default last date of a new series: the end of the imported semester. */
    fun manualDefaultEnd(start: LocalDate): LocalDate = ManualCourses.defaultEnd(repo.data.value?.myPlan?.events.orEmpty(), start)

    fun setShareChanges(on: Boolean) {
        viewModelScope.launch { repo.setShareChanges(on) }
    }

    fun setShareNotes(on: Boolean) {
        viewModelScope.launch { repo.setShareNotes(on) }
    }

    fun reorderFriends(ids: List<String>) {
        viewModelScope.launch { repo.reorderFriends(ids) }
    }

    fun setFavorite(id: String, favorite: Boolean) {
        viewModelScope.launch { repo.setFavorite(id, favorite) }
    }

    fun renameFriend(id: String, name: String?) {
        viewModelScope.launch { repo.renameFriend(id, name) }
    }

    fun deleteFriend(id: String) {
        viewModelScope.launch {
            val name = repo.data.value?.person(id)?.displayName ?: return@launch
            val previous = repo.deleteFriend(id) ?: return@launch
            _selected.value = StoredData.ME
            _messages.send(UiMessage.FriendDeleted(name, previous))
        }
    }
}
