package bhupendra.morphy.core.assistantvoice

import bhupendra.morphy.core.handsfree.HandsFreeCall
import bhupendra.morphy.core.handsfree.HandsFreeMode
import bhupendra.morphy.core.handsfree.HandsFreeStartPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantVoiceTest {
    @Test fun `a ready phone can start and dictation stays available`() {
        val facts = ready()
        assertNull(blockReason(facts))
        assertEquals(HandsFreeDecision.Start, decideHandsFree(facts, HandsFreeIntent.Start))
        val model = assistantVoiceModel(facts.phase, awaitingMic = false, textBusy = false)
        assertTrue(model.showHandsFreeEntry)
        assertTrue(model.dictationEnabled)
        assertTrue(model.acceptTypedSend)
        assertFalse(model.stopHandsFree)
        assertNull(model.statusLabel)
    }

    @Test fun `each active phase offers stop and keeps dictation off`() {
        val labels = mapOf(
            HandsFreePhase.Connecting to "Connecting",
            HandsFreePhase.Listening to "Listening",
            HandsFreePhase.Thinking to "Thinking",
            HandsFreePhase.Speaking to "Speaking",
        )
        for ((phase, label) in labels) {
            assertEquals(label, phaseLabel(phase))
            assertEquals(label, phaseLabel(phase))
            assertEquals(HandsFreeDecision.Stop, decideHandsFree(ready(phase = phase), HandsFreeIntent.Stop))
            assertEquals(HandsFreeDecision.Ignore, decideHandsFree(ready(phase = phase), HandsFreeIntent.Start))
            val model = assistantVoiceModel(phase, awaitingMic = false, textBusy = true)
            assertEquals(label, model.statusLabel)
            assertTrue(model.stopHandsFree)
            assertFalse(model.showHandsFreeEntry)
            assertFalse(model.dictationEnabled)
            assertFalse(model.acceptTypedSend)
            assertFalse(model.stopText)
            assertEquals(TrailingControl.StopHandsFree, trailingControl(model, draftPresent = true))
        }
    }

    @Test fun `stop while off does nothing and a typed draft does not block start`() {
        assertEquals(HandsFreeDecision.Ignore, decideHandsFree(ready(), HandsFreeIntent.Stop))
        val typed = ready(draft = "remind me at six")
        assertEquals(HandsFreeDecision.Start, decideHandsFree(typed, HandsFreeIntent.Start))
        assertEquals("Ask or do anything", draftPlaceholder(HandsFreePhase.Off, dictationListening = false, hasScreen = false))
        assertEquals("Ask about this screen, or anything", draftPlaceholder(HandsFreePhase.Off, false, hasScreen = true))
        assertEquals("Go ahead…", draftPlaceholder(HandsFreePhase.Off, dictationListening = true, hasScreen = true))
        assertEquals("Speaking", draftPlaceholder(HandsFreePhase.Speaking, dictationListening = true, hasScreen = true))
    }

    @Test fun `gates fail in a stable order and later ones stay hidden`() {
        val blocked = listOf(
            ready(roleHeld = false) to BlockReason.AssistantRoleMissing,
            ready(unlocked = false) to BlockReason.DeviceLocked,
            ready(ai = false) to BlockReason.AiDisabled,
            ready(key = false) to BlockReason.GoogleKeyMissing,
            ready(mic = false) to BlockReason.MicrophoneMissing,
            ready(budget = false) to BlockReason.OverBudget,
            ready(foreground = false) to BlockReason.ForegroundServiceRestricted,
        )
        for ((facts, reason) in blocked) {
            assertEquals(reason, blockReason(facts))
            assertEquals(HandsFreeDecision.Rejected(reason), decideHandsFree(facts, HandsFreeIntent.Start))
            val model = assistantVoiceModel(HandsFreePhase.Off, awaitingMic = false, textBusy = false)
            assertTrue(model.dictationEnabled)
            assertTrue(model.acceptTypedSend)
            assertTrue(model.showHandsFreeEntry)
        }
        val allClosed = ready(roleHeld = false, unlocked = false, ai = false, key = false, mic = false, budget = false, foreground = false)
        assertEquals(BlockReason.AssistantRoleMissing, blockReason(allClosed))
    }

    @Test fun `key and microphone guidance stay available when live cannot start`() {
        val key = guidance(BlockReason.GoogleKeyMissing)
        assertTrue(key.message.contains("Google AI key"))
        assertTrue(key.message.contains("dictation"))
        assertEquals(listOf(GuidanceAction.Settings), key.actions)

        val mic = guidance(BlockReason.MicrophoneMissing)
        assertTrue(mic.message.contains("microphone"))
        assertFalse(mic.message == HandsFreeStartPolicy.MSG_MIC)
        assertEquals(listOf(GuidanceAction.Microphone), mic.actions)

        assertNull(proactiveVoiceGuidance(microphoneGranted = true, googleKeyPresent = true))
        val both = proactiveVoiceGuidance(microphoneGranted = false, googleKeyPresent = false)
        assertEquals(listOf(GuidanceAction.Settings, GuidanceAction.Microphone), both!!.actions)
        assertEquals(GuidanceAction.Settings, proactiveVoiceGuidance(true, googleKeyPresent = false)!!.actions.single())
        assertEquals(GuidanceAction.Microphone, proactiveVoiceGuidance(microphoneGranted = false, googleKeyPresent = true)!!.actions.single())
    }

    @Test fun `role guidance asks only as an action and never when the phone has no role`() {
        val offered = guidance(BlockReason.AssistantRoleMissing, assistantRoleAvailable = true)
        assertEquals(listOf(GuidanceAction.AssistantRole), offered.actions)
        assertTrue(offered.message.contains("won't switch"))
        val missing = guidance(BlockReason.AssistantRoleMissing, assistantRoleAvailable = false)
        assertEquals(listOf(GuidanceAction.OpenMorphy), missing.actions)
        assertEquals(GuidanceAction.OpenMorphy, guidance(BlockReason.ForegroundServiceRestricted).actions.single())
        assertTrue(guidance(BlockReason.DeviceLocked).actions.isEmpty())
        assertTrue(guidance(BlockReason.DeviceLocked).message.contains("Unlock"))
    }

    @Test fun `dictation with a draft is kept and a blank capture is released first`() {
        val draft = ready(listening = true, draft = "set a timer")
        assertEquals(HandsFreeDecision.Rejected(BlockReason.DictationDraft), decideHandsFree(draft, HandsFreeIntent.Start))
        val blank = ready(listening = true, draft = "   ")
        assertEquals(HandsFreeDecision.ReleaseDictationThenStart, decideHandsFree(blank, HandsFreeIntent.Start))
        assertEquals(
            HandsFreeDecision.Rejected(BlockReason.GoogleKeyMissing),
            decideHandsFree(blank.copy(googleKeyPresent = false), HandsFreeIntent.Start),
        )
    }

    @Test fun `handoff starts live once on the falling edge and ignores recomposition`() {
        val handoff = DictationHandoff()
        assertEquals(HandoffStep.None, handoff.onDictationListening(false))
        assertEquals(HandoffStep.ReleaseDictation, handoff.request(HandsFreeDecision.ReleaseDictationThenStart))
        assertTrue(handoff.awaitingMic)
        assertEquals(HandoffStep.None, handoff.onDictationListening(true))
        assertEquals(HandoffStep.None, handoff.onDictationListening(true))
        assertEquals(HandoffStep.StartLive, handoff.onDictationListening(false))
        assertFalse(handoff.awaitingMic)
        assertEquals(HandoffStep.None, handoff.onDictationListening(false))
        assertEquals(HandoffStep.None, handoff.onReleaseTimedOut(false))
    }

    @Test fun `an immediate start does not arm another start when listening drops`() {
        val handoff = DictationHandoff()
        assertEquals(HandoffStep.StartLive, handoff.request(HandsFreeDecision.Start))
        assertFalse(handoff.awaitingMic)
        assertEquals(HandoffStep.None, handoff.onDictationListening(false))
    }

    @Test fun `cancel timeout and rejection forget the pending start`() {
        val cancelled = DictationHandoff()
        cancelled.request(HandsFreeDecision.ReleaseDictationThenStart)
        cancelled.cancel()
        assertEquals(HandoffStep.None, cancelled.onDictationListening(false))

        val timedOut = DictationHandoff()
        timedOut.request(HandsFreeDecision.ReleaseDictationThenStart)
        assertEquals(HandoffStep.Rejected(BlockReason.DictationBusy), timedOut.onReleaseTimedOut(stillListening = true))
        assertEquals(HandoffStep.None, timedOut.onDictationListening(false))
        assertTrue(guidance(BlockReason.DictationBusy).message.contains("Stop listening"))

        val freedAsTimeout = DictationHandoff()
        freedAsTimeout.request(HandsFreeDecision.ReleaseDictationThenStart)
        assertEquals(HandoffStep.StartLive, freedAsTimeout.onReleaseTimedOut(stillListening = false))

        val rejected = DictationHandoff()
        rejected.request(HandsFreeDecision.ReleaseDictationThenStart)
        assertEquals(
            HandoffStep.Rejected(BlockReason.DeviceLocked),
            rejected.request(HandsFreeDecision.Rejected(BlockReason.DeviceLocked)),
        )
        assertEquals(HandoffStep.None, rejected.onDictationListening(false))
    }

    @Test fun `stop clears a wait and text stop yields to hands-free`() {
        val handoff = DictationHandoff()
        handoff.request(HandsFreeDecision.ReleaseDictationThenStart)
        assertEquals(HandoffStep.Stop, handoff.request(HandsFreeDecision.Stop))
        assertFalse(handoff.awaitingMic)
        assertEquals(HandoffStep.None, handoff.onDictationListening(false))
        assertEquals(HandoffStep.None, handoff.request(HandsFreeDecision.Ignore))

        val busy = assistantVoiceModel(HandsFreePhase.Off, awaitingMic = false, textBusy = true)
        assertEquals(TrailingControl.StopText, trailingControl(busy, draftPresent = true))
        assertTrue(busy.dictationEnabled)
        val waiting = assistantVoiceModel(HandsFreePhase.Off, awaitingMic = true, textBusy = true)
        assertEquals("Connecting", waiting.statusLabel)
        assertEquals(TrailingControl.StopHandsFree, trailingControl(waiting, draftPresent = true))
        assertFalse(waiting.dictationEnabled)
        val idle = assistantVoiceModel(HandsFreePhase.Off, awaitingMic = false, textBusy = false)
        assertEquals(TrailingControl.Send, trailingControl(idle, draftPresent = true))
        assertEquals(TrailingControl.None, trailingControl(idle, draftPresent = false))
    }

    @Test fun `shared start policy blocks a gesture that is not one, a call, and a busy mode`() {
        assertEquals(BlockReason.NotUserInitiated, blockReason(ready(userGesture = false)))
        assertEquals(HandsFreeStartPolicy.MSG_NOT_USER, guidance(BlockReason.NotUserInitiated).message)
        assertEquals(BlockReason.PhoneCall, blockReason(ready(call = HandsFreeCall.OffHook)))
        assertEquals(BlockReason.PhoneCall, blockReason(ready(audioMode = HandsFreeMode.InCall)))
        assertEquals(HandsFreeStartPolicy.MSG_CALL, guidance(BlockReason.PhoneCall).message)
        assertEquals(BlockReason.AudioBusy, blockReason(ready(audioMode = HandsFreeMode.Other)))
        assertEquals(HandsFreeStartPolicy.MSG_AUDIO, guidance(BlockReason.AudioBusy).message)
        assertEquals(HandsFreeStartPolicy.MSG_KEYGUARD, guidance(BlockReason.DeviceLocked).message)
        assertEquals(HandsFreeStartPolicy.budgetMessage(5.0), guidance(BlockReason.OverBudget, budgetCapUsd = 5.0).message)
        assertEquals(HandsFreeDecision.Start, decideHandsFree(ready(), HandsFreeIntent.Start))
    }

    @Test fun `foreground service is allowed for a visible process and a visible session`() {
        assertTrue(microphoneForegroundServiceAllowed(ProcessImportance.FOREGROUND, sessionVisible = false))
        assertTrue(microphoneForegroundServiceAllowed(ProcessImportance.VISIBLE, sessionVisible = false))
        assertTrue(microphoneForegroundServiceAllowed(ProcessImportance.PERCEPTIBLE, sessionVisible = true))
        assertFalse(microphoneForegroundServiceAllowed(ProcessImportance.PERCEPTIBLE, sessionVisible = false))
        assertFalse(microphoneForegroundServiceAllowed(ProcessImportance.PERCEPTIBLE + 1, sessionVisible = true))
        assertFalse(microphoneForegroundServiceAllowed(400, sessionVisible = true))
    }

    @Test fun `offline and a missing foreground service keep the typed path`() {
        assertEquals(BlockReason.Offline, blockReason(ready(online = false, mic = false)))
        assertEquals(BlockReason.GoogleKeyMissing, blockReason(ready(key = false, online = false)))
        assertEquals(HandsFreeStartPolicy.MSG_OFFLINE, guidance(BlockReason.Offline).message)
        assertTrue(guidance(BlockReason.Offline).actions.isEmpty())
        assertTrue(guidance(BlockReason.Offline).message.contains("type"))
        assertEquals(HandsFreeStartPolicy.MSG_FOREGROUND, guidance(BlockReason.ForegroundServiceRestricted).message)
        val model = assistantVoiceModel(HandsFreePhase.Off, awaitingMic = false, textBusy = false)
        assertTrue(model.acceptTypedSend)
        assertTrue(model.dictationEnabled)
    }

    @Test fun `typed submit stays on the phone when the cloud cannot run`() {
        assertEquals(TypedSubmit.Ignore, typedSubmit(textBlank = true, handledOnDevice = false, aiEnabled = true, hasProvider = true, online = true))
        assertEquals(TypedSubmit.Local, typedSubmit(false, handledOnDevice = true, aiEnabled = false, hasProvider = false, online = false))
        assertEquals(TypedSubmit.AiDisabled, typedSubmit(false, false, aiEnabled = false, hasProvider = true, online = false))
        assertEquals(TypedSubmit.ProviderMissing, typedSubmit(false, false, aiEnabled = true, hasProvider = false, online = true))
        assertEquals(TypedSubmit.OfflineFallback, typedSubmit(false, false, aiEnabled = true, hasProvider = true, online = false))
        assertEquals(TypedSubmit.Cloud, typedSubmit(false, false, aiEnabled = true, hasProvider = true, online = true))
        assertTrue(TypedFallback.AI_OFF.contains("type"))
        assertTrue(TypedFallback.HANDS_FREE_OWNS_TURN.contains("draft"))
        assertTrue(TypedFallback.NO_RECOGNIZER.contains("type"))
    }

    @Test fun `dictation does not open the mic for hands-free, lock, call, or offline`() {
        assertEquals(DictationDecision.Start, decideDictation(false, true, HandsFreeCall.Idle, HandsFreeMode.Normal, true, true))
        assertEquals(DictationDecision.BusyWithHandsFree, decideDictation(true, true, HandsFreeCall.Idle, HandsFreeMode.Normal, true, true))
        val locked = decideDictation(false, false, HandsFreeCall.Idle, HandsFreeMode.Normal, true, true)
        assertEquals(HandsFreeStartPolicy.MSG_KEYGUARD, (locked as DictationDecision.KeepTyping).guidance.message)
        val calling = decideDictation(false, true, HandsFreeCall.Ringing, HandsFreeMode.Normal, true, true)
        assertEquals(HandsFreeStartPolicy.MSG_CALL, (calling as DictationDecision.KeepTyping).guidance.message)
        val offline = decideDictation(false, true, HandsFreeCall.Idle, HandsFreeMode.Normal, false, true)
        assertEquals(HandsFreeStartPolicy.MSG_OFFLINE, (offline as DictationDecision.KeepTyping).guidance.message)
        val missing = decideDictation(false, true, HandsFreeCall.Idle, HandsFreeMode.Normal, true, false)
        assertEquals(TypedFallback.NO_RECOGNIZER, (missing as DictationDecision.KeepTyping).guidance.message)
        val busy = decideDictation(false, true, HandsFreeCall.Idle, HandsFreeMode.Other, true, true)
        assertEquals(HandsFreeStartPolicy.MSG_AUDIO, (busy as DictationDecision.KeepTyping).guidance.message)
    }

    @Test fun `a late recognition callback cannot start the next attempt`() {
        val fence = CallbackFence()
        assertFalse(fence.accept(0))
        val first = fence.open()
        assertTrue(fence.accept(first))
        val second = fence.open()
        assertFalse(fence.accept(first))
        assertTrue(fence.accept(second))
        fence.seal()
        assertFalse(fence.accept(second))
        assertFalse(fence.accept(first))
        val third = fence.open()
        assertTrue(fence.accept(third))
        assertFalse(fence.accept(second))
    }
}

private fun ready(
    phase: HandsFreePhase = HandsFreePhase.Off,
    roleHeld: Boolean = true,
    unlocked: Boolean = true,
    mic: Boolean = true,
    ai: Boolean = true,
    key: Boolean = true,
    budget: Boolean = true,
    foreground: Boolean = true,
    listening: Boolean = false,
    draft: String = "",
    userGesture: Boolean = true,
    call: HandsFreeCall = HandsFreeCall.Idle,
    audioMode: HandsFreeMode = HandsFreeMode.Normal,
    online: Boolean = true,
) = HandsFreeFacts(
    phase = phase,
    assistantRoleHeld = roleHeld,
    assistantRoleAvailable = true,
    deviceUnlocked = unlocked,
    microphoneGranted = mic,
    aiEnabled = ai,
    googleKeyPresent = key,
    withinBudget = budget,
    foregroundServiceAllowed = foreground,
    userGesture = userGesture,
    call = call,
    audioMode = audioMode,
    dictationListening = listening,
    dictationDraft = draft,
    textBusy = false,
    online = online,
)
