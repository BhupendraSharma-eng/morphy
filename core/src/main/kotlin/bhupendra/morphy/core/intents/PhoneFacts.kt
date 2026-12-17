package bhupendra.morphy.core.intents

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A local reading. Null and [FlashlightReading.Unknown] mean the phone was not read.
 * Callers must not substitute a zero, "off", or "online".
 */
data class PhoneSnapshot(
    val timeText: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val network: String? = null,
    val networkKnown: Boolean = false,
    val mediaVolumePercent: Int? = null,
    val ringer: String? = null,
    val flashlight: FlashlightReading = FlashlightReading.Unknown,
    val alarmText: String? = null,
    val alarmKnown: Boolean = false,
    val storageFreeBytes: Long? = null,
    val storageTotalBytes: Long? = null,
)

sealed class FlashlightReading {
    data object Unknown : FlashlightReading()
    data object Absent : FlashlightReading()
    data class On(val on: Boolean) : FlashlightReading()
}

enum class PhoneQuestion {
    Battery, Charging, Time, Alarm, Network, Ringer, Volume, Flashlight, Storage, Overview,
}

private val phoneTime = DateTimeFormatter.ofPattern("EEEE d MMMM, HH:mm", Locale.US)

fun formatPhoneTime(at: LocalDateTime): String = phoneTime.format(at)

/** BatteryManager reports values outside 0–100 when it has no reading. Those are not a percent. */
fun readableBattery(raw: Int): Int? = raw.takeIf { it in 0..100 }

/**
 * [free] and [total] are kept only when both are a real span.
 * A free value above the total is not clamped into a fake full disk.
 */
fun storageBytes(free: Long, total: Long): Pair<Long, Long>? =
    if (free >= 0L && total > 0L && free <= total) free to total else null

fun formatByteSize(bytes: Long): String {
    if (bytes < 0L) return "unknown"
    val gb = 1024.0 * 1024.0 * 1024.0
    val mb = 1024.0 * 1024.0
    return if (bytes >= (1024L * 1024L * 1024L)) {
        String.format(Locale.US, "%.1f GB", bytes / gb)
    } else {
        String.format(Locale.US, "%.0f MB", bytes / mb)
    }
}

/** The tool argument. Null and the overview names read every fact. An unknown name is null, not a guess. */
fun phoneQuestionFor(part: String?): PhoneQuestion? = when (part?.trim()?.lowercase(Locale.US)) {
    null, "", "status", "overview", "all" -> PhoneQuestion.Overview
    "battery" -> PhoneQuestion.Battery
    "charging" -> PhoneQuestion.Charging
    "time" -> PhoneQuestion.Time
    "alarm", "next_alarm" -> PhoneQuestion.Alarm
    "network" -> PhoneQuestion.Network
    "ringer" -> PhoneQuestion.Ringer
    "volume", "media_volume" -> PhoneQuestion.Volume
    "flashlight", "torch" -> PhoneQuestion.Flashlight
    "storage" -> PhoneQuestion.Storage
    else -> null
}

/** Whole-utterance status questions. "battery settings" and "volume 40" are not questions. */
fun parsePhoneQuestion(text: String): PhoneQuestion? = when (intentText(text)) {
    "battery", "battery level", "battery percent", "battery status",
    "what's my battery", "whats my battery", "what is my battery",
    "how's my battery", "hows my battery", "how is my battery",
    "how's the battery", "hows the battery", "how is the battery",
    -> PhoneQuestion.Battery
    "am i charging", "is it charging", "is the phone charging", "is my phone charging" -> PhoneQuestion.Charging
    "what time is it", "what's the time", "whats the time", "what is the time", "current time" -> PhoneQuestion.Time
    "next alarm", "when's my alarm", "whens my alarm", "when is my alarm",
    "when's my next alarm", "whens my next alarm", "when is my next alarm", "what alarm is set",
    -> PhoneQuestion.Alarm
    "am i online", "am i offline", "what network", "what's my network", "whats my network",
    "network status", "wifi status", "am i on wifi",
    -> PhoneQuestion.Network
    "ringer", "ringer mode", "is it silent", "am i on silent", "is the ringer silent" -> PhoneQuestion.Ringer
    "volume", "media volume", "what's the volume", "whats the volume", "what is the volume" -> PhoneQuestion.Volume
    "is the flashlight on", "is the torch on", "flashlight status", "torch status" -> PhoneQuestion.Flashlight
    "storage", "free space", "storage left",
    "how much storage", "how much storage do i have",
    "how much space", "how much space is left", "how much space do i have",
    -> PhoneQuestion.Storage
    "status", "phone status", "device status", "how's my phone", "hows my phone", "how is my phone" -> PhoneQuestion.Overview
    else -> null
}

fun answerPhone(question: PhoneQuestion, snap: PhoneSnapshot): String = when (question) {
    PhoneQuestion.Battery -> batterySentence(snap)
    PhoneQuestion.Charging -> when (snap.charging) {
        true -> "The phone is charging."
        false -> "The phone is not charging."
        null -> "I can't tell whether the phone is charging."
    }
    PhoneQuestion.Time -> snap.timeText?.let { "It's $it." } ?: "I can't read the clock."
    PhoneQuestion.Alarm -> alarmSentence(snap)
    PhoneQuestion.Network -> networkSentence(snap)
    PhoneQuestion.Ringer -> snap.ringer?.let { "Ringer is $it." } ?: "I can't read the ringer."
    PhoneQuestion.Volume -> snap.mediaVolumePercent?.let { "Media volume is $it%." } ?: "I can't read the media volume."
    PhoneQuestion.Flashlight -> flashlightSentence(snap.flashlight)
    PhoneQuestion.Storage -> storageSentence(snap)
    PhoneQuestion.Overview -> overview(snap)
}

private fun batterySentence(snap: PhoneSnapshot): String {
    val percent = snap.batteryPercent
    val charging = snap.charging
    return when {
        percent == null && charging == null -> "I can't read the battery."
        percent == null && charging == true -> "The phone is charging. I can't read the percent."
        percent == null && charging == false -> "The phone is not charging. I can't read the percent."
        charging == true -> "Battery is $percent% and charging."
        charging == false -> "Battery is $percent% and not charging."
        else -> "Battery is $percent%. I can't tell whether it's charging."
    }
}

private fun alarmSentence(snap: PhoneSnapshot): String = when {
    !snap.alarmKnown -> "I can't read the next alarm."
    snap.alarmText.isNullOrBlank() -> "No next alarm is set."
    else -> "Next alarm is ${snap.alarmText}."
}

private fun networkSentence(snap: PhoneSnapshot): String = when {
    !snap.networkKnown -> "I can't tell the network."
    snap.network.isNullOrBlank() || snap.network.equals("offline", ignoreCase = true) -> "The phone is offline."
    else -> "Network is ${snap.network}."
}

private fun flashlightSentence(reading: FlashlightReading): String = when (reading) {
    FlashlightReading.Unknown -> "I haven't heard the flashlight state yet."
    FlashlightReading.Absent -> "This phone has no flashlight."
    is FlashlightReading.On -> if (reading.on) "Flashlight is on." else "Flashlight is off."
}

private fun storageSentence(snap: PhoneSnapshot): String {
    val free = snap.storageFreeBytes
    val total = snap.storageTotalBytes
    val span = if (free == null || total == null) null else storageBytes(free, total)
    return if (span == null) "I can't read internal storage."
    else "Internal storage has ${formatByteSize(span.first)} free of ${formatByteSize(span.second)}."
}

private fun overview(snap: PhoneSnapshot): String = listOf(
    "Time: ${snap.timeText ?: "unknown"}",
    "Battery: ${batteryOverview(snap)}",
    "Network: ${networkOverview(snap)}",
    "Media volume: ${snap.mediaVolumePercent?.let { "$it%" } ?: "unknown"}",
    "Ringer: ${snap.ringer ?: "unknown"}",
    "Flashlight: ${flashlightOverview(snap.flashlight)}",
    "Next alarm: ${alarmOverview(snap)}",
    "Internal storage: ${storageOverview(snap)}",
).joinToString("\n")

private fun batteryOverview(snap: PhoneSnapshot): String {
    val percent = snap.batteryPercent?.let { "$it%" } ?: "unknown"
    val charging = when (snap.charging) {
        true -> "charging"
        false -> "not charging"
        null -> "charging unknown"
    }
    return if (snap.batteryPercent == null && snap.charging == null) "unknown" else "$percent ($charging)"
}

private fun networkOverview(snap: PhoneSnapshot): String = when {
    !snap.networkKnown -> "unknown"
    snap.network.isNullOrBlank() -> "offline"
    else -> snap.network
}

private fun flashlightOverview(reading: FlashlightReading): String = when (reading) {
    FlashlightReading.Unknown -> "unknown"
    FlashlightReading.Absent -> "no flashlight"
    is FlashlightReading.On -> if (reading.on) "on" else "off"
}

private fun alarmOverview(snap: PhoneSnapshot): String = when {
    !snap.alarmKnown -> "unknown"
    snap.alarmText.isNullOrBlank() -> "none"
    else -> snap.alarmText
}

private fun storageOverview(snap: PhoneSnapshot): String {
    val free = snap.storageFreeBytes
    val total = snap.storageTotalBytes
    val span = if (free == null || total == null) null else storageBytes(free, total)
    return if (span == null) "unknown" else "${formatByteSize(span.first)} free of ${formatByteSize(span.second)}"
}

internal fun intentText(text: String): String =
    text.trim().trimEnd('.', '!', '?').lowercase(Locale.US).replace(Regex("\\s+"), " ")
