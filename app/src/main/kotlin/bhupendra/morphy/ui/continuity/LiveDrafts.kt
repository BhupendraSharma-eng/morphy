package bhupendra.morphy.ui.continuity

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import bhupendra.morphy.core.continuity.Continuity
import bhupendra.morphy.core.continuity.ContinuityEffect
import bhupendra.morphy.core.continuity.ContinuityEvent
import bhupendra.morphy.core.continuity.UNSAVED_CONVERSATION
import bhupendra.morphy.core.continuity.reduce

/**
 * Drafts live in the process, keyed the same way [bhupendra.morphy.data.Conversations] keys the
 * open thread. That id stays private there, so this reads the same preference without writing it.
 */
internal fun peekConversationId(context: Context): String? =
    context.getSharedPreferences("conversations", Context.MODE_PRIVATE).getString("current", null)

internal class LiveDrafts(startId: String) {
    var model by mutableStateOf(Continuity(activeId = startId.ifBlank { UNSAVED_CONVERSATION }))
        private set

    fun dispatch(event: ContinuityEvent): ContinuityEffect {
        val step = reduce(model, event)
        model = step.state
        return step.effect
    }
}
