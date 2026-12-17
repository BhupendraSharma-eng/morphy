package bhupendra.morphy.core.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Explicit narrow contract between Scout Launcher3 Quickstep and the Morphy companion.
 *
 * Security boundaries:
 * - Zero LLM API keys, credentials, or raw PendingIntents cross this boundary.
 * - Intents to [CONVERSATION_ACTIVITY_CLASS] never auto-submit prompts; text arrives only as a draft.
 * - Both sides verify caller/target package identity, user/profile match, and signer trust.
 */
object MorphyBridgeContract {
    const val PROTOCOL_VERSION = 1

    const val MORPHY_PACKAGE = "bhupendra.morphy"
    const val BRIDGE_SERVICE_CLASS = "bhupendra.morphy.scout.MorphyLauncherBridgeService"
    const val CONVERSATION_ACTIVITY_CLASS = "bhupendra.morphy.scout.MorphyConversationActivity"

    const val ACTION_LAUNCHER_BRIDGE = "bhupendra.morphy.action.LAUNCHER_BRIDGE"
    const val ACTION_OPEN_CONVERSATION = "bhupendra.morphy.action.OPEN_CONVERSATION"

    // Explicit non-Home Activity modes
    const val MODE_CONVERSATION = "conversation"
    const val MODE_VOICE = "voice"
    const val MODE_LIVE_VOICE = "live_voice"
    const val MODE_SETTINGS = "settings"
    const val MODE_ACTIVITY = "activity"
    const val MODE_SPACES = "spaces"
    const val MODE_FOR_YOU = "for_you"
    const val MODE_PERMISSIONS = "permissions"

    val VALID_MODES: Set<String> = setOf(
        MODE_CONVERSATION,
        MODE_VOICE,
        MODE_LIVE_VOICE,
        MODE_SETTINGS,
        MODE_ACTIVITY,
        MODE_SPACES,
        MODE_FOR_YOU,
        MODE_PERMISSIONS,
    )

    // Activity extras
    const val EXTRA_MODE = "bhupendra.morphy.extra.MODE"
    const val EXTRA_DRAFT = "bhupendra.morphy.extra.DRAFT"
    const val EXTRA_CONVERSATION_ID = "bhupendra.morphy.extra.CONVERSATION_ID"
    const val EXTRA_CALLER_PACKAGE = "bhupendra.morphy.extra.CALLER_PACKAGE"
    const val EXTRA_CALLER_SURFACE = "bhupendra.morphy.extra.CALLER_SURFACE"

    // Messenger IPC `what` codes: Client -> Service
    const val MSG_SUBSCRIBE = 1
    const val MSG_UNSUBSCRIBE = 2
    const val MSG_REQUEST_SNAPSHOT = 3
    const val MSG_SUBMIT_PROMPT = 4
    const val MSG_SET_DRAFT = 5
    const val MSG_STOP_AGENT = 6
    const val MSG_STOP_WORKSPACE = 7
    const val MSG_CLEAR_CONVERSATION = 8
    const val MSG_RESUME_CONVERSATION = 9
    const val MSG_REOPEN_PARKED = 10
    const val MSG_ON_HOME = 11
    const val MSG_DISMISS_CANVAS_ITEM = 12
    const val MSG_PERFORM_ACTION = 13
    const val MSG_ANSWER_FORM = 14
    const val MSG_MEDIA_COMMAND = 15
    const val MSG_FOR_YOU_COMMAND = 16
    const val MSG_KEEP_TRACK = 17
    const val MSG_DELETE_CONVERSATION = 18
    const val MSG_OPEN_SURFACE = 19
    const val MSG_READ_ALOUD = 20
    const val MSG_OPEN_KEPT = 21
    const val MSG_DELETE_KEPT = 22
    const val MSG_OPEN_LATER = 23
    const val MSG_CLEAR_LATER = 24
    const val MSG_RUN_ACTIVE_RULE = 25
    const val MSG_ACK_EMERGENCY = 26

    // Messenger IPC `what` codes: Service -> Client
    const val MSG_SNAPSHOT = 100
    const val MSG_EVENT = 101

    // Bundle keys
    const val KEY_PROTOCOL_VERSION = "protocol_version"
    const val KEY_SNAPSHOT_JSON = "snapshot_json"
    const val KEY_TEXT = "text"
    const val KEY_ID = "id"
    const val KEY_KEY = "key"
    const val KEY_ACTION_JSON = "action_json"
    const val KEY_JSON = "json"
    const val KEY_COMMAND = "command"
    const val KEY_MODE = "mode"
    const val KEY_EVENT_KIND = "event_kind"

    val ALLOWED_LAUNCHER_PACKAGES: Set<String> = setOf(
        "com.android.launcher3",
        "org.lineageos.trebuchet",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun encodeSnapshot(s: BridgeSnapshot): String = buildJsonObject {
        put("protocolVersion", s.protocolVersion)
        put("aiEnabled", s.aiEnabled)
        put("aiConfigured", s.aiConfigured)
        put("themedIcons", s.themedIcons)
        put("doubleTapSleep", s.doubleTapSleep)
        put("mood", s.mood)
        put("actingLabel", s.actingLabel)
        put("voiceLevel", s.voiceLevel)
        put("liveState", s.liveState)
        put("liveCaption", s.liveCaption)
        put("liveUsd", s.liveUsd)
        s.readingKey?.let { put("readingKey", it) }
        put("inputDraft", s.inputDraft)
        put("activeConversationId", s.activeConversationId)
        put("parked", s.parked)
        s.resumeOffer?.let { r ->
            put("resumeOffer", buildJsonObject {
                put("conversationId", r.conversationId)
                put("title", r.title)
                put("draft", r.draft)
            })
        }
        s.glanceSurface?.let { put("glanceSurface", it) }
        s.emergency?.let { e ->
            put("emergency", buildJsonObject {
                put("who", e.who)
                put("app", e.app)
                put("reason", e.reason)
                put("message", e.message)
                put("at", e.at)
                put("hasOpenAction", e.hasOpenAction)
            })
        }
        put("forYou", JsonArray(s.forYou.map { f ->
            buildJsonObject {
                put("threadKey", f.threadKey)
                put("who", f.who)
                put("app", f.app)
                put("pkg", f.pkg)
                put("summary", f.summary)
                put("replies", JsonArray(f.replies.map(::JsonPrimitive)))
                put("at", f.at)
                f.askJson?.let { put("askJson", it) }
                f.template?.let { put("template", it) }
            }
        }))
        put("players", JsonArray(s.players.map { p ->
            buildJsonObject {
                put("id", p.id)
                put("pkg", p.pkg)
                put("app", p.app)
                put("title", p.title)
                p.artist?.let { put("artist", it) }
                p.artBase64?.let { put("artBase64", it) }
                put("playing", p.playing)
                put("position", p.position)
                put("updatedAt", p.updatedAt)
                put("speed", p.speed)
                put("duration", p.duration)
                put("canPrev", p.canPrev)
                put("canNext", p.canNext)
            }
        }))
        put("workspace", buildJsonObject {
            put("id", s.workspace.id)
            put("phase", s.workspace.phase)
            put("title", s.workspace.title)
            put("detail", s.workspace.detail)
            put("startedAtMs", s.workspace.startedAtMs)
        })
        put("canvas", JsonArray(s.canvas.map { c ->
            buildJsonObject {
                put("kind", c.kind)
                put("key", c.key)
                put("text", c.text)
                put("streaming", c.streaming)
                put("error", c.error)
                c.actionLabel?.let { put("actionLabel", it) }
                c.actionJson?.let { put("actionJson", it) }
                c.surfaceJson?.let { put("surfaceJson", it) }
            }
        }))
        put("conversations", JsonArray(s.conversations.map { c ->
            buildJsonObject {
                put("id", c.id)
                put("title", c.title)
                put("preview", c.preview)
                put("updatedAt", c.updatedAt)
                put("working", c.working)
            }
        }))
        put("spaces", buildJsonObject {
            put("timers", JsonArray(s.spaces.timers.map { t ->
                buildJsonObject { put("label", t.label); put("endsAt", t.endsAt) }
            }))
            s.spaces.nextAlarmAt?.let { put("nextAlarmAt", it) }
            put("activeRules", JsonArray(s.spaces.activeRules.map { r ->
                buildJsonObject {
                    put("id", r.id)
                    put("name", r.name)
                    put("summary", r.summary)
                    put("paused", r.paused)
                }
            }))
            s.spaces.laterDigest?.let { put("laterDigest", it) }
            put("laterItems", JsonArray(s.spaces.laterItems.map { l ->
                buildJsonObject {
                    put("key", l.key)
                    l.threadKey?.let { put("threadKey", it) }
                    put("pkg", l.pkg)
                    put("app", l.app)
                    put("title", l.title)
                    put("text", l.text)
                    put("at", l.at)
                }
            }))
            put("keptItems", JsonArray(s.spaces.keptItems.map { k ->
                buildJsonObject {
                    put("key", k.key)
                    put("kind", k.kind)
                    put("title", k.title)
                    put("note", k.note)
                    put("icon", k.icon)
                    k.url?.let { put("url", it) }
                    k.deadline?.let { put("deadline", it) }
                    k.lastValue?.let { put("lastValue", it) }
                    put("checkedAt", k.checkedAt)
                }
            }))
        })
    }.toString()

    fun decodeSnapshot(raw: String): BridgeSnapshot {
        val o = json.parseToJsonElement(raw).jsonObject
        fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
        fun JsonObject.bool(k: String, def: Boolean = false): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull ?: def
        fun JsonObject.int(k: String, def: Int = 0): Int = (this[k] as? JsonPrimitive)?.intOrNull ?: def
        fun JsonObject.lng(k: String, def: Long = 0L): Long = (this[k] as? JsonPrimitive)?.longOrNull ?: def
        fun JsonObject.flt(k: String, def: Float = 0f): Float = (this[k] as? JsonPrimitive)?.floatOrNull ?: def
        fun JsonObject.dbl(k: String, def: Double = 0.0): Double = (this[k] as? JsonPrimitive)?.doubleOrNull ?: def

        val resumeOffer = (o["resumeOffer"] as? JsonObject)?.let { r ->
            BridgeResumeOffer(
                conversationId = r.str("conversationId").orEmpty(),
                title = r.str("title").orEmpty(),
                draft = r.str("draft").orEmpty(),
            )
        }
        val emergency = (o["emergency"] as? JsonObject)?.let { e ->
            BridgeEmergency(
                who = e.str("who").orEmpty(),
                app = e.str("app").orEmpty(),
                reason = e.str("reason").orEmpty(),
                message = e.str("message").orEmpty(),
                at = e.lng("at"),
                hasOpenAction = e.bool("hasOpenAction"),
            )
        }
        val forYou = (o["forYou"] as? JsonArray).orEmpty().mapNotNull { el ->
            val f = el as? JsonObject ?: return@mapNotNull null
            BridgeForYouItem(
                threadKey = f.str("threadKey").orEmpty(),
                who = f.str("who").orEmpty(),
                app = f.str("app").orEmpty(),
                pkg = f.str("pkg").orEmpty(),
                summary = f.str("summary").orEmpty(),
                replies = (f["replies"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                at = f.lng("at"),
                askJson = f["askJson"] as? JsonObject,
                template = f.str("template"),
            )
        }
        val players = (o["players"] as? JsonArray).orEmpty().mapNotNull { el ->
            val p = el as? JsonObject ?: return@mapNotNull null
            BridgePlayer(
                id = p.str("id").orEmpty(),
                pkg = p.str("pkg").orEmpty(),
                app = p.str("app").orEmpty(),
                title = p.str("title").orEmpty(),
                artist = p.str("artist"),
                artBase64 = p.str("artBase64"),
                playing = p.bool("playing"),
                position = p.lng("position"),
                updatedAt = p.lng("updatedAt"),
                speed = p.flt("speed", 1f),
                duration = p.lng("duration"),
                canPrev = p.bool("canPrev"),
                canNext = p.bool("canNext"),
            )
        }
        val wsObj = o["workspace"] as? JsonObject
        val workspace = if (wsObj != null) BridgeWorkspace(
            id = wsObj.str("id").orEmpty(),
            phase = wsObj.str("phase") ?: "idle",
            title = wsObj.str("title").orEmpty(),
            detail = wsObj.str("detail").orEmpty(),
            startedAtMs = wsObj.lng("startedAtMs"),
        ) else BridgeWorkspace()

        val canvas = (o["canvas"] as? JsonArray).orEmpty().mapNotNull { el ->
            val c = el as? JsonObject ?: return@mapNotNull null
            BridgeCanvasItem(
                kind = c.str("kind").orEmpty(),
                key = c.str("key").orEmpty(),
                text = c.str("text").orEmpty(),
                streaming = c.bool("streaming"),
                error = c.bool("error"),
                actionLabel = c.str("actionLabel"),
                actionJson = c["actionJson"] as? JsonObject,
                surfaceJson = c["surfaceJson"] as? JsonObject,
            )
        }
        val conversations = (o["conversations"] as? JsonArray).orEmpty().mapNotNull { el ->
            val c = el as? JsonObject ?: return@mapNotNull null
            BridgeConversationMeta(
                id = c.str("id").orEmpty(),
                title = c.str("title").orEmpty(),
                preview = c.str("preview").orEmpty(),
                updatedAt = c.lng("updatedAt"),
                working = c.bool("working"),
            )
        }
        val spObj = o["spaces"] as? JsonObject
        val spaces = if (spObj != null) BridgeSpaces(
            timers = (spObj["timers"] as? JsonArray).orEmpty().mapNotNull { el ->
                val t = el as? JsonObject ?: return@mapNotNull null
                BridgeTimer(t.str("label").orEmpty(), t.lng("endsAt"))
            },
            nextAlarmAt = (spObj["nextAlarmAt"] as? JsonPrimitive)?.longOrNull,
            activeRules = (spObj["activeRules"] as? JsonArray).orEmpty().mapNotNull { el ->
                val r = el as? JsonObject ?: return@mapNotNull null
                BridgeRule(r.str("id").orEmpty(), r.str("name").orEmpty(), r.str("summary").orEmpty(), r.bool("paused"))
            },
            laterDigest = spObj.str("laterDigest"),
            laterItems = (spObj["laterItems"] as? JsonArray).orEmpty().mapNotNull { el ->
                val l = el as? JsonObject ?: return@mapNotNull null
                BridgeLaterItem(
                    key = l.str("key").orEmpty(),
                    threadKey = l.str("threadKey"),
                    pkg = l.str("pkg").orEmpty(),
                    app = l.str("app").orEmpty(),
                    title = l.str("title").orEmpty(),
                    text = l.str("text").orEmpty(),
                    at = l.lng("at"),
                )
            },
            keptItems = (spObj["keptItems"] as? JsonArray).orEmpty().mapNotNull { el ->
                val k = el as? JsonObject ?: return@mapNotNull null
                BridgeKeptItem(
                    key = k.str("key").orEmpty(),
                    kind = k.str("kind").orEmpty(),
                    title = k.str("title").orEmpty(),
                    note = k.str("note").orEmpty(),
                    icon = k.str("icon").orEmpty(),
                    url = k.str("url"),
                    deadline = k.str("deadline"),
                    lastValue = k.str("lastValue"),
                    checkedAt = k.lng("checkedAt"),
                )
            },
        ) else BridgeSpaces()

        return BridgeSnapshot(
            protocolVersion = o.int("protocolVersion", PROTOCOL_VERSION),
            aiEnabled = o.bool("aiEnabled"),
            aiConfigured = o.bool("aiConfigured"),
            themedIcons = o.bool("themedIcons"),
            doubleTapSleep = o.bool("doubleTapSleep"),
            mood = o.str("mood") ?: "idle",
            actingLabel = o.str("actingLabel").orEmpty(),
            voiceLevel = o.flt("voiceLevel"),
            liveState = o.str("liveState") ?: "off",
            liveCaption = o.str("liveCaption").orEmpty(),
            liveUsd = o.dbl("liveUsd"),
            readingKey = o.str("readingKey"),
            inputDraft = o.str("inputDraft").orEmpty(),
            activeConversationId = o.str("activeConversationId") ?: "unsaved",
            parked = o.bool("parked"),
            resumeOffer = resumeOffer,
            glanceSurface = o["glanceSurface"] as? JsonObject,
            emergency = emergency,
            forYou = forYou,
            players = players,
            workspace = workspace,
            canvas = canvas,
            conversations = conversations,
            spaces = spaces,
        )
    }
}

data class BridgeSnapshot(
    val protocolVersion: Int = MorphyBridgeContract.PROTOCOL_VERSION,
    val aiEnabled: Boolean = false,
    val aiConfigured: Boolean = false,
    val themedIcons: Boolean = false,
    val doubleTapSleep: Boolean = false,
    val mood: String = "idle",
    val actingLabel: String = "",
    val voiceLevel: Float = 0f,
    val liveState: String = "off",
    val liveCaption: String = "",
    val liveUsd: Double = 0.0,
    val readingKey: String? = null,
    val inputDraft: String = "",
    val activeConversationId: String = "unsaved",
    val parked: Boolean = false,
    val resumeOffer: BridgeResumeOffer? = null,
    val glanceSurface: JsonObject? = null,
    val emergency: BridgeEmergency? = null,
    val forYou: List<BridgeForYouItem> = emptyList(),
    val players: List<BridgePlayer> = emptyList(),
    val workspace: BridgeWorkspace = BridgeWorkspace(),
    val canvas: List<BridgeCanvasItem> = emptyList(),
    val conversations: List<BridgeConversationMeta> = emptyList(),
    val spaces: BridgeSpaces = BridgeSpaces(),
)

data class BridgeResumeOffer(
    val conversationId: String,
    val title: String,
    val draft: String,
)

data class BridgeEmergency(
    val who: String,
    val app: String,
    val reason: String,
    val message: String,
    val at: Long,
    val hasOpenAction: Boolean = false,
)

data class BridgeForYouItem(
    val threadKey: String,
    val who: String,
    val app: String,
    val pkg: String,
    val summary: String,
    val replies: List<String> = emptyList(),
    val at: Long,
    val askJson: JsonObject? = null,
    val template: String? = null,
)

data class BridgePlayer(
    val id: String,
    val pkg: String,
    val app: String,
    val title: String,
    val artist: String? = null,
    val artBase64: String? = null,
    val playing: Boolean = false,
    val position: Long = 0L,
    val updatedAt: Long = 0L,
    val speed: Float = 1f,
    val duration: Long = 0L,
    val canPrev: Boolean = false,
    val canNext: Boolean = false,
)

data class BridgeWorkspace(
    val id: String = "",
    val phase: String = "idle",
    val title: String = "",
    val detail: String = "",
    val startedAtMs: Long = 0L,
)

data class BridgeCanvasItem(
    val kind: String,
    val key: String,
    val text: String = "",
    val streaming: Boolean = false,
    val error: Boolean = false,
    val actionLabel: String? = null,
    val actionJson: JsonObject? = null,
    val surfaceJson: JsonObject? = null,
)

data class BridgeConversationMeta(
    val id: String,
    val title: String,
    val preview: String,
    val updatedAt: Long,
    val working: Boolean = false,
)

data class BridgeSpaces(
    val timers: List<BridgeTimer> = emptyList(),
    val nextAlarmAt: Long? = null,
    val activeRules: List<BridgeRule> = emptyList(),
    val laterDigest: String? = null,
    val laterItems: List<BridgeLaterItem> = emptyList(),
    val keptItems: List<BridgeKeptItem> = emptyList(),
)

data class BridgeTimer(
    val label: String,
    val endsAt: Long,
)

data class BridgeRule(
    val id: String,
    val name: String,
    val summary: String,
    val paused: Boolean = false,
)

data class BridgeLaterItem(
    val key: String,
    val threadKey: String? = null,
    val pkg: String,
    val app: String,
    val title: String,
    val text: String,
    val at: Long,
)

data class BridgeKeptItem(
    val key: String,
    val kind: String,
    val title: String,
    val note: String,
    val icon: String = "",
    val url: String? = null,
    val deadline: String? = null,
    val lastValue: String? = null,
    val checkedAt: Long = 0L,
)

/** Pure policy checks for companion bridge caller trust and non-Home intent normalization. */
object BridgeSecurityPolicy {

    data class CallerCheck(
        val packagesForUid: Set<String>,
        val callerUserId: Int,
        val selfUserId: Int,
        val isSystemApp: Boolean,
        val callerSignerSha256: Set<String>,
        val trustedSignerSha256: Set<String>,
        val allowSameSignerDebug: Boolean = false,
        val selfSignerSha256: Set<String> = emptySet(),
    )

    fun isTrustedLauncherCaller(check: CallerCheck): Boolean {
        if (check.callerUserId != check.selfUserId) return false
        val matchedPackage = check.packagesForUid.any { it in MorphyBridgeContract.ALLOWED_LAUNCHER_PACKAGES }
        if (!matchedPackage) return false
        if (check.isSystemApp) return true
        if (check.trustedSignerSha256.isNotEmpty() &&
            check.callerSignerSha256.any { it.lowercase() in check.trustedSignerSha256.map { d -> d.lowercase() } }
        ) {
            return true
        }
        if (check.allowSameSignerDebug &&
            check.selfSignerSha256.isNotEmpty() &&
            check.callerSignerSha256.any { it in check.selfSignerSha256 }
        ) {
            return true
        }
        return false
    }

    data class TargetCheck(
        val targetPackage: String,
        val targetUserId: Int,
        val selfUserId: Int,
        val isPrimaryUser: Boolean,
        val isManagedProfile: Boolean,
        val isSystemApp: Boolean,
        val targetSignerSha256: Set<String>,
        val trustedSignerSha256: Set<String>,
        val matchesPlatformSigner: Boolean = false,
        val allowDebugCompanion: Boolean = false,
        val selfSignerSha256: Set<String> = emptySet(),
    )

    fun isTrustedCompanionTarget(check: TargetCheck): Boolean {
        if (!check.isPrimaryUser || check.isManagedProfile) return false
        if (check.targetUserId != check.selfUserId) return false
        if (check.targetPackage != MorphyBridgeContract.MORPHY_PACKAGE) return false
        if (check.isSystemApp || check.matchesPlatformSigner) return true
        if (check.trustedSignerSha256.isNotEmpty() &&
            check.targetSignerSha256.any { it.lowercase() in check.trustedSignerSha256.map { d -> d.lowercase() } }
        ) {
            return true
        }
        if (check.allowDebugCompanion) {
            return check.targetSignerSha256.isNotEmpty()
        }
        return false
    }

    data class LaunchRequest(
        val mode: String,
        val draft: String,
        val conversationId: String?,
        val autoSubmit: Boolean = false,
    )

    fun normalizeLaunchMode(rawMode: String?): String =
        rawMode?.trim()?.lowercase()?.takeIf { it in MorphyBridgeContract.VALID_MODES }
            ?: MorphyBridgeContract.MODE_CONVERSATION

    /**
     * External non-Home launch intents may populate a draft or resume an existing thread,
     * never auto-submit prompts on arrival.
     */
    fun sanitizeLaunchRequest(rawMode: String?, rawDraft: String?, rawConversationId: String?): LaunchRequest =
        LaunchRequest(
            mode = normalizeLaunchMode(rawMode),
            draft = rawDraft.orEmpty().take(4000),
            conversationId = rawConversationId?.trim()?.takeIf { it.isNotEmpty() }?.take(128),
            autoSubmit = false,
        )
}
