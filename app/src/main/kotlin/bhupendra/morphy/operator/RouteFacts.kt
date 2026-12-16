package bhupendra.morphy.operator

import android.content.pm.ShortcutInfo
import bhupendra.morphy.core.operator.CapabilityRegistry
import bhupendra.morphy.core.operator.RouteInput
import bhupendra.morphy.core.operator.StructuredCandidate
import bhupendra.morphy.core.operator.UnavailableQuietHost
import bhupendra.morphy.core.operator.shortcutDestinationVerified
import bhupendra.morphy.device.AppCatalog
import bhupendra.morphy.device.ShortcutEntry

/**
 * Facts for one operate_phone call. Quiet support comes only from the reviewed registry, and the
 * host view is the installed client — [UnavailableQuietHost] until a real host is wired.
 */
internal fun routeFacts(catalog: AppCatalog, capabilities: CapabilityRegistry, task: String): RouteInput {
    val structured = catalog.shortcutsForGoal(task, 6).map { it.toCandidate() }
    val host = UnavailableQuietHost.view()
    return RouteInput(
        structured = structured,
        quietSupported = structured.any { capabilities.quietLookup(it.ownerPackage) != null },
        quietConsent = false,
        hostAvailable = host.available,
        hostCompatible = host.compatible,
        sessionBusy = false,
    )
}

internal fun ShortcutEntry.toCandidate(): StructuredCandidate {
    val declared = declaredShortcutPackage(info)
    return StructuredCandidate(
        id = key,
        label = "${app.label}: $label",
        ownerPackage = app.pkg,
        opensVisibleActivity = true,
        destinationVerified = shortcutDestinationVerified(app.pkg, declared),
    )
}

/** Package a shortcut claims it will open, or null when the platform only exposes the owner. */
internal fun declaredShortcutPackage(info: ShortcutInfo): String? =
    info.intent?.component?.packageName ?: info.intent?.`package` ?: info.activity?.packageName
