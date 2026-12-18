package bhupendra.morphy.device

/**
 * Pure policy for which repeated prompts are eligible to become Home Glance pills,
 * how they are formatted, and when a pill is suppressed after completion or dismissal.
 */
object HabitSuggestionPolicy {
    const val MAX_HOME_CHIPS = 3
    const val MAX_TASK_SUGGESTIONS = 2
    const val COOLDOWN_MS = 4 * 3_600_000L
    const val DISMISS_MS = 7 * 86_400_000L

    private val TRAILING_PUNCT = Regex("[.!?…]+$")

    private val META_EXACT = setOf(
        "try again", "retry", "again", "redo", "repeat",
        "yes", "yeah", "yep", "no", "nope", "ok", "okay", "sure",
        "cancel", "stop", "nevermind", "never mind",
        "go ahead", "continue", "proceed", "confirm", "approve", "allow", "deny", "skip", "done",
        "thanks", "thank you",
        "whatsapp", "sms", "text", "email", "gmail", "telegram", "signal",
    )

    private val META_PREFIXES = listOf(
        "try again ", "retry ", "why did you", "what happened",
        "now ", "and then ", "also ", "instead ", "wait ",
    )

    private val ONE_OFF_OR_SIDE_EFFECT = Regex(
        "\\b(send|reply|message|text|dm|whatsapp|sms|email|mail|forward|tell|" +
            "call|dial|ring|phone|" +
            "uninstall|delete|remove|erase|wipe|clear|reset|reboot|restart|shutdown|" +
            "buy|order|pay|transfer|book|cancel)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val ASK_PERSON = Regex("\\bask\\s+(him|her|them)\\b", RegexOption.IGNORE_CASE)

    fun normalizeTask(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

    /**
     * Returns true only for safe, repeatable prompts worth offering as one-tap Home shortcuts.
     * Excludes conversational/retry utterances and one-off external or destructive commands.
     */
    fun isEligibleTaskHabit(raw: String): Boolean {
        val t = normalizeTask(raw)
        if (t.length !in 3..60) return false
        val lower = t.lowercase().replace(TRAILING_PUNCT, "").trim()
        if (lower in META_EXACT) return false
        if (META_PREFIXES.any { lower.startsWith(it) }) return false
        if (ONE_OFF_OR_SIDE_EFFECT.containsMatchIn(lower)) return false
        if (ASK_PERSON.containsMatchIn(lower)) return false
        return true
    }

    fun isSuppressed(lastCompletedAt: Long?, dismissedUntil: Long?, now: Long): Boolean {
        if (dismissedUntil != null && now < dismissedUntil) return true
        if (lastCompletedAt != null && now >= lastCompletedAt && now - lastCompletedAt < COOLDOWN_MS) return true
        return false
    }

    fun formatTaskChipLabel(task: String): String =
        task.replaceFirstChar(Char::uppercase).let {
            if (it.length > 24) it.take(23).trimEnd() + "…" else it
        }
}
