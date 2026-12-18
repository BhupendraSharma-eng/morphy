package bhupendra.morphy.device

import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.intents.ActionSelection
import bhupendra.morphy.core.intents.AlarmRequest
import bhupendra.morphy.core.intents.LinkRequest
import bhupendra.morphy.core.intents.PlaceRequest
import bhupendra.morphy.core.intents.RingerRequest
import bhupendra.morphy.core.intents.SettingsRequest
import bhupendra.morphy.core.intents.TimerRequest
import bhupendra.morphy.core.intents.VolumeRequest
import bhupendra.morphy.core.intents.classifyLink
import bhupendra.morphy.core.intents.parseAlarm
import bhupendra.morphy.core.intents.parseClockPage
import bhupendra.morphy.core.intents.parseMediaUtterance
import bhupendra.morphy.core.intents.parsePhoneQuestion
import bhupendra.morphy.core.intents.parsePlaceUtterance
import bhupendra.morphy.core.intents.parseRingerUtterance
import bhupendra.morphy.core.intents.parseSettingsUtterance
import bhupendra.morphy.core.intents.parseTimerUtterance
import bhupendra.morphy.core.intents.parseVolumeUtterance
import bhupendra.morphy.core.intents.ringerWord
import bhupendra.morphy.core.intents.selectAction
import bhupendra.morphy.core.intents.volumeLabel
import bhupendra.morphy.core.scoutdrop.isDirectAirDropRequest
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.ButtonSpec
import bhupendra.morphy.core.surface.ButtonStyle
import bhupendra.morphy.core.surface.Surface
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime

/**
 * Zero-latency fast path. Unambiguous local requests never wait for a model.
 * An invalid alarm, timer, volume, link, or place stops here instead of becoming a different action.
 * A colliding app or shortcut asks. Android's default app is left alone.
 */
class LocalIntents(private val catalog: AppCatalog, private val tools: DeviceTools) {

    data class Match(val tool: Tool, val args: JsonObject)

    private val openVerb = Regex("^(open|launch|start|run|go to)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val torch = Regex("^(torch|flash ?light|flash|light)\\s*(on|off)?$|^(turn|switch)\\s+(on|off)\\s+(the\\s+)?(torch|flash ?light)$", RegexOption.IGNORE_CASE)
    private val call = Regex("^(?:call|dial|phone|ring)\\s+([\\p{L}][\\p{L}'.]*(?:\\s+[\\p{L}'.]+){0,2}|\\+?[\\d][\\d\\s-]{2,})$", RegexOption.IGNORE_CASE)

    fun match(input: String): Match? {
        // A shortcut can open a conversation but cannot fulfill a send goal.
        if (bhupendra.morphy.core.agent.MessageGoal.requested(input)) return null
        if (isDirectAirDropRequest(input)) return Match(tools.shareScoutDrop, JsonObject(emptyMap()))
        val text = input.trim().trimEnd('.', '!', '?')
        when (val alarm = parseAlarm(text, LocalDateTime.now())) {
            AlarmRequest.None -> {}
            is AlarmRequest.Set -> return Match(tools.alarm, alarmArgs(alarm))
            is AlarmRequest.Confirm -> return hold(alarm.message, alarmSurface(alarm))
            is AlarmRequest.Rejected -> return hold(alarm.message)
        }
        call.find(text)?.let { m ->
            val who = m.groupValues[1].trim()
            return if (who.first().isDigit() || who.startsWith("+")) Match(tools.dial, obj("number" to who.filter { it.isDigit() || it == '+' }))
            else Match(tools.callContact, obj("name" to who))
        }
        parseMediaUtterance(text)?.let { word -> return Match(tools.media, obj("action" to word)) }
        openVerb.find(text)?.let { return openSpoken(text, it.groupValues[2].trim()) }
        torch.find(text)?.let { m ->
            val word = (m.groupValues[2].ifEmpty { m.groupValues[4] }).lowercase()
            val on = when (word) {
                "on" -> true
                "off" -> false
                else -> {
                    if (!tools.torchKnown) return hold("I haven't heard the flashlight state, so I didn't toggle it.")
                    !tools.torchOn
                }
            }
            return Match(tools.flashlight, JsonObject(mapOf("on" to JsonPrimitive(on))))
        }
        when (val timer = parseTimerUtterance(text)) {
            TimerRequest.None -> {}
            is TimerRequest.Start -> return Match(tools.timer, JsonObject(mapOf("seconds" to JsonPrimitive(timer.seconds))))
            is TimerRequest.Rejected -> return hold(timer.message)
        }
        when (val volume = parseVolumeUtterance(text)) {
            null -> {}
            is VolumeRequest.Rejected -> return hold(volume.message)
            is VolumeRequest.Set -> return Match(tools.volume, buildJsonObject {
                put("percent", volume.percent)
                put("stream", volumeLabel(volume.stream))
            })
        }
        when (val ringer = parseRingerUtterance(text)) {
            null -> {}
            is RingerRequest.Set -> return Match(tools.ringer, obj("mode" to ringerWord(ringer.mode)))
        }
        when (val place = parsePlaceUtterance(text)) {
            PlaceRequest.None -> {}
            is PlaceRequest.Rejected -> return hold(place.message)
            is PlaceRequest.Go -> return Match(tools.navigate, buildJsonObject {
                put("destination", place.place)
                put("mode", "navigate")
            })
            is PlaceRequest.Show -> return Match(tools.navigate, buildJsonObject {
                put("destination", place.place)
                put("mode", "show")
            })
        }
        when (val settings = parseSettingsUtterance(text, allowBareAlias = false)) {
            SettingsRequest.None -> {}
            is SettingsRequest.Rejected -> return hold(settings.message)
            is SettingsRequest.Open -> return settingsMatch(settings.page)
        }
        parseClockPage(text)?.let { return Match(tools.showClock, obj("which" to it)) }
        parsePhoneQuestion(text)?.let { return Match(tools.status, obj("part" to it.name.lowercase())) }
        when (val link = classifyLink(text)) {
            LinkRequest.None -> {}
            is LinkRequest.Rejected -> return hold(link.message)
            is LinkRequest.Handoff -> return Match(tools.openUrl, obj("url" to link.uri))
        }
        structured(text)?.let { return it }
        bareApp(text)?.let { return it }
        when (val settings = parseSettingsUtterance(text, allowBareAlias = true)) {
            SettingsRequest.None -> {}
            is SettingsRequest.Rejected -> return hold(settings.message)
            is SettingsRequest.Open -> return settingsMatch(settings.page)
        }
        return null
    }

    /**
     * "open camera" never falls through to a different app. "open wifi settings" is the settings page.
     * A link scheme Morphy does not hand off stops here.
     */
    private fun openSpoken(text: String, target: String): Match? {
        when (val explicit = parseSettingsUtterance(target, allowBareAlias = false)) {
            is SettingsRequest.Open -> return settingsMatch(explicit.page)
            is SettingsRequest.Rejected -> return hold(explicit.message)
            SettingsRequest.None -> {}
        }
        parseClockPage(text)?.let { return Match(tools.showClock, obj("which" to it)) }
        when (val link = classifyLink(target)) {
            is LinkRequest.Handoff -> return Match(tools.openUrl, obj("url" to link.uri))
            is LinkRequest.Rejected -> return hold(link.message)
            LinkRequest.None -> {}
        }
        openTarget(target)?.let { return it }
        return when (val bare = parseSettingsUtterance(target, allowBareAlias = true)) {
            is SettingsRequest.Open -> settingsMatch(bare.page)
            is SettingsRequest.Rejected -> hold(bare.message)
            SettingsRequest.None -> null
        }
    }

    /** "open camera" never falls through to a different app. A collision asks, and does not change Android's default. */
    private fun openTarget(target: String): Match? {
        val exact = catalog.exactMatches(target)
        if (exact.size > 1) {
            catalog.resolve(target)?.let { return Match(tools.openApp, obj("app" to it.pkg)) }
            return appChooser(target, exact)
        }
        val app = catalog.resolve(target) ?: return null
        return Match(tools.openApp, obj("app" to app.pkg))
    }

    private fun bareApp(text: String): Match? {
        if (text.contains(' ') && text.length > 14) return null
        val exact = catalog.exactMatches(text)
        if (exact.size > 1) {
            catalog.resolve(text)?.let { return Match(tools.openApp, obj("app" to it.pkg)) }
            return appChooser(text, exact)
        }
        val hits = catalog.search(text, 2)
        val top = hits.firstOrNull()
        if (top != null && (top.norm == normalize(text) || (top.norm.startsWith(normalize(text)) && text.length >= 3 && hits.size == 1))) {
            return Match(tools.openApp, obj("app" to top.pkg))
        }
        return null
    }

    /** A unique, fully matched, destination-checked shortcut. An app's name alone still opens the app. */
    private fun structured(text: String): Match? {
        if (catalog.exactMatches(text).isNotEmpty()) return null
        return when (val pick = selectAction(text, catalog.listedActions())) {
            ActionSelection.Miss -> null
            is ActionSelection.Ask -> if (pick.namedAppOnly || pick.partial) null else actionChooser(pick)
            is ActionSelection.Open -> Match(tools.runAppAction, buildJsonObject { put("id", pick.action.id) })
            is ActionSelection.Refuse -> hold(pick.message)
        }
    }

    private fun actionChooser(ask: ActionSelection.Ask): Match {
        val runnable = ask.actions.filter { it.enabled && it.destinationVerified }
        if (runnable.isEmpty()) {
            val why = ask.actions.firstOrNull()?.let { "${it.shownLabel}: ${it.label} can't be opened. I didn't open one." } ?: ask.message
            return hold(why)
        }
        val shared = runnable.groupBy { it.label }
        val buttons = runnable.map { action ->
            val title = if ((shared[action.label]?.size ?: 0) > 1) "${action.shownLabel}: ${action.label}" else action.label
            ButtonSpec(title, Action.RunTool("run_app_action", buildJsonObject { put("id", action.id) }.toString()), ButtonStyle.Tonal)
        }
        val surface = Surface(
            title = "Which action?",
            blocks = listOf(Block.Text(ask.message), Block.Buttons(buttons)),
        )
        return hold(ask.message, surface)
    }

    private fun settingsMatch(page: bhupendra.morphy.core.intents.SettingsPage): Match {
        val args = buildJsonObject {
            put("panel", page.id)
            page.change?.let { put("change", it) }
        }
        return Match(tools.settingsPanel, args)
    }

    private fun appChooser(query: String, apps: List<AppEntry>): Match {
        val buttons = apps.map { e ->
            ButtonSpec(
                e.label,
                Action.RunTool("open_app", buildJsonObject { put("app", e.pkg); put("remember", query) }.toString()),
                ButtonStyle.Tonal,
            )
        }
        val surface = Surface(
            title = "Which ${apps.first().matchName}?",
            blocks = listOf(
                Block.Text("These are different apps. I'll remember the one you pick here. Android's default stays as it is."),
                Block.Buttons(buttons),
            ),
        )
        val listed = apps.joinToString(", ") { "${it.label} (${it.pkg})" }
        return hold("Which app? $listed. I didn't open one, and I didn't change the Android default.", surface)
    }

    private fun alarmArgs(alarm: AlarmRequest.Set): JsonObject = buildJsonObject {
        put("hour", alarm.hour)
        put("minute", alarm.minute)
        alarm.day?.let { put("day", it) }
    }

    private fun alarmSurface(alarm: AlarmRequest.Confirm): Surface {
        val buttons = alarm.choices.filter { it.setsRequestedTime }.map { choice ->
            ButtonSpec(
                choice.label,
                Action.RunTool(
                    "set_alarm",
                    buildJsonObject { put("hour", choice.hour); put("minute", choice.minute) }.toString(),
                ),
                ButtonStyle.Tonal,
            )
        }
        val blocks = listOf(Block.Text(alarm.message)) + if (buttons.isEmpty()) emptyList() else listOf(Block.Buttons(buttons))
        return Surface(title = "Which alarm?", blocks = blocks)
    }

    /** Explains a refusal or a choice. Runs no alarm, timer, playback, launch, or handoff. */
    private fun hold(message: String, surface: Surface? = null) = Match(
        object : Tool {
            override val spec = ToolSpec("local_hold", "Explain without acting", schema {}, Risk.Read, label = "Checking")
            override suspend fun run(args: JsonObject) = ToolOutcome(message, surface)
        },
        JsonObject(emptyMap()),
    )

    private fun obj(vararg p: Pair<String, String>) = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })
}
