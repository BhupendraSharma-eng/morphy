package bhupendra.morphy.operator

import bhupendra.morphy.agent.applyApprovalAnswer
import bhupendra.morphy.agent.buildApprovalSurface
import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.UserPrompter
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.operator.MessageStatus
import bhupendra.morphy.core.operator.MessagingGoal
import bhupendra.morphy.core.operator.OperatorResult
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.Surface
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietApprovalAndOutcomeTest {

    @Test fun `quiet approval updates explicit pending state and respects allow vs deny`() = runBlocking {
        val goal = MessagingGoal.parse("In WhatsApp, send Jalaj: Hi")
        val statuses = mutableListOf<String>()
        val surfaces = mutableListOf<Surface>()
        val allowUi = QuietApprovalUi(
            appLabel = "WhatsApp",
            goal = goal,
            prompter = UserPrompter { s ->
                surfaces += s
                JsonObject(emptyMap())
            },
            onStatus = { statuses += it },
        )
        assertTrue(allowUi.confirm("Send in WhatsApp to Jalaj: “Hi”?"))
        assertEquals(1, surfaces.size)
        assertEquals("Allow", surfaces.single().form?.submitLabel)
        assertEquals("Don't", surfaces.single().form?.cancelLabel)
        assertTrue(statuses.any { it.startsWith("Waiting for approval:") })
        assertTrue(statuses.last().startsWith("Approved"))

        val denyUi = QuietApprovalUi(
            appLabel = "WhatsApp",
            goal = goal,
            prompter = UserPrompter { null },
            onStatus = { statuses += it },
        )
        assertFalse(denyUi.confirm("Send in WhatsApp to Jalaj: “Hi”?"))
        assertEquals("Approval declined.", statuses.last())
    }

    @Test fun `quiet approval and choice fail closed when no user control is available`() = runBlocking {
        val statuses = mutableListOf<String>()
        val headless = QuietApprovalUi(
            appLabel = "WhatsApp",
            goal = null,
            prompter = null,
            onStatus = { statuses += it },
        )
        assertFalse(headless.confirm("Send?"))
        assertNull(headless.choose("Which Jalaj?", listOf("Jalaj A", "Jalaj B")))
        assertTrue(statuses.any { it.contains("no user control") })
    }

    @Test fun `quiet choice uses existing choice surface and returns picked option`() = runBlocking {
        val picked = QuietApprovalUi(
            appLabel = "WhatsApp",
            goal = null,
            prompter = UserPrompter { s ->
                val inp = s.blocks.filterIsInstance<Block.Input>().single()
                assertEquals(listOf("Jalaj A", "Jalaj B"), inp.options)
                JsonObject(mapOf("choice" to JsonPrimitive("Jalaj B")))
            },
        ).choose("Which Jalaj?", listOf("Jalaj A", "Jalaj B"))
        assertEquals("Jalaj B", picked)
    }

    @Test fun `ambiguous channel asks once and never infers SMS`() = runBlocking {
        val goal = MessagingGoal.parse("Send hi to Jalaj and ask him how he's doing.")!!
        val headless = resolveMessagingChannel(goal, listOf("Messages", "WhatsApp"), prompter = null)
        assertTrue(headless is ChannelResolution.NeedsClarification)
        assertTrue((headless as ChannelResolution.NeedsClarification).message.contains("never assume SMS"))

        val candidates = messagingChannelCandidates(listOf("Messages", "Calculator", "WhatsApp", "Telegram"))
        assertEquals(listOf("WhatsApp", "Telegram", "Messages"), candidates)

        var seenSurface: Surface? = null
        val chosen = resolveMessagingChannel(
            goal,
            listOf("Messages", "WhatsApp"),
            UserPrompter { s ->
                seenSurface = s
                JsonObject(mapOf("channel" to JsonPrimitive("WhatsApp")))
            },
        )
        assertEquals(ChannelResolution.Resolved("WhatsApp"), chosen)
        val input = seenSurface!!.blocks.filterIsInstance<Block.Input>().single()
        assertEquals("WhatsApp", input.options.first())

        val cancelled = resolveMessagingChannel(goal, listOf("Messages", "WhatsApp"), UserPrompter { null })
        assertTrue(cancelled is ChannelResolution.Cancelled)
    }

    @Test fun `messaging tool outcomes map sent, submitted, unknown, and blocked honestly`() {
        val sent = messagingToolOutcome(
            OperatorResult(true, "Sent to Jalaj: Hi", 4, sentSomething = true, messageStatus = MessageStatus.Sent),
            sendAttempted = true,
            isQuiet = true,
        )
        assertEquals("sent", sent.messageStatus)
        assertTrue(sent.result.contains("Verified"))

        val submitted = messagingToolOutcome(
            OperatorResult(false, "Send was tapped", 4, sentSomething = true, messageStatus = MessageStatus.Submitted),
            sendAttempted = true,
            isQuiet = false,
            where = " The user was left in the app on that screen.",
        )
        assertEquals("submitted", submitted.messageStatus)
        assertTrue(submitted.result.contains("Submitted"))

        val stoppedAfterSend = messagingToolOutcome(null, sendAttempted = true, isQuiet = true)
        assertEquals("unknown", stoppedAfterSend.messageStatus)

        val stoppedBeforeSend = messagingToolOutcome(null, sendAttempted = false, isQuiet = true)
        assertEquals("blocked", stoppedBeforeSend.messageStatus)
    }

    @Test fun `send approval surface separates intent from transport and preserves edits`() {
        val opSpec = ToolSpec("operate_phone", "Using your apps", schema { }, Risk.Act)
        val opArgs = buildJsonObject {
            put("task", "In WhatsApp, send Jalaj: How are you doing?")
            put("channel", "WhatsApp")
            put("recipient", "Jalaj")
            put("account", "personal")
            put("why_not_simpler", "notification unavailable")
            put("attention", "quiet")
        }
        val (surface, textKey) = buildApprovalSurface(opSpec, opArgs, sending = true)
        assertEquals("Okay to send?", surface.title)
        assertFalse(surface.title!!.contains("Using your apps"))
        val items = surface.blocks.filterIsInstance<Block.ListBlock>().single().items
        assertEquals(listOf("Recipient" to "Jalaj", "App" to "WhatsApp", "Account" to "personal"), items.map { it.title to it.subtitle })
        val input = surface.blocks.filterIsInstance<Block.Input>().single()
        assertEquals("How are you doing?", input.initial)
        assertEquals("message", textKey)

        val edited = applyApprovalAnswer(opArgs, buildJsonObject { put("text", "Hey Jalaj, how are things?") }, textKey)
        assertEquals("Hey Jalaj, how are things?", (edited["message"] as JsonPrimitive).content)
    }
}
