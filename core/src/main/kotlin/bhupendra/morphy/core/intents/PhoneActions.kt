package bhupendra.morphy.core.intents

/**
 * Contact lookup and outbound calls or texts.
 * A partial or soundalike name is never dialed. Several numbers are never reduced to the first one.
 */
enum class ContactMatch { Exact, Partial }

data class ContactRow(val name: String, val number: String, val match: ContactMatch)

sealed class CallChoice {
    data class Place(val name: String, val number: String) : CallChoice()
    data class Ask(val message: String, val rows: List<ContactRow>) : CallChoice()
    data class Refuse(val message: String) : CallChoice()
}

sealed class DialRequest {
    data class Number(val shown: String) : DialRequest()
    data class Rejected(val message: String) : DialRequest()
}

enum class DialRoute { Call, Dialer }

/** Literal LIKE text. `%` and `_` stay characters in the name; they do not become wildcards. */
fun escapeLike(literal: String): String = buildString {
    for (c in literal) when (c) {
        '\\', '%', '_' -> {
            append('\\')
            append(c)
        }
        else -> append(c)
    }
}

fun contactLikeNeedle(name: String): String = "%${escapeLike(name.trim())}%"

fun contactMatch(spoken: String, name: String, fromPhoneticPass: Boolean): ContactMatch {
    if (fromPhoneticPass) return ContactMatch.Partial
    val query = normalizeLabel(spoken)
    if (query.isEmpty()) return ContactMatch.Partial
    return if (query == normalizeLabel(name)) ContactMatch.Exact else ContactMatch.Partial
}

/**
 * Exact spelling and one number may be dialed. Anything else asks or refuses.
 * Phonetic rows are [ContactMatch.Partial] and stay in [CallChoice.Ask].
 */
fun chooseCall(spoken: String, rows: List<ContactRow>): CallChoice {
    val cleaned = rows.map { it.copy(name = it.name.trim(), number = it.number.trim()) }
        .filter { it.name.isNotEmpty() && it.number.isNotEmpty() }
        .distinctBy { normalizeLabel(it.name) to dialIdentity(it.number) }
    if (cleaned.isEmpty()) return CallChoice.Refuse("No contact matches “$spoken”. I didn't call anyone.")
    val exact = cleaned.filter { it.match == ContactMatch.Exact }
    if (exact.isEmpty()) {
        return CallChoice.Ask(
            "No contact is exactly “$spoken”. I didn't call.",
            cleaned,
        )
    }
    val people = exact.groupBy { normalizeLabel(it.name) }
    if (people.size > 1) return CallChoice.Ask("More than one contact is named “$spoken”. I didn't call.", exact)
    val numbers = exact.distinctBy { dialIdentity(it.number) }
    if (numbers.size > 1) return CallChoice.Ask("“${numbers.first().name}” has more than one number. I didn't call.", numbers)
    val one = numbers.first()
    return CallChoice.Place(one.name, one.number)
}

fun describeContactLookup(spoken: String, rows: List<ContactRow>): String = when (val choice = chooseCall(spoken, rows)) {
    is CallChoice.Refuse -> choice.message
    is CallChoice.Place -> "${choice.name}: ${choice.number}"
    is CallChoice.Ask -> choice.message + "\n" + choice.rows.joinToString("\n") { "${it.name}: ${it.number}" }
}

private fun dialIdentity(number: String): String =
    (parseDialNumber(number) as? DialRequest.Number)?.shown ?: number

/** Digits the radio can take. Letters and half-numbers are refused rather than dialed. */
fun parseDialNumber(raw: String?): DialRequest {
    if (raw.isNullOrBlank()) return DialRequest.Rejected("There's no number to call. I didn't place a call.")
    if (raw.any { it !in "0123456789+ ().-" }) return DialRequest.Rejected("That isn't a phone number, so I didn't call.")
    val stripped = raw.filter { it.isDigit() || it == '+' }
    val ok = stripped.matches(Regex("^\\+?[0-9]{3,15}$")) &&
        stripped.count { it == '+' } <= 1 &&
        (!stripped.contains('+') || stripped.startsWith('+'))
    return if (ok) DialRequest.Number(stripped) else DialRequest.Rejected("That isn't a phone number, so I didn't call.")
}

/**
 * [DialRoute.Call] is the phone app accepting ACTION_CALL.
 * [DialRoute.Dialer] only shows the number. A failed call does not become a dialer handoff.
 */
fun dialResult(number: String, route: DialRoute, launched: Boolean): String = when (route) {
    DialRoute.Call -> if (launched) "The phone accepted a call to $number."
    else "The phone didn't start the call to $number. I didn't open the dialer instead."
    DialRoute.Dialer -> if (launched) "Opened the dialer with $number. The call is not placed until you confirm it."
    else "Couldn't open the dialer. The call was not placed."
}

fun smsAddress(raw: String?): DialRequest {
    val parsed = parseDialNumber(raw)
    return if (parsed is DialRequest.Rejected) DialRequest.Rejected("That isn't a phone number, so I didn't send a text.") else parsed
}

fun smsResult(number: String, accepted: Boolean): String = if (accepted) {
    "The phone accepted a text to $number. Delivery isn't confirmed."
} else {
    "The phone didn't take the text to $number. Nothing was sent."
}
