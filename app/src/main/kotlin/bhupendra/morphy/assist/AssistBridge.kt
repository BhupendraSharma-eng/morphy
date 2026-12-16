package bhupendra.morphy.assist

/**
 * Tiny link between the floating assistant session and the rest of Morphy (main thread only).
 * The operator needs the real app underneath, so it asks the panel to step aside first.
 */
object AssistBridge {
    @Volatile var hidePanel: (() -> Unit)? = null
    /** The app screen captured just before the panel appeared (fallback when no AssistStructure is provided). */
    @Volatile var lastScreen: bhupendra.morphy.core.operator.ScreenSnapshot? = null

    // Only a local button tap can create a handoff. Never accept a tool or file from launch extras.
    private var share: Pair<Long, bhupendra.morphy.core.surface.Action.RunTool>? = null
    fun deferShare(action: bhupendra.morphy.core.surface.Action.RunTool) {
        require(action.name == bhupendra.morphy.core.scoutdrop.SCOUT_DROP_TOOL)
        share = android.os.SystemClock.elapsedRealtime() to action
    }
    fun takeShare(): bhupendra.morphy.core.surface.Action.RunTool? {
        val pending = share ?: return null
        share = null
        return pending.second.takeIf { android.os.SystemClock.elapsedRealtime() - pending.first < 5000 }
    }
}
