package bhupendra.morphy.core.workspace

import bhupendra.morphy.core.catalog.CONSENT_DECLINED
import bhupendra.morphy.core.catalog.CatalogPresentation
import bhupendra.morphy.core.catalog.LOOKUP_PROGRESS
import bhupendra.morphy.core.catalog.STOPPED_BEFORE_READ
import bhupendra.morphy.core.catalog.stoppedCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One on-phone task, observed by the UI.
 *
 * [startedAtMs] is an elapsedRealtime reading from the host clock, taken when the task opens.
 * It is not a wall-clock timestamp and it does not move on later phases.
 */
data class WorkspaceState(
    val id: String = "",
    val phase: WorkspacePhase = WorkspacePhase.IDLE,
    val title: String = "",
    val detail: String = "",
    val startedAtMs: Long = 0L,
)

enum class WorkspacePhase { IDLE, APPROVAL, RUNNING, SUCCEEDED, FAILED, CANCELLED }

/**
 * Notification copy for a phase. It never includes the on-screen result: a return date, an order
 * id, or a catalog id stays in [WorkspaceState] for the person looking at Morphy, not on the shade.
 */
data class WorkspaceNotice(
    val title: String,
    val text: String,
    val ongoing: Boolean,
    val stoppable: Boolean,
)

fun workspaceNotice(phase: WorkspacePhase): WorkspaceNotice? = when (phase) {
    WorkspacePhase.IDLE -> null
    WorkspacePhase.APPROVAL -> WorkspaceNotice(
        title = "Allow this lookup?",
        text = "Nothing is read until you allow it. Nothing on your phone changes.",
        ongoing = true,
        stoppable = true,
    )
    WorkspacePhase.RUNNING -> WorkspaceNotice(
        title = LOOKUP_PROGRESS,
        text = "Morphy display fixture. Nothing on your phone changes.",
        ongoing = true,
        stoppable = true,
    )
    WorkspacePhase.SUCCEEDED -> WorkspaceNotice(
        title = "Lookup finished",
        text = "The result is on this phone. Nothing was opened on your screen.",
        ongoing = false,
        stoppable = false,
    )
    WorkspacePhase.FAILED -> WorkspaceNotice(
        title = "Lookup didn't finish",
        text = "I don't have a deadline. Nothing was opened on your screen.",
        ongoing = false,
        stoppable = false,
    )
    WorkspacePhase.CANCELLED -> WorkspaceNotice(
        title = "Stopped",
        text = "I didn't finish the lookup. Nothing was opened on your screen.",
        ongoing = false,
        stoppable = false,
    )
}

/** Map an elapsedRealtime start onto the notification chronometer's wall clock. */
fun wallClockAtElapsed(startedAtElapsed: Long, nowElapsed: Long, nowWall: Long): Long =
    nowWall - (nowElapsed - startedAtElapsed)

/**
 * What a finished catalog read is allowed to become.
 * A deadline is success only when the host presentation says it was verified. A stop or a host
 * cancel is not a failure and not a success. Every other reading failed to produce a deadline.
 */
fun catalogTerminal(shown: CatalogPresentation): WorkspacePhase = when {
    shown.verified -> WorkspacePhase.SUCCEEDED
    shown.audit == "cancelled" || shown.audit == "stopped" -> WorkspacePhase.CANCELLED
    else -> WorkspacePhase.FAILED
}

/**
 * Single open task. Transitions are compare-and-set on [id], so a stale Stop, a late result,
 * a timeout, binder loss, or process loss cannot change whichever task is current, and two
 * opens cannot both win. A terminal phase never becomes [WorkspacePhase.SUCCEEDED] afterwards.
 *
 * [clock] must be Android elapsedRealtime (or a test double). [ids] mints the task id.
 */
class Workspace(
    private val clock: () -> Long,
    private val ids: () -> String = { java.util.UUID.randomUUID().toString() },
) {
    private val _state = MutableStateFlow(WorkspaceState())
    val state: StateFlow<WorkspaceState> = _state.asStateFlow()

    /** Open the only task at consent. Null while one is already waiting or running. */
    fun beginApproval(title: String, detail: String): String? {
        while (true) {
            val cur = _state.value
            if (cur.phase == WorkspacePhase.APPROVAL || cur.phase == WorkspacePhase.RUNNING) return null
            val id = ids()
            if (id.isEmpty()) return null
            val next = WorkspaceState(
                id = id,
                phase = WorkspacePhase.APPROVAL,
                title = title,
                detail = detail,
                startedAtMs = clock(),
            )
            if (_state.compareAndSet(cur, next)) return id
        }
    }

    /** Consent was given and the host read is starting. Keeps [WorkspaceState.startedAtMs]. */
    fun markRunning(id: String, title: String, detail: String): Boolean =
        transition(id, setOf(WorkspacePhase.APPROVAL)) { it.copy(phase = WorkspacePhase.RUNNING, title = title, detail = detail) }

    fun succeed(id: String, title: String, detail: String): Boolean =
        transition(id, setOf(WorkspacePhase.RUNNING)) { it.copy(phase = WorkspacePhase.SUCCEEDED, title = title, detail = detail) }

    fun fail(id: String, title: String, detail: String): Boolean =
        transition(id, setOf(WorkspacePhase.RUNNING)) { it.copy(phase = WorkspacePhase.FAILED, title = title, detail = detail) }

    /** Stop the open task with this id. A finished task, or any other id, is left alone. */
    fun cancel(id: String, title: String, detail: String): Boolean =
        transition(id, setOf(WorkspacePhase.APPROVAL, WorkspacePhase.RUNNING)) {
            it.copy(phase = WorkspacePhase.CANCELLED, title = title, detail = detail)
        }

    /**
     * Drop a finished task after it has left the screen, without touching a newer one.
     * An open consent or read stays up: clearing it here would let a late result land with no task.
     */
    fun idle(id: String): Boolean =
        transition(id, setOf(WorkspacePhase.SUCCEEDED, WorkspacePhase.FAILED, WorkspacePhase.CANCELLED)) {
            WorkspaceState()
        }

    /**
     * The process or the job that owned this id is gone.
     * Consent that never started a read is a stop. A read with no row is a failure, not a deadline.
     * A finished task is left as it is.
     */
    fun loseProcess(id: String): Boolean {
        val cur = _state.value
        if (cur.id != id) return false
        return when (cur.phase) {
            WorkspacePhase.APPROVAL -> stopBeforeRead(id)
            WorkspacePhase.RUNNING -> fail(
                id,
                "The lookup didn't finish",
                "I don't have a deadline. Nothing was opened on your screen.",
            )
            else -> false
        }
    }

    fun declineConsent(id: String): Boolean = cancel(id, "Cancelled", CONSENT_DECLINED)

    fun stopBeforeRead(id: String): Boolean = cancel(id, "Stopped", STOPPED_BEFORE_READ)

    fun stopWhileReading(id: String, itemName: String): Boolean {
        val shown = stoppedCatalog(itemName)
        return cancel(id, shown.title, shown.note)
    }

    /** Record a real host presentation. Success is refused unless this id is the running task. */
    fun finishCatalog(id: String, shown: CatalogPresentation): Boolean = when (catalogTerminal(shown)) {
        WorkspacePhase.SUCCEEDED -> succeed(id, shown.title, shown.note)
        WorkspacePhase.FAILED -> fail(id, shown.title, shown.note)
        WorkspacePhase.CANCELLED -> cancel(id, shown.title, shown.note)
        else -> false
    }

    private fun transition(id: String, from: Set<WorkspacePhase>, build: (WorkspaceState) -> WorkspaceState): Boolean {
        if (id.isEmpty()) return false
        while (true) {
            val cur = _state.value
            if (cur.id != id || cur.phase !in from) return false
            val next = build(cur)
            if (next == cur || _state.compareAndSet(cur, next)) return true
        }
    }
}
