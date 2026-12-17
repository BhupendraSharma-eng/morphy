package bhupendra.morphy.core.agent

import bhupendra.morphy.core.operator.MessagingGoal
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

    val isVerifiedSend: Boolean
        get() = this == Sent || this == Delivered || this == Submitted
}

data class VerifiedConversationIdentity(
    val recipientKey: String,
    val resolvedRecipient: String,
    val channel: String,
    val account: String? = null,
    val profile: String? = null,
    val resolvedNumber: String? = null,
    val threadKey: String? = null,
    val backend: String? = null,
    val status: MessageDeliveryStatus,
    val turnIndex: Int,
    val recordedAtMs: Long,
) {
    fun isReliableRecent(
        currentTurnIndex: Int,
        nowMs: Long,
        maxAgeMs: Long = 15 * 60_000L,
        maxTurnGap: Int = 5,
    ): Boolean = status.isVerifiedSend &&
        resolvedRecipient.isNotBlank() &&
        channel.isNotBlank() &&
        (nowMs - recordedAtMs) in 0..maxAgeMs &&
        (currentTurnIndex - turnIndex) in 0..maxTurnGap
}

data class ApprovedSendIntent(
    val recipient: String?,
    val resolvedNumber: String? = null,
    val channel: String?,
    val account: String? = null,
    val profile: String? = null,
    val draft: String,
) {
    fun matches(candidate: ApprovedSendIntent): Boolean = matches(
        recipient = candidate.recipient,
        resolvedNumber = candidate.resolvedNumber,
        channel = candidate.channel,
        account = candidate.account,
        profile = candidate.profile,
        draft = candidate.draft,
    )

    fun matches(
        recipient: String?,
        resolvedNumber: String?,
        channel: String?,
        account: String?,
        profile: String?,
        draft: String?,
    ): Boolean {
        val cleanDraft = draft?.let(::normalizeDraft).orEmpty()
        if (cleanDraft.isBlank() || cleanDraft != normalizeDraft(this.draft)) return false

        val expectedChannel = this.channel?.let(::canonicalChannel)
        val actualChannel = channel?.let(::canonicalChannel)
        if (expectedChannel != null) {
            if (actualChannel == null || expectedChannel != actualChannel) return false
        } else if (actualChannel != null) {
            return false
        }

        val expectedRecipient = this.recipient?.let(::normalizeTextToken)
        val actualRecipient = recipient?.let(::normalizeTextToken)
        if (expectedRecipient != null) {
            val nameOk = actualRecipient != null && actualRecipient == expectedRecipient
            val expectedDigits = this.resolvedNumber?.filter(Char::isDigit).orEmpty()
            val actualDigits = (resolvedNumber ?: recipient)?.filter(Char::isDigit).orEmpty()
            val numberOk = expectedDigits.length >= 3 && actualDigits == expectedDigits
            if (!nameOk && !numberOk) return false
        }

        if (normalizeOptional(this.account) != normalizeOptional(account)) return false
        if (normalizeOptional(this.profile) != normalizeOptional(profile)) return false
        return true
    }

    companion object {
        private fun normalizeTextToken(s: String): String =
            MessagingGoal.normalizeText(s).replace(Regex("\\s+"), " ").lowercase()

        private fun normalizeOptional(s: String?): String? =
            s?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()?.takeIf { it.isNotBlank() }

        private fun normalizeDraft(s: String): String =
            MessagingGoal.normalizeText(s)

        private fun canonicalChannel(s: String): String {
            val norm = normalizeTextToken(s)
            return if (norm in setOf("sms", "messages", "google messages", "android messages", "text", "text message")) {
                "sms"
            } else {
                norm
            }
        }
    }
}

/** Set only by the agent after user approval of an exact send intent. */
class ApprovedSendContext internal constructor(val intent: ApprovedSendIntent) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ApprovedSendContext>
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
    verifiedIdentities: List<VerifiedConversationIdentity> = emptyList(),
    currentTurnIndex: Int = 0,
    nowMs: Long = 0L,
) {
    private val initialRecipient: String? = initialGoal.recipient
    private var ambiguityNote: String? = null
    private var resolvedNumber: String? = null
    private var resolvedThreadKey: String? = null
    private var contactAmbiguous: Boolean = false
    private var contactLookupFailed: Boolean = false
    private var contactLookupPerformed: Boolean = false
    private var accountAmbiguous: Boolean = false

    var goal: StructuredMessageGoal = resolveInitialGoal(
        initialGoal,
        turnContextText,
        verifiedIdentities,
        currentTurnIndex,
        nowMs,
    )
        private set

    init {
        if (!accountAmbiguous) {
            accountAmbiguous = checkAccountAmbiguity(goal, turnContextText)
        }
    }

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

    var approvedIntent: ApprovedSendIntent? = null
        private set
    var approvedByUserEdit: Boolean = false
        private set
    private var zeroEffectAfterApproval: Boolean = false

    private val unavailableRoutes = mutableSetOf<String>()
    private val unavailableRouteReasons = mutableMapOf<String, String>()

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

    private fun resolveInitialGoal(
        g: StructuredMessageGoal,
        ctx: String?,
        verifiedIdentities: List<VerifiedConversationIdentity>,
        currentTurnIndex: Int,
        nowMs: Long,
    ): StructuredMessageGoal {
        val recent = verifiedIdentities.filter { it.isReliableRecent(currentTurnIndex, nowMs) }
        val replyables = parseReplyableChats(ctx)

        if (g.recipient != null) {
            val matchingIdentities = recent.filter { id -> identityMatchesRecipient(id, g.recipient) }
            val matchingReplyables = replyables.filter {
                it.name.equals(g.recipient, ignoreCase = true) || NameMatch.score(g.recipient, it.name) >= 0.75
            }

            if (g.channel != null && g.channelConfirmed) {
                val sameChannel = matchingIdentities.filter { channelsEquivalent(it.channel, g.channel) }
                val filtered = if (g.account != null) {
                    sameChannel.filter { it.account == null || it.account.equals(g.account, ignoreCase = true) }
                } else sameChannel
                val distinct = filtered.distinctBy(::identityKey)
                if (distinct.size > 1) {
                    val distinctNames = distinct.map { it.resolvedRecipient.lowercase() }.distinct()
                    if (distinctNames.size > 1) contactAmbiguous = true else accountAmbiguous = true
                    ambiguityNote = "Multiple recent ${g.channel} identities match '${g.recipient}': " +
                        distinct.joinToString { formatIdentityLabel(it) } + ". Ask which one to use."
                    return g
                }
                if (distinct.size == 1) {
                    val chosen = distinct.single()
                    resolvedNumber = chosen.resolvedNumber
                    resolvedThreadKey = chosen.threadKey
                    return g.copy(
                        recipient = chosen.resolvedRecipient,
                        account = g.account ?: chosen.account,
                        profile = g.profile ?: chosen.profile,
                        resolvedFromConversation = true,
                    )
                }
                return g
            }

            // Channel was not explicitly named by the user on this turn.
            val replyableChannels = matchingReplyables.mapNotNull { it.channel }.distinctBy(::canonicalChannelKey)
            val distinctIdentities = matchingIdentities.distinctBy(::identityKey)
            val identityChannels = distinctIdentities.map { it.channel }.distinctBy(::canonicalChannelKey)

            val conflictWithReplyable = distinctIdentities.isNotEmpty() && replyableChannels.any { rc ->
                identityChannels.none { ic -> channelsEquivalent(ic, rc) }
            }
            if (conflictWithReplyable || identityChannels.size > 1 || replyableChannels.size > 1) {
                val opts = (identityChannels + replyableChannels).distinctBy(::canonicalChannelKey)
                ambiguityNote = "Multiple channels match '${g.recipient}' (${opts.joinToString(", ")}). Ask which channel to use."
                return g
            }

            if (distinctIdentities.size > 1) {
                val sharedChannel = identityChannels.singleOrNull()
                val distinctNames = distinctIdentities.map { it.resolvedRecipient.lowercase() }.distinct()
                if (distinctNames.size > 1) contactAmbiguous = true else accountAmbiguous = true
                ambiguityNote = "Multiple recent verified identities match '${g.recipient}': " +
                    distinctIdentities.joinToString { formatIdentityLabel(it) } + ". Ask which one to use."
                return if (sharedChannel != null) g.copy(channel = sharedChannel, channelConfirmed = true) else g
            }

            if (distinctIdentities.size == 1) {
                if (matchingReplyables.size > 1) {
                    accountAmbiguous = true
                    ambiguityNote = "Multiple active chats match '${g.recipient}' on ${distinctIdentities.single().channel}. Ask which one to use."
                    return g.copy(channel = distinctIdentities.single().channel, channelConfirmed = true)
                }
                val chosen = distinctIdentities.single()
                if (g.account != null && chosen.account != null && !g.account.equals(chosen.account, ignoreCase = true)) {
                    return g.copy(channel = chosen.channel, channelConfirmed = true)
                }
                val resolvedGoal = g.copy(
                    recipient = chosen.resolvedRecipient,
                    channel = chosen.channel,
                    channelConfirmed = true,
                    account = g.account ?: chosen.account,
                    profile = g.profile ?: chosen.profile,
                    resolvedFromConversation = true,
                )
                if (chosen.account == null && chosen.profile == null && checkAccountAmbiguity(resolvedGoal, ctx)) {
                    accountAmbiguous = true
                    ambiguityNote = "Multiple accounts exist for ${chosen.channel}. Ask which account to use."
                    return resolvedGoal.copy(resolvedFromConversation = false)
                }
                resolvedNumber = chosen.resolvedNumber
                resolvedThreadKey = chosen.threadKey
                return resolvedGoal
            }

            if (g.isReply && matchingReplyables.size == 1 && replyableChannels.size == 1) {
                return g.copy(channel = replyableChannels.single(), channelConfirmed = true)
            }
            if (g.isReply && matchingReplyables.size > 1 && replyableChannels.size == 1) {
                accountAmbiguous = true
                ambiguityNote = "Multiple active chats match '${g.recipient}' on ${replyableChannels.single()}. Ask which chat to use."
                return g.copy(channel = replyableChannels.single(), channelConfirmed = true)
            }
            return g
        }

        // Recipient omitted (e.g. "reply to him and ask how he is doing")
        if (g.isMessaging && (g.isReply || hasAnaphora(g.rawRequest))) {
            val filtered = if (g.channel != null && g.channelConfirmed) {
                recent.filter { channelsEquivalent(it.channel, g.channel) }
            } else recent
            val distinct = filtered.distinctBy(::identityKey)
            if (distinct.size == 1 && replyables.size <= 1) {
                val chosen = distinct.single()
                val replyableConflicts = replyables.any {
                    !identityMatchesRecipient(chosen, it.name) ||
                        (it.channel != null && !channelsEquivalent(it.channel, chosen.channel))
                }
                if (!replyableConflicts) {
                    resolvedNumber = chosen.resolvedNumber
                    resolvedThreadKey = chosen.threadKey
                    return g.copy(
                        recipient = chosen.resolvedRecipient,
                        channel = g.channel ?: chosen.channel,
                        channelConfirmed = true,
                        account = g.account ?: chosen.account,
                        profile = g.profile ?: chosen.profile,
                        resolvedFromConversation = true,
                    )
                }
            }
            if (distinct.size > 1) {
                contactAmbiguous = true
                ambiguityNote = "Multiple recent recipients in this conversation (${distinct.joinToString { formatIdentityLabel(it) }}). Ask who to reply to."
            }
        }
        return g
    }

    private fun identityMatchesRecipient(id: VerifiedConversationIdentity, target: String): Boolean {
        val normTarget = target.trim().replace(Regex("\\s+"), " ").lowercase()
        if (normTarget.isBlank()) return false
        if (id.recipientKey.equals(normTarget, ignoreCase = true) ||
            id.resolvedRecipient.equals(normTarget, ignoreCase = true) ||
            NameMatch.score(target, id.resolvedRecipient) >= 0.75 ||
            NameMatch.score(target, id.recipientKey) >= 0.75
        ) return true
        val digits = target.filter(Char::isDigit)
        val idDigits = id.resolvedNumber?.filter(Char::isDigit).orEmpty()
        return digits.length >= 3 && digits == idDigits
    }

    private fun identityKey(id: VerifiedConversationIdentity): String = listOf(
        id.resolvedRecipient.trim().lowercase(),
        canonicalChannelKey(id.channel),
        id.account?.trim()?.lowercase().orEmpty(),
        id.profile?.trim()?.lowercase().orEmpty(),
    ).joinToString("|")

    private fun formatIdentityLabel(id: VerifiedConversationIdentity): String = buildString {
        append(id.resolvedRecipient)
        append(" on ")
        append(id.channel)
        val qualifier = listOfNotNull(id.account, id.profile).distinct().joinToString("/")
        if (qualifier.isNotBlank()) append(" ($qualifier)")
    }

    private fun canonicalChannelKey(ch: String): String {
        val norm = ch.trim().lowercase()
        return if (norm in setOf("sms", "messages", "google messages", "android messages", "text", "text message")) "sms" else norm
    }

    private fun channelsEquivalent(a: String, b: String): Boolean =
        canonicalChannelKey(a) == canonicalChannelKey(b)

    private fun hasAnaphora(text: String): Boolean =
        Regex("""\b(?:him|her|them)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)

    fun contextNote(): String? = when {
        ambiguityNote != null -> "Ambiguity detected: $ambiguityNote"
        goal.resolvedFromConversation && goal.recipient != null && goal.channel != null -> buildString {
            append("Verified same-conversation identity for this follow-up: recipient=${goal.recipient}, channel=${goal.channel}")
            goal.account?.let { append(", account=$it") }
            goal.profile?.let { append(", profile=$it") }
            append(". Do not re-ask channel or contact unless the user asks to change it.")
        }
        else -> null
    }

    private fun checkAccountAmbiguity(g: StructuredMessageGoal, ctx: String?): Boolean {
        if (ctx.isNullOrBlank() || g.account != null || g.channel == null) return false
        val line = ctx.lineSequence().firstOrNull {
            it.contains("accounts", ignoreCase = true) && it.contains(g.channel, ignoreCase = true)
        } ?: return false
        return line.contains(',') || line.contains(';') || line.contains(" and ", ignoreCase = true)
    }

    fun applyPreflightResolution(preflight: RoutePreflightResult) {
        var next = goal
        if (!preflight.resolvedRecipient.isNullOrBlank()) {
            next = next.copy(recipient = preflight.resolvedRecipient)
        }
        if (!preflight.resolvedChannel.isNullOrBlank()) {
            next = next.copy(channel = preflight.resolvedChannel, channelConfirmed = true)
        }
        if (!preflight.resolvedAccount.isNullOrBlank()) {
            next = next.copy(account = preflight.resolvedAccount)
            accountAmbiguous = false
        }
        if (!preflight.resolvedProfile.isNullOrBlank()) {
            next = next.copy(profile = preflight.resolvedProfile)
        }
        if (!preflight.resolvedNumber.isNullOrBlank()) {
            resolvedNumber = preflight.resolvedNumber
        }
        if (!preflight.resolvedThreadKey.isNullOrBlank()) {
            resolvedThreadKey = preflight.resolvedThreadKey
        }
        goal = next
    }

    fun onPreflightBlocked(toolName: String, args: JsonObject, preflight: RoutePreflightResult) {
        if (preflight.clarificationNeeded) {
            val reason = preflight.reason.orEmpty()
            when {
                reason.contains("account", ignoreCase = true) || reason.contains("profile", ignoreCase = true) ->
                    accountAmbiguous = true
                reason.contains("recipient", ignoreCase = true) || reason.contains("contact", ignoreCase = true) ->
                    contactAmbiguous = true
            }
        }
        if (preflight.unavailableForTurn) {
            markRouteUnavailable(toolName, args, preflight.routeKey, preflight.reason)
        }
    }

    private fun routeSignature(toolName: String, args: JsonObject): String {
        val channel = canonicalChannelKey(args.str("channel") ?: args.str("app") ?: goal.channel.orEmpty())
        val recipient = (args.str("to") ?: args.str("recipient") ?: goal.recipient.orEmpty())
            .trim().replace(Regex("\\s+"), " ").lowercase()
        val account = (args.str("account") ?: goal.account.orEmpty()).trim().lowercase()
        val profile = (args.str("profile") ?: goal.profile.orEmpty()).trim().lowercase()
        val attention = if (toolName == "operate_phone") (args.str("attention")?.trim()?.lowercase() ?: "auto") else ""
        return listOf(toolName, attention, channel, recipient, account, profile).joinToString("|")
    }

    fun markRouteUnavailable(toolName: String, args: JsonObject, customKey: String? = null, reason: String? = null) {
        val sig = routeSignature(toolName, args)
        unavailableRoutes += sig
        if (!reason.isNullOrBlank()) unavailableRouteReasons[sig] = reason
        if (!customKey.isNullOrBlank()) {
            unavailableRoutes += customKey
            if (!reason.isNullOrBlank()) unavailableRouteReasons[customKey] = reason
        }
        if (toolName == "operate_phone" && args.str("attention").equals("quiet", ignoreCase = true)) {
            val autoSig = routeSignature(toolName, JsonObject(args - "attention"))
            unavailableRoutes += autoSig
            if (!reason.isNullOrBlank()) unavailableRouteReasons[autoSig] = reason
        }
    }

    fun isRouteUnavailable(toolName: String, args: JsonObject): String? {
        if (!isSendAction(toolName) && toolName != "compose_message") return null
        val sig = routeSignature(toolName, args)
        if (sig in unavailableRoutes) {
            return unavailableRouteReasons[sig]?.let {
                "Route $toolName is already unavailable in this turn ($it). Do not retry this route; use an available route or report honestly."
            } ?: "Route $toolName is unavailable in this turn. Do not retry it."
        }
        return null
    }

    fun extractSendCandidate(toolName: String, args: JsonObject): ApprovedSendIntent {
        val parsedOp = if (toolName == "operate_phone") {
            MessagingGoal.parse(
                task = args.str("task").orEmpty(),
                channelArg = args.str("channel"),
                recipientArg = args.str("recipient"),
                draftArg = args.str("message"),
                accountArg = args.str("account"),
            )
        } else null

        val recipient = args.str("to") ?: args.str("recipient") ?: parsedOp?.recipient ?: goal.recipient
        val channel = args.str("channel") ?: args.str("app") ?: parsedOp?.channel ?: goal.channel
        val account = args.str("account") ?: parsedOp?.account ?: goal.account
        val profile = args.str("profile") ?: parsedOp?.profile ?: goal.profile
        val draft = when (toolName) {
            "operate_phone" -> args.str("message")
                ?: args.str("text")
                ?: parsedOp?.explicitDraft
                ?: args.str("task").orEmpty()
            else -> args.str("text") ?: args.str("body") ?: args.str("message") ?: args.str("reply").orEmpty()
        }
        return ApprovedSendIntent(
            recipient = recipient,
            resolvedNumber = resolvedNumber,
            channel = channel,
            account = account,
            profile = profile,
            draft = draft.trim(),
        )
    }

    fun canReuseApproval(candidate: ApprovedSendIntent): Boolean {
        val existing = approvedIntent ?: return false
        if (status.isAttempted || denied) return false
        if (!zeroEffectAfterApproval) return false
        return existing.matches(candidate)
    }

    fun recordApproval(intent: ApprovedSendIntent, edited: Boolean) {
        approvedIntent = intent
        if (edited) approvedByUserEdit = true
        zeroEffectAfterApproval = false
    }

    fun onBeforeDispatch() {
        zeroEffectAfterApproval = false
    }

    fun verifiedIdentity(turnIndex: Int, nowMs: Long): VerifiedConversationIdentity? {
        if (!status.isVerifiedSend) return null
        val rec = goal.recipient?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val ch = goal.channel?.trim()?.takeIf { it.isNotBlank() && goal.channelConfirmed } ?: return null
        return VerifiedConversationIdentity(
            recipientKey = (initialRecipient ?: rec).trim().lowercase(),
            resolvedRecipient = rec,
            channel = ch,
            account = goal.account,
            profile = goal.profile,
            resolvedNumber = resolvedNumber,
            threadKey = resolvedThreadKey,
            backend = attemptedBackend,
            status = status,
            turnIndex = turnIndex,
            recordedAtMs = nowMs,
        )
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
        if (isSendAction(toolName) && status.isAttempted) {
            return "No new send attempted. A submission attempt was already recorded (${status.name.lowercase()} via ${attemptedBackend ?: toolName}). Reconcile the conversation before retrying."
        }
        isRouteUnavailable(toolName, args)?.let { return it }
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

        val err = when (toolName) {
            "compose_message" -> validateComposeMessage(args)
            "send_sms" -> validateSendSms(args)
            "reply_in_chat" -> validateReplyInChat(args)
            "operate_phone" -> validateOperatePhone(args)
            else -> null
        }
        if (err != null) return err
        if (approvedByUserEdit && approvedIntent != null && isSendAction(toolName)) {
            val candidate = extractSendCandidate(toolName, args)
            if (MessagingGoal.normalizeText(candidate.draft) != MessagingGoal.normalizeText(approvedIntent!!.draft)) {
                return "Draft must match the user-approved edited message: \"${approvedIntent!!.draft}\"."
            }
        }
        return null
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
        val acct = MessageGoal.validateAccount(goal, args.str("account"), args.str("profile"))
        if (acct is ValidationResult.Invalid) return acct.reason
        val rec = MessageGoal.validateRecipient(goal, to, resolvedNumber)
        if (rec is ValidationResult.Invalid) return rec.reason
        val draft = validateEffectiveDraft(args.str("text"))
        return (draft as? ValidationResult.Invalid)?.reason
    }

    private fun validateReplyInChat(args: JsonObject): String? {
        if (goal.intent == MessageIntent.Open) return "User asked to open the chat only; do not send a reply."
        if (goal.intent == MessageIntent.Draft) return "User asked to draft only; do not send a reply."
        if (goal.channel == null || !goal.channelConfirmed) {
            return "Channel is ambiguous. Ask the user which channel to use before sending with reply_in_chat; never guess or infer SMS."
        }
        if (accountAmbiguous) return "Multiple accounts exist for ${goal.channel}. Ask the user which account to use first."
        val requestedChannel = args.str("channel") ?: args.str("app")
        val channelCheck = MessageGoal.validateChannel(goal, requestedChannel)
        if (channelCheck is ValidationResult.Invalid) return channelCheck.reason
        val acct = MessageGoal.validateAccount(goal, args.str("account"), args.str("profile"))
        if (acct is ValidationResult.Invalid) return acct.reason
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
        val draft = validateEffectiveDraft(args.str("text"))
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
            accountArg = args.str("account"),
            profileArg = args.str("profile"),
        )
        return (check as? ValidationResult.Invalid)?.reason
    }

    private fun validateEffectiveDraft(draft: String?): ValidationResult {
        if (approvedByUserEdit && approvedIntent != null) {
            val text = draft?.trim().orEmpty()
            return if (text.isBlank()) ValidationResult.Invalid("Draft message text is empty.") else ValidationResult.Valid
        }
        return MessageGoal.validateDraft(goal, draft)
    }

    suspend fun ensurePriorAttemptReconciled(toolName: String): String? {
        if (!isSendAction(toolName)) return null
        val existing = attemptStore.get(goal.goalKey) ?: return null
        if (!existing.status.isAttempted || existing.reconciled) return null
        val approvedRetry = reconcileAttempt?.invoke(existing) == true
        if (approvedRetry) {
            attemptStore.markReconciled(goal.goalKey)
            return null
        }
        status = existing.status
        attemptedBackend = existing.backend
        observedEvidence = existing.evidence
        lastReason = "Submission already recorded (${existing.status.name.lowercase()}). Reconcile before retrying."
        return "No new send attempted. Previous attempt status is ${existing.status.name.lowercase()}. Reconcile the conversation before retrying."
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
        approvedIntent = null
        approvedByUserEdit = false
        zeroEffectAfterApproval = false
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
        zeroEffectAfterApproval = false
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
                val resolved = resolveSendOutcomeStatus(outcome)
                if (resolved == MessageDeliveryStatus.Blocked) {
                    attemptStore.update(MessageAttemptRecord(goal.goalKey, MessageDeliveryStatus.Blocked, toolName))
                    attemptStore.clearIfBlocked(goal.goalKey)
                    markRouteUnavailable(toolName, args, reason = outcome.result)
                    if (toolName == "operate_phone" && args.str("attention").equals("quiet", ignoreCase = true)) {
                        quietAttemptFailed = true
                    }
                    if (!status.isAttempted) {
                        status = MessageDeliveryStatus.Blocked
                        lastReason = outcome.result
                        if (approvedIntent != null) {
                            zeroEffectAfterApproval = true
                        }
                    }
                } else {
                    zeroEffectAfterApproval = false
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
        val skipVerifiedChatAmbiguity = goal.resolvedFromConversation &&
            !goal.channel.isNullOrBlank() &&
            !goal.channel.equals("SMS", ignoreCase = true)
        when {
            result.contains("More than one contact", ignoreCase = true) ||
                result.contains("has more than one number", ignoreCase = true) ||
                result.contains("No contact is exactly", ignoreCase = true) -> {
                if (!skipVerifiedChatAmbiguity) {
                    contactAmbiguous = true
                    contactLookupFailed = false
                }
            }
            result.contains("No contact matches", ignoreCase = true) ||
                result.contains("Contacts permission is not granted", ignoreCase = true) -> {
                if (!skipVerifiedChatAmbiguity) {
                    contactLookupFailed = true
                    contactAmbiguous = false
                }
            }
            else -> {
                val match = Regex("""^([^:\n]+):\s*([+\d][\d\s()-]{2,20})\s*$""", RegexOption.MULTILINE).find(result)
                if (match != null) {
                    val foundName = match.groupValues[1].trim()
                    val foundNum = match.groupValues[2].trim()
                    if (!goal.recipient.equals(foundName, ignoreCase = true)) {
                        if (!skipVerifiedChatAmbiguity) {
                            contactAmbiguous = true
                            resolvedNumber = null
                        }
                        return
                    }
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
        val prevRecipient = goal.recipient
        val prevChannel = goal.channel
        val prevAccount = goal.account
        val prevProfile = goal.profile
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
            if (key in setOf("account", "sim")) {
                goal = goal.copy(account = value.lowercase())
                accountAmbiguous = false
            }
            if (key == "profile") {
                goal = goal.copy(profile = value.lowercase())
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
        if (goal.recipient != prevRecipient ||
            goal.channel != prevChannel ||
            goal.account != prevAccount ||
            goal.profile != prevProfile
        ) {
            ambiguityNote = null
        }
    }

    private fun resolveSendOutcomeStatus(outcome: ToolOutcome): MessageDeliveryStatus {
        when (outcome.messageStatus?.trim()?.lowercase()) {
            MessageStatus.BLOCKED -> return MessageDeliveryStatus.Blocked
            MessageStatus.SUBMITTED -> return MessageDeliveryStatus.Submitted
            MessageStatus.SENT -> return MessageDeliveryStatus.Sent
            MessageStatus.DELIVERED -> return MessageDeliveryStatus.Delivered
            MessageStatus.UNKNOWN -> return MessageDeliveryStatus.Unknown
        }
        // Model summaries and untrusted app text cannot serve as receipts.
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
