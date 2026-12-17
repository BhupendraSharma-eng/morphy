package bhupendra.morphy.core.operator

import bhupendra.morphy.core.agent.MessageGoal
import bhupendra.morphy.core.text.NameMatch

/** Evidence-bound outcome status for messaging tasks. */
enum class MessageStatus(val wire: String) {
    Submitted("submitted"),
    Sent("sent"),
    Unknown("unknown"),
    Blocked("blocked"),
}

enum class ClauseKind { Greeting, Literal, StatementOrQuestion }

data class DraftClause(
    val raw: String,
    val kind: ClauseKind,
    val keywords: Set<String>,
)

/**
 * Structured representation of a messaging task so validation, approval, single-submission tracking,
 * and post-send verification operate against the user's goal rather than model claims.
 */
data class MessagingGoal(
    val rawTask: String,
    val channel: String? = null,
    val recipient: String? = null,
    val account: String? = null,
    val explicitDraft: String? = null,
    val clauses: List<DraftClause> = emptyList(),
    val profile: String? = null,
) {
    companion object {
        private data class ChannelAlias(val canonical: String, val pattern: Regex)

        private val CHANNELS = listOf(
            ChannelAlias("WhatsApp", Regex("\\b(?:whatsapp|wa)\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Telegram", Regex("\\btelegram\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Signal", Regex("\\bsignal\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Slack", Regex("\\bslack\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Discord", Regex("\\bdiscord\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Instagram", Regex("\\b(?:instagram|insta)\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Messenger", Regex("\\b(?:facebook\\s+messenger|messenger)\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Teams", Regex("\\b(?:microsoft\\s+teams|teams)\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Gmail", Regex("\\bgmail\\b", RegexOption.IGNORE_CASE)),
            ChannelAlias("Email", Regex("\\b(?:e-?mail)\\b", RegexOption.IGNORE_CASE)),
            // Only treated as requested when explicitly named; never inferred as a fallback.
            ChannelAlias("Messages", Regex("\\b(?:sms|google\\s+messages|messages\\s+app)\\b", RegexOption.IGNORE_CASE)),
        )

        private val NON_SEND_INTENT = Regex(
            """^\s*(?:open|show|read|check|view|find|search|look|summarize|summarise)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val MONEY_OR_GENERIC_SEND = Regex(
            """^\s*send\s+(?:it|this|that|them|money|payment|pay|cash|upi|\₹|\$|\d+|then\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val IN_CHANNEL_SEND = Regex(
            """^\s*(?:please\s+)?(?:in|on|via|using)\s+([A-Za-z][A-Za-z0-9 ._-]{1,30}?)[,:]\s*(?:send|text|message|reply|write|tell|ask)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val COLON_TARGET = Regex(
            """^\s*([^:]{1,60}?)\s*:\s*(.+)$""",
        )
        private val VERB_RECIPIENT_DELIMITED = Regex(
            """^\s*(?:please\s+)?(?:text|message|whatsapp|dm|ping|reply\s+to|write\s+to)\s+([A-Za-z][\p{L}0-9._-]*(?:\s+(?!on\b|in\b|via\b|using\b|saying\b|that\b)[A-Za-z][\p{L}0-9._-]*)?)(?:\s+(?:on|in|via|using)\s+[A-Za-z][A-Za-z0-9 ._-]{1,24})?\s*(?:saying\b|that\b|:|,)\s*(.*)$""",
            RegexOption.IGNORE_CASE,
        )
        private val VERB_RECIPIENT_PLAIN = Regex(
            """^\s*(?:please\s+)?(?:text|message|whatsapp|dm|ping|reply\s+to|write\s+to)\s+([A-Za-z][\p{L}0-9._-]*(?:\s+(?!on\b|in\b|via\b|using\b|and\b|asking\b|telling\b|saying\b)[A-Za-z][\p{L}0-9._-]*(?=\s+(?:and|asking|telling|saying|on|in|via|using)\b))?)(?:\s+(?:on|in|via|using)\s+[A-Za-z][A-Za-z0-9 ._-]{1,24})?(?:\s+(.*))?$""",
            RegexOption.IGNORE_CASE,
        )
        private val SEND_WHAT_TO_RECIPIENT = Regex(
            """^\s*(?:please\s+)?send\s+(?:(?:a\s+)?(?:message|text|note|reply)\s+to\s+|(.+?)\s+to\s+)([A-Za-z][\p{L}0-9._-]*(?:\s+(?!and\b|on\b|in\b|via\b|using\b|saying\b|that\b|with\b|about\b)[A-Za-z][\p{L}0-9._-]*)?)(?:\s+(?:on|in|via|using)\s+[A-Za-z][A-Za-z0-9 ._-]{1,24})?(?:\s*,\s*(?:and\s+)?(.*)|\s*[:-]\s*(.*)|\s+(?:and|saying|that)\s+(.+))?$""",
            RegexOption.IGNORE_CASE,
        )
        private val TELL_RECIPIENT = Regex(
            """^\s*(?:please\s+)?(?:tell|ask)\s+([A-Za-z][\p{L}0-9._-]*(?:\s+(?!on\b|in\b|via\b|using\b|that\b|to\b|saying\b)[A-Za-z][\p{L}0-9._-]*)?)(?:\s+(?:on|in|via|using)\s+[A-Za-z][A-Za-z0-9 ._-]{1,24})?(?:\s+(?:that|to|saying)\s+|\s*[:,-]\s*)(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val CHANNEL_PHRASE = Regex(
            """\b(?:in|on|via|using)\s+(whatsapp|telegram|signal|slack|discord|instagram|insta|messenger|teams|gmail|e-?mail|sms|google\s+messages|messages)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val CLAUSE_SPLIT = Regex(
            """\s*(?:,\s*and\s+|;\s*|\band\s+(?=(?:ask|tell|say|wish|let|remind|check|mention|invite|thank|update)\b))""",
            RegexOption.IGNORE_CASE,
        )
        private val LEADING_SPEECH_ACT = Regex(
            """^(?:(?:also\s+)?(?:ask|tell|say|wish|let|remind|check\s+with|mention(?:\s+to)?|invite|thank|update)\s+(?:(?:him|her|them)\s+)?)?(?:(?:that|if|whether|to|saying)\s+)?""",
            RegexOption.IGNORE_CASE,
        )
        private val TRAILING_CLAUSE_NOISE = Regex("""^(?:him|her|them)\s+""", RegexOption.IGNORE_CASE)
        private val GREETINGS = setOf("hi", "hello", "hey", "namaste", "greetings")
        private val STOP_RECIPIENTS = setOf("me", "us", "user", "it", "them", "this", "that", "him", "her", "someone", "anyone")
        private val STOP_WORDS = setOf(
            "a", "an", "the", "to", "for", "of", "and", "or", "is", "am", "are", "was", "were", "be",
            "he", "she", "they", "him", "her", "them", "his", "their", "you", "your", "i", "my", "me",
            "it", "its", "if", "whether", "that", "this", "just", "please", "also", "him/her",
        )
        private val SHORT_KEEP_STOP = setOf("a", "an", "the", "to", "is", "am", "are", "it")

        fun normalizeText(raw: String): String = raw
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .trim()

        fun detectChannel(text: String): String? {
            val norm = normalizeText(text)
            for (c in CHANNELS) {
                if (c.pattern.containsMatchIn(norm)) return c.canonical
            }
            return null
        }

        fun parse(
            task: String,
            channelArg: String? = null,
            recipientArg: String? = null,
            draftArg: String? = null,
            accountArg: String? = null,
            profileArg: String? = null,
        ): MessagingGoal? {
            val norm = normalizeText(task)
            if (norm.isBlank()) return null

            val explicitChannel = channelArg?.trim()?.takeIf { it.isNotEmpty() }?.let { detectChannel(it) ?: it }
            val explicitRecipient = recipientArg?.trim()?.takeIf { it.isNotEmpty() }
            val explicitDraft = draftArg?.trim()?.takeIf { it.isNotEmpty() }?.let(::stripQuotes)
            val explicitAccount = accountArg?.trim()?.takeIf { it.isNotEmpty() }
            val explicitProfile = profileArg?.trim()?.takeIf { it.isNotEmpty() }

            if (explicitRecipient == null && explicitDraft == null &&
                (NON_SEND_INTENT.containsMatchIn(norm) || MONEY_OR_GENERIC_SEND.containsMatchIn(norm))
            ) {
                return null
            }

            val requested = MessageGoal.requested(norm)
            var channel = explicitChannel ?: detectChannel(norm)
            var recipient: String? = null
            var bodyPart: String? = null

            val inChannelMatch = IN_CHANNEL_SEND.matchEntire(norm)
            if (inChannelMatch != null) {
                val rawChan = inChannelMatch.groupValues[1].trim()
                channel = channel ?: detectChannel(rawChan) ?: rawChan
                val rest = inChannelMatch.groupValues[2].trim()
                val colon = COLON_TARGET.matchEntire(rest)
                if (colon != null) {
                    recipient = cleanRecipient(colon.groupValues[1])
                    bodyPart = colon.groupValues[2].trim()
                } else {
                    val prefixed = if (rest.startsWith("to ", ignoreCase = true)) "reply $rest" else "send $rest"
                    val parsed = parseRecipientAndBody(prefixed)
                    recipient = parsed.first
                    bodyPart = parsed.second
                }
            } else {
                val parsed = parseRecipientAndBody(norm)
                recipient = parsed.first
                bodyPart = parsed.second
            }

            val resolvedRecipient = explicitRecipient ?: recipient
            if (explicitRecipient == null && explicitDraft == null) {
                if (!requested && resolvedRecipient == null) return null
                if (resolvedRecipient != null && resolvedRecipient.lowercase() in STOP_RECIPIENTS && !requested) return null
            }

            val cleanedBody = bodyPart?.let(::stripChannelPhrase)?.trim()?.takeIf { it.isNotEmpty() }
            val literal = explicitDraft ?: cleanedBody?.takeIf { isSingleLiteral(norm, it) }?.let(::stripQuotes)
            val clauses = when {
                explicitDraft != null -> buildClauses(explicitDraft, isExplicitLiteral = true)
                cleanedBody != null -> buildClauses(cleanedBody, literal != null)
                else -> emptyList()
            }

            return MessagingGoal(
                rawTask = norm,
                channel = channel,
                recipient = resolvedRecipient,
                account = explicitAccount,
                explicitDraft = literal,
                clauses = clauses,
                profile = explicitProfile,
            )
        }

        private fun parseRecipientAndBody(text: String): Pair<String?, String?> {
            SEND_WHAT_TO_RECIPIENT.matchEntire(text)?.let { m ->
                val part1 = m.groupValues[1].trim()
                val who = cleanRecipient(m.groupValues[2])
                val tail = m.groupValues[3].ifBlank { m.groupValues[4] }.ifBlank { m.groupValues[5] }.trim()
                if (who != null && who.lowercase() !in STOP_RECIPIENTS) {
                    val combined = listOf(part1, tail).filter { it.isNotBlank() }.joinToString(" and ").ifBlank { null }
                    return who to combined
                }
            }
            VERB_RECIPIENT_DELIMITED.matchEntire(text)?.let { m ->
                val who = cleanRecipient(m.groupValues[1])
                val body = m.groupValues[2].trim().ifBlank { null }
                if (who != null && who.lowercase() !in STOP_RECIPIENTS) {
                    return who to body
                }
            }
            VERB_RECIPIENT_PLAIN.matchEntire(text)?.let { m ->
                val who = cleanRecipient(m.groupValues[1])
                val body = m.groupValues[2].trim().ifBlank { null }
                if (who != null && who.lowercase() !in STOP_RECIPIENTS) {
                    return who to body
                }
            }
            TELL_RECIPIENT.matchEntire(text)?.let { m ->
                val who = cleanRecipient(m.groupValues[1])
                val body = m.groupValues[2].trim().ifBlank { null }
                if (who != null && who.lowercase() !in STOP_RECIPIENTS) {
                    return who to body
                }
            }
            return null to null
        }

        private fun cleanRecipient(raw: String): String? {
            val cleaned = raw.trim()
                .replace(Regex("""^(?:to|with)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""[,.:;!?]+$"""), "")
                .trim()
            return cleaned.takeIf { it.isNotBlank() }
        }

        private fun stripChannelPhrase(text: String): String =
            CHANNEL_PHRASE.replace(text, " ").replace(Regex("\\s+"), " ").trim()

        private fun stripQuotes(text: String): String {
            val t = text.trim()
            return if ((t.startsWith("\"") && t.endsWith("\"") && t.length >= 2) ||
                (t.startsWith("'") && t.endsWith("'") && t.length >= 2)
            ) {
                t.substring(1, t.length - 1).trim()
            } else t
        }

        private fun isSingleLiteral(fullTask: String, body: String): Boolean {
            if (fullTask.contains(":") || body.startsWith("\"") || body.startsWith("'")) return true
            return !CLAUSE_SPLIT.containsMatchIn(body) && !LEADING_SPEECH_ACT.matches(body)
        }

        fun buildClauses(body: String, isExplicitLiteral: Boolean): List<DraftClause> {
            val stripped = stripQuotes(body).trim().trimEnd('.')
            if (stripped.isBlank()) return emptyList()
            val parts = if (isExplicitLiteral && !CLAUSE_SPLIT.containsMatchIn(stripped)) {
                listOf(stripped)
            } else {
                stripped.split(CLAUSE_SPLIT).map { it.trim() }.filter { it.isNotBlank() }
            }
            return parts.mapNotNull { part ->
                val normalizedPart = LEADING_SPEECH_ACT.replace(part, "")
                    .let { TRAILING_CLAUSE_NOISE.replace(it, "") }
                    .trim()
                    .ifBlank { part }
                val tokens = tokenize(normalizedPart)
                val isGreeting = tokens.size == 1 && tokens.first() in GREETINGS
                when {
                    isGreeting -> DraftClause(normalizedPart, ClauseKind.Greeting, tokens)
                    isExplicitLiteral && parts.size == 1 -> {
                        val kw = significantKeywords(normalizedPart, shortAllow = true)
                        DraftClause(normalizedPart, ClauseKind.Literal, kw)
                    }
                    else -> {
                        val kw = significantKeywords(normalizedPart, shortAllow = tokens.size <= 3)
                        if (kw.isEmpty()) null else DraftClause(normalizedPart, ClauseKind.StatementOrQuestion, kw)
                    }
                }
            }
        }

        internal fun tokenize(text: String): Set<String> {
            val expanded = expandContractions(normalizeText(text).lowercase())
            return Regex("[a-z0-9]+").findAll(expanded).map { it.value }.toSet()
        }

        internal fun orderedTokens(text: String): List<String> {
            val expanded = expandContractions(normalizeText(text).lowercase())
            return Regex("[a-z0-9]+").findAll(expanded).map { it.value }.toList()
        }

        private fun expandContractions(s: String): String = s
            .replace("'s", " is")
            .replace("'re", " are")
            .replace("'m", " am")
            .replace("'ve", " have")
            .replace("'ll", " will")
            .replace("n't", " not")

        private fun significantKeywords(text: String, shortAllow: Boolean): Set<String> {
            val tokens = tokenize(text)
            val stop = if (shortAllow) SHORT_KEEP_STOP else STOP_WORDS
            return tokens.filterNot { it in stop }.toSet().ifEmpty { tokens }
        }
    }
}

/** Parsed element from [ScreenSnapshot.tree]. */
data class ScreenElement(
    val id: Int,
    val role: String,
    val label: String,
    val hint: String?,
    val flags: Set<String>,
    val rawLine: String,
) {
    val isPassword: Boolean
        get() = "password" in flags || label == "••••"

    val isEditable: Boolean
        get() = !isPassword && (
            role.equals("Field", ignoreCase = true) ||
                role.equals("EditText", ignoreCase = true) ||
                "edit" in flags ||
                "type" in flags
            )

    val isDisabled: Boolean
        get() = "disabled" in flags

    val isSearchLike: Boolean
        get() {
            val combined = "$label ${hint.orEmpty()}".lowercase()
            return SEARCH_HINT.containsMatchIn(combined)
        }

    val isRecipientField: Boolean
        get() {
            val combined = "$label ${hint.orEmpty()}".lowercase()
            return isEditable && RECIPIENT_FIELD_HINT.containsMatchIn(combined)
        }

    /** Visible user text inside an editable compose field (null when only a placeholder is shown). */
    fun editableDraftText(): String? {
        if (!isEditable || isSearchLike || isRecipientField) return null
        val t = MessagingGoal.normalizeText(label)
        if (t.isBlank()) return null
        if (hint != null && t.equals(MessagingGoal.normalizeText(hint), ignoreCase = true)) return null
        if (hint == null && isPlaceholderDraft(t)) return null
        return t
    }

    companion object {
        private val LINE = Regex(
            """^\s*\[(\d+)]\s+([A-Za-z0-9_]+)(?:\s+"([^"]*)")?(?:\s+\(hint:\s*([^)]*)\))?(?:\s+[\({]([^)}]+)[\)}])?\s*$""",
        )
        private val SEARCH_HINT = Regex("""\b(?:search|find|filter|lookup)\b""", RegexOption.IGNORE_CASE)
        private val RECIPIENT_FIELD_HINT = Regex("""^(?:to|recipient|phone|contact)\b""", RegexOption.IGNORE_CASE)

        fun parseTree(tree: String): List<ScreenElement> = tree.lineSequence().mapNotNull { line ->
            val m = LINE.matchEntire(line) ?: return@mapNotNull null
            val id = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val role = m.groupValues[2]
            val label = m.groupValues[3]
            val hint = m.groupValues[4].takeIf { it.isNotBlank() }
            val flags = m.groupValues[5]
                .split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()
            ScreenElement(id, role, label, hint, flags, line)
        }.toList()
    }
}

private val PLACEHOLDER_DRAFTS = setOf(
    "", "message", "type a message", "write a message", "send a message",
    "text message", "type message", "type here", "enter message",
    "chat", "sms", "mms", "reply", "add a message", "search",
)

internal fun isPlaceholderDraft(text: String): Boolean {
    val norm = MessagingGoal.normalizeText(text).lowercase().trimEnd('.', '…')
    return norm in PLACEHOLDER_DRAFTS
}

fun isSearchInput(target: Target?, snapshot: ScreenSnapshot): Boolean {
    if (target == null) return false
    val el = ScreenElement.parseTree(snapshot.tree).firstOrNull { it.id == target.id }
    if (el != null) return el.isSearchLike
    return Regex("""\b(?:search|find|filter|lookup)\b""", RegexOption.IGNORE_CASE).containsMatchIn(target.label)
}

fun isSendActionTarget(target: Target?): Boolean =
    target != null && SEND_TARGET_REGEX.containsMatchIn(target.label)

fun isTargetDisabled(id: Int, snapshot: ScreenSnapshot): Boolean =
    ScreenElement.parseTree(snapshot.tree).firstOrNull { it.id == id }?.isDisabled == true

fun isPreDispatchFailure(actOutcome: String): Boolean {
    val lower = actOutcome.trim().lowercase()
    return lower.startsWith("no element") ||
        lower == "stale observation" ||
        lower.startsWith("refused:")
}

private val SEND_TARGET_REGEX = Regex("""\b(?:send)\b""", RegexOption.IGNORE_CASE)
private val GREETING_EQUIVALENTS = setOf("hi", "hello", "hey", "namaste", "greetings")
private val WELLBEING_EQUIVALENTS = setOf("doing", "going", "been", "are", "feeling", "well", "ok", "okay")
private val NON_MESSAGING_APPS = setOf("launcher", "morphy", "morphy home", "home", "unknown", "stopped", "ended", "unavailable", "secure")

sealed interface PreSendValidation {
    data class Valid(val draft: String) : PreSendValidation
    data class Invalid(val reason: String) : PreSendValidation
}

/**
 * Validates channel, active conversation recipient, and complete message draft before allowing Send.
 */
fun validateBeforeSend(
    snapshot: ScreenSnapshot,
    goal: MessagingGoal?,
    trackedDraft: String?,
): PreSendValidation {
    val appLower = snapshot.app.trim().lowercase()
    if (appLower in NON_MESSAGING_APPS || appLower.contains("launcher") || appLower.contains("morphy")) {
        return PreSendValidation.Invalid(
            "Refused before Send: current screen '${snapshot.app}' is not a messaging conversation.",
        )
    }
    goal?.channel?.let { expectedChannel ->
        if (!channelMatchesApp(expectedChannel, snapshot.app)) {
            return PreSendValidation.Invalid(
                "Refused before Send: current app '${snapshot.app}' does not match requested channel '$expectedChannel'.",
            )
        }
    }

    val elements = ScreenElement.parseTree(snapshot.tree)
    val composeFields = elements.filter { it.isEditable && !it.isSearchLike && !it.isRecipientField }
    if (elements.isNotEmpty() && composeFields.isEmpty()) {
        return PreSendValidation.Invalid(
            "Refused before Send: no message input field is open on this screen. Open the conversation first.",
        )
    }

    goal?.recipient?.let { expectedRecipient ->
        if (!recipientConfirmedOnScreen(expectedRecipient, elements, snapshot.tree)) {
            return PreSendValidation.Invalid(
                "Refused before Send: target recipient '$expectedRecipient' is not confirmed in the active conversation.",
            )
        }
    }

    val observedDraft = composeFields.firstNotNullOfOrNull { it.editableDraftText() }
    val hasExplicitEmptyField = composeFields.isNotEmpty() && observedDraft == null
    val effectiveDraft = when {
        hasExplicitEmptyField -> null
        observedDraft != null && trackedDraft != null &&
            (observedDraft.equals(trackedDraft, ignoreCase = true) ||
                (observedDraft.length >= 75 && trackedDraft.startsWith(observedDraft.take(75)))) -> trackedDraft
        observedDraft != null -> observedDraft
        else -> trackedDraft?.takeIf { it.isNotBlank() && !isPlaceholderDraft(it) }
    }

    if (effectiveDraft.isNullOrBlank()) {
        return PreSendValidation.Invalid(
            "Refused before Send: the message draft is empty or still shows a placeholder. Type the complete message first.",
        )
    }

    if (goal != null && goal.clauses.isNotEmpty()) {
        val missing = missingClauses(effectiveDraft, goal.clauses)
        if (missing.isNotEmpty()) {
            return PreSendValidation.Invalid(
                "Refused before Send: draft \"${effectiveDraft.take(80)}\" does not preserve all requested parts " +
                    "(missing: ${missing.joinToString("; ") { it.raw }}). Update the draft first.",
            )
        }
    }

    return PreSendValidation.Valid(effectiveDraft)
}

internal fun channelMatchesApp(expectedChannel: String, screenApp: String): Boolean {
    val exp = expectedChannel.trim().lowercase()
    val app = screenApp.trim().lowercase()
    if (app.isBlank() || app in NON_MESSAGING_APPS) return false
    if (app.contains(exp) || exp.contains(app)) return true
    return when (exp) {
        "messages", "sms" -> app.contains("message") || app.contains("sms") || app.contains("messaging")
        "whatsapp" -> app.contains("whatsapp")
        "email", "gmail" -> app.contains("mail") || app.contains("gmail")
        else -> false
    }
}

internal fun recipientMatchesOnScreen(expectedRecipient: String, snapshot: ScreenSnapshot): Boolean {
    val elements = ScreenElement.parseTree(snapshot.tree)
    return recipientConfirmedOnScreen(expectedRecipient, elements, snapshot.tree)
}

private fun recipientConfirmedOnScreen(
    expectedRecipient: String,
    elements: List<ScreenElement>,
    rawTree: String,
): Boolean {
    if (elements.isEmpty()) return nameMatches(expectedRecipient, rawTree)
    val composeIdx = elements.indexOfFirst { it.isEditable && !it.isSearchLike && !it.isRecipientField }
    val candidates = elements.filterIndexed { idx, el ->
        val beforeCompose = composeIdx < 0 || idx < composeIdx
        (el.isRecipientField || (!el.isEditable && !isSendActionTarget(Target(el.id, el.label)))) && beforeCompose
    }
    return candidates.any { nameMatches(expectedRecipient, it.label) }
}

private fun nameMatches(expected: String, candidate: String): Boolean {
    val exp = MessagingGoal.normalizeText(expected).lowercase()
    val cand = MessagingGoal.normalizeText(candidate).lowercase()
    if (exp.isBlank() || cand.isBlank()) return false
    if (Regex("""\b${Regex.escape(exp)}\b""").containsMatchIn(cand)) return true
    return NameMatch.score(exp, cand) >= 0.75
}

internal fun missingClauses(draft: String, clauses: List<DraftClause>): List<DraftClause> {
    val tokens = MessagingGoal.tokenize(draft)
    return clauses.filterNot { clauseMatches(tokens, it) }
}

private fun clauseMatches(draftTokens: Set<String>, clause: DraftClause): Boolean {
    if (clause.kind == ClauseKind.Greeting) {
        return draftTokens.any { it in GREETING_EQUIVALENTS || it in clause.keywords }
    }
    val required = clause.keywords
    if (required.isEmpty()) return true
    // Support natural 3rd-to-2nd person phrasing like "how he's doing" -> "how are you doing?" / "how are you?" / "how's it going?"
    if ("how" in required && "doing" in required) {
        val hasHow = "how" in draftTokens
        val hasWellbeing = draftTokens.any { it in WELLBEING_EQUIVALENTS }
        if (hasHow && hasWellbeing) return true
    }
    return required.all { kw ->
        kw in draftTokens || (kw in GREETING_EQUIVALENTS && draftTokens.any { it in GREETING_EQUIVALENTS })
    }
}

data class PostSendEvidence(
    val status: MessageStatus,
    val detail: String,
    val summary: String,
)

private val SEND_ERROR_BANNER = Regex(
    """\b(?:message not sent|couldn't send|could not send|failed to send|not sent|send failed|tap to retry)\b""",
    RegexOption.IGNORE_CASE,
)

/**
 * Evaluates post-send UI evidence by comparing pre-send and post-send screen snapshots.
 * Never promotes an unverified send tap to [MessageStatus.Sent].
 */
fun evaluatePostSend(
    preSend: ScreenSnapshot?,
    postSend: ScreenSnapshot,
    goal: MessagingGoal?,
    draft: String,
    prior: PostSendEvidence? = null,
): PostSendEvidence {
    val targetDesc = buildString {
        goal?.recipient?.let { append(" to $it") }
        goal?.channel?.let { append(" on $it") }
    }
    val appLower = postSend.app.trim().lowercase()
    if (appLower in setOf("unknown", "unavailable", "stopped", "ended", "secure") ||
        postSend.tree.contains("not readable", ignoreCase = true) ||
        postSend.tree.contains("host disconnected", ignoreCase = true)
    ) {
        return PostSendEvidence(
            MessageStatus.Unknown,
            "post-send screen '${postSend.app}' could not be read",
            "Send was tapped$targetDesc, but the screen could not be read afterwards. Check the conversation before retrying.",
        )
    }

    val newError = SEND_ERROR_BANNER.containsMatchIn(postSend.tree) &&
        (preSend == null || !SEND_ERROR_BANNER.containsMatchIn(preSend.tree))
    if (newError) {
        return PostSendEvidence(
            MessageStatus.Unknown,
            "an error or retry prompt appeared after Send",
            "Send was tapped$targetDesc, but the app reported a send failure. Check the conversation before retrying.",
        )
    }

    val postElements = ScreenElement.parseTree(postSend.tree)
    val preElements = preSend?.let { ScreenElement.parseTree(it.tree) }.orEmpty()

    val composeStillHasDraft = postElements.any { el ->
        el.editableDraftText()?.let { draftMatchesNode(draft, it) } == true
    }

    val preTranscriptCount = preElements.count { !it.isEditable && !isSendActionTarget(Target(it.id, it.label)) && draftMatchesNode(draft, it.label, goal) }
    val postTranscriptCount = postElements.count { !it.isEditable && !isSendActionTarget(Target(it.id, it.label)) && draftMatchesNode(draft, it.label, goal) }

    val channelOk = goal?.channel == null || channelMatchesApp(goal.channel, postSend.app)
    val recipientOk = goal?.recipient == null || recipientConfirmedOnScreen(goal.recipient, postElements, postSend.tree)

    if (!composeStillHasDraft && channelOk && recipientOk &&
        preSend != null && postTranscriptCount > preTranscriptCount
    ) {
        return PostSendEvidence(
            MessageStatus.Sent,
            "outbound message observed in conversation and draft cleared",
            "Sent$targetDesc: “${draft.take(100)}” (observed in the conversation; delivery not confirmed).",
        )
    }

    if (prior?.status == MessageStatus.Sent) return prior

    if (composeStillHasDraft) {
        return PostSendEvidence(
            MessageStatus.Unknown,
            "draft is still present in the message input field",
            "Send was tapped$targetDesc, but the draft still appears unsent in the message field. Check the conversation before retrying.",
        )
    }

    val composeCleared = postElements.any { it.isEditable && !it.isSearchLike && !it.isRecipientField && it.editableDraftText() == null }
    if (composeCleared && channelOk && recipientOk) {
        return PostSendEvidence(
            MessageStatus.Submitted,
            "send was tapped and draft cleared, but outbound message text was not observed",
            "Send was tapped$targetDesc and the draft cleared, but the outbound message was not observed in the conversation. Check the chat to confirm.",
        )
    }

    return PostSendEvidence(
        MessageStatus.Unknown,
        "screen did not change noticeably after Send",
        "Send was tapped$targetDesc, but the screen state did not confirm submission. Check the conversation before retrying.",
    )
}

private fun draftMatchesNode(draft: String, nodeText: String, goal: MessagingGoal? = null): Boolean {
    val normDraft = MessagingGoal.normalizeText(draft).lowercase()
    val normNode = MessagingGoal.normalizeText(nodeText).lowercase()
    if (normDraft.isBlank() || normNode.isBlank()) return false
    if (normNode.contains(normDraft) || (normDraft.length >= 75 && normNode.contains(normDraft.take(75)))) return true
    if (goal != null && goal.clauses.isNotEmpty() && missingClauses(nodeText, goal.clauses).isEmpty()) {
        val draftTokens = MessagingGoal.tokenize(draft)
        val nodeTokens = MessagingGoal.tokenize(nodeText)
        if (draftTokens.isNotEmpty() && draftTokens.all { it in nodeTokens }) return true
    }
    return false
}

data class ApprovedSend(val channel: String?, val recipient: String?, val draft: String) {
    fun matches(channel: String?, recipient: String?, draft: String): Boolean {
        if (this.draft != draft) return false
        if (this.recipient != null && recipient != null && !this.recipient.equals(recipient, ignoreCase = true)) return false
        if (this.channel != null && channel != null && !this.channel.equals(channel, ignoreCase = true)) return false
        return true
    }
}

fun formatSendConfirmQuestion(channel: String?, recipient: String?, draft: String): String = buildString {
    append("Send")
    channel?.takeIf { it.isNotBlank() && it.lowercase() !in NON_MESSAGING_APPS }?.let { append(" in $it") }
    recipient?.takeIf { it.isNotBlank() }?.let { append(" to $it") }
    append(": “${draft.take(80)}”?")
}
