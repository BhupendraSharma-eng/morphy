package bhupendra.morphy.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HabitSuggestionPolicyTest {

    @Test
    fun `rejects retry and conversational meta utterances`() {
        val rejected = listOf(
            "try again",
            "Try again!",
            "retry",
            "try again on whatsapp",
            "why did you stop",
            "Now divide that by 17",
            "yes",
            "WhatsApp",
            "go ahead",
            "cancel",
        )
        rejected.forEach { prompt ->
            assertFalse("Expected '$prompt' to be rejected", HabitSuggestionPolicy.isEligibleTaskHabit(prompt))
        }
    }

    @Test
    fun `rejects one-off messaging calling and destructive intents`() {
        val rejected = listOf(
            "Send hi to Jalaj on WhatsApp",
            "Reply to Jalaj and ask him how he's doing",
            "Text Mom I am on the way",
            "call fnp",
            "Uninstall FNP",
            "Delete old screenshots",
            "Email Alice the notes",
        )
        rejected.forEach { prompt ->
            assertFalse("Expected '$prompt' to be rejected", HabitSuggestionPolicy.isEligibleTaskHabit(prompt))
        }
    }

    @Test
    fun `allows safe repeatable local routines`() {
        val allowed = listOf(
            "torch",
            "timer 25 min",
            "alarm 7 am",
            "Plan my day",
            "What's the weather",
            "Play jazz",
        )
        allowed.forEach { prompt ->
            assertTrue("Expected '$prompt' to be allowed", HabitSuggestionPolicy.isEligibleTaskHabit(prompt))
        }
    }

    @Test
    fun `suppresses chip during post-execution cooldown and after dismissal`() {
        val t0 = 1_700_000_000_000L
        assertFalse(HabitSuggestionPolicy.isSuppressed(null, null, t0))

        // Immediately after completion -> suppressed
        assertTrue(HabitSuggestionPolicy.isSuppressed(t0, null, t0 + 1_000L))
        // Still inside cooldown -> suppressed
        assertTrue(HabitSuggestionPolicy.isSuppressed(t0, null, t0 + HabitSuggestionPolicy.COOLDOWN_MS - 1L))
        // After cooldown expires -> eligible again
        assertFalse(HabitSuggestionPolicy.isSuppressed(t0, null, t0 + HabitSuggestionPolicy.COOLDOWN_MS))

        // Dismissed -> suppressed until dismissedUntil
        val dismissedUntil = t0 + HabitSuggestionPolicy.DISMISS_MS
        assertTrue(HabitSuggestionPolicy.isSuppressed(null, dismissedUntil, t0 + 10_000L))
        assertFalse(HabitSuggestionPolicy.isSuppressed(null, dismissedUntil, dismissedUntil))
    }

    @Test
    fun `formats task chip label without retry glyph and truncates cleanly`() {
        assertEquals("Torch", HabitSuggestionPolicy.formatTaskChipLabel("torch"))
        val long = "check my upcoming calendar events today"
        val formatted = HabitSuggestionPolicy.formatTaskChipLabel(long)
        assertFalse(formatted.startsWith("↻"))
        assertTrue(formatted.endsWith("…"))
        assertTrue(formatted.length <= 24)
    }
}
