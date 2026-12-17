package bhupendra.morphy.auto

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import bhupendra.morphy.agent.AgentRuntime
import bhupendra.morphy.agent.Origin
import bhupendra.morphy.core.agent.PriorityLane
import bhupendra.morphy.core.automation.IncomingMessage
import bhupendra.morphy.core.decide.decide
import bhupendra.morphy.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import bhupendra.morphy.core.intents.DirectBlockReason
import bhupendra.morphy.core.intents.DirectMessageResult
import bhupendra.morphy.core.intents.DirectReplyResolution
import bhupendra.morphy.core.intents.DirectSendDispatch
import bhupendra.morphy.core.intents.MessageStatuses
import bhupendra.morphy.core.llm.jsonObjectIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** One thing a person needs from you, distilled to a line, with replies you can send in a tap. */
data class ForYouItem(
    val threadKey: String,
    val who: String,
    val app: String,
    val pkg: String,
    val summary: String,
    val replies: List<String>,
    val at: Long,
    /** Optional control for a structured answer (time, choice, number…) — the agent drawing UI for your input. */
    val ask: bhupendra.morphy.core.surface.Block.Input? = null,
    /** Reply in the sender's language with "{value}" where your answer goes, e.g. "Main {value} tak aa jaunga". */
    val template: String? = null,
)

/** Sends text through a notification's inline-reply action (WhatsApp, Telegram, SMS…). */
object RemoteReply {
    fun isActionReady(action: Notification.Action): Boolean =
        action.remoteInputs?.any { it.allowFreeFormInput } == true

    fun dispatch(context: Context, action: Notification.Action, text: String): DirectSendDispatch {
        if (text.isBlank()) return DirectSendDispatch.Blocked("message text is required")
        val inputs = action.remoteInputs
        if (!isActionReady(action) || inputs == null) {
            return DirectSendDispatch.Blocked("that chat notification has no text reply input")
        }
        val intent = Intent()
        val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        return try {
            action.actionIntent.send(context, 0, intent)
            DirectSendDispatch.Submitted
        } catch (_: PendingIntent.CanceledException) {
            DirectSendDispatch.Blocked("the notification reply expired before sending")
        } catch (_: SecurityException) {
            DirectSendDispatch.Blocked("permission was denied for that notification reply")
        } catch (t: Throwable) {
            DirectSendDispatch.Uncertain("reply submission failed (${t.message ?: t::class.simpleName})")
        }
    }

    fun send(context: Context, action: Notification.Action, text: String): Boolean =
        dispatch(context, action, text) is DirectSendDispatch.Submitted
}

/**
 * "For you": what people need from you, curated from every chat — not a log of what Morphy did.
 * A cheap decision-model check runs on each incoming burst; only messages that need *you* get a one-line
 * summary (fast model). One live item per conversation; it clears itself when you reply.
 */
class ForYou(
    private val context: Context,
    private val runtime: AgentRuntime,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val file = File(context.filesDir, "for_you.json")
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<ForYouItem>> = _items

    private val openIntents = ConcurrentHashMap<String, PendingIntent>()
    private val pending = ConcurrentHashMap<String, Long>()
    /** What Morphy itself sent per thread recently — so its own auto-replies don't count as "you replied". */
    private val sentByMorphy = ConcurrentHashMap<String, Pair<String, Long>>()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val trace = bhupendra.morphy.operator.OperatorTrace.sink(context, "foryou-trace.log", "MorphyForYou")

    internal val directRouter: DirectReplyRouter<Notification.Action> = DirectReplyRouter(
        dispatch = { _, action, body -> RemoteReply.dispatch(context, action, body) },
        onSubmitted = { target, body ->
            noteMorphySent(target.threadKey, body)
            remove(target.threadKey) // you answered: nothing left "for you" there
        },
        isActionReady = RemoteReply::isActionReady,
    )

    fun remember(
        threadKey: String,
        conversation: String,
        app: String,
        reply: Notification.Action?,
        open: PendingIntent?,
        profile: String? = null,
    ) {
        directRouter.remember(threadKey, conversation, app, reply, profile)
        open?.let { openIntents[threadKey] = it }
    }

    /** Chats that can be answered instantly from their notification, most recent first. */
    fun replyable(): List<Pair<String, String>> = directRouter.replyable()

    /**
     * Reply through an exact matching notification with explicit channel resolution and honest status.
     */
    fun replyToDetailed(
        to: String?,
        text: String?,
        channel: String? = null,
        threadKey: String? = null,
        account: String? = null,
        profile: String? = null,
    ): DirectMessageResult = directRouter.replyTo(to, text, channel, threadKey, account, profile)

    /**
     * Reply instantly through the conversation's notification — no app opened. [to] is matched strictly against chat names.
     * Returns null when submitted, or a reason it couldn't.
     */
    fun replyTo(to: String, text: String): String? {
        val outcome = replyToDetailed(to, text)
        return if (outcome.messageStatus == MessageStatuses.SUBMITTED) null else outcome.text
    }

    fun noteMorphySent(threadKey: String, text: String) { sentByMorphy[threadKey] = text to System.currentTimeMillis() }

    /** The newest message in a thread is yours (and not something Morphy just sent): you've handled it. */
    /** You have this chat open: whatever was waiting on you from it, you're seeing now. */
    fun seen(threadKey: String) {
        if (_items.value.any { it.threadKey == threadKey }) { trace("cleared (chat open): $threadKey"); remove(threadKey) }
    }

    fun ownerReplied(threadKey: String, text: String?) {
        val morphy = sentByMorphy[threadKey]
        if (morphy != null && morphy.first == text && System.currentTimeMillis() - morphy.second < 5 * 60_000) return
        if (_items.value.any { it.threadKey == threadKey }) { trace("cleared (you replied): $threadKey"); remove(threadKey) }
    }

    /**
     * The chat's notification is gone. Opening it, swiping it away, clearing all, or the app withdrawing it (you read
     * the chat in the app, or on another device) all mean you've seen it — so it no longer needs you here. The app
     * withdrawing it right after *Morphy* replied doesn't count; snoozes and timeouts don't either.
     */
    fun notificationGone(threadKey: String, reason: Int) {
        directRouter.forget(threadKey)
        openIntents.remove(threadKey)
        if (_items.value.none { it.threadKey == threadKey }) return
        val byYou = when (reason) {
            android.service.notification.NotificationListenerService.REASON_CLICK,
            android.service.notification.NotificationListenerService.REASON_CANCEL,
            android.service.notification.NotificationListenerService.REASON_CANCEL_ALL,
            android.service.notification.NotificationListenerService.REASON_GROUP_SUMMARY_CANCELED -> true
            android.service.notification.NotificationListenerService.REASON_APP_CANCEL,
            android.service.notification.NotificationListenerService.REASON_APP_CANCEL_ALL -> {
                val morphy = sentByMorphy[threadKey]
                morphy == null || System.currentTimeMillis() - morphy.second > 20_000
            }
            else -> false
        }
        if (byYou) { trace("cleared (handled outside Morphy, reason $reason): $threadKey"); remove(threadKey) }
    }

    fun keepOnly(liveThreads: Set<String>) {
        directRouter.retain(liveThreads)
        val now = System.currentTimeMillis()
        val keep = _items.value.filter { it.threadKey in liveThreads || now - it.at < 60_000 }
        if (keep.size != _items.value.size) { trace("cleared ${_items.value.size - keep.size} handled while away"); save(keep) }
    }

    /** Things nobody acted on for a day stop being "for you" — they're stale, not urgent. */
    fun dropStale(maxAgeMs: Long = 24 * 60 * 60_000L) {
        val now = System.currentTimeMillis()
        val keep = _items.value.filter { now - it.at < maxAgeMs }
        if (keep.size != _items.value.size) { trace("cleared ${_items.value.size - keep.size} stale"); save(keep) }
    }

    /** Receives each chat's urgency (0..1) from the For You decision; wired to the notification ranker. */
    var onUrgency: ((thread: String, fraction: Double) -> Unit)? = null

    fun onMessage(msg: IncomingMessage, reply: Notification.Action?, open: PendingIntent?, profile: String? = null) {
        remember(msg.threadKey, msg.conversation, msg.appLabel, reply, open, profile)
        val stamp = System.currentTimeMillis()
        pending[msg.threadKey] = stamp
        scope.launch(Dispatchers.IO) {
            delay(BURST_MS)                                   // read the whole burst, once
            if (pending[msg.threadKey] != stamp) return@launch
            // Opened the chat during the burst? Then it's being handled live — skip the model calls.
            if (bhupendra.morphy.device.ActiveFocus.isOpen(context, msg.pkg, msg.conversation)) { seen(msg.threadKey); return@launch }
            runCatching { consider(msg) }.onFailure { trace("failed: ${it.message}") }
        }
    }

    private suspend fun consider(msg: IncomingMessage) {
        val who = msg.sender.ifBlank { msg.conversation }
        val thread = (msg.history.takeLast(6) + (who to msg.text)).joinToString("\n") { "${it.first}: ${it.second}" }
        val needs = runtime.decide(PriorityLane.Priority.Proactive, Origin.Proactive, preferLocal = true) { d ->
            val r = d.decide(buildJsonObject { put("app", msg.appLabel); put("from", who); put("recent_messages", thread) }) {
                yesNo("for_owner",
                    "Does the latest message need the phone owner's personal attention: a question only they can answer, a request " +
                        "or favour from them, a decision, or short information they should be told?",
                    yes = "asks the owner something, wants something from them, needs their decision, or tells them something they should know",
                    no = "greetings, reactions, small talk, 'ok'/'thanks', forwards and memes, automated or promotional messages")
                yesNo("automated", "Is this sent by a business, a bot or a system rather than a person?")
                // Same call also ranks the chat for home (saves the ranker a second request per message).
                rate("urgency", "Consider the latest message. How soon should the phone's owner look at it?",
                    bhupendra.morphy.device.NotificationRanker.LEVELS)
            }
            // A chat only ranks as "needs you" if it actually does: small talk and bots are capped below the bar,
            // whatever the urgency question said (on Kev a "good morning" can rate ~0.55).
            val forOwner = r.yes("for_owner"); val automated = r.yes("automated")
            r.rate("urgency")?.let { u ->
                val needs = forOwner >= FOR_OWNER && automated < 0.6
                onUrgency?.invoke(msg.threadKey, if (needs) maxOf(u.fraction, 0.5) else minOf(u.fraction, 0.35))
            }
            forOwner to automated
        } ?: return
        // Message text goes in by concatenation, never into the format string ("40% off" would be read as a pattern).
        trace("${msg.conversation}: \"${msg.text.take(50)}\" " + "for_owner=%.2f automated=%.2f".format(needs.first, needs.second))
        if (needs.first < FOR_OWNER || needs.second >= 0.6) return

        val owner = settings.state.value.userName.ifBlank { "the owner" }
        val t0 = android.os.SystemClock.uptimeMillis()
        val done = runtime.quick(
            "You curate a phone owner's inbox. From the chat below, write what $who needs from $owner as ONE line of " +
                "at most 12 words, third person, specific (e.g. \"Rishi asks if you're up for cycling tomorrow\", " +
                "\"Maa wants you to buy milk on the way home\"). Then 2-3 very short replies $owner could send, in the " +
                "sender's language AND script (Hinglish written in English letters stays in English letters — never switch to " +
                "Devanagari unless they wrote in it). If answering needs a specific value (a time, a date, a number, or picking between " +
                "options they gave), ALSO add \"ask\": {\"kind\": \"time|date|stepper|choice|text\", \"label\": \"...\", " +
                "\"options\": [...] (choice only), \"default\": \"...\"} and \"template\": a reply in their language with " +
                "{value} where the answer goes ({value} is filled like \"7:30 PM\", \"Sat, 22 Nov\", \"3\" or the chosen option — " +
                "don't add words like baje/o'clock around it). Reply with ONLY JSON: {\"summary\": \"...\", \"replies\": [\"...\"], " +
                "\"ask\": {...} (optional), \"template\": \"...\" (optional)}",
            "${msg.appLabel} chat with $who:\n$thread", maxTokens = 600, timeoutMs = 30_000,
        ) ?: return
        val o = jsonObjectIn(done) ?: return
        val summary = (o["summary"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return
        val replies = (o["replies"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() } }
            .orEmpty().take(3)
        val ask = (o["ask"] as? JsonObject)?.let { a ->
            bhupendra.morphy.core.surface.SurfaceParser.parse(buildJsonObject {
                put("blocks", JsonArray(listOf(JsonObject(a + ("type" to JsonPrimitive("input")) + ("id" to JsonPrimitive("value"))))))
            })?.blocks?.firstOrNull() as? bhupendra.morphy.core.surface.Block.Input
        }
        val template = (o["template"] as? JsonPrimitive)?.contentOrNull?.takeIf { "{value}" in it }
        upsert(ForYouItem(msg.threadKey, who, msg.appLabel, msg.pkg, summary, replies, System.currentTimeMillis(),
            ask = if (template != null) ask else null, template = if (ask != null) template else null))
        trace("  ↳ for you (${android.os.SystemClock.uptimeMillis() - t0} ms): $summary")
    }

    /** Send a quick reply straight into the chat; false if the conversation's notification is gone. */
    fun quickReply(item: ForYouItem, text: String): Boolean {
        val action = directRouter.actionFor(item.threadKey) ?: return false
        val ok = RemoteReply.send(context, action, text)
        if (ok) {
            noteMorphySent(item.threadKey, text)
            remove(item.threadKey)   // you replied (through Morphy): done
        }
        return ok
    }

    fun openIntent(item: ForYouItem): PendingIntent? = openIntents[item.threadKey]

    fun done(item: ForYouItem) = remove(item.threadKey)

    @Synchronized private fun upsert(item: ForYouItem) =
        save((listOf(item) + _items.value.filterNot { it.threadKey == item.threadKey }).take(MAX))

    @Synchronized private fun remove(threadKey: String) = save(_items.value.filterNot { it.threadKey == threadKey })

    private fun save(list: List<ForYouItem>) {
        _items.value = list
        runCatching {
            file.writeText(buildJsonArray {
                list.forEach { i ->
                    add(buildJsonObject {
                        put("t", i.threadKey); put("w", i.who); put("a", i.app); put("p", i.pkg); put("s", i.summary); put("at", i.at)
                        put("r", JsonArray(i.replies.map(::JsonPrimitive)))
                        i.template?.let { put("tp", it) }
                        i.ask?.let { a ->
                            put("ask", bhupendra.morphy.core.surface.SurfaceCodec.encode(
                                bhupendra.morphy.core.surface.Surface(id = "a", blocks = listOf(a))))
                        }
                    })
                }
            }.toString())
        }
    }

    private fun load(): List<ForYouItem> = runCatching {
        (Json.parseToJsonElement(file.readText()) as JsonArray).mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
            ForYouItem(s("t"), s("w"), s("a"), s("p"), s("s"),
                (o["r"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                (o["at"] as? JsonPrimitive)?.longOrNull ?: 0,
                ask = (o["ask"] as? JsonObject)?.let { bhupendra.morphy.core.surface.SurfaceCodec.decode(it)?.blocks?.firstOrNull() }
                    as? bhupendra.morphy.core.surface.Block.Input,
                template = s("tp").ifBlank { null })
        }
    }.getOrDefault(emptyList())

    companion object {
        const val BURST_MS = 5_000L
        /** Calibrated on Jev: needs-you messages 0.94–0.98; greetings/emoji/thanks/forwards 0.04–0.06. */
        const val FOR_OWNER = 0.6
        const val MAX = 12
    }
}

/** The agent's instant reply path: straight through the chat notification, no app opened. */
class ReplyInChatTool internal constructor(
    private val routerRef: () -> DirectReplyRouter<*>,
    private val dispatcher: CoroutineDispatcher,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) : bhupendra.morphy.core.agent.PreflightableTool {
    constructor(forYouRef: () -> ForYou) : this(
        routerRef = { forYouRef().directRouter },
        dispatcher = Dispatchers.Main,
        marker = Unit,
    )

    override val spec = bhupendra.morphy.core.agent.ToolSpec(
        name = "reply_in_chat",
        label = "Replying",
        risk = bhupendra.morphy.core.agent.Risk.Act,
        description = "Send a reply into a chat INSTANTLY through its notification (WhatsApp, Telegram, SMS…) without opening " +
            "the app. Require an exact matching recipient and channel; pass channel whenever the user named an app or " +
            "multiple apps match. Never guess or substitute SMS/another app. Preserve every requested point in one message. " +
            "Submission does not confirm delivery; never retry an uncertain or submitted send.",
        parameters = bhupendra.morphy.core.agent.schema(listOf("to", "text")) {
            string("to", "Exact chat or person name without the app suffix, e.g. 'Maa' or 'Walk+Cycle'")
            string("text", "Complete message to send, preserving every requested point")
            string("channel", "Optional app/channel name or package (e.g. 'WhatsApp', 'Telegram', 'SMS')")
            string("app", "Optional alias for channel")
            string("account", "Optional account or profile (e.g. 'work', 'personal')")
            string("thread_key", "Optional exact thread key when disambiguating multiple accounts/chats")
        },
    )

    override suspend fun preflight(args: JsonObject): bhupendra.morphy.core.agent.RoutePreflightResult {
        val to = (args["to"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val text = (args["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val channel = ((args["channel"] as? JsonPrimitive)?.contentOrNull
            ?: (args["app"] as? JsonPrimitive)?.contentOrNull)?.takeIf { it.isNotBlank() }
        val threadKey = (args["thread_key"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val account = (args["account"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val profile = (args["profile"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val res = kotlinx.coroutines.withContext(dispatcher) {
            routerRef().preflight(to = to, text = text, channel = channel, threadKey = threadKey, account = account, profile = profile)
        }
        return when (res) {
            is DirectReplyResolution.Resolved -> bhupendra.morphy.core.agent.RoutePreflightResult(
                available = true,
                resolvedRecipient = res.target.conversation,
                resolvedChannel = res.target.app,
                resolvedAccount = account,
                resolvedProfile = res.target.profile,
                resolvedThreadKey = res.target.threadKey,
            )
            is DirectReplyResolution.Blocked -> {
                val ambiguous = res.code in setOf(
                    DirectBlockReason.AmbiguousRecipient,
                    DirectBlockReason.AmbiguousChannel,
                    DirectBlockReason.AmbiguousThread,
                )
                val missingInput = res.code == DirectBlockReason.MissingInput
                bhupendra.morphy.core.agent.RoutePreflightResult(
                    available = false,
                    reason = res.reason,
                    clarificationNeeded = ambiguous,
                    unavailableForTurn = !ambiguous && !missingInput,
                )
            }
        }
    }

    override suspend fun run(args: JsonObject): bhupendra.morphy.core.agent.ToolOutcome {
        val to = (args["to"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val text = (args["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val channel = ((args["channel"] as? JsonPrimitive)?.contentOrNull
            ?: (args["app"] as? JsonPrimitive)?.contentOrNull)?.takeIf { it.isNotBlank() }
        val threadKey = (args["thread_key"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val account = (args["account"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val profile = (args["profile"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (to == null && threadKey == null) {
            return bhupendra.morphy.core.agent.ToolOutcome("Error: to required", messageStatus = MessageStatuses.BLOCKED)
        }
        if (text == null) {
            return bhupendra.morphy.core.agent.ToolOutcome("Error: text required", messageStatus = MessageStatuses.BLOCKED)
        }
        val outcome = kotlinx.coroutines.withContext(dispatcher) {
            routerRef().replyTo(to = to, text = text, channel = channel, threadKey = threadKey, account = account, profile = profile)
        }
        return bhupendra.morphy.core.agent.ToolOutcome(outcome.text, messageStatus = outcome.messageStatus)
    }
}
