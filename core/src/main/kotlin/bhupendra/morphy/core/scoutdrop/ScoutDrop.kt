package bhupendra.morphy.core.scoutdrop

import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.surface.Block
import bhupendra.morphy.core.surface.ButtonSpec
import bhupendra.morphy.core.surface.ButtonStyle
import bhupendra.morphy.core.surface.Surface
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.util.UUID

/** Scout Drop's share activity. Peer choice and the send stay inside that app. */
const val SCOUT_DROP_PACKAGE = "local.scout.drop"
const val SCOUT_DROP_SHARE_CLASS = "local.scout.drop.ShareActivity"
const val ACTION_SEND = "android.intent.action.SEND"
const val ACTION_SEND_MULTIPLE = "android.intent.action.SEND_MULTIPLE"
const val SCOUT_DROP_TOOL = "share_scoutdrop"

/** User-picked files in one handoff. More than this is refused, not trimmed. */
const val MAX_SHARED_FILES = 20

/**
 * How long the temporary read grant stays after the share screen opens.
 * Scout Drop has no completion callback another app can receive, so the grant ends on this timer.
 */
const val GRANT_TTL_MS = 30L * 60L * 1000L

/**
 * What this integration is allowed to do. It is a visible handoff, not a quiet-screen route.
 * [quietEligible] stays false so a failed share is never retried on the user's display by a host.
 */
data class ScoutDropIntegration(
    val packageName: String,
    val operation: String,
    val access: String,
    val sideEffects: String,
    val usesNetwork: Boolean,
    val confirmation: String,
    val verification: String,
    val quietEligible: Boolean,
)

val SCOUT_DROP_INTEGRATION = ScoutDropIntegration(
    packageName = SCOUT_DROP_PACKAGE,
    operation = "share",
    access = "Temporary read of content URIs the user picks in the system document picker. " +
        "Paths, URIs, links, and peers from the model are refused.",
    sideEffects = "Opens Scout Drop's share screen. Scout Drop discovers nearby devices and sends only after the user picks one.",
    usesNetwork = false,
    confirmation = "The user picks the files. Scout Drop asks the user to pick the device.",
    verification = "Report Share opened. Delivery is not confirmed; Scout Drop does not expose a completion callback to other apps.",
    quietEligible = false,
)

val SCOUT_DROP_SPEC = ToolSpec(
    name = SCOUT_DROP_TOOL,
    description = "Share with AirDrop (Scout Drop). Use for requests like \"share via AirDrop\". " +
        "Opens the system file picker, then Scout Drop's share screen, where the user picks a nearby device. " +
        "Do not pass a file path, content URI, link, or device name; those are refused and nothing is shared. " +
        "A successful result means the share screen opened. Do not tell the user the file was sent or delivered.",
    parameters = schema { boolean("multiple", "When true, the user may pick more than one file") },
    risk = Risk.Handoff,
    label = "Sharing with AirDrop",
)

fun scoutDropTool(body: suspend (JsonObject) -> ToolOutcome): Tool = object : Tool {
    override val spec = SCOUT_DROP_SPEC
    override suspend fun run(args: JsonObject) = body(args)
}

/** Exact phrases that can open the picker with no model and no location. Anything with a path or a peer falls through. */
fun isDirectAirDropRequest(text: String): Boolean {
    val trimmed = text.trim().trimEnd('.', '!', '?', '。')
    if (trimmed.any { it == '/' || it == ':' || it == '\\' || it == '\u0000' }) return false
    return trimmed.replace(Regex("\\s+"), " ").lowercase() in DIRECT_AIRDROP_REQUESTS
}

enum class ShareFailure {
    RejectedInput,
    Unavailable,
    Ambiguous,
    Cancelled,
    BackgroundRestricted,
    NotReady,
    Busy,
}

enum class LaunchFailure { NotFound, Background, Rejected }

data class ShareResult(
    val opened: Boolean,
    val message: String,
    val failure: ShareFailure? = null,
    /** When the share screen could not open because Morphy was in the background, the card may retry this. */
    val retryMultiple: Boolean = false,
    val expiresAtMs: Long? = null,
) {
    /** Handoff is not delivery. Scout Drop never tells another app that a transfer finished. */
    val delivered: Boolean get() = false

    init {
        require(!opened || failure == null)
        require(opened || failure != null)
    }
}

data class ComponentMatch(
    val packageName: String,
    val className: String,
    val exported: Boolean,
    val send: Boolean,
    val sendMultiple: Boolean,
)

data class TargetProbe(
    val explicit: ComponentMatch?,
    /** Activities in the Scout Drop package that handle SEND. More than one is ambiguous. Zero still allows the explicit activity. */
    val packageSendHandlers: Int,
)

data class ShareEnvironment(
    /**
     * Morphy's activity is visible (at least started). A document-picker result is delivered at that moment,
     * before resume, and that is still a foreground launch.
     */
    val foreground: Boolean,
    val pickerReady: Boolean,
    val probe: TargetProbe,
)

data class PickedFile(val token: String, val scheme: String, val hasAuthority: Boolean)

sealed interface Selection {
    data object Cancelled : Selection
    data class Files(val items: List<PickedFile>, val reportedCount: Int = items.size) : Selection
}

data class PreparedShare(
    val requestId: String,
    val action: String,
    val tokens: List<String>,
) {
    val packageName: String get() = SCOUT_DROP_PACKAGE
    val className: String get() = SCOUT_DROP_SHARE_CLASS
    val grantRead: Boolean get() = true
}

data class ShareIntentPlan(
    val action: String,
    val packageName: String,
    val className: String,
    val mimeType: String,
    val streamCount: Int,
    val grantRead: Boolean,
    val grantWrite: Boolean,
    val persistable: Boolean,
    val newTask: Boolean,
    val includeClip: Boolean,
)

fun intentPlan(prepared: PreparedShare): ShareIntentPlan = ShareIntentPlan(
    action = prepared.action,
    packageName = prepared.packageName,
    className = prepared.className,
    mimeType = "*/*",
    streamCount = prepared.tokens.size,
    grantRead = prepared.grantRead,
    grantWrite = false,
    persistable = false,
    newTask = false,
    includeClip = true,
)

/** The only launch shape that may be handed to Scout Drop. */
fun ShareIntentPlan.isReviewed(): Boolean {
    val trusted = packageName == SCOUT_DROP_PACKAGE && className == SCOUT_DROP_SHARE_CLASS
    val shape = when (action) {
        ACTION_SEND -> streamCount == 1
        ACTION_SEND_MULTIPLE -> streamCount in 2..MAX_SHARED_FILES
        else -> false
    }
    return trusted && shape && mimeType == "*/*" && grantRead && includeClip && !grantWrite && !persistable && !newTask
}

fun surfaceFor(result: ShareResult): Surface {
    val blocks = mutableListOf<Block>(Block.Text(result.message))
    if (result.failure == ShareFailure.BackgroundRestricted) {
        val args = if (result.retryMultiple) """{"multiple":true}""" else "{}"
        blocks += Block.Buttons(listOf(ButtonSpec(
            "Choose files",
            Action.RunTool(SCOUT_DROP_TOOL, args),
            ButtonStyle.Filled,
        )))
    }
    return Surface(title = "AirDrop", icon = "📤", blocks = blocks)
}

/**
 * Decides whether a share may open. File bytes and device names never enter this type:
 * the device layer keeps user-picked URIs, and Scout Drop draws the device list.
 */
class ShareSession(
    private val now: () -> Long = System::currentTimeMillis,
    private val grantTtlMs: Long = GRANT_TTL_MS,
    private val maxFiles: Int = MAX_SHARED_FILES,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private var pendingId: String? = null
    private var pendingMultiple = false
    private var armed: PreparedShare? = null
    private val grants = LinkedHashMap<String, Long>()

    sealed interface Step {
        data class Pick(val id: String, val multiple: Boolean) : Step
        data class Open(val prepared: PreparedShare) : Step
        data class Stop(val result: ShareResult) : Step
    }

    fun start(args: JsonObject, env: ShareEnvironment): Step = synchronized(lock) { startLocked(args, env) }

    fun picked(id: String, selection: Selection, env: ShareEnvironment): Step = synchronized(lock) {
        pickedLocked(id, selection, env)
    }

    fun launched(prepared: PreparedShare): ShareResult = synchronized(lock) { launchedLocked(prepared) }

    fun fail(id: String, failure: LaunchFailure): ShareResult = synchronized(lock) { failLocked(id, failure) }

    /** The picker went away before a choice. Does not revoke a share that is already armed. */
    fun abandon(id: String): ShareResult = synchronized(lock) {
        if (pendingId != id) return ShareResult(opened = false, message = ShareMessages.STALE, failure = ShareFailure.Cancelled)
        pendingId = null
        ShareResult(opened = false, message = ShareMessages.CANCELLED, failure = ShareFailure.Cancelled)
    }

    /** Stop before the share screen opens. Clears a prepared share that has not launched. */
    fun cancelPrepared(id: String): ShareResult = synchronized(lock) {
        var cleared = false
        if (pendingId == id) {
            pendingId = null
            cleared = true
        }
        if (armed?.requestId == id) {
            armed = null
            cleared = true
        }
        if (!cleared) return ShareResult(opened = false, message = ShareMessages.STALE, failure = ShareFailure.Cancelled)
        ShareResult(opened = false, message = ShareMessages.CANCELLED, failure = ShareFailure.Cancelled)
    }

    fun expire(nowMs: Long): List<String> = synchronized(lock) {
        val due = grants.filterValues { it <= nowMs }.keys.toList()
        due.forEach { grants.remove(it) }
        due
    }

    internal fun grantCount(): Int = synchronized(lock) { grants.size }

    private fun startLocked(args: JsonObject, env: ShareEnvironment): Step {
        val multiple = when (val read = readArgs(args)) {
            Args.Rejected -> return stop(ShareFailure.RejectedInput, ShareMessages.REJECTED)
            is Args.Ok -> read.multiple
        }
        if (pendingId != null || armed != null) return stop(ShareFailure.Busy, ShareMessages.BUSY)
        when (judgeTarget(env.probe)) {
            TargetJudgment.Unavailable -> return stop(ShareFailure.Unavailable, ShareMessages.UNAVAILABLE)
            TargetJudgment.Ambiguous -> return stop(ShareFailure.Ambiguous, ShareMessages.AMBIGUOUS_TARGET)
            is TargetJudgment.Ready -> Unit
        }
        if (!env.foreground) return stop(ShareFailure.BackgroundRestricted, ShareMessages.BACKGROUND, multiple)
        if (!env.pickerReady) return stop(ShareFailure.NotReady, ShareMessages.NOT_READY)
        val id = newId()
        pendingId = id
        pendingMultiple = multiple
        return Step.Pick(id, multiple)
    }

    private fun pickedLocked(id: String, selection: Selection, env: ShareEnvironment): Step {
        if (id != pendingId) return stop(ShareFailure.Cancelled, ShareMessages.STALE)
        val multiple = pendingMultiple
        pendingId = null
        when (selection) {
            Selection.Cancelled -> return stop(ShareFailure.Cancelled, ShareMessages.CANCELLED)
            is Selection.Files -> {
                val count = maxOf(selection.items.size, selection.reportedCount)
                if (count > maxFiles) return stop(ShareFailure.Ambiguous, ShareMessages.TOO_MANY)
                if (selection.items.isEmpty()) return stop(ShareFailure.Cancelled, ShareMessages.CANCELLED)
                if (selection.reportedCount != selection.items.size) return stop(ShareFailure.RejectedInput, ShareMessages.REJECTED)
                if (selection.items.any { !it.accepted() }) return stop(ShareFailure.RejectedInput, ShareMessages.REJECTED)
                if (selection.items.map { it.token }.distinct().size != selection.items.size) {
                    return stop(ShareFailure.RejectedInput, ShareMessages.REJECTED)
                }
                if (!multiple && selection.items.size != 1) return stop(ShareFailure.Ambiguous, ShareMessages.AMBIGUOUS_FILES)
                if (!env.foreground) return stop(ShareFailure.BackgroundRestricted, ShareMessages.BACKGROUND, multiple)
                val target = when (val judged = judgeTarget(env.probe)) {
                    TargetJudgment.Ambiguous -> return stop(ShareFailure.Ambiguous, ShareMessages.AMBIGUOUS_TARGET)
                    TargetJudgment.Unavailable -> return stop(ShareFailure.Unavailable, ShareMessages.UNAVAILABLE)
                    is TargetJudgment.Ready -> judged.target
                }
                val action = if (selection.items.size == 1) ACTION_SEND else ACTION_SEND_MULTIPLE
                if (action == ACTION_SEND_MULTIPLE && !target.sendMultiple) {
                    return stop(ShareFailure.Unavailable, ShareMessages.NO_MULTI)
                }
                val prepared = PreparedShare(id, action, selection.items.map { it.token })
                armed = prepared
                return Step.Open(prepared)
            }
        }
    }

    private fun launchedLocked(prepared: PreparedShare): ShareResult {
        val armedShare = armed
        if (armedShare == null || armedShare.requestId != prepared.requestId ||
            armedShare.action != prepared.action || armedShare.tokens != prepared.tokens
        ) {
            return ShareResult(opened = false, message = ShareMessages.STALE, failure = ShareFailure.Cancelled)
        }
        if (!intentPlan(prepared).isReviewed()) {
            armed = null
            return ShareResult(opened = false, message = ShareMessages.REJECTED, failure = ShareFailure.RejectedInput)
        }
        armed = null
        val expires = now() + grantTtlMs
        prepared.tokens.forEach { grants[it] = expires }
        return ShareResult(opened = true, message = openedMessage(prepared.tokens.size), expiresAtMs = expires)
    }

    private fun failLocked(id: String, failure: LaunchFailure): ShareResult {
        if (pendingId != id && armed?.requestId != id) {
            return ShareResult(opened = false, message = ShareMessages.STALE, failure = ShareFailure.Cancelled)
        }
        val multiple = pendingMultiple
        if (pendingId == id) pendingId = null
        if (armed?.requestId == id) armed = null
        return when (failure) {
            LaunchFailure.Background -> ShareResult(
                opened = false,
                message = ShareMessages.BACKGROUND_LAUNCH,
                failure = ShareFailure.BackgroundRestricted,
                retryMultiple = multiple,
            )
            LaunchFailure.NotFound -> ShareResult(
                opened = false,
                message = ShareMessages.LAUNCH_FAILED,
                failure = ShareFailure.Unavailable,
            )
            LaunchFailure.Rejected -> ShareResult(
                opened = false,
                message = ShareMessages.REJECTED,
                failure = ShareFailure.RejectedInput,
            )
        }
    }
}

internal object ShareMessages {
    const val REJECTED = "Nothing was shared. A file location, link, or device can't be taken from the request. " +
        "Ask again with no path, URI, link, or device, and the user will pick the file."
    const val UNAVAILABLE = "Scout Drop isn't available, so nothing was shared."
    const val AMBIGUOUS_TARGET = "Scout Drop has more than one share target, so none was opened. Nothing was shared."
    const val AMBIGUOUS_FILES = "More than one file came back for a single-file share, so nothing was shared."
    const val TOO_MANY = "Too many files were chosen to share at once, so nothing was shared."
    const val NO_MULTI = "Scout Drop can't take several files in one share, so nothing was shared."
    const val CANCELLED = "Nothing was shared. The file choice was cancelled."
    const val STALE = "That file choice is no longer active. Nothing was shared."
    const val BACKGROUND = "Scout Drop can open only while Morphy is on screen. Nothing was shared."
    const val BACKGROUND_LAUNCH = "Scout Drop couldn't open from the background. Nothing was shared."
    const val NOT_READY = "Scout Drop sharing isn't connected to the screen yet, so nothing was shared."
    const val BUSY = "A file choice is already open. Nothing new was shared."
    const val LAUNCH_FAILED = "Scout Drop didn't open, so nothing was shared."
}

private fun openedMessage(count: Int): String {
    val files = if (count == 1) "1 file" else "$count files"
    return "Share opened for $files. You choose the nearby device in AirDrop. Nothing has been delivered."
}

private fun stop(failure: ShareFailure, message: String, retryMultiple: Boolean = false) =
    ShareSession.Step.Stop(ShareResult(opened = false, message = message, failure = failure, retryMultiple = retryMultiple))

private sealed interface Args {
    data class Ok(val multiple: Boolean) : Args
    data object Rejected : Args
}

private fun readArgs(args: JsonObject): Args {
    if (args.size > 1) return Args.Rejected
    if (args.isEmpty()) return Args.Ok(false)
    val (key, value) = args.entries.first()
    if (key != "multiple") return Args.Rejected
    if (value !is JsonPrimitive || value is JsonNull || value.isString) return Args.Rejected
    val flag = value.booleanOrNull ?: return Args.Rejected
    return Args.Ok(flag)
}

private sealed interface TargetJudgment {
    data object Unavailable : TargetJudgment
    data object Ambiguous : TargetJudgment
    data class Ready(val target: ComponentMatch) : TargetJudgment
}

private fun judgeTarget(probe: TargetProbe): TargetJudgment {
    val explicit = probe.explicit ?: return TargetJudgment.Unavailable
    if (!explicit.isTrustedShareActivity() || !explicit.exported || !explicit.send) return TargetJudgment.Unavailable
    if (probe.packageSendHandlers > 1) return TargetJudgment.Ambiguous
    return TargetJudgment.Ready(explicit)
}

private fun ComponentMatch.isTrustedShareActivity(): Boolean {
    if (packageName != SCOUT_DROP_PACKAGE) return false
    val full = if (className == ".ShareActivity") packageName + className else className
    return full == SCOUT_DROP_SHARE_CLASS
}

private fun PickedFile.accepted(): Boolean =
    scheme == "content" && hasAuthority && TOKEN.matches(token)

private val TOKEN = Regex("^[A-Za-z0-9-]{16,64}$")

private val DIRECT_AIRDROP_REQUESTS = setOf(
    "airdrop",
    "air drop",
    "airdrop this",
    "air drop this",
    "share via airdrop",
    "share via air drop",
    "share with airdrop",
    "share with air drop",
    "share over airdrop",
    "share over air drop",
    "share using airdrop",
    "share using air drop",
    "share this via airdrop",
    "share this via air drop",
    "share this with airdrop",
    "share this with air drop",
    "share this over airdrop",
    "share this over air drop",
    "share this using airdrop",
    "share via scout drop",
    "share via scoutdrop",
    "share with scout drop",
    "share with scoutdrop",
    "share this via scout drop",
    "share this via scoutdrop",
    "share this with scout drop",
    "share this with scoutdrop",
    "share over scout drop",
    "share using scout drop",
)
