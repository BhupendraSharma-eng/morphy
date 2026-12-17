package bhupendra.morphy.core.intents

import java.net.URI
import java.util.Locale

sealed class PlaceRequest {
    data class Go(val place: String) : PlaceRequest()
    data class Show(val place: String) : PlaceRequest()
    data class Rejected(val message: String) : PlaceRequest()
    data object None : PlaceRequest()
}

enum class PlaceKind { Navigate, Show }

enum class PlaceLaunch { Navigation, Pin, None }

sealed class LinkRequest {
    data class Handoff(val uri: String, val kind: String) : LinkRequest()
    data class Rejected(val message: String) : LinkRequest()
    data object None : LinkRequest()
}

sealed class SearchText {
    data class Ready(val query: String) : SearchText()
    data class Rejected(val message: String) : SearchText()
}

private val junkPlace = setOf("to", "the", "a", "an", "map", "maps", "there", "here")

fun parsePlaceUtterance(text: String): PlaceRequest {
    val raw = intentText(text)
    val go = Regex("^(?:navigate|directions|drive|take me)(?:\\s+to)?\\s+(.+)$").find(raw)
    val show = Regex("^(?:show|find)\\s+(.+?)\\s+on\\s+(?:the\\s+)?map$").find(raw)
    val mapOf = Regex("^map\\s+of\\s+(.+)$").find(raw)
    val captured = go?.groupValues?.get(1) ?: show?.groupValues?.get(1) ?: mapOf?.groupValues?.get(1)
        ?: return PlaceRequest.None
    val place = cleanPlace(captured)
        ?: return PlaceRequest.Rejected("There's no place in that. I didn't open a map.")
    return if (go != null) PlaceRequest.Go(place) else PlaceRequest.Show(place)
}

fun cleanPlace(raw: String): String? {
    val place = raw.trim().replace(Regex("\\s+"), " ")
    if (place.isEmpty() || place.length > 200) return null
    if (place.lowercase(Locale.US) in junkPlace) return null
    return place
}

/**
 * What actually launched. A pin is not navigation, and a failed navigation intent
 * does not become a pin unless [PlaceLaunch.Pin] is what was asked for.
 */
fun placeResult(place: String, kind: PlaceKind, launch: PlaceLaunch): String = when (kind) {
    PlaceKind.Navigate -> when (launch) {
        PlaceLaunch.Navigation -> "Handed navigation for “$place” to a maps app. I can't see whether the route started."
        PlaceLaunch.Pin -> "A map pin opened for “$place”. Navigation was not started."
        PlaceLaunch.None -> "No maps app started navigation for “$place”. I didn't open a pin instead."
    }
    PlaceKind.Show -> when (launch) {
        PlaceLaunch.Pin -> "Opened a map pin for “$place”. Navigation was not started."
        PlaceLaunch.Navigation -> "A maps app opened navigation for “$place”. I asked only for a pin."
        PlaceLaunch.None -> "No maps app opened “$place”."
    }
}

/**
 * Links Morphy may hand to another app. Other schemes, blank targets, and passwords in the URL
 * are refused. [required] is for the tool, where an empty argument is itself a refusal.
 */
fun classifyLink(raw: String, required: Boolean = false): LinkRequest {
    val text = raw.trim()
    if (text.isEmpty()) {
        return if (required) LinkRequest.Rejected("There's no link. Nothing was opened.") else LinkRequest.None
    }
    val uri = runCatching { URI(text) }.getOrNull()
    val scheme = uri?.scheme?.lowercase(Locale.US)
    if (uri == null || scheme.isNullOrEmpty()) {
        return if (required || "://" in text) {
            LinkRequest.Rejected("That link isn't usable. I didn't open it.")
        } else {
            LinkRequest.None
        }
    }
    val kind = when (scheme) {
        "http", "https" -> "link"
        "mailto" -> "email"
        "tel" -> "phone number"
        "geo" -> "place"
        "sms", "smsto" -> "message"
        else -> return LinkRequest.Rejected("I don't open $scheme links. Nothing was opened.")
    }
    val user = uri.userInfo
    if (user != null && ':' in user) return LinkRequest.Rejected("That link has a password in it. I didn't open it.")
    if (!linkHasTarget(scheme, uri)) return LinkRequest.Rejected("That $kind doesn't say where to go. I didn't open it.")
    return LinkRequest.Handoff(text, kind)
}

fun linkResult(kind: String, launched: Boolean): String = if (launched) {
    "Handed that $kind to an app. I can't see what it did with it."
} else {
    "Nothing accepted that $kind. I didn't open a different app."
}

fun browserSearchQuery(raw: String?): SearchText {
    val query = raw?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
    return if (query.isEmpty()) SearchText.Rejected("There's nothing to search for. I didn't open a browser.")
    else SearchText.Ready(query)
}

fun browserSearchResult(query: String, launched: Boolean): String = if (launched) {
    "Handed “$query” to the search app. I can't see the results."
} else {
    "No search app took “$query”. I didn't open a browser."
}

private fun linkHasTarget(scheme: String, uri: URI): Boolean = when (scheme) {
    "http", "https" -> !uri.host.isNullOrBlank()
    "mailto" -> uri.schemeSpecificPart.matches(Regex("^[^\\s@]+@[^\\s@]+$"))
    "tel", "sms", "smsto" -> {
        val digits = uri.schemeSpecificPart.filter { it.isDigit() }
        digits.length in 3..15
    }
    "geo" -> uri.schemeSpecificPart.isNotBlank() && uri.schemeSpecificPart != "0,0?q="
    else -> false
}
