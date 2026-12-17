package bhupendra.morphy.device

import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.intents.AlarmRequest
import bhupendra.morphy.core.intents.TimerRequest
import bhupendra.morphy.core.intents.parseAlarm
import bhupendra.morphy.core.intents.parseMediaUtterance
import bhupendra.morphy.core.intents.parseTimerUtterance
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
 * Zero-latency fast path. Things that are unambiguous never wait for a model:
 * "spotify", "open maps", "torch on", "timer 10 min". Everything else goes to the agent.
 * An invalid alarm, timer or media command stops here instead of becoming a different action.
 */
class LocalIntents(private val catalog: AppCatalog, private val tools: DeviceTools) {

    data class Match(val tool: Tool, val args: JsonObject)

    private val openVerb = Regex("^(open|launch|start|run|go to)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val torch = Regex("^(torch|flash ?light|flash|light)\\s*(on|off)?$|^(turn|switch)\\s+(on|off)\\s+(the\\s+)?(torch|flash ?light)$", RegexOption.IGNORE_CASE)
    private val call = Regex("^(?:call|dial|phone|ring)\\s+([\\p{L}][\\p{L}'.]*(?:\\s+[\\p{L}'.]+){0,2}|\\+?[\\d][\\d\\s-]{2,})$", RegexOption.IGNORE_CASE)

    fun match(input: String): Match? {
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
        openVerb.find(text)?.let { return openTarget(it.groupValues[2].trim()) }
        torch.find(text)?.let { m ->
            val word = (m.groupValues[2].ifEmpty { m.groupValues[4] }).lowercase()
            val on = when (word) { "on" -> true; "off" -> false; else -> !tools.torchOn }
            return Match(tools.flashlight, JsonObject(mapOf("on" to JsonPrimitive(on))))
        }
        when (val timer = parseTimerUtterance(text)) {
            TimerRequest.None -> {}
            is TimerRequest.Start -> return Match(tools.timer, JsonObject(mapOf("seconds" to JsonPrimitive(timer.seconds))))
            is TimerRequest.Rejected -> return hold(timer.message)
        }
        // A bare app name ("spot", "whatsapp") — only when it's a confident single-app hit.
        if (!text.contains(' ') || text.length <= 14) {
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
        }
        return null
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

    /** Explains a refusal or a choice. Runs no alarm, timer, playback or launch. */
    private fun hold(message: String, surface: Surface? = null) = Match(
        object : Tool {
            override val spec = ToolSpec("local_hold", "Explain without acting", schema {}, Risk.Read, label = "Checking")
            override suspend fun run(args: JsonObject) = ToolOutcome(message, surface)
        },
        JsonObject(emptyMap()),
    )

    private fun obj(vararg p: Pair<String, String>) = JsonObject(p.associate { it.first to JsonPrimitive(it.second) })
}
