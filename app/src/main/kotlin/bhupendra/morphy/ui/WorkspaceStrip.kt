package bhupendra.morphy.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import bhupendra.morphy.core.workspace.WorkspacePhase
import bhupendra.morphy.core.workspace.WorkspaceState

/**
 * One compact row for the task in progress. Idle draws nothing. Approval keeps Allow and Cancel on the
 * existing form, so this row has no second decision. Stop exists only while the task is actually running.
 */
@Composable
fun WorkspaceStrip(
    state: WorkspaceState,
    onStop: (String) -> Unit,
    modifier: Modifier = Modifier,
    showOutcome: Boolean = false,
) {
    // Home and assistant already keep the result card. Only Activity retains the summary.
    if (state.phase == WorkspacePhase.IDLE || (!showOutcome &&
        state.phase != WorkspacePhase.APPROVAL && state.phase != WorkspacePhase.RUNNING)) return
    val elapsedMs = activeElapsedOrNull(state)
    val scheme = MaterialTheme.colorScheme
    val title = state.title.trim()
    val detail = state.detail.trim()
    // The runtime's title is the state. "Stopped" and "Cancelled" must not be rewritten into each other.
    val headline = title.ifBlank { state.phase.statusLabel() }
    val inlineDetail = detail.isNotEmpty() && detail.length <= 48 && !detail.equals(headline, ignoreCase = true) && !detail.contains('\n')
    val showDetail = detail.isNotEmpty() && !inlineDetail && !detail.equals(headline, ignoreCase = true)
    var open by rememberSaveable(state.id, state.phase) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "workspaceDetails")
    val detailScroll = rememberScrollState()
    val haptics = LocalHapticFeedback.current
    val headlineColor = when (state.phase) {
        WorkspacePhase.FAILED -> scheme.error
        WorkspacePhase.CANCELLED -> scheme.onSurfaceVariant
        else -> scheme.primary
    }
    if (state.phase != WorkspacePhase.IDLE) Column(
        modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerHigh, RoundedCornerShape(28.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(start = 6.dp, end = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        headline,
                        style = MaterialTheme.typography.labelLargeEmphasized,
                        color = headlineColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (elapsedMs != null) {
                        Text(
                            " · ${formatWorkspaceElapsed(elapsedMs)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.semantics { contentDescription = elapsedDescription(elapsedMs) },
                        )
                    }
                }
                if (inlineDetail) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodyLarge,
                        color = scheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (showDetail) {
                IconButton(
                    onClick = { open = !open },
                    modifier = Modifier.semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
                ) {
                    Icon(
                        Icons.Rounded.ExpandMore,
                        if (open) "Hide task details" else "Task details",
                        Modifier.rotate(turn),
                    )
                }
            }
            if (state.phase == WorkspacePhase.RUNNING && state.id.isNotBlank()) {
                FilledTonalIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        onStop(state.id)
                    },
                    shapes = IconButtonDefaults.shapes(),
                ) { Icon(Icons.Rounded.Stop, "Stop") }
            }
        }
        if (open && showDetail) {
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(start = 6.dp, end = 6.dp, bottom = 4.dp)
                    .heightIn(max = 144.dp)
                    .verticalScroll(detailScroll),
            )
        }
    }
}

/**
 * Time since consent opened, shown only while the host read is running. The stamp does not move when
 * the phase changes, and approval does not tick.
 */
@Composable
private fun activeElapsedOrNull(state: WorkspaceState): Long? {
    val active = state.phase == WorkspacePhase.RUNNING
    val sample by produceState<Long?>(null, active, state.startedAtMs) {
        fun read(): Long? {
            if (!active || state.startedAtMs <= 0L) return null
            val now = android.os.SystemClock.elapsedRealtime()
            if (state.startedAtMs > now + 2_000L) return null
            return (now - state.startedAtMs).coerceAtLeast(0L)
        }
        value = read()
        if (value == null) return@produceState
        while (true) {
            kotlinx.coroutines.delay(1_000)
            val next = read()
            value = next
            if (next == null) return@produceState
        }
    }
    return sample
}

internal fun WorkspacePhase.statusLabel(): String = when (this) {
    WorkspacePhase.IDLE -> ""
    WorkspacePhase.APPROVAL -> "Needs your OK"
    WorkspacePhase.RUNNING -> "Running"
    WorkspacePhase.SUCCEEDED -> "Done"
    WorkspacePhase.FAILED -> "Failed"
    WorkspacePhase.CANCELLED -> "Cancelled"
}

internal fun formatWorkspaceElapsed(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val minutes = total / 60
    val seconds = total % 60
    return if (minutes == 0L) "${seconds}s" else "$minutes:${seconds.toString().padStart(2, '0')}"
}

private fun elapsedDescription(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val minutes = total / 60
    val seconds = total % 60
    val clock = if (minutes == 0L) "$seconds seconds" else "$minutes minutes $seconds seconds"
    return "$clock since this request opened"
}
