package bhupendra.morphy.operator

import android.content.Context
import android.content.pm.ShortcutInfo
import bhupendra.morphy.core.operator.CapabilityRegistry
import bhupendra.morphy.core.operator.RouteInput
import bhupendra.morphy.core.operator.StructuredCandidate
import bhupendra.morphy.core.operator.shortcutDestinationVerified
import bhupendra.morphy.device.AppCatalog
import bhupendra.morphy.device.ShortcutEntry

/**
 * Facts for one operate_phone call. Probes [QuietHostClient] (`org.morphy.host.MorphyHostService`)
 * verified by `HOST_SIGNER_SHA256`; falls back to unavailable when the host is absent or unpinned.
 */
internal fun routeFacts(
    context: Context,
    catalog: AppCatalog,
    capabilities: CapabilityRegistry,
    task: String,
): RouteInput {
    val structured = catalog.shortcutsForGoal(task, 6).map { it.toCandidate() }
    val probe = QuietHostClient(context, catalog).probe()
    val host = probe.view
    val quietCapable = host.available && host.compatible
    return RouteInput(
        structured = structured,
        quietSupported = quietCapable || structured.any { capabilities.quietLookup(it.ownerPackage) != null },
        quietConsent = quietCapable,
        hostAvailable = host.available,
        hostCompatible = host.compatible,
        sessionBusy = probe.busy,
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
