package bhupendra.morphy.core.handsfree

import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.handsfree.HandsFreeActionPolicy.Admit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandsFreePolicyTest {

    @Test fun `hands-free does not arm a wake word or survive process death`() {
        assertFalse(HandsFreeLimits.armsWakeWord)
        assertFalse(HandsFreeLimits.restartsAfterProcessDeath)
        assertEquals(60_000L, HandsFreeLimits.IDLE_MS)
    }

    @Test fun `a user gesture on an idle unlocked phone can start`() {
        assertEquals(HandsFreeStartDecision.Allow, HandsFreeStartPolicy.decide(ready()))
    }

    @Test fun `only a user gesture starts a session`() {
        for (trigger in HandsFreeTrigger.entries) {
            if (trigger == HandsFreeTrigger.UserGesture) continue
            val decision = HandsFreeStartPolicy.decide(ready(trigger = trigger))
            assertEquals(trigger.name, DenyCode.NotUserInitiated, (decision as HandsFreeStartDecision.Deny).code)
            assertEquals(HandsFreeStartPolicy.MSG_NOT_USER, decision.message)
        }
    }

    @Test fun `the lock screen blocks a user gesture before other setup errors`() {
        val decision = HandsFreeStartPolicy.decide(ready(keyguardLocked = true, aiEnabled = false, hasApiKey = false))
        assertEquals(DenyCode.KeyguardLocked, (decision as HandsFreeStartDecision.Deny).code)
        assertEquals(HandsFreeStartPolicy.MSG_KEYGUARD, decision.message)
    }

    @Test fun `a call or communication route blocks start`() {
        assertEquals(DenyCode.PhoneCall, deny(ready(call = HandsFreeCall.Ringing)).code)
        assertEquals(DenyCode.PhoneCall, deny(ready(call = HandsFreeCall.OffHook)).code)
        for (mode in listOf(HandsFreeMode.Ringtone, HandsFreeMode.InCall, HandsFreeMode.InCommunication, HandsFreeMode.CallScreening)) {
            assertEquals(mode.name, DenyCode.PhoneCall, deny(ready(mode = mode)).code)
        }
        assertEquals(HandsFreeStartPolicy.MSG_CALL, deny(ready(mode = HandsFreeMode.InCall)).message)
    }

    @Test fun `an unknown audio mode is not treated as free`() {
        val decision = deny(ready(mode = HandsFreeMode.Other))
        assertEquals(DenyCode.AudioBusy, decision.code)
        assertEquals(HandsFreeStartPolicy.MSG_AUDIO, decision.message)
    }

    @Test fun `existing setup failures keep their messages`() {
        assertEquals(HandsFreeStartPolicy.MSG_AI_OFF, deny(ready(aiEnabled = false)).message)
        assertEquals(HandsFreeStartPolicy.MSG_NO_KEY, deny(ready(hasApiKey = false)).message)
        assertEquals("mic", deny(ready(micGranted = false)).message)
        val over = deny(ready(overBudget = true, budgetCapUsd = 12.0))
        assertEquals(DenyCode.OverBudget, over.code)
        assertEquals(HandsFreeStartPolicy.budgetMessage(12.0), over.message)
        assertEquals(
            "This month's hands-free budget (\$12) is used up — raise it in Settings → Voice.",
            over.message,
        )
    }

    @Test fun `budget comparison matches the monthly cap`() {
        assertFalse(HandsFreeStartPolicy.overBudget(0.0, 50.0))
        assertFalse(HandsFreeStartPolicy.overBudget(5.0, 4.99))
        assertTrue(HandsFreeStartPolicy.overBudget(5.0, 5.0))
        assertTrue(HandsFreeStartPolicy.overBudget(5.0, 5.01))
    }

    @Test fun `call and focus guards`() {
        assertEquals(HandsFreeReaction.Continue, HandsFreeGuardPolicy.onMode(HandsFreeMode.Normal))
        for (mode in HandsFreeMode.entries) {
            if (mode == HandsFreeMode.Normal) continue
            assertEquals(mode.name, HandsFreeReaction.Stop, HandsFreeGuardPolicy.onMode(mode))
        }
        assertEquals(HandsFreeReaction.Continue, HandsFreeGuardPolicy.onCall(HandsFreeCall.Idle))
        assertEquals(HandsFreeReaction.Stop, HandsFreeGuardPolicy.onCall(HandsFreeCall.Ringing))
        assertEquals(HandsFreeReaction.Stop, HandsFreeGuardPolicy.onCall(HandsFreeCall.OffHook))

        val cases = listOf(
            HandsFreeFocus.Gain to HandsFreeReaction.Unduck,
            HandsFreeFocus.LossTransient to HandsFreeReaction.InterruptPlayback,
            HandsFreeFocus.LossTransientCanDuck to HandsFreeReaction.Duck,
            HandsFreeFocus.Loss to HandsFreeReaction.Stop,
            HandsFreeFocus.Unknown to HandsFreeReaction.Stop,
        )
        for ((focus, reaction) in cases) {
            assertEquals(focus.name, reaction, HandsFreeGuardPolicy.onFocus(focus, HandsFreeMode.Normal))
        }
        assertEquals(
            HandsFreeReaction.Stop,
            HandsFreeGuardPolicy.onFocus(HandsFreeFocus.Gain, HandsFreeMode.InCall),
        )
    }

    @Test fun `playback flushes on interruption and capture closes with it`() {
        assertEquals(PlaybackAct.None, HandsFreeGuardPolicy.playbackFor(HandsFreeReaction.Continue))
        assertEquals(PlaybackAct.LowerVolume, HandsFreeGuardPolicy.playbackFor(HandsFreeReaction.Duck))
        assertEquals(PlaybackAct.FullVolume, HandsFreeGuardPolicy.playbackFor(HandsFreeReaction.Unduck))
        assertEquals(PlaybackAct.Flush, HandsFreeGuardPolicy.playbackFor(HandsFreeReaction.InterruptPlayback))
        assertEquals(PlaybackAct.Flush, HandsFreeGuardPolicy.playbackFor(HandsFreeReaction.Stop))
        assertEquals(CaptureAct.Muted, HandsFreeGuardPolicy.captureFor(HandsFreeReaction.InterruptPlayback))
        assertEquals(CaptureAct.Muted, HandsFreeGuardPolicy.captureFor(HandsFreeReaction.Stop))
        assertEquals(CaptureAct.Open, HandsFreeGuardPolicy.captureFor(HandsFreeReaction.Duck))
        assertEquals(CaptureAct.Open, HandsFreeGuardPolicy.captureFor(HandsFreeReaction.Unduck))
    }

    @Test fun `android mode and focus integers map onto the guards`() {
        assertEquals(HandsFreeMode.Normal, HandsFreeDeviceSignals.mode(0))
        assertEquals(HandsFreeMode.Ringtone, HandsFreeDeviceSignals.mode(1))
        assertEquals(HandsFreeMode.InCall, HandsFreeDeviceSignals.mode(2))
        assertEquals(HandsFreeMode.InCommunication, HandsFreeDeviceSignals.mode(3))
        assertEquals(HandsFreeMode.CallScreening, HandsFreeDeviceSignals.mode(4))
        assertEquals(HandsFreeMode.Other, HandsFreeDeviceSignals.mode(-2))
        assertEquals(HandsFreeFocus.Gain, HandsFreeDeviceSignals.focus(1))
        assertEquals(HandsFreeFocus.Loss, HandsFreeDeviceSignals.focus(-1))
        assertEquals(HandsFreeFocus.LossTransient, HandsFreeDeviceSignals.focus(-2))
        assertEquals(HandsFreeFocus.LossTransientCanDuck, HandsFreeDeviceSignals.focus(-3))
        assertEquals(HandsFreeFocus.Unknown, HandsFreeDeviceSignals.focus(0))
        assertEquals(HandsFreeCall.OffHook, HandsFreeDeviceSignals.call(HandsFreeMode.InCommunication))
        assertEquals(HandsFreeCall.Ringing, HandsFreeDeviceSignals.call(HandsFreeMode.Ringtone))
        assertEquals(HandsFreeCall.Idle, HandsFreeDeviceSignals.call(HandsFreeMode.Normal))
        assertEquals(HandsFreeCall.Idle, HandsFreeDeviceSignals.telephonyState(0))
        assertEquals(HandsFreeCall.Ringing, HandsFreeDeviceSignals.telephonyState(1))
        assertEquals(HandsFreeCall.OffHook, HandsFreeDeviceSignals.telephonyState(2))
        assertEquals(HandsFreeCall.Idle, HandsFreeDeviceSignals.telephonyState(9))
        assertEquals(HandsFreeCall.OffHook, HandsFreeDeviceSignals.combinedCall(HandsFreeMode.InCall, null))
        assertEquals(HandsFreeCall.Ringing, HandsFreeDeviceSignals.combinedCall(HandsFreeMode.Normal, 1))
        assertEquals(HandsFreeCall.Idle, HandsFreeDeviceSignals.combinedCall(HandsFreeMode.Normal, null))
        assertEquals(HandsFreeCall.OffHook, HandsFreeDeviceSignals.combinedCall(HandsFreeMode.InCommunication, 0))
    }

    @Test fun `release abandons our audio and does not touch the global route`() {
        assertFalse(HandsFreeAudioPolicy.changesGlobalRoute)
        assertEquals(PlaybackUsage.AssistantSpeech, HandsFreeAudioPolicy.playbackUsage())
        assertEquals(CaptureSource.VoiceRecognition, HandsFreeAudioPolicy.captureSource())
        assertTrue(
            HandsFreeAudioPolicy.forbiddenMutations().intersect(HandsFreeAudioPolicy.releaseMutations().toSet()).isEmpty(),
        )
        assertTrue(
            HandsFreeAudioPolicy.forbiddenMutations().intersect(HandsFreeAudioPolicy.engageMutations().toSet()).isEmpty(),
        )
        val port = RecordingPort()
        HandsFreeAudioPolicy.applyRelease(port)
        assertEquals(listOf("abandonFocus", "releasePlayback", "releaseCapture"), port.calls)
    }

    @Test fun `engage only requests focus`() {
        val granted = RecordingPort()
        assertTrue(HandsFreeAudioPolicy.applyEngage(granted))
        assertEquals(listOf("requestFocus"), granted.calls)
        val denied = RecordingPort(grant = false)
        assertFalse(HandsFreeAudioPolicy.applyEngage(denied))
        assertEquals(listOf("requestFocus"), denied.calls)
    }

    @Test fun `stop tells the user before it closes the socket`() {
        assertEquals(
            listOf(
                StopStep.InvalidateCallbacks,
                StopStep.DismissNotification,
                StopStep.InterruptPlayback,
                StopStep.CancelWork,
                StopStep.ReleaseAudio,
                StopStep.CloseSocket,
            ),
            HandsFreeStopOrder.steps,
        )
    }

    @Test fun `one generation owns the mic and reconnect does not open another`() {
        val gate = HandsFreeSessionGate()
        val gen = gate.tryStart()!!
        assertNull(gate.tryStart())
        assertFalse(gate.isForegroundMarked(gen))
        assertEquals(MicClaim.Closed, gate.claimMic(gen))
        assertEquals(0, gate.micOpenCount())
        assertTrue(gate.markForeground(gen))
        assertTrue(gate.isForegroundMarked(gen))
        assertEquals(MicClaim.Opened, gate.claimMic(gen))
        assertEquals(MicClaim.AlreadyHeld, gate.claimMic(gen))
        assertEquals(Reconnect.KeepExistingMic, gate.onReconnect(gen))
        assertEquals(1, gate.micOpenCount())
        assertEquals(1, gate.peakConcurrentMics())
        assertEquals(ListenerClaim.Opened, gate.acquireListener(gen, ListenerSlot.Screenshot))
        assertEquals(ListenerClaim.AlreadyHeld, gate.acquireListener(gen, ListenerSlot.Screenshot))
        assertEquals(1, gate.listenerOpenCount(ListenerSlot.Screenshot))
        var ran = false
        assertTrue(gate.dispatch(gen) { ran = true })
        assertTrue(ran)
        assertTrue(gate.beginStop(gen))
        assertFalse(gate.beginStop(gen))
        assertFalse(gate.markForeground(gen))
        assertFalse(gate.isForegroundMarked(gen))
        assertFalse(gate.acceptCallback(gen))
        ran = false
        assertFalse(gate.dispatch(gen) { ran = true })
        assertFalse(ran)
        assertEquals(MicClaim.Closed, gate.claimMic(gen))
        assertEquals(ListenerClaim.Closed, gate.acquireListener(gen, ListenerSlot.Screenshot))
        assertEquals(Reconnect.Abort, gate.onReconnect(gen))
        val next = gate.tryStart()!!
        assertEquals(MicClaim.Closed, gate.claimMic(next))
        assertTrue(gate.markForeground(next))
        assertEquals(MicClaim.Busy, gate.claimMic(next))
        assertEquals(1, gate.micHolders())
        assertTrue(gate.releaseMic(gen))
        assertEquals(0, gate.micHolders())
        assertEquals(MicClaim.Opened, gate.claimMic(next))
        assertEquals(1, gate.micHolders())
        assertEquals(1, gate.peakConcurrentMics())
        assertEquals(2, gate.micOpenCount())
    }

    @Test fun `a lock or a call closes capture and a missing foreground service never opens it`() {
        assertEquals(HandsFreeReaction.Continue, HandsFreeGuardPolicy.onKeyguard(false))
        assertEquals(HandsFreeReaction.Stop, HandsFreeGuardPolicy.onKeyguard(true))
        assertTrue(HandsFreeGuardPolicy.captureAllowed(HandsFreeMode.Normal))
        for (mode in HandsFreeMode.entries) {
            if (mode == HandsFreeMode.Normal) continue
            assertFalse(mode.name, HandsFreeGuardPolicy.captureAllowed(mode))
        }
        assertEquals(MicPermit.AwaitForeground, micPermit(false, false, HandsFreeCall.Idle, HandsFreeMode.Normal))
        assertEquals(MicPermit.Open, micPermit(true, false, HandsFreeCall.Idle, HandsFreeMode.Normal))
        assertEquals(DenyCode.KeyguardLocked, (micPermit(true, true, HandsFreeCall.Idle, HandsFreeMode.Normal) as MicPermit.Stop).code)
        assertEquals(DenyCode.PhoneCall, (micPermit(true, false, HandsFreeCall.Ringing, HandsFreeMode.Normal) as MicPermit.Stop).code)
        assertEquals(DenyCode.PhoneCall, (micPermit(true, false, HandsFreeCall.Idle, HandsFreeMode.InCall) as MicPermit.Stop).code)
        assertEquals(DenyCode.AudioBusy, (micPermit(true, false, HandsFreeCall.Idle, HandsFreeMode.Other) as MicPermit.Stop).code)
        assertEquals(DenyCode.KeyguardLocked, sessionInterrupt(true, HandsFreeCall.OffHook, HandsFreeMode.InCall))
        assertNull(sessionInterrupt(false, HandsFreeCall.Idle, HandsFreeMode.Normal))
    }

    @Test fun `offline keeps typing and does not open hands-free`() {
        val decision = deny(ready(online = false, micGranted = false))
        assertEquals(DenyCode.Offline, decision.code)
        assertEquals(HandsFreeStartPolicy.MSG_OFFLINE, decision.message)
        assertTrue(decision.message.contains("type"))
        assertEquals(DenyCode.MissingApiKey, deny(ready(hasApiKey = false, online = false)).code)
        assertEquals(HandsFreeStartDecision.Allow, HandsFreeStartPolicy.decide(ready(online = true)))
    }

    @Test fun `stop of a session that never started does nothing`() {
        val gate = HandsFreeSessionGate()
        assertFalse(gate.beginStop(0))
        assertFalse(gate.acceptCallback(0))
    }

    @Test fun `sensitive external actions are not offered or run`() {
        for (name in listOf("call", "call_contact", "send_sms", "reply_in_chat", "add_auto_reply")) {
            assertTrue(name, HandsFreeActionPolicy.isSensitiveExternal(name))
            assertFalse(name, HandsFreeActionPolicy.mayExecute(name))
            assertFalse(name, name in HandsFreeActionPolicy.exposedNames())
        }
        for (name in listOf("open_app", "flashlight", "set_alarm", "web_search", "look_at_screen", "read_sms", "open_url")) {
            assertTrue(name, HandsFreeActionPolicy.mayExecute(name))
        }
        assertTrue(HandsFreeActionPolicy.mayExecute("screen"))
        assertTrue(HandsFreeActionPolicy.mayExecute("operate_phone"))
        assertFalse(HandsFreeActionPolicy.mayExecute("shell_exec"))
        assertEquals(
            HandsFreeActionPolicy.SENSITIVE_REFUSED,
            HandsFreeActionPolicy.refusal("send_sms"),
        )
        assertEquals(
            "Refused: shell_exec isn't available in hands-free.",
            HandsFreeActionPolicy.refusal("shell_exec"),
        )
        assertTrue(HandsFreeActionPolicy.exposedNames().intersect(HandsFreeActionPolicy.sensitiveExternal).isEmpty())
    }

    @Test fun `the model cannot approve a sensitive or final action`() {
        assertTrue(approve("call", Risk.Act, model = true, user = false, final = false) is Admit.Refuse)
        assertTrue(approve("send_sms", Risk.Act, model = false, user = false, final = false) is Admit.Refuse)
        assertTrue(approve("call", Risk.Act, model = true, user = true, final = false) is Admit.Allow)
        assertTrue(approve("screen", Risk.Act, model = true, user = false, final = true) is Admit.Refuse)
        assertEquals(
            HandsFreeActionPolicy.MODEL_CANNOT_APPROVE,
            (approve("screen", Risk.Act, model = true, user = false, final = true) as Admit.Refuse).reason,
        )
        assertTrue(approve("screen", Risk.Act, model = true, user = true, final = true) is Admit.Allow)
        assertTrue(approve("screen", Risk.Act, model = false, user = true, final = true) is Admit.Decline)
        assertTrue(approve("flashlight", Risk.Act, model = true, user = false, final = false) is Admit.Allow)
        assertTrue(approve("flashlight", Risk.Act, model = false, user = false, final = false) is Admit.Decline)
        assertTrue(approve("open_url", Risk.Handoff, model = true, user = false, final = false) is Admit.Allow)
        assertTrue(approve("read_sms", Risk.Read, model = true, user = false, final = true) is Admit.Refuse)
    }

    private fun approve(name: String, risk: Risk, model: Boolean, user: Boolean, final: Boolean) =
        HandsFreeActionPolicy.admitApproval(name, risk, model, user, final)

    private fun deny(facts: HandsFreeStartFacts) = HandsFreeStartPolicy.decide(facts) as HandsFreeStartDecision.Deny

    private fun ready(
        trigger: HandsFreeTrigger = HandsFreeTrigger.UserGesture,
        keyguardLocked: Boolean = false,
        call: HandsFreeCall = HandsFreeCall.Idle,
        mode: HandsFreeMode = HandsFreeMode.Normal,
        aiEnabled: Boolean = true,
        hasApiKey: Boolean = true,
        micGranted: Boolean = true,
        overBudget: Boolean = false,
        budgetCapUsd: Double = 0.0,
        online: Boolean = true,
    ) = HandsFreeStartFacts(
        trigger, keyguardLocked, call, mode, aiEnabled, hasApiKey, micGranted, overBudget, budgetCapUsd, online,
    )

    private class RecordingPort(private val grant: Boolean = true) : HandsFreeAudioPort {
        val calls = mutableListOf<String>()
        override fun requestFocus(): Boolean { calls += "requestFocus"; return grant }
        override fun abandonFocus() { calls += "abandonFocus" }
        override fun releasePlayback() { calls += "releasePlayback" }
        override fun releaseCapture() { calls += "releaseCapture" }
        override fun setGlobalMode() { calls += "setGlobalMode" }
        override fun setCommunicationDevice() { calls += "setCommunicationDevice" }
        override fun clearCommunicationDevice() { calls += "clearCommunicationDevice" }
        override fun restorePreviousMode() { calls += "restorePreviousMode" }
    }
}
