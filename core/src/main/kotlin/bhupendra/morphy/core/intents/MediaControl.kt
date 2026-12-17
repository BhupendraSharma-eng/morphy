package bhupendra.morphy.core.intents

/**
 * Explicit playback. Pause, play and stop each keep their own meaning.
 * A toggle key is never a stand-in: pause must not resume, and an unknown command must not start playback.
 */
enum class MediaVerb { Play, Pause, Stop, Next, Previous }

sealed class MediaEffect {
    /** Send this verb's own key. Never a play/pause toggle. */
    data class Key(val verb: MediaVerb) : MediaEffect()
    /** The requested state is already true, so no key is sent. */
    data class Unchanged(val message: String) : MediaEffect()
    /** The command is not a real transport action. Nothing is sent. */
    data class Rejected(val message: String) : MediaEffect()
}

private val mediaUtterance = Regex(
    "^(play|pause|resume|stop|next|skip|previous|prev)(?:\\s+(?:the\\s+)?(?:music|song|track|it|this))?$",
    RegexOption.IGNORE_CASE,
)

/** The word the person said, or null when this is not a bare transport command. */
fun parseMediaUtterance(text: String): String? {
    val m = mediaUtterance.matchEntire(text.trim().trimEnd('.', '!', '?')) ?: return null
    return m.groupValues[1].lowercase()
}

/**
 * [playing] is the device's current music state.
 * Play and resume while already playing do not send a key (a toggle would pause).
 * Pause while not playing does not send a key (a toggle would resume).
 * `play_pause` is resolved to play or pause from that state, then sent as that explicit key.
 * Anything else is rejected and does not become play.
 */
fun resolveMedia(action: String?, playing: Boolean): MediaEffect {
    val verb = when (action?.trim()?.lowercase()) {
        "play", "resume" -> MediaVerb.Play
        "pause" -> MediaVerb.Pause
        "stop" -> MediaVerb.Stop
        "next", "skip" -> MediaVerb.Next
        "previous", "prev" -> MediaVerb.Previous
        "play_pause" -> if (playing) MediaVerb.Pause else MediaVerb.Play
        else -> return MediaEffect.Rejected("That isn't a playback command, so I didn't change what's playing.")
    }
    return when (verb) {
        MediaVerb.Play -> if (playing) MediaEffect.Unchanged("Already playing.") else MediaEffect.Key(MediaVerb.Play)
        MediaVerb.Pause -> if (playing) MediaEffect.Key(MediaVerb.Pause) else MediaEffect.Unchanged("Already paused.")
        MediaVerb.Stop -> MediaEffect.Key(MediaVerb.Stop)
        MediaVerb.Next -> MediaEffect.Key(MediaVerb.Next)
        MediaVerb.Previous -> MediaEffect.Key(MediaVerb.Previous)
    }
}
