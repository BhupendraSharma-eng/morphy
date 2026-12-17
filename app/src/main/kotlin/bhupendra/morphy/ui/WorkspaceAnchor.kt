package bhupendra.morphy.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.workspace.WorkspacePhase
import bhupendra.morphy.core.workspace.WorkspaceState
import bhupendra.morphy.data.CanvasItem

/** Keeps the newest card's heading on screen. Remembered beside the list so disposal does not re-anchor. */
internal class HeadingAnchor {
    var requester: BringIntoViewRequester? = null
    var consumed: String? = null
}

@Composable
internal fun rememberHeadingAnchor(): HeadingAnchor = remember { HeadingAnchor() }

/** Attaches [anchor] to [content]. Pass null for rows that are not the card being anchored; the wrapper stays stable. */
@Composable
internal fun WorkspaceHeadingAnchor(anchor: HeadingAnchor?, content: @Composable () -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    DisposableEffect(anchor, requester) {
        if (anchor != null) anchor.requester = requester
        onDispose { if (anchor != null && anchor.requester === requester) anchor.requester = null }
    }
    Box(if (anchor != null) Modifier.bringIntoViewRequester(requester) else Modifier) { content() }
}

/** After the list has scrolled the card on screen, bring its top band into view. False if the node is not attached yet. */
internal suspend fun HeadingAnchor.anchorHeading(bandPx: Float): Boolean {
    repeat(4) {
        withFrameNanos { }
        val target = requester ?: return@repeat
        target.bringIntoView(Rect(0f, 0f, 1f, bandPx))
        return true
    }
    return false
}

internal val WorkspaceHeadingBand = 96.dp

/**
 * A waiting form with no text field is a button approval. Hide the keyboard for it.
 * A form that asks for text keeps the keyboard.
 */
internal fun buttonApproval(item: CanvasItem?, waiting: Set<String>, demoWaiting: Set<String> = emptySet()): Boolean {
    val card = item as? CanvasItem.Card ?: return false
    if (card.surface.form == null) return false
    if (card.surface.id !in waiting && card.surface.id !in demoWaiting) return false
    return card.surface.blocks.none { it is Block.Input }
}

/** Newest card, including its title, so a replaced result re-anchors when the answer arrives. */
internal fun workspaceAnchorToken(item: CanvasItem?, phase: WorkspacePhase): String? {
    val card = item as? CanvasItem.Card ?: return null
    return "${card.key}|${card.surface.title.orEmpty()}|$phase"
}

private const val SKIPPED_CONSENT = "Skipped: Allow this lookup?"

/**
 * Cancelling consent replaces the form with "Skipped: Allow this lookup?" and also posts the real
 * outcome. Drop only that skipped line. The outcome notice is the acknowledgement, even when its
 * text is also the workspace detail.
 */
internal fun collapseDuplicateAcknowledgements(items: List<CanvasItem>, state: WorkspaceState): List<CanvasItem> {
    val decision = state.phase == WorkspacePhase.CANCELLED || items.any { item ->
        item is CanvasItem.Notice && (item.text.startsWith("Cancelled.") || item.text.startsWith("Stopped."))
    }
    if (!decision) return items
    return items.filterNot { it is CanvasItem.Notice && it.text == SKIPPED_CONSENT }
}
