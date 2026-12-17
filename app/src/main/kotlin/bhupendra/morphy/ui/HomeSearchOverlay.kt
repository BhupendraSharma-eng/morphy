package bhupendra.morphy.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import bhupendra.morphy.device.AppEntry
import bhupendra.morphy.device.SearchResults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Floating Home search. The parent owns the scale/fade, Back, Home, and lifecycle dismissal.
 * Back leaves [HomeViewModel.input] alone so a draft survives; Send goes through [HomeViewModel.submit].
 * A picked result dismisses. Results from an older query are not shown, so a late search cannot be opened.
 */
@Composable
internal fun AnimatedVisibilityScope.HomeSearchOverlay(vm: HomeViewModel, themed: Boolean, backProgress: () -> Float, onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var field by remember {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(
            vm.input, androidx.compose.ui.text.TextRange(vm.input.length),
        ))
    }
    val apps by vm.graph.catalog.apps.collectAsState()

    var results by remember { mutableStateOf(SearchResults.Empty) }
    var settled by remember { mutableStateOf("") }
    // Held across the parent's exit animation so clearing the draft on Send doesn't flash the blank state.
    var frozenQuery by remember { mutableStateOf<String?>(null) }
    var frozenResults by remember { mutableStateOf<SearchResults?>(null) }
    var frozenSettled by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        focus.requestFocus()
        keyboard?.show()
    }

    LaunchedEffect(vm.input, apps) {
        val typed = vm.input
        if (typed.isBlank()) {
            results = SearchResults.Empty
            settled = ""
            return@LaunchedEffect
        }
        delay(40)
        val found = withContext(Dispatchers.Default) { vm.graph.search.search(typed) }
        if (vm.input != typed) return@LaunchedEffect
        results = found
        settled = typed
    }

    val query = frozenQuery ?: vm.input
    val shown = frozenResults ?: results
    val shownSettled = frozenSettled ?: settled
    val fresh = query.isNotBlank() && shownSettled == query
    val leaving = frozenQuery != null

    fun leave(picked: Boolean = false) {
        if (frozenQuery != null) return
        frozenQuery = vm.input
        frozenResults = results
        frozenSettled = settled
        if (picked) vm.input = ""
        keyboard?.hide()
        onDismiss()
    }

    fun send() {
        if (frozenQuery != null || vm.input.isBlank()) return
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        frozenQuery = vm.input
        frozenResults = results
        frozenSettled = settled
        keyboard?.hide()
        vm.submit()
        onDismiss()
    }

    Box(Modifier.fillMaxSize().semantics { paneTitle = "Search" }) {
        Box(Modifier.fillMaxSize()
            .pointerInput(Unit) { detectTapGestures { leave() } })
        val motion = MaterialTheme.motionScheme
        val anchor = TransformOrigin(0.5f, 1f)
        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .statusBarsPadding().navigationBarsPadding().imePadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .graphicsLayer {
                    transformOrigin = anchor
                    scaleX = 1f - 0.06f * backProgress()
                    scaleY = scaleX
                    alpha = 1f - 0.2f * backProgress()
                }
                .animateEnterExit(
                    enter = fadeIn(motion.fastEffectsSpec()) +
                        scaleIn(motion.defaultSpatialSpec(), initialScale = 0.92f, transformOrigin = anchor),
                    exit = fadeOut(motion.fastEffectsSpec()) +
                        scaleOut(motion.fastSpatialSpec(), targetScale = 0.96f, transformOrigin = anchor),
                ),
            shape = RoundedCornerShape(32.dp),
            color = scheme.surfaceContainerHigh.copy(alpha = 0.88f),
            contentColor = scheme.onSurface,
        ) {
          Column(Modifier.fillMaxWidth()) {
            Box(Modifier.weight(1f, fill = false).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                when {
                    query.isBlank() -> FrequentApps(vm, themed, apps, onOpen = { leave(picked = true) })
                    !shown.isEmpty -> Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                        SearchPanel(shown, vm, themed, canOpen = {
                            frozenQuery == null && vm.input == shownSettled
                        }) { leave(picked = true) }
                    }
                    fresh -> Text(
                        "Nothing on the phone matches. Send it to Morphy.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 20.dp),
                    )
                    else -> Unit
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { leave() }, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = scheme.onSurface)
                }
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = scheme.surfaceContainerHighest,
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f).padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Text(
                                "Open, ask, or do anything…",
                                style = MaterialTheme.typography.bodyLarge,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            BasicTextField(
                                value = if (field.text == query) field else androidx.compose.ui.text.input.TextFieldValue(
                                    query, androidx.compose.ui.text.TextRange(query.length),
                                ),
                                onValueChange = {
                                    if (frozenQuery == null) {
                                        field = it
                                        if (it.text != vm.input) vm.input = it.text
                                    }
                                },
                                singleLine = false,
                                maxLines = 4,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                                cursorBrush = SolidColor(scheme.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(onSend = { send() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focus)
                                    .onFocusChanged { if (it.isFocused) vm.graph.prewarm() },
                            )
                        }
                        AnimatedVisibility(
                            visible = query.isNotEmpty(),
                            enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.8f),
                            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.8f),
                        ) {
                            IconButton(
                                onClick = {
                                    if (!leaving) {
                                        field = androidx.compose.ui.text.input.TextFieldValue()
                                        vm.input = ""
                                        focus.requestFocus()
                                        keyboard?.show()
                                    }
                                },
                                shapes = IconButtonDefaults.shapes(),
                            ) { Icon(Icons.Rounded.Close, "Clear") }
                        }
                    }
                }
                AnimatedVisibility(
                    visible = query.isNotBlank(),
                    enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.8f),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.8f),
                ) {
                    FilledIconButton(
                        onClick = { send() },
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.padding(start = 8.dp).size(48.dp),
                    ) { Icon(Icons.Rounded.ArrowUpward, "Send") }
                }
            }
          }
        }
    }
}

/** Suggestions grow upward so the field stays within reach. */
@Composable
private fun FrequentApps(
    vm: HomeViewModel,
    themed: Boolean,
    apps: List<AppEntry>,
    onOpen: () -> Unit,
) {
    val frequent = remember(apps) { if (Demo.active) emptyList() else vm.graph.catalog.frequent(8) }
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (frequent.isEmpty()) {
            Text(
                "Apps you open most will show up here.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            return@Column
        }
        Text(
            "Often opened",
            style = MaterialTheme.typography.titleSmallEmphasized,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        )
        frequent.chunked(4).forEach { row ->
            Row(
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                row.forEach { app ->
                    AppTile(app, vm.graph.catalog, themed, iconSize = 52.dp, onClick = {
                        vm.graph.catalog.launch(app)
                        onOpen()
                    })
                }
            }
        }
    }
}
