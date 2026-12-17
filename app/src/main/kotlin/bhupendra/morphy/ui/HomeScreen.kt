package bhupendra.morphy.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.TileMode
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.background
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.runtime.CompositionLocalProvider
import bhupendra.morphy.LocalHomeTargets
import bhupendra.morphy.HomeIconTargets
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import bhupendra.morphy.auto.Emergency
import bhupendra.morphy.core.workspace.WorkspacePhase
import bhupendra.morphy.data.CanvasItem
import bhupendra.morphy.auto.UrgentAlert
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

@Composable
fun HomeScreen(
    homeTargets: HomeIconTargets,
    vm: HomeViewModel,
    hasMic: () -> Boolean,
    onOpenApps: () -> Unit,
    onOpenSettings: () -> Unit,
    onAddWidget: (android.appwidget.AppWidgetProviderInfo) -> Unit = {},
) {
    val settings by vm.graph.settings.state.collectAsState()
    val workspace by vm.graph.runtime.workspace.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val listState = rememberLazyListState()
    val headerWasCompact = remember { androidx.compose.runtime.mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme

    // Back clears what you typed / stops listening. It never stops the agent — Stop does.
    BackHandler(enabled = vm.input.isNotEmpty() || vm.mood == AgentMood.Listening) {
        if (vm.mood == AgentMood.Listening) vm.stopListening()
        vm.input = ""
    }

    // Swipe up → apps (the drawer follows your finger); swipe down → notification shade.
    // A conversation long enough to scroll owns its swipes: at its ends it just stretches ("that's everything"), and
    // the drawer comes from the input bar, the shade from the clock. Otherwise, swipe anywhere.
    // Plain areas use verticalSwipe; scrollables hand over only the overscroll they can't use (SwipeConnection).
    val density = androidx.compose.ui.platform.LocalDensity.current
    val homeSwipe = remember(vm.drawer) {
        HomeSwipe(vm.drawer, shadeAfterPx = with(density) { 56.dp.toPx() }, shadeFlingPx = with(density) { 700.dp.toPx() }) {
            bhupendra.morphy.device.SystemUi.expandNotifications(context)
        }
    }
    val homeScroll = remember(homeSwipe) { SwipeConnection(homeSwipe) }
    // A conversation only owns swipes when there's something to scroll; one that fits on screen has no "more" to
    // nudge about, so the whole home stays a swipe surface.
    // A calm home should fit on one screen, never scroll. If the glance + player don't fit under the big clock,
    // the clock steps down to the slim date row (the status bar has the time) — and comes back once there's room.
    // The extra space it needs is the hysteresis, so it can't flip-flop.
    val clockExtraPx = with(density) { 96.dp.roundToPx() }
    val roomForClock by remember {
        androidx.compose.runtime.derivedStateOf {
            val li = listState.layoutInfo
            val items = li.visibleItemsInfo
            if (items.isEmpty()) true
            else if (items.size < li.totalItemsCount) false
            else {
                val spacing = with(density) { 12.dp.roundToPx() }
                val content = items.sumOf { it.size } + spacing * (items.size - 1) + li.beforeContentPadding + li.afterContentPadding
                content <= li.viewportSize.height - (if (headerWasCompact.value) clockExtraPx else 0)
            }
        }
    }
    val freeSwipe by remember { androidx.compose.runtime.derivedStateOf { !listState.canScrollForward && !listState.canScrollBackward } }

    // Pages: Spaces ← Home → Conversations (swipe right for Spaces, left for Conversations).
    // Home / back / resuming always return to home.
    val pager = androidx.compose.foundation.pager.rememberPagerState(initialPage = HOME_PAGE) { 3 }
    val pageScope = rememberCoroutineScope()
    // Leaving a page takes its keyboard with it: the input bar's focus doesn't follow you to Spaces or Conversations.
    val pageFocus = androidx.compose.ui.platform.LocalFocusManager.current
    val pageKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    var searching by remember { mutableStateOf(false) }
    var searchSession by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var barSnapshot by remember { mutableStateOf("") }
    val onLauncher = (vm.launcherCalm && !Demo.active) || vm.canvas.isEmpty()
    // Only the render layer reads animated progress. Keep the pager out of the animation loop.
    val backdrop = rememberGraphicsLayer()
    val blurSteps = remember(density) {
        Array(7) { step ->
            val radius = with(density) { step.dp.toPx() / 3f }
            if (step == 0) null else BlurEffect(radius, radius, TileMode.Clamp)
        }
    }
    val blurProgress = androidx.compose.animation.core.animateFloatAsState(
        if (searching) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "Home search blur",
    )
    val barText = if (searching) barSnapshot else vm.input
    fun closeSearch() {
        if (!searching) return
        searching = false
        pageFocus.clearFocus(force = true)
        pageKeyboard?.hide()
    }
    LaunchedEffect(onLauncher) { if (!onLauncher) closeSearch() }
    LaunchedEffect(vm.keyboardDismissals) { closeSearch() }
    LaunchedEffect(pager) {
        var last = pager.targetPage
        androidx.compose.runtime.snapshotFlow { pager.targetPage }.collect { p ->
            if (p != last) { pageFocus.clearFocus(force = true); pageKeyboard?.hide() }
            last = p
        }
    }
    // Entering an approval hides the keyboard so the first tap reaches Allow or Cancel.
    LaunchedEffect(workspace.phase) {
        if (workspace.phase == WorkspacePhase.APPROVAL) {
            closeSearch()
            pageFocus.clearFocus(force = true)
            pageKeyboard?.hide()
        }
    }
    LaunchedEffect(pager) { vm.homeRequests.collect { closeSearch(); if (pager.currentPage != HOME_PAGE) pager.animateScrollToPage(HOME_PAGE) } }
    LaunchedEffect(pager) { vm.spacesRequests.collect { closeSearch(); pager.animateScrollToPage(0) } }
    BackHandler(enabled = pager.currentPage != HOME_PAGE) { pageScope.launch { pager.animateScrollToPage(HOME_PAGE) } }

    Box(
        Modifier
            .fillMaxSize()
            // Legibility scrim over the live wallpaper, heavier where content lives.
            .background(Brush.verticalGradient(listOf(
                scheme.scrim.copy(alpha = 0.10f), scheme.surface.copy(alpha = 0.45f), scheme.surface.copy(alpha = 0.82f),
            )))
    ) {
      // Cold start: compose only home first; Spaces (live widgets) and Conversations are prepared right after the first
      // frame, so swiping to them is still instant but they don't delay the launch.
      var sidePages by remember { mutableStateOf(0) }
      LaunchedEffect(Unit) {
          androidx.compose.runtime.withFrameNanos { }
          bhupendra.morphy.Startup.mark("home composed")
          kotlinx.coroutines.delay(250); sidePages = 1
      }
      androidx.compose.foundation.pager.HorizontalPager(pager, Modifier.fillMaxSize().drawWithContent {
          val blur = blurSteps[(blurProgress.value.coerceIn(0f, 1f) * blurSteps.lastIndex + 0.5f).toInt()]
          if (blur == null) {
              drawContent()
          } else {
              // Blur one ninth as many pixels. The overlay and editor stay at native resolution.
              val reduced = IntSize((size.width.toInt() + 2) / 3, (size.height.toInt() + 2) / 3)
              backdrop.renderEffect = blur
              backdrop.record(size = reduced) {
                  scale(1f / 3f, pivot = Offset.Zero) { this@drawWithContent.drawContent() }
              }
              scale(3f, pivot = Offset.Zero) { drawLayer(backdrop) }
          }
      }.then(if (searching) Modifier.clearAndSetSemantics { } else Modifier), userScrollEnabled = !searching, beyondViewportPageCount = sidePages) { page ->
        if (page == 0) { SpacesPage(vm, onAddWidget); return@HorizontalPager }
        if (page == 2) { ConversationsPage(vm, onDone = { pageScope.launch { pager.animateScrollToPage(HOME_PAGE) } }); return@HorizontalPager }
        Box(
            Modifier
                .fillMaxSize()
                .verticalSwipe(homeSwipe)
                // Double-tap empty home to sleep. Cards, chips and buttons handle their own taps first, so only taps on
                // the wallpaper, clock and blank space reach this.
                .pointerInput(settings.doubleTapSleep) {
                    if (settings.doubleTapSleep) detectTapGestures(onDoubleTap = { vm.sleepScreen() })
                }
        ) {
        // Only an editor inside a Home card may resize Home, including during search exit.
        var homeFocused by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
            .onFocusChanged { homeFocused = it.hasFocus }.focusGroup()
            .then(if (homeFocused && !searching) Modifier.imePadding() else Modifier)) {
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            val typing = homeFocused && !searching && androidx.compose.foundation.layout.WindowInsets.isImeVisible
            val parked = vm.launcherCalm && !Demo.active
            val showHome = onLauncher
            val offer = if (parked && barText.isEmpty()) vm.resumeOffer else null
            val clockExpanded = showHome && !typing && roomForClock
            androidx.compose.runtime.SideEffect { headerWasCompact.value = !clockExpanded }
            Header(
                onOpenSettings = onOpenSettings,
                onClear = { vm.clearCanvas() },
                showClear = !showHome,
                expanded = clockExpanded,
            )

            val realEmergency by UrgentAlert.active.collectAsState()
            val emergency = Demo.emergency ?: realEmergency.takeUnless { Demo.active }
            AnimatedVisibility(emergency != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                emergency?.let { EmergencyBanner(it) }
            }

            // What people need from you — first thing you see when you pick up the phone.
            val realForYou by vm.graph.forYou.items.collectAsState()
            val forYou = if (Demo.active) Demo.forYou else realForYou
            AnimatedVisibility(forYou.isNotEmpty() && emergency == null,
                enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Box(if (freeSwipe) Modifier.nestedScroll(homeScroll) else Modifier) {
                    ForYouCard(forYou, vm, compact = !showHome)
                }
            }

            val realPlayers by vm.graph.media.players.collectAsState()
            val players = if (Demo.active) emptyList() else realPlayers
            // Newest first. A card is scrolled on screen, then anchored at its heading so the answer is not left above the fold.
            val waiting by vm.graph.runtime.waiting.collectAsState()
            val rows = if (parked) emptyList() else collapseDuplicateAcknowledgements(vm.canvas, workspace)
                .asReversed()
                .filterNot { it is CanvasItem.Reply && !it.streaming && it.text.isBlank() }
            val anchor = rememberHeadingAnchor()
            val anchorToken = workspaceAnchorToken(rows.firstOrNull(), workspace.phase)
            val bandPx = with(density) { WorkspaceHeadingBand.toPx() }
            val buttonsOnly = buttonApproval(rows.firstOrNull(), waiting, Demo.waiting.value)
            LaunchedEffect(buttonsOnly) {
                if (buttonsOnly) {
                    closeSearch()
                    pageFocus.clearFocus(force = true)
                    pageKeyboard?.hide()
                }
            }
            LaunchedEffect(rows.size, anchorToken) {
                if (rows.isEmpty()) return@LaunchedEffect
                listState.animateScrollToItem(0)
                val token = anchorToken ?: return@LaunchedEffect
                if (token == anchor.consumed) return@LaunchedEffect
                if (anchor.anchorHeading(bandPx)) anchor.consumed = token
            }
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.weight(1f).fillMaxWidth()
                    .then(if (freeSwipe) Modifier.nestedScroll(homeScroll) else Modifier),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
            ) {
                // Blank finished replies (older conversations saved one before a tool call) aren't shown.
                items(rows, key = { it.key }) { item ->
                    val heading = if (anchorToken != null && item.key == rows.firstOrNull()?.key) anchor else null
                    Box(Modifier.animateItem(
                        fadeInSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                        placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        fadeOutSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                    )) {
                        WorkspaceHeadingAnchor(heading) {
                            Entrance(item.key, vm.entered) {
                                LongPressMenu(item, onPin = pinAction(item, vm, context)) { CanvasItemView(item, vm, settings.themedIcons) }
                            }
                        }
                    }
                }
                if (showHome) {
                    if (offer != null) item(key = "resume-thread") {
                        Surface(
                            onClick = { vm.reopenParkedThread() },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = scheme.surfaceContainerHigh,
                        ) {
                            Text(
                                when {
                                    workspace.phase == WorkspacePhase.APPROVAL -> "Review request"
                                    offer.draft.isNotEmpty() -> "Resume draft"
                                    else -> "Resume conversation"
                                } + " · " + offer.title,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                    // Media sits nearest the thumb (reverse layout: first item is lowest), under the glance.
                    if (players.isNotEmpty()) item(key = "now-playing") {
                        Box(Modifier.animateItem()) { NowPlaying(players, vm.graph.media) }
                    }
                    vm.glance?.let { g ->
                        item(key = "glance") {
                            Entrance("glance", vm.entered) {
                                val exposed = !searching && pager.settledPage == HOME_PAGE &&
                                    !pager.isScrollInProgress && !listState.isScrollInProgress
                                CompositionLocalProvider(LocalHomeTargets provides homeTargets.takeIf { exposed }) {
                                    SurfaceCard(g, vm.graph.catalog, settings.themedIcons, onAction = { vm.perform(it) })
                                }
                            }
                        }
                    }
                }
            }

            // The bar still accepts the drawer swipe while its central tap target opens search.
            // The workspace row sits in the layout, not over it, and disappears while nothing is running.
            Box(Modifier.fillMaxWidth().nestedScroll(homeScroll)) {
                Column(Modifier.fillMaxWidth()) {
                    WorkspaceStrip(
                        workspace,
                        onStop = { vm.graph.runtime.cancelWorkspace(it) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    IntentBar(vm, barText, showHome, hasMic, onOpenApps, workspace.phase, buttonsOnly) {
                        if (!searching && vm.drawer.value == 0f) {
                            barSnapshot = vm.input
                            searchSession++
                            searching = true
                        }
                    }
                }
            }
        }
        }
      }
        // Easter egg: a shower of Morphy's shapes, with a little haptic flourish.
        ShapeShower(vm.showerTrigger)
        val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
        LaunchedEffect(vm.showerTrigger) {
            if (vm.showerTrigger > 0) repeat(4) {
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick)
                kotlinx.coroutines.delay(90L + it * 40L)
            }
        }
        AppDrawer(vm)
        val anchor = TransformOrigin(0.5f, 0.95f)
        val motion = MaterialTheme.motionScheme
        val backProgress = remember(searchSession) { Animatable(0f) }
        androidx.compose.animation.AnimatedVisibility(
            visible = searching,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                transformOrigin = anchor
                scaleX = 1f - 0.06f * backProgress.value
                scaleY = scaleX
                alpha = 1f - 0.2f * backProgress.value
                clip = backProgress.value > 0f
                shape = RoundedCornerShape(28.dp * backProgress.value)
            },
            enter = fadeIn(motion.fastEffectsSpec()) +
                scaleIn(motion.defaultSpatialSpec(), initialScale = 0.92f, transformOrigin = anchor),
            exit = fadeOut(motion.fastEffectsSpec()) +
                scaleOut(motion.fastSpatialSpec(), targetScale = 0.96f, transformOrigin = anchor),
        ) {
            androidx.compose.runtime.key(searchSession) {
                HomeSearchOverlay(vm, settings.themedIcons, ::closeSearch)
            }
        }
        PredictiveBackHandler(enabled = searching) { events ->
            try {
                events.collect { backProgress.snapTo(it.progress) }
                closeSearch()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                pageScope.launch { backProgress.animateTo(0f, motion.fastSpatialSpec()) }
                throw cancelled
            }
        }
    }
}

/**
 * Springy pop-in for anything *new* on the canvas. Keys that already appeared (restored at launch, or scrolled
 * back into view) render settled — otherwise LazyColumn would replay the pop-in every time a card re-enters.
 */
@Composable
private fun Entrance(key: String, seen: MutableSet<String>, content: @Composable () -> Unit) {
    val p = remember { Animatable(if (seen.add(key)) 0f else 1f) }
    LaunchedEffect(Unit) { if (p.value < 1f) p.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 320f)) }
    Box(Modifier.graphicsLayer {
        alpha = p.value.coerceIn(0f, 1f)
        val s = 0.88f + 0.12f * p.value
        scaleX = s; scaleY = s
        translationY = (1f - p.value) * 48f
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
    }) { content() }
}

/** Fling a card sideways to dismiss it. */
@Composable
private fun Dismissible(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .graphicsLayer {
                translationX = offset.value
                alpha = 1f - (abs(offset.value) / (size.width.coerceAtLeast(1f))).coerceIn(0f, 0.9f)
                rotationZ = offset.value / 60f
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        scope.launch {
                            if (abs(offset.value) > size.width * 0.33f) {
                                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                offset.animateTo(if (offset.value > 0) size.width * 1.2f else -size.width * 1.2f, spring(stiffness = 600f))
                                onDismiss()
                            } else offset.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 500f))
                        }
                    },
                    onHorizontalDrag = { change, dx -> change.consume(); scope.launch { offset.snapTo(offset.value + dx) } },
                )
            }
    ) { content() }
}

@Composable
private fun CanvasItemView(item: CanvasItem, vm: HomeViewModel, themed: Boolean) {
    val scheme = MaterialTheme.colorScheme
    when (item) {
        is CanvasItem.UserEcho -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Text(
                item.text,
                style = MaterialTheme.typography.bodyLarge,
                color = scheme.onPrimary,
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .background(scheme.primary, RoundedCornerShape(24.dp, 24.dp, 6.dp, 24.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp),
            )
        }
        is CanvasItem.Reply -> Dismissible({ vm.dismiss(item.key) }) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    richText(item.text.ifEmpty { "…" } + if (item.streaming) " ▍" else ""),
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurface,
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .background(scheme.surfaceContainerHigh.copy(alpha = 0.95f), RoundedCornerShape(24.dp, 24.dp, 24.dp, 6.dp))
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                )
            }
        }
        is CanvasItem.Card -> Dismissible({ vm.dismiss(item.key) }) {
            val waiting by vm.graph.runtime.waiting.collectAsState()
            SurfaceCard(
                item.surface, vm.graph.catalog, themed,
                onAction = { vm.perform(it, from = item.key) },
                onSubmit = { values -> vm.graph.runtime.answer(item.surface.id, values) },
                waiting = item.surface.id in waiting || item.surface.id in Demo.waiting.value,
                onReadAloud = { vm.readAloud(item) }, reading = vm.readingKey == item.key,
            )
        }
        is CanvasItem.Notice -> Dismissible({ vm.dismiss(item.key) }) {
            Column(
                Modifier.fillMaxWidth()
                    .background(if (item.error) scheme.errorContainer else scheme.secondaryContainer, RoundedCornerShape(28.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(item.text, style = MaterialTheme.typography.bodyLarge,
                    color = if (item.error) scheme.onErrorContainer else scheme.onSecondaryContainer)
                item.action?.let { (label, action) ->
                    Button(onClick = { vm.perform(action) }, shapes = ButtonDefaults.shapes()) { Text(label) }
                }
            }
        }
    }
}

/** Someone needs you right now. Pulses until acknowledged. */
@Composable
private fun EmergencyBanner(e: Emergency) {
    val scheme = MaterialTheme.colorScheme
    val context = androidx.compose.ui.platform.LocalContext.current
    val haptics = LocalHapticFeedback.current
    val pulse by androidx.compose.animation.core.rememberInfiniteTransition(label = "sos").animateFloat(
        1f, 1.03f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(600), androidx.compose.animation.core.RepeatMode.Reverse),
        label = "pulse",
    )
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .graphicsLayer { scaleX = pulse; scaleY = pulse }
            .fillMaxWidth()
            .background(scheme.error, RoundedCornerShape(32.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ShapedEmoji("🚨", androidx.compose.material3.MaterialShapes.SoftBurst, size = 44.dp)
            Column(Modifier.weight(1f)) {
                Text("${e.who} needs you", style = MaterialTheme.typography.titleLargeEmphasized, color = scheme.onError)
                Text("${e.reason} · ${e.app}", style = MaterialTheme.typography.labelLarge, color = scheme.onError.copy(alpha = 0.85f))
            }
        }
        Text("“${e.message}”", style = MaterialTheme.typography.bodyLarge, color = scheme.onError, maxLines = 4)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    UrgentAlert.acknowledge(context)
                    e.open?.let { bhupendra.morphy.device.PendingIntents.sendFromForeground(context, it) }
                },
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.buttonColors(containerColor = scheme.onError, contentColor = scheme.error),
                modifier = Modifier.weight(1f),
            ) { Text("Open chat") }
            Button(
                onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); UrgentAlert.acknowledge(context) },
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.buttonColors(containerColor = scheme.errorContainer, contentColor = scheme.onErrorContainer),
                modifier = Modifier.weight(1f),
            ) { Text("I'm on it") }
        }
    }
}

@Composable
private fun Header(onOpenSettings: () -> Unit, onClear: () -> Unit, showClear: Boolean, expanded: Boolean, modifier: Modifier = Modifier) {
    val now by produceState(LocalDateTime.now()) {
        while (true) { value = LocalDateTime.now(); delay(1000L * (60 - value.second).coerceAtLeast(1)) }
    }
    val scheme = MaterialTheme.colorScheme
    val context = androidx.compose.ui.platform.LocalContext.current
    val clock = remember(now.hour) {
        DateTimeFormatter.ofPattern(if (android.text.format.DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm")
    }
    // Expanded on a calm home: the big clock is the glance. Collapsed whenever something's happening: one slim row
    // with the date only — the status bar already shows the time, so it's never on screen twice while you work.
    Row(
        modifier.fillMaxWidth()
            .padding(start = 24.dp, end = 12.dp, top = if (expanded) 20.dp else 4.dp, bottom = 4.dp)
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        verticalAlignment = if (expanded) Alignment.Top else Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            AnimatedVisibility(expanded,
                enter = fadeIn() + expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec(), expandFrom = Alignment.Top),
                exit = fadeOut() + shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec(), shrinkTowards = Alignment.Top)) {
                Text(now.format(clock), style = MaterialTheme.typography.displayLargeEmphasized, color = scheme.onSurface)
            }
            Text(
                now.format(DateTimeFormatter.ofPattern(if (expanded) "EEEE, d MMMM" else "EEE, d MMM")),
                style = if (expanded) MaterialTheme.typography.titleMediumEmphasized else MaterialTheme.typography.titleSmallEmphasized,
                color = scheme.onSurfaceVariant,
            )
        }
        AnimatedVisibility(showClear, enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
            FilledTonalIconButton(onClick = onClear, shapes = IconButtonDefaults.shapes()) { Icon(Icons.Rounded.Close, "Clear canvas") }
        }
        IconButton(onClick = onOpenSettings, shapes = IconButtonDefaults.shapes()) { Icon(Icons.Rounded.Tune, "Settings", tint = scheme.onSurfaceVariant) }
    }
}

@Composable
private fun IntentBar(
    vm: HomeViewModel,
    barText: String,
    onLauncher: Boolean,
    hasMic: () -> Boolean,
    onOpenApps: () -> Unit,
    workspacePhase: WorkspacePhase,
    buttonApproval: Boolean,
    onSearch: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    // While a decision or a running workspace task is on screen, its own control is the only Stop.
    val workspaceBusy = buttonApproval || workspacePhase == WorkspacePhase.APPROVAL || workspacePhase == WorkspacePhase.RUNNING
    val busy = !workspaceBusy && (vm.mood is AgentMood.Thinking || vm.mood is AgentMood.Acting || vm.mood == AgentMood.Speaking)
    val orbMood = when {
        vm.mood == AgentMood.Listening || vm.mood == AgentMood.Speaking -> vm.mood
        workspacePhase == WorkspacePhase.APPROVAL || buttonApproval -> AgentMood.Idle
        else -> vm.mood
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AnimatedVisibility((vm.mood is AgentMood.Acting && !workspaceBusy) || vm.mood == AgentMood.Listening, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            val label = when (val m = vm.mood) { is AgentMood.Acting -> m.label + "…"; AgentMood.Listening -> "Listening…"; else -> "" }
            Text(label, style = MaterialTheme.typography.labelLargeEmphasized, color = scheme.primary, modifier = Modifier.padding(start = 20.dp))
        }

        // Home opens search. An active thread keeps its editor below the message list.
        Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(34.dp),
            color = scheme.surfaceContainerHighest,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth().heightIn(min = 68.dp)
                .animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec()),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
                // The orb is the voice button: tap to talk (tap again to finish); hold for hands-free (Gemini Live).
                val liveState by vm.graph.live.state.collectAsState()
                val handsFree = liveState != bhupendra.morphy.agent.LiveSession.State.Off
                Box(
                    Modifier.size(52.dp).combinedClickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); vm.toggleLive(hasMic()) },
                    ) {
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                        when {
                            handsFree -> vm.toggleLive(hasMic())
                            vm.mood == AgentMood.Listening -> vm.stopListening()
                            else -> vm.startListening(hasMic())
                        }
                    },
                    contentAlignment = Alignment.Center,
                ) { AgentOrb(orbMood, vm.voiceLevel, size = 44.dp) }

                Spacer(Modifier.size(10.dp))
                if (!onLauncher) {
                    BasicTextField(
                        value = vm.input,
                        onValueChange = { vm.input = it },
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                        cursorBrush = SolidColor(scheme.primary),
                        maxLines = 5,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (!busy && vm.input.isNotBlank()) vm.submit()
                        }),
                        decorationBox = { editor ->
                            Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                                if (vm.input.isEmpty()) Text(
                                    "Message Morphy", style = MaterialTheme.typography.bodyLarge,
                                    color = scheme.onSurfaceVariant,
                                )
                                editor()
                            }
                        },
                    )
                } else {
                    Box(Modifier.weight(1f).heightIn(min = 52.dp)
                        .semantics { contentDescription = "Search apps and ask Morphy" }
                        .clickable(onClickLabel = "Search", onClick = onSearch)
                        .padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                        val liveCaption by vm.graph.live.caption.collectAsState()
                        Text(
                            if (barText.isNotEmpty()) barText else
                            if (handsFree) liveCaption.ifBlank { "Hands-free · tap the orb to end" }.let { c ->
                                val usd by vm.graph.live.sessionUsd.collectAsState()
                                if (usd >= 0.005) "$c  ·  ≈ \$${"%.2f".format(usd)}" else c
                            }
                            else if (vm.mood == AgentMood.Listening) "Go ahead, I'm listening"
                            else if (!vm.graph.settings.state.collectAsState().value.aiEnabled) "Open an app, call, set an alarm…"
                            else "What do you want to do?",
                            style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant,
                            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }

                }

                Spacer(Modifier.size(12.dp))   // breathing room between the text and the button
                val popSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
                AnimatedContent(
                    targetState = when { busy -> 2; barText.isNotBlank() -> 1; else -> 0 },
                    transitionSpec = { (scaleIn(popSpec) + fadeIn()) togetherWith (scaleOut() + fadeOut()) },
                    label = "barAction",
                ) { state ->
                    when (state) {
                        2 -> FilledTonalIconButton(onClick = { vm.stop() }, shapes = IconButtonDefaults.shapes(), modifier = Modifier.size(52.dp)) { Icon(Icons.Rounded.Stop, "Stop") }
                        1 -> FilledIconButton(
                            onClick = { haptics.performHapticFeedback(HapticFeedbackType.Confirm); vm.submit() },
                            shapes = IconButtonDefaults.shapes(),
                            modifier = Modifier.size(52.dp),
                        ) { Icon(Icons.Rounded.ArrowUpward, "Send") }
                        else -> FilledTonalIconButton(
                            onClick = { haptics.performHapticFeedback(HapticFeedbackType.ContextClick); onOpenApps() },
                            shapes = IconButtonDefaults.shapes(),
                            modifier = Modifier.size(52.dp),
                        ) { Icon(Icons.Rounded.Apps, "All apps") }
                    }
                }
            }
        }
    }
}

private const val HOME_PAGE = 1

/** "Keep track of this" for finished cards and replies (questions still waiting for an answer aren't keepable). */
private fun pinAction(item: bhupendra.morphy.data.CanvasItem, vm: HomeViewModel, context: android.content.Context): (() -> Unit)? {
    val keepable = when (item) {
        is bhupendra.morphy.data.CanvasItem.Card -> item.surface.form == null
        is bhupendra.morphy.data.CanvasItem.Reply -> !item.streaming
        else -> false
    }
    if (!keepable) return null
    return {
        android.widget.Toast.makeText(context, "Adding to Spaces…", android.widget.Toast.LENGTH_SHORT).show()
        vm.keepTrackOf(item) { msg -> android.widget.Toast.makeText(context, msg.replaceFirstChar { it.uppercase() }, android.widget.Toast.LENGTH_SHORT).show() }
    }
}
