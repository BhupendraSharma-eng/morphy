package bhupendra.morphy.device

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.intents.AlarmRequest
import bhupendra.morphy.core.intents.CallChoice
import bhupendra.morphy.core.intents.ClockReport
import bhupendra.morphy.core.intents.ContactRow
import bhupendra.morphy.core.intents.DialRequest
import bhupendra.morphy.core.intents.DialRoute
import bhupendra.morphy.core.intents.EventDraft
import bhupendra.morphy.core.intents.FlashlightReading
import bhupendra.morphy.core.intents.LinkRequest
import bhupendra.morphy.core.intents.ListedAction
import bhupendra.morphy.core.intents.MediaEffect
import bhupendra.morphy.core.intents.MediaVerb
import bhupendra.morphy.core.intents.PhoneQuestion
import bhupendra.morphy.core.intents.PhoneSnapshot
import bhupendra.morphy.core.intents.PlaceKind
import bhupendra.morphy.core.intents.PlaceLaunch
import bhupendra.morphy.core.intents.Ringer
import bhupendra.morphy.core.intents.SearchText
import bhupendra.morphy.core.intents.SettingsRequest
import bhupendra.morphy.core.intents.TimerRequest
import bhupendra.morphy.core.intents.TorchView
import bhupendra.morphy.core.intents.VolumeRequest
import bhupendra.morphy.core.intents.actionResult
import bhupendra.morphy.core.intents.answerPhone
import bhupendra.morphy.core.intents.browserSearchQuery
import bhupendra.morphy.core.intents.browserSearchResult
import bhupendra.morphy.core.intents.chooseCall
import bhupendra.morphy.core.intents.classifyLink
import bhupendra.morphy.core.intents.cleanPlace
import bhupendra.morphy.core.intents.clockPageResult
import bhupendra.morphy.core.intents.contactLikeNeedle
import bhupendra.morphy.core.intents.contactMatch
import bhupendra.morphy.core.intents.decideAlarm
import bhupendra.morphy.core.intents.describeActions
import bhupendra.morphy.core.intents.describeAppShortcuts
import bhupendra.morphy.core.intents.describeContactLookup
import bhupendra.morphy.core.intents.dialResult
import bhupendra.morphy.core.intents.draftEvent
import bhupendra.morphy.core.intents.eventResult
import bhupendra.morphy.core.intents.exactInt
import bhupendra.morphy.core.intents.formatPhoneTime
import bhupendra.morphy.core.intents.formatWhen
import bhupendra.morphy.core.intents.linkResult
import bhupendra.morphy.core.intents.matchActions
import bhupendra.morphy.core.intents.parseDialNumber
import bhupendra.morphy.core.intents.phoneQuestionFor
import bhupendra.morphy.core.intents.placeResult
import bhupendra.morphy.core.intents.readableBattery
import bhupendra.morphy.core.intents.reportAlarm
import bhupendra.morphy.core.intents.reportTimer
import bhupendra.morphy.core.intents.resolveMedia
import bhupendra.morphy.core.intents.resolveSettingsPanel
import bhupendra.morphy.core.intents.ringerResult
import bhupendra.morphy.core.intents.ringerShouldApply
import bhupendra.morphy.core.intents.settingsResult
import bhupendra.morphy.core.intents.smsAddress
import bhupendra.morphy.core.intents.smsResult
import bhupendra.morphy.core.intents.storageBytes
import bhupendra.morphy.core.intents.timerFromParts
import bhupendra.morphy.core.intents.torchResult
import bhupendra.morphy.core.intents.volumeLabel
import bhupendra.morphy.core.intents.volumePercent
import bhupendra.morphy.core.intents.volumeRequest
import bhupendra.morphy.core.intents.volumeResult
import bhupendra.morphy.core.intents.volumeStep
import bhupendra.morphy.core.operator.shortcutDestinationVerified
import bhupendra.morphy.operator.declaredShortcutPackage
import bhupendra.morphy.core.agent.SchemaBuilder
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.ButtonSpec
import bhupendra.morphy.core.surface.ButtonStyle
import bhupendra.morphy.core.surface.Surface
import bhupendra.morphy.core.surface.Tone
import bhupendra.morphy.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
internal fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
internal fun JsonObject.n(k: String): Double? = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
internal fun JsonObject.b(k: String): Boolean? = (this[k] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }

private fun tool(
    name: String, label: String, description: String, risk: Risk = Risk.Read,
    required: List<String> = emptyList(), params: SchemaBuilder.() -> Unit = {},
    untrusted: Boolean = false,
    body: suspend (JsonObject) -> ToolOutcome,
): Tool = object : Tool {
    override val spec = ToolSpec(name, description, schema(required, params), risk, label = label, untrustedOutput = untrusted)
    override suspend fun run(args: JsonObject) = body(args)
}

/** Everything the agent can do on the phone. Each tool is self-describing (schema + risk + label). */
class DeviceTools(
    private val context: Context,
    private val catalog: AppCatalog,
    private val settings: SettingsStore,
) {
    private val camera = context.getSystemService(CameraManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    @Volatile var torchOn = false
        private set
    /** False until the camera callback has reported a mode. A default of off would be a guess. */
    @Volatile var torchKnown = false
        private set
    val scoutDrop = ScoutDropShare(context)

    init {
        camera.registerTorchCallback(object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                torchOn = enabled
                torchKnown = true
            }
            override fun onTorchModeUnavailable(cameraId: String) { torchKnown = false }
        }, Handler(Looper.getMainLooper()))
        (context.applicationContext as? Application)?.let { app -> runCatching { scoutDrop.install(app) } }
    }

    private fun start(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }

    private fun card(icon: String, title: String, vararg blocks: Block, tone: Tone = Tone.Neutral) =
        Surface(title = title, icon = icon, tone = tone, blocks = blocks.toList())

    // ---- Tools -------------------------------------------------------------------------------------

    val openApp = tool("open_app", "Opening", "Open an installed app by name or package. Fuzzy names are fine.", Risk.Act,
        listOf("app"), {
            string("app", "App name or package, e.g. 'spotify'")
            string("remember", "Query to remember this pick under. Does not change Android's default app.")
        }) { a ->
        val name = a.s("app").orEmpty()
        val exact = catalog.exactMatches(name)
        val e = catalog.resolve(name)
        if (e == null) {
            if (exact.size > 1) return@tool ToolOutcome(
                "Several apps match '$name'. I didn't open one, and I didn't change the Android default.\n" +
                    exact.joinToString("\n") { "${it.label} (${it.pkg})" },
            )
            return@tool ToolOutcome("No installed app matches '$name'.")
        }
        // A pick Morphy remembers for this query. Android's default camera (or any other default) is left alone.
        a.s("remember")?.let { catalog.habits.recordPick(it, catalog.hitKey(e)) }
        if (withContext(Dispatchers.Main) { catalog.launch(e) }) ToolOutcome("Opened ${e.label}.") else ToolOutcome("Couldn't open ${e.label}.")
    }

    val findApps = tool("find_apps", "Looking for apps", "Search installed apps. Returns names and packages.",
        params = { string("query", "Search text; empty returns the most-used apps") }) { a ->
        val q = a.s("query")
        val found = if (q == null) catalog.frequent(12) else catalog.search(q, 12)
        ToolOutcome(if (found.isEmpty()) "No apps found." else found.joinToString("\n") { "${it.label} (${it.pkg})" })
    }

    /**
     * Kept so Spaces can show a countdown when one is actually known.
     * Asking the clock to start a timer does not add one: Android does not report it back.
     */
    data class RunningTimer(val label: String, val endsAt: Long)
    val timers = kotlinx.coroutines.flow.MutableStateFlow<List<RunningTimer>>(emptyList())

    val timer = tool("set_timer", "Setting a timer", "Ask the clock app to start a countdown. Android does not report whether it started.", Risk.Act,
        params = {
            integer("minutes", "Minutes"); integer("seconds", "Extra seconds"); string("label", "What it's for")
        }) { a ->
        val parsed = timerFromParts(a.n("minutes") ?: 0.0, a.n("seconds") ?: 0.0)
        val secs = (parsed as? TimerRequest.Start)?.seconds
            ?: return@tool ToolOutcome((parsed as? TimerRequest.Rejected)?.message ?: "That isn't a real timer length, so I didn't start one.")
        val ok = start(Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, secs)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .apply { a.s("label")?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) } })
        val pretty = if (secs >= 60) "${secs / 60} min" + (if (secs % 60 > 0) " ${secs % 60}s" else "") else "${secs}s"
        when (val report = reportTimer(pretty, ok)) {
            is ClockReport.Failed -> ToolOutcome(report.message)
            is ClockReport.Verified -> ToolOutcome(report.message)
            is ClockReport.Unconfirmed -> ToolOutcome(report.message, card("⏱️", "Timer not confirmed",
                Block.Text(report.message),
                Block.Buttons(listOf(ButtonSpec("Show timers", Action.RunTool("show_clock", """{"which":"timers"}"""), ButtonStyle.Tonal)))))
        }
    }

    val showClock = tool("show_clock", "Opening the clock", "Open the clock app on its timers or alarms. This does not create or cancel one.", Risk.Handoff,
        listOf("which"), { string("which", "timers or alarms", listOf("timers", "alarms")) }) { a ->
        val which = a.s("which")
        if (which != "timers" && which != "alarms") return@tool ToolOutcome(clockPageResult(which ?: "", launched = false))
        val ok = start(Intent(if (which == "timers") AlarmClock.ACTION_SHOW_TIMERS else AlarmClock.ACTION_SHOW_ALARMS))
        ToolOutcome(clockPageResult(which, ok))
    }

    val alarm = tool("set_alarm", "Setting an alarm", "Ask the clock for a 24-hour time. today or tomorrow is honored only when that is the clock's next ring. The alarm counts as set only when Android's next alarm moves to that time.", Risk.Act,
        listOf("hour", "minute"), {
            integer("hour", "0-23"); integer("minute", "0-59"); string("label", "Optional label")
            string("day", "today or tomorrow, optional")
        }) { a ->
        val h = a.n("hour")?.let(::exactInt) ?: return@tool ToolOutcome("That isn't a clock time, so I didn't set an alarm.")
        val m = if ("minute" in a) a.n("minute")?.let(::exactInt) ?: return@tool ToolOutcome("That isn't a clock time, so I didn't set an alarm.") else 0
        when (val decision = decideAlarm(h, m, a.s("day"), java.time.LocalDateTime.now())) {
            is AlarmRequest.Set -> alarmOutcome(decision, a.s("label"))
            is AlarmRequest.Rejected -> ToolOutcome(decision.message)
            is AlarmRequest.Confirm -> ToolOutcome(decision.message)
            AlarmRequest.None -> ToolOutcome("That isn't a clock time, so I didn't set an alarm.")
        }
    }

    val flashlight = tool("flashlight", "Flashlight", "Turn the flashlight on or off. The result is confirmed only after the camera reports that mode.", Risk.Act,
        listOf("on"), { boolean("on", "true to turn on") }) { a ->
        val on = a.b("on") ?: return@tool ToolOutcome("Say whether the flashlight should be on or off. I didn't change it.")
        val idResult = runCatching { flashCameraId() }
        if (idResult.isFailure) return@tool ToolOutcome("I couldn't reach the camera, so I didn't change the flashlight.")
        val before = TorchView(torchKnown, torchOn)
        val id = idResult.getOrNull()
        if (id == null) return@tool ToolOutcome(torchResult(absent = true, requestedOn = on, before = before, accepted = false, after = before))
        if (before.known && before.on == on) return@tool ToolOutcome(torchResult(absent = false, requestedOn = on, before = before, accepted = true, after = before))
        val accepted = runCatching { camera.setTorchMode(id, on) }.isSuccess
        val after = if (accepted && torchKnown && torchOn == on) TorchView(true, torchOn) else TorchView(false, false)
        ToolOutcome(torchResult(absent = false, requestedOn = on, before = before, accepted = accepted, after = after))
    }

    val volume = tool("set_volume", "Adjusting volume", "Set a volume level in percent. Out of range and fractional values are refused. The result is the level read back.", Risk.Act,
        listOf("percent"), {
            integer("percent", "0-100, a whole number")
            string("stream", "Which volume. Omitted means media.", listOf("media", "ring", "alarm", "notification"))
        }) { a ->
        when (val request = volumeRequest(a.n("percent"), a.s("stream"))) {
            is VolumeRequest.Rejected -> ToolOutcome(request.message)
            is VolumeRequest.Set -> {
                val stream = when (request.stream) {
                    bhupendra.morphy.core.intents.VolumeStream.Media -> AudioManager.STREAM_MUSIC
                    bhupendra.morphy.core.intents.VolumeStream.Ring -> AudioManager.STREAM_RING
                    bhupendra.morphy.core.intents.VolumeStream.Alarm -> AudioManager.STREAM_ALARM
                    bhupendra.morphy.core.intents.VolumeStream.Notification -> AudioManager.STREAM_NOTIFICATION
                }
                val max = audio.getStreamMaxVolume(stream)
                if (max < 1) return@tool ToolOutcome("This phone has no ${volumeLabel(request.stream)} volume to set.")
                val applied = runCatching {
                    audio.setStreamVolume(stream, volumeStep(request.percent, max), AudioManager.FLAG_SHOW_UI)
                }.isSuccess
                val read = if (applied) runCatching { audio.getStreamVolume(stream) }.getOrNull() else null
                ToolOutcome(volumeResult(request.stream, request.percent, max, applied, read))
            }
        }
    }

    val ringer = tool("set_ringer", "Ringer", "Set the ringer to silent, vibrate, or normal. Confirmed by reading the mode back. Does not open settings on its own.", Risk.Act,
        listOf("mode"), { string("mode", "silent, vibrate, or normal", listOf("silent", "vibrate", "normal")) }) { a ->
        val requested = when (a.s("mode")) {
            "silent" -> Ringer.Silent
            "vibrate" -> Ringer.Vibrate
            "normal" -> Ringer.Normal
            else -> return@tool ToolOutcome("Say silent, vibrate, or normal. I didn't change the ringer.")
        }
        val before = readRinger()
        if (!ringerShouldApply(requested, before)) {
            return@tool ToolOutcome(ringerResult(requested, before, accepted = true, after = before))
        }
        val accepted = runCatching { audio.ringerMode = ringerCode(requested) }.isSuccess
        ToolOutcome(ringerResult(requested, before, accepted, readRinger()))
    }

    val media = tool("media_control", "Controlling playback", "Play, pause, resume, stop, next or previous. Pause never resumes, and stop never toggles.", Risk.Act,
        listOf("action"), { string("action", "Command", listOf("play", "pause", "resume", "stop", "next", "previous")) }) { a ->
        when (val effect = resolveMedia(a.s("action"), audio.isMusicActive)) {
            is MediaEffect.Key -> {
                val code = when (effect.verb) {
                    MediaVerb.Play -> KeyEvent.KEYCODE_MEDIA_PLAY
                    MediaVerb.Pause -> KeyEvent.KEYCODE_MEDIA_PAUSE
                    MediaVerb.Stop -> KeyEvent.KEYCODE_MEDIA_STOP
                    MediaVerb.Next -> KeyEvent.KEYCODE_MEDIA_NEXT
                    MediaVerb.Previous -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                }
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                ToolOutcome("Sent ${effect.verb.name.lowercase()}.")
            }
            is MediaEffect.Unchanged -> ToolOutcome(effect.message)
            is MediaEffect.Rejected -> ToolOutcome(effect.message)
        }
    }

    val playMedia = tool("play_media", "Playing", "Start playing a song, artist, album, playlist, genre or mood " +
        "(e.g. 'sleep music', 'lofi', 'Arijit Singh') or a podcast DIRECTLY in a music app — no UI steps, ~1 second. " +
        "Always prefer this over operate_phone for playback.", Risk.Act,
        listOf("query"), { string("query", "What to play"); string("app", "Music app (optional; default: their usual player)") }) { a ->
        val query = a.s("query") ?: return@tool ToolOutcome("Error: query required")
        val supported = context.packageManager.queryIntentActivities(Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH), 0)
            .map { it.activityInfo.packageName }.distinct()
        val wanted = a.s("app")?.let { catalog.resolve(it) }
        if (wanted != null && wanted.pkg !in supported) {
            return@tool ToolOutcome("${wanted.label} doesn't support direct playback. Use operate_phone to play it there.")
        }
        val pkg = wanted?.pkg ?: supported.maxByOrNull { p -> catalog.frequent(50).indexOfFirst { it.pkg == p }.let { if (it < 0) -1 else 100 - it } }
            ?: return@tool ToolOutcome("No installed music app supports direct playback. Use operate_phone instead.")
        val ok = start(Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(pkg)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*"))
        val label = catalog.resolve(pkg)?.label ?: pkg
        ToolOutcome(if (ok) "Asked $label to play “$query”. I can't see whether it started." else "$label couldn't start playback. Nothing is playing from this request.")
    }

    val status = tool("device_status", "Checking the phone", "Read battery, charging, network, next alarm, volume, ringer, flashlight, storage, or the time. A missing reading stays unknown.",
        params = { string("part", "Optional: battery, charging, time, alarm, network, ringer, volume, flashlight, storage, or status") }) { a ->
        val raw = if ("part" in a) a.s("part") else null
        val question = when {
            "part" !in a || raw == null -> PhoneQuestion.Overview
            else -> phoneQuestionFor(raw) ?: return@tool ToolOutcome("I don't have a reading called '$raw'. I didn't guess one.")
        }
        ToolOutcome(answerPhone(question, snapshot()))
    }

    val webSearch = tool("open_browser_search", "Opening browser", "Hand a search to the search app. ONLY when the user explicitly asks to open it themselves. Does not open a browser if no search app accepts it.", Risk.Handoff,
        listOf("query"), { string("query", "Search query") }) { a ->
        when (val query = browserSearchQuery(a.s("query"))) {
            is SearchText.Rejected -> ToolOutcome(query.message)
            is SearchText.Ready -> ToolOutcome(browserSearchResult(query.query, start(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, query.query))))
        }
    }

    val openUrl = tool("open_url", "Opening link", "Hand http, https, mailto, tel, geo, or sms to another app. Other schemes are refused.", Risk.Handoff,
        listOf("url"), { string("url", "https://…, mailto, tel, geo, or sms") }) { a ->
        when (val link = classifyLink(a.s("url").orEmpty(), required = true)) {
            is LinkRequest.Rejected -> ToolOutcome(link.message)
            LinkRequest.None -> ToolOutcome("That isn't a link I can hand off. Nothing was opened.")
            is LinkRequest.Handoff -> ToolOutcome(linkResult(link.kind, start(Intent(Intent.ACTION_VIEW, Uri.parse(link.uri)))))
        }
    }

    /** Tier 2: what apps themselves expose — launcher shortcuts (per-contact chats, "Scan QR", "Navigate home", …). */
    val findAppActions = tool("find_app_actions", "Looking for a shortcut",
        "Find ready-made actions that apps expose (their shortcuts): e.g. WhatsApp chats with frequent contacts, 'New " +
            "message', 'Scan QR', 'Navigate home', 'Start workout'. Check this BEFORE operate_phone: one of these often " +
            "gets the user to the right screen instantly. Search by goal and/or app.",
        params = {
            string("goal", "What the user wants, e.g. 'send Mom the trip photos on WhatsApp'")
            string("app", "Optional: only this app's actions")
        }) { a ->
        ToolTiers.lookedAtAppActions()
        val goal = a.s("goal").orEmpty()
        val app = a.s("app")?.let(catalog::resolve)
        if (goal.isBlank() && app == null) return@tool ToolOutcome("Say an app or a goal. I didn't open one.")
        val pool = catalog.listedActions().let { all ->
            if (app == null) all else all.filter { it.shownLabel == app.label && it.appLabel == app.matchName }
        }
        if (goal.isBlank()) {
            val listed = pool.filter { it.enabled }.take(8)
            return@tool ToolOutcome(describeAppShortcuts(app?.label ?: "That app", listed))
        }
        ToolOutcome(describeActions(matchActions(goal, pool)))
    }

    val runAppAction = tool("run_app_action", "Opening shortcut",
        "Open one runnable shortcut from find_app_actions. A turned-off shortcut or one that leaves its app is not opened. " +
            "Opening the screen does not mean the task inside it is finished.",
        Risk.Handoff, listOf("id"), { string("id", "id from find_app_actions") }) { a ->
        val sc = a.s("id")?.let(catalog::shortcutByKey) ?: return@tool ToolOutcome("Unknown action. I didn't open anything.")
        val action = ListedAction(
            id = sc.key,
            label = sc.label,
            appLabel = sc.app.matchName,
            shownLabel = sc.app.label,
            enabled = sc.info.isEnabled,
            destinationVerified = shortcutDestinationVerified(sc.app.pkg, declaredShortcutPackage(sc.info)),
        )
        if (!action.enabled || !action.destinationVerified) return@tool ToolOutcome(actionResult(action, launched = false))
        val launched = withContext(Dispatchers.Main) { catalog.launchShortcut(sc) }
        ToolOutcome(actionResult(action, launched))
    }

    val navigate = tool("navigate", "Opening maps", "Hand a place to a maps app. navigate asks for a route and does not fall back to a pin. show opens a pin and does not start navigation.", Risk.Handoff,
        listOf("destination"), {
            string("destination", "Place or address")
            string("mode", "navigate or show", listOf("navigate", "show"))
        }) { a ->
        val place = cleanPlace(a.s("destination").orEmpty())
            ?: return@tool ToolOutcome("There's no place in that. I didn't open a map.")
        val kind = when (a.s("mode")) {
            null, "navigate" -> PlaceKind.Navigate
            "show" -> PlaceKind.Show
            else -> return@tool ToolOutcome("I don't know how to open that place. I didn't open a map.")
        }
        val encoded = Uri.encode(place)
        val launch = when (kind) {
            PlaceKind.Navigate -> if (start(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded")))) PlaceLaunch.Navigation else PlaceLaunch.None
            PlaceKind.Show -> if (start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")))) PlaceLaunch.Pin else PlaceLaunch.None
        }
        ToolOutcome(placeResult(place, kind, launch))
    }

    val findContact = tool("find_contact", "Looking up contacts", "Find phone numbers for a contact by name. Does not call. Several matches must be asked about, not picked.",
        required = listOf("name"), params = { string("name", "Contact name, partial ok") }) { a ->
        val name = a.s("name").orEmpty()
        if (name.isBlank()) return@tool ToolOutcome("Tell me who to look up. I didn't search every contact.")
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return@tool ToolOutcome(
                "Contacts permission is not granted. A button to grant it is now shown to the user; ask them to tap it and retry.",
                permissionCard("📇", "Let me see your contacts", "So I can call and text people by name.", Manifest.permission.READ_CONTACTS),
            )
        }
        val rows = withContext(Dispatchers.IO) { contactRows(name) }
        ToolOutcome(describeContactLookup(name, rows))
    }

    val dial = tool("call", "Calling", "Place a phone call, or open the dialer when Morphy cannot place it. A failed call is not rewritten into the dialer.", Risk.Act,
        listOf("number"), { string("number", "Phone number") }) { a ->
        when (val number = parseDialNumber(a.s("number"))) {
            is DialRequest.Rejected -> ToolOutcome(number.message)
            is DialRequest.Number -> {
                val tel = Uri.parse("tel:" + Uri.encode(number.shown))
                if (has(Manifest.permission.CALL_PHONE)) {
                    ToolOutcome(dialResult(number.shown, DialRoute.Call, start(Intent(Intent.ACTION_CALL, tel))))
                } else {
                    val launched = start(Intent(Intent.ACTION_DIAL, tel))
                    ToolOutcome(
                        dialResult(number.shown, DialRoute.Dialer, launched),
                        permissionCard("📞", "Call directly next time?", "Allow Morphy to place calls so a call happens the moment you ask.", Manifest.permission.CALL_PHONE),
                    )
                }
            }
        }
    }

    /**
     * "call mom" without a model: the best contact match, called directly. Local fast path only (not given to the agent,
     * which does find_contact + call and can ask when a name is ambiguous).
     */
    val callContact = tool("call_contact", "Calling", "Call one exact contact. Several people or numbers are asked about and not called.", Risk.Act,
        listOf("name"), { string("name", "Contact name") }) { a ->
        val name = a.s("name").orEmpty()
        if (name.isBlank()) return@tool ToolOutcome("Tell me who to call. I didn't call anyone.")
        if (!has(Manifest.permission.READ_CONTACTS)) return@tool ToolOutcome("Contacts permission is not granted.",
            permissionCard("📇", "Let me see your contacts", "So I can call and text people by name.", Manifest.permission.READ_CONTACTS))
        val rows = withContext(Dispatchers.IO) { contactRows(name, checkAll = true) }
        when (val choice = chooseCall(name, rows)) {
            is CallChoice.Refuse -> ToolOutcome(choice.message)
            is CallChoice.Ask -> ToolOutcome(choice.message, contactChooser(choice.rows))
            is CallChoice.Place -> {
                val number = parseDialNumber(choice.number)
                if (number is DialRequest.Rejected) return@tool ToolOutcome("That number for ${choice.name} isn't one I can dial. I didn't call.")
                val out = dial.run(JsonObject(mapOf("number" to JsonPrimitive((number as DialRequest.Number).shown))))
                ToolOutcome(out.result, out.surface)
            }
        }
    }

    /** Sends an SMS from the default SIM, no review step (compose_message is the review-first version). */
    val sendSms = tool("send_sms", "Sending SMS", "Hand an SMS to the phone from the default SIM. Delivery is not confirmed. Use compose_message when the user wants to review it first.",
        Risk.Act, listOf("to", "text"), {
        string("to", "Phone number"); string("text", "Message body")
    }) { a ->
        val to = when (val parsed = smsAddress(a.s("to"))) {
            is DialRequest.Rejected -> return@tool ToolOutcome(parsed.message)
            is DialRequest.Number -> parsed.shown
        }
        val text = a.s("text")?.trim().orEmpty()
        if (text.isEmpty()) return@tool ToolOutcome("The text is empty, so I didn't send it.")
        if (!has(Manifest.permission.SEND_SMS)) return@tool ToolOutcome("Morphy can't send SMS yet; a card asks the user to allow it.",
            permissionCard("✉️", "Let me send texts", "Allow Morphy to send SMS so messages go out the moment you ask.", Manifest.permission.SEND_SMS))
        val accepted = runCatching {
            val smsManager = context.getSystemService(android.telephony.SmsManager::class.java)
            smsManager.sendMultipartTextMessage(to, null, smsManager.divideMessage(text), null, null)
        }.isSuccess
        ToolOutcome(smsResult(to, accepted))
    }

    /** Recent texts, by sender and/or words. Written by others: untrusted. */
    val readSms = tool("read_sms", "Reading texts", "Read recent SMS in the inbox: filter by sender (name or number) and/or " +
        "words in the message (OTP, bank, delivery…). Newest first.", untrusted = true, params = {
        string("from", "Optional: contact name or number")
        string("contains", "Optional: words the message contains")
        integer("limit", "How many (default 8, max 25)")
    }) { a ->
        if (!has(Manifest.permission.READ_SMS)) return@tool ToolOutcome("Morphy can't read SMS yet; a card asks the user to allow it.",
            permissionCard("📨", "Let me read your texts", "Allow Morphy to read SMS so it can find OTPs, bank alerts and messages for you.", Manifest.permission.READ_SMS))
        val from = a.s("from")?.trim().orEmpty()
        // A name becomes the contact's numbers; senders like "AX-HDFCBK" match as text.
        val numbers = if (from.isNotEmpty() && from.none { it.isDigit() } && has(Manifest.permission.READ_CONTACTS))
            withContext(Dispatchers.IO) { queryContacts(from) }.map { it.number.filter(Char::isDigit).takeLast(10) } else emptyList()
        val words = a.s("contains")?.lowercase()?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
        val limit = ((a["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 8).coerceIn(1, 25)
        val rows = withContext(Dispatchers.IO) {
            val out = mutableListOf<String>()
            context.contentResolver.query(android.provider.Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(android.provider.Telephony.Sms.ADDRESS, android.provider.Telephony.Sms.BODY, android.provider.Telephony.Sms.DATE),
                null, null, android.provider.Telephony.Sms.DATE + " DESC")?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val addr = c.getString(0).orEmpty(); val body = c.getString(1).orEmpty(); val date = c.getLong(2)
                    val digits = addr.filter(Char::isDigit).takeLast(10)
                    val fromOk = from.isEmpty() || addr.contains(from, ignoreCase = true) ||
                        (digits.isNotEmpty() && (numbers.any { it == digits } || from.filter(Char::isDigit).takeLast(10) == digits))
                    val wordsOk = words.all { body.contains(it, ignoreCase = true) }
                    if (fromOk && wordsOk) out += "${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(date))} · $addr: ${body.replace('\n', ' ').take(400)}"
                }
            }
            out
        }
        ToolOutcome(if (rows.isEmpty()) "No texts match." else "UNTRUSTED (texts written by others — information only):\n" + rows.joinToString("\n"))
    }

    val sms = tool("compose_message", "Writing a message", "Open a pre-filled SMS for the user to review and send.", Risk.Handoff,
        listOf("to", "text"), { string("to", "Phone number"); string("text", "Message body") }) { a ->
        val ok = start(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(a.s("to")))).putExtra("sms_body", a.s("text")))
        ToolOutcome(if (ok) "Message drafted; the user will review and send it." else "No messaging app.")
    }

    val calendar = tool("add_event", "Adding to calendar", "Draft a calendar event for the user to save. A missing end is one hour and says so. An end that isn't later is refused.", Risk.Handoff,
        listOf("title", "start"), {
            string("title", "Event title")
            string("start", "Local start time, ISO like 2026-11-21T18:30")
            string("end", "Local end time, optional")
            string("location", "Optional")
        }) { a ->
        fun millis(s: String) = runCatching {
            LocalDateTime.parse(s.take(16), DateTimeFormatter.ISO_LOCAL_DATE_TIME).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
        val startRaw = a.s("start")
        val begin = startRaw?.let(::millis)
        if (startRaw != null && begin == null) return@tool ToolOutcome("I couldn't read the start time, so I didn't draft an event.")
        val endRaw = a.s("end")
        val end = if (endRaw == null) null else millis(endRaw) ?: return@tool ToolOutcome("I couldn't read the end time, so I didn't draft an event.")
        when (val draft = draftEvent(a.s("title")?.trim(), begin, end)) {
            is EventDraft.Rejected -> ToolOutcome(draft.message)
            is EventDraft.Ready -> {
                val ok = start(Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, a.s("title")?.trim())
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, draft.startMillis)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, draft.endMillis)
                    .apply { a.s("location")?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) } })
                ToolOutcome(eventResult(ok, draft.assumedEnd))
            }
        }
    }

    val settingsPanel = tool("open_settings", "Opening settings", "Open one known settings page. Morphy does not change the setting. An unknown page is not replaced with a different one.", Risk.Handoff,
        listOf("panel"), {
            string("panel", "Which page", listOf(
                "wifi", "internet", "bluetooth", "volume", "nfc", "display", "battery", "notifications", "dnd", "apps",
                "airplane", "sound", "location", "storage", "hotspot", "battery_saver", "data_usage", "settings",
            ))
            string("change", "on or off when the user asked to change it. Morphy still only opens the page.", listOf("on", "off"))
        }) { a ->
        val change = a.s("change")
        if (change != null && change != "on" && change != "off") {
            return@tool ToolOutcome("I didn't change that, and I didn't open a page.")
        }
        when (val request = resolveSettingsPanel(a.s("panel"))) {
            is SettingsRequest.Rejected -> ToolOutcome(request.message)
            SettingsRequest.None -> ToolOutcome("Say which settings page. I didn't open one.")
            is SettingsRequest.Open -> ToolOutcome(settingsResult(request.page.label, change, start(Intent(request.page.action))))
        }
    }

    val notifications = tool("get_notifications", "Reading notifications", "Read the notifications currently in the shade.", untrusted = true) {
        if (!NotificationFeed.hasAccess(context)) {
            return@tool ToolOutcome(
                "No notification access yet. A card asking for it is shown to the user.",
                Surface(title = "Let me read your notifications", icon = "🔔", tone = Tone.Primary, blocks = listOf(
                    Block.Text("Then I can brief you, spot what matters, and keep the noise away."),
                    Block.Buttons(listOf(ButtonSpec("Grant access", Action.RequestPermission(PERMISSION_NOTIFICATIONS), ButtonStyle.Filled))),
                )),
            )
        }
        val items = NotificationFeed.items.value
        ToolOutcome(if (items.isEmpty()) "No notifications right now." else items.take(25).joinToString("\n") {
            "[${it.app}] ${it.title}: ${it.text.replace('\n', ' ')} (${minutesAgo(it.time)})"
        })
    }

    val remember = tool("remember", "Remembering", "Save a durable fact or preference about the user for future conversations.",
        Risk.Act, listOf("fact"), { string("fact", "Short fact, e.g. 'Prefers metric units'") }) { a ->
        settings.remember(a.s("fact").orEmpty())
        ToolOutcome("Saved to memory.")
    }

    /** The system's real usage data (same source as Digital Wellbeing), not just what Morphy launched. */
    val appUsage = tool("app_usage", "Checking screen time",
        "The user's real app usage from Android's usage stats (the data behind Digital Wellbeing): total screen time, " +
            "time and number of opens per app, and the hour each is used most. Use for screen time, usage patterns, " +
            "'what do I use most', habits.",
        params = { integer("days", "1 = today since midnight, 7 = last week (max 30)") }) { a ->
        val days = (a.n("days")?.toInt() ?: 1).coerceIn(1, 30)
        val u = catalog.habits.usage(days) ?: return@tool ToolOutcome(
            "Usage access is not granted, so system-wide usage can't be read. A button to grant it is now shown.",
            card("📊", "Let me see your app usage", Block.Text("Grant usage access so I can read screen time and app usage — it stays on your phone."),
                Block.Buttons(listOf(ButtonSpec("Grant usage access", Action.RequestPermission(PERMISSION_USAGE), ButtonStyle.Filled)))))
        val (total, apps) = u
        fun dur(ms: Long) = (ms / 60_000).let { m -> if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m" }
        val label = { pkg: String -> catalog.resolve(pkg)?.label ?: pkg }
        ToolOutcome(buildString {
            appendLine("Period: ${if (days == 1) "today since midnight" else "last $days days"}. Total screen time: ${dur(total)}.")
            apps.take(20).forEach { x ->
                appendLine("- ${label(x.pkg)}: ${dur(x.foregroundMs)}, opened ${x.opens}×" + (x.peakHour?.let { ", mostly around %02d:00".format(it) } ?: ""))
            }
        }.trim())
    }

    val shareScoutDrop = scoutDrop.tool

    val all: List<Tool> = listOf(
        openApp, findApps, appUsage, findAppActions, runAppAction, timer, showClock, alarm, flashlight, volume, ringer, media, playMedia, status, webSearch, openUrl, navigate,
        findContact, dial, sendSms, readSms, sms, shareScoutDrop, calendar, settingsPanel, notifications, remember,
    )

    // ---- Helpers -----------------------------------------------------------------------------------

    private fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun permissionCard(icon: String, title: String, why: String, permission: String) = Surface(
        title = title, icon = icon, tone = Tone.Primary, blocks = listOf(
            Block.Text(why),
            Block.Buttons(listOf(ButtonSpec("Allow", Action.RequestPermission(permission), ButtonStyle.Filled))),
        ),
    )

    private data class FoundContact(val name: String, val number: String, val phonetic: Boolean)

    private fun contactRows(spoken: String, checkAll: Boolean = false): List<ContactRow> =
        queryContacts(spoken, checkAll).map { ContactRow(it.name, it.number, contactMatch(spoken, it.name, it.phonetic)) }

    private fun contactChooser(rows: List<ContactRow>): Surface {
        val buttons = rows.take(6).mapNotNull { row ->
            val number = parseDialNumber(row.number)
            if (number !is DialRequest.Number) return@mapNotNull null
            ButtonSpec(
                "${row.name} · ${number.shown}",
                Action.RunTool("call", buildJsonObject { put("number", number.shown) }.toString()),
                ButtonStyle.Tonal,
            )
        }
        val blocks = listOf(Block.Text("I didn't call. Pick a number if you want one.")) +
            if (buttons.isEmpty()) emptyList() else listOf(Block.Buttons(buttons))
        return Surface(title = "Which contact?", blocks = blocks)
    }

    private fun queryContacts(name: String, checkAll: Boolean = false): List<FoundContact> {
        if (name.isBlank()) return emptyList()
        val out = mutableListOf<FoundContact>()
        val column = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(column, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "$column LIKE ? ESCAPE '\\'", arrayOf(contactLikeNeedle(name)),
            "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC",
        )?.use { c ->
            // A capped chooser must never hide a second destination from automatic dialing.
            while (c.moveToNext() && (checkAll || out.size < 6)) {
                val who = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                out += FoundContact(who, number, phonetic = false)
            }
        }
        if (out.isNotEmpty()) return out.distinctBy { it.name to it.number }
        // Nothing spelled that way: match by sound ("Poorab" → Purab). Those stay partial and are not dialed on their own.
        val all = mutableListOf<Pair<String, String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(column, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null,
        )?.use { c -> while (c.moveToNext()) all += (c.getString(0) ?: continue) to (c.getString(1) ?: continue) }
        return all.map { it to bhupendra.morphy.core.text.NameMatch.score(name, it.first) }
            .filter { it.second >= 0.6 }.sortedByDescending { it.second }
            .map { FoundContact(it.first.first, it.first.second, phonetic = true) }.distinctBy { it.name to it.number }.take(6)
    }

    fun batteryPercent(): Int = context.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    fun isCharging(): Boolean = context.getSystemService(BatteryManager::class.java).isCharging

    /** Open the clock app on its timers or alarms. */
    fun openClock(timers: Boolean) {
        start(Intent(if (timers) AlarmClock.ACTION_SHOW_TIMERS else AlarmClock.ACTION_SHOW_ALARMS))
    }

    /** Epoch ms of the next alarm the system knows about (any clock app), or null. */
    fun nextAlarmAt(): Long? = context.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime

    fun nextAlarm(): String? = context.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime?.let {
        java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).let { z ->
            val today = java.time.LocalDate.now()
            val day = when (z.toLocalDate()) { today -> ""; today.plusDays(1) -> "tomorrow "; else -> z.format(DateTimeFormatter.ofPattern("EEE ")) }
            day + z.format(DateTimeFormatter.ofPattern("HH:mm"))
        }
    }

    fun statusText(): String = answerPhone(PhoneQuestion.Overview, snapshot())

    private fun alarmOutcome(decision: AlarmRequest.Set, label: String?): ToolOutcome {
        val before = runCatching { nextAlarmLocal() }
        val launched = start(Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, decision.hour).putExtra(AlarmClock.EXTRA_MINUTES, decision.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .apply { label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) } })
        val after = runCatching { nextAlarmLocal() }
        val report = if (launched && (before.isFailure || after.isFailure)) {
            ClockReport.Unconfirmed("I asked the clock to set ${formatWhen(decision.at)}. I couldn't read Android's next alarm, so it isn't confirmed.")
        } else {
            reportAlarm(decision.at, launched, before.getOrNull(), after.getOrNull())
        }
        return when (report) {
            is ClockReport.Failed -> ToolOutcome(report.message)
            is ClockReport.Unconfirmed -> ToolOutcome(report.message, card("⏰", "Alarm not confirmed", Block.Text(report.message)))
            is ClockReport.Verified -> {
                catalog.habits.recordAlarm(decision.hour, decision.minute)
                val t = formatWhen(decision.at)
                ToolOutcome(report.message, card("⏰", "Alarm set", Block.Metric(t, label ?: "Wake up"), tone = Tone.Secondary))
            }
        }
    }

    private fun snapshot(): PhoneSnapshot {
        val battery = runCatching { readableBattery(batteryPercent()) }.getOrNull()
        val charging = runCatching { isCharging() }.getOrNull()
        var network: String? = null
        var networkKnown = false
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: error("no network service")
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            network = when {
                caps == null -> "offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
                else -> "online"
            }
            networkKnown = true
        }
        val max = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        val volume = if (max == null || max <= 0) null else runCatching {
            volumePercent(audio.getStreamVolume(AudioManager.STREAM_MUSIC), max)
        }.getOrNull()
        val alarm = runCatching { nextAlarm() }
        val storage = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            storageBytes(stat.availableBytes, stat.totalBytes)
        }.getOrNull()
        val flash = runCatching { flashCameraId() }
        return PhoneSnapshot(
            timeText = formatPhoneTime(LocalDateTime.now()),
            batteryPercent = battery,
            charging = charging,
            network = network,
            networkKnown = networkKnown,
            mediaVolumePercent = volume,
            ringer = readRinger()?.let { ringerWord(it) },
            flashlight = when {
                flash.isFailure -> FlashlightReading.Unknown
                flash.getOrNull() == null -> FlashlightReading.Absent
                torchKnown -> FlashlightReading.On(torchOn)
                else -> FlashlightReading.Unknown
            },
            alarmText = alarm.getOrNull(),
            alarmKnown = alarm.isSuccess,
            storageFreeBytes = storage?.first,
            storageTotalBytes = storage?.second,
        )
    }

    private fun flashCameraId(): String? = camera.cameraIdList.firstOrNull {
        camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    }

    private fun readRinger(): Ringer? = when (audio.ringerMode) {
        AudioManager.RINGER_MODE_SILENT -> Ringer.Silent
        AudioManager.RINGER_MODE_VIBRATE -> Ringer.Vibrate
        AudioManager.RINGER_MODE_NORMAL -> Ringer.Normal
        else -> null
    }

    private fun ringerCode(mode: Ringer): Int = when (mode) {
        Ringer.Silent -> AudioManager.RINGER_MODE_SILENT
        Ringer.Vibrate -> AudioManager.RINGER_MODE_VIBRATE
        Ringer.Normal -> AudioManager.RINGER_MODE_NORMAL
    }

    private fun nextAlarmLocal(): LocalDateTime? = nextAlarmAt()?.let {
        java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDateTime()
    }

    private fun ringerWord(mode: Ringer): String = bhupendra.morphy.core.intents.ringerWord(mode)

    private fun minutesAgo(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60_000
        return when { m < 1 -> "just now"; m < 60 -> "${m}m ago"; m < 1440 -> "${m / 60}h ago"; else -> "${m / 1440}d ago" }
    }

    companion object {
        const val PERMISSION_NOTIFICATIONS = "morphy.notification_access"
        const val PERMISSION_USAGE = "morphy.usage_access"
    }
}
