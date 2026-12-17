package bhupendra.morphy.assist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import bhupendra.morphy.assistantvoice.AssistantVoiceBar
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.workspace.WorkspacePhase
import bhupendra.morphy.data.CanvasItem
import bhupendra.morphy.ui.SurfaceCard
import bhupendra.morphy.ui.WorkspaceHeadingAnchor
import bhupendra.morphy.ui.WorkspaceHeadingBand
import bhupendra.morphy.ui.WorkspaceStrip
import bhupendra.morphy.ui.buttonApproval
import bhupendra.morphy.ui.collapseDuplicateAcknowledgements
import bhupendra.morphy.ui.copyOnLongPress
import bhupendra.morphy.ui.rememberHeadingAnchor
import bhupendra.morphy.ui.anchorHeading
import bhupendra.morphy.ui.richText
import bhupendra.morphy.ui.workspaceAnchorToken

/**
 * The floating assistant: a single expressive card at the bottom of the screen, the app you were in still
 * visible above a soft scrim. Voice-first; replies and agent-built cards render inline.
 */
@Composable
fun AssistantPanel(s: AssistantSession) {
    val scheme = MaterialTheme.colorScheme
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.72f).dp
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(s.shownAt) { entered = false; entered = true }

    val workspace by s.graph.runtime.workspace.collectAsState()
    val all = s.graph.canvas.items
    val items = collapseDuplicateAcknowledgements(all.filter { it.key !in s.since }, workspace)
    val waiting by s.graph.runtime.waiting.collectAsState()
    var fieldFocused by remember { mutableStateOf(false) }
    val settings by s.graph.settings.state.collectAsState()
    val list = rememberLazyListState()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val anchor = rememberHeadingAnchor()
    val anchorToken = workspaceAnchorToken(items.lastOrNull(), workspace.phase)
    val bandPx = with(LocalDensity.current) { WorkspaceHeadingBand.toPx() }
    val buttonsOnly = buttonApproval(items.lastOrNull(), waiting)
    // Entering an approval hides the keyboard so the first tap reaches Allow or Cancel.
    LaunchedEffect(workspace.phase, buttonsOnly) {
        if (workspace.phase == WorkspacePhase.APPROVAL || buttonsOnly) {
            fieldFocused = false
            focus.clearFocus(force = true)
            keyboard?.hide()
        }
    }
    LaunchedEffect(items.size, (items.lastOrNull() as? CanvasItem.Reply)?.text?.length, anchorToken) {
        if (items.isEmpty()) return@LaunchedEffect
        list.animateScrollToItem(items.lastIndex)
        val token = anchorToken ?: return@LaunchedEffect
        if (token == anchor.consumed) return@LaunchedEffect
        if (anchor.anchorHeading(bandPx)) anchor.consumed = token
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(0f to Color.Transparent, 0.45f to scheme.scrim.copy(alpha = 0.18f), 1f to scheme.scrim.copy(alpha = 0.55f)))
            .clickable(remember { MutableInteractionSource() }, indication = null) { s.hide() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(entered, enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 2 } + fadeIn()) {
            Surface(
                shape = RoundedCornerShape(36.dp),
                color = scheme.surfaceContainer,
                tonalElevation = 4.dp,
                shadowElevation = 24.dp,
                modifier = Modifier
                    .padding(horizontal = 10.dp, vertical = 10.dp)
                    .navigationBarsPadding()
                    // Only make room for *our* keyboard: another window's IME (e.g. Morphy's home bar) must not move us.
                    .then(if (fieldFocused) Modifier.imePadding() else Modifier)
                    .fillMaxWidth()
                    .heightIn(max = maxH)
                    .clickable(remember { MutableInteractionSource() }, indication = null) { /* swallow: don't dismiss */ },
            ) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp)) {
                    // Handle + header: swipe down to dismiss.
                    Column(
                        Modifier.fillMaxWidth().pointerInput(Unit) {
                            detectVerticalDragGestures { _, dy -> if (dy > 24) s.hide() }
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.size(width = 36.dp, height = 4.dp).background(scheme.outlineVariant, CircleShape))
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Morphy", style = MaterialTheme.typography.titleMediumEmphasized, color = scheme.onSurface)
                            Spacer(Modifier.size(8.dp))
                            s.screenApp?.let { app ->
                                Text(
                                    "Looking at $app",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = scheme.onSecondaryContainer,
                                    modifier = Modifier.background(scheme.secondaryContainer, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = { s.openMorphy() }, shapes = IconButtonDefaults.shapes()) {
                                Icon(Icons.AutoMirrored.Rounded.OpenInNew, "Continue in Morphy", tint = scheme.onSurfaceVariant)
                            }
                        }
                    }

                    // Conversation for this summon (also lands on the home canvas).
                    if (items.isEmpty()) {
                        Suggestions(s)
                    } else {
                        LazyColumn(
                            state = list,
                            modifier = Modifier.weight(1f, fill = false),
                            contentPadding = PaddingValues(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(items, key = { it.key }) { item ->
                                val heading = if (anchorToken != null && item.key == items.lastOrNull()?.key) anchor else null
                                WorkspaceHeadingAnchor(heading) {
                                Box(Modifier.animateItem().copyOnLongPress(item)) {
                                    when (item) {
                                        is CanvasItem.UserEcho -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                            Text(item.text, style = MaterialTheme.typography.bodyLarge, color = scheme.onPrimary,
                                                modifier = Modifier.widthIn(max = 280.dp).background(scheme.primary, RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp))
                                                    .padding(horizontal = 16.dp, vertical = 10.dp))
                                        }
                                        is CanvasItem.Reply -> Text(
                                            richText(item.text.ifEmpty { "…" } + if (item.streaming) " ▍" else ""),
                                            style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 4.dp),
                                        )
                                        is CanvasItem.Card -> SurfaceCard(
                                            item.surface, s.graph.catalog, settings.themedIcons,
                                            onAction = s::perform,
                                            onSubmit = { v -> s.graph.runtime.answer(item.surface.id, v) },
                                            waiting = item.surface.id in waiting,
                                        )
                                        is CanvasItem.Notice -> Text(item.text, style = MaterialTheme.typography.bodyMedium,
                                            color = if (item.error) scheme.error else scheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                                    }
                                }
                                }
                            }
                        }
                    }

                    val workspaceActive = workspace.phase == WorkspacePhase.APPROVAL || workspace.phase == WorkspacePhase.RUNNING
                    WorkspaceStrip(
                        workspace,
                        onStop = { s.graph.runtime.cancelWorkspace(it) },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    // Voice row reads the mic level itself, so ticks don't rebuild the transcript above.
                    AssistantVoiceBar(s, workspaceActive, onFieldFocus = { fieldFocused = it })
                }
            }
        }
    }
}

/** Context-aware starters: about the screen when we can see it, everyday things otherwise. */
@Composable
private fun Suggestions(s: AssistantSession) {
    val options = if (s.hasScreen) listOf(
        "Explain this screen" to "Explain what's on this screen",
        "Summarize this" to "Summarize what's on this screen",
        "Reply for me" to "Draft a good reply to this and send it",
        "Translate" to "Translate what's on this screen to English",
        "Remember this" to "Remember the important details on this screen",
    ) else listOf(
        "What did I miss?" to "Brief me on my notifications — what matters?",
        "Timer 10 min" to "timer 10 min",
        "Play some music" to "Play something relaxing",
        "Torch" to "torch",
    )
    FlowRow(Modifier.padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (label, prompt) ->
            Button(onClick = { s.perform(Action.Say(prompt)) }, shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.filledTonalButtonColors(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
