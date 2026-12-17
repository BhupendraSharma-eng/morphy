package bhupendra.morphy.agent

import bhupendra.morphy.core.agent.MessageGoal
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Identity comes from the user turn, never rewritten tool arguments or attached screen text. */
internal class MessageTurn(text: String, val confirmRepeat: suspend () -> Boolean) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MessageTurn>
    val messaging = MessageGoal.requested(text)
    suspend fun trackedKey() = kotlin.coroutines.coroutineContext[bhupendra.morphy.core.agent.SendGoalContext]?.fingerprint
    val fingerprint = MessageDigest.getInstance("SHA-256")
        .digest(text.trim().lowercase().replace(Regex("\\s+"), " ").toByteArray())
        .joinToString("") { "%02x".format(it) }
    val claimed = AtomicBoolean()
}

/**
 * One writer per goal in the application process. A marker is created before dispatch and
 * survives process death. Leave uncertain attempts marked even on exception or cancellation.
 * Only an explicit repeat on a later user turn can reuse a marker.
 */
internal class MessageAttempts(private val directory: File) {
    private val active = mutableSetOf<String>()

    suspend fun <T> run(turn: MessageTurn, refused: T, blocked: (T) -> Boolean, dispatch: suspend () -> T): T {
        val key = turn.trackedKey() ?: turn.fingerprint
        if (!turn.claimed.compareAndSet(false, true)) return refused
        if (!synchronized(active) { active.add(key) }) return refused
        try {
            val marker = File(directory, key)
            val fresh = withContext(Dispatchers.IO) {
                directory.mkdirs()
                marker.createNewFile()
            }
            if (!fresh && !turn.confirmRepeat()) return refused
            val result = dispatch()
            // A refusal before any action leaves no new attempt to reconcile.
            if (fresh && blocked(result)) {
                withContext(NonCancellable + Dispatchers.IO) { marker.delete() }
                turn.claimed.set(false)
            }
            return result
        } finally {
            synchronized(active) { active.remove(key) }
        }
    }
}
