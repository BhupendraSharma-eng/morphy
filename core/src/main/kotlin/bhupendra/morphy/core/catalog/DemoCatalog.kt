package bhupendra.morphy.core.catalog

/**
 * Offline demo return-deadline routing.
 *
 * Only an explicit demo request is claimed here ("Check the return deadline for my demo wool socks").
 * The four catalog rows are the fixture identities. Return dates are not stored: a date is shown only when
 * the host lookup says so. Nothing in this file launches an app or calls a model.
 */
data class DemoItem(val sku: String, val name: String, val orderId: String)

object DemoCatalog {
    val items: List<DemoItem> = listOf(
        DemoItem("SKU-SOCK-01", "Wool socks", "ord-1001"),
        DemoItem("SKU-MUG-02", "Scout mug", "ord-1002"),
        DemoItem("SKU-CARD-03", "Transit card", "ord-1003"),
        DemoItem("SKU-SHIRT-04", "Linen shirt", "ord-1004"),
    )
}

/** Status values from MorphyHost ICatalogPilot. The app maps [CatalogReading] onto these. */
object CatalogCodes {
    const val OK = 0
    const val DENIED = 1
    const val BUSY = 2
    const val INVALID = 3
    const val CANCELLED = 4
    const val UNAVAILABLE = 5
    const val NO_DATE = 6
    const val TIMEOUT = 7
}

data class CatalogReading(val status: Int, val item: String, val returnBy: String)

enum class CatalogTone { Success, Neutral, Failure }

data class CatalogPresentation(
    val verified: Boolean,
    val failed: Boolean,
    val tone: CatalogTone,
    val title: String,
    val item: String,
    val retrieved: String?,
    val note: String,
    val retryPhrase: String?,
    val audit: String,
)

sealed interface DemoRoute {
    data object Pass : DemoRoute
    data class Ready(val item: DemoItem) : DemoRoute
    data class Clarify(val options: List<DemoItem>, val question: String) : DemoRoute
    data class Miss(val message: String) : DemoRoute
}

sealed interface DemoReply {
    data class Ready(val item: DemoItem) : DemoReply
    data object Fresh : DemoReply
    data object StillAmbiguous : DemoReply
    data object Unrelated : DemoReply
}

sealed interface DemoDecision {
    data object Ignore : DemoDecision
    data class Ready(val item: DemoItem) : DemoDecision
    data class Clarify(val options: List<DemoItem>, val question: String) : DemoDecision
    data class Miss(val message: String) : DemoDecision
    data class GiveUp(val message: String) : DemoDecision
}

data class DemoTurn(val decision: DemoDecision, val pending: List<DemoItem>?)

const val LOOKUP_PROGRESS = "Looking up your return window"

/** Bound for one host read. A row that arrives after this is not a deadline. */
const val CATALOG_DEADLINE_MS = 15_000L
const val LOCAL_SOURCE = "Retrieved locally from the offline catalog in Morphy display fixture."
const val SCREEN_LEFT_ALONE = "Nothing was opened on your screen."
const val CONSENT_DECLINED = "Cancelled. I didn't read the catalog. $SCREEN_LEFT_ALONE"
const val STOPPED_BEFORE_READ = "Stopped. I didn't read the catalog. $SCREEN_LEFT_ALONE"

private const val CLARIFY_ALL = "Which demo item should I check the return deadline for?"
private const val GIVE_UP =
    "I still can't tell which demo item you mean, so I didn't look anything up. Name one — wool socks, scout mug, transit card, or linen shirt."
private const val MUTATION_REFUSAL =
    "I only look up a demo return deadline. I didn't buy, start a return, or check out anything, and $SCREEN_LEFT_ALONE"
private const val MISS =
    "Nothing in the offline demo catalog matches that. I didn't guess a deadline. $SCREEN_LEFT_ALONE I can check Wool socks, Scout mug, Transit card, or Linen shirt."

private val DEMO = Regex("\\bdemo\\b")
private val OTHER_COMMAND = Regex("^(open|launch|call|dial|play|pause|timer|alarm|torch|flashlight)\\b")
private val PICK = Regex("\\b(that|this|one|first|second|third|fourth|either|both|those|yes|yeah|yep|no|nope)\\b")
private val ORDER_REF = Regex("\\bord[- ]?\\d+\\b", RegexOption.IGNORE_CASE)

/** "Scout" alone is the phone, not the mug. */
private val WEAK = setOf("scout")

private val STOP = setOf(
    "a", "an", "the", "my", "your", "our", "for", "of", "on", "to", "me", "please",
    "what", "whats", "when", "is", "are", "can", "could", "i", "still", "have", "has",
    "do", "does", "did", "deadline", "deadlines", "return", "returns", "returning",
    "window", "date", "by", "demo", "item", "items", "order", "orders", "catalog",
    "offline", "fixture", "show", "tell", "get", "about", "in", "this", "that", "from",
    "and", "or", "last", "day", "time", "until", "before", "how", "long", "it", "its",
    "was", "were", "will", "would", "should", "need", "needs", "want", "just", "also",
    "there", "any", "some", "which", "with", "at", "be", "been", "if", "so", "you",
    "we", "us", "im", "check", "find", "lookup", "look", "up", "search", "sku", "ord",
    "hey", "ok", "okay", "now", "today", "tomorrow", "again", "out", "my",
)

fun demoPhrase(name: String) = "Check the return deadline for my demo $name"

fun routeDemoLookup(text: String): DemoRoute {
    val norm = normalize(text)
    if (!DEMO.containsMatchIn(norm)) return DemoRoute.Pass
    if (isMutation(norm)) return DemoRoute.Miss(MUTATION_REFUSAL)
    val hits = matchItems(norm, DemoCatalog.items)
    val lookup = isReturnLookup(norm) ||
        (norm.contains("deadline") && hits.isNotEmpty()) ||
        (isLookupVerb(norm) && hits.isNotEmpty())
    if (!lookup) return DemoRoute.Pass
    return when (hits.size) {
        0 -> if (namesSomethingElse(norm)) DemoRoute.Miss(MISS) else DemoRoute.Clarify(DemoCatalog.items, CLARIFY_ALL)
        1 -> DemoRoute.Ready(hits[0])
        else -> DemoRoute.Clarify(hits, "Which one should I check — ${hits.joinToString(" or ") { it.name }}?")
    }
}

fun routeDemoReply(text: String, options: List<DemoItem>): DemoReply {
    if (routeDemoLookup(text) !is DemoRoute.Pass) return DemoReply.Fresh
    val norm = normalize(text)
    if (isMutation(norm) || OTHER_COMMAND.containsMatchIn(norm)) return DemoReply.Unrelated
    val hits = matchItems(norm, options)
    if (hits.size == 1) return DemoReply.Ready(hits[0])
    if (hits.size > 1) return DemoReply.StillAmbiguous
    val words = norm.split(' ').filter { it.isNotBlank() }
    if (words.size <= 2 || (words.size <= 5 && PICK.containsMatchIn(norm))) return DemoReply.StillAmbiguous
    return DemoReply.Unrelated
}

/** One clarification, then a choice, a fresh request, or an honest stop. [pending] is the options still on offer. */
fun decideDemo(text: String, pending: List<DemoItem>?): DemoTurn {
    if (pending != null) {
        when (val reply = routeDemoReply(text, pending)) {
            is DemoReply.Ready -> return DemoTurn(DemoDecision.Ready(reply.item), null)
            DemoReply.Fresh -> return decideDemo(text, null)
            DemoReply.StillAmbiguous -> return DemoTurn(DemoDecision.GiveUp(GIVE_UP), null)
            DemoReply.Unrelated -> return DemoTurn(DemoDecision.Ignore, null)
        }
    }
    return when (val route = routeDemoLookup(text)) {
        DemoRoute.Pass -> DemoTurn(DemoDecision.Ignore, null)
        is DemoRoute.Ready -> DemoTurn(DemoDecision.Ready(route.item), null)
        is DemoRoute.Clarify -> DemoTurn(DemoDecision.Clarify(route.options, route.question), route.options)
        is DemoRoute.Miss -> DemoTurn(DemoDecision.Miss(route.message), null)
    }
}

/**
 * What the host actually returned. [returnBy] is shown only for [CatalogCodes.OK] with a real value.
 * Every other status is an honest miss, never a guessed date and never a visible handoff.
 */
fun presentCatalog(reading: CatalogReading, askedName: String, retrievedAt: String): CatalogPresentation {
    val item = redactCatalogText(reading.item.trim()).ifBlank { askedName }
    val date = reading.returnBy.trim()
    if (reading.status == CatalogCodes.OK && date.isNotEmpty()) {
        return presentation(
            verified = true, failed = false, tone = CatalogTone.Success,
            title = returnHeadline(date), item = item, retrieved = retrievedAt,
            note = LOCAL_SOURCE, retry = null, audit = "verified",
        )
    }
    val (title, note, retry, audit, failed) = when (reading.status) {
        CatalogCodes.OK, CatalogCodes.NO_DATE -> Status(
            "I couldn't verify the deadline",
            "$LOCAL_SOURCE $SCREEN_LEFT_ALONE",
            null, "no-date", false,
        )
        CatalogCodes.DENIED -> Status(
            "The offline catalog refused this lookup",
            "I don't have a deadline. $SCREEN_LEFT_ALONE",
            null, "denied", true,
        )
        CatalogCodes.BUSY -> Status(
            "The catalog is busy with another lookup",
            "I didn't start a second one. $SCREEN_LEFT_ALONE",
            demoPhrase(askedName), "busy", true,
        )
        CatalogCodes.INVALID -> Status(
            "That isn't an item the offline catalog can look up",
            "I don't have a deadline. $SCREEN_LEFT_ALONE",
            null, "invalid", true,
        )
        CatalogCodes.CANCELLED -> Status(
            "Lookup cancelled",
            "I don't have a deadline. $SCREEN_LEFT_ALONE",
            null, "cancelled", false,
        )
        CatalogCodes.UNAVAILABLE -> Status(
            "The offline catalog isn't available",
            "I didn't guess a deadline. $SCREEN_LEFT_ALONE",
            demoPhrase(askedName), "unavailable", true,
        )
        CatalogCodes.TIMEOUT -> Status(
            "The lookup timed out before I could verify a deadline",
            SCREEN_LEFT_ALONE,
            demoPhrase(askedName), "timeout", true,
        )
        else -> Status(
            "I couldn't verify the deadline",
            "I didn't guess a deadline. $SCREEN_LEFT_ALONE",
            null, "unknown", true,
        )
    }
    return presentation(false, failed, if (failed) CatalogTone.Failure else CatalogTone.Neutral, title, item, retrievedAt, note, retry, audit)
}

fun stoppedCatalog(askedName: String) = presentation(
    verified = false, failed = false, tone = CatalogTone.Neutral,
    title = "Stopped", item = askedName, retrieved = null,
    note = "I didn't finish the lookup, so I don't have a deadline. $SCREEN_LEFT_ALONE",
    retry = demoPhrase(askedName), audit = "stopped",
)

/** Same digit rule as the fixture: keep the last two digits, hide the rest. Non-digits stay. */
fun maskReference(value: String): String {
    if (value.isEmpty()) return ""
    val digits = value.count { it.isDigit() }
    val hidden = maxOf(0, digits - 2)
    var seen = 0
    val out = StringBuilder(value.length)
    for (c in value) {
        if (c.isDigit()) {
            seen++
            out.append(if (seen <= hidden) '\u2022' else c)
        } else out.append(c)
    }
    return out.toString()
}

/** Mask order ids inside host text. Dates are not order ids and are left alone. */
fun redactCatalogText(text: String): String = ORDER_REF.replace(text) { maskReference(it.value) }

fun demoAuditDetail(sku: String, consent: String): String =
    "app=Morphy display fixture; purpose=return deadline; route=$sku; consent=$consent; changes=none"

fun demoAuditResult(outcome: String, durationMs: Long): String = "$outcome; ${durationMs}ms"

private data class Status(val title: String, val note: String, val retry: String?, val audit: String, val failed: Boolean)

private fun presentation(
    verified: Boolean, failed: Boolean, tone: CatalogTone, title: String, item: String,
    retrieved: String?, note: String, retry: String?, audit: String,
) = CatalogPresentation(verified, failed, tone, title, item, retrieved, note, retry, audit)

private fun returnHeadline(returnBy: String): String {
    val date = returnBy.trim()
    return if (date.length >= 10 && date.regionMatches(0, "return by ", 0, 10, ignoreCase = true)) {
        "Return by " + date.substring(10).trim()
    } else "Return by $date"
}

private fun normalize(text: String) = text.lowercase()
    .replace("'", "")
    .replace(Regex("[^a-z0-9]+"), " ")
    .trim()
    .replace(Regex("\\s+"), " ")

private fun isReturnLookup(norm: String): Boolean {
    if (Regex("\\breturn (deadline|window|date|by)\\b").containsMatchIn(norm)) return true
    if (Regex("\\b(deadline|window|date) to return\\b").containsMatchIn(norm)) return true
    if (norm.contains("return") && Regex("\\b(when|deadline|window|date)\\b").containsMatchIn(norm)) return true
    if (Regex("\\b(can|could) i\\b").containsMatchIn(norm) && norm.contains("return")) return true
    if (Regex("\\bhow long\\b").containsMatchIn(norm) && norm.contains("return")) return true
    return false
}

private fun isLookupVerb(norm: String) = Regex("\\b(check|find|lookup|look up|search)\\b").containsMatchIn(norm)

private fun isMutation(norm: String): Boolean {
    if (Regex("\\b(buy|purchase|refund|pay|place an order)\\b").containsMatchIn(norm)) return true
    if (Regex("\\bcheckout\\b").containsMatchIn(norm)) return true
    if (Regex("\\bcheck out\\b").containsMatchIn(norm) && !isReturnLookup(norm)) return true
    if (Regex("\\b(start|begin)\\b").containsMatchIn(norm) && norm.contains("return") && !isReturnLookup(norm)) return true
    return false
}

private fun namesSomethingElse(norm: String) =
    norm.split(' ').any { it.isNotBlank() && it !in STOP && it.length > 1 }

private fun matchItems(norm: String, within: List<DemoItem>): List<DemoItem> {
    if (norm.isBlank()) return emptyList()
    val compact = norm.replace(" ", "")
    return within.filter { item ->
        val name = normalize(item.name)
        if (hasPhrase(norm, name)) return@filter true
        val sku = normalize(item.sku)
        val skuCompact = sku.replace(" ", "")
        if (hasPhrase(norm, sku) || (skuCompact.length >= 6 && compact.contains(skuCompact))) return@filter true
        val order = normalize(item.orderId)
        val orderCompact = order.replace(" ", "")
        if (hasPhrase(norm, order) || (orderCompact.length >= 6 && compact.contains(orderCompact))) return@filter true
        name.split(' ').any { token -> token !in WEAK && tokenIn(norm, token) }
    }
}

private fun hasPhrase(norm: String, phrase: String) =
    phrase.isNotBlank() && Regex("\\b${Regex.escape(phrase)}\\b").containsMatchIn(norm)

private fun tokenIn(norm: String, token: String): Boolean {
    val stem = token.removeSuffix("s")
    if (stem.length < 3) return false
    return Regex("\\b${Regex.escape(stem)}s?\\b").containsMatchIn(norm)
}
