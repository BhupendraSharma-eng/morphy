package bhupendra.morphy.core.intents

import java.text.Normalizer
import java.util.Locale

/** Same folding the launcher uses for search. */
fun normalizeLabel(s: String): String =
    Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").trim()

data class LabeledApp(val id: String, val label: String, val packageName: String)

/**
 * When two installed apps share a label, each shown name gains a stable qualifier from its package
 * ("Camera · Motorola", "Camera · Aperture"). Unique labels are left unchanged.
 */
fun distinguishingLabels(apps: List<LabeledApp>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    apps.groupBy { normalizeLabel(it.label) }.values.forEach { group ->
        if (group.size < 2) return@forEach
        val qualifiers = uniqueQualifiers(group.map { it.packageName })
        group.forEachIndexed { index, app ->
            out[app.id] = "${app.label} · ${qualifiers[index]}"
        }
    }
    return out
}

enum class NameTier { Exact, Prefix, Word, Acronym, Contains, Subsequence }

data class AppHit(
    val id: String,
    val spokenName: String,
    val usage: Double = 0.0,
    val picks: Double = 0.0,
    val launches: Int = 0,
)

fun nameTier(query: String, spokenName: String): NameTier? {
    val q = normalizeLabel(query)
    val n = normalizeLabel(spokenName)
    if (q.isEmpty() || n.isEmpty()) return null
    val words = n.split(' ', '-', '.', '_').filter { it.isNotEmpty() }
    return when {
        n == q -> NameTier.Exact
        n.startsWith(q) -> NameTier.Prefix
        words.any { it.startsWith(q) } -> NameTier.Word
        q.length >= 2 && words.joinToString("") { it.take(1) }.startsWith(q) -> NameTier.Acronym
        n.contains(q) -> NameTier.Contains
        q.length >= 3 && isSubsequence(q, n.replace(" ", "")) -> NameTier.Subsequence
        else -> null
    }
}

/**
 * Exact spoken names always rank ahead of prefixes and shortcuts' apps, however often those are used.
 * Picks and usage only reorder apps inside the same tier.
 */
fun rankApps(query: String, apps: List<AppHit>): List<AppHit> =
    apps.mapNotNull { app -> nameTier(query, app.spokenName)?.let { app to it } }
        .sortedWith(
            compareBy<Pair<AppHit, NameTier>> { it.second.ordinal }
                .thenByDescending { it.first.picks }
                .thenByDescending { it.first.usage }
                .thenByDescending { it.first.launches },
        )
        .map { it.first }
        .distinctBy { it.id }

/**
 * A shortcut from another app is hidden once an installed app's name is exactly the query,
 * so "Camera" is the camera apps and not a shortcut that happens to contain that word.
 */
fun keepForeignShortcut(query: String, shortcutAppSpokenName: String, exactAppSpokenNames: Set<String>): Boolean {
    val q = normalizeLabel(query)
    if (q.isEmpty()) return false
    val exact = exactAppSpokenNames.map { normalizeLabel(it) }.toSet()
    if (q in exact && normalizeLabel(shortcutAppSpokenName) != q) return false
    return true
}

/**
 * The app this person already picked for a colliding name, or null when they haven't picked
 * or two picks are tied. Usage is not a pick. This is not an Android default.
 */
fun preferredId(ids: List<String>, pickScore: (String) -> Double): String? {
    if (ids.isEmpty()) return null
    if (ids.size == 1) return ids[0]
    val top = ids.maxOf(pickScore)
    if (top <= 0.0) return null
    return ids.filter { pickScore(it) == top }.singleOrNull()
}

fun packageQualifier(packageName: String): String {
    val p = packageName.lowercase()
    if ("aperture" in p) return "Aperture"
    if ("opencamera" in p) return "Open Camera"
    if ("motorola" in p || "motocamera" in p) return "Motorola"
    if ("google" in p && "camera" in p) return "Google"
    val generic = setOf("com", "org", "net", "io", "android", "app", "apps", "camera", "cameras", "google", "motorola")
    val token = packageName.split('.').asReversed().firstOrNull { part ->
        part.isNotBlank() && part.lowercase() !in generic && part.any { it.isLetter() }
    } ?: packageName.substringAfterLast('.').ifBlank { packageName }
    return token.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
}

private fun uniqueQualifiers(packages: List<String>): List<String> {
    val base = packages.map { packageQualifier(it) }
    if (base.distinct().size == base.size) return base
    val withTail = packages.map { pkg ->
        val q = packageQualifier(pkg)
        if (packages.count { packageQualifier(it) == q } == 1) q
        else "$q (${pkg.substringAfterLast('.')})"
    }
    if (withTail.distinct().size == withTail.size) return withTail
    return packages.map { it }
}

private fun isSubsequence(q: String, s: String): Boolean {
    var i = 0
    for (c in s) if (i < q.length && c == q[i]) i++
    return i == q.length
}
