package bhupendra.morphy.core.agent

import bhupendra.morphy.core.text.NameMatch
import java.security.MessageDigest

enum class MessageIntent {
    None,
    Open,
    Draft,
    Send,
}

enum class ClauseKind {
    Greeting,
    WellBeing,
    Content,
}

data class MessageClause(
    val raw: String,
    val kind: ClauseKind,
    val tokens: Set<String>,
)

sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val reason: String) : ValidationResult
}

sealed interface FollowUpMerge {
    data class Updated(val goal: StructuredMessageGoal) : FollowUpMerge
    data object Cancelled : FollowUpMerge
    data object Unrelated : FollowUpMerge
}

data class StructuredMessageGoal(
    val rawRequest: String,
    val originRequest: String = rawRequest,
    val intent: MessageIntent,
    val recipient: String? = null,
    val channel: String? = null,
    val account: String? = null,
    val profile: String? = null,
    val contentClauses: List<MessageClause> = emptyList(),
    val explicitSendVerb: Boolean = false,
    val isReply: Boolean = false,
    val channelConfirmed: Boolean = channel != null,
    val resolvedFromConversation: Boolean = false,
) {
    val isMessaging: Boolean get() = intent != MessageIntent.None
    val requiresSend: Boolean get() = intent == MessageIntent.Send
    val requiresDraft: Boolean get() = intent == MessageIntent.Draft
    val allowsShortcutOnly: Boolean get() = intent == MessageIntent.Open
    val channelAmbiguous: Boolean get() = isMessaging && (channel == null || !channelConfirmed)

    val goalKey: String by lazy {
        val norm = originRequest.trim().lowercase().replace(Regex("\\s+"), " ")
        MessageDigest.getInstance("SHA-256")
            .digest(norm.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}

/**
 * Structured parser and validator for messaging requests.
 * Preserves [requested] compatibility while tracking intent, recipient, channel, account,
 * and every requested content clause across tool rounds and follow-up turns.
 */
object MessageGoal {
    private val navigationTools = setOf("run_app_action", "open_url", "open_app")

    const val REDIRECT =
        "Not executed. Opening a chat or draft cannot send. Preserve the recipient, channel and every requested point. " +
            "Use an exact matching reply action or operate_phone with the full task. Ask if ambiguous. If blocked, report what remains unsent."

    private val channelPatterns: List<Pair<Regex, String>> = listOf(
        Regex("""\bwhats\s*app\b""", RegexOption.IGNORE_CASE) to "WhatsApp",
        Regex("""\btelegram\b""", RegexOption.IGNORE_CASE) to "Telegram",
        Regex("""\bsignal\b""", RegexOption.IGNORE_CASE) to "Signal",
        Regex("""\bslack\b""", RegexOption.IGNORE_CASE) to "Slack",
        Regex("""\bdiscord\b""", RegexOption.IGNORE_CASE) to "Discord",
        Regex("""\binstagram\b""", RegexOption.IGNORE_CASE) to "Instagram",
        Regex("""\bmessenger\b""", RegexOption.IGNORE_CASE) to "Messenger",
        Regex("""\b(?:gmail|email|e-mail)\b""", RegexOption.IGNORE_CASE) to "Email",
        Regex("""\b(?:sms|text\s+message)\b""", RegexOption.IGNORE_CASE) to "SMS",
    )

    private val accountPattern = Regex(
        """\b(?:(?:from|via|using|on)\s+(?:my\s+)?(work|personal|office|home|business|primary|secondary|sim\s*[12])\s*(?:account|profile|number|sim|whatsapp|telegram)?|\b(work|personal|office|business)\s+(?:account|profile|whatsapp|telegram|sim))\b""",
        RegexOption.IGNORE_CASE,
    )

    private val exclusionPattern = Regex(
        """^\s*(?:\[background check|remind me\b|remember\b|set\s+(?:a|an)?\s*(?:alarm|timer)\b|(?:add|create|set|list|remove)\s+(?:an?\s+)?auto[- ]?repl|search\s+(?:news|web|for)\b|(?:call|dial)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val readOnlyMessagePattern = Regex(
        """^\s*(?:please\s+|can you\s+|could you\s+)?(?:read|check|show|find|get|search|summarize|list)\b.*\b(?:messages?|texts?|sms|whatsapp|chats?|notifications?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val draftPattern = Regex(
        """(?:^\s*(?:please\s+|can you\s+|could you\s+|would you\s+)?(?:draft|compose|prepare|write)\s+(?:a\s+|an\s+)?(?:(?:whatsapp|telegram|signal|sms|text|email)\s+)?(?:message|text|msg|reply|note|email|sms)\b|\b(?:for me to review|before sending|don't send|do not send|without sending)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val openChatPattern = Regex(
        """^\s*(?:please\s+|can you\s+|could you\s+|would you\s+)?(?:open|show(?:\s+me)?|go\s+to|pull\s+up|take\s+me\s+to)\s+(?:the\s+|my\s+)?(?:(?:whatsapp|telegram|signal|sms|messenger)\s+)?(?:chat\s+(?:with\s+)?(\p{L}[\p{L}\d\s.'-]{0,40})|([\p{L}\d][\p{L}\d\s.'-]{0,40}?)'s\s+(?:chat|messages?|thread|dms?)|([\p{L}\d][\p{L}\d\s.'-]{0,40}?)\s+(?:chat|thread)\s+(?:on|in)\s+\w+|([\p{L}\d][\p{L}\d\s.'-]{0,40}?)\s+(?:on|in)\s+(?:whatsapp|telegram|signal|sms|messenger))\s*[.!?]*$""",
        RegexOption.IGNORE_CASE,
    )

    private val explicitSendPatterns = listOf(
        Regex(
            """^\s*(?:please\s+|can you\s+|could you\s+|would you\s+|i\s+want\s+to\s+|i'd\s+like\s+to\s+)?(?:(?:in|on|via)\s+\w+(?:\s+\w+)?[,\s]+)?send\b(?!.*\b(?:money|payment|rupees|dollars|file|files|photo|photos|image|images|video|videos|link|location)\b)""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """\b(?:drop|shoot|leave)\s+(?:a\s+)?(?:message|text|note|msg)\s+(?:to|for)\s+[\p{L}\d+]""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """^\s*(?:please\s+|can you\s+|could you\s+|would you\s+)?(?:(?:in|on|via)\s+\w+(?:\s+\w+)?[,\s]+)?(?:text|message|whatsapp|telegram|signal|sms|ping|dm|reply(?:\s+to)?)\s+(?!me\b|us\b|you\b|back\s*$|from\b|notification\b|notifications\b)[\p{L}\d+]""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """^\s*(?:please\s+|can you\s+|could you\s+|would you\s+)?(?:(?:in|on|via)\s+\w+(?:\s+\w+)?[,\s]+)?(?:tell|ask|let)\s+(?!me\b|us\b|yourself\b|the\s+user\b|a\s+joke\b|a\s+story\b|the\s+time\b)[\p{L}][\p{L}\d.'-]*(?:\s+[\p{L}\d.'-]+)?\s+(?:hi|hello|hey|that|about|if|whether|how|when|where|why|what|to|know)\b""",
            RegexOption.IGNORE_CASE,
        ),
        Regex(
            """^\s*(?:please\s+|can you\s+|could you\s+|would you\s+)?(?:(?:in|on|via)\s+\w+(?:\s+\w+)?[,\s]+)?say\s+(?:hi|hello|hey|thanks|thank\s+you|sorry|good\s+\w+)\s+to\s+[\p{L}\d+]""",
            RegexOption.IGNORE_CASE,
        ),
    )

    private val greetingRegex = Regex("""\b(hi+|hello+|hey+|helo+|namaste|hola|greetings|good\s+(?:morning|afternoon|evening|night))\b""", RegexOption.IGNORE_CASE)
    private val wellBeingRegex = Regex(
        """\b(?:how(?:'s\s+(?:it\s+going|everything|things)|\s+(?:are\s+you(?:\s+doing)?|is\s+(?:he|she|it|things|everything)(?:\s+doing|\s+going)?|he'?s\s+doing|he\s+is\s+doing|she\s+is\s+doing|she'?s\s+doing|you\s+doing|you\s+been|have\s+you\s+been|r\s+u|is\s+it\s+going|'s\s+it\s+going|ya\s+doing))|doing\s+well|kaise\s+ho|kya\s+haal)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val cancelWords = Regex("""^\s*(?:cancel|never\s*mind|nevermind|stop|abort|don't\s+send|do\s+not\s+send|forget\s+it|no|nope)\s*[.!]*\s*$""", RegexOption.IGNORE_CASE)
    private val affirmWords = Regex("""^\s*(?:yes|yeah|yep|yup|sure|ok|okay|go\s+ahead|do\s+it|send\s+it|proceed|confirm)\s*[.!]*\s*$""", RegexOption.IGNORE_CASE)

    private val stopWords = setOf(
        "a", "an", "the", "to", "for", "of", "in", "on", "at", "by", "with", "from", "via", "using",
        "and", "or", "also", "that", "this", "it", "it's", "if", "whether", "about", "saying", "asking", "telling",
        "send", "message", "text", "sms", "whatsapp", "telegram", "signal", "slack", "discord", "instagram",
        "messenger", "reply", "answer", "ask", "tell", "say", "let", "know", "please", "can", "could", "would",
        "you", "your", "you're", "you'll", "i", "im", "i'm", "i'll", "i'd", "me", "my", "we", "we're", "we'll", "our",
        "him", "her", "them", "he", "she", "they", "he's", "she's", "they're", "his", "hers", "their",
        "am", "is", "are", "was", "were", "be", "been", "do", "does", "did", "will", "should", "want", "just",
        "quick", "note", "msg",
    )

    fun requested(text: String): Boolean = parse(text).intent == MessageIntent.Send

    fun navigationOnly(name: String): Boolean = name in navigationTools

    fun isDraftOnlyTool(name: String): Boolean = name == "compose_message"

    fun isSendCapableTool(name: String): Boolean = name in setOf("send_sms", "reply_in_chat", "operate_phone")

    fun isMessagingTool(name: String): Boolean =
        navigationOnly(name) || isDraftOnlyTool(name) || isSendCapableTool(name)

    /** Strips runtime-appended wrappers such as screen context, voice hints, or `<context>` blocks. */
    fun extractUtterance(raw: String): String {
        var s = raw
        val markers = listOf(
            "\n\n<context>",
            "\n\n[The user invoked you over another app.",
            "\n\n[Asked by voice",
        )
        for (m in markers) {
            val idx = s.indexOf(m)
            if (idx >= 0) s = s.substring(0, idx)
        }
        return s.trim()
    }

    fun parse(text: String): StructuredMessageGoal {
        val clean = extractUtterance(text).replaceFirst(
            Regex("""^(?:can|could|would) you\s+please\s+""", RegexOption.IGNORE_CASE), ""
        )
        if (clean.isBlank() || exclusionPattern.containsMatchIn(clean)) {
            return StructuredMessageGoal(rawRequest = clean, intent = MessageIntent.None)
        }
        if (readOnlyMessagePattern.containsMatchIn(clean) && !Regex("""\b(?:and|then)\s+(?:send|reply|tell|ask|message|text)\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return StructuredMessageGoal(rawRequest = clean, intent = MessageIntent.None)
        }

        val explicitChannel = extractChannel(clean)
        val account = extractAccount(clean)

        val isDraft = draftPattern.containsMatchIn(clean)
        val isSend = !isDraft && explicitSendPatterns.any { it.containsMatchIn(clean) }
        val openMatch = if (!isDraft && !isSend) openChatPattern.find(clean) else null

        val intent = when {
            isDraft -> MessageIntent.Draft
            isSend -> MessageIntent.Send
            openMatch != null -> MessageIntent.Open
            else -> MessageIntent.None
        }

        if (intent == MessageIntent.None) {
            return StructuredMessageGoal(rawRequest = clean, intent = MessageIntent.None)
        }

        // "text <recipient> ..." without an explicit other app resolves to SMS in Morphy's tool model;
        // "send hi to Jalaj..." or "message Jalaj..." has NO channel and must never infer SMS.
        val resolvedChannel = explicitChannel ?: if (
            Regex("""^\s*(?:please\s+|can you\s+|could you\s+)?text\s+[\p{L}\d+]""", RegexOption.IGNORE_CASE).containsMatchIn(clean) ||
            Regex("""\bsend\s+(?:a\s+)?text\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
        ) "SMS" else null

        val recipient = when {
            openMatch != null -> (1..4).firstNotNullOfOrNull { g -> openMatch.groups[g]?.value }
                ?.let(::cleanRecipient)
            else -> extractRecipient(clean)
        }

        val clauses = if (intent == MessageIntent.Open) emptyList() else extractClauses(clean, recipient, resolvedChannel)
        val explicitSendVerb = Regex("""\bsend\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
        val isReply = Regex("""^\s*(?:please\s+|can you\s+|could you\s+|would you\s+)?(?:(?:in|on|via)\s+\w+(?:\s+\w+)?[,\s]+)?reply\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)

        return StructuredMessageGoal(
            rawRequest = clean,
            originRequest = clean,
            intent = intent,
            recipient = recipient,
            channel = resolvedChannel,
            account = account,
            contentClauses = clauses,
            explicitSendVerb = explicitSendVerb,
            isReply = isReply,
            channelConfirmed = resolvedChannel != null,
        )
    }

    /**
     * Merges a user's follow-up reply (e.g. "WhatsApp", "Use SMS", "Jalaj Verma", "Cancel")
     * with a pending unresolved [StructuredMessageGoal].
     */
    fun mergeFollowUp(pending: StructuredMessageGoal, replyText: String): FollowUpMerge {
        val clean = extractUtterance(replyText)
        if (clean.isBlank()) return FollowUpMerge.Unrelated
        if (cancelWords.matches(clean)) return FollowUpMerge.Cancelled

        val fresh = parse(clean)
        if (fresh.intent == MessageIntent.Open || fresh.intent == MessageIntent.Draft) return FollowUpMerge.Updated(fresh)
        // If user sent a full new messaging command (with its own content or recipient), prefer it unless elliptical ("Send it on WhatsApp").
        val ellipticalFollowUp = Regex("""\b(?:it|that|the message|same|him|her)\b""", RegexOption.IGNORE_CASE).containsMatchIn(clean)
        if (fresh.isMessaging && !ellipticalFollowUp && fresh.recipient != null && fresh.contentClauses.isNotEmpty()) {
            return FollowUpMerge.Updated(fresh)
        }

        val ch = extractChannel(clean) ?: fresh.channel
        val acct = extractAccount(clean) ?: fresh.account
        val wordCount = clean.split(Regex("\\s+")).filter { it.isNotBlank() }.size

        if (affirmWords.matches(clean)) {
            return FollowUpMerge.Updated(pending)
        }

        if (ch != null || acct != null) {
            return FollowUpMerge.Updated(
                pending.copy(
                    rawRequest = "${pending.originRequest} ($clean)",
                    channel = ch ?: pending.channel,
                    account = acct ?: pending.account,
                    channelConfirmed = (ch ?: pending.channel) != null,
                ),
            )
        }

        // Concise recipient/number clarification (e.g., "+919876543210" or "Jalaj Verma")
        if ((pending.recipient == null || wordCount <= 4) &&
            !affirmWords.matches(clean) &&
            (clean.any { it.isDigit() } || (wordCount in 1..4 && pending.recipient?.let { NameMatch.score(it, clean) > 0.0 || clean.first().isUpperCase() } == true))
        ) {
            val cleanedRec = cleanRecipient(clean)
            if (!cleanedRec.isNullOrBlank()) {
                return FollowUpMerge.Updated(
                    pending.copy(
                        rawRequest = "${pending.originRequest} ($clean)",
                        recipient = cleanedRec,
                    ),
                )
            }
        }

        return FollowUpMerge.Unrelated
    }

    fun extractChannel(text: String): String? {
        for ((regex, name) in channelPatterns) {
            if (regex.containsMatchIn(text)) return name
        }
        return null
    }

    fun extractAccount(text: String): String? {
        val m = accountPattern.find(text) ?: return null
        return (m.groupValues.drop(1).firstOrNull { it.isNotBlank() })?.trim()?.lowercase()
    }

    private fun extractRecipient(text: String): String? {
        val patterns = listOf(
            // "reply to Jalaj ..."
            Regex("""\breply(?:\s+to)?\s+([+\d][\d\s()-]{2,18}|\p{L}[\p{L}\d.'-]*(?:\s+\p{L}[\p{L}\d.'-]*)?)(?=\s+(?:on|in|via|using|from|and|that|saying|asking|telling|with|:|,|$)|\s*[:,]|$)""", RegexOption.IGNORE_CASE),
            // "send hi to Jalaj and...", "send a message to Jalaj saying..."
            Regex("""\b(?:send|say)\b.*?\bto\s+([+\d][\d\s()-]{2,18}|\p{L}[\p{L}\d.'-]*(?:\s+\p{L}[\p{L}\d.'-]*)?)(?=\s+(?:on|in|via|using|from|and|that|saying|asking|telling|:|,|$)|\s*[:,!?]|$)""", RegexOption.IGNORE_CASE),
            // "In WhatsApp, send Maa: hello" / "send Jalaj: Hi..." / "text Sam yo"
            Regex("""\b(?:send|message|text|whatsapp|telegram|signal|sms|ping|dm|tell|ask)\s+(?:to\s+)?([+\d][\d\s()-]{2,18}|\p{L}[\p{L}\d.'-]*(?:\s+\p{L}[\p{L}\d.'-]*)?)(?=\s*[:,"'“]|\s+(?:on|in|via|using|from|that|saying|asking|telling|hi|hello|hey|how|about|if|whether|to|and|i|i'm|i'll|i'd|we|we're|please|thanks|thank|sorry|happy|good|yo)\b|\s*$)""", RegexOption.IGNORE_CASE),
            // Fallback single-token recipient after reply
            Regex("""\breply(?:\s+to)?\s+([+\d][\d-]{2,18}|\p{L}[\p{L}\d.'-]*)\b""", RegexOption.IGNORE_CASE),
            // Fallback single-token recipient after messaging verb ("text Jalaj something")
            Regex("""\b(?:send|message|text|whatsapp|telegram|signal|sms|ping|dm|tell|ask)\s+(?:to\s+)?([+\d][\d-]{2,18}|\p{L}[\p{L}\d.'-]*)\b""", RegexOption.IGNORE_CASE),
            // "draft a message to Jalaj..."
            Regex("""\b(?:message|text|note|msg|email)\s+(?:to|for)\s+([+\d][\d\s()-]{2,18}|\p{L}[\p{L}\d.'-]*(?:\s+\p{L}[\p{L}\d.'-]*)?)(?=\s+(?:on|in|via|using|from|saying|asking|that|about|:|,|and|$)|\s*[:,]|$)""", RegexOption.IGNORE_CASE),
        )
        for (p in patterns) {
            val m = p.find(text) ?: continue
            val candidate = cleanRecipient(m.groupValues[1])
            if (!candidate.isNullOrBlank()) return candidate
        }
        return null
    }

    private fun cleanRecipient(raw: String): String? {
        var s = raw.trim().trimEnd('.', ',', ':', ';', '!', '?')
        s = s.replace(Regex("""'s$""", RegexOption.IGNORE_CASE), "").trim()
        // Strip trailing channel/clause prepositions if captured greedily
        s = s.replace(Regex("""\s+(?:on|in|via|using|from|and|that|saying|asking|telling)\b.*$""", RegexOption.IGNORE_CASE), "").trim()
        val lower = s.lowercase()
        if (lower in setOf(
                "hi", "hello", "hey", "a", "an", "the", "message", "text", "sms", "whatsapp",
                "him", "her", "them", "me", "us", "someone", "back", "notification", "notifications",
                "if", "whether", "what", "when", "where", "why", "how", "that", "this",
            )
        ) {
            return null
        }
        return s.takeIf { it.isNotBlank() }
    }

    private fun extractClauses(text: String, recipient: String?, channel: String?): List<MessageClause> {
        // Explicit quoted body or colon payload is treated directly, while still inspecting for greeting+wellbeing if compound.
        val colonMatch = Regex("""(?:^|,\s*|\s)(?:send|message|text|whatsapp|reply|compose|draft)\b[^:"'“\n]*:\s*(.+)$""", RegexOption.IGNORE_CASE).find(text)
        val quotedMatch = Regex("""["“']([^"”']{2,})["”']""").find(text)
        val explicitPayload = colonMatch?.groupValues?.getOrNull(1)?.trim()
            ?: quotedMatch?.groupValues?.getOrNull(1)?.trim()

        if (!explicitPayload.isNullOrBlank() &&
            !Regex("""\band\s+(?:ask|tell|say|let\s+\w+\s+know)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text.substringBefore(explicitPayload))
        ) {
            return buildClauses(explicitPayload)
        }

        // Split compound instructions like "Send hi to Jalaj and ask him how he's doing"
        var body = text
        body = body.replace(Regex("""^\s*(?:please\s+|can you\s+|could you\s+|would you\s+|i\s+want\s+to\s+)+""", RegexOption.IGNORE_CASE), "")
        body = body.replace(Regex("""^\s*(?:in|on|via)\s+\w+(?:\s+\w+)?\s*,?\s*""", RegexOption.IGNORE_CASE), "")
        if (channel != null) {
            body = body.replace(Regex("""\b(?:on|in|via|using)\s+${Regex.escape(channel)}\b""", RegexOption.IGNORE_CASE), "")
        }
        body = body.replace(accountPattern, "")

        val splitRegex = Regex(
            """,?\s+\band\s+(?:also\s+)?(?=(?:ask(?:ing)?|tell(?:ing)?|say(?:ing)?|wish(?:ing)?|let(?:ting)?\s+\S+\s+know|remind(?:ing)?|check(?:ing)?|invite|thank(?:ing)?|send(?:ing)?)\b)""",
            RegexOption.IGNORE_CASE,
        )
        val rawParts = body.split(splitRegex).map { it.trim() }.filter { it.isNotBlank() }

        val clauses = mutableListOf<MessageClause>()
        for (part in rawParts) {
            var p = part
            // Strip leading messaging verbs & recipient wrappers
            p = p.replace(Regex("""^(?:send|draft|compose|prepare|write|reply(?:\s+to)?|message|text|whatsapp|telegram|signal|sms|ping|dm)\s+(?:(?:a\s+)?(?:whatsapp|telegram|signal|sms|text|message|note|msg)\s+)?""", RegexOption.IGNORE_CASE), "")
            p = p.replace(Regex("""^(?:ask(?:ing)?|tell(?:ing)?|say(?:ing)?|let(?:ting)?)\s+(?:him|her|them)\s+(?:know\s+)?(?:that\s+|if\s+|whether\s+)?""", RegexOption.IGNORE_CASE), "")
            if (recipient != null) {
                val esc = Regex.escape(recipient)
                p = p.replace(Regex("""^(?:to\s+)?$esc\b(?:\s+(?:saying|asking|telling|that|about))?\s*""", RegexOption.IGNORE_CASE), "")
                p = p.replace(Regex("""\bto\s+$esc\b""", RegexOption.IGNORE_CASE), "")
            }
            p = p.replace(Regex("""^(?:(?:a|an)\s+)?(?:whatsapp|telegram|signal|sms|text|message|note|msg)\s+""", RegexOption.IGNORE_CASE), "")
            p = p.replace(Regex("""^(?:saying|asking|telling|that|about)\s+""", RegexOption.IGNORE_CASE), "")
            p = p.trim().trimEnd('.', ',', ';')
            if (p.isNotBlank() && p.lowercase() !in setOf("him", "her", "them", "me", "us", "it")) {
                clauses += buildClause(p)
            }
        }
        return clauses
    }

    private fun buildClauses(raw: String): List<MessageClause> {
        val parts = raw.split(Regex("""[,;.!?]+""")).map { it.trim() }.filter { it.isNotBlank() }
        return if (parts.size > 1) parts.map(::buildClause) else listOf(buildClause(raw))
    }

    private fun buildClause(raw: String): MessageClause {
        val kind = when {
            greetingRegex.containsMatchIn(raw) && !wellBeingRegex.containsMatchIn(raw) && raw.split(Regex("\\s+")).size <= 3 ->
                ClauseKind.Greeting
            wellBeingRegex.containsMatchIn(raw) ->
                ClauseKind.WellBeing
            else -> ClauseKind.Content
        }
        return MessageClause(raw = raw, kind = kind, tokens = contentTokens(raw))
    }

    private fun contentTokens(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("""[^\p{L}\d\s]"""), " ")
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() && it !in stopWords }
            .toSet()

    fun validateDraft(goal: StructuredMessageGoal, draft: String?): ValidationResult {
        val text = draft?.trim().orEmpty()
        if (text.isBlank()) {
            return ValidationResult.Invalid("Draft message text is empty. Preserve all requested points before sending.")
        }
        if (goal.contentClauses.isEmpty()) return ValidationResult.Valid

        val missing = mutableListOf<String>()
        val draftTokens = contentTokens(text)
        for (clause in goal.contentClauses) {
            val matched = when (clause.kind) {
                ClauseKind.Greeting -> greetingRegex.containsMatchIn(text)
                ClauseKind.WellBeing -> wellBeingRegex.containsMatchIn(text)
                ClauseKind.Content -> {
                    if (clause.tokens.isEmpty()) {
                        text.contains(clause.raw, ignoreCase = true)
                    } else {
                        val hits = clause.tokens.count { tok ->
                            tok in draftTokens || draftTokens.any { dt -> dt.startsWith(tok) || tok.startsWith(dt) }
                        }
                        val needed = if (clause.tokens.size <= 2) clause.tokens.size else (clause.tokens.size * 2 + 2) / 3
                        hits >= needed
                    }
                }
            }
            if (!matched) missing += clause.raw
        }

        return if (missing.isEmpty()) {
            ValidationResult.Valid
        } else {
            ValidationResult.Invalid(
                "Incomplete draft: missing requested point(s) [${missing.joinToString("; ")}]. " +
                    "Preserve every requested point in one complete message (e.g. greeting and question).",
            )
        }
    }

    fun validateRecipient(
        goal: StructuredMessageGoal,
        target: String?,
        resolvedNumber: String? = null,
    ): ValidationResult {
        val expected = goal.recipient?.trim().takeIf { !it.isNullOrBlank() } ?: return ValidationResult.Valid
        val actual = target?.trim().orEmpty()
        if (actual.isBlank()) {
            return ValidationResult.Invalid("Recipient is missing. Resolve and specify '$expected' before acting.")
        }
        // Exact/normalized phone number match
        val expectedDigits = expected.filter(Char::isDigit)
        val actualDigits = actual.filter(Char::isDigit)
        if (expectedDigits.length >= 3 && actualDigits == expectedDigits) return ValidationResult.Valid
        if (resolvedNumber != null) {
            val resolvedDigits = resolvedNumber.filter(Char::isDigit)
            if (resolvedDigits.length >= 3 && actualDigits == resolvedDigits) return ValidationResult.Valid
        }
        // Contact name match
        if (actual.equals(expected, ignoreCase = true)) return ValidationResult.Valid
        // If resolvedNumber is known, actual might be the resolved name or number
        return ValidationResult.Invalid("Recipient mismatch: expected '$expected'${resolvedNumber?.let { " ($it)" } ?: ""}, got '$actual'.")
    }

    fun validateChannel(goal: StructuredMessageGoal, toolChannel: String?): ValidationResult {
        if (goal.channel == null || !goal.channelConfirmed) {
            return ValidationResult.Invalid(
                "Channel is ambiguous. Ask the user which channel to use before acting; never infer SMS as a substitute.",
            )
        }
        if (toolChannel != null && !goal.channel.equals(toolChannel, ignoreCase = true)) {
            return ValidationResult.Invalid(
                "Channel mismatch: user requested ${goal.channel}, not $toolChannel. Never switch channels silently.",
            )
        }
        return ValidationResult.Valid
    }

    fun validateAccount(
        goal: StructuredMessageGoal,
        accountArg: String?,
        profileArg: String? = null,
    ): ValidationResult {
        val expectedAcct = goal.account?.trim()?.takeIf { it.isNotBlank() }
        val actualAcct = accountArg?.trim()?.takeIf { it.isNotBlank() }
        if (expectedAcct != null && actualAcct != null && !expectedAcct.equals(actualAcct, ignoreCase = true)) {
            return ValidationResult.Invalid("Account mismatch: expected '$expectedAcct', got '$actualAcct'.")
        }
        val expectedProfile = goal.profile?.trim()?.takeIf { it.isNotBlank() }
        val actualProfile = profileArg?.trim()?.takeIf { it.isNotBlank() }
        if (expectedProfile != null && actualProfile != null && !expectedProfile.equals(actualProfile, ignoreCase = true)) {
            return ValidationResult.Invalid("Profile mismatch: expected '$expectedProfile', got '$actualProfile'.")
        }
        return ValidationResult.Valid
    }

    fun validateOperatorTask(
        goal: StructuredMessageGoal,
        task: String?,
        channelArg: String? = null,
        recipientArg: String? = null,
        messageArg: String? = null,
        accountArg: String? = null,
        profileArg: String? = null,
    ): ValidationResult {
        val t = task?.trim().orEmpty()
        if (t.isBlank()) return ValidationResult.Invalid("operate_phone task is empty.")

        // Check channel
        val taskChannel = channelArg?.trim()?.takeIf { it.isNotBlank() }?.let { extractChannel(it) ?: it } ?: extractChannel(t)
        if (goal.requiresSend || goal.requiresDraft) {
            if (goal.channel == null || !goal.channelConfirmed) {
                return ValidationResult.Invalid(
                    "Channel is ambiguous. Ask the user which channel to use before running operate_phone; never guess or infer SMS.",
                )
            }
            if (taskChannel != null && !taskChannel.equals(goal.channel, ignoreCase = true)) {
                return ValidationResult.Invalid(
                    "operate_phone targets $taskChannel, but the requested channel is ${goal.channel}.",
                )
            }
            if (taskChannel == null && !t.contains(goal.channel, ignoreCase = true)) {
                return ValidationResult.Invalid(
                    "operate_phone task must preserve the requested channel (${goal.channel}).",
                )
            }
        }

        // Check account and profile if specified
        val acctCheck = validateAccount(goal, accountArg, profileArg)
        if (acctCheck is ValidationResult.Invalid) return acctCheck
        if (goal.account != null && accountArg.isNullOrBlank() && !t.contains(goal.account, ignoreCase = true)) {
            return ValidationResult.Invalid(
                "operate_phone task must preserve the requested account (${goal.account}).",
            )
        }

        // Check recipient
        if (goal.recipient != null) {
            val recText = recipientArg?.trim()?.takeIf { it.isNotBlank() }
            if (recText != null) {
                val recCheck = validateRecipient(goal, recText)
                if (recCheck is ValidationResult.Invalid) return recCheck
            } else if (!t.contains(goal.recipient, ignoreCase = true)) {
                val words = t.split(Regex("\\s+")).filter { it.isNotBlank() }
                val matched = words.any { NameMatch.score(goal.recipient, it) >= 0.75 }
                if (!matched) {
                    return ValidationResult.Invalid(
                        "operate_phone task must preserve the recipient '${goal.recipient}'.",
                    )
                }
            }
        }

        val draftToCheck = messageArg?.trim()?.takeIf { it.isNotBlank() } ?: t

        // Prevent open/draft downgrade on Send, or accidental send on Draft
        if (goal.requiresSend) {
            val openOnly = Regex("""^\s*(?:open|show|view|go to)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t) &&
                !Regex("""\b(?:send|reply|submit|type)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
            if (openOnly) {
                return ValidationResult.Invalid(REDIRECT)
            }
            val draftCheck = validateDraft(goal, draftToCheck)
            if (draftCheck is ValidationResult.Invalid) return draftCheck
        } else if (goal.requiresDraft) {
            if (Regex("""\b(?:send|submit|tap send)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t) &&
                !Regex("""\b(?:do not|don't|without)\s+send\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
            ) {
                return ValidationResult.Invalid("User asked to draft only, not send. Keep the message in draft without sending.")
            }
            val draftCheck = validateDraft(goal, draftToCheck)
            if (draftCheck is ValidationResult.Invalid) return draftCheck
        }

        return ValidationResult.Valid
    }
}

/** Set only by the agent after goal validation. Never accept an identity from tool arguments. */
class SendGoalContext internal constructor(val fingerprint: String) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SendGoalContext>
}
