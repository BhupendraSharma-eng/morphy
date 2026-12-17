package bhupendra.morphy.core.intents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectMessagingTest {

    private val alexWhatsapp = ReplyChatTarget(
        threadKey = "com.whatsapp/Alex",
        conversation = "Alex",
        app = "WhatsApp",
        packageName = "com.whatsapp",
        seenAt = 200L,
    )
    private val alexSms = ReplyChatTarget(
        threadKey = "com.google.android.apps.messaging/Alex",
        conversation = "Alex",
        app = "Messages",
        packageName = "com.google.android.apps.messaging",
        seenAt = 100L,
    )
    private val alexWork = ReplyChatTarget(
        threadKey = "com.whatsapp#work/Alex",
        conversation = "Alex",
        app = "WhatsApp",
        packageName = "com.whatsapp",
        seenAt = 300L,
    )
    private val samOffice = ReplyChatTarget(
        threadKey = "org.telegram.messenger/Sam Office",
        conversation = "Sam Office",
        app = "Telegram",
        packageName = "org.telegram.messenger",
        seenAt = 150L,
    )

    @Test fun `requires exact recipient match and never guesses partial or substring`() {
        val partial = resolveDirectReplyTarget(
            to = "Sam",
            channel = null,
            threadKey = null,
            text = "Hi Sam, how are you doing?",
            targets = listOf(samOffice),
        )
        assertTrue(partial is DirectReplyResolution.Blocked)
        val blocked = partial as DirectReplyResolution.Blocked
        assertEquals(DirectBlockReason.NoMatch, blocked.code)
        assertTrue(blocked.reason.contains("Sam Office (Telegram)"))
        assertTrue(blocked.reason.contains("Nothing was sent"))
    }

    @Test fun `ambiguous channel refuses without picking newest or substituting SMS`() {
        val ambiguous = resolveDirectReplyTarget(
            to = "Alex",
            channel = null,
            threadKey = null,
            text = "Hi Alex, how are you doing?",
            targets = listOf(alexWhatsapp, alexSms),
        )
        assertTrue(ambiguous is DirectReplyResolution.Blocked)
        val blocked = ambiguous as DirectReplyResolution.Blocked
        assertEquals(DirectBlockReason.AmbiguousChannel, blocked.code)
        assertTrue(blocked.reason.contains("WhatsApp"))
        assertTrue(blocked.reason.contains("Messages"))
    }

    @Test fun `explicit channel selects exact channel and refuses mismatched channel without SMS substitution`() {
        val ok = resolveDirectReplyTarget(
            to = "Alex",
            channel = "WhatsApp",
            threadKey = null,
            text = "Hi Alex, how are you doing?",
            targets = listOf(alexWhatsapp, alexSms),
        )
        assertEquals(DirectReplyResolution.Resolved(alexWhatsapp), ok)

        val smsByAlias = resolveDirectReplyTarget(
            to = "Alex",
            channel = "SMS",
            threadKey = null,
            text = "Hi Alex, how are you doing?",
            targets = listOf(alexWhatsapp, alexSms),
        )
        assertEquals(DirectReplyResolution.Resolved(alexSms), smsByAlias)

        val mismatch = resolveDirectReplyTarget(
            to = "Alex",
            channel = "WhatsApp",
            threadKey = null,
            text = "Hi Alex, how are you doing?",
            targets = listOf(alexSms),
        )
        assertTrue(mismatch is DirectReplyResolution.Blocked)
        val blocked = mismatch as DirectReplyResolution.Blocked
        assertEquals(DirectBlockReason.ChannelMismatch, blocked.code)
        assertTrue(blocked.reason.contains("Do not substitute another channel"))
    }

    @Test fun `duplicate same-app threads are ambiguous until threadKey disambiguates`() {
        val ambiguous = resolveDirectReplyTarget(
            to = "Alex",
            channel = "WhatsApp",
            threadKey = null,
            text = "Hi Alex, how are you doing?",
            targets = listOf(alexWhatsapp, alexWork),
        )
        assertTrue(ambiguous is DirectReplyResolution.Blocked)
        assertEquals(DirectBlockReason.AmbiguousThread, (ambiguous as DirectReplyResolution.Blocked).code)

        val byThread = resolveDirectReplyTarget(
            to = "Alex",
            channel = "WhatsApp",
            threadKey = "com.whatsapp#work/Alex",
            text = "Hi Alex, how are you doing?",
            targets = listOf(alexWhatsapp, alexWork),
        )
        assertEquals(DirectReplyResolution.Resolved(alexWork), byThread)
    }

    @Test fun `reply outcome distinguishes submitted, blocked, and uncertain`() {
        val submitted = formatDirectReplyOutcome(alexWhatsapp, DirectSendDispatch.Submitted)
        assertEquals(MessageStatuses.SUBMITTED, submitted.messageStatus)
        assertTrue(submitted.text.contains("unverified"))
        assertFalse(submitted.text.contains("Delivered"))

        val blocked = formatDirectReplyOutcome(alexWhatsapp, DirectSendDispatch.Blocked("notification expired"))
        assertEquals(MessageStatuses.BLOCKED, blocked.messageStatus)
        assertTrue(blocked.text.contains("not sent"))

        val uncertain = formatDirectReplyOutcome(alexWhatsapp, DirectSendDispatch.Uncertain("binder error"))
        assertEquals(MessageStatuses.UNKNOWN, uncertain.messageStatus)
        assertTrue(uncertain.text.contains("uncertain"))
        assertTrue(uncertain.text.contains("before retrying"))
    }

    @Test fun `sms channel validation and compose validation block non-sms substitution`() {
        assertEquals(SmsChannelValidation.Allowed, validateSmsChannel(null))
        assertEquals(SmsChannelValidation.Allowed, validateSmsChannel("SMS"))
        assertEquals(SmsChannelValidation.Allowed, validateSmsChannel("text"))
        assertTrue(validateSmsChannel("WhatsApp") is SmsChannelValidation.Blocked)
        assertTrue(validateSmsChannel("Telegram") is SmsChannelValidation.Blocked)
        assertTrue(validateSmsChannel("chat") is SmsChannelValidation.Blocked)

        assertTrue(validateComposeSms("Alex", "Hi Alex, how are you doing?") is ComposeSmsValidation.Blocked)
        assertTrue(validateComposeSms("5550101", "   ") is ComposeSmsValidation.Blocked)
        assertTrue(validateComposeSms("5550101", "Hi Alex, how are you doing?", "WhatsApp") is ComposeSmsValidation.Blocked)
        assertEquals(
            ComposeSmsValidation.Ready("5550101", "Hi Alex, how are you doing?"),
            validateComposeSms("555-0101", "  Hi Alex, how are you doing?  ", "sms"),
        )
    }

    @Test fun `sms outcome distinguishes sent, blocked, partial, and timeout unknown`() {
        val sent = classifySmsOutcome(
            "5550101",
            listOf(SmsPartReport(SmsPartStatus.SentOk), SmsPartReport(SmsPartStatus.SentOk)),
        )
        assertEquals(MessageStatuses.SENT, sent.messageStatus)
        assertTrue(sent.text.contains("delivery to the recipient's device is unconfirmed"))

        val radioOff = classifySmsOutcome(
            "5550101",
            listOf(SmsPartReport(SmsPartStatus.BlockedPreSend, "radio is off")),
        )
        assertEquals(MessageStatuses.BLOCKED, radioOff.messageStatus)
        assertTrue(radioOff.text.contains("not sent"))

        val timeout = classifySmsOutcome(
            "5550101",
            listOf(SmsPartReport(SmsPartStatus.TimedOut, "confirmation timed out")),
        )
        assertEquals(MessageStatuses.UNKNOWN, timeout.messageStatus)
        assertTrue(timeout.text.contains("timed out"))

        val partial = classifySmsOutcome(
            "5550101",
            listOf(SmsPartReport(SmsPartStatus.SentOk), SmsPartReport(SmsPartStatus.BlockedPreSend, "no cellular service")),
        )
        assertEquals(MessageStatuses.UNKNOWN, partial.messageStatus)
        assertTrue(partial.text.contains("1/2"))

        val genericFail = classifySmsOutcome(
            "5550101",
            listOf(SmsPartReport(SmsPartStatus.FailedUncertain, "carrier reported generic failure")),
        )
        assertEquals(MessageStatuses.UNKNOWN, genericFail.messageStatus)
        assertTrue(genericFail.text.contains("check Messages before retrying"))
    }
}
