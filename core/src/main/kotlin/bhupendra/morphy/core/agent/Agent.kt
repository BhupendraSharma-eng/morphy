package bhupendra.morphy.core.agent

import bhupendra.morphy.core.llm.LlmEvent
import bhupendra.morphy.core.llm.LlmException
import bhupendra.morphy.core.llm.LlmProvider
import bhupendra.morphy.core.llm.LlmRequest
import bhupendra.morphy.core.llm.Msg
import bhupendra.morphy.core.surface.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

sealed interface AgentEvent {
    data object Thinking : AgentEvent
    data class TextDelta(val text: String) : AgentEvent
    data class ToolRunning(val name: String, val label: String) : AgentEvent
    data class ShowSurface(val surface: Surface) : AgentEvent
    /** A finished block of assistant text (may precede tool calls). */
    data class Reply(val text: String) : AgentEvent
    data class Failed(val message: String) : AgentEvent
    data object Done : AgentEvent
}

/**
 * The agent loop: model → tool calls → results → model, until the model answers
 * or emits only terminal (UI) tools. One loop for every entry point (typed, voice,
 * surface taps, and later proactive triggers).
 */
class Agent(
    private val tools: ToolRegistry,
    private val systemPrompt: suspend () -> String,
    /** Live state appended to each user message (keeps [systemPrompt] stable so prompt caching works). */
    private val turnContext: suspend () -> String? = { null },
    /** Read per turn, so the autonomy dial applies immediately. */
    private val maxRounds: () -> Int = { 8 },
    private val maxTokens: Int = 4096,
    private val maxHistory: Int = 30,
    /** Called after every turn with the settled history — persist it here. */
    private val onHistory: (List<Msg>) -> Unit = {},
    /** Consulted before state-changing tools once a turn has read untrusted content. */
    private val gatekeeper: Gatekeeper? = null,
    /** Reasoning effort for conversational turns ("low"/"medium"/"high"; null = model default). */
    private val reasoningEffort: () -> String? = { null },
    /** Autonomy policy applied to outbound messaging actions. */
    private val autonomy: () -> Autonomy = { Autonomy.Autonomous },
    /** Explicit approval hook for outbound sends when autonomy requires confirmation. */
    private val sendApprover: Gatekeeper? = null,
    /** Shared submission journal across backends and restarts. */
    private val attemptStore: MessageAttemptStore = InMemoryMessageAttemptStore(),
    /** True when running in a quiet/non-interactive session where screen prompts cannot be shown. */
    private val quiet: () -> Boolean = { false },
    /** Called when a repeat attempt matches an already-recorded submission; return true only after reconciliation. */
    private val reconcileAttempt: (suspend (MessageAttemptRecord) -> Boolean)? = null,
    /** Clock source for conversation-identity recency checks. */
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val history = mutableListOf<Msg>()
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private var pendingGoal: StructuredMessageGoal? = null
    private var pendingAwaitingApproval: Boolean = false
    private var pendingApprovedIntent: ApprovedSendIntent? = null
    private val verifiedIdentities = mutableListOf<VerifiedConversationIdentity>()
    private var turnCounter: Int = 0

    suspend fun reset() = lock.withLock {
        history.clear()
        pendingGoal = null
        pendingAwaitingApproval = false
        pendingApprovedIntent = null
        verifiedIdentities.clear()
        turnCounter = 0
        onHistory(emptyList())
    }

    /** The conversation so far (for archiving it). */
    suspend fun snapshot(): List<Msg> = lock.withLock { history.toList() }

    /** Inspect the recorded submission state for a messaging goal key, if any. */
    fun attemptStatus(goalKey: String): MessageAttemptRecord? = attemptStore.get(goalKey)

    /** Adds an exchange that happened outside [run] (a Gemini Live voice turn), so typed follow-ups have its context. */
    suspend fun remember(user: String, assistant: String) = lock.withLock {
        if (user.isNotBlank()) {
            turnCounter++
            history += Msg.User(user)
        }
        if (assistant.isNotBlank()) history += Msg.Assistant(assistant, emptyList())
        trim()
        onHistory(history.toList())
    }

    /** Restore a previously persisted conversation (call once at startup). */
    suspend fun restore(messages: List<Msg>) = lock.withLock {
        history.clear()
        pendingGoal = null
        pendingAwaitingApproval = false
        pendingApprovedIntent = null
        verifiedIdentities.clear()
        turnCounter = 0
        // Only resume from a user-turn boundary so tool call/result pairs stay valid.
        val start = messages.indexOfFirst { it is Msg.User }
        if (start >= 0) history += messages.drop(start).takeLast(maxHistory)
        onHistory(history.toList())   // persist right away: the restored thread is now the live one
    }

    private fun recordVerifiedIdentity(identity: VerifiedConversationIdentity) {
        verifiedIdentities.removeAll {
            it.resolvedRecipient.equals(identity.resolvedRecipient, ignoreCase = true) &&
                it.channel.equals(identity.channel, ignoreCase = true) &&
                (it.account?.lowercase().orEmpty() == identity.account?.lowercase().orEmpty()) &&
                (it.profile?.lowercase().orEmpty() == identity.profile?.lowercase().orEmpty())
        }
        verifiedIdentities += identity
        while (verifiedIdentities.size > 10) verifiedIdentities.removeAt(0)
    }

    fun run(provider: LlmProvider, userText: String): Flow<AgentEvent> = flow {
        lock.withLock {
            val checkpoint = history.size
            val currentTurn = ++turnCounter
            val ctx = turnContext()
            val utterance = MessageGoal.extractUtterance(userText)
            val parsedGoal = MessageGoal.parse(utterance)
            var cancelledFollowUp = false
            var preApprovedFromTurn = false
            val activeGoal: StructuredMessageGoal? = when (val prev = pendingGoal) {
                null -> parsedGoal.takeIf { it.isMessaging }
                else -> when (val merged = MessageGoal.mergeFollowUp(prev, utterance)) {
                    is FollowUpMerge.Updated -> {
                        if (pendingAwaitingApproval && merged.goal == prev) preApprovedFromTurn = true
                        pendingAwaitingApproval = false
                        merged.goal
                    }
                    FollowUpMerge.Cancelled -> {
                        pendingGoal = null
                        pendingAwaitingApproval = false
                        pendingApprovedIntent = null
                        cancelledFollowUp = true
                        null
                    }
                    FollowUpMerge.Unrelated -> {
                        pendingGoal = null
                        pendingAwaitingApproval = false
                        pendingApprovedIntent = null
                        parsedGoal.takeIf { it.isMessaging }
                    }
                }
            }
            val tracker = activeGoal?.let {
                MessageGoalTracker(
                    initialGoal = it,
                    tools = tools,
                    turnContextText = ctx,
                    attemptStore = attemptStore,
                    quiet = quiet(),
                    reconcileAttempt = reconcileAttempt,
                    verifiedIdentities = verifiedIdentities.toList(),
                    currentTurnIndex = currentTurn,
                    nowMs = clock(),
                )
            }

            val contextNote = tracker?.contextNote()
            val fullCtx = listOfNotNull(ctx?.takeIf { it.isNotBlank() }, contextNote).joinToString("\n").takeIf { it.isNotBlank() }
            history += Msg.User(if (fullCtx == null) userText else "$userText\n\n<context>\n$fullCtx\n</context>")
            compactOldToolResults()   // previous turns' bulky results aren't re-sent in full
            // One system prompt per turn: every round of this turn shares an identical prefix (cache hits).
            val system = systemPrompt()
            var clean = false
            // Becomes true once this turn has read third-party text (web, notifications, messages).
            var tainted = false
            try {
                val rounds = maxRounds()
                var stopReason: String? = null
                for (round in 0 until rounds) {
                    emit(AgentEvent.Thinking)
                    var completed: LlmEvent.Completed? = null
                    provider.stream(LlmRequest(system, history.toList(), tools.specs, maxTokens, reasoningEffort())).collect { ev ->
                        when (ev) {
                            is LlmEvent.TextDelta -> if (tracker == null) emit(AgentEvent.TextDelta(ev.text))
                            is LlmEvent.Thinking -> Unit
                            is LlmEvent.Completed -> completed = ev
                        }
                    }
                    val c = completed ?: throw LlmException("The model returned nothing")
                    val finalText = if (tracker != null) {
                        when {
                            c.text.isNotBlank() -> {
                                val bounded = tracker.boundReply(c.text)
                                if (c.toolCalls.isNotEmpty() && bounded != c.text.trim()) "" else bounded
                            }
                            c.toolCalls.isEmpty() && tracker.status != MessageDeliveryStatus.None -> tracker.honestStatusLine()
                            else -> ""
                        }
                    } else c.text

                    if (tracker != null && finalText.isNotBlank()) {
                        emit(AgentEvent.TextDelta(finalText))
                    }
                    history += Msg.Assistant(finalText, c.toolCalls)
                    if (finalText.isNotBlank()) emit(AgentEvent.Reply(finalText.trim()))

                    if (c.toolCalls.isEmpty()) { clean = true; break }

                    for (call in c.toolCalls) {
                        if (stopReason != null) {
                            history += Msg.ToolResult(call.id, call.name, "Skipped because this task stopped.")
                            continue
                        }
                        val tool = tools[call.name]
                        var args = runCatching { json.parseToJsonElement(call.argumentsJson) as? JsonObject }
                            .getOrNull() ?: JsonObject(emptyMap())
                        val result = if (cancelledFollowUp && MessageGoal.isMessagingTool(call.name)) {
                            "Cancelled by the user. Nothing was sent."
                        } else if (tracker == null && MessageGoal.requested(userText) && MessageGoal.navigationOnly(call.name)) {
                            MessageGoal.REDIRECT
                        } else if (tracker != null) {
                            val validationError = tracker.validateToolCall(call.name, args)
                            if (validationError != null) {
                                validationError
                            } else if (tool == null) {
                                "Error: no tool named ${call.name}"
                            } else {
                                executeTrackedTool(
                                    tracker = tracker,
                                    tool = tool,
                                    initialArgs = args,
                                    tainted = tainted,
                                    preApprovedFromTurn = preApprovedFromTurn,
                                    emitEvent = { ev -> emit(ev) },
                                    onTainted = { tainted = true },
                                    onStop = { stopReason = it },
                                )
                            }
                        } else if (tool == null) {
                            "Error: no tool named ${call.name}"
                        } else {
                            emit(AgentEvent.ToolRunning(call.name, tool.spec.label))
                            try {
                                val gate = gatekeeper?.takeIf { tainted && tool.spec.risk != Risk.Read && !tool.spec.terminal }
                                val approved = if (gate != null) gate.approve(tool.spec, args) else args
                                if (approved == null) {
                                    "The user declined this action. Don't retry it unless they ask."
                                } else {
                                    args = approved
                                    val out = tool.run(args)
                                    if (out.endTurn) stopReason = out.result
                                    if (tool.spec.untrustedOutput) tainted = true
                                    out.surface?.let { emit(AgentEvent.ShowSurface(it)) }
                                    out.result
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "Error: ${e.message ?: e::class.simpleName}"
                            }
                        }
                        history += Msg.ToolResult(call.id, call.name, result)
                    }

                    val reason = stopReason
                    if (reason != null) {
                        history += Msg.Assistant(reason)
                        emit(AgentEvent.TextDelta(reason))
                        emit(AgentEvent.Reply(reason))
                        break
                    }
                    if (c.toolCalls.all { tools[it.name]?.spec?.terminal == true }) { clean = true; break }
                    if (round == rounds - 1) {
                        val stopped = if (tracker != null) {
                            "I stopped after $rounds steps. ${tracker.honestStatusLine()}"
                        } else "I stopped after $rounds steps."
                        if (tracker != null) emit(AgentEvent.TextDelta(stopped))
                        emit(AgentEvent.Reply(stopped))
                    }
                }
                clean = true
                if (tracker != null) {
                    tracker.verifiedIdentity(currentTurn, clock())?.let(::recordVerifiedIdentity)
                    when {
                        stopReason != null -> {
                            pendingGoal = null
                            pendingAwaitingApproval = false
                            pendingApprovedIntent = null
                        }
                        tracker.status == MessageDeliveryStatus.PendingApproval -> {
                            pendingGoal = tracker.goal
                            pendingAwaitingApproval = true
                        }
                        !tracker.denied && !tracker.status.isAttempted && tracker.goal.requiresSend &&
                            (tracker.goal.channelAmbiguous || tracker.status == MessageDeliveryStatus.None || tracker.status == MessageDeliveryStatus.Blocked) -> {
                            pendingGoal = tracker.goal
                            pendingAwaitingApproval = false
                            pendingApprovedIntent = null
                        }
                        else -> {
                            pendingGoal = null
                            pendingAwaitingApproval = false
                            pendingApprovedIntent = null
                        }
                    }
                }
                emit(AgentEvent.Done)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(AgentEvent.Failed(e.message ?: "Something went wrong"))
            } finally {
                // Never leave dangling tool calls without results: providers reject that history.
                if (!clean) while (history.size > checkpoint + 1) history.removeAt(history.lastIndex)
                trim()
                onHistory(history.toList())
            }
        }
    }

    private suspend fun executeTrackedTool(
        tracker: MessageGoalTracker,
        tool: Tool,
        initialArgs: JsonObject,
        tainted: Boolean,
        preApprovedFromTurn: Boolean,
        emitEvent: suspend (AgentEvent) -> Unit,
        onTainted: () -> Unit,
        onStop: (String) -> Unit,
    ): String {
        val name = tool.spec.name
        val sendAction = tracker.isSendAction(name)
        val needsApproval = tracker.requiresSendApproval(name, autonomy(), tainted, tool.spec)
        var args = enrichToolArgs(name, initialArgs, tracker.goal)

        if (sendAction) {
            val priorRefusal = tracker.ensurePriorAttemptReconciled(name)
            if (priorRefusal != null) return priorRefusal
        }

        if ((sendAction || name == "compose_message") && tool is PreflightableTool) {
            val preflight = tool.preflight(args)
            if (!preflight.available) {
                tracker.onPreflightBlocked(name, args, preflight)
                preflight.surface?.let { emitEvent(AgentEvent.ShowSurface(tracker.boundSurface(it))) }
                return preflight.reason ?: "Route $name is unavailable."
            }
            tracker.applyPreflightResolution(preflight)
            args = enrichToolArgs(name, args, tracker.goal)
        }

        val candidate = if (sendAction) tracker.extractSendCandidate(name, args) else null

        if (needsApproval) {
            if (candidate != null && candidate.draft.isBlank()) {
                return "Nothing sent. Supply the exact outgoing draft in the message parameter before requesting approval. Do not use the task instruction as the draft."
            }
            if (sendAction && candidate != null && tracker.canReuseApproval(candidate)) {
                // Reuse the turn's exact send approval after a proven zero-effect failure.
                if (tracker.approvedByUserEdit) {
                    args = applyApprovedDraft(name, args, args, tracker.approvedIntent!!.draft, candidate)
                }
            } else if (sendAction && candidate != null && preApprovedFromTurn && !quiet() &&
                (pendingApprovedIntent == null || pendingApprovedIntent!!.matches(candidate))
            ) {
                tracker.recordApproval(candidate, edited = false)
            } else {
                val approver = if (sendAction) (sendApprover ?: gatekeeper) else gatekeeper
                val cannotPromptQuietly = sendAction && (quiet() || approver == null)
                if (cannotPromptQuietly) {
                    val msg = "Pending approval required before sending to ${tracker.goal.recipient ?: "the recipient"}" +
                        (tracker.goal.channel?.let { " via $it" } ?: "") + ". Nothing has been sent."
                    tracker.markPendingApproval(msg)
                    pendingApprovedIntent = candidate
                    return msg
                }
                if (approver != null) {
                    val approvalArgs = if (sendAction && candidate != null) enrichApprovalArgs(name, args, candidate) else args
                    val approved = approver.approve(tool.spec, approvalArgs)
                    if (approved == null) {
                        val msg = if (sendAction || MessageGoal.isDraftOnlyTool(name)) {
                            "The user declined this action. Nothing was sent. Don't retry it unless they ask."
                        } else {
                            "The user declined this action. Don't retry it unless they ask."
                        }
                        if (sendAction || MessageGoal.isDraftOnlyTool(name)) tracker.markDenied(msg)
                        return msg
                    }
                    if (sendAction && candidate != null) {
                        val editedText = extractApprovedText(approved, approvalArgs)
                        if (editedText != null && editedText.isBlank()) {
                            val msg = "Draft message text is empty after approval edit. Nothing was sent."
                            tracker.markDenied(msg)
                            return msg
                        }
                        val finalDraft = editedText?.trim() ?: candidate.draft
                        val wasEdited = editedText != null &&
                            bhupendra.morphy.core.operator.MessagingGoal.normalizeText(finalDraft) !=
                            bhupendra.morphy.core.operator.MessagingGoal.normalizeText(candidate.draft)
                        args = applyApprovedDraft(name, args, approved, finalDraft, candidate)
                        tracker.recordApproval(candidate.copy(draft = finalDraft), edited = wasEdited)
                    } else {
                        args = approved
                    }
                }
            }
        }

        if (sendAction) {
            val gateRefusal = tracker.checkAndClaimSubmission(name)
            if (gateRefusal != null) return gateRefusal
            tracker.onBeforeDispatch()
        }

        emitEvent(AgentEvent.ToolRunning(name, tool.spec.label))
        return try {
            val out = if (sendAction) {
                var ctx: kotlin.coroutines.CoroutineContext = SendGoalContext(tracker.goal.goalKey)
                tracker.approvedIntent?.let { ctx += ApprovedSendContext(it) }
                kotlinx.coroutines.withContext(ctx) { tool.run(args) }
            } else tool.run(args)
            if (tool.spec.untrustedOutput) onTainted()
            tracker.onToolOutcome(name, args, out)
            if (out.endTurn) onStop(out.result)
            out.surface?.let { emitEvent(AgentEvent.ShowSurface(tracker.boundSurface(it))) }
            if (sendAction && tracker.status == MessageDeliveryStatus.Blocked && tracker.approvedByUserEdit && tracker.approvedIntent != null) {
                "${out.result}\nUser-approved draft to preserve: \"${tracker.approvedIntent!!.draft}\""
            } else {
                out.result
            }
        } catch (e: CancellationException) {
            if (sendAction) tracker.onSendException(name, e)
            throw e
        } catch (e: Exception) {
            if (sendAction) {
                tracker.onSendException(name, e)
                "Submission outcome is unknown (${e.message ?: e::class.simpleName}). Reconcile the conversation before retrying."
            } else {
                "Error: ${e.message ?: e::class.simpleName}"
            }
        }
    }

    private fun enrichToolArgs(name: String, initialArgs: JsonObject, goal: StructuredMessageGoal): JsonObject {
        val extras = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(initialArgs)
        if (name == "reply_in_chat" && goal.channel != null && "channel" !in extras && "app" !in extras) {
            extras["channel"] = kotlinx.serialization.json.JsonPrimitive(goal.channel)
        }
        if (name in setOf("reply_in_chat", "send_sms", "operate_phone")) {
            if (goal.account != null && "account" !in extras) {
                extras["account"] = kotlinx.serialization.json.JsonPrimitive(goal.account)
            }
            if (goal.profile != null && "profile" !in extras) {
                extras["profile"] = kotlinx.serialization.json.JsonPrimitive(goal.profile)
            }
        }
        return JsonObject(extras)
    }

    private fun enrichApprovalArgs(name: String, args: JsonObject, candidate: ApprovedSendIntent): JsonObject {
        if (name != "operate_phone") return args
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(args)
        if ("channel" !in map && !candidate.channel.isNullOrBlank()) {
            map["channel"] = kotlinx.serialization.json.JsonPrimitive(candidate.channel)
        }
        if ("recipient" !in map && !candidate.recipient.isNullOrBlank()) {
            map["recipient"] = kotlinx.serialization.json.JsonPrimitive(candidate.recipient)
        }
        if ("account" !in map && !candidate.account.isNullOrBlank()) {
            map["account"] = kotlinx.serialization.json.JsonPrimitive(candidate.account)
        }
        if ("profile" !in map && !candidate.profile.isNullOrBlank()) {
            map["profile"] = kotlinx.serialization.json.JsonPrimitive(candidate.profile)
        }
        if ("message" !in map && "text" !in map && candidate.draft.isNotBlank()) {
            map["message"] = kotlinx.serialization.json.JsonPrimitive(candidate.draft)
        }
        return JsonObject(map)
    }

    private fun extractApprovedText(approved: JsonObject, approvalArgs: JsonObject): String? {
        val keys = listOf("text", "message", "body", "reply")
        for (k in keys) {
            val newVal = (approved[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            val oldVal = (approvalArgs[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
            if (newVal != null && newVal != oldVal) return newVal
        }
        return keys.firstNotNullOfOrNull { k ->
            (approved[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        }
    }

    private fun applyApprovedDraft(
        name: String,
        baseArgs: JsonObject,
        approved: JsonObject,
        finalDraft: String,
        candidate: ApprovedSendIntent,
    ): JsonObject {
        val merged = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(baseArgs)
        for ((k, v) in approved) {
            if (k in baseArgs || k in setOf("text", "message", "body", "reply", "channel", "recipient", "account", "profile")) {
                merged[k] = v
            }
        }
        if (name == "operate_phone") {
            merged["message"] = kotlinx.serialization.json.JsonPrimitive(finalDraft)
            if (!candidate.channel.isNullOrBlank()) merged["channel"] = kotlinx.serialization.json.JsonPrimitive(candidate.channel)
            if (!candidate.recipient.isNullOrBlank()) merged["recipient"] = kotlinx.serialization.json.JsonPrimitive(candidate.recipient)
            val updatedTask = buildString {
                candidate.channel?.takeIf { it.isNotBlank() }?.let { append("In $it, ") }
                append("send ")
                append(candidate.recipient ?: "the recipient")
                candidate.account?.takeIf { it.isNotBlank() }?.let { append(" (using $it account)") }
                append(": ")
                append(finalDraft)
            }
            merged["task"] = kotlinx.serialization.json.JsonPrimitive(updatedTask)
        } else {
            val textKey = listOf("text", "body", "message", "reply").firstOrNull { it in merged } ?: "text"
            merged[textKey] = kotlinx.serialization.json.JsonPrimitive(finalDraft)
        }
        return JsonObject(merged)
    }

    /** Keep recent context, cutting only at user-turn boundaries so tool call/result pairs stay intact. */
    private fun trim() {
        compactOldToolResults()
        if (history.size <= maxHistory) return
        // Cut in chunks (down to ~2/3), not one turn at a time: the front of the history then stays the same for the
        // next several turns, which is what providers' prefix caching needs.
        var cut = history.size - maxHistory * 2 / 3
        while (cut < history.size && history[cut] !is Msg.User) cut++
        repeat(cut) { history.removeAt(0) }
    }

    /**
     * Tool results from earlier turns (web pages, search digests) are only needed in full for the turn
     * that fetched them. Shrinking them keeps every later request small — the main cost lever.
     */
    private fun compactOldToolResults() {
        val lastUser = history.indexOfLast { it is Msg.User }
        for (i in 0 until lastUser.coerceAtLeast(0)) {
            val m = history[i]
            if (m is Msg.ToolResult && m.content.length > COMPACT_TO) {
                history[i] = m.copy(content = m.content.take(COMPACT_TO) + " …[trimmed]")
            }
        }
    }

    companion object { const val COMPACT_TO = 600 }
}
