package bhupendra.morphy.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessageAttemptsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun duplicateAndRestart() = runBlocking {
        val journal = MessageAttempts(temp.root)
        val first = MessageTurn("Send hi to Jalaj") { error("unexpected prompt") }
        var sends = 0
        suspend fun act(store: MessageAttempts, turn: MessageTurn) =
            store.run(turn, false, { false }) { sends++; true }
        assertTrue(act(journal, first))
        assertFalse(act(journal, first))
        val restarted = MessageAttempts(temp.root)
        assertFalse(act(restarted, MessageTurn("send  hi to Jalaj ") { false }))
        assertEquals(1, sends)
        assertTrue(act(restarted, MessageTurn("send hi to Jalaj") { true }))
        assertEquals(2, sends)
    }

    @Test fun uncertainAttemptSurvivesFailure() = runBlocking {
        val journal = MessageAttempts(temp.root)
        fun turn() = MessageTurn("Message Sam") { false }
        val failure = runCatching { journal.run(turn(), false, { false }) { error("timeout") } }
        assertTrue(failure.isFailure)
        assertFalse(MessageAttempts(temp.root).run(turn(), false, { false }) { true })
    }
}
