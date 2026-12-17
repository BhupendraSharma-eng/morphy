package bhupendra.morphy.core

import bhupendra.morphy.core.agent.Agent
import bhupendra.morphy.core.agent.AgentEvent
import bhupendra.morphy.core.agent.AskUserTool
import bhupendra.morphy.core.agent.Autonomy
import bhupendra.morphy.core.agent.FileMessageAttemptStore
import bhupendra.morphy.core.agent.Gatekeeper
import bhupendra.morphy.core.agent.InMemoryMessageAttemptStore
import bhupendra.morphy.core.agent.MessageDeliveryStatus
import bhupendra.morphy.core.agent.MessageGoal
import bhupendra.morphy.core.agent.MessageIntent
import bhupendra.morphy.core.agent.MessageStatus
import bhupendra.morphy.core.agent.RenderUiTool
import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolRegistry
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.ValidationResult
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.llm.LlmEvent
import bhupendra.morphy.core.llm.LlmProvider
import bhupendra.morphy.core.llm.LlmRequest
import bhupendra.morphy.core.llm.Msg
import bhupendra.morphy.core.llm.ToolCall
import bhupendra.morphy.core.surface.Block
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException

class MessagingAgentTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ScriptedStreamProvider(vararg steps: Pair<List<String>, LlmEvent.Completed>) : LlmProvider {
        override val id = "scripted"
        private val queue = ArrayDeque(steps.toList())
        val requests = mutableListOf<LlmRequest>()

        constructor(vararg completed: LlmEvent.Completed) : this(
            *completed.map { c ->
                val deltas = if (c.text.isNotEmpty()) listOf(c.text.take(4), c.text.drop(4)).filter { it.isNotEmpty() } else emptyList()
                deltas to c
            }.toTypedArray(),
        )

        override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
            requests += request
            val (deltas, done) = queue.removeFirst()
            for (d in deltas) emit(LlmEvent.TextDelta(d))
            emit(done)
        }
    }

    private fun tool(
        name: String,
        risk: Risk = Risk.Act,
        params: JsonObject = schema { string("to", "to"); string("text", "text") },
        onRun: suspend (JsonObject) -> ToolOutcome,
    ): Tool = object : Tool {
        override val spec = ToolSpec(name, name, params, risk)
        override suspend fun run(args: JsonObject): ToolOutcome = onRun(args)
    }

    @Test
    fun `structured goal parses paraphrases, compound Jalaj clauses, open, draft, and non-messaging`() {
        val jalaj = MessageGoal.parse("Send hi to Jalaj and ask him how he's doing.")
        assertEquals(MessageIntent.Send, jalaj.intent)
        assertEquals("Jalaj", jalaj.recipient)
        assertNull(jalaj.channel)
        assertEquals(2, jalaj.contentClauses.size)
        assertTrue(MessageGoal.requested("Send hi to Jalaj and ask him how he's doing."))

        val paraphrase = MessageGoal.parse("Can you please message Jalaj on WhatsApp, say hi and ask how he is doing?")
        assertEquals(MessageIntent.Send, paraphrase.intent)
        assertEquals("Jalaj", paraphrase.recipient)
        assertEquals("WhatsApp", paraphrase.channel)
        assertEquals(2, paraphrase.contentClauses.size)
        assertTrue(MessageGoal.requested("Can you please message Jalaj on WhatsApp, say hi and ask how he is doing?"))

        val draft = MessageGoal.parse("Draft an SMS to Jalaj saying hi and asking how he's doing")
        assertEquals(MessageIntent.Draft, draft.intent)
        assertEquals("Jalaj", draft.recipient)
        assertEquals("SMS", draft.channel)
        assertEquals(2, draft.contentClauses.size)
        assertFalse(MessageGoal.requested("Draft an SMS to Jalaj saying hi and asking how he's doing"))

        val open = MessageGoal.parse("Open Jalaj's chat")
        assertEquals(MessageIntent.Open, open.intent)
        assertEquals("Jalaj", open.recipient)
        assertFalse(MessageGoal.requested("Open Jalaj's chat"))

        assertEquals(MessageIntent.None, MessageGoal.parse("What is my battery percentage?").intent)
        assertEquals(MessageIntent.None, MessageGoal.parse("Tell me a joke").intent)
        assertEquals(MessageIntent.None, MessageGoal.parse("Read messages from Jalaj").intent)
        assertEquals(MessageIntent.None, MessageGoal.parse("Add an auto reply to tell Jalaj I'm driving").intent)
    }

    @Test
    fun `compound Jalaj draft validation accepts complete draft and rejects partial drafts`() {
        val goal = MessageGoal.parse("Send hi to Jalaj and ask him how he's doing.")
        assertTrue(MessageGoal.validateDraft(goal, "Hi Jalaj, how are you doing?") is ValidationResult.Valid)
        assertTrue(MessageGoal.validateDraft(goal, "Hi Jalaj") is ValidationResult.Invalid)
        assertTrue(MessageGoal.validateDraft(goal, "How are you doing?") is ValidationResult.Invalid)
        assertTrue(MessageGoal.validateDraft(goal, "") is ValidationResult.Invalid)
    }

    @Test
    fun `ambiguous channel blocks SMS fallback and carries goal across ask_user resolution`() = runTest {
        var smsCalls = 0
        var operatorCalls = 0
        var operatorTask: String? = null
        val sendSms = tool("send_sms") { smsCalls++; ToolOutcome("sent", messageStatus = MessageStatus.SUBMITTED) }
        val compose = tool("compose_message", Risk.Handoff) { smsCalls++; ToolOutcome("drafted") }
        val operate = tool(
            "operate_phone",
            params = schema { string("task", "task"); string("attention", "attention") },
        ) { args ->
            operatorCalls++
            operatorTask = (args["task"] as? JsonPrimitive)?.contentOrNull
            ToolOutcome("Send was tapped. Delivery is unverified.", messageStatus = MessageStatus.SUBMITTED)
        }
        val askUser = AskUserTool { JsonObject(mapOf("channel" to JsonPrimitive("WhatsApp"))) }

        val provider = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+919876543210","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "compose_message", """{"to":"+919876543210","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("3", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("4", "ask_user", """{"blocks":[{"type":"input","id":"channel","kind":"choice","label":"Channel","options":["WhatsApp","SMS"]}]}"""))),
            LlmEvent.Completed("", listOf(ToolCall("5", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("6", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("Submitted to Jalaj on WhatsApp, delivery unverified.", emptyList()),
        )

        val agent = Agent(ToolRegistry(listOf(sendSms, compose, operate, askUser)), { "sys" })
        val events = agent.run(provider, "Send hi to Jalaj and ask him how he's doing.").toList()

        assertEquals(0, smsCalls)
        assertEquals(1, operatorCalls)
        assertEquals("In WhatsApp, send Jalaj: Hi Jalaj, how are you doing?", operatorTask)
        assertTrue(events.any { it is AgentEvent.Reply && it.text.contains("Submitted", ignoreCase = true) })
    }

    @Test
    fun `multi-turn clarification carries recipient and clauses into follow-up turn`() = runTest {
        var sentCount = 0
        val operate = tool(
            "operate_phone",
            params = schema { string("task", "task") },
        ) {
            assertEquals(
                MessageGoal.parse("Send hi to Jalaj and ask him how he's doing.").goalKey,
                kotlin.coroutines.coroutineContext[bhupendra.morphy.core.agent.SendGoalContext]?.fingerprint,
            )
            sentCount++
            ToolOutcome("Observed outbound message in chat.", messageStatus = MessageStatus.SENT)
        }
        val agent = Agent(ToolRegistry(listOf(operate)), { "sys" })

        val turn1 = ScriptedStreamProvider(
            LlmEvent.Completed("Which channel should I use — WhatsApp or SMS?", emptyList()),
        )
        val events1 = agent.run(turn1, "Send hi to Jalaj and ask him how he's doing.").toList()
        assertEquals("Which channel should I use — WhatsApp or SMS?", events1.filterIsInstance<AgentEvent.Reply>().single().text)

        val turn2 = ScriptedStreamProvider(
            // Partial draft must still be blocked on turn 2!
            LlmEvent.Completed("", listOf(ToolCall("a", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj"}"""))),
            // Complete draft succeeds
            LlmEvent.Completed("", listOf(ToolCall("b", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("Sent to Jalaj on WhatsApp.", emptyList()),
        )
        val events2 = agent.run(turn2, "WhatsApp").toList()
        assertEquals(1, sentCount)
        val blockedResult = turn2.requests[1].messages.filterIsInstance<Msg.ToolResult>().first().content
        assertTrue(blockedResult.contains("Incomplete draft"))
        assertTrue(events2.any { it is AgentEvent.Reply && it.text.contains("Sent", ignoreCase = true) })
    }

    @Test
    fun `recipient ambiguity blocks send_sms until resolved via contact lookup and ask_user`() = runTest {
        var smsSentTo: String? = null
        val findContact = tool("find_contact", Risk.Read, schema { string("name", "name") }) {
            ToolOutcome("More than one contact is named “Jalaj”.\nJalaj Work: +911111111111\nJalaj Home: +912222222222")
        }
        val sendSms = tool("send_sms") { args ->
            smsSentTo = (args["to"] as? JsonPrimitive)?.contentOrNull
            ToolOutcome("Accepted", messageStatus = MessageStatus.SUBMITTED)
        }
        val askUser = AskUserTool { JsonObject(mapOf("choice" to JsonPrimitive("Jalaj Work (+911111111111)"))) }

        val p = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "find_contact", """{"name":"Jalaj"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "send_sms", """{"to":"+911111111111","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("3", "ask_user", """{"blocks":[{"type":"input","id":"choice","kind":"choice","label":"Which Jalaj?","options":["Jalaj Work (+911111111111)","Jalaj Home (+912222222222)"]}]}"""))),
            LlmEvent.Completed("", listOf(ToolCall("4", "send_sms", """{"to":"+919999999999","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("5", "send_sms", """{"to":"+911111111111","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("Submitted SMS, delivery unverified.", emptyList()),
        )

        val agent = Agent(ToolRegistry(listOf(findContact, sendSms, askUser)), { "sys" })
        agent.run(p, "Send an SMS to Jalaj saying hi and asking how he's doing").toList()

        assertEquals("+911111111111", smsSentTo)
    }

    @Test
    fun `autonomy policy gates sends on clean turns, handles quiet pending state, and stops on denial`() = runTest {
        var sends = 0
        val sendSms = tool("send_sms") { sends++; ToolOutcome("Sent", messageStatus = MessageStatus.SENT) }

        // 1. Careful mode denies -> no send, retry blocked
        var prompts = 0
        val denyAgent = Agent(
            tools = ToolRegistry(listOf(sendSms)),
            systemPrompt = { "sys" },
            autonomy = { Autonomy.Careful },
            sendApprover = Gatekeeper { _, _ -> prompts++; null },
        )
        val denyProvider = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+911111111111","text":"Hi"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "send_sms", """{"to":"+911111111111","text":"Hi"}"""))),
            LlmEvent.Completed("Sent!", emptyList()),
        )
        val denyEvents = denyAgent.run(denyProvider, "Send an SMS to +911111111111 saying hi").toList()
        assertEquals(1, prompts)
        assertEquals(0, sends)
        assertTrue(denyEvents.filterIsInstance<AgentEvent.Reply>().none { it.text.equals("Sent!", ignoreCase = true) })
        assertTrue(denyEvents.filterIsInstance<AgentEvent.Reply>().any { it.text.contains("Nothing was sent", ignoreCase = true) })

        // 2. Quiet session in Careful mode -> explicit pending approval state
        val quietAgent = Agent(
            tools = ToolRegistry(listOf(sendSms)),
            systemPrompt = { "sys" },
            autonomy = { Autonomy.Careful },
            quiet = { true },
        )
        val quietProvider = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+911111111111","text":"Hi"}"""))),
            LlmEvent.Completed("Sent!", emptyList()),
        )
        val quietEvents = quietAgent.run(quietProvider, "Send an SMS to +911111111111 saying hi").toList()
        assertEquals(0, sends)
        assertTrue(quietEvents.filterIsInstance<AgentEvent.Reply>().any { it.text.contains("Pending approval", ignoreCase = true) })
        assertTrue(quietEvents.filterIsInstance<AgentEvent.TextDelta>().none { it.text.contains("Sent!", ignoreCase = true) })
    }

    @Test
    fun `quiet failure cannot silently switch to visible screen`() = runTest {
        var visibleCalls = 0
        val operate = tool("operate_phone", params = schema { string("task", "task"); string("attention", "attention") }) { args ->
            val att = (args["attention"] as? JsonPrimitive)?.contentOrNull
            if (att == "visible") {
                visibleCalls++
                ToolOutcome("Sent", messageStatus = MessageStatus.SENT)
            } else {
                ToolOutcome("MorphyHost is not available (HOST_UNAVAILABLE)", messageStatus = MessageStatus.BLOCKED)
            }
        }
        val p = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj","attention":"quiet"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj","attention":"visible"}"""))),
            LlmEvent.Completed("Nothing was sent because quiet mode failed.", emptyList()),
        )
        val agent = Agent(ToolRegistry(listOf(operate)), { "sys" })
        agent.run(p, "In WhatsApp, send hi to Jalaj").toList()
        assertEquals(0, visibleCalls)
        val secondResult = p.requests[2].messages.filterIsInstance<Msg.ToolResult>().last().content
        assertTrue(secondResult.contains("never silently switch to the visible screen"))
    }

    @Test
    fun `duplicate attempts across backends and post-timeout restarts are gated until reconciled`() = runTest {
        val dir = tempFolder.newFolder("attempts")
        var replyCalls = 0
        var operateCalls = 0
        val replyInChat = tool("reply_in_chat") {
            replyCalls++
            ToolOutcome("Submitted via notification.", messageStatus = MessageStatus.SUBMITTED)
        }
        val operate = tool("operate_phone", params = schema { string("task", "task") }) {
            operateCalls++
            ToolOutcome("Sent", messageStatus = MessageStatus.SENT)
        }
        val agent1 = Agent(
            tools = ToolRegistry(listOf(replyInChat, operate)),
            systemPrompt = { "sys" },
            attemptStore = FileMessageAttemptStore(dir),
        )
        val p1 = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "reply_in_chat", """{"to":"Jalaj","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("Submitted to Jalaj on WhatsApp, delivery unverified.", emptyList()),
        )
        agent1.run(p1, "In WhatsApp, send hi to Jalaj and ask him how he's doing").toList()
        assertEquals(1, replyCalls)
        assertEquals(0, operateCalls)

        // Timeout on a new goal -> unknown outcome persists across restart and blocks blind retry
        var timeoutCalls = 0
        val flakySms = tool("send_sms") {
            timeoutCalls++
            if (timeoutCalls == 1) throw SocketTimeoutException("read timed out")
            ToolOutcome("Submitted", messageStatus = MessageStatus.SUBMITTED)
        }
        val goalText = "Send an SMS to +919876543210 saying hi"
        val agentTimeout = Agent(
            tools = ToolRegistry(listOf(flakySms)),
            systemPrompt = { "sys" },
            attemptStore = FileMessageAttemptStore(dir),
        )
        val pTimeout = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
            LlmEvent.Completed("Sent!", emptyList()),
        )
        val timeoutEvents = agentTimeout.run(pTimeout, goalText).toList()
        assertEquals(1, timeoutCalls)
        assertTrue(timeoutEvents.filterIsInstance<AgentEvent.Reply>().any { it.text.contains("unknown outcome", ignoreCase = true) })

        // Simulated restart with same store and no reconciliation approval -> still blocked
        val restartedBlocked = Agent(
            tools = ToolRegistry(listOf(flakySms)),
            systemPrompt = { "sys" },
            attemptStore = FileMessageAttemptStore(dir),
            reconcileAttempt = { false },
        )
        restartedBlocked.run(
            ScriptedStreamProvider(
                LlmEvent.Completed("", listOf(ToolCall("3", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
                LlmEvent.Completed("Please check the conversation before retrying.", emptyList()),
            ),
            goalText,
        ).toList()
        assertEquals(1, timeoutCalls)

        // Explicit reconciliation allows one retry
        val restartedReconciled = Agent(
            tools = ToolRegistry(listOf(flakySms)),
            systemPrompt = { "sys" },
            attemptStore = FileMessageAttemptStore(dir),
            reconcileAttempt = { it.status == MessageDeliveryStatus.Unknown },
        )
        restartedReconciled.run(
            ScriptedStreamProvider(
                LlmEvent.Completed("", listOf(ToolCall("4", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
                LlmEvent.Completed("Submitted, delivery unverified.", emptyList()),
            ),
            goalText,
        ).toList()
        assertEquals(2, timeoutCalls)
    }

    @Test
    fun `blocked pre-submit status allows fallback on same channel while keeping SMS blocked`() = runTest {
        var operateCalls = 0
        val replyInChat = tool("reply_in_chat") {
            ToolOutcome("No active notification for Jalaj", messageStatus = MessageStatus.BLOCKED)
        }
        val operate = tool("operate_phone", params = schema { string("task", "task") }) {
            operateCalls++
            ToolOutcome("Observed sent message in WhatsApp.", messageStatus = MessageStatus.SENT)
        }
        val agent = Agent(
            tools = ToolRegistry(listOf(replyInChat, operate)),
            systemPrompt = { "sys" },
            attemptStore = InMemoryMessageAttemptStore(),
        )
        val p = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "reply_in_chat", """{"to":"Jalaj","text":"Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("", listOf(ToolCall("2", "operate_phone", """{"task":"In WhatsApp, send Jalaj: Hi Jalaj, how are you doing?"}"""))),
            LlmEvent.Completed("Sent to Jalaj on WhatsApp.", emptyList()),
        )
        val events = agent.run(p, "In WhatsApp, send hi to Jalaj and ask him how he's doing").toList()
        assertEquals(1, operateCalls)
        assertTrue(events.any { it is AgentEvent.Reply && it.text == "Sent to Jalaj on WhatsApp." })
    }

    @Test
    fun `streamed and final replies and render_ui cards are strictly bounded to evidence`() = runTest {
        // Submitted must not stream or finish as Delivered
        val submitSms = tool("send_sms") { ToolOutcome("Handed to SIM", messageStatus = MessageStatus.SUBMITTED) }
        val pSub = ScriptedStreamProvider(
            listOf("Deli", "vered!") to LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
            listOf("Message ", "delivered to +919876543210!") to LlmEvent.Completed("Message delivered to +919876543210!", emptyList()),
        )
        val subEvents = Agent(ToolRegistry(listOf(submitSms)), { "sys" }).run(pSub, "Send an SMS to +919876543210 saying hi").toList()
        val streamedSub = subEvents.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text }
        val replySub = subEvents.filterIsInstance<AgentEvent.Reply>().last().text
        assertFalse(streamedSub.contains("Message delivered", ignoreCase = true))
        assertTrue(replySub.contains("Submitted", ignoreCase = true) && replySub.contains("not yet verified", ignoreCase = true))

        // Sent must not claim Delivered
        val sentTool = tool("send_sms") { ToolOutcome("Observed outbound message", messageStatus = MessageStatus.SENT) }
        val pSent = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
            LlmEvent.Completed("Delivered to +919876543210!", emptyList()),
        )
        val sentEvents = Agent(ToolRegistry(listOf(sentTool)), { "sys" }).run(pSent, "Send an SMS to +919876543210 saying hi").toList()
        val replySent = sentEvents.filterIsInstance<AgentEvent.Reply>().last().text
        assertTrue(replySent.contains("Sent to", ignoreCase = true))
        assertTrue(replySent.contains("not confirmed", ignoreCase = true))

        // render_ui surface claiming Sent before any send must be bounded
        val pCard = ScriptedStreamProvider(
            LlmEvent.Completed(
                "",
                listOf(ToolCall("1", "render_ui", """{"title":"Message Sent","blocks":[{"type":"text","text":"Sent hi to Jalaj!"}]}""")),
            ),
        )
        val cardEvents = Agent(ToolRegistry(listOf(RenderUiTool())), { "sys" }).run(pCard, "In WhatsApp, send hi to Jalaj").toList()
        val surface = cardEvents.filterIsInstance<AgentEvent.ShowSurface>().single().surface
        assertEquals("Not sent", surface.title)
        val blockText = (surface.blocks.first() as Block.Text).text
        assertTrue(blockText.contains("Nothing was sent", ignoreCase = true))
    }

    @Test fun untypedToolTextDoesNotProveDelivery() = runTest {
        val sms = tool("send_sms") { ToolOutcome("Delivered!") }
        val script = ScriptedStreamProvider(
            LlmEvent.Completed("", listOf(ToolCall("1", "send_sms", """{"to":"+919876543210","text":"hi"}"""))),
            LlmEvent.Completed("Delivered!", emptyList()),
        )
        val agent = Agent(ToolRegistry(listOf(sms)), { "sys" })
        val replies = agent.run(script, "Send an SMS to +919876543210 saying hi").toList()
        assertFalse(replies.filterIsInstance<AgentEvent.Reply>().last().text == "Delivered!")
        assertTrue(MessageGoal.validateRecipient(
            MessageGoal.parse("Send an SMS to +919876543210 saying hi"), "+449876543210"
        ) is ValidationResult.Invalid)
    }
}
