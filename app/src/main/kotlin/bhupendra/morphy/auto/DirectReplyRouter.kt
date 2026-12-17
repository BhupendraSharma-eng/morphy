package bhupendra.morphy.auto

import bhupendra.morphy.core.intents.DirectMessageResult
import bhupendra.morphy.core.intents.DirectReplyResolution
import bhupendra.morphy.core.intents.DirectSendDispatch
import bhupendra.morphy.core.intents.MessageStatuses
import bhupendra.morphy.core.intents.ReplyChatTarget
import bhupendra.morphy.core.intents.formatDirectReplyOutcome
import bhupendra.morphy.core.intents.resolveDirectReplyTarget
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe notification reply routing that requires an exact unique recipient and channel,
 * avoids silent SMS/app substitution, and reports submitted/blocked/unknown honestly.
 */
class DirectReplyRouter<A>(
    private val dispatch: (ReplyChatTarget, A, String) -> DirectSendDispatch,
    private val onSubmitted: (ReplyChatTarget, String) -> Unit = { _, _ -> },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxChats: Int = 40,
) {
    private val actions = ConcurrentHashMap<String, A>()
    private val targets = ConcurrentHashMap<String, ReplyChatTarget>()

    @Synchronized fun forget(key: String) {
        targets.remove(key)
        actions.remove(key)
    }

    @Synchronized fun retain(live: Set<String>) {
        targets.keys.filterNot { it in live }.forEach(::forget)
    }

    @Synchronized fun remember(threadKey: String, conversation: String, app: String, action: A?) {
        if (action == null) return forget(threadKey)
        actions[threadKey] = action
        targets[threadKey] = ReplyChatTarget(
            threadKey = threadKey,
            conversation = conversation,
            app = app,
            packageName = threadKey.substringBefore('/', ""),
            seenAt = clock(),
        )
        if (targets.size > maxChats) {
            targets.entries.minByOrNull { it.value.seenAt }?.let { oldest ->
                targets.remove(oldest.key)
                actions.remove(oldest.key)
            }
        }
    }

    fun actionFor(threadKey: String): A? = actions[threadKey]

    /** Chats that can be answered from an active notification, most recent first. */
    fun replyable(): List<Pair<String, String>> =
        targets.values.sortedByDescending { it.seenAt }.map { it.threadKey to "${it.conversation} (${it.app})" }

    @Synchronized fun replyTo(
        to: String?,
        text: String?,
        channel: String? = null,
        threadKey: String? = null,
    ): DirectMessageResult {
        val resolution = resolveDirectReplyTarget(
            to = to,
            channel = channel,
            threadKey = threadKey,
            text = text,
            targets = targets.values.toList(),
        )
        val target = when (resolution) {
            is DirectReplyResolution.Blocked -> return DirectMessageResult(resolution.reason, MessageStatuses.BLOCKED)
            is DirectReplyResolution.Resolved -> resolution.target
        }
        val action = actions[target.threadKey]
            ?: return DirectMessageResult(
                "Reply not sent to ${target.conversation} (${target.app}): that chat has no reply action.",
                MessageStatuses.BLOCKED,
            )
        val body = text!!.trim()
        val outcome = dispatch(target, action, body)
        if (outcome is DirectSendDispatch.Submitted) {
            onSubmitted(target, body)
        }
        return formatDirectReplyOutcome(target, outcome)
    }
}
