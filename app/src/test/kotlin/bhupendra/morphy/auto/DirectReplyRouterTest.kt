package bhupendra.morphy.auto

import bhupendra.morphy.core.agent.Agent
import bhupendra.morphy.core.agent.Autonomy
import bhupendra.morphy.core.agent.Gatekeeper
import bhupendra.morphy.core.agent.ToolRegistry
import bhupendra.morphy.core.intents.DirectBlockReason
import bhupendra.morphy.core.intents.DirectReplyResolution
import bhupendra.morphy.core.intents.DirectSendDispatch
import bhupendra.morphy.core.intents.MessageStatuses
import bhupendra.morphy.core.intents.ReplyChatTarget
import bhupendra.morphy.core.llm.LlmEvent
import bhupendra.morphy.core.llm.LlmProvider
import bhupendra.morphy.core.llm.LlmRequest
import bhupendra.morphy.core.llm.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectReplyRouterTest {

    private data class FakeAction(val id: String)

    @Test fun `unique exact match submits full message and triggers onSubmitted`() = runBlocking {
        val dispatched = mutableListOf<Triple<ReplyChatTarget, FakeAction, String>>()
        val submitted = mutableListOf<Pair<String, String>>()
        val router = DirectReplyRouter<FakeAction>(
            dispatch = { target, action, text ->
                dispatched += Triple(target, action, text)
                DirectSendDispatch.Submitted
            },
            onSubmitted = { target, text -> submitted += target.threadKey to text },
        )
        router.remember("com.whatsapp/Alex", "Alex", "WhatsApp", FakeAction("a1"))
        val tool = ReplyInChatTool(routerRef = { router }, dispatcher = Dispatchers.Unconfined, marker = Unit)

        val out = tool.run(buildJsonObject {
            put("to", "Alex")
            put("channel", "WhatsApp")
            put("text", "Hi Alex, how are you doing?")
        })

        assertEquals(MessageStatuses.SUBMITTED, out.messageStatus)
        assertTrue(out.result.contains("unverified"))
        assertEquals(1, dispatched.size)
        assertEquals("Hi Alex, how are you doing?", dispatched.single().third)
        assertEquals(listOf("com.whatsapp/Alex" to "Hi Alex, how are you doing?"), submitted)
    }

    @Test fun `ambiguous recipient across channels is blocked without dispatch`() = runBlocking {
        var dispatchCalls = 0
        val router = DirectReplyRouter<FakeAction>(
            dispatch = { _, _, _ -> dispatchCalls++; DirectSendDispatch.Submitted },
        )
        router.remember("com.whatsapp/Alex", "Alex", "WhatsApp", FakeAction("wa"))
        router.remember("com.google.android.apps.messaging/Alex", "Alex", "Messages", FakeAction("sms"))
        val tool = ReplyInChatTool(routerRef = { router }, dispatcher = Dispatchers.Unconfined, marker = Unit)

        val out = tool.run(buildJsonObject {
            put("to", "Alex")
            put("text", "Hi Alex, how are you doing?")
        })

        assertEquals(MessageStatuses.BLOCKED, out.messageStatus)
        assertEquals(0, dispatchCalls)
        assertTrue(out.result.contains("WhatsApp"))
        assertTrue(out.result.contains("Messages"))
    }

    @Test fun `requested channel mismatch blocks instead of substituting SMS or another app`() = runBlocking {
        var dispatchCalls = 0
        val router = DirectReplyRouter<FakeAction>(
            dispatch = { _, _, _ -> dispatchCalls++; DirectSendDispatch.Submitted },
        )
        router.remember("com.google.android.apps.messaging/Alex", "Alex", "Messages", FakeAction("sms"))
        val tool = ReplyInChatTool(routerRef = { router }, dispatcher = Dispatchers.Unconfined, marker = Unit)

        val out = tool.run(buildJsonObject {
            put("to", "Alex")
            put("channel", "WhatsApp")
            put("text", "Hi Alex, how are you doing?")
        })

        assertEquals(MessageStatuses.BLOCKED, out.messageStatus)
        assertEquals(0, dispatchCalls)
        assertTrue(out.result.contains("Do not substitute"))
    }

    @Test fun `expired notification and unexpected failure report blocked and unknown`() = runBlocking {
        var nextResult: DirectSendDispatch = DirectSendDispatch.Blocked("the notification reply expired before sending")
        var submittedCount = 0
        val router = DirectReplyRouter<FakeAction>(
            dispatch = { _, _, _ -> nextResult },
            onSubmitted = { _, _ -> submittedCount++ },
        )
        router.remember("com.whatsapp/Alex", "Alex", "WhatsApp", FakeAction("wa"))
        val tool = ReplyInChatTool(routerRef = { router }, dispatcher = Dispatchers.Unconfined, marker = Unit)

        val expired = tool.run(buildJsonObject {
            put("to", "Alex")
            put("text", "Hi Alex")
        })
        assertEquals(MessageStatuses.BLOCKED, expired.messageStatus)
        assertEquals(0, submittedCount)

        nextResult = DirectSendDispatch.Uncertain("reply submission failed (RemoteException)")
        val uncertain = tool.run(buildJsonObject {
            put("to", "Alex")
            put("text", "Hi Alex")
        })
        assertEquals(MessageStatuses.UNKNOWN, uncertain.messageStatus)
        assertEquals(0, submittedCount)
        assertTrue(uncertain.result.contains("Check the chat before retrying"))
    }

    @Test fun `missing recipient or text returns blocked`() = runBlocking {
        val router = DirectReplyRouter<FakeAction>(dispatch = { _, _, _ -> DirectSendDispatch.Submitted })
        val tool = ReplyInChatTool(routerRef = { router }, dispatcher = Dispatchers.Unconfined, marker = Unit)

        assertEquals(MessageStatuses.BLOCKED, tool.run(buildJsonObject { put("text", "Hi") }).messageStatus)
        assertEquals(MessageStatuses.BLOCKED, tool.run(buildJsonObject { put("to", "Alex") }).messageStatus)
    }

    @Test fun `eviction keeps actions and replyable list bounded and synchronized`() {
        var now = 1L
        val router = DirectReplyRouter<FakeAction>(
            dispatch = { _, _, _ -> DirectSendDispatch.Submitted },
            clock = { now++ },
            maxChats = 2,
        )
        router.remember("pkg/A", "A", "WhatsApp", FakeAction("1"))
        router.remember("pkg/B", "B", "WhatsApp", FakeAction("2"))
        router.remember("pkg/C", "C", "WhatsApp", FakeAction("3"))

        assertEquals(listOf("pkg/C", "pkg/B"), router.replyable().map { it.first })
        assertEquals(MessageStatuses.BLOCKED, router.replyTo("A", "Hi").messageStatus)
    }

    @Test fun sameNameProfilesAndRevocation() {
        val router = DirectReplyRouter<FakeAction>(dispatch = { _, _, _ -> error("unsafe dispatch") })
        val one = "com.whatsapp/0/chat/Alex"
        val two = "com.whatsapp/10/chat/Alex"
        for (key in listOf(one, two)) router.remember(key, "Alex", "WhatsApp", FakeAction(key))
        assertEquals(MessageStatuses.BLOCKED, router.replyTo("Alex", "hello", "WhatsApp").messageStatus)
        router.retain(setOf(one))
        router.remember(one, "Alex", "WhatsApp", null)
        assertTrue(router.replyable().isEmpty())
        assertEquals(MessageStatuses.BLOCKED, router.replyTo("Alex", "hello", "WhatsApp").messageStatus)
    }

    @Test fun `preflight detects unready action and multi-profile ambiguity before prompting or dispatching`() = runBlocking {
        var dispatches = 0
        val router = DirectReplyRouter<FakeAction>(
            dispatch = { _, _, _ -> dispatches++; DirectSendDispatch.Submitted },
            isActionReady = { it.id != "unready" },
        )
        router.remember("com.whatsapp/0/chat/Jalaj", "Jalaj", "WhatsApp", FakeAction("unready"), profile = "personal")
        val tool = ReplyInChatTool(routerRef = { router }, dispatcher = Dispatchers.Unconfined, marker = Unit)

        // Preflight catches unready action before Agent prompts sendApprover
        val preflight = tool.preflight(buildJsonObject {
            put("to", "Jalaj")
            put("channel", "WhatsApp")
            put("text", "How are you doing?")
        })
        assertTrue(!preflight.available)
        assertTrue(preflight.unavailableForTurn)

        var prompts = 0
        val agent = Agent(
            tools = ToolRegistry(listOf(tool)),
            systemPrompt = { "sys" },
            autonomy = { Autonomy.Careful },
            sendApprover = Gatekeeper { _, a -> prompts++; a },
        )
        val p = object : LlmProvider {
            override val id = "s"
            private val q = ArrayDeque(listOf(
                LlmEvent.Completed("", listOf(ToolCall("1", "reply_in_chat", """{"to":"Jalaj","channel":"WhatsApp","text":"How are you doing?"}"""))),
                LlmEvent.Completed("", listOf(ToolCall("2", "reply_in_chat", """{"to":"Jalaj","channel":"WhatsApp","text":"How are you doing?"}"""))),
                LlmEvent.Completed("Notification reply is unavailable.", emptyList()),
            ))
            override fun stream(request: LlmRequest): Flow<LlmEvent> = flow { emit(q.removeFirst()) }
        }
        agent.run(p, "In WhatsApp, reply to Jalaj and ask him how he is doing").toList()
        assertEquals(0, prompts)
        assertEquals(0, dispatches)

        // Multi-profile ambiguity blocks without profile, and resolves when profile/account is given
        router.remember("com.whatsapp/0/chat/Jalaj", "Jalaj", "WhatsApp", FakeAction("ready-personal"), profile = "personal")
        router.remember("com.whatsapp/10/chat/Jalaj", "Jalaj", "WhatsApp", FakeAction("ready-work"), profile = "work")
        val amb = router.preflight("Jalaj", "How are you doing?", channel = "WhatsApp")
        assertTrue(amb is DirectReplyResolution.Blocked && amb.code == DirectBlockReason.AmbiguousThread)
        val workOnly = router.preflight("Jalaj", "How are you doing?", channel = "WhatsApp", account = "work")
        assertTrue(workOnly is DirectReplyResolution.Resolved && workOnly.target.profile == "work")
    }
}
