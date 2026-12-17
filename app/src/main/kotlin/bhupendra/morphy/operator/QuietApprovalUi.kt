package bhupendra.morphy.operator

import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.UserPrompter
import bhupendra.morphy.core.operator.MessageStatus
import bhupendra.morphy.core.operator.MessagingGoal
import bhupendra.morphy.core.operator.OperatorResult
import bhupendra.morphy.core.operator.OperatorUi
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.FormSpec
import bhupendra.morphy.core.surface.InputKind
import bhupendra.morphy.core.surface.Item
import bhupendra.morphy.core.surface.Surface
import bhupendra.morphy.core.surface.Tone
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Explicit user-control bridge for quiet virtual-display sessions.
 * Surfaces pending approval / choice cards through [UserPrompter] (e.g. `AgentRuntime.prompt`)
 * and mirrors the waiting state into the ongoing notification via [onStatus].
 * Fails closed (`false` / `null`) when no user control is available or the user declines.
 */
internal class QuietApprovalUi(
    private val appLabel: String,
    private val goal: MessagingGoal?,
    private val prompter: UserPrompter?,
    private val onStatus: (String) -> Unit = {},
) : OperatorUi {

    override suspend fun status(text: String) {
        onStatus(text.take(80))
    }

    override suspend fun confirm(question: String): Boolean {
        val p = prompter ?: run {
            onStatus("Approval blocked: no user control available.")
            return false
        }
        onStatus("Waiting for approval: ${question.take(50)}")
        val details = buildList {
            add(Item("App", appLabel))
            goal?.recipient?.let { add(Item("Recipient", it)) }
        }
        val surface = Surface(
            title = "Allow background action?",
            icon = "🛡️",
            tone = Tone.Tertiary,
            blocks = buildList {
                add(Block.Text(question))
                if (details.isNotEmpty()) add(Block.ListBlock(details))
            },
            form = FormSpec(submitLabel = "Allow", cancelLabel = "Don't"),
        )
        val allowed = p.ask(surface) != null
        onStatus(if (allowed) "Approved — continuing in $appLabel…" else "Approval declined.")
        return allowed
    }

    override suspend fun choose(question: String, options: List<String>): String? {
        if (options.isEmpty()) return null
        val p = prompter ?: run {
            onStatus("Choice blocked: no user control available.")
            return null
        }
        onStatus("Waiting for your choice: ${question.take(50)}")
        val surface = Surface(
            title = question.take(80),
            icon = "🦾",
            tone = Tone.Primary,
            blocks = listOf(
                Block.Text("Running quietly in $appLabel. Choose an option to continue:"),
                Block.Input(
                    id = "choice",
                    kind = InputKind.Choice,
                    label = "Option",
                    options = options,
                    initial = options.first(),
                    required = true,
                ),
            ),
            form = FormSpec(submitLabel = "Continue", cancelLabel = "Stop"),
        )
        val answer = p.ask(surface) ?: run {
            onStatus("Choice stopped by user.")
            return null
        }
        val picked = (answer["choice"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        onStatus(if (picked != null) "Selected $picked — continuing…" else "Choice stopped by user.")
        return picked
    }
}

internal sealed interface ChannelResolution {
    data class Resolved(val channel: String) : ChannelResolution
    data class NeedsClarification(val message: String) : ChannelResolution
    data class Cancelled(val message: String) : ChannelResolution
}

private val KNOWN_MESSAGING_APPS = listOf(
    "WhatsApp", "WhatsApp Business", "Telegram", "Signal", "Slack",
    "Discord", "Instagram", "Messenger", "Teams", "Gmail", "Messages",
)

internal fun messagingChannelCandidates(installedLabels: List<String>): List<String> {
    if (installedLabels.isEmpty()) return emptyList()
    val matched = installedLabels.filter { label ->
        KNOWN_MESSAGING_APPS.any { known -> label.equals(known, ignoreCase = true) || label.contains(known, ignoreCase = true) }
    }.distinct()
    // Keep non-SMS apps ahead of generic Messages/SMS so SMS is never treated as the default substitute.
    return matched.sortedBy { label ->
        if (label.contains("message", ignoreCase = true) || label.contains("sms", ignoreCase = true)) 1 else 0
    }
}

/**
 * Resolves an ambiguous messaging channel once using [prompter] if available.
 * Never infers SMS as a substitute.
 */
internal suspend fun resolveMessagingChannel(
    goal: MessagingGoal,
    installedLabels: List<String>,
    prompter: UserPrompter?,
): ChannelResolution {
    goal.channel?.let { return ChannelResolution.Resolved(it) }
    val p = prompter ?: return ChannelResolution.NeedsClarification(
        "Channel is ambiguous for this message. Ask the user which app or channel to use before acting (never assume SMS).",
    )
    val candidates = messagingChannelCandidates(installedLabels)
    val targetLabel = goal.recipient?.let { " to $it" }.orEmpty()
    val input = if (candidates.isNotEmpty()) {
        Block.Input(
            id = "channel",
            kind = InputKind.Choice,
            label = "App / channel",
            options = candidates,
            initial = candidates.first(),
            required = true,
        )
    } else {
        Block.Input(
            id = "channel",
            kind = InputKind.Text,
            label = "App / channel",
            placeholder = "e.g. WhatsApp, Telegram, Signal",
            required = true,
        )
    }
    val surface = Surface(
        title = "Which app should I use?",
        icon = "💬",
        tone = Tone.Primary,
        blocks = listOf(
            Block.Text("Pick the channel to send your message$targetLabel:"),
            input,
        ),
        form = FormSpec(submitLabel = "Continue", cancelLabel = "Cancel"),
    )
    val answer = p.ask(surface) ?: return ChannelResolution.Cancelled(
        "Not sent: you cancelled choosing a messaging channel.",
    )
    val chosen = (answer["channel"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: return ChannelResolution.Cancelled("Not sent: no messaging channel was selected.")
    return ChannelResolution.Resolved(chosen)
}

internal fun messagingToolOutcome(
    result: OperatorResult?,
    sendAttempted: Boolean,
    isQuiet: Boolean,
    where: String = "",
): ToolOutcome {
    if (result == null) {
        return if (sendAttempted) {
            val prefix = if (isQuiet) "Quiet virtual-display task was stopped after a Send attempt. Your screen was not disturbed."
            else "The user stopped the task after a Send attempt."
            ToolOutcome("$prefix Check the conversation before retrying.", messageStatus = MessageStatus.Unknown.wire)
        } else {
            val prefix = if (isQuiet) "Quiet virtual-display task was stopped before sending. Your screen was not disturbed."
            else "The user stopped the task before sending."
            ToolOutcome(prefix, messageStatus = MessageStatus.Blocked.wire)
        }
    }
    val status = result.messageStatus ?: when {
        result.sentSomething && result.success -> MessageStatus.Sent
        result.sentSomething -> MessageStatus.Submitted
        sendAttempted -> MessageStatus.Unknown
        else -> MessageStatus.Blocked
    }
    val env = if (isQuiet) "on the background display " else ""
    val text = when (status) {
        MessageStatus.Sent -> "Verified ${env}in ${result.steps} steps: ${result.summary}$where"
        MessageStatus.Submitted -> "Submitted ${env}(not verified in chat) after ${result.steps} steps: ${result.summary}$where"
        MessageStatus.Unknown -> "Uncertain ${env}after ${result.steps} steps: ${result.summary}$where"
        MessageStatus.Blocked -> "Not sent ${env}(${result.steps} steps): ${result.summary}$where"
    }
    return ToolOutcome(text, messageStatus = status.wire)
}
