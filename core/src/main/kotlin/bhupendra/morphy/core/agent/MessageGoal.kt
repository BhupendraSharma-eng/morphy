package bhupendra.morphy.core.agent

/** Narrow guard for direct messaging commands. Never infers permission, recipient or channel. */
object MessageGoal {
    private val command = Regex(
        """^\s*(?:please\s+)?(?:in WhatsApp[, ]+send\b|send\s+(?:hi|hello|hey|a message|a text)\b|(?:text|message|whatsapp)\s+\p{L}|send\b.*\bWhatsApp\b)""",
        RegexOption.IGNORE_CASE,
    )
    fun requested(text: String) = command.containsMatchIn(text)
    fun navigationOnly(name: String) = name in setOf("run_app_action", "open_url", "open_app")
    const val REDIRECT = "Not executed. Opening a chat or draft cannot send. Preserve the recipient, channel and every requested point. Use an exact matching reply action or operate_phone with the full task. Ask if ambiguous. If blocked, report what remains unsent."
}
