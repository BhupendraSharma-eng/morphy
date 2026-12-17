package bhupendra.morphy.core.intents

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/**
 * What Android reported after a clock handoff.
 * "Set" is only for an alarm whose next-alarm clock moved onto the time that was asked for.
 */
sealed class ClockReport {
    data class Verified(val message: String) : ClockReport()
    data class Unconfirmed(val message: String) : ClockReport()
    data class Failed(val message: String) : ClockReport()
}

fun reportAlarm(requested: LocalDateTime, launched: Boolean, before: LocalDateTime?, after: LocalDateTime?): ClockReport {
    if (!launched) return ClockReport.Failed("No clock app can set alarms.")
    val want = requested.truncatedTo(ChronoUnit.MINUTES)
    val prior = before?.truncatedTo(ChronoUnit.MINUTES)
    val now = after?.truncatedTo(ChronoUnit.MINUTES)
    val whenText = formatWhen(want)
    return when {
        now == want && prior != want -> ClockReport.Verified("Alarm set for $whenText. Android's next alarm is that time.")
        now == want && prior == want -> ClockReport.Unconfirmed(
            "Android's next alarm was already $whenText, so I can't tell whether a new one was added.",
        )
        now == null -> ClockReport.Unconfirmed(
            "I asked the clock to set $whenText. Android reports no next alarm, so it isn't confirmed.",
        )
        else -> ClockReport.Unconfirmed(
            "I asked the clock to set $whenText. Android's next alarm is ${formatWhen(now)}, so this one isn't confirmed.",
        )
    }
}

/** A timer activity opening is not a timer Android has reported. Morphy does not mark one running. */
fun reportTimer(pretty: String, launched: Boolean): ClockReport = if (!launched) {
    ClockReport.Failed("No clock app can set timers.")
} else {
    ClockReport.Unconfirmed("Asked the clock to start a timer for $pretty. Android doesn't report timers, so I didn't mark it running.")
}

/** "show timers" / "open alarms". A bare "alarm" is left for the model, because it may be the start of a time. */
fun parseClockPage(text: String): String? {
    val raw = intentText(text)
    val word = Regex("^(?:show|view|open)(?:\\s+my|\\s+the)?\\s+(timers|timer|alarms|alarm)$").matchEntire(raw)
        ?.groupValues?.get(1) ?: return null
    return if (word.startsWith("timer")) "timers" else "alarms"
}

fun clockPageResult(which: String, launched: Boolean): String {
    val page = when (which) {
        "timers" -> "timers"
        "alarms" -> "alarms"
        else -> return "Say timers or alarms. I didn't open the clock."
    }
    return if (launched) "Opened the clock on $page. Nothing was created or cancelled."
    else "No clock app opened. Nothing was changed."
}

sealed class EventDraft {
    data class Ready(val startMillis: Long, val endMillis: Long, val assumedEnd: Boolean) : EventDraft()
    data class Rejected(val message: String) : EventDraft()
}

/** A missing end becomes one hour and says so. An end that isn't after the start is refused. */
fun draftEvent(title: String?, startMillis: Long?, endMillis: Long?): EventDraft {
    if (title.isNullOrBlank()) return EventDraft.Rejected("The event needs a title. I didn't draft one.")
    if (startMillis == null) return EventDraft.Rejected("I couldn't read the start time, so I didn't draft an event.")
    if (endMillis == null) {
        if (startMillis > Long.MAX_VALUE - 3_600_000L) {
            return EventDraft.Rejected("That start time doesn't fit on a calendar, so I didn't draft an event.")
        }
        return EventDraft.Ready(startMillis, startMillis + 3_600_000L, assumedEnd = true)
    }
    if (endMillis <= startMillis) return EventDraft.Rejected("The end is not after the start, so I didn't draft an event.")
    return EventDraft.Ready(startMillis, endMillis, assumedEnd = false)
}

fun eventResult(launched: Boolean, assumedEnd: Boolean): String = when {
    !launched -> "No calendar app opened. The event was not saved."
    assumedEnd -> "Drafted a one-hour event in the calendar app because no end was given. You still have to save it."
    else -> "Drafted the event in the calendar app. You still have to save it."
}
