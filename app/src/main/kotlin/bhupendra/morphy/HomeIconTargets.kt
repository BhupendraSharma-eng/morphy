package bhupendra.morphy

import android.content.ComponentName
import android.content.Intent
import android.graphics.RectF
import android.os.Bundle
import android.os.Message
import android.os.UserHandle
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow

internal val LocalHomeTargets = staticCompositionLocalOf<HomeIconTargets?> { null }

/** Quickstep owns the window spring. Only Home tiles participate, never drawer or search results. */
class HomeIconTargets {
    private data class Tile(val component: ComponentName, val user: UserHandle, val read: () -> LayoutCoordinates?)
    private val tiles = mutableMapOf<Any, Tile>()

    internal fun register(token: Any, component: ComponentName, user: UserHandle, coordinates: () -> LayoutCoordinates?) {
        tiles[token] = Tile(component, user, coordinates)
    }

    internal fun remove(token: Any) { tiles.remove(token) }

    // Launcher3 GestureNavContract v1. Missing, split-screen or off-page targets use the system fallback.
    fun reply(intent: Intent) {
        if (!intent.hasCategory(Intent.CATEGORY_HOME)) return
        runCatching {
            val contract = intent.getBundleExtra("gesture_nav_contract_v1") ?: return
            intent.removeExtra("gesture_nav_contract_v1")
            if (!contract.getBoolean("gesture_nav_contract_enable", true)) return
            val component = contract.getParcelable(Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java) ?: return
            val user = contract.getParcelable(Intent.EXTRA_USER, UserHandle::class.java) ?: return
            val callback = contract.getParcelable("android.intent.extra.REMOTE_CALLBACK", Message::class.java) ?: return
            val remote = callback.replyTo ?: return
            val nonce = callback.obj as? android.os.ParcelUuid ?: return
            for ((target, profile, read) in tiles.values) {
                if (target != component || profile != user) continue
                val coordinates = read()?.takeIf { it.isAttached } ?: continue
                val b = coordinates.boundsInWindow()
                if (b.isEmpty || b.width < coordinates.size.width - 1 || b.height < coordinates.size.height - 1) continue
                val result = Message.obtain()
                result.obj = nonce
                result.data = Bundle().apply {
                    putParcelable("gesture_nav_contract_icon_position", RectF(b.left, b.top, b.right, b.bottom))
                }
                remote.send(result)
                return
            }
        }
    }
}
