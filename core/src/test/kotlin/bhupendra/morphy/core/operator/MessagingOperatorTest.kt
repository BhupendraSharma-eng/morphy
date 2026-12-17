package bhupendra.morphy.core.operator

import bhupendra.morphy.core.agent.ApprovedSendContext
import bhupendra.morphy.core.agent.ApprovedSendIntent
import bhupendra.morphy.core.agent.Autonomy
import bhupendra.morphy.core.llm.LlmEvent
import bhupendra.morphy.core.llm.LlmProvider
import bhupendra.morphy.core.llm.LlmRequest
import bhupendra.morphy.core.llm.Msg
import bhupendra.morphy.core.llm.ToolCall
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingOperatorTest {

    private enum class PostSendBehavior { ObserveInChat, ClearOnly, KeepDraft, ErrorBanner }

    private class ChatScreen(
        var app: String = "WhatsApp",
        var activeContact: String = "Jalaj",
        var draft: String? = null,
        var postSendBehavior: PostSendBehavior = PostSendBehavior.ObserveInChat,
        var includeSearchField: Boolean = false,
        var sendDisabled: Boolean = false,
    ) : Screen {
        val actions = mutableListOf<UiAction>()
        val sentMessages = mutableListOf<String>()
        var showError = false
        var cancelAfterSend = false
        private var cancelled = false

        override fun isCancelled(): Boolean = cancelled

        override suspend fun observe(): ScreenSnapshot {
            val lines = mutableListOf<String>()
            if (includeSearchField) {
                lines += """[1] Field "Search" {edit}"""
            }
            lines += """[2] Text "$activeContact""""
            sentMessages.forEachIndexed { idx, msg ->
                lines += """[${20 + idx}] Text "$msg""""
            }
            if (showError) {
                lines += """[30] Text "Message not sent. Tap to retry.""""
            }
            val fieldText = draft ?: "Message"
            val hint = if (draft != null) " (hint: Message)" else ""
            lines += """[3] Field "$fieldText"$hint {edit}"""
            val sendFlags = if (sendDisabled) " {tap,disabled}" else " {tap}"
            lines += """[4] Button "Send"$sendFlags"""
            return ScreenSnapshot(app, lines.joinToString("\n"))
        }

        override fun target(id: Int): Target? = when (id) {
            1 -> if (includeSearchField) Target(1, "Search") else null
            2 -> Target(2, activeContact)
            3 -> Target(3, draft ?: "Message")
            4 -> Target(4, "Send")
            else -> null
        }

        override suspend fun act(action: UiAction): String {
            actions += action
            when (action) {
                is UiAction.OpenApp -> app = action.name
                is UiAction.Type -> if (action.id == 3) draft = action.text
                is UiAction.Tap -> if (action.id == 4) {
                    when (postSendBehavior) {
                        PostSendBehavior.ObserveInChat -> {
                            draft?.let { sentMessages += it }
                            draft = null
                        }
                        PostSendBehavior.ClearOnly -> draft = null
                        PostSendBehavior.KeepDraft -> Unit
                        PostSendBehavior.ErrorBanner -> showError = true
                    }
                    if (cancelAfterSend) cancelled = true
                    return "tapped"
                }
                else -> Unit
            }
            return "ok"
        }
    }

    private class RecordingUi(var allowConfirm: Boolean = true) : OperatorUi {
        val confirms = mutableListOf<String>()
        override suspend fun status(text: String) {}
        override suspend fun confirm(question: String): Boolean {
            confirms += question
            return allowConfirm
        }
        override suspend fun choose(question: String, options: List<String>) = options.firstOrNull()
    }

    private class ScriptProvider(vararg calls: Pair<String, String>) : LlmProvider {
        override val id = "script"
        private val queue = ArrayDeque(calls.toList())
        val requests = mutableListOf<LlmRequest>()
        override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
            requests += request
            val (name, args) = queue.removeFirst()
            emit(LlmEvent.Completed("", listOf(ToolCall("c${requests.size}", name, args))))
        }
    }

    @Test fun `parses multi-clause messaging goal and ignores non-send tasks`() {
        val jalaj = MessagingGoal.parse("Send hi to Jalaj and ask him how he’s doing.")
        assertNotNull(jalaj)
        assertEquals("Jalaj", jalaj!!.recipient)
        assertNull(jalaj.channel)
        assertEquals(2, jalaj.clauses.size)

        val wa = MessagingGoal.parse("In WhatsApp, send Maa: Reached home")
        assertNotNull(wa)
        assertEquals("WhatsApp", wa!!.channel)
        assertEquals("Maa", wa.recipient)
        assertEquals("Reached home", wa.explicitDraft)

        val paraphrase = MessagingGoal.parse("Write to Jalaj on Signal that I reached home and tell him to call me")
        assertNotNull(paraphrase)
        assertEquals("Signal", paraphrase!!.channel)
        assertEquals("Jalaj", paraphrase.recipient)
        assertEquals(2, paraphrase.clauses.size)

        assertNull(MessagingGoal.parse("send it"))
        assertNull(MessagingGoal.parse("send then pay"))
        assertNull(MessagingGoal.parse("Open Jalaj's chat"))
        assertNull(MessagingGoal.parse("check WhatsApp messages"))
    }

    @Test fun `complete multi-clause draft passes validation and binds sent evidence`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj")
        val ui = RecordingUi(allowConfirm = true)
        val p = ScriptProvider(
            "type" to """{"id":3,"text":"Hi Jalaj, how are you doing?","enter":false}""",
            "tap" to """{"id":4}""",
            "done" to """{"summary":"Delivered!","end_on":"home"}""",
        )
        val r = OperatorLoop(p, screen, ui).run("In WhatsApp, send hi to Jalaj and ask him how he's doing.")
        assertTrue(r.success)
        assertTrue(r.sentSomething)
        assertTrue(r.returnHome)
        assertEquals(MessageStatus.Sent, r.messageStatus)
        assertTrue(r.summary.contains("Hi Jalaj, how are you doing?"))
        assertTrue(r.summary.contains("delivery not confirmed"))
        assertEquals(1, ui.confirms.size)
        assertTrue(ui.confirms.single().contains("Jalaj"))
        assertTrue(ui.confirms.single().contains("Hi Jalaj, how are you doing?"))
    }

    @Test fun `incomplete draft is blocked before approval and before Send`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj")
        val ui = RecordingUi(allowConfirm = true)
        val p = ScriptProvider(
            "type" to """{"id":3,"text":"Hi Jalaj","enter":false}""",
            "tap" to """{"id":4}""",
            "give_up" to """{"reason":"incomplete"}""",
        )
        val r = OperatorLoop(p, screen, ui).run("In WhatsApp, send hi to Jalaj and ask him how he's doing.")
        assertFalse(r.success)
        assertFalse(r.sentSomething)
        assertEquals(MessageStatus.Blocked, r.messageStatus)
        assertTrue(ui.confirms.isEmpty())
        assertFalse(screen.actions.any { it is UiAction.Tap && it.id == 4 })
        val refusal = p.requests.last().messages.filterIsInstance<Msg.ToolResult>().last().content
        assertTrue(refusal.contains("does not preserve all requested parts"))
    }

    @Test fun `wrong recipient or wrong channel is blocked before Send`() = runTest {
        val wrongRecipient = ChatScreen(app = "WhatsApp", activeContact = "Maa", draft = "Hi Jalaj, how are you doing?")
        val ui = RecordingUi(allowConfirm = true)
        val r1 = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}""", "give_up" to """{"reason":"wrong chat"}"""),
            wrongRecipient, ui,
        ).run("In WhatsApp, send hi to Jalaj and ask him how he's doing.")
        assertFalse(r1.success)
        assertEquals(MessageStatus.Blocked, r1.messageStatus)
        assertTrue(ui.confirms.isEmpty())
        assertTrue(wrongRecipient.actions.isEmpty())

        val wrongChannel = ChatScreen(app = "Messages", activeContact = "Jalaj", draft = "Hi Jalaj, how are you doing?")
        val r2 = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}""", "give_up" to """{"reason":"wrong app"}"""),
            wrongChannel, ui,
        ).run("In WhatsApp, send hi to Jalaj and ask him how he's doing.")
        assertFalse(r2.success)
        assertEquals(MessageStatus.Blocked, r2.messageStatus)
        assertTrue(ui.confirms.isEmpty())
        assertTrue(wrongChannel.actions.isEmpty())
    }

    @Test fun `enter bypass on message field and long press on Send are refused while search enter works`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", includeSearchField = true)
        val ui = RecordingUi(allowConfirm = true)
        val p = ScriptProvider(
            "type" to """{"id":1,"text":"Jalaj","enter":true}""",
            "type" to """{"id":3,"text":"Hi Jalaj, how are you doing?","enter":true}""",
            "long_press" to """{"id":4}""",
            "give_up" to """{"reason":"blocked"}""",
        )
        val r = OperatorLoop(p, screen, ui).run("In WhatsApp, send hi to Jalaj and ask him how he's doing.")
        assertFalse(r.success)
        assertFalse(r.sentSomething)
        assertEquals(MessageStatus.Blocked, r.messageStatus)
        // Search type with enter=true was allowed, message type with enter=true and long_press on Send were not.
        assertEquals(listOf(UiAction.Type(1, "Jalaj", enter = true)), screen.actions)
    }

    @Test fun `duplicate Send attempt is refused without a second tap`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj")
        val ui = RecordingUi(allowConfirm = true)
        val p = ScriptProvider(
            "type" to """{"id":3,"text":"hello","enter":false}""",
            "tap" to """{"id":4}""",
            "tap" to """{"id":4}""",
        )
        val r = OperatorLoop(p, screen, ui, autonomy = Autonomy.Autonomous).run("In WhatsApp, send Jalaj: hello")
        assertFalse(r.success)
        assertTrue(r.sentSomething)
        assertEquals(1, screen.actions.count { it is UiAction.Tap && it.id == 4 })
    }

    @Test fun `denying approval ends messaging task immediately without tapping Send`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello")
        val ui = RecordingUi(allowConfirm = false)
        val p = ScriptProvider(
            "tap" to """{"id":4}""",
            "tap" to """{"id":4}""", // must never be reached
        )
        val r = OperatorLoop(p, screen, ui, autonomy = Autonomy.Careful).run("In WhatsApp, send Jalaj: hello")
        assertFalse(r.success)
        assertFalse(r.sentSomething)
        assertEquals(MessageStatus.Blocked, r.messageStatus)
        assertEquals(1, p.requests.size)
        assertTrue(screen.actions.isEmpty())
    }

    @Test fun `vague confirm_with_user cannot bypass target and draft approval`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello")
        val ui = RecordingUi(allowConfirm = true)
        val p = ScriptProvider(
            "confirm_with_user" to """{"question":"Continue?"}""",
            "tap" to """{"id":4}""",
            "done" to """{"summary":"Sent"}""",
        )
        val r = OperatorLoop(p, screen, ui, autonomy = Autonomy.Careful).run("In WhatsApp, send Jalaj: hello")
        assertTrue(r.success)
        // Guard still prompted with real recipient + draft because "Continue?" lacked them.
        assertEquals(2, ui.confirms.size)
        assertTrue(ui.confirms[1].contains("Jalaj"))
        assertTrue(ui.confirms[1].contains("hello"))
    }

    @Test fun `post-send evidence distinguishes submitted, keep-draft unknown, error unknown, and post-send cancel`() = runTest {
        val clearOnly = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello", postSendBehavior = PostSendBehavior.ClearOnly)
        val rSubmitted = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}""", "done" to """{"summary":"Sent and delivered!","end_on":"home"}"""),
            clearOnly, RecordingUi(true), autonomy = Autonomy.Autonomous,
        ).run("In WhatsApp, send Jalaj: hello")
        assertFalse(rSubmitted.success)
        assertTrue(rSubmitted.sentSomething)
        assertFalse(rSubmitted.returnHome)
        assertEquals(MessageStatus.Submitted, rSubmitted.messageStatus)
        assertTrue(rSubmitted.summary.contains("not observed"))

        val keepDraft = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello", postSendBehavior = PostSendBehavior.KeepDraft)
        val rKeep = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}""", "done" to """{"summary":"Sent"}"""),
            keepDraft, RecordingUi(true), autonomy = Autonomy.Autonomous,
        ).run("In WhatsApp, send Jalaj: hello")
        assertFalse(rKeep.success)
        assertTrue(rKeep.sentSomething)
        assertEquals(MessageStatus.Unknown, rKeep.messageStatus)

        val errScreen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello", postSendBehavior = PostSendBehavior.ErrorBanner)
        val rErr = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}""", "done" to """{"summary":"Sent"}"""),
            errScreen, RecordingUi(true), autonomy = Autonomy.Autonomous,
        ).run("In WhatsApp, send Jalaj: hello")
        assertFalse(rErr.success)
        assertTrue(rErr.sentSomething)
        assertEquals(MessageStatus.Unknown, rErr.messageStatus)

        var attemptCallbackFired = false
        val cancelScreen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello").apply { cancelAfterSend = true }
        val rCancel = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}"""),
            cancelScreen, RecordingUi(true), autonomy = Autonomy.Autonomous,
            onSendAttempt = { attemptCallbackFired = true },
        ).run("In WhatsApp, send Jalaj: hello")
        assertTrue(attemptCallbackFired)
        assertFalse(rCancel.success)
        assertTrue(rCancel.sentSomething)
        assertEquals(MessageStatus.Unknown, rCancel.messageStatus)
    }

    @Test fun `disabled Send button is refused before touching screen`() = runTest {
        val screen = ChatScreen(app = "WhatsApp", activeContact = "Jalaj", draft = "hello", sendDisabled = true)
        val ui = RecordingUi(true)
        val r = OperatorLoop(
            ScriptProvider("tap" to """{"id":4}""", "give_up" to """{"reason":"disabled"}"""),
            screen, ui,
        ).run("In WhatsApp, send Jalaj: hello")
        assertFalse(r.success)
        assertEquals(MessageStatus.Blocked, r.messageStatus)
        assertTrue(ui.confirms.isEmpty())
        assertTrue(screen.actions.isEmpty())
    }

    @Test fun oldTranscriptAndUnrelatedChangesCannotProveSending() {
        val goal = MessagingGoal.parse("In WhatsApp, send Jalaj: Hello")
        val before = ScreenSnapshot("WhatsApp", "[1] Text \"Jalaj\"\n[2] Text \"Hello\"\n[3] EditText \"Hello\" (type)")
        val after = before.copy(tree = before.tree.replace("EditText \"Hello\"", "EditText \"Message\""))
        assertEquals(MessageStatus.Submitted, evaluatePostSend(before, after, goal, "Hello").status)
        assertEquals(MessageStatus.Unknown, evaluatePostSend(before, after.copy(app = "Launcher"), goal, "Hello").status)
    }

    @Test fun `pre-approved send intent skips duplicate confirm only when screen recipient, channel and draft match`() = runTest {
        val approved = ApprovedSendIntent(
            recipient = "Jalaj",
            channel = "WhatsApp",
            account = "personal",
            draft = "Hey Jalaj, how are you doing?",
        )

        // 1. Exact match skips duplicate confirm_with_user and Send tap prompt
        val screenMatch = ChatScreen(app = "WhatsApp", activeContact = "Jalaj")
        val uiMatch = RecordingUi(allowConfirm = true)
        val pMatch = ScriptProvider(
            "type" to """{"id":3,"text":"Hey Jalaj, how are you doing?","enter":false}""",
            "confirm_with_user" to """{"question":"Send in WhatsApp to Jalaj: Hey Jalaj, how are you doing?"}""",
            "tap" to """{"id":4}""",
            "done" to """{"summary":"Sent","end_on":"home"}""",
        )
        val rMatch = kotlinx.coroutines.withContext(ApprovedSendContext(approved)) {
            OperatorLoop(pMatch, screenMatch, uiMatch, autonomy = Autonomy.Careful)
                .run("In WhatsApp, send Jalaj: Hey Jalaj, how are you doing?")
        }
        assertTrue(rMatch.success)
        assertTrue(uiMatch.confirms.isEmpty())
        assertEquals(listOf("Hey Jalaj, how are you doing?"), screenMatch.sentMessages)

        // 2. Different draft on screen is refused before Send even with ApprovedSendContext
        val screenMismatch = ChatScreen(app = "WhatsApp", activeContact = "Jalaj")
        val uiMismatch = RecordingUi(allowConfirm = true)
        val pMismatch = ScriptProvider(
            "type" to """{"id":3,"text":"Hi Jalaj, how are you doing?","enter":false}""",
            "tap" to """{"id":4}""",
            "give_up" to """{"reason":"refused"}""",
        )
        val rMismatch = kotlinx.coroutines.withContext(ApprovedSendContext(approved)) {
            OperatorLoop(pMismatch, screenMismatch, uiMismatch, autonomy = Autonomy.Careful)
                .run("In WhatsApp, send Jalaj: Hey Jalaj, how are you doing?")
        }
        assertFalse(rMismatch.success)
        assertTrue(screenMismatch.sentMessages.isEmpty())
        val refusalMsg = pMismatch.requests.last().messages.filterIsInstance<Msg.ToolResult>().last().content
        assertTrue(refusalMsg.contains("does not match the user-approved message"))
    }
}
