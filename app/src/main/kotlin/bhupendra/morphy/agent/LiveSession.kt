package bhupendra.morphy.agent

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.IBinder
import bhupendra.morphy.AppGraph
import bhupendra.morphy.MorphyApp
import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.handsfree.CaptureSource
import bhupendra.morphy.core.handsfree.DenyCode
import bhupendra.morphy.core.handsfree.HandsFreeActionPolicy
import bhupendra.morphy.core.handsfree.HandsFreeAudioPolicy
import bhupendra.morphy.core.handsfree.HandsFreeGuardPolicy
import bhupendra.morphy.core.handsfree.HandsFreeLimits
import bhupendra.morphy.core.handsfree.HandsFreeReaction
import bhupendra.morphy.core.handsfree.HandsFreeSessionGate
import bhupendra.morphy.core.handsfree.HandsFreeStartDecision
import bhupendra.morphy.core.handsfree.HandsFreeStartFacts
import bhupendra.morphy.core.handsfree.HandsFreeStartPolicy
import bhupendra.morphy.core.handsfree.HandsFreeStopOrder
import bhupendra.morphy.core.handsfree.HandsFreeTrigger
import bhupendra.morphy.core.handsfree.ListenerClaim
import bhupendra.morphy.core.handsfree.ListenerSlot
import bhupendra.morphy.core.handsfree.MicClaim
import bhupendra.morphy.core.handsfree.MicPermit
import bhupendra.morphy.core.handsfree.micPermit
import bhupendra.morphy.core.handsfree.sessionInterrupt
import bhupendra.morphy.core.handsfree.PlaybackAct
import bhupendra.morphy.core.handsfree.Reconnect
import bhupendra.morphy.core.handsfree.StopStep
import bhupendra.morphy.core.llm.GeminiLive
import bhupendra.morphy.core.llm.LiveCall
import bhupendra.morphy.core.llm.LiveEvent
import bhupendra.morphy.data.CanvasItem
import bhupendra.morphy.data.LiveUsage
import bhupendra.morphy.handsfree.EngageResult
import bhupendra.morphy.handsfree.HandsFreeAudioHost
import bhupendra.morphy.handsfree.HandsFreeNotifications
import bhupendra.morphy.handsfree.HandsFreeProbe
import bhupendra.morphy.device.Network
import bhupendra.morphy.handsfree.HandsFreeStopSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Hands-free Morphy on Gemini Live: you talk, it talks back, and it acts while it talks.
 *
 * A second driver of the same agent — same tool registry, same approval rule after untrusted content, same
 * conversation on screen (your words and its words appear as they're said, tool cards as usual), and every exchange
 * is added to the text agent's history so typing afterwards continues the same thread. The operator runs as a
 * background (non-blocking) tool: Morphy keeps talking with you while it works in other apps, then tells you how it went.
 *
 * It starts only when you ask, with the phone unlocked, online, and no call in progress. There is no wake word.
 * Stop, a minute of silence, the lock screen, a phone call, or another app taking audio ends it. The microphone
 * stays closed until this generation's foreground service is promoted; a denial or a timeout never opens it.
 * A reconnect reuses the one recorder, and anything that arrives after stop is ignored.
 *
 * Audio stays on the assistant stream. The session does not change the global mode or the communication device,
 * so Dolby and the current Bluetooth route (A2DP or otherwise) are left as they were. Replies are 24 kHz;
 * the mic is 16 kHz with the platform echo canceller, in 100 ms chunks. Talking over Morphy flushes playback.
 * Sessions resume with the latest resumption handle until you stop.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)   // Channel.isEmpty for the playback queue
class LiveSession(private val graph: AppGraph) {
    enum class State { Off, Connecting, Listening, Thinking, Speaking }

    private val _state = MutableStateFlow(State.Off)
    val state: StateFlow<State> = _state
    private val _level = MutableStateFlow(0f)
    /** Mic level while listening, voice level while speaking (drives the orb). */
    val level: StateFlow<Float> = _level
    private val _caption = MutableStateFlow("")
    /** What's happening, one line ("Setting an alarm…", or the last thing said). */
    val caption: StateFlow<String> = _caption
    private val _sessionUsd = MutableStateFlow(0.0)
    /** Estimated cost of this session so far (USD), for the caption. */
    val sessionUsd: StateFlow<Double> = _sessionUsd
    private var startedAt = 0L

    private val lifecycle = ReentrantLock()
    /** True only while [start] is inside engage, so that stop is reported by the returned string. */
    private val reportGuardToCaller = AtomicBoolean(false)
    private val gate = HandsFreeSessionGate()
    private val probe = HandsFreeProbe(graph.app)
    private val audio = graph.app.getSystemService(AudioManager::class.java)
    private val audioHost = HandsFreeAudioHost(graph.app, audio, gate, ::releaseOwnedTrack, ::stopRecorder)

    private var scope: CoroutineScope? = null
    @Volatile private var generation = 0
    private var foregroundReady: CompletableDeferred<Unit>? = null
    private var keyguardListener: KeyguardManager.KeyguardLockedStateListener? = null

    internal fun isCurrent(gen: Int) = gate.isOpen(gen)

    /** Arms the microphone for [gen]. A late or stale promotion does not complete the waiter. */
    internal fun foregroundStarted(gen: Int) {
        lifecycle.lock()
        try {
            if (!gate.markForeground(gen)) return
            val ready = foregroundReady ?: return
            if (!ready.isCompleted) ready.complete(Unit)
        } finally {
            lifecycle.unlock()
        }
    }

    /** The service could not enter the microphone foreground. The recorder is still closed. */
    internal fun foregroundDenied(gen: Int) {
        lifecycle.lock()
        try {
            if (gate.isOpen(gen)) stop(HandsFreeStartPolicy.MSG_FOREGROUND)
        } finally {
            lifecycle.unlock()
        }
    }
    @Volatile private var live: GeminiLive? = null
    private var handle: String? = null
    private var lastActivity = 0L
    private val running = mutableSetOf<String>()      // tool call ids in flight
    @Volatile private var stoppedOperatorGeneration: Int? = null
    @Volatile private var tainted = false              // untrusted content read this session → Act tools ask first
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // Canvas: one "heard" bubble and one "said" bubble per turn, updated as the transcription grows.
    private var heardKey: String? = null; private var saidKey: String? = null
    private val heard = StringBuilder(); private val said = StringBuilder()

    private var playback = Channel<ByteArray>(Channel.UNLIMITED)
    @Volatile private var track: AudioTrack? = null
    @Volatile private var recorder: AudioRecord? = null
    private val trackLock = Any()
    private val recorderLock = Any()
    @Volatile private var playbackHeld = false
    @Volatile private var captureMuted = false
    @Volatile private var shotToken = 0

    val active: Boolean get() = _state.value != State.Off

    /**
     * Starts hands-free. Returns a reason it can't, or null. This is the user gesture (hold the orb);
     * do not call it from boot, the lock screen, or [LiveService]. The service only keeps a session
     * that is already running.
     */
    fun start(): String? {
        lifecycle.lock()
        try {
            if (active) return null
            val s = graph.settings.state.value
            val cap = s.liveCapUsd
            val facts = HandsFreeStartFacts(
                trigger = HandsFreeTrigger.UserGesture,
                keyguardLocked = probe.keyguardLocked(),
                call = probe.call(),
                mode = probe.mode(),
                aiEnabled = s.aiEnabled,
                hasApiKey = s.googleApiKey.isNotBlank(),
                micGranted = graph.app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                overBudget = HandsFreeStartPolicy.overBudget(cap, graph.liveUsage.month.value.usd),
                budgetCapUsd = cap,
                online = runCatching { Network.online(graph.app) }.getOrDefault(false),
            )
            when (val decision = HandsFreeStartPolicy.decide(facts)) {
                is HandsFreeStartDecision.Deny -> return decision.message
                HandsFreeStartDecision.Allow -> Unit
            }
            val gen = gate.tryStart() ?: return null
            generation = gen
            try {
                return startGeneration(gen, s.googleApiKey, s.ttsVoice)
            } catch (t: Throwable) {
                if (gate.isOpen(gen)) stop()
                throw t
            }
        } finally {
            lifecycle.unlock()
        }
    }

    /** [start] holds [lifecycle]. Focus loss or a throw stops this generation before it escapes. */
    private fun startGeneration(gen: Int, key: String, voice: String): String? {
        ending = false
        captureMuted = false
        playbackHeld = false
        startedAt = 0L
        lastActivity = System.currentTimeMillis()
        _sessionUsd.value = 0.0
        _level.value = 0f
        _caption.value = "Connecting…"
        _state.value = State.Connecting
        playback = Channel(Channel.UNLIMITED)
        scope?.cancel()
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = sc
        sc.launch { interruptWatch(gen) }
        graph.speech.stop()
        graph.runtime.cancel()
        watchKeyguard(gen)?.let { return it }
        reportGuardToCaller.set(true)
        val engaged = try {
            audioHost.engage(gen, ::onGuard)
        } finally {
            reportGuardToCaller.set(false)
        }
        when (engaged) {
            EngageResult.FocusDenied -> {
                stop()
                return HandsFreeStartPolicy.MSG_AUDIO
            }
            EngageResult.StoppedByGuard -> {
                if (gate.isOpen(gen)) stop()
                val mode = probe.mode()
                return if (HandsFreeGuardPolicy.onMode(mode) == HandsFreeReaction.Stop) interruptionMessage()
                    else HandsFreeStartPolicy.MSG_CALL
            }
            EngageResult.Granted -> Unit
        }
        if (!gate.isOpen(gen)) return HandsFreeStartPolicy.MSG_CALL
        val ready = CompletableDeferred<Unit>()
        foregroundReady = ready
        val service = Intent(graph.app, LiveService::class.java).putExtra(LiveService.GENERATION, gen)
        if (runCatching { graph.app.startForegroundService(service) }.getOrNull() == null) {
            stop()
            return HandsFreeStartPolicy.MSG_FOREGROUND
        }
        // The platform can accept the start and still refuse microphone foreground later.
        // The recorder is launched only after [foregroundStarted] marks this generation.
        sc.launch {
            val promoted = kotlinx.coroutines.withTimeoutOrNull(5000L) { ready.await() }
            lifecycle.lock()
            try {
                if (!gate.isOpen(gen)) return@launch
                if (promoted == null || !gate.isForegroundMarked(gen)) {
                    stop(HandsFreeStartPolicy.MSG_FOREGROUND)
                    return@launch
                }
                when (val permit = micPermit(true, probe.keyguardLocked(), probe.call(), probe.mode())) {
                    MicPermit.Open -> Unit
                    MicPermit.AwaitForeground -> {
                        stop(HandsFreeStartPolicy.MSG_FOREGROUND)
                        return@launch
                    }
                    is MicPermit.Stop -> {
                        stop(HandsFreeStartPolicy.message(permit.code))
                        return@launch
                    }
                }
                startedAt = System.currentTimeMillis()
                lastActivity = startedAt
                sc.launch { connectLoop(gen, key, voice) }
                sc.launch(Dispatchers.IO) { mic(gen) }
                sc.launch(Dispatchers.IO) { speaker(gen) }
                sc.launch { idleWatch(gen) }
            } finally {
                lifecycle.unlock()
            }
        }
        return null
    }

    fun stop(announce: String? = null) {
        val closed: GeminiLive?
        val stopped: Boolean
        lifecycle.lock()
        try {
            val outcome = stopBody(generation)
            closed = outcome.first
            stopped = outcome.second
        } finally {
            lifecycle.unlock()
        }
        if (!stopped) return
        if (announce != null) postNotice(announce)
        closed?.close()
        runCatching { graph.app.stopService(Intent(graph.app, LiveService::class.java)) }
    }

    /**
     * [HandsFreeStopOrder]: invalidate, drop the notification, flush playback, cancel work, release
     * our audio without touching the global route, then hand the socket back to [stop] to close.
     */
    private fun stopBody(gen: Int): Pair<GeminiLive?, Boolean> {
        if (!gate.beginStop(gen)) return null to false
        unwatchKeyguard()
        val pendingForeground = foregroundReady
        foregroundReady = null
        if (pendingForeground?.isCompleted == false) pendingForeground.cancel()
        _state.value = State.Off
        _caption.value = ""
        _level.value = 0f
        captureMuted = true
        playbackHeld = true
        ending = false
        var socket: GeminiLive? = null
        for (step in HandsFreeStopOrder.steps) {
            // One step throwing must not skip mic release or leave the notification up.
            runCatching {
                when (step) {
                    StopStep.InvalidateCallbacks -> {
                        if (startedAt > 0L) {
                            val seconds = (System.currentTimeMillis() - startedAt) / 1000
                            startedAt = 0L
                            graph.liveUsage.add(seconds = seconds)
                        }
                        running.clear()
                        finishTurn()
                        pending.values.forEach { runCatching { it.deferred.complete(false) } }
                        pending.clear()
                    }
                    StopStep.DismissNotification -> HandsFreeStopSignal.dismissNow()
                    StopStep.InterruptPlayback -> audioHost.flush(track, resume = false)
                    StopStep.CancelWork -> {
                        closePlayback()
                        scope?.cancel()
                        scope = null
                    }
                    StopStep.ReleaseAudio -> audioHost.release(gen)
                    StopStep.CloseSocket -> {
                        socket = live
                        live = null
                        handle = null
                        clearScreenshot(gen)
                    }
                }
            }.onFailure { android.util.Log.w("MorphyLive", "stop $step failed: ${it.message}") }
        }
        return socket to true
    }

    private fun postNotice(text: String) {
        graph.scope.launch(Dispatchers.Main) { notice(text) }
    }

    /** Registers the lock listener. Returns a reason when the phone is already locked; the caller shows it. */
    private fun watchKeyguard(gen: Int): String? {
        if (!gate.isOpen(gen)) return HandsFreeStartPolicy.MSG_KEYGUARD
        val kg = graph.app.getSystemService(KeyguardManager::class.java)
        if (kg == null || kg.isKeyguardLocked || kg.isDeviceLocked) {
            stop()
            return HandsFreeStartPolicy.MSG_KEYGUARD
        }
        val listener = KeyguardManager.KeyguardLockedStateListener { locked ->
            if (locked) stop(HandsFreeStartPolicy.MSG_KEYGUARD)
        }
        keyguardListener = listener
        val armed = runCatching {
            kg.addKeyguardLockedStateListener(graph.app.mainExecutor, listener)
            true
        }.getOrDefault(false)
        if (!armed) keyguardListener = null
        return null
    }

    private fun unwatchKeyguard() {
        val listener = keyguardListener ?: return
        keyguardListener = null
        val kg = graph.app.getSystemService(KeyguardManager::class.java) ?: return
        runCatching { kg.removeKeyguardLockedStateListener(listener) }
    }

    private fun interruptionMessage(): String {
        val code = sessionInterrupt(probe.keyguardLocked(), probe.call(), probe.mode())
        return HandsFreeStartPolicy.message(code ?: DenyCode.AudioBusy)
    }

    private fun onGuard(reaction: HandsFreeReaction) {
        val gen = generation
        if (!gate.acceptCallback(gen)) return
        if (reaction == HandsFreeReaction.Stop) {
            // During start(), the caller shows the returned string. A later lock, call, or route change announces here.
            stop(if (reportGuardToCaller.get()) null else interruptionMessage())
            return
        }
        when (HandsFreeGuardPolicy.playbackFor(reaction)) {
            PlaybackAct.None -> Unit
            PlaybackAct.LowerVolume -> audioHost.duck(track, ducked = true)
            PlaybackAct.FullVolume -> resumeAfterInterruption()
            PlaybackAct.Flush -> holdPlayback()
        }
    }

    /** Focus lost for a moment: drop what was queued and stop sending audio until it comes back. */
    private fun holdPlayback() {
        if (!gate.acceptCallback(generation)) return
        playbackHeld = true
        captureMuted = HandsFreeGuardPolicy.captureFor(HandsFreeReaction.InterruptPlayback) == bhupendra.morphy.core.handsfree.CaptureAct.Muted
        _level.value = 0f
        clearPlayback()
        audioHost.flush(track, resume = false)
        if (_state.value == State.Speaking) _state.value = if (running.isEmpty()) State.Listening else State.Thinking
    }

    private fun resumeAfterInterruption() {
        if (!gate.acceptCallback(generation)) return
        playbackHeld = false
        captureMuted = false
        audioHost.duck(track, ducked = false)
        audioHost.flush(track, resume = true)
    }

    /** The user talked over Morphy. Flush, then keep the track ready for the next reply. */
    private fun bargeIn() {
        if (!gate.acceptCallback(generation)) return
        clearPlayback()
        _level.value = 0f
        audioHost.flush(track, resume = !playbackHeld)
    }

    private inline fun <T> locked(block: () -> T): T {
        lifecycle.lock()
        try {
            return block()
        } finally {
            lifecycle.unlock()
        }
    }

    // ---- Connection ---------------------------------------------------------------------------------------

    private suspend fun connectLoop(gen: Int, key: String, voice: String) {
        var failures = 0
        val g = GeminiLive(key)
        try {
            locked {
                if (!gate.isOpen(gen)) return
                live = g
                if (gate.acquireListener(gen, ListenerSlot.Screenshot) == ListenerClaim.Opened) {
                    shotToken = gen
                    graph.lookAtScreen.onScreenshot = { jpeg ->
                        if (gate.acceptCallback(gen)) g.sendImage(jpeg)
                    }
                }
            }
            val exposed = HandsFreeActionPolicy.exposedNames()
            val tools = graph.registry.specs.filter { it.name in exposed }.map { spec ->
                VOICE_DESCRIPTIONS[spec.name]?.let { spec.copy(description = it) } ?: spec
            } + liveTools.values.map { it.spec } + CONFIRM_SPEC + END_SPEC
            while (gate.isOpen(gen)) {
                if (failures > 0 && gate.onReconnect(gen) != Reconnect.KeepExistingMic) break
                val resume = locked { if (gate.isOpen(gen)) handle else return }
                var closedError: String? = null
                g.connect(system(), tools, emptySet(), voice, resume).collect { ev ->
                    if (!gate.acceptCallback(gen)) return@collect
                    when (ev) {
                        is LiveEvent.Ready -> {
                            android.util.Log.i("MorphyLive", "session ready")
                            failures = 0
                            if (_state.value == State.Connecting) {
                                _state.value = State.Listening
                                _caption.value = "I'm listening"
                            }
                        }
                        is LiveEvent.Audio -> {
                            if (playbackHeld) return@collect
                            heardAt?.let { replyLatency = System.currentTimeMillis() - it; heardAt = null }
                            _state.value = State.Speaking
                            playback.trySend(ev.pcm)
                            lastActivity = System.currentTimeMillis()
                        }
                        is LiveEvent.Heard -> onHeard(gen, ev.text)
                        is LiveEvent.Said -> onSaid(gen, ev.text)
                        is LiveEvent.ToolCalls -> ev.calls.forEach { call -> scope?.launch { if (gate.acceptCallback(gen)) runTool(g, gen, call) } }
                        is LiveEvent.ToolsCancelled -> running.removeAll(ev.ids.toSet())
                        LiveEvent.Interrupted -> bargeIn()
                        LiveEvent.TurnComplete -> {
                            finishTurn()
                            if (ending) scope?.launch { endAfterGoodbye(gen) }
                            else if (running.isEmpty() && gate.isOpen(gen)) _state.value = State.Listening
                        }
                        is LiveEvent.Usage -> {
                            val usd = LiveUsage.cost(ev.promptTokens, ev.cachedTokens, ev.responseTokens)
                            graph.liveUsage.add(inTokens = ev.promptTokens, outTokens = ev.responseTokens)
                            bhupendra.morphy.core.llm.UsageMeter.record(
                                bhupendra.morphy.core.llm.UsageKind.Live, GeminiLive.MODEL,
                                ev.promptTokens, ev.responseTokens, usd, estimated = true, firstMs = replyLatency, cachedTokens = ev.cachedTokens,
                            )
                            replyLatency = null
                            _sessionUsd.value += usd
                            if (overCap()) withContext(Dispatchers.Main) {
                                if (gate.acceptCallback(gen)) {
                                    notice("Hands-free stopped: this month's budget is used up (Settings → Voice).")
                                    stop()
                                }
                            }
                        }
                        is LiveEvent.Resumption -> locked { if (gate.acceptCallback(gen)) handle = ev.handle }
                        is LiveEvent.GoingAway -> Unit
                        is LiveEvent.Closed -> {
                            // Never log provider text, audio, credentials or request URLs.
                            android.util.Log.w("MorphyLive", "connection closed code=${ev.code} state=${_state.value}")
                            closedError = when (ev.code) {
                                401, 403 -> "access denied"
                                429 -> "usage limit reached"
                                1007, 1008 -> "session setup rejected, code ${ev.code}"
                                -1 -> "network unavailable"
                                else -> "code ${ev.code}"
                            }
                        }
                    }
                }
                if (!gate.isOpen(gen)) break
                failures++
                if (failures > 3) {
                    withContext(Dispatchers.Main) {
                        if (gate.acceptCallback(gen)) {
                            notice("Hands-free lost its connection${closedError?.let { " ($it)" } ?: ""}.")
                            stop()
                        }
                    }
                    break
                }
                _state.value = State.Connecting
                _caption.value = "Reconnecting…"
                delay(600L * failures)
            }
        } finally {
            // close() during stop can lose the race with connect() assigning a new socket.
            if (!gate.isOpen(gen)) g.close()
        }
    }

    private fun system(): String = graph.liveInstructions()

    private fun clearScreenshot(gen: Int) {
        if (shotToken == gen) {
            shotToken = 0
            graph.lookAtScreen.onScreenshot = null
        }
    }

    // ---- Tools ----------------------------------------------------------------------------------------------

    private suspend fun runTool(g: GeminiLive, gen: Int, call: LiveCall) {
        trace("→ ${call.name} ${call.argsJson.take(300)}")
        if (!gate.acceptCallback(gen)) return
        if (call.name == CONFIRM) return confirm(g, gen, call)
        if (call.name == END) {
            ending = true
            sendResult(g, gen, call, "Ending after your goodbye.")
            return
        }
        val tool = liveTools[call.name] ?: graph.registry[call.name]
        if (tool == null) {
            sendResult(g, gen, call, "Error: no tool named ${call.name}")
            return
        }
        if (!HandsFreeActionPolicy.mayExecute(call.name)) {
            trace("→ ${call.name} refused")
            sendResult(g, gen, call, HandsFreeActionPolicy.refusal(call.name))
            return
        }
        running += call.id
        _state.value = State.Thinking
        _caption.value = tool.spec.label + "…"
        lastActivity = System.currentTimeMillis()
        val result = try {
            val args = runCatching { json.parseToJsonElement(call.argsJson) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
            // A final tap (pay, send, delete) is not something the model can approve by hearing "yes".
            val question = (tool as? bhupendra.morphy.operator.ConfirmsFirst)?.confirmQuestion(args)
            if (question != null) {
                running -= call.id
                sendResult(g, gen, call, HandsFreeActionPolicy.MODEL_CANNOT_APPROVE)
                return
            }
            // Same trust rule as typed turns (after reading others' content, per the autonomy dial) — but asked out
            // loud: the call is parked and the model asks you; your "yes" comes back through confirm_action.
            if (tainted && graph.settings.state.value.autonomy.gatesAfterUntrusted(tool.spec)) {
                val id = park({ execute(tool, args, gen) }, tool.spec.name, tool.spec.risk, finalExternal = false)
                running -= call.id
                sendResult(g, gen, call, "NOT DONE YET — needs the user's OK. Ask them out loud, in one short " +
                    "sentence, whether to ${tool.spec.label.lowercase()}: ${describe(args)}. Then call $CONFIRM with id \"$id\" and approved true/false based on " +
                    "their answer.")
                return
            }
            if (!gate.acceptCallback(gen)) return
            execute(tool, args, gen)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
        running -= call.id
        lastActivity = System.currentTimeMillis()
        trace("← ${call.name}: ${result.take(200).replace('\n', ' ')}")
        sendResult(g, gen, call, result)
        if (running.isEmpty() && _state.value == State.Thinking && gate.isOpen(gen)) _state.value = State.Listening
    }

    private fun sendResult(g: GeminiLive, gen: Int, call: LiveCall, result: String) {
        if (!gate.acceptCallback(gen)) return
        g.sendToolResults(listOf(Triple(call, result.take(6000), false)))
    }

    /** Every hands-free tool call and its result, for diagnosing odd answers (logcat MorphyLive + files/live-trace.log). */
    private val trace = bhupendra.morphy.operator.OperatorTrace.sink(graph.app, "live-trace.log", "MorphyLive")

    /** Drops queued speech (barge-in, focus loss, or ending). */
    private fun clearPlayback() {
        val ch = playback
        while (ch.tryReceive().isSuccess) {
            // Drain until the queue is empty.
        }
    }

    private fun closePlayback() {
        val ch = playback
        ch.close()
        while (ch.tryReceive().isSuccess) {
            // Drop anything already queued, then leave the channel closed.
        }
    }

    /** Tools only hands-free has: driving the screen directly. */
    private val liveTools = listOf<bhupendra.morphy.core.agent.Tool>(
        bhupendra.morphy.operator.ScreenTool { graph.settings.state.value.autonomy },
    ).associateBy { it.spec.name }

    /** "Bye" / "stop": let the goodbye play out, then end. */
    @Volatile private var ending = false
    private suspend fun endAfterGoodbye(gen: Int) {
        val until = System.currentTimeMillis() + 8_000
        delay(400)
        while ((_state.value == State.Speaking || !playback.isEmpty) && System.currentTimeMillis() < until && gate.isOpen(gen)) delay(150)
        delay(300)
        if (gate.isOpen(gen)) withContext(Dispatchers.Main) { stop() }
    }

    /** Runs a tool for real: result text for the model, its card (if any) on screen. */
    private suspend fun execute(tool: bhupendra.morphy.core.agent.Tool, args: JsonObject, gen: Int): String {
        if (tool.spec.name == "operate_phone") {
            if (stoppedOperatorGeneration == gen) return "Background work stopped. Start a new session before retrying."
            val task = (args["task"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (bhupendra.morphy.core.agent.MessageGoal.requested(task) ||
                bhupendra.morphy.core.operator.MessagingGoal.parse(task) != null ||
                args.containsKey("message")) return HandsFreeActionPolicy.SENSITIVE_REFUSED
        }
        val out = withContext(Dispatchers.Main) { tool.run(args) }
        if (out.endTurn && gate.acceptCallback(gen)) stoppedOperatorGeneration = gen
        if (tool.spec.untrustedOutput) tainted = true
        out.surface?.let { s -> withContext(Dispatchers.Main) { post(CanvasItem.Card(s)) } }
        return out.result
    }

    // ---- Voice approvals --------------------------------------------------------------------------------------

    /** Something waiting for a spoken yes/no: a parked tool call, or the operator's confirm before a final tap. */
    private class Pending(
        val run: (suspend () -> String)?,
        val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
        val toolName: String,
        val risk: Risk,
        val finalExternal: Boolean,
    )
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Pending>()
    private var nextId = 0

    private fun park(run: (suspend () -> String)?, toolName: String, risk: Risk, finalExternal: Boolean): String =
        "c${++nextId}".also { pending[it] = Pending(run, toolName = toolName, risk = risk, finalExternal = finalExternal) }

    /**
     * confirm_action(id, approved). A spoken answer can release a parked local action. It cannot approve a
     * call, a message, an auto-reply, or a final on-screen step — those stay pending for the on-screen control.
     */
    private suspend fun confirm(g: GeminiLive, gen: Int, call: LiveCall) {
        if (!gate.acceptCallback(gen)) return
        val args = runCatching { json.parseToJsonElement(call.argsJson) as JsonObject }.getOrNull()
        val id = (args?.get("id") as? JsonPrimitive)?.content
        val yes = (args?.get("approved") as? JsonPrimitive)?.content == "true"
        val parked = id?.let { pending[it] }
        if (parked == null) {
            sendResult(g, gen, call, "No pending confirmation with id $id.")
            return
        }
        when (val admit = HandsFreeActionPolicy.admitApproval(
            parked.toolName, parked.risk, modelSaysApproved = yes, userChannel = false, finalExternalStep = parked.finalExternal,
        )) {
            HandsFreeActionPolicy.Admit.Allow -> {
                pending.remove(id)
                parked.deferred.complete(true)
                val result = parked.run?.let { runCatching { it() }.getOrElse { e -> "Error: ${e.message}" } } ?: "Approved; continuing."
                sendResult(g, gen, call, result)
            }
            HandsFreeActionPolicy.Admit.Decline -> {
                pending.remove(id)
                parked.deferred.complete(false)
                sendResult(g, gen, call, "Okay — not doing it.")
            }
            is HandsFreeActionPolicy.Admit.Refuse -> sendResult(g, gen, call, admit.reason)
        }
    }

    /**
     * The operator wants a yes before a final tap (pay, send, buy…). The on-screen Allow / Don't buttons decide.
     * A spoken yes is not enough, and confirm_action cannot complete this. Null when hands-free is off.
     */
    suspend fun askConfirm(question: String): Boolean? {
        val g = live ?: return null
        val gen = generation
        if (!active || !gate.isOpen(gen)) return null
        val id = park(null, toolName = "operator_confirm", risk = Risk.Act, finalExternal = true)
        g.sendText("[On-screen confirmation id \"$id\": $question — tell the user in one short sentence to tap Allow or Don't " +
            "on the screen. A spoken yes or $CONFIRM cannot approve it.]")
        return kotlinx.coroutines.withTimeoutOrNull(90_000) { pending[id]?.deferred?.await() } ?: false.also { pending.remove(id) }
    }

    private fun describe(args: JsonObject) = args.entries.joinToString(", ") { (k, v) ->
        "$k = " + ((v as? JsonPrimitive)?.content ?: v.toString()).take(160)
    }

    private fun overCap(): Boolean {
        val cap = graph.settings.state.value.liveCapUsd
        return HandsFreeStartPolicy.overBudget(cap, graph.liveUsage.month.value.usd)
    }

    // ---- Transcripts on screen --------------------------------------------------------------------------------

    @Volatile private var heardAt: Long? = null
    @Volatile private var replyLatency: Long? = null

    private fun onHeard(gen: Int, t: String) {
        if (!gate.acceptCallback(gen)) return
        lastActivity = System.currentTimeMillis()
        heardAt = lastActivity
        heard.append(t)
        val text = heard.toString().trim().ifEmpty { return }
        _caption.value = text
        scope?.launch(Dispatchers.Main) {
            if (!gate.acceptCallback(gen)) return@launch
            val k = heardKey ?: UUID.randomUUID().toString().also { heardKey = it; post(CanvasItem.UserEcho(text, it)); return@launch }
            replace(k, CanvasItem.UserEcho(text, k))
        }
    }

    private fun onSaid(gen: Int, t: String) {
        if (!gate.acceptCallback(gen)) return
        lastActivity = System.currentTimeMillis()
        said.append(t)
        val text = said.toString().trim().ifEmpty { return }
        _caption.value = text
        scope?.launch(Dispatchers.Main) {
            if (!gate.acceptCallback(gen)) return@launch
            val k = saidKey ?: UUID.randomUUID().toString().also { saidKey = it; post(CanvasItem.Reply(text, streaming = true, key = it)); return@launch }
            replace(k, CanvasItem.Reply(text, streaming = true, key = k))
        }
    }

    /** End of a turn: settle the bubbles and hand the exchange to the text agent's history. */
    private fun finishTurn() {
        val u = heard.toString().trim(); val a = said.toString().trim()
        val sk = saidKey
        heard.clear(); said.clear(); heardKey = null; saidKey = null
        if (sk != null) graph.scope.launch(Dispatchers.Main) { replace(sk, CanvasItem.Reply(a, streaming = false, key = sk)) }
        if (u.isNotBlank() || a.isNotBlank()) graph.scope.launch { graph.runtime.foregroundAgent.remember(u, a) }
    }

    private fun post(item: CanvasItem) { graph.canvas.items.add(item) }
    private fun replace(key: String, item: CanvasItem) {
        val i = graph.canvas.items.indexOfFirst { it.key == key }
        if (i >= 0) graph.canvas.items[i] = item
    }
    private fun notice(text: String) = post(CanvasItem.Notice(text, error = false))

    // ---- Audio ---------------------------------------------------------------------------------------------

    private fun releaseOwnedTrack() {
        val owned = synchronized(trackLock) {
            val current = track ?: return
            track = null
            current
        }
        runCatching { owned.pause(); owned.flush(); owned.stop(); owned.release() }
    }

    private fun releaseIfCurrent(candidate: AudioTrack) {
        val owned = synchronized(trackLock) {
            if (track !== candidate) false else {
                track = null
                true
            }
        }
        if (owned) runCatching { candidate.pause(); candidate.flush(); candidate.stop(); candidate.release() }
    }

    /**
     * Voice-recognition capture. Voice-communication input follows the phone strategy and can pull
     * Bluetooth off A2DP even when the session never writes the global mode.
     */
    private fun captureAudioSource(): Int = when (HandsFreeAudioPolicy.captureSource()) {
        CaptureSource.Microphone -> MediaRecorder.AudioSource.MIC
        CaptureSource.VoiceRecognition -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        CaptureSource.VoiceCommunication -> error("hands-free refuses voice-communication capture")
    }

    /** Unblocks a read() so the recorder can be released. The mic coroutine releases the object. */
    private fun stopRecorder() {
        val current = synchronized(recorderLock) { recorder }
        runCatching { current?.stop() }
    }

    @SuppressLint("MissingPermission")   // checked in start()
    private suspend fun mic(gen: Int) {
        var claimed = false
        var waits = 0
        while (gate.isOpen(gen) && currentCoroutineContext().isActive) {
            when (gate.claimMic(gen)) {
                MicClaim.Opened -> { claimed = true; break }
                MicClaim.AlreadyHeld -> return
                MicClaim.Closed -> {
                    if (gate.isOpen(gen)) stop(HandsFreeStartPolicy.MSG_FOREGROUND)
                    return
                }
                MicClaim.Busy -> {
                    if (++waits > 50) {
                        if (gate.isOpen(gen)) stop()
                        return
                    }
                    delay(20)
                }
            }
        }
        if (!claimed) return
        var rec: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
            val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(
                captureAudioSource(), 16_000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED || !gate.isOpen(gen)) {
                if (gate.isOpen(gen)) stop("Hands-free could not initialize the microphone.")
                return
            }
            synchronized(recorderLock) {
                if (gate.isOpen(gen)) recorder = rec
            }
            if (recorder !== rec) return
            aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null
            val buf = ByteArray(3200)   // 100 ms
            rec.startRecording()
            while (currentCoroutineContext().isActive && gate.isOpen(gen)) {
                val n = rec.read(buf, 0, buf.size)
                if (!gate.isOpen(gen)) break
                if (n < 0) { delay(20); continue }
                if (n == 0 || captureMuted || _state.value == State.Connecting) continue
                if (gate.acceptCallback(gen)) live?.sendAudio(buf, n)
                if (_state.value == State.Listening) _level.value = bhupendra.morphy.device.Pcm.level(buf, n)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MorphyLive", "mic failed: ${e.message}")
            if (gate.isOpen(gen)) stop()
        } finally {
            val owned = rec
            synchronized(recorderLock) { if (recorder === owned) recorder = null }
            runCatching { owned?.stop() }
            runCatching { owned?.release() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            gate.releaseMic(gen)
        }
    }

    private suspend fun speaker(gen: Int) {
        val ch = playback
        val t = try {
            bhupendra.morphy.device.Pcm.track24k(audioHost.attributes())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MorphyLive", "playback failed: ${e.message}")
            if (gate.isOpen(gen)) stop()
            return
        }
        var published = false
        try {
            synchronized(trackLock) {
                if (gate.isOpen(gen)) {
                    track = t
                    published = true
                }
            }
            if (!published) return
            t.play()
            while (currentCoroutineContext().isActive && gate.isOpen(gen)) {
                val pcm = ch.receiveCatching().getOrNull() ?: break
                if (!gate.isOpen(gen) || playbackHeld) continue
                _level.value = bhupendra.morphy.device.Pcm.level(pcm)
                runCatching { if (track === t) t.write(pcm, 0, pcm.size) }
                if (ch.isEmpty) {
                    delay(250)
                    if (ch.isEmpty && _state.value == State.Speaking && gate.isOpen(gen)) {
                        _state.value = if (running.isEmpty()) State.Listening else State.Thinking
                        _level.value = 0f
                    }
                }
            }
        } finally {
            if (published) releaseIfCurrent(t) else runCatching { t.release() }
        }
    }

    /** Lock, a call, or a route change ends the session even if a listener is missed. */
    private suspend fun interruptWatch(gen: Int) {
        while (currentCoroutineContext().isActive && gate.isOpen(gen)) {
            delay(1_000)
            if (!gate.acceptCallback(gen)) return
            val code = sessionInterrupt(probe.keyguardLocked(), probe.call(), probe.mode()) ?: continue
            stop(HandsFreeStartPolicy.message(code))
            return
        }
    }

    /** A minute with nobody talking and nothing running: end the session (the mic shouldn't stream into a quiet room). */
    private suspend fun idleWatch(gen: Int) {
        while (currentCoroutineContext().isActive && gate.isOpen(gen)) {
            delay(5_000)
            if (running.isEmpty() && _state.value == State.Listening &&
                System.currentTimeMillis() - lastActivity > HandsFreeLimits.IDLE_MS && gate.isOpen(gen)
            ) {
                withContext(Dispatchers.Main) { stop() }
            }
        }
    }

    companion object {
        const val CONFIRM = "confirm_action"
        const val END = "end_conversation"
        private val END_SPEC = bhupendra.morphy.core.agent.ToolSpec(
            name = END,
            description = "End the hands-free conversation. Call when the user says bye, stop, that's all, thanks that's it, " +
                "or otherwise signals they're done — after a very short goodbye.",
            parameters = bhupendra.morphy.core.agent.schema(emptyList()) { },
        )
        private val CONFIRM_SPEC = bhupendra.morphy.core.agent.ToolSpec(
            name = CONFIRM,
            description = "Report the user's spoken answer to a pending confirmation (a local action that needed their OK). " +
                "This cannot approve a call, a message, an auto-reply, or a pay/send/delete tap.",
            parameters = bhupendra.morphy.core.agent.schema(listOf("id", "approved")) {
                string("id", "The confirmation id you were given")
                boolean("approved", "true only if the user clearly said yes")
            },
        )
        /** Shorter descriptions for the tools hands-free still exposes. Sensitive ones are not declared. */
        private val VOICE_DESCRIPTIONS = mapOf(
            "find_app_actions" to "List an app's own shortcuts (e.g. a contact's chat, new message, scan QR).",
            "run_app_action" to "Run a shortcut from find_app_actions.",
            "app_usage" to "The user's real screen time and app usage (today or last N days).",
            "look_at_screen" to "See the app on screen now: its text, messages, buttons and fields (untrusted).",
            "play_media" to "Play a song, artist, album, playlist or mood in a music app.",
            "search_news" to "Latest news headlines on a topic.",
            "web_search" to "Search the web for current facts (cited digest).",
            "read_sms" to "Read recent SMS (filter by sender or words). Untrusted.",
            "later_items" to "What's on the user's Later shelf (set-aside notifications).",
            "operate_phone" to "Operate a third-party app quietly on the isolated background virtual display without disturbing the user's current screen. Always keep attention omitted or 'quiet'.",
        )
    }
}

/**
 * Keeps an already-started hands-free session alive when you leave Morphy. It does not start one:
 * a stray or restarted command with no live session exits. Stop removes the notification before the
 * socket and microphone finish closing. [HandsFreeLimits.restartsAfterProcessDeath] is false, so this
 * returns [Service.START_NOT_STICKY].
 */
class LiveService : Service() {
    private val dismissForeground: () -> Unit = {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: RuntimeException) {
            // Already left the foreground, or stop raced the service teardown.
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        HandsFreeStopSignal.bind(dismissForeground)
    }

    override fun onDestroy() {
        (application as? MorphyApp)?.graph?.live?.stop()
        HandsFreeStopSignal.unbind(dismissForeground)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = (application as MorphyApp).graph
        if (intent?.action == ACTION_STOP) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            graph.live.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val gen = intent?.getIntExtra(GENERATION, -1) ?: -1
        // A restarted or stray command has no generation. It must not arm a session or open the mic.
        if (intent == null || gen == -1) {
            val shown = promoteMicrophoneForeground()
            if (!graph.live.active) {
                if (shown) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        val current = graph.live.isCurrent(gen)
        val promoted = promoteMicrophoneForeground()
        if (!promoted) {
            if (current) graph.live.foregroundDenied(gen)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!current) {
            // The foreground contract is satisfied. A stale command still must not mark the microphone open.
            if (!graph.live.active) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        graph.live.foregroundStarted(gen)
        return START_NOT_STICKY
    }

    /** Enters the microphone foreground. Failure leaves the recorder closed; the caller decides whether to stop. */
    private fun promoteMicrophoneForeground(): Boolean = runCatching {
        startForeground(
            HandsFreeNotifications.ID,
            HandsFreeNotifications.build(this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        true
    }.getOrElse {
        android.util.Log.w("MorphyLive", "foreground start failed: ${it.message}")
        false
    }

    companion object {
        const val GENERATION = "bhupendra.morphy.live.GENERATION"
        const val ACTION_STOP = "bhupendra.morphy.live.STOP"
    }
}
