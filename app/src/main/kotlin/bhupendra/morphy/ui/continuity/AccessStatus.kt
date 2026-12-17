package bhupendra.morphy.ui.continuity

import android.Manifest
import android.app.AppOpsManager
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import bhupendra.morphy.core.continuity.SenseFacts
import bhupendra.morphy.device.NotificationFeed

/** Current grants and roles. Call again after returning from a system screen; nothing here requests access. */
internal fun readSenseFacts(context: Context): SenseFacts {
    fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    val roles = context.getSystemService(RoleManager::class.java)
    val assistantAvailable = roles?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
    return SenseFacts(
        notifications = NotificationFeed.hasAccess(context),
        contacts = granted(Manifest.permission.READ_CONTACTS),
        microphone = granted(Manifest.permission.RECORD_AUDIO),
        usage = usageGranted(context),
        homeRoleHeld = roles?.isRoleHeld(RoleManager.ROLE_HOME) == true,
        assistantRoleAvailable = assistantAvailable,
        assistantRoleHeld = assistantAvailable && roles.isRoleHeld(RoleManager.ROLE_ASSISTANT),
    )
}

private fun usageGranted(context: Context): Boolean = runCatching {
    val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
    ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
        AppOpsManager.MODE_ALLOWED
}.getOrDefault(false)
