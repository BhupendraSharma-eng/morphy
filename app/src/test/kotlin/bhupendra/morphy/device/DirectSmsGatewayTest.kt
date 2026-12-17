package bhupendra.morphy.device

import bhupendra.morphy.core.intents.DirectMessageResult
import bhupendra.morphy.core.intents.MessageStatuses
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.Surface
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectSmsGatewayTest {

    private fun tools(
        permission: Boolean = true,
        composeOpens: Boolean = true,
        dispatch: SmsDispatch = SmsDispatch { to, _ ->
            DirectMessageResult(
                "Sent SMS to $to (accepted by your carrier; delivery to the recipient's device is unconfirmed).",
                MessageStatuses.SENT,
            )
        },
        sentLog: MutableList<Pair<String, String>> = mutableListOf(),
        draftLog: MutableList<Pair<String, String>> = mutableListOf(),
    ): DirectSmsTools = DirectSmsTools(
        hasSendSmsPermission = { permission },
        smsDispatch = SmsDispatch { to, text ->
            sentLog += to to text
            dispatch.send(to, text)
        },
        launchComposeSms = { to, text ->
            draftLog += to to text
            composeOpens
        },
        smsPermissionCard = {
            Surface(title = "Allow SMS", blocks = listOf(Block.Text("Grant SEND_SMS")))
        },
    )

    @Test fun `send_sms refuses non-SMS channel substitution and contact names`() = runBlocking {
        val sent = mutableListOf<Pair<String, String>>()
        val t = tools(sentLog = sent)

        val whatsapp = t.sendSms.run(buildJsonObject {
            put("to", "+15550101")
            put("text", "Hi Alex, how are you doing?")
            put("channel", "WhatsApp")
        })
        assertEquals(MessageStatuses.BLOCKED, whatsapp.messageStatus)
        assertTrue(whatsapp.result.contains("cannot substitute"))
        assertEquals(0, sent.size)

        val contactName = t.sendSms.run(buildJsonObject {
            put("to", "Alex")
            put("text", "Hi Alex, how are you doing?")
        })
        assertEquals(MessageStatuses.BLOCKED, contactName.messageStatus)
        assertEquals(0, sent.size)
    }

    @Test fun `send_sms missing permission is blocked with permission card`() = runBlocking {
        val sent = mutableListOf<Pair<String, String>>()
        val t = tools(permission = false, sentLog = sent)

        val out = t.sendSms.run(buildJsonObject {
            put("to", "555-0101")
            put("text", "Hi Alex, how are you doing?")
        })
        assertEquals(MessageStatuses.BLOCKED, out.messageStatus)
        assertNotNull(out.surface)
        assertEquals(0, sent.size)
    }

    @Test fun `send_sms preserves full message and propagates sent and unknown statuses`() = runBlocking {
        val sent = mutableListOf<Pair<String, String>>()
        val tOk = tools(sentLog = sent)
        val ok = tOk.sendSms.run(buildJsonObject {
            put("to", "+1 555-0101")
            put("text", "  Hi Alex, how are you doing?  ")
            put("channel", "sms")
        })
        assertEquals(MessageStatuses.SENT, ok.messageStatus)
        assertEquals(listOf("+15550101" to "Hi Alex, how are you doing?"), sent)

        val tTimeout = tools(dispatch = SmsDispatch { to, _ ->
            DirectMessageResult(
                "Submitted SMS to $to, but send confirmation timed out. Status is unknown; check Messages before retrying.",
                MessageStatuses.UNKNOWN,
            )
        })
        val unknown = tTimeout.sendSms.run(buildJsonObject {
            put("to", "5550101")
            put("text", "Hi Alex, how are you doing?")
        })
        assertEquals(MessageStatuses.UNKNOWN, unknown.messageStatus)
        assertTrue(unknown.result.contains("before retrying"))
    }

    @Test fun `compose_message opens draft without claiming sent and blocks invalid inputs`() = runBlocking {
        val drafts = mutableListOf<Pair<String, String>>()
        val t = tools(draftLog = drafts)

        val drafted = t.composeSms.run(buildJsonObject {
            put("to", "555-0199")
            put("text", "Hi Alex, how are you doing?")
        })
        assertNull(drafted.messageStatus)
        assertTrue(drafted.result.contains("Nothing has been sent"))
        assertEquals(listOf("5550199" to "Hi Alex, how are you doing?"), drafts)

        val wrongChannel = t.composeSms.run(buildJsonObject {
            put("to", "5550199")
            put("text", "Hi Alex")
            put("channel", "Telegram")
        })
        assertEquals(MessageStatuses.BLOCKED, wrongChannel.messageStatus)
        assertEquals(1, drafts.size)

        val noApp = tools(composeOpens = false).composeSms.run(buildJsonObject {
            put("to", "5550199")
            put("text", "Hi Alex")
        })
        assertEquals(MessageStatuses.BLOCKED, noApp.messageStatus)
        assertTrue(noApp.result.contains("Nothing was drafted or sent"))
    }
}
