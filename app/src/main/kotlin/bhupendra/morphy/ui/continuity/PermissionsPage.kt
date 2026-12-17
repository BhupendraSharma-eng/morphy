package bhupendra.morphy.ui.continuity

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import bhupendra.morphy.core.continuity.SenseAction
import bhupendra.morphy.core.continuity.SenseFacts
import bhupendra.morphy.core.continuity.SenseKind
import bhupendra.morphy.core.continuity.SenseRow
import bhupendra.morphy.core.continuity.senseRows

/**
 * Status for each permission and role. A granted row is not a setup button.
 * Choosing an action is the caller's job; this page does not open the microphone.
 */
@Composable
internal fun PermissionsPage(facts: SenseFacts, onAction: (SenseAction) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        senseRows(facts).forEach { row ->
            PermissionRow(row, onAction)
        }
        Text(
            "Tap the orb to dictate one phrase. Hold it for a hands-free conversation. Neither starts from this page.",
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun PermissionRow(row: SenseRow, onAction: (SenseAction) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val action = row.action
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (action != null) Modifier.clickable { onAction(action) } else Modifier)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.title, style = MaterialTheme.typography.bodyLargeEmphasized)
            Text(
                row.status,
                style = MaterialTheme.typography.bodyMedium,
                color = when {
                    row.kind == SenseKind.Assistant && !row.granted -> scheme.error
                    row.granted -> scheme.primary
                    else -> scheme.onSurfaceVariant
                },
            )
            row.detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        if (action != null) Text(action.label(), style = MaterialTheme.typography.labelLarge, color = scheme.primary)
    }
}

private fun SenseAction.label(): String = when (this) {
    SenseAction.AllowNotifications, SenseAction.AllowContacts, SenseAction.AllowMicrophone, SenseAction.AllowUsage -> "Allow"
    SenseAction.RequestHome -> "Make default home"
    SenseAction.ChooseAssistant -> "Choose assistant"
}
