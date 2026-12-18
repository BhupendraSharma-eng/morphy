package bhupendra.morphy.core

import bhupendra.morphy.core.llm.LlmEvent
import bhupendra.morphy.core.llm.LlmProvider
import bhupendra.morphy.core.llm.LlmRequest
import bhupendra.morphy.core.llm.Msg
import bhupendra.morphy.core.llm.ToolCall
import bhupendra.morphy.core.operator.ChangeKind
import bhupendra.morphy.core.operator.FakeScreen
import bhupendra.morphy.core.operator.MessageStatus
import bhupendra.morphy.core.operator.OperatorLoop
import bhupendra.morphy.core.operator.OperatorUi
import bhupendra.morphy.core.operator.Screen
import bhupendra.morphy.core.operator.ScreenSnapshot
import bhupendra.morphy.core.operator.Target
import bhupendra.morphy.core.operator.UiAction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorTest {

    /** A tiny fake chat app. */
    private class FakePhone(
        var app: String = "Launcher",
        var contact: String = "Maa",
        var draft: String? = null,
    ) : Screen {
        val done = mutableListOf<String>()
        val sentMessages = mutableListOf<String>()
        private val targets get() = mapOf(
            1 to Target(1, contact),
            2 to Target(2, draft ?: "Message", false),
            3 to Target(3, "Send"),
            4 to Target(4, "PIN", isPassword = true),
            5 to Target(5, "Pay ₹639"),
        )
        override suspend fun observe(): ScreenSnapshot {
            val sb = StringBuilder()
            sb.append("[1] Row \"").append(contact).append("\"\n")
            sentMessages.forEachIndexed { idx, msg ->
                sb.append("[").append(10 + idx).append("] Text \"").append(msg).append("\"\n")
            }
            val fieldText = draft ?: "Message"
            val hint = if (draft != null) " (hint: Message)" else ""
            sb.append("[2] Field \"").append(fieldText).append("\"").append(hint).append(" {edit}\n")
            sb.append("[3] Button \"Send\"\n")
            sb.append("[4] Field \"PIN\" {password}")
            return ScreenSnapshot(app, sb.toString())
        }
        override fun target(id: Int) = targets[id]
        override suspend fun act(action: UiAction): String {
            done += action.toString()
            when (action) {
                is UiAction.OpenApp -> app = action.name
                is UiAction.Type -> if (action.id == 2) draft = action.text
                is UiAction.Tap -> if (action.id == 3 && !draft.isNullOrBlank()) {
                    sentMessages += draft!!
                    draft = null
                }
                else -> Unit
            }
            return "ok"
        }
    }

    private class Ui(val allow: Boolean) : OperatorUi {
        val asked = mutableListOf<String>()
        override suspend fun status(text: String) {}
        override suspend fun confirm(question: String): Boolean { asked += question; return allow }
        override suspend fun choose(question: String, options: List<String>) = options.firstOrNull()
    }

    private class Script(vararg calls: Pair<String, String>) : LlmProvider {
        override val id = "s"
        private val q = ArrayDeque(calls.toList())
        val requests = mutableListOf<LlmRequest>()
        override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
            requests += request
            val (name, args) = q.removeFirst()
            emit(LlmEvent.Completed("", listOf(ToolCall("c${requests.size}", name, args))))
        }
    }

    @Test fun `sending requires approval even if the model forgets to ask`() = runTest {
        val phone = FakePhone(); val ui = Ui(allow = true)
        val p = Script(
            "open_app" to """{"app":"WhatsApp"}""", "tap" to """{"id":1}""",
            "type" to """{"id":2,"text":"On my way"}""", "tap" to """{"id":3}""",
            "done" to """{"summary":"Sent"}""",
        )
        val r = OperatorLoop(p, phone, ui, settleMs = 0).run("text maa on my way")
        assertTrue(r.success)
        assertEquals(1, ui.asked.size)                    // the code itself stopped at "Send"
        assertTrue(phone.done.contains("Tap(id=3)"))
    }

    @Test fun `denied send is never performed`() = runTest {
        val phone = FakePhone(); val ui = Ui(allow = false)
        val p = Script("tap" to """{"id":3}""", "give_up" to """{"reason":"user said no"}""")
        val r = OperatorLoop(p, phone, ui, settleMs = 0).run("send it")
        assertFalse(r.success)
        assertFalse(phone.done.contains("Tap(id=3)"))
    }

    @Test fun `never types into password fields`() = runTest {
        val phone = FakePhone()
        val p = Script("type" to """{"id":4,"text":"1234"}""", "give_up" to """{"reason":"login"}""")
        OperatorLoop(p, phone, Ui(true), settleMs = 0).run("log in")
        assertTrue(phone.done.none { it.startsWith("Type") })
    }

    @Test fun `only the latest screen is kept in history`() = runTest {
        val phone = FakePhone()
        val p = Script("back" to "{}", "back" to "{}", "back" to "{}", "done" to """{"summary":"ok"}""")
        OperatorLoop(p, phone, Ui(true), settleMs = 0).run("go back thrice")
        val results = p.requests.last().messages.filterIsInstance<Msg.ToolResult>()
        assertEquals(1, results.count { it.content.contains("Screen now:") })
    }

    @Test fun `autonomous mode sends without asking but still stops for money`() = runTest {
        val phone = FakePhone(app = "WhatsApp", draft = "Hi"); val ui = Ui(allow = true)
        val p = Script("tap" to """{"id":3}""", "tap" to """{"id":5}""", "done" to """{"summary":"ok"}""")
        OperatorLoop(p, phone, ui, settleMs = 0, autonomy = bhupendra.morphy.core.agent.Autonomy.Autonomous).run("In WhatsApp, send Maa: Hi")
        assertEquals(listOf("Tap “Pay ₹639”?"), ui.asked)      // Send went straight through; Pay did not
        assertTrue(phone.done.containsAll(listOf("Tap(id=3)", "Tap(id=5)")))
    }

    @Test fun `notes survive in the system prompt and unchanged screens are flagged`() = runTest {
        val phone = FakePhone()
        val p = Script("note" to """{"text":"Order 4821"}""", "tap" to """{"id":1}""", "done" to """{"summary":"ok"}""")
        OperatorLoop(p, phone, Ui(true), settleMs = 0).run("remember the order")
        assertTrue(p.requests.last().system.contains("Order 4821"))
        val tapResult = p.requests.last().messages.filterIsInstance<Msg.ToolResult>().last()
        assertTrue(tapResult.content.contains("didn't change"))
    }

    @Test fun `a reply without an action is retried instead of ending the task`() = runTest {
        val phone = FakePhone()
        var n = 0
        val p = object : LlmProvider {
            override val id = "flaky"
            override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
                n++
                emit(when (n) {
                    1 -> LlmEvent.Completed("", emptyList(), "length")          // cut off mid-reasoning
                    2 -> LlmEvent.Completed("", listOf(ToolCall("a", "scroll", """{"direction":"down"}""")))
                    3 -> LlmEvent.Completed("I can see the list now.", emptyList(), "stop")   // narrated instead of acting
                    else -> LlmEvent.Completed("", listOf(ToolCall("b", "done", """{"summary":"counted 12"}""")))
                })
            }
        }
        val r = OperatorLoop(p, phone, Ui(true), settleMs = 0).run("count contacts")
        assertTrue(r.success)
        assertEquals("counted 12", r.summary)
    }

    @Test fun `the operator decides where to leave the user`() = runTest {
        val sent = OperatorLoop(
            Script("type" to """{"id":2,"text":"On my way"}""", "tap" to """{"id":3}""", "done" to """{"summary":"Sent","end_on":"home"}"""),
            FakePhone(app = "WhatsApp"), Ui(true), settleMs = 0,
        ).run("text maa on my way")
        assertTrue(sent.returnHome)
        val playing = OperatorLoop(Script("done" to """{"summary":"Playing","end_on":"app"}"""), FakePhone(), Ui(true), settleMs = 0).run("play lofi")
        assertFalse(playing.returnHome)
        val login = OperatorLoop(Script("give_up" to """{"reason":"needs login"}"""), FakePhone(), Ui(true), settleMs = 0).run("check orders")
        assertFalse(login.returnHome)   // stay so the user can take over
    }

    @Test fun `steps think briefly and escalate only after trouble`() = runTest {
        val phone = FakePhone()   // its screen never changes, so a tap counts as "stuck"
        val p = Script("tap" to """{"id":1}""", "tap" to """{"id":2}""", "done" to """{"summary":"ok","end_on":"home"}""")
        OperatorLoop(p, phone, Ui(true)).run("x")
        assertEquals(listOf("low", null, null), p.requests.map { it.reasoningEffort })
    }

    @Test fun `tapping send is recorded as evidence the job is done`() = runTest {
        val r = OperatorLoop(
            Script("open_app" to """{"app":"WhatsApp"}""", "type" to """{"id":2,"text":"hi"}""", "tap" to """{"id":3}""", "done" to """{"summary":"sent","end_on":"app"}"""),
            FakePhone(), Ui(true),
        ).run("text maa hi")
        assertTrue(r.sentSomething)
        assertEquals(MessageStatus.Sent, r.messageStatus)
    }

    @Test fun `revisiting the same screen is flagged as going in circles`() = runTest {
        // A phone that alternates between two screens, like tap-group / back / tap-group / back.
        val phone = object : Screen {
            var n = 0
            override suspend fun observe() = ScreenSnapshot("WhatsApp", if (n % 2 == 0) "[1] Item \"AI\" {tap}" else "[1] Text \"Group info\"")
            override fun target(id: Int) = Target(id, "AI")
            override suspend fun act(action: UiAction): String { n++; return "ok" }
        }
        val p = Script("tap" to """{"id":1}""", "back" to "{}", "tap" to """{"id":1}""", "back" to "{}", "tap" to """{"id":1}""",
            "give_up" to """{"reason":"loop"}""")
        OperatorLoop(p, phone, Ui(true)).run("find the AI group")
        assertTrue(p.requests.last().messages.filterIsInstance<Msg.ToolResult>().any { it.content.contains("going in circles") })
    }

    @Test fun `a stale element is not acted on`() = runTest {
        val screen = FakeScreen.open()
        screen.observe()
        screen.host.change(screen.sessionId, ChangeKind.Content)
        assertEquals("stale observation", screen.act(UiAction.Tap(1), "once"))
        assertTrue(screen.appliedActions.isEmpty())
    }

    @Test fun `cancellation fences input before it is acknowledged and does not act`() = runTest {
        val screen = FakeScreen.open()
        screen.observe()
        val ack = screen.cancel()
        assertTrue(ack.acknowledged && ack.fenced)
        assertFalse(ack.already)
        assertEquals(listOf("fence:${screen.sessionId}", "ack:${screen.sessionId}"), screen.host.events())
        val again = screen.cancel()
        assertTrue(again.already && again.acknowledged && again.fenced)
        assertEquals("cancelled", screen.act(UiAction.Tap(1), "after"))
        assertTrue(screen.appliedActions.isEmpty())
        assertEquals(2, screen.host.events().size)
    }

    @Test fun `replaying a request id does not act twice`() = runTest {
        val screen = FakeScreen.open()
        screen.observe()
        assertEquals("ok", screen.act(UiAction.Tap(1), "same"))
        assertEquals("replayed", screen.act(UiAction.Tap(1), "same"))
        assertEquals(1, screen.appliedActions.size)
        assertEquals(1, screen.host.appliedCount(screen.sessionId))
    }

    @Test fun `the operator loop stops once the screen is cancelled`() = runTest {
        val fake = FakeScreen.open()
        val phone = object : Screen by fake {
            override suspend fun act(action: UiAction): String {
                val result = fake.act(action)
                fake.cancel()
                return result
            }
        }
        val p = Script("tap" to """{"id":1}""", "tap" to """{"id":1}""", "done" to """{"summary":"no"}""")
        val r = OperatorLoop(p, phone, Ui(true), settleMs = 0).run("tap go")
        assertFalse(r.success)
        assertEquals("Stopped.", r.summary)
        assertEquals(1, fake.appliedActions.size)
        assertEquals(1, p.requests.size)
    }

    @Test fun `opening a contact cannot finish a send even when model claims success`() = runTest {
        val p = Script("tap" to """{"id":1}""", "done" to """{"summary":"Sent"}""")
        val result = OperatorLoop(p, FakePhone(), Ui(true)).run("send hi to Jalaj and ask how he's doing")
        assertFalse(result.success)
        assertFalse(result.sentSomething)
        assertEquals(MessageStatus.Blocked, result.messageStatus)
    }

    @Test fun `failed send must not count or be retried`() = runTest {
        val base = FakePhone(app = "WhatsApp", draft = "hello")
        val phone = object : Screen by base {
            override suspend fun act(action: UiAction) = "failed (status=13)"
        }
        val p = Script("tap" to """{"id":3}""", "done" to """{"summary":"Sent"}""")
        val result = OperatorLoop(p, phone, Ui(true)).run("In WhatsApp, send Maa: hello")
        assertFalse(result.success)
        assertFalse(result.sentSomething)
        assertEquals(MessageStatus.Unknown, result.messageStatus)
    }

    private class Background(private val states: List<String>) : Screen {
        override val backend = bhupendra.morphy.core.operator.ScreenBackend.Quiet
        var actions = 0
        override suspend fun observe() = ScreenSnapshot("Test", states[actions % states.size])
        override fun target(id: Int) = Target(id, "Next")
        override suspend fun act(action: UiAction): String { actions++; return "ok" }
    }

    @Test fun `quiet stops repeated taps even if explanations change`() = runTest {
        val phone = Background(listOf("same"))
        val p = Script(*Array(3) { "tap" to """{"id":1,"why":"try $it"}""" })
        val r = OperatorLoop(p, phone, Ui(true), deepEffort = "high").run("check orders")
        assertTrue(r.endTurn)
        assertFalse(r.success)
        assertEquals(3, phone.actions)
        assertTrue(p.requests.all { it.reasoningEffort == "low" })
    }

    @Test fun `quiet stops cycling between two pages`() = runTest {
        val phone = Background(listOf("orders", "details"))
        val p = Script(*Array(6) { "tap" to """{"id":1}""" })
        assertTrue(OperatorLoop(p, phone, Ui(true)).run("check orders").endTurn)
        assertEquals(6, phone.actions)
    }

    @Test fun `quiet permits a changed route followed by completion`() = runTest {
        val phone = Background(listOf("A","B","A","B","C"))
        val p = Script(*Array(4) { "tap" to """{"id":1}""" }, "done" to """{"summary":"found it"}""")
        val r = OperatorLoop(p, phone, Ui(true)).run("check orders")
        assertTrue(r.success)
        assertFalse(r.endTurn)
    }

    @Test fun `quiet stops changing notes without screen progress`() = runTest {
        val p = Script(*Array(5) { "note" to """{"text":"new $it"}""" })
        val r = OperatorLoop(p, Background(listOf("same")), Ui(true)).run("check orders")
        assertTrue(r.endTurn)
        assertEquals(5, p.requests.size)
    }

    @Test fun `quiet request budget counts nudges even on changing screens`() = runTest {
        var calls = 0
        val provider = object : LlmProvider {
            override val id = "fake"
            override fun stream(request: LlmRequest) = flow {
                calls++
                val actions = if (calls % 2 == 1) listOf(ToolCall("c$calls", "tap", """{"id":1}""")) else emptyList()
                emit(LlmEvent.Completed("", actions))
            }
        }
        val phone = Background(List(30) { "page $it" })
        val r = OperatorLoop(provider, phone, Ui(true), maxSteps = 100).run("check orders")
        assertTrue(r.endTurn)
        assertEquals(20, calls)
        assertEquals(10, phone.actions)
    }
}
