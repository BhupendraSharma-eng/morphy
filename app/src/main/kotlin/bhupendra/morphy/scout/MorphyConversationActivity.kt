package bhupendra.morphy.scout

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import bhupendra.morphy.auto.UrgentAlert
import bhupendra.morphy.core.bridge.BridgeSecurityPolicy
import bhupendra.morphy.core.bridge.MorphyBridgeContract
import bhupendra.morphy.core.workspace.WorkspacePhase
import bhupendra.morphy.data.CanvasItem
import bhupendra.morphy.data.Onboarding
import bhupendra.morphy.device.DeviceTools
import bhupendra.morphy.operator.OperatorTool
import bhupendra.morphy.ui.ActivitySheet
import bhupendra.morphy.ui.AgentMood
import bhupendra.morphy.ui.CanvasItemView
import bhupendra.morphy.ui.Demo
import bhupendra.morphy.ui.EmergencyBanner
import bhupendra.morphy.ui.Entrance
import bhupendra.morphy.ui.ForYouCard
import bhupendra.morphy.ui.HomeViewModel
import bhupendra.morphy.ui.IntentBar
import bhupendra.morphy.ui.LongPressMenu
import bhupendra.morphy.ui.MorphyTheme
import bhupendra.morphy.ui.SettingsSheet
import bhupendra.morphy.ui.UiEvent
import bhupendra.morphy.ui.WorkspaceHeadingAnchor
import bhupendra.morphy.ui.WorkspaceHeadingBand
import bhupendra.morphy.ui.WorkspaceStrip
import bhupendra.morphy.ui.anchorHeading
import bhupendra.morphy.ui.buttonApproval
import bhupendra.morphy.ui.collapseDuplicateAcknowledgements
import bhupendra.morphy.ui.pinAction
import bhupendra.morphy.ui.rememberHeadingAnchor
import bhupendra.morphy.ui.workspaceAnchorToken
import kotlinx.coroutines.launch

/**
 * Explicit non-Home companion Activity for Scout Launcher3 Quickstep integration.
 *
 * Hosts active conversations, voice / live-voice capture, approvals, Settings, and Activity log
 * without declaring CATEGORY_HOME or interfering with Quickstep Home/Recents ownership.
 * Incoming intents only populate drafts or resume a conversation; they never auto-submit prompts.
 */
class MorphyConversationActivity : ComponentActivity() {

    private val vm: HomeViewModel by viewModels()
    private var showSettings by mutableStateOf(false)
    private var showActivity by mutableStateOf(false)
    private var closeOnSheetDismiss by mutableStateOf(false)
    private var pendingVoiceMode by mutableStateOf<String?>(null)

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            pendingVoiceMode = null
            vm.canvas += CanvasItem.Notice("Microphone permission is needed for voice input.", error = false)
        } else {
            val pending = pendingVoiceMode.also { pendingVoiceMode = null }
            when (pending) {
                MorphyBridgeContract.MODE_VOICE -> vm.startListening(hasMicPermission = true)
                MorphyBridgeContract.MODE_LIVE_VOICE -> vm.toggleLive(hasMic = true)
            }
        }
        vm.refreshGlance()
        vm.graph.onboarding.refresh()
        vm.noteAccessMayHaveChanged()
    }

    private val askRole = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        vm.graph.onboarding.refresh()
        vm.noteAccessMayHaveChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        applyLaunchIntent(intent)

        setContent {
            MorphyTheme {
                ConversationSurface(
                    vm = vm,
                    hasMic = ::hasMicPermission,
                    onBack = { finish() },
                    onOpenSettings = { closeOnSheetDismiss = false; showSettings = true },
                    onOpenActivity = { closeOnSheetDismiss = false; showActivity = true },
                )
                val focus = LocalFocusManager.current
                val keyboard = LocalSoftwareKeyboardController.current
                LaunchedEffect(vm.keyboardDismissals) {
                    if (vm.keyboardDismissals == 0) return@LaunchedEffect
                    focus.clearFocus(force = true)
                    keyboard?.hide()
                }
                if (showSettings) {
                    SettingsSheet(
                        vm = vm,
                        openVoice = false,
                        onDismiss = {
                            showSettings = false
                            vm.dismissKeyboard()
                            if (closeOnSheetDismiss) finish()
                        },
                        onGrantNotifications = ::openNotificationAccess,
                        onRequestPermission = { askPermission.launch(it) },
                        onMakeDefault = ::requestHomeRole,
                        onOpenActivity = { showSettings = false; showActivity = true },
                    )
                }
                if (showActivity) {
                    ActivitySheet(vm) {
                        showActivity = false
                        if (closeOnSheetDismiss) finish()
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.events.collect { e ->
                    when (e) {
                        is UiEvent.RequestPermission -> when (e.permission) {
                            DeviceTools.PERMISSION_NOTIFICATIONS -> openNotificationAccess()
                            DeviceTools.PERMISSION_USAGE -> runCatching {
                                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, android.net.Uri.parse("package:$packageName")))
                            }.recoverCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                            Onboarding.HOME_ROLE -> requestHomeRole()
                            OperatorTool.ENABLE -> runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                            else -> askPermission.launch(e.permission)
                        }
                        is UiEvent.StartActivity -> runCatching { startActivity(e.intent) }
                        UiEvent.OpenSettings -> { vm.dismissKeyboard(); showSettings = true }
                        UiEvent.OpenApps -> finish()
                        UiEvent.OpenActivity -> { showSettings = false; showActivity = true }
                        UiEvent.NeedMicPermission -> askPermission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        vm.noteAccessMayHaveChanged()
        vm.graph.onboarding.refresh()
        val voiceMode = pendingVoiceMode
        if (voiceMode != null && hasMicPermission()) {
            pendingVoiceMode = null
            when (voiceMode) {
                MorphyBridgeContract.MODE_VOICE -> vm.startListening(hasMicPermission = true)
                MorphyBridgeContract.MODE_LIVE_VOICE -> vm.toggleLive(hasMic = true)
            }
        }
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun applyLaunchIntent(intent: Intent?) {
        val req = BridgeSecurityPolicy.sanitizeLaunchRequest(
            rawMode = intent?.getStringExtra(MorphyBridgeContract.EXTRA_MODE),
            rawDraft = intent?.getStringExtra(MorphyBridgeContract.EXTRA_DRAFT),
            rawConversationId = intent?.getStringExtra(MorphyBridgeContract.EXTRA_CONVERSATION_ID),
        )
        val convId = req.conversationId
        if (convId != null) {
            vm.resumeConversation(convId)
        } else {
            vm.reopenParkedThread()
        }
        // Drafts are restored ONLY for editing — never auto-submitted on intent arrival.
        if (req.draft.isNotEmpty()) {
            vm.input = req.draft
        }
        when (req.mode) {
            MorphyBridgeContract.MODE_SETTINGS, MorphyBridgeContract.MODE_PERMISSIONS -> {
                closeOnSheetDismiss = true
                showActivity = false
                showSettings = true
            }
            MorphyBridgeContract.MODE_ACTIVITY -> {
                closeOnSheetDismiss = true
                showSettings = false
                showActivity = true
            }
            MorphyBridgeContract.MODE_VOICE, MorphyBridgeContract.MODE_LIVE_VOICE -> {
                closeOnSheetDismiss = false
                showSettings = false
                showActivity = false
                pendingVoiceMode = req.mode
                if (!hasMicPermission()) {
                    askPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            else -> {
                closeOnSheetDismiss = false
                showSettings = false
                showActivity = false
            }
        }
    }

    private fun openNotificationAccess() {
        runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    }

    private fun requestHomeRole() {
        val rm = getSystemService(RoleManager::class.java)
        if (rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
            askRole.launch(rm.createRequestRoleIntent(RoleManager.ROLE_HOME))
        }
    }
}

@Composable
private fun ConversationSurface(
    vm: HomeViewModel,
    hasMic: () -> Boolean,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenActivity: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val settings by vm.graph.settings.state.collectAsState()
    val workspace by vm.graph.runtime.workspace.collectAsState()
    val waiting by vm.graph.runtime.waiting.collectAsState()
    val realEmergency by UrgentAlert.active.collectAsState()
    val emergency = Demo.emergency ?: realEmergency.takeUnless { Demo.active }
    val realForYou by vm.graph.forYou.items.collectAsState()
    val forYou = if (Demo.active) Demo.forYou else realForYou
    val listState = rememberLazyListState()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current

    val rows = collapseDuplicateAcknowledgements(vm.canvas, workspace)
        .asReversed()
        .filterNot { it is CanvasItem.Reply && !it.streaming && it.text.isBlank() }
    val anchor = rememberHeadingAnchor()
    val anchorToken = workspaceAnchorToken(rows.firstOrNull(), workspace.phase)
    val bandPx = with(density) { WorkspaceHeadingBand.toPx() }
    val buttonsOnly = buttonApproval(rows.firstOrNull(), waiting, Demo.waiting.value)

    LaunchedEffect(workspace.phase, buttonsOnly) {
        if (workspace.phase == WorkspacePhase.APPROVAL || buttonsOnly) {
            focus.clearFocus(force = true)
            keyboard?.hide()
        }
    }
    LaunchedEffect(rows.size, anchorToken) {
        if (rows.isEmpty()) return@LaunchedEffect
        listState.animateScrollToItem(0)
        val token = anchorToken ?: return@LaunchedEffect
        if (token == anchor.consumed) return@LaunchedEffect
        if (anchor.anchorHeading(bandPx)) anchor.consumed = token
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(scheme.surface, scheme.surfaceContainerLow, scheme.surface)
                )
            )
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = scheme.onSurface)
                }
                Text(
                    "Morphy",
                    style = MaterialTheme.typography.titleLargeEmphasized,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
                AnimatedVisibility(visible = rows.isNotEmpty()) {
                    FilledTonalIconButton(onClick = { vm.clearCanvas() }, shapes = IconButtonDefaults.shapes()) {
                        Icon(Icons.Rounded.Close, "Clear conversation")
                    }
                }
                IconButton(onClick = onOpenActivity, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.Rounded.History, "Activity", tint = scheme.onSurfaceVariant)
                }
                IconButton(onClick = onOpenSettings, shapes = IconButtonDefaults.shapes()) {
                    Icon(Icons.Rounded.Tune, "Settings", tint = scheme.onSurfaceVariant)
                }
            }

            AnimatedVisibility(emergency != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                emergency?.let { EmergencyBanner(it) }
            }

            AnimatedVisibility(forYou.isNotEmpty() && emergency == null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                ForYouCard(forYou, vm, compact = rows.isNotEmpty())
            }

            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
            ) {
                items(rows, key = { it.key }) { item ->
                    val heading = if (anchorToken != null && item.key == rows.firstOrNull()?.key) anchor else null
                    Box(Modifier.animateItem()) {
                        WorkspaceHeadingAnchor(heading) {
                            Entrance(item.key, vm.entered) {
                                LongPressMenu(item, onPin = pinAction(item, vm, context)) {
                                    CanvasItemView(item, vm, settings.themedIcons)
                                }
                            }
                        }
                    }
                }
                if (rows.isEmpty()) {
                    item(key = "empty-prompt") {
                        Text(
                            if (vm.mood == AgentMood.Listening) "Listening… speak naturally."
                            else "Ask Morphy anything, or tap the orb to talk.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                        )
                    }
                }
            }

            WorkspaceStrip(
                workspace,
                onStop = { vm.graph.runtime.cancelWorkspace(it) },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            IntentBar(
                vm = vm,
                barText = vm.input,
                onLauncher = false,
                hasMic = hasMic,
                onOpenApps = onBack,
                workspacePhase = workspace.phase,
                buttonApproval = buttonsOnly,
                onSearch = {},
            )
        }
    }
}
