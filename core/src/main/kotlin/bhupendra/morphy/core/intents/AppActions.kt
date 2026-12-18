package bhupendra.morphy.core.intents

/**
 * One shortcut an app published. [destinationVerified] is the caller's check that it stays in [appLabel]'s package.
 * Ranking does not use how often the app is opened.
 */
data class ListedAction(
    val id: String,
    val label: String,
    val appLabel: String,
    val shownLabel: String,
    val enabled: Boolean,
    val destinationVerified: Boolean,
)

sealed class ActionSelection {
    data object Miss : ActionSelection()
    data class Open(val action: ListedAction) : ActionSelection()
    data class Ask(
        val message: String,
        val actions: List<ListedAction>,
        val namedAppOnly: Boolean,
        val partial: Boolean = false,
    ) : ActionSelection()
    data class Refuse(val message: String) : ActionSelection()
}

private val actionStops = setOf(
    "the", "a", "an", "to", "for", "on", "in", "my", "me", "of", "and", "please", "with", "app",
)

private data class Scored(val action: ListedAction, val hits: Int, val covered: Boolean)

/**
 * Shortcuts whose label shares a word with the goal. Naming an app limits the list to that app,
 * and does not pull in its other shortcuts unless the goal is only the app's name.
 */
fun matchActions(goal: String, actions: List<ListedAction>, limit: Int = 8): List<ListedAction> =
    scoreActions(goal, actions).rows.map { it.action }.distinctBy { it.id }.take(limit)

/**
 * Opens only a single enabled, destination-checked shortcut that covers every leftover word.
 * A tie, a partial word match, or an app name on its own asks or does nothing.
 */
fun selectAction(goal: String, actions: List<ListedAction>): ActionSelection {
    val scored = scoreActions(goal, actions)
    if (scored.namedAppOnly) {
        if (scored.rows.isEmpty()) return ActionSelection.Miss
        return ActionSelection.Ask(
            "These shortcuts match the app name only. I didn't open one.",
            scored.rows.map { it.action },
            namedAppOnly = true,
        )
    }
    if (scored.rows.isEmpty()) return ActionSelection.Miss
    val full = scored.rows.filter { it.covered && it.hits > 0 }
    if (full.isEmpty()) {
        return ActionSelection.Ask(
            "Nothing matches all of that. I didn't open one.",
            scored.rows.map { it.action }.distinctBy { it.id }.take(8),
            namedAppOnly = false,
            partial = true,
        )
    }
    val top = full.maxOf { it.hits }
    val leaders = full.filter { it.hits == top }.distinctBy { it.action.id }
    if (leaders.size > 1) {
        return ActionSelection.Ask(
            "More than one action matches. I didn't open one.",
            leaders.map { it.action }.take(8),
            namedAppOnly = false,
        )
    }
    val winner = leaders.single().action
    if (!winner.enabled) return ActionSelection.Refuse("${winner.shownLabel}: ${winner.label} is turned off. I didn't open it.")
    if (!winner.destinationVerified) {
        return ActionSelection.Refuse("Not opened: ${winner.shownLabel}'s “${winner.label}” goes to another app. I didn't run it.")
    }
    return ActionSelection.Open(winner)
}

fun describeActions(actions: List<ListedAction>): String {
    if (actions.isEmpty()) return "No app action matches that. I didn't open one."
    return "App actions. run_app_action only the runnable ones. Opening a shortcut is not the same as finishing the task.\n" +
        actions.joinToString("\n") { action -> "- ${actionLine(action)}" }
}

fun describeAppShortcuts(appLabel: String, actions: List<ListedAction>): String {
    if (actions.isEmpty()) return "No shortcuts are published for $appLabel. I didn't open one."
    return "Shortcuts in $appLabel. I didn't open one.\n" + actions.joinToString("\n") { "- ${actionLine(it)}" }
}

fun actionResult(action: ListedAction, launched: Boolean): String = when {
    !action.enabled -> "${action.shownLabel}: ${action.label} is turned off. I didn't open it."
    !action.destinationVerified -> "Not opened: ${action.shownLabel}'s “${action.label}” goes to another app. I didn't run it."
    launched -> "Opened ${action.shownLabel}: ${action.label}. That's the app's screen, not a finished task."
    else -> "Couldn't open ${action.shownLabel}: ${action.label}."
}

private data class ScoreSet(val rows: List<Scored>, val namedAppOnly: Boolean)

private fun scoreActions(goal: String, actions: List<ListedAction>): ScoreSet {
    val goalWords = actionWords(goal)
    if (goalWords.isEmpty() || actions.isEmpty()) return ScoreSet(emptyList(), namedAppOnly = false)
    val named = actions.filter { appNamed(goal, it) }
    val nameWords = named.flatMap { actionWords(it.appLabel) + actionWords(it.shownLabel) }.toSet()
    val leftover = goalWords.filter { it !in nameWords }
    if (named.isNotEmpty() && leftover.isEmpty()) {
        val rows = named.distinctBy { it.id }
            .sortedWith(compareBy<ListedAction> { !it.enabled }.thenBy { it.shownLabel.lowercase() }.thenBy { it.label.lowercase() }.thenBy { it.id })
            .map { Scored(it, hits = 0, covered = false) }
        return ScoreSet(rows, namedAppOnly = true)
    }
    val pool = if (named.isNotEmpty()) named else actions
    val against = if (named.isNotEmpty()) leftover else goalWords
    val rows = pool.mapNotNull { action ->
        val labelWords = actionWords(action.label)
        val hits = against.count { word -> wordHits(word, labelWords) }
        if (hits == 0) null else Scored(action, hits, covered = against.all { wordHits(it, labelWords) })
    }.sortedWith(
        compareByDescending<Scored> { it.covered }
            .thenByDescending { it.hits }
            .thenBy { it.action.shownLabel.lowercase() }
            .thenBy { it.action.label.lowercase() }
            .thenBy { it.action.id },
    )
    return ScoreSet(rows, namedAppOnly = false)
}

private fun actionLine(action: ListedAction): String {
    val note = when {
        !action.enabled -> "turned off"
        !action.destinationVerified -> "not runnable: destination isn't ${action.shownLabel}"
        else -> "runnable"
    }
    return "id=${action.id} · ${action.shownLabel}: ${action.label} · $note"
}

private fun appNamed(goal: String, action: ListedAction): Boolean {
    val goalNorm = normalizeLabel(goal)
    val goalWords = actionWords(goal).toSet()
    return listOf(action.appLabel, action.shownLabel).any { raw ->
        val name = normalizeLabel(raw)
        if (name.length >= 3 && goalNorm.contains(name)) return@any true
        val nameWords = actionWords(raw)
        nameWords.isNotEmpty() && nameWords.all { it in goalWords }
    }
}

private fun actionWords(text: String): List<String> =
    normalizeLabel(text).split(Regex("[^a-z0-9]+")).filter { it.length >= 2 && it !in actionStops }

private fun wordHits(goalWord: String, labelWords: List<String>): Boolean = labelWords.any { labelWord ->
    labelWord == goalWord ||
        (goalWord.length >= 4 && labelWord.startsWith(goalWord)) ||
        (labelWord.length >= 4 && goalWord.startsWith(labelWord))
}
