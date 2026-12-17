package bhupendra.morphy.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.edit
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import bhupendra.morphy.core.intents.AppHit
import bhupendra.morphy.core.intents.LabeledApp
import bhupendra.morphy.core.intents.ListedAction
import bhupendra.morphy.core.intents.distinguishingLabels
import bhupendra.morphy.core.intents.keepForeignShortcut
import bhupendra.morphy.core.intents.matchActions
import bhupendra.morphy.core.intents.preferredId
import bhupendra.morphy.core.intents.rankApps
import bhupendra.morphy.core.operator.shortcutDestinationVerified
import bhupendra.morphy.operator.declaredShortcutPackage

data class AppEntry(
    val label: String,
    val pkg: String,
    val component: ComponentName,
    val user: UserHandle,
    internal val info: LauncherActivityInfo,
    /** Name used for matching. Stays "Camera" when [label] is "Camera · Motorola". */
    val matchName: String = label,
) {
    internal val norm = normalize(matchName)
    internal val words = norm.split(' ', '-', '.', '_').filter { it.isNotEmpty() }
    val key: String get() = "${component.flattenToShortString()}#${user.hashCode()}"
}

/** Icon split into adaptive layers so the UI can clip it into any Material shape. */
/**
 * Fastest-path-first bookkeeping: operator mode (which takes over the phone) is the last resort, so before it
 * runs we check whether the agent looked at the faster, app-provided routes. See OperatorTool.
 */
object ToolTiers {
    @Volatile private var lookedAt = 0L
    @Volatile private var bounced: Pair<String, Long>? = null
    private const val WINDOW_MS = 3 * 60_000L

    fun lookedAtAppActions() { lookedAt = android.os.SystemClock.uptimeMillis() }
    fun recentlyLooked() = android.os.SystemClock.uptimeMillis() - lookedAt < WINDOW_MS

    /** True once per task (within a few minutes): the first operator call for it may be sent back with options. */
    fun shouldBounce(task: String): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        val b = bounced
        if (b != null && b.first == task.trim().lowercase() && now - b.second < WINDOW_MS) return false
        bounced = task.trim().lowercase() to now
        return true
    }
}

/** An app icon pre-masked to its Material shape. [tintable] = a monochrome glyph meant to be tinted (themed icons). */
class AppIcon(val image: ImageBitmap, val tintable: Boolean)

/**
 * Where the last app tile tap happened, so launches can zoom out of the icon. Set by AppTile right before its
 * onClick; read once by [AppCatalog.launch] (stale after a second — e.g. launches the agent makes later).
 */
object LaunchOrigin {
    private data class Tap(
        val key: String,
        val view: java.lang.ref.WeakReference<android.view.View>,
        val rect: android.graphics.Rect,
        val at: Long = android.os.SystemClock.uptimeMillis(),
    )
    private val pending = java.util.concurrent.atomic.AtomicReference<Tap?>()

    fun set(app: String, view: android.view.View, rect: android.graphics.Rect) {
        pending.set(Tap(app, java.lang.ref.WeakReference(view), rect))
    }

    fun take(app: String): Pair<android.view.View, android.graphics.Rect>? {
        val tap = pending.getAndSet(null) ?: return null
        if (tap.key != app || tap.rect.isEmpty || android.os.SystemClock.uptimeMillis() - tap.at >= 1000) return null
        val view = tap.view.get()?.takeIf { it.isAttachedToWindow } ?: return null
        return view to tap.rect
    }
}

internal fun normalize(s: String): String = bhupendra.morphy.core.intents.normalizeLabel(s)

/** An app shortcut ("New chat", "Scan QR"…) — searchable and launchable like an app. */
data class ShortcutEntry(val label: String, val app: AppEntry, internal val info: ShortcutInfo) {
    internal val norm = normalize(label)
    val key: String get() = "${app.key}/${info.id}"
}

class AppCatalog(private val context: Context, private val scope: CoroutineScope) {
    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val prefs = context.getSharedPreferences("launch_counts", Context.MODE_PRIVATE)
    private val hiddenPrefs = context.getSharedPreferences("hidden_apps", Context.MODE_PRIVATE)
    /** Your usage patterns: drive search order and the home screen's app suggestions. */
    val habits = Habits(context)
    private val icons = LruCache<String, AppIcon>(256)
    private val masks = LruCache<String, ImageBitmap>(32)
    private val shortcutIcons = LruCache<String, ImageBitmap>(128)

    private var everything: List<AppEntry> = emptyList()
    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    /** Visible apps (hidden ones excluded). */
    val apps: StateFlow<List<AppEntry>> = _apps
    private val _hidden = MutableStateFlow<List<AppEntry>>(emptyList())
    val hidden: StateFlow<List<AppEntry>> = _hidden
    private val _shortcuts = MutableStateFlow<List<ShortcutEntry>>(emptyList())
    val shortcuts: StateFlow<List<ShortcutEntry>> = _shortcuts

    fun isWork(e: AppEntry) = e.user != Process.myUserHandle()
    private fun isHidden(e: AppEntry) = hiddenPrefs.getBoolean(e.key, false)

    fun setHidden(e: AppEntry, hide: Boolean) {
        hiddenPrefs.edit { if (hide) putBoolean(e.key, true) else remove(e.key) }
        publish()
    }

    private fun publish() {
        val visible = distinguished(everything.filterNot(::isHidden))
        _apps.value = visible
        _hidden.value = distinguished(everything.filter(::isHidden))
        val byKey = visible.associateBy { it.key }
        if (_shortcuts.value.isNotEmpty()) {
            _shortcuts.value = _shortcuts.value.mapNotNull { s ->
                val app = byKey[s.app.key] ?: return@mapNotNull null
                if (app == s.app) s else s.copy(app = app)
            }
        }
    }

    /** Shared labels such as two "Camera" apps get a package qualifier. The spoken name stays the original label. */
    private fun distinguished(apps: List<AppEntry>): List<AppEntry> {
        val shown = distinguishingLabels(apps.map { LabeledApp(it.key, it.matchName, it.pkg) })
        return apps.map { e ->
            val label = shown[e.key] ?: return@map e
            if (label == e.label) e else e.copy(label = label)
        }
    }

    init {
        refresh()
        launcherApps.registerCallback(object : LauncherApps.Callback() {
            override fun onShortcutsChanged(packageName: String, shortcuts: MutableList<ShortcutInfo>, user: UserHandle) = refresh()
            override fun onPackageRemoved(packageName: String, user: UserHandle) = refresh()
            override fun onPackageAdded(packageName: String, user: UserHandle) = refresh()
            override fun onPackageChanged(packageName: String, user: UserHandle) = refresh()
            override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = refresh()
            override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = refresh()
        }, Handler(Looper.getMainLooper()))
    }

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            // The system can drop this call mid-transfer (busy right after an install/update, binder buffer full):
            // keep the apps we already have and try again shortly instead of crashing the home screen.
            repeat(4) { attempt ->
                val list = runCatching {
                    launcherApps.profiles.flatMap { user ->
                        launcherApps.getActivityList(null, user).map {
                            AppEntry(it.label.toString(), it.applicationInfo.packageName, it.componentName, user, it)
                        }
                    }.filter { it.pkg != context.packageName }.sortedBy { it.norm }
                }.onFailure { android.util.Log.w("MorphyApps", "app list failed (try ${attempt + 1}): ${it.message}") }.getOrNull()
                if (list != null) {
                    everything = list
                    publish()
                    _shortcuts.value = runCatching { loadShortcuts(_apps.value) }.getOrDefault(_shortcuts.value)
                    return@launch
                }
                kotlinx.coroutines.delay(1500L * (attempt + 1))
            }
        }
    }

    /** Only the default home app may read other apps' shortcuts. */
    val canUseShortcuts: Boolean get() = runCatching { launcherApps.hasShortcutHostPermission() }.getOrDefault(false)

    private fun loadShortcuts(apps: List<AppEntry>): List<ShortcutEntry> {
        if (!canUseShortcuts) return emptyList()
        val byPkg = apps.groupBy { it.pkg to it.user }
        return launcherApps.profiles.flatMap { user ->
            val q = LauncherApps.ShortcutQuery().setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
            )
            runCatching { launcherApps.getShortcuts(q, user) }.getOrNull().orEmpty().mapNotNull { s ->
                val app = byPkg[s.`package` to user]?.firstOrNull() ?: return@mapNotNull null
                if (!s.isEnabled) return@mapNotNull null
                ShortcutEntry((s.shortLabel ?: s.longLabel ?: return@mapNotNull null).toString(), app, s)
            }
        }.filterNot { isHidden(it.app) }
    }

    fun shortcutsFor(e: AppEntry): List<ShortcutEntry> =
        _shortcuts.value.filter { it.app.key == e.key }.sortedBy { it.info.rank }.take(5)

    fun searchShortcuts(query: String, limit: Int = 4): List<ShortcutEntry> {
        val q = normalize(query)
        if (q.length < 2) return emptyList()
        val exactNames = _apps.value.filter { it.norm == q }.map { it.matchName }.toSet()
        return _shortcuts.value.filter { s ->
            // An exact app name wins over a shortcut from a different app ("Camera" vs Photos' camera shortcut).
            keepForeignShortcut(q, s.app.matchName, exactNames) &&
                (s.norm.contains(q) || (s.app.norm.startsWith(q) && q.length >= 3))
        }
            .sortedWith(compareByDescending<ShortcutEntry> { it.norm.startsWith(q) }.thenByDescending { launches(it.app) })
            .take(limit)
    }

    /**
     * Shortcuts whose labels share the goal's words. Naming an app does not include that app's
     * unrelated shortcuts. Launch counts do not break a tie.
     */
    fun shortcutsForGoal(goal: String, limit: Int = 8): List<ShortcutEntry> {
        val byId = _shortcuts.value.associateBy { it.key }
        return matchActions(goal, listedActions(), limit).mapNotNull { byId[it.id] }
    }

    fun listedActions(): List<ListedAction> = _shortcuts.value.map { shortcut ->
        ListedAction(
            id = shortcut.key,
            label = shortcut.label,
            appLabel = shortcut.app.matchName,
            shownLabel = shortcut.app.label,
            enabled = shortcut.info.isEnabled,
            destinationVerified = shortcutDestinationVerified(shortcut.app.pkg, declaredShortcutPackage(shortcut.info)),
        )
    }

    fun shortcutByKey(key: String): ShortcutEntry? = _shortcuts.value.firstOrNull { it.key == key }

    fun launchShortcut(s: ShortcutEntry): Boolean = runCatching {
        launcherApps.startShortcut(s.info, null, null)
        prefs.edit { putInt(s.app.pkg, launches(s.app) + 1) }
        true
    }.getOrDefault(false)

    /** Call off the main thread. */
    fun loadShortcutIcon(s: ShortcutEntry, sizePx: Int): ImageBitmap? {
        shortcutIcons.get(s.key)?.let { return it }
        val d = runCatching { launcherApps.getShortcutIconDrawable(s.info, context.resources.displayMetrics.densityDpi) }.getOrNull()
            ?: return null
        return d.toBitmap(sizePx, sizePx).asImageBitmap().also { shortcutIcons.put(s.key, it) }
    }

    fun uninstall(e: AppEntry) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${e.pkg}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun launches(e: AppEntry) = prefs.getInt(e.pkg, 0)

    /**
     * Exact spoken names come first, ahead of prefixes and heavier-used lookalikes. Usage and earlier picks
     * only reorder apps inside one tier, so a favourite "Camera FX" cannot outrank an app named Camera.
     */
    fun search(query: String, limit: Int = 12): List<AppEntry> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        val byKey = _apps.value.associateBy { it.key }
        val hits = _apps.value.flatMap { e ->
            val hit = AppHit(e.key, e.matchName, usage = habits.appWeight(e.pkg), picks = habits.pickBoost(q, hitKey(e)), launches = launches(e))
            if (normalize(e.label) == e.norm) listOf(hit) else listOf(hit, hit.copy(spokenName = e.label))
        }
        return rankApps(q, hits).mapNotNull { byKey[it.id] }.take(limit)
    }

    /** The key [Habits.recordPick] remembers an app result under. */
    fun hitKey(e: AppEntry) = "a:" + e.key

    /**
     * Resolves a package, a unique spoken name, or a name this person already picked.
     * Two apps with the same name stay unresolved until that pick exists. Usage is not a pick,
     * and nothing here changes Android's default app.
     */
    fun resolve(nameOrPackage: String): AppEntry? {
        val apps = _apps.value
        apps.firstOrNull { it.pkg == nameOrPackage }?.let { return it }
        val exact = exactMatches(nameOrPackage)
        if (exact.size == 1) return exact[0]
        if (exact.size > 1) {
            val q = normalize(nameOrPackage)
            val id = preferredId(exact.map { it.key }) { key -> habits.pickBoost(q, "a:$key") }
            return exact.firstOrNull { it.key == id }
        }
        return search(nameOrPackage, 1).firstOrNull()
    }

    /** Every visible app whose spoken name or distinguishing label is exactly [name]. */
    fun exactMatches(name: String): List<AppEntry> {
        val q = normalize(name)
        if (q.isEmpty()) return emptyList()
        val ranked = search(name, 24).filter { it.norm == q || normalize(it.label) == q }
        if (ranked.isNotEmpty()) return ranked
        return _apps.value.filter { it.norm == q || normalize(it.label) == q }
    }

    private val audioApps = HashMap<String, Boolean>()

    /** Music/podcast apps (by the category they declare), cached per package. */
    fun isAudioApp(pkg: String): Boolean = synchronized(audioApps) {
        audioApps.getOrPut(pkg) {
            runCatching { context.packageManager.getApplicationInfo(pkg, 0).category == android.content.pm.ApplicationInfo.CATEGORY_AUDIO }
                .getOrDefault(false)
        }
    }

    /** Your most-used music app, if any. */
    fun favouriteAudioApp(): AppEntry? {
        val byPkg = _apps.value.associateBy { it.pkg }
        return habits.topApps(40).firstNotNullOfOrNull { p -> byPkg[p]?.takeIf { isAudioApp(p) } }
            ?: _apps.value.firstOrNull { isAudioApp(it.pkg) }
    }

    /** The apps you're most likely to want right now, best first. */
    fun frequent(limit: Int): List<AppEntry> {
        val byPkg = _apps.value.filterNot(::isWork).associateBy { it.pkg }
        return habits.topApps(limit * 2).mapNotNull { byPkg[it] }.take(limit)
    }

    fun launch(e: AppEntry): Boolean = runCatching {
        // Tapped from a tile: the app grows out of its icon instead of the generic open transition.
        val origin = LaunchOrigin.take(e.key)
        val opts = origin?.let { (v, r) ->
            android.app.ActivityOptions.makeScaleUpAnimation(v, r.left, r.top, r.width(), r.height()).toBundle()
        }
        val screenBounds = origin?.let { (view, rect) ->
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            android.graphics.Rect(rect).apply { offset(location[0], location[1]) }
        }
        launcherApps.startMainActivity(e.component, e.user, screenBounds, opts)
        prefs.edit { putInt(e.pkg, launches(e) + 1) }
        habits.recordLaunch(e.pkg)
        true
    }.getOrDefault(false)

    fun openAppInfo(e: AppEntry) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${e.pkg}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun cachedIcon(e: AppEntry, themed: Boolean): AppIcon? = icons.get(iconKey(e, themed))
    private fun iconKey(e: AppEntry, themed: Boolean) = if (themed) "${e.key}#t" else e.key

    /** App icons are plain circles (the expressive shapes stay on the orb, avatars and the like). */
    private fun shapePath(@Suppress("UNUSED_PARAMETER") e: AppEntry, px: Int): android.graphics.Path =
        android.graphics.Path().apply { addOval(0f, 0f, px.toFloat(), px.toFloat(), android.graphics.Path.Direction.CW) }

    /** Solid shape mask (tinted with the tile colour at draw time). Cheap: one per shape and size. */
    fun shapeMask(e: AppEntry, px: Int): ImageBitmap {
        val key = "${shapeIndex(e)}@$px"
        masks.get(key)?.let { return it }
        val bmp = createBitmap(px, px)
        Canvas(bmp).drawPath(shapePath(e, px), android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG))
        return bmp.asImageBitmap().also { masks.put(key, it) }
    }
    @Suppress("UNUSED_PARAMETER") private fun shapeIndex(e: AppEntry) = 0   // one shape for every icon: a circle

    /**
     * Call off the main thread. Renders the icon already cut to its expressive shape, so tiles draw a plain bitmap —
     * no per-frame path clipping while the drawer slides. Themed: the monochrome layer only (tinted at draw time).
     */
    fun loadIcon(e: AppEntry, sizePx: Int, themed: Boolean): AppIcon {
        val key = iconKey(e, themed)
        icons.get(key)?.let { return it }
        val d = e.info.getIcon(context.resources.displayMetrics.densityDpi)
        fun layers(vararg ds: android.graphics.drawable.Drawable?): Bitmap {
            val bmp = createBitmap(sizePx, sizePx)
            val c = Canvas(bmp)
            // Adaptive layers are drawn full-bleed (72 of 108 dp visible), then cut to the shape.
            val inset = (sizePx * 0.25f).toInt()
            ds.forEach { it?.apply { setBounds(-inset, -inset, sizePx + inset, sizePx + inset); draw(c) } }
            return bmp
        }
        val mono = (d as? AdaptiveIconDrawable)?.monochrome
        val icon = when {
            themed && mono != null -> AppIcon(masked(layers(mono), e, sizePx).asImageBitmap(), tintable = true)
            d is AdaptiveIconDrawable -> AppIcon(masked(layers(d.background, d.foreground), e, sizePx).asImageBitmap(), tintable = false)
            else -> AppIcon(masked(d.toBitmap(sizePx, sizePx), e, sizePx).asImageBitmap(), tintable = false)
        }
        icons.put(key, icon)
        return icon
    }

    private fun masked(src: Bitmap, e: AppEntry, px: Int): Bitmap {
        val out = createBitmap(px, px)
        val c = Canvas(out)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
        c.drawPath(shapePath(e, px), paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        c.drawBitmap(src, null, android.graphics.Rect(0, 0, px, px), paint)
        if (src != out) src.recycle()
        return out
    }
}
