package bhupendra.morphy.core.operator

/** Local to a single background session. Never retain screen content in logs or across tasks. */
internal class QuietProgress {
    private val transitions = ArrayDeque<Triple<ScreenSnapshot, String, ScreenSnapshot>>()
    private var unchanged = 0
    private var requests = 0

    // Includes model retries that produce no tool action. Independent of the autonomy setting.
    fun reserveRequest(): Boolean = ++requests <= 20

    fun stalled(before: ScreenSnapshot, action: String, after: ScreenSnapshot): Boolean {
        unchanged = if (before == after) unchanged + 1 else 0
        if (unchanged >= 5) return true
        if (transitions.size == 12) transitions.removeFirst()
        transitions.addLast(Triple(before, action, after))
        // Three consecutive copies of a cycle of length 1–4. Ignore model rationale and call IDs.
        return (1..4).any { period ->
            val n = transitions.size
            n >= 3 * period && (1..2 * period).all { transitions[n - it] == transitions[n - it - period] }
        }
    }
}
