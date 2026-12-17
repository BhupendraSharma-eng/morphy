package bhupendra.morphy.core.continuity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeContinuityTest {
    @Test fun `home keeps the exact draft, hides the keyboard, and does not send or cancel`() {
        val typed = reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("  hello  ")).state
        val home = reduce(typed, ContinuityEvent.Home)
        assertEquals("", home.state.visibleDraft)
        assertEquals("  hello  ", home.state.book.text("a"))
        assertTrue(home.state.parked)
        assertTrue(home.effect.hideKeyboard)
        assertFalse(home.effect.submitDraft)
        assertFalse(home.effect.cancelRunningTask)
        assertEquals(KeyboardMotion.Hide, keyboardMotion(KeyboardMoment.Home))

        val again = reduce(home.state, ContinuityEvent.Home)
        assertEquals("  hello  ", again.state.book.text("a"))
        assertFalse(again.effect.submitDraft)
        assertFalse(again.effect.cancelRunningTask)
    }

    @Test fun `reopening restores the exact draft and does not submit or show the keyboard`() {
        val parked = reduce(
            reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("remind me at 7")).state,
            ContinuityEvent.Home,
        ).state
        val back = reduce(parked, ContinuityEvent.Reopen)
        assertEquals("remind me at 7", back.state.visibleDraft)
        assertFalse(back.state.parked)
        assertFalse(back.effect.submitDraft)
        assertFalse(back.effect.cancelRunningTask)
        assertTrue(back.effect.hideKeyboard)
        assertEquals(KeyboardMotion.Hide, keyboardMotion(KeyboardMoment.RestoreDraft))
        val offer = resumeOffer(parked, "Remind me", threadHasContent = true)
        assertEquals("remind me at 7", offer?.draft)
        assertEquals("a", offer?.conversationId)
    }

    @Test fun `typing on the calm launcher does not erase the stashed draft`() {
        val parked = reduce(
            reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("keep me")).state,
            ContinuityEvent.Home,
        ).state
        val typed = reduce(parked, ContinuityEvent.Edit("")).state
        assertEquals("keep me", typed.book.text("a"))
        assertEquals("keep me", reduce(typed, ContinuityEvent.Reopen).state.visibleDraft)
    }

    @Test fun `drafts stay with their conversation`() {
        var state = reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("alpha")).state
        state = reduce(state, ContinuityEvent.Resume("b")).state
        assertEquals("", state.visibleDraft)
        assertFalse(reduce(state, ContinuityEvent.Resume("b")).effect.submitDraft)
        state = reduce(state, ContinuityEvent.Edit("beta")).state
        state = reduce(state, ContinuityEvent.Resume("a")).state
        assertEquals("alpha", state.visibleDraft)
        state = reduce(state, ContinuityEvent.Resume("b")).state
        assertEquals("beta", state.visibleDraft)
        assertEquals(KeyboardMotion.Hide, keyboardMotion(KeyboardMoment.RestoreDraft))
    }

    @Test fun `manual clear forgets the draft and the next conversation does not inherit it`() {
        val typed = reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("draft")).state
        val parked = reduce(typed, ContinuityEvent.Home).state
        val cleared = reduce(parked, ContinuityEvent.ManualClear)
        assertEquals("", cleared.state.visibleDraft)
        assertEquals("", cleared.state.book.text("a"))
        assertFalse(cleared.state.parked)
        assertFalse(cleared.effect.cancelRunningTask)
        assertFalse(cleared.effect.submitDraft)
        assertTrue(cleared.effect.hideKeyboard)
        val fresh = reduce(cleared.state, ContinuityEvent.Adopt("b")).state
        assertEquals("b", fresh.activeId)
        assertEquals("", fresh.visibleDraft)
        assertEquals("", fresh.book.text("b"))
        assertEquals("", fresh.book.text("a"))
    }

    @Test fun `sending forgets the draft even if the thread was parked`() {
        val parked = reduce(
            reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("send me")).state,
            ContinuityEvent.Home,
        ).state
        val sent = reduce(parked, ContinuityEvent.Submitted)
        assertEquals("", sent.state.visibleDraft)
        assertEquals("", sent.state.book.text("a"))
        assertFalse(sent.state.parked)
        assertFalse(sent.effect.submitDraft)
        assertFalse(sent.effect.cancelRunningTask)
    }

    @Test fun `adopting an id keeps composer text and leaves a parked draft where it was`() {
        val typed = reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("keep")).state
        val moved = reduce(typed, ContinuityEvent.Adopt("b")).state
        assertEquals("b", moved.activeId)
        assertEquals("keep", moved.visibleDraft)
        assertEquals("keep", moved.book.text("b"))
        assertEquals("", moved.book.text("a"))

        val parked = reduce(reduce(Continuity(activeId = "a"), ContinuityEvent.Edit("stay")).state, ContinuityEvent.Home).state
        val ignored = reduce(parked, ContinuityEvent.Adopt("b")).state
        assertEquals("a", ignored.activeId)
        assertTrue(ignored.parked)
        assertEquals("stay", ignored.book.text("a"))
        assertEquals("", ignored.book.text("b"))
        assertFalse(reduce(parked, ContinuityEvent.Adopt("b")).effect.cancelRunningTask)
    }

    @Test fun `an unsaved draft follows the id once the conversation has one`() {
        val typed = reduce(Continuity(), ContinuityEvent.Edit("still here")).state
        val adopted = reduce(typed, ContinuityEvent.Adopt("real")).state
        assertEquals("real", adopted.activeId)
        assertEquals("still here", adopted.visibleDraft)
        assertEquals("still here", adopted.book.text("real"))
        assertEquals("", adopted.book.text(UNSAVED_CONVERSATION))
    }

    @Test fun `resume offer appears only while a parked thread or draft exists`() {
        val idle = Continuity(activeId = "a")
        assertNull(resumeOffer(idle, "Conversation", threadHasContent = false))
        val parkedEmpty = reduce(idle, ContinuityEvent.Home).state
        assertNull(resumeOffer(parkedEmpty, "Conversation", threadHasContent = false))
        assertEquals("Conversation", resumeOffer(parkedEmpty, "", threadHasContent = true)?.title)
        val withDraft = reduce(reduce(idle, ContinuityEvent.Edit("hi")).state, ContinuityEvent.Home).state
        assertEquals("hi", resumeOffer(withDraft, "Hi", threadHasContent = false)?.draft)
        assertNull(resumeOffer(reduce(withDraft, ContinuityEvent.Reopen).state, "Hi", threadHasContent = true))
    }

    @Test fun `leaving an app or settings hides the keyboard and never shows it`() {
        KeyboardMoment.entries.forEach { moment ->
            assertEquals(moment.name, KeyboardMotion.Hide, keyboardMotion(moment))
        }
        assertEquals(SettingsBack.ToList, settingsBack(SettingsLevel.Detail))
        assertEquals(SettingsBack.Dismiss, settingsBack(SettingsLevel.List))
    }

    @Test fun `granted rows show status and an unassigned assistant is explained without opening the mic`() {
        val granted = SenseFacts(
            notifications = true, contacts = true, microphone = true, usage = true,
            homeRoleHeld = true, assistantRoleAvailable = true, assistantRoleHeld = false,
        )
        val rows = senseRows(granted)
        assertTrue(rows.all { !it.opensMicrophone })
        assertEquals("Allowed", rows.first { it.kind == SenseKind.Contacts }.status)
        assertNull(rows.first { it.kind == SenseKind.Contacts }.action)
        assertEquals("Allowed", rows.first { it.kind == SenseKind.Microphone }.status)
        assertNull(rows.first { it.kind == SenseKind.Microphone }.action)
        val home = rows.first { it.kind == SenseKind.Home }
        assertEquals("Morphy is your home", home.status)
        assertNull(home.action)
        assertFalse(rows.any { it.action == SenseAction.RequestHome })
        val assistant = rows.first { it.kind == SenseKind.Assistant }
        assertEquals("Not assigned", assistant.status)
        assertEquals(SenseAction.ChooseAssistant, assistant.action)
        assertTrue(assistant.detail!!.contains("No assistant is assigned"))
        assertTrue(assistant.detail.contains("Tap the orb to dictate"))
        assertTrue(assistant.detail.contains("Hold the orb for a hands-free conversation"))
        assertTrue(assistant.detail.contains("does not turn the microphone on"))
        assertEquals("Home set · Assistant not assigned", permissionsSummary(granted))
    }

    @Test fun `missing access still offers a setup action and an assigned assistant does not`() {
        val missing = senseRows(SenseFacts(
            notifications = false, contacts = false, microphone = false, usage = false,
            homeRoleHeld = false, assistantRoleAvailable = true, assistantRoleHeld = true,
        ))
        assertEquals(SenseAction.AllowNotifications, missing.first { it.kind == SenseKind.Notifications }.action)
        assertEquals("Not allowed", missing.first { it.kind == SenseKind.Usage }.status)
        assertEquals(SenseAction.RequestHome, missing.first { it.kind == SenseKind.Home }.action)
        assertEquals("Not your home", missing.first { it.kind == SenseKind.Home }.status)
        val assistant = missing.first { it.kind == SenseKind.Assistant }
        assertEquals("Morphy is the assistant", assistant.status)
        assertNull(assistant.action)
        assertFalse(assistant.detail!!.contains("No assistant is assigned"))
        assertTrue(assistant.detail.contains("Tap the orb to dictate"))
        assertTrue(missing.all { !it.opensMicrophone })
        val unavailable = senseRows(SenseFacts(
            notifications = true, contacts = true, microphone = true, usage = true,
            homeRoleHeld = true, assistantRoleAvailable = false, assistantRoleHeld = false,
        )).first { it.kind == SenseKind.Assistant }
        assertEquals("Unavailable", unavailable.status)
        assertNull(unavailable.action)
        assertFalse(unavailable.detail!!.contains("No assistant is assigned"))
    }
}
