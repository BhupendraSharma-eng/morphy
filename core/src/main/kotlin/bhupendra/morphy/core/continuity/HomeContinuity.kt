package bhupendra.morphy.core.continuity

/**
 * In-memory drafts and the Home / settings decisions around them.
 *
 * A draft belongs to one conversation and survives Home. Home parks the thread and clears the
 * composer without sending, without cancelling a running task, and without asking for the keyboard.
 * The exact text comes back only when that conversation is opened again.
 */
const val UNSAVED_CONVERSATION = "unsaved"

data class DraftBook(val drafts: Map<String, String> = emptyMap()) {
    fun remember(id: String, text: String) = copy(drafts = drafts + (id to text))
    fun forget(id: String) = copy(drafts = drafts - id)
    fun text(id: String) = drafts[id].orEmpty()
}

data class Continuity(
    val activeId: String = UNSAVED_CONVERSATION,
    val book: DraftBook = DraftBook(),
    /** What the composer is showing. Empty while [parked]. */
    val visibleDraft: String = "",
    /** Home has collapsed this conversation into a resume affordance. */
    val parked: Boolean = false,
)

sealed interface ContinuityEvent {
    data class Edit(val text: String) : ContinuityEvent
    data object Home : ContinuityEvent
    data object Reopen : ContinuityEvent
    data class Resume(val id: String) : ContinuityEvent
    data object ManualClear : ContinuityEvent
    data object Submitted : ContinuityEvent
    /** The live conversation id changed underneath an already-open draft (first save, or a fresh thread). */
    data class Adopt(val id: String) : ContinuityEvent
}

data class ContinuityEffect(
    val hideKeyboard: Boolean = false,
    /** Home and manual clear leave a running task alone. */
    val cancelRunningTask: Boolean = false,
    /** Restoring a draft never sends it. */
    val submitDraft: Boolean = false,
)

data class ContinuityStep(val state: Continuity, val effect: ContinuityEffect)

data class ResumeOffer(val conversationId: String, val title: String, val draft: String)

fun reduce(state: Continuity, event: ContinuityEvent): ContinuityStep = when (event) {
    is ContinuityEvent.Edit -> ContinuityStep(
        state.copy(
            visibleDraft = event.text,
            // A parked composer is the calm launcher. Keystrokes there must not erase the stashed draft.
            book = if (state.parked) state.book else state.book.remember(state.activeId, event.text),
        ),
        ContinuityEffect(),
    )
    ContinuityEvent.Home -> {
        val book = if (!state.parked || state.visibleDraft.isNotEmpty()) state.book.remember(state.activeId, state.visibleDraft)
        else state.book
        ContinuityStep(
            state.copy(book = book, visibleDraft = "", parked = true),
            ContinuityEffect(hideKeyboard = true),
        )
    }
    ContinuityEvent.Reopen -> ContinuityStep(
        state.copy(visibleDraft = state.book.text(state.activeId), parked = false),
        ContinuityEffect(hideKeyboard = true),
    )
    is ContinuityEvent.Resume -> {
        val book = when {
            !state.parked -> state.book.remember(state.activeId, state.visibleDraft)
            state.visibleDraft.isNotEmpty() -> state.book.remember(state.activeId, state.visibleDraft)
            else -> state.book
        }
        ContinuityStep(
            state.copy(book = book, activeId = event.id, visibleDraft = book.text(event.id), parked = false),
            ContinuityEffect(hideKeyboard = true),
        )
    }
    ContinuityEvent.ManualClear -> ContinuityStep(
        state.copy(book = state.book.forget(state.activeId), visibleDraft = "", parked = false),
        ContinuityEffect(hideKeyboard = true),
    )
    ContinuityEvent.Submitted -> ContinuityStep(
        state.copy(book = state.book.forget(state.activeId), visibleDraft = "", parked = false),
        ContinuityEffect(),
    )
    is ContinuityEvent.Adopt -> adopt(state, event.id)
}

fun resumeOffer(state: Continuity, title: String, threadHasContent: Boolean): ResumeOffer? {
    if (!state.parked) return null
    val draft = state.book.text(state.activeId)
    if (draft.isEmpty() && !threadHasContent) return null
    return ResumeOffer(state.activeId, title.ifBlank { "Conversation" }, draft)
}

enum class KeyboardMoment {
    Home, OpenSettings, SettingsBack, LeaveApp, ReturnToApp, RestoreDraft, ManualClear,
}

enum class KeyboardMotion { Hide, Show }

/** Leaving the composer, Home, settings, or another app never brings the keyboard back. */
fun keyboardMotion(moment: KeyboardMoment): KeyboardMotion = KeyboardMotion.Hide

enum class SettingsLevel { List, Detail }

enum class SettingsBack { ToList, Dismiss }

/** Back on a settings page returns to the list. Only the list itself closes the sheet. */
fun settingsBack(level: SettingsLevel): SettingsBack =
    if (level == SettingsLevel.Detail) SettingsBack.ToList else SettingsBack.Dismiss

enum class SenseKind { Notifications, Contacts, Microphone, Usage, Home, Assistant }

enum class SenseAction {
    AllowNotifications, AllowContacts, AllowMicrophone, AllowUsage, RequestHome, ChooseAssistant,
}

data class SenseFacts(
    val notifications: Boolean,
    val contacts: Boolean,
    val microphone: Boolean,
    val usage: Boolean,
    val homeRoleHeld: Boolean,
    val assistantRoleAvailable: Boolean,
    val assistantRoleHeld: Boolean,
)

data class SenseRow(
    val kind: SenseKind,
    val title: String,
    val status: String,
    val granted: Boolean,
    /** Null once the row is already satisfied — it is a status, not a setup button. */
    val action: SenseAction?,
    val detail: String?,
    /** Displaying or explaining a row never starts capture. */
    val opensMicrophone: Boolean = false,
)

fun senseRows(facts: SenseFacts): List<SenseRow> = listOf(
    binary(SenseKind.Notifications, "Notifications", facts.notifications, SenseAction.AllowNotifications),
    binary(SenseKind.Contacts, "Contacts", facts.contacts, SenseAction.AllowContacts),
    binary(SenseKind.Microphone, "Microphone", facts.microphone, SenseAction.AllowMicrophone),
    binary(SenseKind.Usage, "Usage access", facts.usage, SenseAction.AllowUsage),
    SenseRow(
        kind = SenseKind.Home,
        title = "Home",
        status = if (facts.homeRoleHeld) "Morphy is your home" else "Not your home",
        granted = facts.homeRoleHeld,
        action = if (facts.homeRoleHeld) null else SenseAction.RequestHome,
        detail = null,
    ),
    SenseRow(
        kind = SenseKind.Assistant,
        title = "Assistant",
        status = when {
            facts.assistantRoleHeld -> "Morphy is the assistant"
            facts.assistantRoleAvailable -> "Not assigned"
            else -> "Unavailable"
        },
        granted = facts.assistantRoleHeld,
        action = if (facts.assistantRoleAvailable && !facts.assistantRoleHeld) SenseAction.ChooseAssistant else null,
        detail = assistantHandsFreeExplanation(facts.assistantRoleHeld, facts.assistantRoleAvailable),
    ),
)

fun permissionsSummary(facts: SenseFacts): String {
    val home = if (facts.homeRoleHeld) "Home set" else "Home not set"
    val assistant = when {
        facts.assistantRoleHeld -> "Assistant assigned"
        facts.assistantRoleAvailable -> "Assistant not assigned"
        else -> "Assistant unavailable"
    }
    return "$home · $assistant"
}

/**
 * Tap dictates into the composer. Hold starts a hands-free conversation.
 * Neither this explanation nor opening the page starts the microphone.
 */
fun assistantHandsFreeExplanation(assistantAssigned: Boolean, assistantRoleAvailable: Boolean): String = buildString {
    if (assistantRoleAvailable && !assistantAssigned) append("No assistant is assigned. ")
    append("Tap the orb to dictate. Hold the orb for a hands-free conversation. ")
    append("This does not turn the microphone on by itself.")
}

private fun binary(kind: SenseKind, title: String, granted: Boolean, allow: SenseAction) = SenseRow(
    kind = kind,
    title = title,
    status = if (granted) "Allowed" else "Not allowed",
    granted = granted,
    action = if (granted) null else allow,
    detail = null,
)

private fun adopt(state: Continuity, id: String): ContinuityStep {
    if (id.isBlank() || id == state.activeId) return ContinuityStep(state, ContinuityEffect())
    // A parked real conversation keeps its id. Only an unsaved thread is waiting to learn one.
    if (state.parked && state.activeId != UNSAVED_CONVERSATION) return ContinuityStep(state, ContinuityEffect())
    val book = when {
        state.activeId == UNSAVED_CONVERSATION -> moveUnsaved(state.book, id)
        state.visibleDraft.isNotEmpty() -> state.book.forget(state.activeId).remember(id, state.visibleDraft)
        else -> state.book
    }
    return ContinuityStep(state.copy(activeId = id, book = book), ContinuityEffect())
}

private fun moveUnsaved(book: DraftBook, id: String): DraftBook {
    val carried = book.drafts[UNSAVED_CONVERSATION] ?: return book
    if (id in book.drafts) return book.forget(UNSAVED_CONVERSATION)
    return book.forget(UNSAVED_CONVERSATION).remember(id, carried)
}
