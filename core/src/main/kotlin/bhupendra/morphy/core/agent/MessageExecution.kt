package bhupendra.morphy.core.agent

import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.Surface
import bhupendra.morphy.core.text.NameMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File

enum class MessageDeliveryStatus {
    None,
    Opened,
    Drafted,
    PendingApproval,
    Denied,
    Blocked,
    Submitted,
    Sent,
    Delivered,
    Unknown,
    ;

    val isAttempted: Boolean
        get() = this == Submitted || this == Sent || this == Delivered || this == Unknown
}

data class MessageAttemptRecord(
    val goalKey: String,
    val status: MessageDeliveryStatus,
    val backend: String? = null,
    val recipient: String? = null,
    val channel: String? = null,
    val evidence: String? = null,
    val reconciled: Boolean = false,
)

sealed interface ClaimResult {
    data object Claimed : ClaimResult
    data class Blocked(val existing: MessageAttemptRecord) : ClaimResult
}

interface MessageAttemptStore {
    fun get(goalKey: String): MessageAttemptRecord?
    fun claimAttempt(record: MessageAttemptRecord): ClaimResult
    fun update(record: MessageAttemptRecord)
    fun clearIfBlocked(goalKey: String)
    fun markReconciled(goalKey: String)
}

class InMemoryMessageAttemptStore : MessageAttemptStore {
    private val records = LinkedHashMap<String, MessageAttemptRecord>()

    @Synchronized
    override fun get(goalKey: String): MessageAttemptRecord? = records[goalKey]

    @Synchronized
    override fun claimAttempt(record: MessageAttemptRecord): ClaimResult {
        val existing = records[record.goalKey]
        if (existing != null && existing.status.isAttempted && !existing.reconciled) {
            return ClaimResult.Blocked(existing)
        }
        records[record.goalKey] = record.copy(reconciled = false)
        return ClaimResult.Claimed
    }

    @Synchronized
    override fun update(record: MessageAttemptRecord) {
        records[record.goalKey] = record
    }

    @Synchronized
    override fun clearIfBlocked(goalKey: String) {
        val existing = records[goalKey] ?: return
        if (existing.status == MessageDeliveryStatus.Blocked || existing.status == MessageDeliveryStatus.PendingApproval) {
            records.remove(goalKey)
        }
    }

    @Synchronized
    override fun markReconciled(goalKey: String) {
        val existing = records[goalKey] ?: return
        records[goalKey] = existing.copy(reconciled = true)
    }
}

/**
 * Durable file-backed submission journal so uncertain or submitted messaging attempts survive restarts
 * and require explicit reconciliation before any retry.
 */
class FileMessageAttemptStore(private val directory: File) : MessageAttemptStore {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Synchronized
    override fun get(goalKey: String): MessageAttemptRecord? {
        val file = fileFor(goalKey)
        if (!file.exists()) return null
        return runCatching { decode(goalKey, file.readText()) }.getOrNull()
    }

    @Synchronized
    override fun claimAttempt(record: MessageAttemptRecord): ClaimResult {
        val existing = get(record.goalKey)
        if (existing != null && existing.status.isAttempted && !existing.reconciled) {
            return ClaimResult.Blocked(existing)
        }
        directory.mkdirs()
        fileFor(record.goalKey).writeText(encode(record.copy(reconciled = false)))
        return ClaimResult.Claimed
    }

    @Synchronized
    override fun update(record: MessageAttemptRecord) {
        directory.mkdirs()
        fileFor(record.goalKey).writeText(encode(record))
    }

    @Synchronized
    override fun clearIfBlocked(goalKey: String) {
        val existing = get(goalKey) ?: return
        if (existing.status == MessageDeliveryStatus.Blocked || existing.status == MessageDeliveryStatus.PendingApproval) {
            fileFor(goalKey).delete()
        }
    }

    @Synchronized
    override fun markReconciled(goalKey: String) {
        val existing = get(goalKey) ?: return
        update(existing.copy(reconciled = true))
    }

    private fun fileFor(goalKey: String): File {
        val safe = goalKey.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(directory, "$safe.json")
    }

    private fun encode(r: MessageAttemptRecord): String = buildJsonObject {
        put("goalKey", r.goalKey)
        put("status", r.status.name)
        r.backend?.let { put("backend", it) }
        r.recipient?.let { put("recipient", it) }
        r.channel?.let { put("channel", it) }
        r.evidence?.let { put("evidence", it.take(1000)) }
        put("reconciled", r.reconciled)
    }.toString()

    private fun decode(goalKey: String, raw: String): MessageAttemptRecord? {
        val obj = json.parseToJsonElement(raw) as? JsonObject ?: return null
        val statusName = (obj["status"] as? JsonPrimitive)?.contentOrNull ?: return null
        val status = runCatching { MessageDeliveryStatus.valueOf(statusName) }.getOrNull() ?: return null
        return MessageAttemptRecord(
            goalKey = (obj["goalKey"] as? JsonPrimitive)?.contentOrNull ?: goalKey,
            status = status,
            backend = (obj["backend"] as? JsonPrimitive)?.contentOrNull,
            recipient = (obj["recipient"] as? JsonPrimitive)?.contentOrNull,
            channel = (obj["channel"] as? JsonPrimitive)?.contentOrNull,
            evidence = (obj["evidence"] as? JsonPrimitive)?.contentOrNull,
            reconciled = (obj["reconciled"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false,
        )
    }
}

/**
 * Tracks one active messaging goal across tool rounds, enforcing channel/recipient/draft validation,
 * single-submission gating, autonomy approvals, and evidence-bounded user replies.
 */
internal class MessageGoalTracker(
    initialGoal: StructuredMessageGoal,
    private val tools: ToolRegistry,
    private val turnContextText: String?,
    private val attemptStore: MessageAttemptStore,
    private val quiet: Boolean,
    private val reconcileAttempt: (suspend (MessageAttemptRecord) -> Boolean)?,
) {
    var goal: StructuredMessageGoal = resolveFromContext(initialGoal, turnContextText)
        private set

    var status: MessageDeliveryStatus = MessageDeliveryStatus.None
        private set
    var lastReason: String? = null
        private set
    var attemptedBackend: String? = null
        private set
    var observedEvidence: String? = null
        private set
    var denied: Boolean = false
        private set
    var pendingApproval: Boolean = false
        private set
    var quietAttemptFailed: Boolean = false
        private set
    var userExplicitlyChoseVisible: Boolean = false
        private set

    private var resolvedNumber: String? = null
    private var contactAmbiguous: Boolean = false
    private var contactLookupFailed: Boolean = false
    private var contactLookupPerformed: Boolean = false
    private var accountAmbiguous: Boolean = checkAccountAmbiguity(goal, turnContextText)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class ReplyableEntry(val name: String, val channel: String?)

    private fun parseReplyableChats(ctx: String?): List<ReplyableEntry> {
        if (ctx.isNullOrBlank()) return emptyList()
        val line = ctx.lineSequence().firstOrNull { it.trimStart().startsWith("Replyable chats", ignoreCase = true) }
            ?: return emptyList()
        val body = line.substringAfter(':', "").trim()
        if (body.isBlank() || body.startsWith("none", ignoreCase = true)) return emptyList()
        return body.split(';').mapNotNull { entry ->
            val trimmed = entry.trim()
            if (trimmed.isBlank()) return@mapNotNull null
            val paren = Regex("""^(.+?)\s*\(([^)]+)\)\s*$""").find(trimmed)
            if (paren != null) {
                ReplyableEntry(paren.groupValues[1].trim(), MessageGoal.extractChannel(paren.groupValues[2]) ?: paren.groupValues[2].trim())
            } else {
                ReplyableEntry(trimmed, null)
            }
        }
    }

    private fun resolveFromContext(g: StructuredMessageGoal, ctx: String?): StructuredMessageGoal {
        if (!g.isReply || g.channel != null || g.recipient == null) return g
        val matches = parseReplyableChats(ctx).filter {
            it.name.equals(g.recipient, ignoreCase = true) || NameMatch.score(g.recipient, it.name) >= 0.75
        }
        val channels = matches.mapNotNull { it.channel }.distinctBy { it.lowercase() }
        return if (matches.size == 1 && channels.size == 1) {
            g.copy(channel = channels.single(), channelConfirmed = true)
        } else {
            g
        }
    }

    private fun checkAccountAmbiguity(g: StructuredMessageGoal, ctx: String?): Boolean {
        if (ctx.isNullOrBlank() || g.account != null || g.channel == null) return false
        val line = ctx.lineSequence().firstOrNull {
            it.contains("accounts", ignoreCase = true) && it.contains(g.channel, ignoreCase = true)
        } ?: return false
        return line.contains(',') || line.contains(';') || line.contains(" and ", ignoreCase = true)
    }

    fun isSendAction(toolName: String): Boolean = when (toolName) {
        "send_sms", "reply_in_chat" -> true
        "operate_phone" -> goal.requiresSend
        else -> false
    }

    fun requiresSendApproval(toolName: String, autonomy: Autonomy, tainted: Boolean, spec: ToolSpec): Boolean {
        if (!isSendAction(toolName)) return tainted && spec.risk != Risk.Read && !spec.terminal
        return when (autonomy) {
            Autonomy.Careful, Autonomy.Balanced -> true
            Autonomy.Autonomous -> tainted
        }
    }

    fun validateToolCall(toolName: String, args: JsonObject): String? {
        if (denied && MessageGoal.isMessagingTool(toolName)) {
            return "The user declined this action. Nothing was sent. Do not retry or switch channels."
        }
        if (pendingApproval && MessageGoal.isMessagingTool(toolName)) {
            return "Waiting for user approval before sending. Do not execute or retry until approved."
        }
        if (MessageGoal.navigationOnly(toolName)) {
            return when {
                goal.requiresSend || goal.requiresDraft -> MessageGoal.REDIRECT
                goal.intent == MessageIntent.Open && toolName == "open_app" && goal.channel != null -> {
                    val app = args.str("app")
                    if (app != null && !app.contains(goal.channel!!, ignoreCase = true)) {
                        "Channel mismatch: user asked to open ${goal.channel}, not $app."
                    } else null
                }
                else -> null
            }
        }

        return when (toolName) {
            "compose_message" -> validateComposeMessage(args)
            "send_sms" -> validateSendSms(args)
            "reply_in_chat" -> validateReplyInChat(args)
            "operate_phone" -> validateOperatePhone(args)
            else -> null
        }
    }

    private fun validateComposeMessage(args: JsonObject): String? {
        if (goal.intent == MessageIntent.Open) {
            return "User asked to open the chat only, not draft an SMS."
        }
        if (goal.requiresSend) {
            val legacyTextMock = !goal.explicitSendVerb &&
                goal.channel == "SMS" &&
                goal.channelConfirmed &&
                tools["send_sms"] == null &&
                !hasSchemaProperty(tools["compose_message"], "to")
            if (!legacyTextMock) {
                return "Not executed. Opening an SMS draft cannot complete a send request, and SMS must not be inferred as a substitute."
            }
        }
        if (goal.requiresDraft) {
            val ch = MessageGoal.validateChannel(goal, "SMS")
            if (ch is ValidationResult.Invalid) return ch.reason
            if (accountAmbiguous) return "Multiple accounts exist for ${goal.channel}. Ask the user which account to use first."
            if (hasSchemaProperty(tools["compose_message"], "to") || args["to"] != null) {
                val rec = MessageGoal.validateRecipient(goal, args.str("to"), resolvedNumber)
                if (rec is ValidationResult.Invalid) return rec.reason
            }
        }
        val draft = MessageGoal.validateDraft(goal, args.str("text"))
        return (draft as? ValidationResult.Invalid)?.reason
    }

    private fun validateSendSms(args: JsonObject): String? {
        if (goal.intent == MessageIntent.Open) return "User asked to open the chat only; do not send an SMS."
        if (goal.intent == MessageIntent.Draft) return "User asked to draft only; do not send an SMS."
        val ch = MessageGoal.validateChannel(goal, "SMS")
        if (ch is ValidationResult.Invalid) return ch.reason
        if (accountAmbiguous) return "Multiple SIM/SMS accounts exist. Ask the user which account to use first."
        if (contactAmbiguous || contactLookupFailed) {
            return "Recipient '${goal.recipient ?: "contact"}' is not uniquely resolved. Ask the user to confirm the exact recipient before sending."
        }
        val to = args.str("to")
        if (to.isNullOrBlank()) return "Recipient phone number is required before sending SMS."
        val recipientNeedsLookup = goal.recipient != null &&
            goal.recipient!!.none { it.isDigit() } &&
            tools["find_contact"] != null
        if (recipientNeedsLookup && resolvedNumber == null && !contactLookupPerformed) {
            return "Look up '${goal.recipient}' with find_contact first so the exact recipient and number are verified before sending."
        }
        if (recipientNeedsLookup && to.none { it.isDigit() }) {
            return "Resolve '${goal.recipient}' to an exact phone number before calling send_sms."
        }
        val rec = MessageGoal.validateRecipient(goal, to, resolvedNumber)
        if (rec is ValidationResult.Invalid) return rec.reason
        val draft = MessageGoal.validateDraft(goal, args.str("text"))
        return (draft as? ValidationResult.Invalid)?.reason
    }

    private fun validateReplyInChat(args: JsonObject): String? {
        if (goal.intent == MessageIntent.Open) return "User asked to open the chat only; do not send a reply."
        if (goal.intent == MessageIntent.Draft) return "User asked to draft only; do not send a reply."
        if (goal.channel == null || !goal.channelConfirmed) {
            return "Channel is ambiguous. Ask the user which channel to use before sending with reply_in_chat; never guess or infer SMS."
        }
        if (accountAmbiguous) return "Multiple accounts exist for ${goal.channel}. Ask the user which account to use first."
        val to = args.str("to")
        val replyables = parseReplyableChats(turnContextText)
        if (replyables.isNotEmpty() && !to.isNullOrBlank()) {
            val matching = replyables.filter {
                it.name.equals(to, ignoreCase = true) || NameMatch.score(to, it.name) >= 0.75
            }
            val knownChannels = matching.mapNotNull { it.channel }.distinctBy { it.lowercase() }
            if (knownChannels.size > 1) {
                return "Channel for '$to' is ambiguous among replyable chats (${knownChannels.joinToString(", ")}). Ask the user once."
            }
            if (knownChannels.size == 1 && !knownChannels.single().equals(goal.channel, ignoreCase = true)) {
                return "Channel mismatch: replyable chat for '$to' is ${knownChannels.single()}, not ${goal.channel}."
            }
        }
        val rec = MessageGoal.validateRecipient(goal, to, resolvedNumber)
        if (rec is ValidationResult.Invalid) return rec.reason
        val draft = MessageGoal.validateDraft(goal, args.str("text"))
        return (draft as? ValidationResult.Invalid)?.reason
    }

    private fun validateOperatePhone(args: JsonObject): String? {
        val attention = args.str("attention")?.lowercase()
        if (attention == "visible") {
            if (quietAttemptFailed && !userExplicitlyChoseVisible) {
                return "Not executed. A quiet session did not complete and must never silently switch to the visible screen."
            }
            if (quiet) {
                return "Not executed. A quiet session cannot switch to the visible screen."
            }
        }
        if (accountAmbiguous) {
            return "Multiple accounts exist for ${goal.channel}. Ask the user which account to use before running operate_phone."
        }
        if (contactAmbiguous) {
            return "Recipient '${goal.recipient ?: "contact"}' is ambiguous. Ask the user to confirm the exact recipient before running operate_phone."
        }
        val check = MessageGoal.validateOperatorTask(
            goal = goal,
            task = args.str("task"),
            channelArg = args.str("channel"),
            recipientArg = args.str("recipient"),
            messageArg = args.str("message"),
        )
        return (check as? ValidationResult.Invalid)?.reason
    }

    suspend fun checkAndClaimSubmission(toolName: String): String? {
        if (!isSendAction(toolName)) return null
        if (status.isAttempted) {
            return "No new send attempted. A submission attempt was already recorded (${status.name.lowercase()} via ${attemptedBackend ?: toolName}). Reconcile the conversation before retrying."
        }
        val claim = attemptStore.claimAttempt(
            MessageAttemptRecord(
                goalKey = goal.goalKey,
                status = MessageDeliveryStatus.Unknown,
                backend = toolName,
                recipient = goal.recipient,
                channel = goal.channel,
            ),
        )
        if (claim is ClaimResult.Blocked) {
            val existing = claim.existing
            val approvedRetry = reconcileAttempt?.invoke(existing) == true
            if (approvedRetry) {
                attemptStore.markReconciled(goal.goalKey)
                val retryClaim = attemptStore.claimAttempt(
                    MessageAttemptRecord(
                        goalKey = goal.goalKey,
                        status = MessageDeliveryStatus.Unknown,
                        backend = toolName,
                        recipient = goal.recipient,
                        channel = goal.channel,
                    ),
                )
                if (retryClaim is ClaimResult.Claimed) return null
            }
            status = existing.status
            attemptedBackend = existing.backend
            observedEvidence = existing.evidence
            lastReason = "Submission already recorded (${existing.status.name.lowercase()}). Reconcile before retrying."
            return "No new send attempted. Previous attempt status is ${existing.status.name.lowercase()}. Reconcile the conversation before retrying."
        }
        return null
    }

    fun markDenied(reason: String) {
        denied = true
        status = MessageDeliveryStatus.Denied
        lastReason = reason
    }

    fun markPendingApproval(reason: String) {
        pendingApproval = true
        status = MessageDeliveryStatus.PendingApproval
        lastReason = reason
    }

    fun onSendException(toolName: String, error: Throwable) {
        val msg = error.message ?: error::class.simpleName ?: "error"
        status = MessageDeliveryStatus.Unknown
        attemptedBackend = toolName
        observedEvidence = msg
        lastReason = "Submission outcome is unknown ($msg). Reconcile before any retry."
        attemptStore.update(
            MessageAttemptRecord(
                goalKey = goal.goalKey,
                status = MessageDeliveryStatus.Unknown,
                backend = toolName,
                recipient = goal.recipient,
                channel = goal.channel,
                evidence = msg,
            ),
        )
    }

    fun onToolOutcome(toolName: String, args: JsonObject, outcome: ToolOutcome) {
        when (toolName) {
            "find_contact" -> handleContactLookup(outcome.result)
            "ask_user" -> handleAskUser(outcome.result)
            "compose_message" -> {
                if (outcome.messageStatus?.lowercase() == MessageStatus.BLOCKED ||
                    outcome.result.startsWith("No messaging app", ignoreCase = true)
                ) {
                    status = MessageDeliveryStatus.Blocked
                    lastReason = outcome.result
                } else {
                    status = MessageDeliveryStatus.Drafted
                    lastReason = outcome.result
                }
            }
            in setOf("run_app_action", "open_app", "open_url") -> {
                if (outcome.messageStatus?.lowercase() == MessageStatus.BLOCKED ||
                    outcome.result.contains("couldn't", ignoreCase = true) ||
                    outcome.result.contains("unknown", ignoreCase = true) ||
                    outcome.result.contains("not opened", ignoreCase = true)
                ) {
                    status = MessageDeliveryStatus.Blocked
                    lastReason = outcome.result
                } else {
                    status = MessageDeliveryStatus.Opened
                    lastReason = outcome.result
                }
            }
            else -> if (isSendAction(toolName)) {
                val resolved = resolveSendOutcomeStatus(args, outcome)
                if (resolved == MessageDeliveryStatus.Blocked) {
                    attemptStore.update(MessageAttemptRecord(goal.goalKey, MessageDeliveryStatus.Blocked, toolName))
                    attemptStore.clearIfBlocked(goal.goalKey)
                    if (toolName == "operate_phone" && args.str("attention").equals("quiet", ignoreCase = true)) {
                        quietAttemptFailed = true
                    }
                    if (!status.isAttempted) {
                        status = MessageDeliveryStatus.Blocked
                        lastReason = outcome.result
                    }
                } else {
                    attemptedBackend = toolName
                    observedEvidence = outcome.result
                    status = resolved
                    lastReason = outcome.result
                    attemptStore.update(
                        MessageAttemptRecord(
                            goalKey = goal.goalKey,
                            status = resolved,
                            backend = toolName,
                            recipient = goal.recipient,
                            channel = goal.channel,
                            evidence = outcome.result,
                        ),
                    )
                }
            }
        }
    }

    private fun handleContactLookup(result: String) {
        contactLookupPerformed = true
        when {
            result.contains("More than one contact", ignoreCase = true) ||
                result.contains("has more than one number", ignoreCase = true) ||
                result.contains("No contact is exactly", ignoreCase = true) -> {
                contactAmbiguous = true
                contactLookupFailed = false
            }
            result.contains("No contact matches", ignoreCase = true) ||
                result.contains("Contacts permission is not granted", ignoreCase = true) -> {
                contactLookupFailed = true
                contactAmbiguous = false
            }
            else -> {
                val match = Regex("""^([^:\n]+):\s*([+\d][\d\s()-]{2,20})\s*$""", RegexOption.MULTILINE).find(result)
                if (match != null) {
                    val foundName = match.groupValues[1].trim()
                    val foundNum = match.groupValues[2].trim()
                    resolvedNumber = foundNum
                    contactAmbiguous = false
                    contactLookupFailed = false
                    if (goal.recipient == null || NameMatch.score(goal.recipient!!, foundName) >= 0.75) {
                        goal = goal.copy(recipient = foundName)
                    }
                }
            }
        }
    }

    private fun handleAskUser(result: String) {
        if (result.equals("The user dismissed the question.", ignoreCase = true)) {
            markDenied("The user dismissed the question.")
            return
        }
        val jsonText = result.substringAfter("User answered:", "").trim()
        if (jsonText.isEmpty()) return
        val obj = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull() ?: return
        for ((k, v) in obj) {
            val value = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (value.isBlank()) continue
            val key = k.lowercase()
            val ch = MessageGoal.extractChannel(value)
            if (ch != null || key in setOf("channel", "app", "via")) {
                val resolvedCh = ch ?: value
                goal = goal.copy(channel = resolvedCh, channelConfirmed = true)
                accountAmbiguous = checkAccountAmbiguity(goal, turnContextText)
            }
            if (key in setOf("account", "sim", "profile")) {
                goal = goal.copy(account = value.lowercase())
                accountAmbiguous = false
            }
            if (key in setOf("recipient", "contact", "number", "to", "person", "choice")) {
                val numMatch = Regex("""(\+?\d[\d\s()-]{1,19}\d)""").find(value)
                if (numMatch != null && ch == null) {
                    resolvedNumber = numMatch.groupValues[1].trim()
                    contactAmbiguous = false
                    contactLookupFailed = false
                } else if (ch == null) {
                    goal = goal.copy(recipient = value)
                    contactAmbiguous = false
                    contactLookupFailed = false
                }
            }
            if (value.contains("visible", ignoreCase = true) || value.contains("open with me", ignoreCase = true)) {
                userExplicitlyChoseVisible = true
            }
        }
    }

    private fun resolveSendOutcomeStatus(args: JsonObject, outcome: ToolOutcome): MessageDeliveryStatus {
        when (outcome.messageStatus?.trim()?.lowercase()) {
            MessageStatus.BLOCKED -> return MessageDeliveryStatus.Blocked
            MessageStatus.SUBMITTED -> return MessageDeliveryStatus.Submitted
            MessageStatus.SENT -> return MessageDeliveryStatus.Sent
            MessageStatus.DELIVERED -> return MessageDeliveryStatus.Delivered
            MessageStatus.UNKNOWN -> return MessageDeliveryStatus.Unknown
        }
        val text = outcome.result
        val blockedIndicators = listOf(
            "not started",
            "not enabled",
            "permission is not granted",
            "can't send sms yet",
            "didn't take the text",
            "no successful send action was observed",
            "consent_required",
            "host_unavailable",
            "host_incompatible",
            "unsupported",
            "ambiguous_destination",
            "denied",
            "busy",
            "the text is empty",
            "that isn't a phone number",
            "error:",
            "no ai brain connected",
            "not executed",
        )
        if (blockedIndicators.any { text.contains(it, ignoreCase = true) }) {
            return MessageDeliveryStatus.Blocked
        }
        if (text.contains("submitted", ignoreCase = true) ||
            text.contains("accepted a text", ignoreCase = true) ||
            text.contains("send was tapped", ignoreCase = true) ||
            text.contains("delivery is unverified", ignoreCase = true) ||
            text.contains("delivery isn't confirmed", ignoreCase = true)
        ) {
            return MessageDeliveryStatus.Submitted
        }
        if (text.contains("delivered", ignoreCase = true) && !text.contains("not delivered", ignoreCase = true)) {
            return MessageDeliveryStatus.Delivered
        }
        if (Regex("""\bsent\b""", RegexOption.IGNORE_CASE).containsMatchIn(text) &&
            !Regex("""\b(?:not|nothing|wasn't|never|couldn't)\b.*\bsent\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) {
            return MessageDeliveryStatus.Sent
        }
        if (args.str("attention").equals("quiet", ignoreCase = true) &&
            text.contains("quiet virtual-display task did not finish", ignoreCase = true) &&
            !text.contains("send", ignoreCase = true)
        ) {
            return MessageDeliveryStatus.Blocked
        }
        return MessageDeliveryStatus.Unknown
    }

    /**
     * Bounds model-generated reply text (both streamed deltas and final replies) to the
     * observed execution evidence so unverified or failed sends are never reported as sent/delivered.
     */
    fun boundReply(rawText: String): String {
        val text = rawText.trim()
        val claimsDelivered = claimsDelivered(text)
        val claimsSent = claimsSentOrDone(text)
        val targetLabel = buildString {
            append(goal.recipient ?: "the recipient")
            goal.channel?.let { append(" via $it") }
        }

        return when (status) {
            MessageDeliveryStatus.Delivered -> text.ifBlank { "Delivered to $targetLabel." }
            MessageDeliveryStatus.Sent -> {
                if (claimsDelivered) {
                    "Sent to $targetLabel (observed in the conversation; delivery receipt is not confirmed)."
                } else text.ifBlank {
                    "Sent to $targetLabel."
                }
            }
            MessageDeliveryStatus.Submitted -> {
                val mentionsUnverified = Regex(
                    """\b(?:submitted|unverified|not\s+(?:yet\s+)?(?:verified|confirmed)|isn't\s+(?:verified|confirmed)|pending\s+delivery)\b""",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(text)
                if (claimsDelivered || (claimsSent && !mentionsUnverified) || text.isBlank()) {
                    "Submitted the message to $targetLabel, but delivery is not yet verified."
                } else text
            }
            MessageDeliveryStatus.Unknown -> {
                val mentionsUncertainty = Regex(
                    """\b(?:unknown|uncertain|unconfirmed|couldn't\s+confirm|check\s+the\s+conversation|reconcile|may\s+have)\b""",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(text)
                if (claimsDelivered || claimsSent || !mentionsUncertainty || text.isBlank()) {
                    "The message submission to $targetLabel has an unknown outcome. Check the conversation before retrying."
                } else text
            }
            MessageDeliveryStatus.Denied -> {
                if (claimsDelivered || claimsSent || text.isBlank()) {
                    "Cancelled as requested. Nothing was sent to $targetLabel."
                } else text
            }
            MessageDeliveryStatus.PendingApproval -> {
                val mentionsPending = Regex("""\b(?:pending|approval|approve|waiting)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
                if (claimsDelivered || claimsSent || !mentionsPending || text.isBlank()) {
                    "Pending approval before sending to $targetLabel. Nothing has been sent yet."
                } else text
            }
            MessageDeliveryStatus.Drafted -> {
                if (goal.requiresDraft && !claimsDelivered && !claimsSent) text
                else "Prepared a draft for $targetLabel; it has not been sent."
            }
            MessageDeliveryStatus.Opened -> {
                if (goal.intent == MessageIntent.Open && !claimsDelivered && !claimsSent) text
                else "Opened the chat only; the message to $targetLabel has not been sent."
            }
            MessageDeliveryStatus.Blocked, MessageDeliveryStatus.None -> {
                if (claimsDelivered || claimsSent || (goal.requiresSend && looksLikeDoneOnly(text))) {
                    val detail = lastReason?.takeIf { it.isNotBlank() && it != MessageGoal.REDIRECT }
                    if (detail != null) "Nothing was sent to $targetLabel. $detail"
                    else "Nothing was sent to $targetLabel."
                } else text
            }
        }
    }

    fun boundSurface(surface: Surface): Surface {
        var changed = false
        val newTitle = surface.title?.let { t ->
            if ((claimsDelivered(t) && status != MessageDeliveryStatus.Delivered) ||
                (claimsSentOrDone(t) && status !in setOf(MessageDeliveryStatus.Sent, MessageDeliveryStatus.Delivered))
            ) {
                changed = true
                honestStatusTitle()
            } else t
        }
        val newBlocks = surface.blocks.map { b ->
            when (b) {
                is Block.Text -> {
                    val bounded = boundReply(b.text)
                    if (bounded != b.text) { changed = true; b.copy(text = bounded) } else b
                }
                is Block.Heading -> {
                    val bounded = boundReply(b.text)
                    if (bounded != b.text) { changed = true; b.copy(text = bounded) } else b
                }
                else -> b
            }
        }
        return if (changed) surface.copy(title = newTitle, blocks = newBlocks) else surface
    }

    fun honestStatusLine(): String {
        val targetLabel = buildString {
            append(goal.recipient ?: "the recipient")
            goal.channel?.let { append(" via $it") }
        }
        return when (status) {
            MessageDeliveryStatus.Delivered -> "Delivered to $targetLabel."
            MessageDeliveryStatus.Sent -> "Sent to $targetLabel."
            MessageDeliveryStatus.Submitted -> "Submitted to $targetLabel (delivery unverified)."
            MessageDeliveryStatus.Unknown -> "Submission to $targetLabel has an unknown outcome. Check the conversation before retrying."
            MessageDeliveryStatus.PendingApproval -> "Pending approval before sending to $targetLabel."
            MessageDeliveryStatus.Denied -> "Cancelled; nothing was sent to $targetLabel."
            MessageDeliveryStatus.Drafted -> "Drafted for $targetLabel; not sent."
            MessageDeliveryStatus.Opened -> "Opened chat only; message to $targetLabel was not sent."
            MessageDeliveryStatus.Blocked, MessageDeliveryStatus.None -> "Nothing was sent to $targetLabel."
        }
    }

    private fun honestStatusTitle(): String = when (status) {
        MessageDeliveryStatus.Submitted -> "Message submitted (unverified)"
        MessageDeliveryStatus.Sent -> "Message sent"
        MessageDeliveryStatus.Delivered -> "Message delivered"
        MessageDeliveryStatus.Unknown -> "Message outcome unknown"
        MessageDeliveryStatus.PendingApproval -> "Pending approval"
        MessageDeliveryStatus.Denied -> "Cancelled"
        MessageDeliveryStatus.Drafted -> "Draft prepared"
        MessageDeliveryStatus.Opened -> "Chat opened"
        MessageDeliveryStatus.Blocked, MessageDeliveryStatus.None -> "Not sent"
    }

    private fun claimsDelivered(text: String): Boolean {
        if (!Regex("""\bdelivered\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)) return false
        return !Regex(
            """\b(?:not|never|unverified|isn't|is\s+not|not\s+yet|whether\s+it\s+was)\s+(?:be(?:en)?\s+)?delivered\b""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(text)
    }

    private fun claimsSentOrDone(text: String): Boolean {
        if (looksLikeDoneOnly(text)) return true
        val positive = Regex(
            """\b(?:sent|texted|messaged|replied|submitted|dispatched)\b""",
            RegexOption.IGNORE_CASE,
        )
        if (!positive.containsMatchIn(text)) return false
        val negated = Regex(
            """\b(?:not\s+(?:yet\s+)?|never\s+|haven't\s+|hasn't\s+|has\s+not\s+|didn't\s+|did\s+not\s+|wasn't\s+|was\s+not\s+|nothing\s+(?:was\s+|has\s+been\s+)?|unsent|cannot\s+|can't\s+|couldn't\s+|unable\s+to\s+|before\s+|without\s+|won't\s+|will\s+not\s+)(?:be(?:en)?\s+)?(?:sent|texted|messaged|replied|submitted|dispatched)\b""",
            RegexOption.IGNORE_CASE,
        )
        if (negated.containsMatchIn(text)) return false
        if (Regex("""\bnothing\s+(?:was|has\s+been|is)\s+sent\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)) return false
        return true
    }

    private fun looksLikeDoneOnly(text: String): Boolean =
        Regex("""^\s*(?:done|all\s+set|sent|message\s+sent|complete|completed)[.!]*\s*$""", RegexOption.IGNORE_CASE).matches(text)

    private fun hasSchemaProperty(tool: Tool?, prop: String): Boolean {
        val props = tool?.spec?.parameters?.get("properties") as? JsonObject ?: return false
        return prop in props
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}
