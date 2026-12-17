package bhupendra.morphy.agent

import bhupendra.morphy.core.workspace.WorkspacePhase
import bhupendra.morphy.core.workspace.WorkspaceState
import bhupendra.morphy.core.workspace.wallClockAtElapsed
import bhupendra.morphy.core.workspace.workspaceNotice

/**
 * Posts the public workspace notice. The on-screen title and detail are not copied: those can hold
 * the deadline the person asked for, and the shade must not.
 */
internal fun TaskNotifier.publishWorkspace(state: WorkspaceState) {
    if (state.id.isEmpty() || workspaceNotice(state.phase) == null) {
        clearReturnLookup()
        return
    }
    val whenWall = if (state.phase == WorkspacePhase.APPROVAL || state.phase == WorkspacePhase.RUNNING) {
        wallClockAtElapsed(
            startedAtElapsed = state.startedAtMs,
            nowElapsed = android.os.SystemClock.elapsedRealtime(),
            nowWall = System.currentTimeMillis(),
        )
    } else {
        System.currentTimeMillis()
    }
    showWorkspace(state.id, state.phase, whenWall)
}
