package bhupendra.morphy.core.intents

import java.util.Locale
import kotlin.math.roundToInt

/** Volume streams Morphy will touch. Anything else is refused, not played through media. */
enum class VolumeStream { Media, Ring, Alarm, Notification }

sealed class VolumeRequest {
    data class Set(val stream: VolumeStream, val percent: Int) : VolumeRequest()
    data class Rejected(val message: String) : VolumeRequest()
}

enum class Ringer { Silent, Vibrate, Normal }

sealed class RingerRequest {
    data class Set(val mode: Ringer) : RingerRequest()
}

data class TorchView(val known: Boolean, val on: Boolean)

fun parseVolumeUtterance(text: String): VolumeRequest? {
    val raw = intentText(text)
    val lead = Regex("^(?:set\\s+)?(?:the\\s+)?(media|ring|ringer|alarm|notification)?\\s*volume(?:\\s+to)?\\s+(\\d+(?:\\.\\d+)?)\\s*%?$")
        .matchEntire(raw)
    val trail = Regex("^(?:set\\s+)?(?:the\\s+)?volume(?:\\s+to)?\\s+(\\d+(?:\\.\\d+)?)\\s*%?(?:\\s+(media|ring|ringer|alarm|notification))?$")
        .matchEntire(raw)
    val (streamWord, number) = when {
        lead != null -> lead.groupValues[1] to lead.groupValues[2]
        trail != null -> trail.groupValues[2] to trail.groupValues[1]
        else -> return null
    }
    return volumeRequest(number.toDoubleOrNull(), streamWord.ifBlank { null })
}

/** A missing percent is refused. It is not filled in as 50. Fractions are not rounded into a different step request. */
fun volumeRequest(percent: Double?, stream: String?): VolumeRequest {
    val which = when (stream?.trim()?.lowercase(Locale.US)) {
        null, "", "media" -> VolumeStream.Media
        "ring", "ringer" -> VolumeStream.Ring
        "alarm" -> VolumeStream.Alarm
        "notification", "notifications" -> VolumeStream.Notification
        else -> return VolumeRequest.Rejected("I don't change ${stream.trim()} volume. I didn't change another one.")
    }
    if (percent == null) return VolumeRequest.Rejected("Say a percent from 0 to 100. I didn't change the volume.")
    val whole = exactInt(percent) ?: return VolumeRequest.Rejected("That isn't a whole percent, so I didn't change the volume.")
    if (whole !in 0..100) return VolumeRequest.Rejected("Volume has to be from 0 to 100. I didn't change it to $whole.")
    return VolumeRequest.Set(which, whole)
}

fun volumeLabel(stream: VolumeStream): String = when (stream) {
    VolumeStream.Media -> "media"
    VolumeStream.Ring -> "ring"
    VolumeStream.Alarm -> "alarm"
    VolumeStream.Notification -> "notification"
}

/** The step index a percent lands on. [max] below 1 means the stream can't be set. */
fun volumeStep(percent: Int, max: Int): Int {
    if (max < 1) return 0
    return (max * percent / 100.0).roundToInt().coerceIn(0, max)
}

fun volumePercent(step: Int, max: Int): Int {
    if (max < 1) return 0
    return (step * 100.0 / max).roundToInt()
}

/**
 * [applied] is the platform call returning. [readBackStep] is the level read afterwards.
 * The sentence reports the read-back, and says when the nearest step is not the percent that was asked for.
 */
fun volumeResult(stream: VolumeStream, requestedPercent: Int, max: Int, applied: Boolean, readBackStep: Int?): String {
    val label = volumeLabel(stream)
    if (!applied) return "Couldn't change the $label volume. I didn't guess a level."
    if (max < 1 || readBackStep == null) return "I couldn't read the $label volume back, so the change isn't confirmed."
    val want = volumeStep(requestedPercent, max)
    val shown = volumePercent(readBackStep, max)
    if (readBackStep != want) {
        return "I asked for $requestedPercent% $label volume. It still reads as $shown%, so I didn't count that as set."
    }
    return if (shown == requestedPercent) "$label volume is $requestedPercent%."
    else "$label volume is $shown% — the nearest step to $requestedPercent%."
}

fun parseRingerUtterance(text: String): RingerRequest? {
    val raw = intentText(text)
    val word = Regex("^(?:set\\s+)?(?:the\\s+)?ringer(?:\\s+mode)?(?:\\s+to)?\\s+(silent|off|vibrate|vibration|normal|on)$")
        .matchEntire(raw)?.groupValues?.get(1)
        ?: Regex("^(silent|vibrate)\\s+mode$").matchEntire(raw)?.groupValues?.get(1)
        ?: return null
    val mode = when (word) {
        "silent", "off" -> Ringer.Silent
        "vibrate", "vibration" -> Ringer.Vibrate
        else -> Ringer.Normal
    }
    return RingerRequest.Set(mode)
}

fun ringerWord(mode: Ringer): String = when (mode) {
    Ringer.Silent -> "silent"
    Ringer.Vibrate -> "vibrate"
    Ringer.Normal -> "normal"
}

/** True when the ringer should be written. An already-matching mode is left alone. */
fun ringerShouldApply(requested: Ringer, before: Ringer?): Boolean = before != requested

fun ringerResult(requested: Ringer, before: Ringer?, accepted: Boolean, after: Ringer?): String {
    val want = ringerWord(requested)
    if (before == requested && after == requested) return "Ringer is already $want."
    if (!accepted) {
        val still = before?.let { " It is still ${ringerWord(it)}." } ?: ""
        return "Couldn't change the ringer.$still I didn't open settings."
    }
    return when (after) {
        requested -> "Ringer is $want."
        null -> "I asked for ringer $want. I couldn't read it back, so it isn't confirmed."
        else -> "I asked for ringer $want. The ringer is still ${ringerWord(after)}. I didn't count that as done."
    }
}

/**
 * [accepted] is setTorchMode returning. [after] is known only when the camera callback has
 * reported the requested mode. A stale "off" is not a confirmation.
 */
fun torchResult(absent: Boolean, requestedOn: Boolean, before: TorchView, accepted: Boolean, after: TorchView): String {
    val word = if (requestedOn) "on" else "off"
    if (absent) return "This phone has no flashlight. I didn't change one."
    if (before.known && before.on == requestedOn) return "Flashlight is already $word."
    if (!accepted) return "Couldn't change the flashlight. I didn't count it as $word."
    return when {
        after.known && after.on == requestedOn -> "Flashlight is $word."
        after.known && after.on != requestedOn -> "The flashlight is still ${if (after.on) "on" else "off"}. I didn't count that as done."
        else -> "Asked the camera to turn the flashlight $word. It hasn't confirmed that."
    }
}
