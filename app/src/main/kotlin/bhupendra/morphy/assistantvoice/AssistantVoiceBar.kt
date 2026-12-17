package bhupendra.morphy.assistantvoice

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import bhupendra.morphy.agent.Busy
import bhupendra.morphy.agent.LiveSession
import bhupendra.morphy.assist.AssistantSession
import bhupendra.morphy.core.assistantvoice.GuidanceAction
import bhupendra.morphy.core.assistantvoice.HandsFreePhase
import bhupendra.morphy.core.assistantvoice.TrailingControl
import bhupendra.morphy.core.assistantvoice.assistantVoiceModel
import bhupendra.morphy.core.assistantvoice.draftPlaceholder
import bhupendra.morphy.core.assistantvoice.phaseLabel
import bhupendra.morphy.core.assistantvoice.proactiveVoiceGuidance
import bhupendra.morphy.core.assistantvoice.trailingControl
import bhupendra.morphy.ui.AgentMood
import bhupendra.morphy.ui.AgentOrb
import kotlinx.coroutines.delay

private const val HANDS_FREE_START = "Start hands-free"
private const val HANDS_FREE_STOP = "Stop hands-free"

/**
 * Input row for the assistant session. Audio level is read only inside the orb, so a mic tick does not
 * recompose the draft, the transcript, or this row. Hands-free starts only from its button.
 */
@Composable
fun AssistantVoiceBar(session: AssistantSession, workspaceActive: Boolean, onFieldFocus: (Boolean) -> Unit) {
    val controller = remember { AssistantVoiceController() }
    HandsFreeHandoff(session, controller)
    Column {
        AssistantVoiceStatus(session, controller, workspaceActive)
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                AssistantDictationOrb(session, controller, workspaceActive)
                Spacer(Modifier.size(8.dp))
                AssistantDraftField(session, controller, onFieldFocus, Modifier.weight(1f))
                AssistantHandsFreeButton(session, controller)
                AssistantTrailingButton(session, controller, workspaceActive)
            }
        }
    }
}

@Composable
private fun HandsFreeHandoff(session: AssistantSession, controller: AssistantVoiceController) {
    val lifecycle = session.lifecycle
    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) controller.cancelPending()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.cancelPending()
        }
    }
    val listening = session.listening
    val awaiting = controller.awaitingMic
    val context = LocalContext.current
    LaunchedEffect(awaiting, listening) {
        if (!awaiting) return@LaunchedEffect
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            controller.cancelPending()
            return@LaunchedEffect
        }
        if (listening) {
            delay(1_500)
            if (session.listening) controller.onReleaseTimedOut(context, session)
            else controller.onMicFreed(context, session)
            return@LaunchedEffect
        }
        controller.onMicFreed(context, session)
    }
}

@Composable
private fun AssistantVoiceStatus(session: AssistantSession, controller: AssistantVoiceController, workspaceActive: Boolean) {
    val phase by session.graph.live.state.collectAsState()
    val settings by session.graph.settings.state.collectAsState()
    val context = LocalContext.current
    val model = assistantVoiceModel(phase.asPhase(), controller.awaitingMic, textBusy = false)
    val handsFree = model.statusLabel
    val dictation = handsFree == null && session.listening
    val acting = if (!workspaceActive && handsFree == null) session.busy as? Busy.Acting else null
    val proactive = if (handsFree == null && settings.loaded) proactiveVoiceGuidance(
        microphoneGranted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED,
        googleKeyPresent = settings.googleApiKey.isNotBlank(),
    ) else null
    val guidance = controller.banner ?: proactive
    if (handsFree == null && !dictation && acting == null && guidance == null) return
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.padding(start = 8.dp, top = 6.dp)) {
        val status = handsFree ?: acting?.let { it.label + "…" } ?: if (dictation) "Listening…" else null
        if (status != null) {
            Text(
                status,
                style = MaterialTheme.typography.labelLargeEmphasized,
                color = scheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (guidance != null) {
            Text(
                guidance.message,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (guidance.actions.isNotEmpty()) {
                Row {
                    guidance.actions.forEach { action ->
                        TextButton(
                            onClick = { controller.perform(context, session, action) },
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(action.label()) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantDictationOrb(session: AssistantSession, controller: AssistantVoiceController, workspaceActive: Boolean) {
    val phase by session.graph.live.state.collectAsState()
    val model = assistantVoiceModel(phase.asPhase(), controller.awaitingMic, textBusy = false)
    val haptics = LocalHapticFeedback.current
    val description = when {
        phase != LiveSession.State.Off -> "Hands-free, ${phaseLabel(phase.asPhase())}"
        session.listening -> "Dictation, listening"
        else -> "Dictate"
    }
    Box(
        Modifier
            .size(46.dp)
            .semantics {
                role = androidx.compose.ui.semantics.Role.Button
                contentDescription = description
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = model.dictationEnabled,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    session.toggleMic()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (phase != LiveSession.State.Off) LiveOrb(session, phase.asPhase())
        else DictationOrb(session, workspaceActive)
    }
}

/** Subscribes to the live meter only while hands-free is on, so dictation partials do not collect it. */
@Composable
private fun LiveOrb(session: AssistantSession, phase: HandsFreePhase) {
    val level by session.graph.live.level.collectAsState()
    AgentOrb(phase.mood(), level, size = 40.dp)
}

/** Subscribes to the one-shot meter only while hands-free is off. */
@Composable
private fun DictationOrb(session: AssistantSession, workspaceActive: Boolean) {
    AgentOrb((if (workspaceActive) Busy.Idle else session.busy).mood(session.listening), session.voiceLevel, size = 40.dp)
}

@Composable
private fun AssistantDraftField(
    session: AssistantSession,
    controller: AssistantVoiceController,
    onFieldFocus: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val phase by session.graph.live.state.collectAsState()
    val model = assistantVoiceModel(phase.asPhase(), controller.awaitingMic, textBusy = false)
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    Box(modifier, contentAlignment = Alignment.CenterStart) {
        if (session.input.isEmpty()) {
            Text(
                draftPlaceholder(phase.asPhase(), session.listening, session.hasScreen),
                style = MaterialTheme.typography.bodyLarge,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = session.input,
            onValueChange = { session.input = it },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = {
                if (!model.acceptTypedSend) return@KeyboardActions
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                session.submit()
            }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { onFieldFocus(it.isFocused) },
        )
    }
}

@Composable
private fun AssistantHandsFreeButton(session: AssistantSession, controller: AssistantVoiceController) {
    val phase by session.graph.live.state.collectAsState()
    val model = assistantVoiceModel(phase.asPhase(), controller.awaitingMic, textBusy = false)
    if (!model.showHandsFreeEntry) return
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    FilledTonalIconButton(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            controller.onStart(context, session)
        },
        shapes = IconButtonDefaults.shapes(),
    ) { Icon(Icons.Rounded.RecordVoiceOver, HANDS_FREE_START) }
}

@Composable
private fun AssistantTrailingButton(session: AssistantSession, controller: AssistantVoiceController, workspaceActive: Boolean) {
    val phase by session.graph.live.state.collectAsState()
    val model = assistantVoiceModel(phase.asPhase(), controller.awaitingMic, session.busy != Busy.Idle)
    val trailing = if (workspaceActive && phase == LiveSession.State.Off) TrailingControl.None
        else trailingControl(model, session.input.isNotBlank())
    val haptics = LocalHapticFeedback.current
    AnimatedContent(
        targetState = trailing,
        transitionSpec = { (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut()) },
        label = "send",
    ) { control ->
        when (control) {
            TrailingControl.StopHandsFree -> FilledTonalIconButton(
                onClick = { controller.onStop(session) },
                shapes = IconButtonDefaults.shapes(),
            ) { Icon(Icons.Rounded.Stop, HANDS_FREE_STOP) }
            TrailingControl.StopText -> FilledTonalIconButton(
                onClick = { session.stop() },
                shapes = IconButtonDefaults.shapes(),
            ) { Icon(Icons.Rounded.Stop, "Stop") }
            TrailingControl.Send -> FilledIconButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    session.submit()
                },
                shapes = IconButtonDefaults.shapes(),
            ) { Icon(Icons.Rounded.ArrowUpward, "Send") }
            TrailingControl.None -> Spacer(Modifier.size(0.dp))
        }
    }
}

private fun HandsFreePhase.mood(): AgentMood = when (this) {
    HandsFreePhase.Connecting, HandsFreePhase.Thinking -> AgentMood.Thinking
    HandsFreePhase.Listening -> AgentMood.Listening
    HandsFreePhase.Speaking -> AgentMood.Speaking
    HandsFreePhase.Off -> AgentMood.Idle
}

private fun Busy.mood(listening: Boolean): AgentMood = when {
    listening -> AgentMood.Listening
    this == Busy.Idle -> AgentMood.Idle
    this == Busy.Thinking -> AgentMood.Thinking
    this is Busy.Acting -> AgentMood.Acting(label)
    this == Busy.Speaking -> AgentMood.Speaking
    else -> AgentMood.Idle
}

private fun GuidanceAction.label(): String = when (this) {
    GuidanceAction.Settings -> "Settings"
    GuidanceAction.Microphone -> "Microphone"
    GuidanceAction.AssistantRole -> "Set as assistant"
    GuidanceAction.OpenMorphy -> "Open Morphy"
}
