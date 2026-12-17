package bhupendra.morphy.assist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import bhupendra.morphy.MainActivity
import bhupendra.morphy.MorphyApp
import bhupendra.morphy.agent.Busy
import bhupendra.morphy.assistantvoice.decideAssistantDictation
import bhupendra.morphy.core.assistantvoice.CallbackFence
import bhupendra.morphy.core.assistantvoice.DictationDecision
import bhupendra.morphy.core.assistantvoice.TypedFallback
import bhupendra.morphy.core.assistantvoice.TypedSubmit
import bhupendra.morphy.core.assistantvoice.typedSubmit
import bhupendra.morphy.core.handsfree.HandsFreeStartPolicy
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.device.Network
import bhupendra.morphy.data.CanvasItem
import bhupendra.morphy.device.NotificationFeed
import bhupendra.morphy.device.PendingIntents
import bhupendra.morphy.device.Voice
import bhupendra.morphy.ui.MorphyTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Registers Morphy as a digital assistant. All the work happens in the session below. */
class MorphyVoiceService : VoiceInteractionService() {
    /** Called just before the panel shows, while the user's app is still in front: read it now. */
    override fun onPrepareToShowSession(args: Bundle, showFlags: Int) {
        AssistBridge.lastScreen = runCatching { bhupendra.morphy.operator.OperatorService.instance?.foregroundSnapshot() }.getOrNull()
    }
}

class MorphySessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AssistantSession(this)
}

/**
 * The floating assistant: a Compose panel over whatever app you're in. It's just another view onto the
 * always-running AgentRuntime — same conversation, same tools, same canvas as the home screen.
 */
class AssistantSession(context: Context) : VoiceInteractionSession(context),
    LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry
    override val viewModelStore = ViewModelStore()

    val graph = (context.applicationContext as MorphyApp).graph
    private val voice = Voice(context)
    private val dictation = CallbackFence()
    private var scope: CoroutineScope? = null

    // ---- Panel state --------------------------------------------------------------------------------
    var input by mutableStateOf("")
    var listening by mutableStateOf(false)
        private set
    var voiceLevel by mutableFloatStateOf(0f)
        private set
    var busy by mutableStateOf<Busy>(Busy.Idle)
        private set
    /** App the user summoned us over, and its visible text. */
    var screenApp by mutableStateOf<String?>(null)
        private set
    private var screenText by mutableStateOf<String?>(null)   // observable: may arrive just after the panel opens
    /** Canvas keys that existed when the panel opened — the panel shows only what's new. */
    var since by mutableStateOf<Set<String>>(emptySet())
        private set
    var shownAt by mutableStateOf(0L)
        private set

    override fun onCreate() {
        super.onCreate()
        savedState.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        window.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(0))
            WindowCompat.setDecorFitsSystemWindows(w, false)
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            w.decorView.setViewTreeLifecycleOwner(this)
            w.decorView.setViewTreeSavedStateRegistryOwner(this)
            w.decorView.setViewTreeViewModelStoreOwner(this)
        }
    }

    override fun onCreateContentView(): View = ComposeView(context).apply {
        setViewTreeLifecycleOwner(this@AssistantSession)
        setViewTreeSavedStateRegistryOwner(this@AssistantSession)
        setViewTreeViewModelStoreOwner(this@AssistantSession)
        setContent { MorphyTheme { AssistantPanel(this@AssistantSession) } }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        scope?.cancel()
        releaseDictation()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { s ->
            s.launch { graph.runtime.busy.collect { busy = it } }
        }
        AssistBridge.hidePanel = { hide() }
        graph.prewarm()   // you're about to ask something: have the TLS connection ready
        since = graph.canvas.items.map { it.key }.toSet()
        shownAt = System.currentTimeMillis()
        input = ""
        // Note: don't reset screen context here — Android may deliver onHandleAssist *before* onShow.
        // Some platforms withhold the AssistStructure; use the snapshot the operator's accessibility service took
        // just before this panel appeared (see MorphyVoiceService.onPrepareToShowSession).
        if (screenText == null) AssistBridge.lastScreen?.let { snap ->
            screenApp = snap.app
            screenText = "App: ${snap.app}\n" + snap.tree.lines().joinToString("\n") { it.substringAfter("] ").trim() }.take(4000)
        }
        AssistBridge.lastScreen = null
    }

    fun releaseDictation() = consumeDictation()

    /** Drops a recognizer result that arrives after hide, stop, or a newer attempt. */
    private fun consumeDictation() {
        synchronized(dictation) {
            dictation.seal()
            voice.stop()
            listening = false
            voiceLevel = 0f
        }
    }

    override fun onHide() {
        releaseDictation()
        AssistBridge.lastScreen = null
        screenApp = null; screenText = null   // the next summon brings its own screen
        AssistBridge.hidePanel = null
        scope?.cancel(); scope = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onHide()
    }

    override fun onDestroy() {
        consumeDictation()
        scope?.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        viewModelStore.clear()
        super.onDestroy()
    }

    override fun onBackPressed() = hide()

    /** Android hands us the structure of the screen we were summoned over (when "use text from screen" is on). */
    override fun onHandleAssist(state: AssistState) {
        val structure = state.assistStructure ?: return
        val pkg = structure.activityComponent?.packageName
        if (pkg == context.packageName) return
        screenApp = pkg?.let { p ->
            runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(p, 0)).toString() }.getOrDefault(p)
        }
        screenText = extract(structure).takeIf { it.isNotBlank() }?.let { "App: $screenApp\n$it" }
    }

    private fun extract(s: AssistStructure): String {
        val lines = LinkedHashSet<String>()
        var chars = 0
        fun visit(n: AssistStructure.ViewNode?) {
            if (n == null || chars > 4000 || n.visibility != View.VISIBLE) return
            val t = (n.text?.toString() ?: n.contentDescription?.toString())?.trim()?.replace('\n', ' ')
            if (!t.isNullOrBlank() && t.length > 1 && lines.add(t.take(300))) chars += t.length
            for (i in 0 until n.childCount) visit(n.getChildAt(i))
        }
        for (i in 0 until s.windowNodeCount) visit(s.getWindowNodeAt(i).rootViewNode)
        return lines.joinToString("\n")
    }

    // ---- Intents ---------------------------------------------------------------------------------------

    fun submit(raw: String = input, spoken: Boolean = false) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val speak = if (spoken && graph.settings.state.value.speakReplies) ({ said: String -> graph.speech.speak(said) }) else null
        val local = graph.local.match(text)
        if (local == null && graph.live.active) {
            consumeDictation()
            input = text
            graph.canvas.add(CanvasItem.Notice(TypedFallback.HANDS_FREE_OWNS_TURN, error = false))
            return
        }
        consumeDictation()
        input = ""

        if (graph.runtime.offerDemo(text, speak) { graph.conversations.beforeAsk() }) return

        if (local != null) {
            scope?.launch {
                val out = local.tool.run(local.args)
                if (local.tool.spec.name == "open_app") hide()
                else graph.canvas.add(out.surface?.let { CanvasItem.Card(it) } ?: CanvasItem.Notice(out.result, error = false))
            }
            return
        }
        val settings = graph.settings.state.value
        val provider = settings.provider()
        val online = runCatching { Network.online(context) }.getOrDefault(false)
        when (typedSubmit(
            textBlank = false,
            handledOnDevice = false,
            aiEnabled = settings.aiEnabled,
            hasProvider = provider != null,
            online = online,
        )) {
            TypedSubmit.Ignore, TypedSubmit.Local -> Unit
            TypedSubmit.Cloud -> {
                val screen = screenText
                val brain = provider ?: return
                scope?.launch { graph.conversations.beforeAsk(); graph.runtime.ask(text, brain, screen) }
                    ?: graph.runtime.ask(text, brain, screen)
            }
            TypedSubmit.OfflineFallback -> showTypedFallback(text, HandsFreeStartPolicy.MSG_OFFLINE)
            TypedSubmit.AiDisabled -> showTypedFallback(text, TypedFallback.AI_OFF, settings = true)
            TypedSubmit.ProviderMissing -> graph.canvas.add(CanvasItem.Notice(
                "Connect an AI in Morphy's settings first. A demo return deadline still works on this phone.",
                error = true, action = "Settings" to Action.OpenSettings,
            ))
        }
    }

    private fun showTypedFallback(text: String, message: String, settings: Boolean = false) {
        graph.canvas.add(CanvasItem.UserEcho(text))
        graph.canvas.add(CanvasItem.Notice(
            message,
            error = false,
            action = if (settings) "Settings" to Action.OpenSettings else null,
        ))
    }

    fun stop() = graph.runtime.cancel()

    fun toggleMic() {
        if (listening) {
            voice.finish()
            return
        }
        when (val decision = decideAssistantDictation(context, this, voice.available)) {
            DictationDecision.Start -> startListening()
            DictationDecision.BusyWithHandsFree -> Unit
            is DictationDecision.KeepTyping ->
                graph.canvas.add(CanvasItem.Notice(decision.guidance.message, error = false))
        }
    }

    private fun startListening() {
        val token = synchronized(dictation) { dictation.open() }
        listening = true
        voice.start(object : Voice.Listener {
            override fun onPartial(text: String) {
                synchronized(dictation) { if (dictation.accept(token)) input = text }
            }
            override fun onLevel(level: Float) {
                synchronized(dictation) { if (dictation.accept(token)) voiceLevel = level }
            }
            override fun onFinal(text: String) {
                val deliver = synchronized(dictation) {
                    if (!dictation.accept(token)) return@synchronized false
                    dictation.seal()
                    listening = false
                    voiceLevel = 0f
                    text.isNotBlank()
                }
                if (deliver) submit(text, spoken = true)
            }
            override fun onError(message: String) {
                val notice = synchronized(dictation) {
                    if (!dictation.accept(token)) return@synchronized null
                    dictation.seal()
                    listening = false
                    voiceLevel = 0f
                    if (input.isNotBlank()) "Voice input stopped. Review your draft before sending." else message
                }
                if (!notice.isNullOrBlank()) graph.canvas.add(CanvasItem.Notice(notice, error = false))
            }
        })
        // Hide or a newer attempt can seal this token while start() is opening the recognizer.
        val keep = synchronized(dictation) { dictation.accept(token) }
        if (!keep) {
            voice.stop()
            listening = false
            voiceLevel = 0f
        }
    }

    fun perform(action: Action) {
        when (action) {
            is Action.Say -> submit(action.text)
            is Action.Launch -> { graph.catalog.resolve(action.app)?.let(graph.catalog::launch); hide() }
            is Action.OpenUrl -> { start(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(action.url))); hide() }
            is Action.OpenNotification -> {
                val pi = NotificationFeed.items.value.firstOrNull { it.key == action.key }?.open
                if (pi == null || !PendingIntents.sendFromForeground(context, pi)) graph.catalog.resolve(action.app)?.let(graph.catalog::launch)
                hide()
            }
            is Action.RunTool -> if (action.name == bhupendra.morphy.core.scoutdrop.SCOUT_DROP_TOOL) {
                AssistBridge.deferShare(action)
                openMorphy()
            } else scope?.launch {
                val tool = graph.registry[action.name] ?: return@launch
                val args = runCatching { Json.parseToJsonElement(action.argsJson) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
                val out = bhupendra.morphy.operator.runTappedTool(tool, args, action)
                graph.canvas.add(out.surface?.let { CanvasItem.Card(it) } ?: CanvasItem.Notice(out.result, error = false))
            }
            is Action.DismissNotifications -> NotificationFeed.dismiss(action.keys)
            is Action.ShelveNotifications -> {
                val byKey = NotificationFeed.items.value.associateBy { it.key }
                graph.later.shelve(action.keys.mapNotNull { byKey[it] }); NotificationFeed.dismiss(action.keys)
            }
            // Permissions, settings and Morphy's own pages live in the home app.
            else -> openMorphy()
        }
    }

    fun openVoiceSettings() {
        start(Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_VOICE_SETTINGS))
        hide()
    }

    fun openMorphy() {
        start(Intent(context, MainActivity::class.java))
        hide()
    }

    private fun start(i: Intent) { runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }

    val hasScreen: Boolean get() = screenText != null
}
