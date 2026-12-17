package bhupendra.morphy.assistantvoice

import android.Manifest
import android.app.ActivityManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.media.AudioManager
import android.telephony.TelephonyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import bhupendra.morphy.agent.Busy
import bhupendra.morphy.agent.LiveSession
import bhupendra.morphy.assist.AssistantSession
import bhupendra.morphy.core.assistantvoice.BlockReason
import bhupendra.morphy.core.assistantvoice.DictationHandoff
import bhupendra.morphy.core.assistantvoice.GuidanceAction
import bhupendra.morphy.core.assistantvoice.HandsFreeDecision
import bhupendra.morphy.core.assistantvoice.HandsFreeFacts
import bhupendra.morphy.core.assistantvoice.HandsFreeIntent
import bhupendra.morphy.core.assistantvoice.HandsFreePhase
import bhupendra.morphy.core.assistantvoice.HandoffStep
import bhupendra.morphy.core.assistantvoice.VoiceGuidance
import bhupendra.morphy.core.assistantvoice.blockReason
import bhupendra.morphy.core.assistantvoice.decideHandsFree
import bhupendra.morphy.core.assistantvoice.guidance
import bhupendra.morphy.core.assistantvoice.microphoneForegroundServiceAllowed
import bhupendra.morphy.core.assistantvoice.DictationDecision
import bhupendra.morphy.core.assistantvoice.decideDictation
import bhupendra.morphy.core.handsfree.HandsFreeCall
import bhupendra.morphy.core.handsfree.HandsFreeDeviceSignals
import bhupendra.morphy.core.handsfree.HandsFreeMode
import bhupendra.morphy.core.handsfree.HandsFreeStartPolicy
import bhupendra.morphy.device.Network

/**
 * Binds the assistant panel to [AssistantSession.graph.live] without opening the microphone on its own.
 *
 * Discard empty dictation without submitting a late recognition result. Preserve drafts.
 */
class AssistantVoiceController {
    private val handoff = DictationHandoff()
    var awaitingMic by mutableStateOf(false)
        private set
    var banner by mutableStateOf<VoiceGuidance?>(null)
        private set

    fun onStart(context: Context, session: AssistantSession) {
        if (!session.graph.settings.state.value.loaded) {
            banner = VoiceGuidance("Settings are still opening. Try hands-free again in a moment.")
            publish()
            return
        }
        val facts = readFacts(context, session, userGesture = true)
        when (val step = handoff.request(decideHandsFree(facts, HandsFreeIntent.Start))) {
            HandoffStep.StartLive -> banner = startLive(context, session)
            HandoffStep.ReleaseDictation -> when {
                session.listening && session.input.isBlank() -> Unit
                session.listening -> {
                    handoff.cancel()
                    banner = facts.guidance(BlockReason.DictationDraft)
                }
                else -> {
                    handoff.cancel()
                    banner = startLive(context, session)
                }
            }
            is HandoffStep.Rejected -> banner = facts.guidance(step.reason)
            HandoffStep.Stop -> stop(session)
            HandoffStep.None -> Unit
        }
        if (handoff.awaitingMic && session.listening && session.input.isBlank()) session.releaseDictation()
        publish()
    }

    fun onStop(session: AssistantSession) {
        handoff.cancel()
        if (session.graph.live.active) session.graph.live.stop()
        if (session.busy != Busy.Idle) session.stop()
        banner = null
        publish()
    }

    /** Panel hidden or leaving composition: drop a deferred start. Does not stop a session already running. */
    fun cancelPending() {
        handoff.cancel()
        publish()
    }

    fun onMicFreed(context: Context, session: AssistantSession) {
        if (!sessionInFront(session)) {
            cancelPending()
            return
        }
        val step = handoff.onDictationListening(listening = false)
        publish()
        if (step == HandoffStep.StartLive) banner = startLive(context, session)
    }

    fun onReleaseTimedOut(context: Context, session: AssistantSession) {
        if (!sessionInFront(session)) {
            cancelPending()
            return
        }
        val facts = readFacts(context, session, userGesture = true)
        when (val step = handoff.onReleaseTimedOut(session.listening)) {
            HandoffStep.StartLive -> banner = startLive(context, session)
            is HandoffStep.Rejected -> banner = facts.guidance(step.reason)
            else -> Unit
        }
        publish()
    }

    fun perform(context: Context, session: AssistantSession, action: GuidanceAction) {
        when (action) {
            GuidanceAction.Settings -> session.openVoiceSettings()
            GuidanceAction.Microphone -> openMicrophoneSettings(context, session)
            GuidanceAction.AssistantRole -> requestAssistantRole(context, session)
            GuidanceAction.OpenMorphy -> session.openMorphy()
        }
    }

    private fun publish() {
        awaitingMic = handoff.awaitingMic
    }

    private fun stop(session: AssistantSession) {
        handoff.cancel()
        if (session.graph.live.active) session.graph.live.stop()
        banner = null
    }
}

internal fun readFacts(context: Context, session: AssistantSession, userGesture: Boolean): HandsFreeFacts {
    val settings = session.graph.settings.state.value
    val cap = settings.liveCapUsd
    val spent = session.graph.liveUsage.month.value.usd
    val role = context.getSystemService(RoleManager::class.java)
    val importance = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
    val roleAvailable = role?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
    return HandsFreeFacts(
        phase = session.graph.live.state.value.asPhase(),
        assistantRoleHeld = role != null && roleAvailable && role.isRoleHeld(RoleManager.ROLE_ASSISTANT),
        assistantRoleAvailable = roleAvailable,
        deviceUnlocked = context.deviceUnlocked(),
        microphoneGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        aiEnabled = settings.aiEnabled,
        googleKeyPresent = settings.googleApiKey.isNotBlank(),
        withinBudget = !HandsFreeStartPolicy.overBudget(cap, spent),
        userGesture = userGesture,
        call = context.handsFreeCall(),
        audioMode = context.handsFreeMode(),
        budgetCapUsd = cap,
        online = runCatching { Network.online(context) }.getOrDefault(false),
        foregroundServiceAllowed = microphoneForegroundServiceAllowed(importance, sessionVisible = sessionInFront(session)),
        dictationListening = session.listening,
        dictationDraft = session.input,
        textBusy = session.busy != Busy.Idle,
    )
}

private fun HandsFreeFacts.guidance(reason: BlockReason): VoiceGuidance =
    guidance(reason, assistantRoleAvailable, budgetCapUsd)

internal fun Context.deviceUnlocked(): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java) ?: return false
    return !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
}

@Suppress("DEPRECATION")
private fun Context.handsFreeCall(): HandsFreeCall {
    val phone = getSystemService(TelephonyManager::class.java)
    val state = phone?.let { runCatching { it.callState }.getOrNull() }
    return HandsFreeDeviceSignals.combinedCall(handsFreeMode(), state)
}

private fun Context.handsFreeMode(): HandsFreeMode {
    val audio = getSystemService(AudioManager::class.java) ?: return HandsFreeMode.Other
    return when (audio.mode) {
        AudioManager.MODE_NORMAL -> HandsFreeMode.Normal
        AudioManager.MODE_RINGTONE -> HandsFreeMode.Ringtone
        AudioManager.MODE_IN_CALL -> HandsFreeMode.InCall
        AudioManager.MODE_IN_COMMUNICATION -> HandsFreeMode.InCommunication
        AudioManager.MODE_CALL_SCREENING -> HandsFreeMode.CallScreening
        else -> HandsFreeMode.Other
    }
}

internal fun LiveSession.State.asPhase(): HandsFreePhase = when (this) {
    LiveSession.State.Off -> HandsFreePhase.Off
    LiveSession.State.Connecting -> HandsFreePhase.Connecting
    LiveSession.State.Listening -> HandsFreePhase.Listening
    LiveSession.State.Thinking -> HandsFreePhase.Thinking
    LiveSession.State.Speaking -> HandsFreePhase.Speaking
}

/**
 * Calls `live.start()` only while the session is in front and the gates still pass.
 * A restricted process never reaches it. The live client keeps the recorder closed until the
 * foreground service for that generation is promoted.
 */
internal fun startLive(context: Context, session: AssistantSession): VoiceGuidance? {
    if (!sessionInFront(session)) return null
    val facts = readFacts(context, session, userGesture = true)
    blockReason(facts)?.let { return facts.guidance(it) }
    if (session.listening) return facts.guidance(BlockReason.DictationBusy)
    val raw = try {
        session.graph.live.start()
    } catch (error: Exception) {
        runCatching { session.graph.live.stop() }
        return when (error) {
            is SecurityException -> facts.guidance(BlockReason.MicrophoneMissing)
            is ForegroundServiceStartNotAllowedException -> facts.guidance(BlockReason.ForegroundServiceRestricted)
            else -> VoiceGuidance("Hands-free couldn't start. You can still type.")
        }
    }
    return raw?.let(::guidanceForLiveResult)
}

internal fun guidanceForLiveResult(result: String): VoiceGuidance = when (result) {
    "mic", HandsFreeStartPolicy.MSG_MIC -> guidance(BlockReason.MicrophoneMissing)
    HandsFreeStartPolicy.MSG_FOREGROUND -> guidance(BlockReason.ForegroundServiceRestricted)
    HandsFreeStartPolicy.MSG_OFFLINE -> guidance(BlockReason.Offline)
    HandsFreeStartPolicy.MSG_KEYGUARD -> guidance(BlockReason.DeviceLocked)
    HandsFreeStartPolicy.MSG_CALL -> guidance(BlockReason.PhoneCall)
    HandsFreeStartPolicy.MSG_AUDIO -> guidance(BlockReason.AudioBusy)
    HandsFreeStartPolicy.MSG_AI_OFF -> guidance(BlockReason.AiDisabled)
    HandsFreeStartPolicy.MSG_NO_KEY -> guidance(BlockReason.GoogleKeyMissing)
    HandsFreeStartPolicy.MSG_NOT_USER -> guidance(BlockReason.NotUserInitiated)
    else -> VoiceGuidance(result, actions = if (result.contains("Settings")) listOf(GuidanceAction.Settings) else emptyList())
}

/** Dictation's explicit tap. Hands-free, lock, a call, and being offline leave the microphone closed. */
internal fun decideAssistantDictation(
    context: Context,
    session: AssistantSession,
    recognizerAvailable: Boolean,
): DictationDecision = decideDictation(
    handsFreeActive = session.graph.live.active,
    deviceUnlocked = context.deviceUnlocked(),
    call = context.handsFreeCall(),
    mode = context.handsFreeMode(),
    online = runCatching { Network.online(context) }.getOrDefault(false),
    recognizerAvailable = recognizerAvailable,
)

private fun sessionInFront(session: AssistantSession): Boolean =
    session.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

private fun requestAssistantRole(context: Context, session: AssistantSession) {
    val role = context.getSystemService(RoleManager::class.java)
    if (role == null || !role.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
        session.openMorphy()
        return
    }
    val intent = role.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure { session.openMorphy() }
}

private fun openMicrophoneSettings(context: Context, session: AssistantSession) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData("package:${context.packageName}".toUri())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure { session.openMorphy() }
}
