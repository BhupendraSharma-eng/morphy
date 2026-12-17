package bhupendra.morphy.operator

import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.operator.Attention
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
) : Tool {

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
            string("why_not_simpler", "One line: which faster routes you considered (direct tools, app actions, deep links) " +
                "and why they can't do this")
            string("attention", "quiet or visible. Omit unless the user explicitly chose that mode.", listOf("quiet", "visible"))
            string("end_on", "Where to leave the user afterwards: 'home' when the job is done in the background (message sent, " +
                "setting changed) — the default; 'app' only if they need to see/continue there (playing media, a page to read, " +
                "a form to finish).", listOf("home", "app"))
        },
    )

    override suspend fun run(args: JsonObject): ToolOutcome {
        val task = (args["task"] as? JsonPrimitive)?.contentOrNull ?: return ToolOutcome("Error: task required")
        val why = (args["why_not_simpler"] as? JsonPrimitive)?.contentOrNull
        val attention = parseAttention((args["attention"] as? JsonPrimitive)?.contentOrNull)
        // Tool arguments are model-controlled. Only a tap in Morphy's own UI can confirm.
        if (attention == Attention.Visible &&
            kotlin.coroutines.coroutineContext[VisibleChoice]?.request !== args) {
            return rejectedOutcome(
                RouteDecision.Rejected(ReasonCode.CONSENT_REQUIRED,
                    "Morphy needs your permission to operate the visible screen.",
                    "Choose Open with me to start, or Cancel to keep using your phone."),
                task, why,
            )
        }
        // Don't consume the one-time shortcut offer when the user already chose the visible backend.
        val offerStructured = !bhupendra.morphy.core.agent.MessageGoal.requested(task) &&
            attention != Attention.Visible && why.isNullOrBlank() &&
            !bhupendra.morphy.device.ToolTiers.recentlyLooked() &&
            bhupendra.morphy.device.ToolTiers.shouldBounce(task)
        val facts = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { routeFacts(task) }
        val decision = selectRoute(
            facts.copy(explicitAttention = attention, structuredDeclined = !offerStructured),
        )
        return when (decision.backendNeed()) {
            bhupendra.morphy.core.operator.ScreenBackendNeed.None -> when (decision) {
                is RouteDecision.Structured -> structuredOutcome(decision)
                is RouteDecision.Rejected -> rejectedOutcome(decision, task, why)
                else -> rejectedOutcome(
                    afterQuietFailure(ReasonCode.UNSUPPORTED, "This route does not use the screen."),
                    task, why,
                )
            }
            bhupendra.morphy.core.operator.ScreenBackendNeed.QuietHost -> runQuiet(task, why)
            bhupendra.morphy.core.operator.ScreenBackendNeed.VisibleAccessibility -> runVisible(task, why, args)
        }
    }

    private fun structuredOutcome(decision: RouteDecision.Structured): ToolOutcome {
        val lines = (listOf(decision.chosen) + decision.alternatives).joinToString("\n") { "- id=${it.id} · ${it.label}" }
        return ToolOutcome(
            "Not started — these shortcuts may open an app on your screen:\n$lines\n" +
                "If one does the job, call run_app_action with its id. Visible help starts only with attention=visible " +
                "after the user chooses Open with me. A quiet failure is not continued on the physical screen.",
        )
    }

    private fun rejectedOutcome(decision: RouteDecision.Rejected, task: String, why: String?): ToolOutcome {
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
    private suspend fun runQuiet(task: String, why: String?): ToolOutcome {
        val ctx = context ?: return rejectedOutcome(
            afterQuietFailure(ReasonCode.HOST_UNAVAILABLE, "No quiet session context is available."),
            task, why,
        )
        val s = settings.state.value
        val provider = s.provider() ?: return rejectedOutcome(
            afterQuietFailure(ReasonCode.UNSUPPORTED, "No AI brain connected."),
            task, why,
        )
        val targetApp = resolveTargetApp(task) ?: return rejectedOutcome(
            afterQuietFailure(ReasonCode.UNSUPPORTED, "Could not identify which app to open on the virtual display."),
            task, why,
        )
        val opened = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            QuietHostClient(ctx, catalog).openSession(targetApp.pkg)
        }
        val session = when (opened) {
            is QuietHostOpenResult.Failed -> return rejectedOutcome(
                afterQuietFailure(opened.code, opened.explanation),
                task, why,
            )
            is QuietHostOpenResult.Opened -> opened.session
        }

        val notifier = notifierProvider()
        val startedWallMs = System.currentTimeMillis()
        OperatorTrace.sink(ctx)("=== quiet task (${s.autonomy}, ${s.model}, display=${session.displayId}, app=${targetApp.pkg}): $task" +
            (why?.let { "\n    why operator: $it" } ?: ""))
        notifier?.showQuietTask(session.sessionId, "Running in ${targetApp.label}…", startedWallMs)

        val quietUi = object : bhupendra.morphy.core.operator.OperatorUi {
            override suspend fun status(text: String) {
                notifier?.showQuietTask(session.sessionId, text.take(80), startedWallMs)
            }
            override suspend fun confirm(question: String): Boolean = false
            override suspend fun choose(question: String, options: List<String>): String? = null
        }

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
                    ).run(task)
                }
                val receiver = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                        session.stop()
                        run.cancel()
                    }
                }
                stopReceiver = receiver
                runCatching {
                    ctx.registerReceiver(
                        receiver,
                        android.content.IntentFilter(bhupendra.morphy.agent.TaskNotifier.ACTION_QUIET_STOP),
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

        if (session.secureBlocked) {
            return rejectedOutcome(
                afterQuietFailure(ReasonCode.DENIED, "A protected (FLAG_SECURE) window was detected on the virtual display."),
                task, why,
            )
        }
        return ToolOutcome(when {
            result == null -> "Quiet virtual-display task was stopped. Your screen was not disturbed."
            result.success -> "Done quietly on the background display in ${result.steps} steps: ${result.summary}."
            else -> "Quiet virtual-display task did not finish after ${result.steps} steps: ${result.summary}."
        })
    }

    private fun resolveTargetApp(task: String): bhupendra.morphy.device.AppEntry? {
        val apps = catalog?.apps?.value.orEmpty()
        if (apps.isEmpty()) return null
        val lower = task.lowercase()
        return apps
            .sortedByDescending { it.label.length }
            .firstOrNull { app ->
                app.label.length >= 2 && lower.contains(app.label.lowercase())
            }
    }

    /** Physical accessibility backend. Only called after an explicit visible choice. */
    private suspend fun runVisible(task: String, why: String?, args: JsonObject): ToolOutcome {
        val service = OperatorService.instance ?: return ToolOutcome(
            "Operator mode isn't enabled. A card asking the user to turn it on is shown.",
            Surface(title = "Let me use your apps", icon = "🦾", tone = Tone.Primary, blocks = listOf(
                Block.Text("Turn on **Morphy operator** in Accessibility settings and I can do things inside your apps — " +
                    "step by step, shown on screen, asking before anything irreversible."),
                Block.Buttons(listOf(ButtonSpec("Open settings", Action.RequestPermission(ENABLE), ButtonStyle.Filled))),
            )),
        )
        val s = settings.state.value
        val provider = s.provider() ?: return ToolOutcome("No AI brain connected.")
        // If invoked from the floating assistant, get it out of the way so the app underneath can be operated.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { bhupendra.morphy.assist.AssistBridge.hidePanel?.invoke() }
        val overlay = service.overlay
        overlay.show(task.take(48))
        OperatorTrace.sink(service)("=== task (${s.autonomy}, ${s.model}): $task" + (why?.let { "\n    why operator: $it" } ?: ""))

        val result: OperatorResult? = coroutineScope {
            val run = async {
                OperatorLoop(
                    provider, service, overlay,
                    maxSteps = s.autonomy.operatorSteps,
                    ownerName = s.userName.ifBlank { "the user" },
                    autonomy = s.autonomy,
                    deepEffort = s.mainEffort?.takeIf { it != "low" },   // escalations think at least as hard as you chose
                    trace = OperatorTrace.sink(service),
                ).run(task)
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
