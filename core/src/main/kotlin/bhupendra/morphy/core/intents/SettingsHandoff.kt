package bhupendra.morphy.core.intents

import java.util.Locale

/**
 * A settings page Morphy may open. [change] is "on" or "off" when the person asked for a change.
 * Morphy never applies that change; the page is a handoff.
 */
data class SettingsPage(
    val id: String,
    val action: String,
    val label: String,
    val change: String? = null,
)

sealed class SettingsRequest {
    data class Open(val page: SettingsPage) : SettingsRequest()
    data class Rejected(val message: String) : SettingsRequest()
    data object None : SettingsRequest()
}

private data class PageDef(
    val id: String,
    val action: String,
    val label: String,
    val aliases: Set<String>,
    val bareAliases: Set<String>,
)

private val pages = listOf(
    page("wifi", "android.settings.panel.action.WIFI", "Wi-Fi", setOf("wifi"), "wireless"),
    page("internet", "android.settings.panel.action.INTERNET_CONNECTIVITY", "Internet", emptySet(), "internet", "mobile data", "data"),
    page("bluetooth", "android.settings.BLUETOOTH_SETTINGS", "Bluetooth", setOf("bluetooth"), "bt"),
    page("volume", "android.settings.panel.action.VOLUME", "Volume", emptySet(), "volume"),
    page("nfc", "android.settings.panel.action.NFC", "NFC", setOf("nfc"), "nfc"),
    page("display", "android.settings.DISPLAY_SETTINGS", "Display", setOf("dark mode", "brightness"), "display", "dark mode", "brightness"),
    page("battery", "android.intent.action.POWER_USAGE_SUMMARY", "Battery", emptySet(), "battery", "power"),
    page("notifications", "android.settings.ALL_APPS_NOTIFICATION_SETTINGS", "Notifications", emptySet(), "notifications", "notification"),
    page("dnd", "android.settings.ZEN_MODE_SETTINGS", "Do Not Disturb", setOf("dnd"), "dnd"),
    page("apps", "android.settings.APPLICATION_SETTINGS", "Apps", emptySet(), "apps", "applications"),
    page("airplane", "android.settings.AIRPLANE_MODE_SETTINGS", "Airplane mode", setOf("airplane", "airplane mode", "flight mode"), "airplane", "airplane mode", "flight mode"),
    page("sound", "android.settings.SOUND_SETTINGS", "Sound", emptySet(), "sound", "ringtone"),
    page("location", "android.settings.LOCATION_SOURCE_SETTINGS", "Location", setOf("gps"), "location", "gps"),
    page("storage", "android.settings.INTERNAL_STORAGE_SETTINGS", "Storage", emptySet(), "storage"),
    page("hotspot", "android.settings.TETHER_SETTINGS", "Hotspot", setOf("hotspot", "tethering"), "hotspot", "tethering", "tether"),
    page("battery_saver", "android.settings.BATTERY_SAVER_SETTINGS", "Battery saver", setOf("battery saver"), "battery saver", "battery_saver"),
    page("data_usage", "android.settings.DATA_USAGE_SETTINGS", "Data usage", emptySet(), "data usage"),
    page("settings", "android.settings.SETTINGS", "Settings", setOf("settings"), "settings"),
)

private fun page(id: String, action: String, label: String, bare: Set<String>, vararg aliases: String) =
    PageDef(id, action, label, aliases.map { it.lowercase(Locale.US) }.toSet(), bare.map { it.lowercase(Locale.US) }.toSet())

fun knownSettingsIds(): List<String> = pages.map { it.id }

/** Tool argument. An unknown panel is refused. It is never rewritten into the apps page. */
fun resolveSettingsPanel(panel: String?): SettingsRequest {
    val key = panel?.trim()?.lowercase(Locale.US).orEmpty()
    if (key.isEmpty()) return SettingsRequest.Rejected("Say which settings page. I didn't open one.")
    val found = pageFor(key) ?: return SettingsRequest.Rejected("I don't know a '$panel' settings page. I didn't open a different one.")
    return SettingsRequest.Open(found.toPage(change = null))
}

/**
 * [allowBareAlias] is for "wifi" after no app matched, and for "open wifi".
 * "volume" and "battery" stay free for a reading. A toggle never changes the radio.
 */
fun parseSettingsUtterance(text: String, allowBareAlias: Boolean = false): SettingsRequest {
    val raw = intentText(text).removePrefix("please ").replace("wi-fi", "wifi").replace("do not disturb", "dnd")
    turn.matchEntire(raw)?.let { return toggle(it.groupValues[2], it.groupValues[1]) }
    enable.matchEntire(raw)?.let { return toggle(it.groupValues[2], if (it.groupValues[1] == "enable") "on" else "off") }
    settingsWord.matchEntire(raw)?.let { return namedPage(it.groupValues[1], change = null) }
    if (!allowBareAlias) return SettingsRequest.None
    val bare = raw.removePrefix("open ").removePrefix("show ").removePrefix("the ").trim()
    val found = pages.firstOrNull { bare in it.bareAliases } ?: return SettingsRequest.None
    return SettingsRequest.Open(found.toPage(change = null))
}

fun settingsResult(label: String, change: String?, launched: Boolean): String {
    val unchanged = when (change) {
        "on" -> "I didn't turn $label on."
        "off" -> "I didn't turn $label off."
        null -> null
        else -> return "I didn't change $label, and I didn't open it."
    }
    return when {
        launched && unchanged != null -> "$unchanged Opened $label so you can change it."
        launched -> "Opened $label."
        unchanged != null -> "$unchanged I also couldn't open $label."
        else -> "Couldn't open $label. Nothing else was opened."
    }
}

private val turn = Regex("^(?:turn|switch)\\s+(on|off)\\s+(?:the\\s+)?(.+)$")
private val enable = Regex("^(enable|disable)\\s+(?:the\\s+)?(.+)$")
private val settingsWord = Regex("^(?:(?:open|show|launch|go to)\\s+)?(?:the\\s+)?(.+?)\\s+(?:settings|setting|panel)$")

private fun toggle(target: String, change: String): SettingsRequest {
    val key = target.removePrefix("the ").trim()
    if (key.contains(" and ")) {
        return SettingsRequest.Rejected("Name one setting. I didn't change any, and I didn't open a page.")
    }
    val found = pageFor(key) ?: return SettingsRequest.None
    return SettingsRequest.Open(found.toPage(change))
}

private fun namedPage(target: String, change: String?): SettingsRequest {
    val key = target.removePrefix("the ").trim()
    if (key.isEmpty()) return SettingsRequest.Open(pages.first { it.id == "settings" }.toPage(change))
    if (key.contains(" and ")) {
        return SettingsRequest.Rejected("Name one settings page. I didn't open either.")
    }
    val found = pageFor(key) ?: return SettingsRequest.Rejected("I don't know a $key settings page. I didn't open a different one.")
    return SettingsRequest.Open(found.toPage(change))
}

private fun pageFor(key: String): PageDef? {
    val k = key.trim().lowercase(Locale.US)
    return pages.filter { it.id == k || k in it.aliases }.maxByOrNull { def ->
        if (def.id == k) def.id.length else def.aliases.filter { it == k }.maxOf { it.length }
    }
}

private fun PageDef.toPage(change: String?) = SettingsPage(id, action, label, change)
