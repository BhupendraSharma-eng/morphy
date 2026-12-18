package bhupendra.morphy.operator

import bhupendra.morphy.core.agent.ApprovedSendContext
import bhupendra.morphy.core.agent.PreflightableTool
import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.RoutePreflightResult
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.UserPrompter
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.operator.Attention
import bhupendra.morphy.core.operator.MessageStatus
import bhupendra.morphy.core.operator.MessagingGoal
import bhupendra.morphy.core.operator.OperatorLoop
import bhupendra.morphy.core.operator.OperatorResult
import bhupendra.morphy.core.operator.ReasonCode
import bhupendra.morphy.core.operator.RouteDecision
import bhupendra.morphy.core.operator.RouteInput
import bhupendra.morphy.core.operator.afterQuietFailure
import bhupendra.morphy.core.operator.backendNeed
import bhupendra.morphy.core.operator.parseAttention
import bhupendra.morphy.core.operator.selectRoute
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.ButtonSpec
import bhupendra.morphy.core.surface.ButtonStyle
import bhupendra.morphy.core.surface.Surface
import bhupendra.morphy.core.surface.Tone
import bhupendra.morphy.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import bhupendra.morphy.core.decide.decide
import kotlinx.serialization.json.put
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * Timed step trace, kept in a file because logcat's ring buffer rotates within minutes on a busy phone.
 *   adb shell cat /sdcard/Android/data/bhupendra.morphy/files/operator-trace.log
 */
object OperatorTrace {
    fun sink(context: android.content.Context, file: String = "operator-trace.log", tag: String = "MorphyOperator"): (String) -> Unit = { line ->
        android.util.Log.i(tag, line)
        runCatching {
            val f = java.io.File(context.getExternalFilesDir(null), file)
            if (f.length() > 256_000) f.writeText(f.readText().takeLast(128_000))
            f.appendText("${java.time.LocalTime.now().withNano(0)} $line\n")
        }
    }
}

/**
 * Lets the main agent hand a task to the operator. Route selection runs before any accessibility
 * lookup: a structured action or a quiet rejection never touches [OperatorService]. Visible mode
 * runs only when attention is explicitly "visible".
 */
class OperatorTool(
    private val settings: SettingsStore,
    private val routeFacts: (String) -> RouteInput = { RouteInput() },
    private val context: android.content.Context? = null,
    private val catalog: bhupendra.morphy.device.AppCatalog? = null,
    private val notifierProvider: () -> bhupendra.morphy.agent.TaskNotifier? = { null },
    private val prompter: UserPrompter? = null,
) : PreflightableTool {

    override val spec = ToolSpec(
        name = "operate_phone",
        label = "Using your apps",
        risk = Risk.Act,
        untrustedOutput = true,   // it reads other apps' screens
        description = "Drive an app when direct tools cannot finish the task. A chat shortcut only opens a chat. " +
            "Set attention to visible ONLY when the user explicitly chose to watch or " +
            "tapped Open with me, and quiet ONLY when they asked for a quiet lookup. Omit attention otherwise. A failed " +
            "or unavailable quiet route is never continued on the physical screen. Give ONE complete instruction.",
        parameters = schema(listOf("task")) {
            string("task", "Complete instruction, e.g. 'In WhatsApp, send Maa: Reached home'")
            string("channel", "Messaging app/channel if known (e.g. WhatsApp, Telegram). Never infer SMS.")
            string("recipient", "Exact recipient name when sending a message")
            string("message", "Complete message draft preserving every clause of the request")
            string("account", "Optional account or profile (e.g. 'work', 'personal')")
            string("why_not_simpler", "One line: which faster routes you considered (direct tools, app actions, deep links) " +
                "and why they can't do this")
            string("attention", "quiet or visible. Omit unless the user explicitly chose that mode.", listOf("quiet", "visible"))
            string("end_on", "Where to leave the user afterwards: 'home' when the job is done in the background (message sent, " +
                "setting changed) — the default; 'app' only if they need to see/continue there (playing media, a page to read, " +
                "a form to finish).", listOf("home", "app"))
        },
    )

    override suspend fun preflight(args: JsonObject): RoutePreflightResult {
        val task = (args["task"] as? JsonPrimitive)?.contentOrNull
            ?: return RoutePreflightResult(available = false, reason = "Error: task required", unavailableForTurn = false)
        val why = (args["why_not_simpler"] as? JsonPrimitive)?.contentOrNull
        val attention = parseAttention((args["attention"] as? JsonPrimitive)?.contentOrNull)
        val initialGoal = MessagingGoal.parse(
            task = task,
            channelArg = (args["channel"] as? JsonPrimitive)?.contentOrNull,
            recipientArg = (args["recipient"] as? JsonPrimitive)?.contentOrNull,
            draftArg = (args["message"] as? JsonPrimitive)?.contentOrNull,
            accountArg = (args["account"] as? JsonPrimitive)?.contentOrNull,
            profileArg = (args["profile"] as? JsonPrimitive)?.contentOrNull,
        )
        val isMessaging = initialGoal != null || bhupendra.morphy.core.agent.MessageGoal.requested(task)
        if (attention == Attention.Visible &&
            kotlin.coroutines.coroutineContext[VisibleChoice]?.request !== args
        ) {
            val out = rejectedOutcome(
                RouteDecision.Rejected(
                    ReasonCode.CONSENT_REQUIRED,
                    "Morphy needs your permission to operate the visible screen.",
                    "Choose Open with me to start, or Cancel to keep using your phone.",
                ),
                task,
                why,
                isMessaging,
            )
            return RoutePreflightResult(available = false, reason = out.result, surface = out.surface, unavailableForTurn = true)
        }
        if (isMessaging && initialGoal != null) {
            if (initialGoal.recipient.isNullOrBlank()) {
                return RoutePreflightResult(
                    available = false,
                    reason = "Recipient is missing. Ask who should receive this message before operating the app.",
                    unavailableForTurn = false,
                )
            }
            if (initialGoal.explicitDraft.isNullOrBlank() && initialGoal.clauses.isEmpty()) {
                return RoutePreflightResult(
                    available = false,
                    reason = "Message content is missing. Ask what the user wants to say before opening the chat.",
                    unavailableForTurn = false,
                )
            }
            if (initialGoal.channel == null) {
                return RoutePreflightResult(
                    available = false,
                    reason = "Channel is ambiguous for this message. Ask the user which app or channel to use before acting (never assume SMS).",
                    clarificationNeeded = true,
                    unavailableForTurn = false,
                )
            }
        }
        val offerStructured = !isMessaging &&
            attention != Attention.Visible && why.isNullOrBlank() &&
            !bhupendra.morphy.device.ToolTiers.recentlyLooked()
        val facts = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { routeFacts(task) }
        val decision = selectRoute(
            facts.copy(explicitAttention = attention, structuredDeclined = !offerStructured),
        )
        return when (decision.backendNeed()) {
            bhupendra.morphy.core.operator.ScreenBackendNeed.None -> when (decision) {
                is RouteDecision.Structured -> {
                    val out = structuredOutcome(decision, isMessaging)
                    RoutePreflightResult(available = false, reason = out.result, unavailableForTurn = isMessaging)
                }
                is RouteDecision.Rejected -> {
                    val out = rejectedOutcome(decision, task, why, isMessaging)
                    RoutePreflightResult(
                        available = false,
                        reason = out.result,
                        surface = out.surface,
                        unavailableForTurn = decision.code != ReasonCode.BUSY,
                    )
                }
                else -> {
                    val out = rejectedOutcome(
                        afterQuietFailure(ReasonCode.UNSUPPORTED, "This route does not use the screen."),
                        task,
                        why,
                        isMessaging,
                    )
                    RoutePreflightResult(available = false, reason = out.result, surface = out.surface, unavailableForTurn = true)
                }
            }
            bhupendra.morphy.core.operator.ScreenBackendNeed.QuietHost -> {
                if (context == null) {
                    val out = rejectedOutcome(afterQuietFailure(ReasonCode.HOST_UNAVAILABLE, "No quiet session context is available."), task, why, isMessaging)
                    return RoutePreflightResult(available = false, reason = out.result, surface = out.surface, unavailableForTurn = true)
                }
                if (settings.state.value.provider() == null) {
                    val out = rejectedOutcome(afterQuietFailure(ReasonCode.UNSUPPORTED, "No AI brain connected."), task, why, isMessaging)
                    return RoutePreflightResult(available = false, reason = out.result, surface = out.surface, unavailableForTurn = true)
                }
                when (val target = resolveTargetAppResult(task, initialGoal?.channel, initialGoal?.account, initialGoal?.profile)) {
                    is TargetAppResolution.Ambiguous -> RoutePreflightResult(
                        available = false,
                        reason = "Multiple profiles or apps match ${initialGoal?.channel ?: "that app"}: ${target.candidates.joinToString(", ")}. Ask the user which account or profile to use.",
                        clarificationNeeded = true,
                        unavailableForTurn = false,
                    )
                    is TargetAppResolution.Missing -> {
                        val out = rejectedOutcome(afterQuietFailure(ReasonCode.UNSUPPORTED, target.reason), task, why, isMessaging)
                        RoutePreflightResult(available = false, reason = out.result, surface = out.surface, unavailableForTurn = true)
                    }
                    is TargetAppResolution.Resolved -> RoutePreflightResult(
                        available = true,
                        resolvedRecipient = initialGoal?.recipient,
                        resolvedChannel = initialGoal?.channel ?: target.entry.matchName,
                        resolvedAccount = initialGoal?.account,
                        resolvedProfile = target.profile ?: initialGoal?.profile,
                    )
                }
            }
            bhupendra.morphy.core.operator.ScreenBackendNeed.VisibleAccessibility -> {
                if (OperatorService.instance == null) {
                    return RoutePreflightResult(
                        available = false,
                        reason = "Operator mode isn't enabled. A card asking the user to turn it on is shown.",
                        surface = Surface(
                            title = "Let me use your apps",
                            icon = "🦾",
                            tone = Tone.Primary,
                            blocks = listOf(
                                Block.Text("Turn on **Morphy operator** in Accessibility settings and I can do things inside your apps — " +
                                    "step by step, shown on screen, asking before anything irreversible."),
                                Block.Buttons(listOf(ButtonSpec("Open settings", Action.RequestPermission(ENABLE), ButtonStyle.Filled))),
                            ),
                        ),
                        unavailableForTurn = true,
                    )
                }
                if (settings.state.value.provider() == null) {
                    return RoutePreflightResult(available = false, reason = "No AI brain connected.", unavailableForTurn = true)
                }
                val resolvedProfile = if (isMessaging && initialGoal?.channel != null) {
                    when (val target = resolveTargetAppResult(task, initialGoal.channel, initialGoal.account, initialGoal.profile)) {
                        is TargetAppResolution.Ambiguous -> return RoutePreflightResult(
                            available = false,
                            reason = "Multiple profiles or apps match ${initialGoal.channel}: ${target.candidates.joinToString(", ")}. Ask the user which account or profile to use.",
                            clarificationNeeded = true,
                            unavailableForTurn = false,
                        )
                        is TargetAppResolution.Resolved -> target.profile
                        is TargetAppResolution.Missing -> null
                    }
                } else null
                RoutePreflightResult(
                    available = true,
                    resolvedRecipient = initialGoal?.recipient,
                    resolvedChannel = initialGoal?.channel,
                    resolvedAccount = initialGoal?.account,
                    resolvedProfile = resolvedProfile ?: initialGoal?.profile,
                )
            }
        }
    }

    override suspend fun run(args: JsonObject): ToolOutcome {
        val task = (args["task"] as? JsonPrimitive)?.contentOrNull ?: return ToolOutcome("Error: task required")
        val why = (args["why_not_simpler"] as? JsonPrimitive)?.contentOrNull
        val attention = parseAttention((args["attention"] as? JsonPrimitive)?.contentOrNull)
        val initialGoal = MessagingGoal.parse(
            task = task,
            channelArg = (args["channel"] as? JsonPrimitive)?.contentOrNull,
            recipientArg = (args["recipient"] as? JsonPrimitive)?.contentOrNull,
            draftArg = (args["message"] as? JsonPrimitive)?.contentOrNull,
            accountArg = (args["account"] as? JsonPrimitive)?.contentOrNull,
            profileArg = (args["profile"] as? JsonPrimitive)?.contentOrNull,
        )
        val isMessaging = initialGoal != null || bhupendra.morphy.core.agent.MessageGoal.requested(task)
        // Tool arguments are model-controlled. Only a tap in Morphy's own UI can confirm.
        if (attention == Attention.Visible &&
            kotlin.coroutines.coroutineContext[VisibleChoice]?.request !== args) {
            return rejectedOutcome(
                RouteDecision.Rejected(ReasonCode.CONSENT_REQUIRED,
                    "Morphy needs your permission to operate the visible screen.",
                    "Choose Open with me to start, or Cancel to keep using your phone."),
                task, why, isMessaging,
            )
        }
        var effectiveGoal = initialGoal
        var effectiveTask = task
        val approvedCtx = kotlin.coroutines.coroutineContext[ApprovedSendContext]?.intent
        if (approvedCtx != null && effectiveGoal != null) {
            val updated = effectiveGoal.copy(
                recipient = approvedCtx.recipient ?: effectiveGoal.recipient,
                channel = approvedCtx.channel ?: effectiveGoal.channel,
                account = effectiveGoal.account ?: approvedCtx.account,
                profile = effectiveGoal.profile ?: approvedCtx.profile,
                explicitDraft = approvedCtx.draft,
                clauses = MessagingGoal.buildClauses(approvedCtx.draft, isExplicitLiteral = true),
            )
            effectiveGoal = updated
            if (!effectiveTask.contains(approvedCtx.draft)) {
                effectiveTask = buildString {
                    updated.channel?.let { append("In $it, ") }
                    append("send ")
                    append(updated.recipient ?: "the recipient")
                    updated.account?.let { append(" (using $it account)") }
                    append(": ")
                    append(approvedCtx.draft)
                }
            }
        }
        val activeGoal = effectiveGoal
        if (isMessaging && activeGoal != null) {
            if (activeGoal.recipient.isNullOrBlank()) {
                return ToolOutcome(
                    "Recipient is missing. Ask who should receive this message before operating the app.",
                    messageStatus = MessageStatus.Blocked.wire,
                )
            }
            if (activeGoal.explicitDraft.isNullOrBlank() && activeGoal.clauses.isEmpty()) {
                return ToolOutcome(
                    "Message content is missing. Ask what the user wants to say before opening the chat.",
                    messageStatus = MessageStatus.Blocked.wire,
                )
            }
            if (activeGoal.channel == null) {
                val installedLabels = catalog?.apps?.value?.map { it.label }.orEmpty()
                when (val resolved = resolveMessagingChannel(activeGoal, installedLabels, resolvePrompter())) {
                    is ChannelResolution.Resolved -> {
                        effectiveGoal = activeGoal.copy(channel = resolved.channel)
                        effectiveTask = "In ${resolved.channel}: $effectiveTask"
                    }
                    is ChannelResolution.NeedsClarification -> return ToolOutcome(
                        resolved.message,
                        messageStatus = MessageStatus.Blocked.wire,
                    )
                    is ChannelResolution.Cancelled -> return ToolOutcome(
                        resolved.message,
                        messageStatus = MessageStatus.Blocked.wire,
                    )
                }
            }
            val acct = activeGoal.account
            if (acct != null && !effectiveTask.contains(acct, ignoreCase = true)) {
                effectiveTask = "$effectiveTask (account: $acct)"
            }
        }
        // Don't consume the one-time shortcut offer when the user already chose the visible backend.
        val offerStructured = !isMessaging &&
            attention != Attention.Visible && why.isNullOrBlank() &&
            !bhupendra.morphy.device.ToolTiers.recentlyLooked() &&
            bhupendra.morphy.device.ToolTiers.shouldBounce(effectiveTask)
        val facts = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { routeFacts(effectiveTask) }
        val decision = selectRoute(
            facts.copy(explicitAttention = attention, structuredDeclined = !offerStructured),
        )
        return when (decision.backendNeed()) {
            bhupendra.morphy.core.operator.ScreenBackendNeed.None -> when (decision) {
                is RouteDecision.Structured -> structuredOutcome(decision, isMessaging)
                is RouteDecision.Rejected -> rejectedOutcome(decision, effectiveTask, why, isMessaging)
                else -> rejectedOutcome(
                    afterQuietFailure(ReasonCode.UNSUPPORTED, "This route does not use the screen."),
                    effectiveTask, why, isMessaging,
                )
            }
            bhupendra.morphy.core.operator.ScreenBackendNeed.QuietHost ->
                runQuiet(effectiveTask, why, effectiveGoal, isMessaging)
            bhupendra.morphy.core.operator.ScreenBackendNeed.VisibleAccessibility ->
                runVisible(effectiveTask, why, args, effectiveGoal, isMessaging)
        }
    }

    private fun resolvePrompter(): UserPrompter? = prompter ?: run {
        val app = (context as? bhupendra.morphy.MorphyApp)
            ?: (context?.applicationContext as? bhupendra.morphy.MorphyApp)
        app?.graph?.runtime?.let { rt -> UserPrompter { surface -> rt.prompt(surface) } }
    }

    private fun structuredOutcome(decision: RouteDecision.Structured, messaging: Boolean): ToolOutcome {
        val lines = (listOf(decision.chosen) + decision.alternatives).joinToString("\n") { "- id=${it.id} · ${it.label}" }
        return ToolOutcome(
            "Not started — these shortcuts may open an app on your screen:\n$lines\n" +
                "If one does the job, call run_app_action with its id. Visible help starts only with attention=visible " +
                "after the user chooses Open with me. A quiet failure is not continued on the physical screen.",
            messageStatus = if (messaging) MessageStatus.Blocked.wire else null,
        )
    }

    private fun rejectedOutcome(
        decision: RouteDecision.Rejected,
        task: String,
        why: String?,
        messaging: Boolean = false,
    ): ToolOutcome {
        val openWithMe = ButtonSpec("Open with me", visibleCards.issue(Action.RunTool("operate_phone", visibleArgs(task, why))), ButtonStyle.Filled)
        val buttons = if (decision.code == ReasonCode.BUSY) listOf(ButtonSpec("Cancel", Action.Dismiss, ButtonStyle.Tonal))
            else listOf(openWithMe, ButtonSpec("Cancel", Action.Dismiss, ButtonStyle.Tonal))
        return ToolOutcome(
            "${decision.explanation} ${decision.nextAction} (${decision.code})",
            Surface(title = "Not on your screen", icon = "🦾", tone = Tone.Primary, blocks = listOf(
                Block.Text(task),
                Block.Text(decision.explanation),
                Block.Text(decision.nextAction),
                Block.Buttons(buttons),
            )),
            messageStatus = if (messaging) MessageStatus.Blocked.wire else null,
        )
    }

    private fun visibleArgs(task: String, why: String?): String = buildJsonObject {
        put("task", task)
        put("attention", "visible")
        if (!why.isNullOrBlank()) put("why_not_simpler", why)
    }.toString()

    /**
     * Isolated virtual-display backend via `MorphyHost`. Never touches display 0 and never
     * falls back to [OperatorService] on failure.
     */
    private suspend fun runQuiet(
        task: String,
        why: String?,
        goal: MessagingGoal?,
        messaging: Boolean,
    ): ToolOutcome {
        val ctx = context ?: return rejectedOutcome(
            afterQuietFailure(ReasonCode.HOST_UNAVAILABLE, "No quiet session context is available."),
            task, why, messaging,
        )
        val s = settings.state.value
        val provider = s.provider() ?: return rejectedOutcome(
            afterQuietFailure(ReasonCode.UNSUPPORTED, "No AI brain connected."),
            task, why, messaging,
        )
        val targetApp = when (val resolved = resolveTargetAppResult(task, goal?.channel, goal?.account, goal?.profile)) {
            is TargetAppResolution.Resolved -> resolved.entry
            is TargetAppResolution.Ambiguous -> return ToolOutcome(
                "Multiple profiles or apps match ${goal?.channel ?: "that app"}: ${resolved.candidates.joinToString(", ")}. Ask the user which account or profile to use.",
                messageStatus = if (messaging) MessageStatus.Blocked.wire else null,
            )
            is TargetAppResolution.Missing -> return rejectedOutcome(
                afterQuietFailure(ReasonCode.UNSUPPORTED, resolved.reason),
                task,
                why,
                messaging,
            )
        }
        val opened = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            QuietHostClient(ctx, catalog).openSession(targetApp.pkg)
        }
        val session = when (opened) {
            is QuietHostOpenResult.Failed -> return rejectedOutcome(
                afterQuietFailure(opened.code, opened.explanation),
                task, why, messaging,
            )
            is QuietHostOpenResult.Opened -> opened.session
        }

        val notifier = notifierProvider()
        val startedWallMs = System.currentTimeMillis()
        OperatorTrace.sink(ctx)("=== quiet task (${s.autonomy}, ${s.model}, display=${session.displayId}, app=${targetApp.pkg}): $task" +
            (why?.let { "\n    why operator: $it" } ?: ""))
        notifier?.showQuietTask(session.sessionId, "Running in ${targetApp.label}…", startedWallMs)

        val quietUi = QuietApprovalUi(
            appLabel = targetApp.label,
            goal = goal,
            prompter = resolvePrompter(),
            onStatus = { statusText -> notifier?.showQuietTask(session.sessionId, statusText, startedWallMs) },
        )

        var sendAttempted = false
        val screenOff = java.util.concurrent.atomic.AtomicBoolean(false)
        var stopReceiver: android.content.BroadcastReceiver? = null
        val result: OperatorResult? = try {
            coroutineScope {
                val run = async(kotlinx.coroutines.Dispatchers.IO) {
                    OperatorLoop(
                        provider, session, quietUi,
                        maxSteps = s.autonomy.operatorSteps,
                        ownerName = s.userName.ifBlank { "the user" },
                        autonomy = s.autonomy,
                        deepEffort = s.mainEffort?.takeIf { it != "low" },
                        trace = OperatorTrace.sink(ctx),
                        onSendAttempt = { sendAttempted = true },
                    ).run(task, goal)
                }
                val receiver = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                        if (intent?.action == android.content.Intent.ACTION_SCREEN_OFF) screenOff.set(true)
                        run.cancel()
                        session.stop()
                    }
                }
                stopReceiver = receiver
                runCatching {
                    ctx.registerReceiver(
                        receiver,
                        android.content.IntentFilter(bhupendra.morphy.agent.TaskNotifier.ACTION_QUIET_STOP).apply {
                            addAction(android.content.Intent.ACTION_SCREEN_OFF)
                        },
                        android.content.Context.RECEIVER_NOT_EXPORTED,
                    )
                }
                try {
                    run.await()
                } catch (e: CancellationException) {
                    session.stop()
                    currentCoroutineContext().ensureActive()
                    null
                }
            }
        } finally {
            stopReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
            notifier?.clearQuietTask()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { session.close() }
        }

        if (result == null || result.endTurn || (session.isCancelled() && !session.secureBlocked)) {
            val outcome = if (messaging) messagingToolOutcome(result, sendAttempted, isQuiet = true)
                else ToolOutcome(result?.summary ?: "Background work stopped.")
            val reason = if (screenOff.get()) "The screen turned off. " else ""
            return outcome.copy(result = reason + outcome.result, endTurn = true)
        }

        if (session.secureBlocked) {
            if (sendAttempted) {
                return ToolOutcome(
                    "A protected (FLAG_SECURE) window appeared on the virtual display after a Send attempt. " +
                        "Your screen was not disturbed; check the conversation before retrying.",
                    messageStatus = MessageStatus.Unknown.wire,
                )
            }
            return rejectedOutcome(
                afterQuietFailure(ReasonCode.DENIED, "A protected (FLAG_SECURE) window was detected on the virtual display."),
                task, why, messaging,
            )
        }
        if (messaging) {
            return messagingToolOutcome(result, sendAttempted, isQuiet = true)
        }
        return ToolOutcome(when {
            result.success -> "Done quietly on the background display in ${result.steps} steps: ${result.summary}."
            else -> "Quiet virtual-display task did not finish after ${result.steps} steps: ${result.summary}."
        })
    }

    private sealed interface TargetAppResolution {
        data class Resolved(val entry: bhupendra.morphy.device.AppEntry, val profile: String?) : TargetAppResolution
        data class Ambiguous(val candidates: List<String>) : TargetAppResolution
        data class Missing(val reason: String) : TargetAppResolution
    }

    private fun resolveTargetAppResult(
        task: String,
        preferredChannel: String? = null,
        preferredAccount: String? = null,
        preferredProfile: String? = null,
    ): TargetAppResolution {
        val apps = catalog?.apps?.value.orEmpty()
        if (apps.isEmpty()) {
            return TargetAppResolution.Missing("Could not identify which app to open on the virtual display.")
        }
        val selector = (preferredProfile ?: preferredAccount)?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        if (!preferredChannel.isNullOrBlank()) {
            var matches = apps.filter {
                it.matchName.equals(preferredChannel, ignoreCase = true) ||
                    it.label.equals(preferredChannel, ignoreCase = true) ||
                    it.pkg == preferredChannel
            }
            if (matches.isEmpty() && preferredChannel.equals("SMS", ignoreCase = true)) {
                matches = apps.filter {
                    it.matchName.equals("Messages", ignoreCase = true) ||
                        it.matchName.contains("Messages", ignoreCase = true) ||
                        it.pkg == "com.google.android.apps.messaging"
                }
            }
            if (matches.isEmpty()) {
                return TargetAppResolution.Missing("Could not find $preferredChannel installed on this device.")
            }
            val hadMultiple = matches.size > 1
            if (hadMultiple && selector != null) {
                val filtered = when {
                    selector in setOf("work", "office", "business") ->
                        matches.filter { catalog?.isWork(it) == true || it.label.contains("work", ignoreCase = true) || it.pkg.contains("w4b") }
                    selector in setOf("personal", "home", "primary") ->
                        matches.filter { catalog?.isWork(it) != true && !it.pkg.contains("w4b") }
                    else -> matches.filter { it.label.contains(selector, ignoreCase = true) }
                }
                if (filtered.isNotEmpty()) matches = filtered
            }
            if (matches.size > 1) {
                val labels = matches.map {
                    if (catalog?.isWork(it) == true) "${it.label} (work)" else "${it.label} (personal)"
                }.distinct()
                return TargetAppResolution.Ambiguous(labels)
            }
            val chosen = matches.single()
            val profile = when {
                catalog?.isWork(chosen) == true -> "work"
                hadMultiple -> "personal"
                else -> null
            }
            return TargetAppResolution.Resolved(chosen, profile)
        }
        val lower = task.lowercase()
        val chosen = apps
            .sortedByDescending { it.label.length }
            .firstOrNull { app ->
                app.label.length >= 2 && lower.contains(app.label.lowercase())
            } ?: return TargetAppResolution.Missing("Could not identify which app to open on the virtual display.")
        val profile = if (catalog?.isWork(chosen) == true) "work" else null
        return TargetAppResolution.Resolved(chosen, profile)
    }

    /** Physical accessibility backend. Only called after an explicit visible choice. */
    private suspend fun runVisible(
        task: String,
        why: String?,
        args: JsonObject,
        goal: MessagingGoal?,
        messaging: Boolean,
    ): ToolOutcome {
        val service = OperatorService.instance ?: return ToolOutcome(
            "Operator mode isn't enabled. A card asking the user to turn it on is shown.",
            Surface(title = "Let me use your apps", icon = "🦾", tone = Tone.Primary, blocks = listOf(
                Block.Text("Turn on **Morphy operator** in Accessibility settings and I can do things inside your apps — " +
                    "step by step, shown on screen, asking before anything irreversible."),
                Block.Buttons(listOf(ButtonSpec("Open settings", Action.RequestPermission(ENABLE), ButtonStyle.Filled))),
            )),
            messageStatus = if (messaging) MessageStatus.Blocked.wire else null,
        )
        val s = settings.state.value
        val provider = s.provider() ?: return ToolOutcome(
            "No AI brain connected.",
            messageStatus = if (messaging) MessageStatus.Blocked.wire else null,
        )
        // If invoked from the floating assistant, get it out of the way so the app underneath can be operated.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { bhupendra.morphy.assist.AssistBridge.hidePanel?.invoke() }
        val overlay = service.overlay
        overlay.show(task.take(48))
        OperatorTrace.sink(service)("=== task (${s.autonomy}, ${s.model}): $task" + (why?.let { "\n    why operator: $it" } ?: ""))

        var sendAttempted = false
        val result: OperatorResult? = coroutineScope {
            val run = async {
                OperatorLoop(
                    provider, service, overlay,
                    maxSteps = s.autonomy.operatorSteps,
                    ownerName = s.userName.ifBlank { "the user" },
                    autonomy = s.autonomy,
                    deepEffort = s.mainEffort?.takeIf { it != "low" },   // escalations think at least as hard as you chose
                    trace = OperatorTrace.sink(service),
                    onSendAttempt = { sendAttempted = true },
                ).run(task, goal)
            }
            overlay.onStop = { run.cancel() }
            try {
                run.await()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()   // the whole turn was cancelled: propagate
                null                                        // only the task was stopped from the overlay
            }
        }
        // Where to leave the user is decided in code, with evidence — low-effort models kept saying "app" after sending.
        val asked = (args["end_on"] as? JsonPrimitive)?.contentOrNull
        val wantsToSee = STAY.containsMatchIn(task)
        // A typed decision over the whole picture (task + what actually happened); keyword heuristic as fallback.
        val decided: Boolean? = if (result != null && result.success && asked == null) {
            (service.application as bhupendra.morphy.MorphyApp).graph.runtime.decide(
                bhupendra.morphy.core.agent.PriorityLane.Priority.Urgent, bhupendra.morphy.agent.Origin.User, preferLocal = true,
            ) { d ->
                d.decide(kotlinx.serialization.json.buildJsonObject {
                    put("task", task); put("outcome", result.summary); put("tapped_send_or_post", result.sentSomething)
                }) {
                    // Goal-based wording: 10/10 on real tasks (step-based wording misread "open the chat and send hi" as "app").
                    pick("end_on", "The task is finished. Judge by its GOAL, not the steps taken: where should the user be left now?",
                        "home" to "the goal was to get something DONE — a message was sent (even if a chat had to be opened to send it), " +
                            "a setting changed, someone added or invited, something counted or looked up",
                        "app" to "the goal was for the user to SEE or USE that screen — media playing, a page/article/product to read, " +
                            "a chat they asked to open without sending anything, a form left for them to finish")
                }.pick("end_on")?.choice == "home"
            }
        } else null
        val goHome = when {
            result == null -> false                      // stopped by the user: leave them where they are
            messaging && result.messageStatus != MessageStatus.Sent -> false
            asked == "home" -> true
            asked == "app" -> false
            !result.success -> result.returnHome         // failures usually need the user right here
            decided != null -> decided
            result.sentSomething && !wantsToSee -> true  // the job (send/post/reply) is done in the background
            else -> result.returnHome
        }
        if (goHome) {
            // Job done in the background: bring the user back to Morphy (their home), where the summary lands.
            overlay.hide()
            service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        } else {
            // The screen is the result (or the user must take over): leave them here with a brief note.
            overlay.finish(when {
                result == null -> "Stopped."
                result.success -> "✓ ${result.summary}"
                else -> result.summary
            })
        }
        val where = if (goHome) " The user is back on the home screen." else " The user was left in the app on that screen."
        if (messaging) {
            return messagingToolOutcome(result, sendAttempted, isQuiet = false, where = where)
        }
        return ToolOutcome(when {
            result == null -> "The user stopped the task from the overlay."
            result.success -> "Done in ${result.steps} steps: ${result.summary}.$where"
            else -> "Not completed after ${result.steps} steps: ${result.summary}.$where"
        })
    }

    companion object {
        const val ENABLE = "morphy.accessibility"
        private val STAY = Regex("\\b(show me|let me see|leave me|stay|keep it open|open (it|the)|play|watch|read)\\b", RegexOption.IGNORE_CASE)
    }
}

// Bind the visible choice to this one card invocation, outside the model's JSON.
private class VisibleChoice(val request: JsonObject) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<VisibleChoice>
}

private val visibleCards = bhupendra.morphy.core.operator.OneShotChoice<Action.RunTool>()

internal suspend fun runTappedTool(tool: Tool, args: JsonObject, action: Action.RunTool): ToolOutcome =
    if (tool.spec.name == "operate_phone" && visibleCards.consume(action)) {
        kotlinx.coroutines.withContext(VisibleChoice(args)) { tool.run(args) }
    } else tool.run(args)
