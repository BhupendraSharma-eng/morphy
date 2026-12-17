package bhupendra.morphy.core.intents

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Clock apps take a length in seconds. Longer than a day is refused rather than shortened. */
const val MAX_TIMER_SECONDS = 24 * 60 * 60

sealed class TimerRequest {
    data class Start(val seconds: Int) : TimerRequest()
    /** A timer-shaped request that must not be started, and must not be replaced with a shorter one. */
    data class Rejected(val message: String) : TimerRequest()
    data object None : TimerRequest()
}

sealed class AlarmRequest {
    /** The clock's next ring of this time is exactly the time that was asked for. */
    data class Set(val hour: Int, val minute: Int, val at: LocalDateTime, val day: String?) : AlarmRequest()
    /**
     * More than one reading (AM and PM, or noon and midnight). Nothing is set.
     * A choice may be set later only when [AlarmChoice.setsRequestedTime] is true,
     * which means hour and minute alone ring at [AlarmChoice.at] and not at a different time.
     */
    data class Confirm(val message: String, val choices: List<AlarmChoice>) : AlarmRequest()
    /** The words were an alarm, but setting one would ring at a different time or isn't a real clock time. */
    data class Rejected(val message: String) : AlarmRequest()
    data object None : AlarmRequest()
}

data class AlarmChoice(
    val label: String,
    val hour: Int,
    val minute: Int,
    val at: LocalDateTime,
    val setsRequestedTime: Boolean,
)

private val timerUtterance = Regex(
    "^(?:set\\s+(?:a\\s+)?)?timer\\s+(?:for\\s+)?(\\d+)\\s*(s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hours?)?$",
    RegexOption.IGNORE_CASE,
)

private val alarmHead = Regex(
    "^(?:set\\s+(?:an?\\s+)?alarm|alarm|wake\\s+me(?:\\s+up)?)\\s+(?:for\\s+|at\\s+)?(\\d{1,2})(?:[:.](\\d{2}))?\\s*(.*)$",
    RegexOption.IGNORE_CASE,
)

private val whenFormat = DateTimeFormatter.ofPattern("h:mm a 'on' EEE d MMM", Locale.US)

private const val TOO_LONG = "That timer is longer than 24 hours, so I didn't start one."
private const val NOT_POSITIVE = "A timer has to be at least one second. I didn't start one."
private const val NOT_A_LENGTH = "That isn't a real timer length, so I didn't start one."

fun parseTimerUtterance(text: String): TimerRequest {
    val m = timerUtterance.matchEntire(text.trim().trimEnd('.', '!', '?')) ?: return TimerRequest.None
    val n = m.groupValues[1].toLongOrNull() ?: return TimerRequest.Rejected(TOO_LONG)
    val unit = m.groupValues[2].lowercase()
    val factor = when {
        unit.startsWith("h") -> 3600L
        unit.startsWith("s") -> 1L
        else -> 60L
    }
    val seconds = scale(n, factor) ?: return TimerRequest.Rejected(TOO_LONG)
    return boundedTimer(seconds)
}

/** Tool arguments. Overflow, NaN and fractions that aren't a whole second are refused, never rounded into a different timer. */
fun timerFromParts(minutes: Double, extraSeconds: Double): TimerRequest {
    if (!minutes.isFinite() || !extraSeconds.isFinite() || minutes < 0.0 || extraSeconds < 0.0) {
        return TimerRequest.Rejected(NOT_A_LENGTH)
    }
    val fromMinutes = minutes * 60.0
    if (!fromMinutes.isFinite()) return TimerRequest.Rejected(TOO_LONG)
    val total = fromMinutes + extraSeconds
    if (!total.isFinite() || total >= Long.MAX_VALUE.toDouble()) return TimerRequest.Rejected(TOO_LONG)
    if (total == 0.0) return TimerRequest.Rejected(NOT_POSITIVE)
    val asLong = total.toLong()
    if (asLong.toDouble() != total) return TimerRequest.Rejected(NOT_A_LENGTH)
    return boundedTimer(asLong)
}

fun parseAlarm(text: String, now: LocalDateTime): AlarmRequest {
    val m = alarmHead.matchEntire(text.trim().trimEnd('.', '!', '?')) ?: return AlarmRequest.None
    val hour = m.groupValues[1].toIntOrNull() ?: return AlarmRequest.Rejected("That isn't a clock time, so I didn't set an alarm.")
    val minute = m.groupValues[2].toIntOrNull() ?: 0
    if (minute !in 0..59) return AlarmRequest.Rejected("That isn't a clock time, so I didn't set an alarm.")
    val tail = peelTail(m.groupValues[3]) ?: return AlarmRequest.None
    val day = tail.day
    val part = tail.part
    if (part == null && hour in 1..12) {
        val readings = listOf(if (hour == 12) 0 else hour, if (hour == 12) 12 else hour + 12)
        val choices = readings.map { h -> choice(h, minute, day, now) }
        val listed = choices.joinToString(" or ") { it.label }
        val caveat = if (choices.any { !it.setsRequestedTime }) {
            " I didn't set one, because that would ring at a different time."
        } else {
            " I didn't set one yet."
        }
        return AlarmRequest.Confirm("Which time? $listed.$caveat", choices)
    }
    val h24 = clockHour(hour, part) ?: return AlarmRequest.Rejected("That isn't a clock time, so I didn't set an alarm.")
    return decideAlarm(h24, minute, day, now)
}

/**
 * [hour] and [minute] are already 24-hour clock fields.
 * [day] is "today", "tomorrow", or null for the next ring of that time.
 * A today/tomorrow request that is not the clock's next ring is refused. The hour is not moved to make it fit.
 */
fun decideAlarm(hour: Int, minute: Int, day: String?, now: LocalDateTime): AlarmRequest {
    if (hour !in 0..23 || minute !in 0..59) {
        return AlarmRequest.Rejected("That isn't a clock time, so I didn't set an alarm.")
    }
    if (day != null && day != "today" && day != "tomorrow") {
        return AlarmRequest.Rejected("That isn't a clock time, so I didn't set an alarm.")
    }
    val asked = requestedAt(hour, minute, day, now)
    val next = nextClock(hour, minute, now)
    if (asked != next) {
        return AlarmRequest.Rejected(
            "You asked for ${formatWhen(asked)}. Setting $hour:${minute.toString().padStart(2, '0')} would ring at ${formatWhen(next)} instead, so I didn't set an alarm.",
        )
    }
    return AlarmRequest.Set(hour, minute, asked, day)
}

/** A whole number in Int range, or null. 7.5 is not 7. */
fun exactInt(n: Double): Int? {
    if (!n.isFinite()) return null
    if (n !in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) return null
    val asLong = n.toLong()
    if (asLong.toDouble() != n) return null
    return asLong.toInt()
}

fun formatWhen(at: LocalDateTime): String = whenFormat.format(at)

private data class Tail(val day: String?, val part: String?)

private val tailPhrases = listOf(
    "in the morning" to "morning",
    "in the evening" to "evening",
    "in the night" to "night",
    "tomorrow" to "tomorrow",
    "today" to "today",
    "morning" to "morning",
    "evening" to "evening",
    "night" to "night",
    "am" to "am",
    "pm" to "pm",
)

/** Known day and meridian words only. Anything else means this sentence is not a bare alarm. */
private fun peelTail(raw: String): Tail? {
    var rest = raw.trim().lowercase().replace(".", "").replace(Regex("\\s+"), " ")
    if (rest.isEmpty()) return Tail(null, null)
    var day: String? = null
    var part: String? = null
    repeat(4) {
        if (rest.isEmpty()) return@repeat
        val hit = tailPhrases.firstOrNull { (phrase, _) -> rest == phrase || rest.startsWith("$phrase ") } ?: return null
        when (val kind = hit.second) {
            "today", "tomorrow" -> if (day != null) return null else day = kind
            else -> if (part != null) return null else part = kind
        }
        rest = rest.removePrefix(hit.first).trim()
    }
    if (rest.isNotEmpty()) return null
    return Tail(day, part)
}

private fun clockHour(hour: Int, part: String?): Int? = when (part) {
    null -> hour.takeIf { it == 0 || it in 13..23 }
    "am", "morning" -> when (hour) {
        in 1..11 -> hour
        12 -> 0
        else -> null
    }
    "pm", "evening" -> when (hour) {
        in 1..11 -> hour + 12
        12 -> 12
        else -> null
    }
    "night" -> when (hour) {
        in 1..11 -> hour + 12
        12 -> 0
        else -> null
    }
    else -> null
}

private fun choice(hour: Int, minute: Int, day: String?, now: LocalDateTime): AlarmChoice {
    val at = requestedAt(hour, minute, day, now)
    val next = nextClock(hour, minute, now)
    return AlarmChoice(formatWhen(at), hour, minute, at, at == next)
}

private fun requestedAt(hour: Int, minute: Int, day: String?, now: LocalDateTime): LocalDateTime {
    val today = now.toLocalDate().atTime(hour, minute)
    return when (day) {
        "today" -> today
        "tomorrow" -> today.plusDays(1)
        else -> nextClock(hour, minute, now)
    }
}

private fun nextClock(hour: Int, minute: Int, now: LocalDateTime): LocalDateTime {
    val today = now.toLocalDate().atTime(hour, minute)
    return if (today.isAfter(now)) today else today.plusDays(1)
}

private fun boundedTimer(seconds: Long): TimerRequest = when {
    seconds <= 0L -> TimerRequest.Rejected(NOT_POSITIVE)
    seconds > MAX_TIMER_SECONDS -> TimerRequest.Rejected(TOO_LONG)
    else -> TimerRequest.Start(seconds.toInt())
}

private fun scale(n: Long, factor: Long): Long? {
    if (n < 0L || factor < 0L) return null
    if (n != 0L && factor > Long.MAX_VALUE / n) return null
    return n * factor
}
