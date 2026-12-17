package bhupendra.morphy.core.intents

import java.util.Locale

/**
 * Pure routing, validation, and outcome reporting policy for direct messaging routes
 * (`reply_in_chat`, `send_sms`, `compose_message`).
 *
 * Enforces exact recipient and channel resolution, refuses silent SMS substitution,
 * and distinguishes submitted, sent, unknown, and blocked outcomes.
 */
object MessageStatuses {
    const val SUBMITTED = "submitted"
    const val SENT = "sent"
    const val UNKNOWN = "unknown"
    const val BLOCKED = "blocked"
}

data class ReplyChatTarget(
    val threadKey: String,
    val conversation: String,
    val app: String,
    val packageName: String = threadKey.substringBefore('/', ""),
    val seenAt: Long = 0L,
    val profile: String? = null,
)

enum class DirectBlockReason {
    MissingInput,
    NoMatch,
    ChannelMismatch,
    AmbiguousRecipient,
    AmbiguousChannel,
    AmbiguousThread,
    ActionUnavailable,
    ExpiredOrRefused,
}

sealed interface DirectReplyResolution {
    data class Resolved(val target: ReplyChatTarget) : DirectReplyResolution
    data class Blocked(
        val reason: String,
        val code: DirectBlockReason,
        val candidates: List<ReplyChatTarget> = emptyList(),
    ) : DirectReplyResolution
}

sealed interface DirectSendDispatch {
    data object Submitted : DirectSendDispatch
    data class Blocked(val reason: String) : DirectSendDispatch
    data class Uncertain(val reason: String) : DirectSendDispatch
}

data class DirectMessageResult(
    val text: String,
    val messageStatus: String,
)

sealed interface SmsChannelValidation {
    data object Allowed : SmsChannelValidation
    data class Blocked(val message: String) : SmsChannelValidation
}

sealed interface ComposeSmsValidation {
    data class Ready(val to: String, val text: String) : ComposeSmsValidation
    data class Blocked(val message: String) : ComposeSmsValidation
}

enum class SmsPartStatus {
    SentOk,
    BlockedPreSend,
    FailedUncertain,
    TimedOut,
}

data class SmsPartReport(
    val status: SmsPartStatus,
    val detail: String? = null,
)

private val smsExplicitChannels = setOf(
    "sms",
    "mms",
    "text",
    "text message",
    "text messages",
    "sms/mms",
    "default sms",
    "google messages",
    "android messages",
)

private val smsNotificationLabels = setOf(
    "messages",
    "messaging",
    "sms",
    "sms/mms",
    "text messages",
    "google messages",
    "android messages",
)

private val smsKnownPackages = setOf(
    "com.google.android.apps.messaging",
    "com.android.mms",
    "com.android.messaging",
    "com.samsung.android.messaging",
    "com.motorola.messaging",
)

fun normalizeRecipientName(raw: String): String =
    raw.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

fun normalizeChannelToken(raw: String): String =
    raw.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

fun isSmsAppChannel(appLabel: String, packageName: String = ""): Boolean =
    normalizeChannelToken(appLabel) in smsNotificationLabels ||
        packageName.trim().lowercase(Locale.ROOT) in smsKnownPackages

fun channelMatches(requested: String, appLabel: String, packageName: String = ""): Boolean {
    val req = normalizeChannelToken(requested)
    if (req.isEmpty()) return false
    val normApp = normalizeChannelToken(appLabel)
    val normPkg = packageName.trim().lowercase(Locale.ROOT)
    if (req == normApp || (normPkg.isNotEmpty() && req == normPkg)) return true
    return req in smsExplicitChannels && isSmsAppChannel(appLabel, packageName)
}

/**
 * Resolves a notification-backed direct reply against [targets].
 *
 * Requires an exact recipient match (case- and whitespace-normalized) and a unique channel/thread.
 * If [channel] is given, only matching channels are eligible; another app or SMS is never substituted.
 */
fun resolveDirectReplyTarget(
    to: String?,
    channel: String?,
    threadKey: String?,
    text: String?,
    targets: List<ReplyChatTarget>,
    account: String? = null,
    profile: String? = null,
): DirectReplyResolution {
    val cleanText = text?.trim().orEmpty()
    val cleanTo = to?.trim().orEmpty()
    val cleanChannel = channel?.trim().orEmpty()
    val cleanThread = threadKey?.trim().orEmpty()
    val cleanProfile = (profile ?: account)?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

    if (cleanText.isEmpty() || (cleanTo.isEmpty() && cleanThread.isEmpty())) {
        return DirectReplyResolution.Blocked(
            "Recipient and message are required. Nothing was sent.",
            DirectBlockReason.MissingInput,
        )
    }

    if (cleanThread.isNotEmpty()) {
        val byThread = targets.filter { it.threadKey == cleanThread }
        if (byThread.isEmpty()) {
            return DirectReplyResolution.Blocked(
                "No recent chat notification matches thread \"$cleanThread\". Nothing was sent.",
                DirectBlockReason.NoMatch,
            )
        }
        if (byThread.size > 1) {
            return DirectReplyResolution.Blocked(
                "Multiple chats match thread \"$cleanThread\". Nothing was sent.",
                DirectBlockReason.AmbiguousThread,
                byThread,
            )
        }
        val chosen = byThread.single()
        if (cleanTo.isNotEmpty() && normalizeRecipientName(cleanTo) != normalizeRecipientName(chosen.conversation)) {
            return DirectReplyResolution.Blocked(
                "Thread \"$cleanThread\" belongs to \"${chosen.conversation}\", not \"$cleanTo\". Nothing was sent.",
                DirectBlockReason.NoMatch,
                listOf(chosen),
            )
        }
        if (cleanChannel.isNotEmpty() && !channelMatches(cleanChannel, chosen.app, chosen.packageName)) {
            return DirectReplyResolution.Blocked(
                "Thread \"$cleanThread\" is on ${chosen.app}, not \"$cleanChannel\". Do not substitute another channel. Nothing was sent.",
                DirectBlockReason.ChannelMismatch,
                listOf(chosen),
            )
        }
        if (cleanProfile != null && chosen.profile != null && !chosen.profile.equals(cleanProfile, ignoreCase = true)) {
            return DirectReplyResolution.Blocked(
                "Thread \"$cleanThread\" belongs to profile \"${chosen.profile}\", not \"$cleanProfile\". Nothing was sent.",
                DirectBlockReason.ChannelMismatch,
                listOf(chosen),
            )
        }
        return DirectReplyResolution.Resolved(chosen)
    }

    val wantedName = normalizeRecipientName(cleanTo)
    val exactMatches = targets
        .filter { normalizeRecipientName(it.conversation) == wantedName }
        .sortedByDescending { it.seenAt }

    if (exactMatches.isEmpty()) {
        val close = if (cleanChannel.isEmpty()) {
            targets.filter {
                val cand = normalizeRecipientName(it.conversation)
                cand.contains(wantedName) || wantedName.contains(cand)
            }.sortedByDescending { it.seenAt }.take(4)
        } else {
            emptyList()
        }
        val hint = if (close.isNotEmpty()) {
            " (found: ${close.joinToString { "${it.conversation} (${it.app})" }}; ask which chat to use)"
        } else {
            ""
        }
        val scope = if (cleanChannel.isNotEmpty()) " on \"$cleanChannel\"" else ""
        return DirectReplyResolution.Blocked(
            "No exact recent chat notification for \"$cleanTo\"$scope$hint. Nothing was sent.",
            DirectBlockReason.NoMatch,
            close,
        )
    }

    if (cleanChannel.isNotEmpty()) {
        val channelMatched = exactMatches.filter { channelMatches(cleanChannel, it.app, it.packageName) }
        if (channelMatched.isEmpty()) {
            val available = exactMatches.joinToString { "${it.conversation} (${it.app})" }
            return DirectReplyResolution.Blocked(
                "No recent chat notification for \"$cleanTo\" on \"$cleanChannel\" (only found: $available). Do not substitute another channel. Nothing was sent.",
                DirectBlockReason.ChannelMismatch,
                exactMatches,
            )
        }
        val profileMatched = if (cleanProfile != null && channelMatched.any { it.profile != null }) {
            channelMatched.filter { it.profile?.equals(cleanProfile, ignoreCase = true) == true }
        } else channelMatched
        if (profileMatched.isEmpty()) {
            val available = channelMatched.joinToString { "${it.conversation} (${it.app}${it.profile?.let { p -> " · $p" } ?: ""})" }
            return DirectReplyResolution.Blocked(
                "No recent chat notification for \"$cleanTo\" on \"$cleanChannel\" ($cleanProfile) (found: $available). Nothing was sent.",
                DirectBlockReason.ChannelMismatch,
                channelMatched,
            )
        }
        if (profileMatched.size > 1) {
            val available = profileMatched.joinToString { "${it.conversation} (${it.app}${it.profile?.let { p -> " · $p" } ?: ""}) [${it.threadKey}]" }
            return DirectReplyResolution.Blocked(
                "Multiple chats match \"$cleanTo\" on \"$cleanChannel\": $available. Ask which chat to use. Nothing was sent.",
                DirectBlockReason.AmbiguousThread,
                profileMatched,
            )
        }
        return DirectReplyResolution.Resolved(profileMatched.single())
    }

    if (exactMatches.size > 1) {
        val distinctApps = exactMatches.map { normalizeChannelToken(it.app) }.distinct()
        val reason = if (distinctApps.size > 1) DirectBlockReason.AmbiguousChannel else DirectBlockReason.AmbiguousRecipient
        val available = exactMatches.joinToString {
            if (distinctApps.size > 1) "${it.conversation} (${it.app})" else "${it.conversation} (${it.app}${it.profile?.let { p -> " · $p" } ?: ""}) [${it.threadKey}]"
        }
        return DirectReplyResolution.Blocked(
            "Ambiguous recipient \"$cleanTo\" across multiple chats: $available. Ask which channel or chat to use. Nothing was sent.",
            reason,
            exactMatches,
        )
    }

    val single = exactMatches.single()
    if (cleanProfile != null && single.profile != null && !single.profile.equals(cleanProfile, ignoreCase = true)) {
        return DirectReplyResolution.Blocked(
            "Recent chat for \"$cleanTo\" (${single.app}) is on profile \"${single.profile}\", not \"$cleanProfile\". Nothing was sent.",
            DirectBlockReason.ChannelMismatch,
            exactMatches,
        )
    }
    return DirectReplyResolution.Resolved(single)
}

fun formatDirectReplyOutcome(target: ReplyChatTarget, dispatch: DirectSendDispatch): DirectMessageResult =
    when (dispatch) {
        DirectSendDispatch.Submitted -> DirectMessageResult(
            text = "Submitted reply to ${target.conversation} via ${target.app} notification. Send and delivery are unverified.",
            messageStatus = MessageStatuses.SUBMITTED,
        )
        is DirectSendDispatch.Blocked -> DirectMessageResult(
            text = "Reply not sent to ${target.conversation} (${target.app}): ${dispatch.reason}",
            messageStatus = MessageStatuses.BLOCKED,
        )
        is DirectSendDispatch.Uncertain -> DirectMessageResult(
            text = "Reply status for ${target.conversation} (${target.app}) is uncertain: ${dispatch.reason}. Check the chat before retrying.",
            messageStatus = MessageStatuses.UNKNOWN,
        )
    }

/** Prevents SMS tools (`send_sms`, `compose_message`) from substituting for another requested app/channel. */
fun validateSmsChannel(channel: String?): SmsChannelValidation {
    val clean = channel?.trim().orEmpty()
    if (clean.isEmpty()) return SmsChannelValidation.Allowed
    if (normalizeChannelToken(clean) in smsExplicitChannels) return SmsChannelValidation.Allowed
    return SmsChannelValidation.Blocked(
        "SMS cannot substitute for \"$clean\". Nothing was sent.",
    )
}

fun validateComposeSms(to: String?, text: String?, channel: String? = null): ComposeSmsValidation {
    when (val ch = validateSmsChannel(channel)) {
        is SmsChannelValidation.Blocked -> return ComposeSmsValidation.Blocked(
            ch.message.replace("Nothing was sent.", "Nothing was drafted or sent."),
        )
        SmsChannelValidation.Allowed -> Unit
    }
    val parsed = smsAddress(to)
    if (parsed is DialRequest.Rejected) {
        return ComposeSmsValidation.Blocked(parsed.message.replace("send a text", "draft a text"))
    }
    val body = text?.trim().orEmpty()
    if (body.isEmpty()) {
        return ComposeSmsValidation.Blocked("The text is empty, so I didn't draft a message.")
    }
    return ComposeSmsValidation.Ready((parsed as DialRequest.Number).shown, body)
}

/**
 * Classifies an SMS dispatch from per-part `sentIntent` callbacks.
 * Never promotes unconfirmed submission or partial failure to "sent".
 */
fun classifySmsOutcome(to: String, parts: List<SmsPartReport>): DirectMessageResult {
    if (parts.isEmpty()) {
        return DirectMessageResult(
            text = "No SMS parts were prepared for $to. Nothing was sent.",
            messageStatus = MessageStatuses.BLOCKED,
        )
    }
    if (parts.all { it.status == SmsPartStatus.SentOk }) {
        return DirectMessageResult(
            text = "Sent SMS to $to (accepted by your carrier; delivery to the recipient's device is unconfirmed).",
            messageStatus = MessageStatuses.SENT,
        )
    }
    if (parts.all { it.status == SmsPartStatus.BlockedPreSend }) {
        val reasons = parts.mapNotNull { it.detail?.takeIf(String::isNotBlank) }.distinct().joinToString(", ")
            .ifBlank { "carrier or radio unavailable" }
        return DirectMessageResult(
            text = "SMS to $to was not sent ($reasons).",
            messageStatus = MessageStatuses.BLOCKED,
        )
    }
    if (parts.all { it.status == SmsPartStatus.TimedOut }) {
        return DirectMessageResult(
            text = "Submitted SMS to $to, but send confirmation timed out. Status is unknown; check Messages before retrying.",
            messageStatus = MessageStatuses.UNKNOWN,
        )
    }
    val sentCount = parts.count { it.status == SmsPartStatus.SentOk }
    val reasons = parts.filter { it.status != SmsPartStatus.SentOk }
        .mapNotNull { it.detail?.takeIf(String::isNotBlank) ?: if (it.status == SmsPartStatus.TimedOut) "confirmation timed out" else null }
        .distinct()
        .joinToString(", ")
        .ifBlank { "unconfirmed modem status" }
    val text = if (sentCount > 0) {
        "SMS to $to may have been partially sent ($sentCount/${parts.size} parts confirmed; remaining: $reasons). Status is unknown; check Messages before retrying."
    } else {
        "SMS send to $to did not confirm completion ($reasons). Status is unknown; check Messages before retrying."
    }
    return DirectMessageResult(text = text, messageStatus = MessageStatuses.UNKNOWN)
}
