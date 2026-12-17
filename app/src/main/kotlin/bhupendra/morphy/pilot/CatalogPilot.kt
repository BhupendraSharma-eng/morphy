package bhupendra.morphy.pilot

import android.content.pm.ApplicationInfo
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import org.morphy.host.ICatalogPilot

/** Offline fixture SKUs. Anything else is rejected before a bind. */
val CATALOG_SKUS: Set<String> = setOf(
    "SKU-SOCK-01",
    "SKU-MUG-02",
    "SKU-CARD-03",
    "SKU-SHIRT-04",
)

const val HOST_PACKAGE = "org.morphy.host"
const val HOST_CLASS = "org.morphy.host.CatalogPilotService"
const val KIND_USER = "user"
const val KIND_SYSTEM = "system"

/** Manifest meta-data: comma-separated reviewed host certificate SHA-256 values. Empty denies. */
const val HOST_SIGNER_SHA256_META = "bhupendra.morphy.pilot.HOST_SIGNER_SHA256"

data class HostIdentity(
    val packageName: String,
    val kind: String,
    val signerSha256: String,
)

data class HostPackageFacts(
    val enabled: Boolean,
    val flags: Int,
    val sharedUserId: String?,
    val servicePresent: Boolean,
    val serviceExported: Boolean,
    val serviceEnabled: Boolean,
    val instant: Boolean,
    val signerSha256: String?,
)

/**
 * One live binding to [HOST_CLASS]. Implementations must not block the main thread
 * inside [cancel] or [close]; those run on cancellation.
 */
interface PilotSession {
    fun version(): Int

    fun lookup(
        requestId: String,
        sku: String,
        onFinished: (requestId: String, status: Int, item: String, returnBy: String) -> Unit,
    ): Int

    fun cancel(requestId: String)

    /** [onDeath] fires at most once, including when the binder is already dead. */
    fun linkDeath(onDeath: () -> Unit)

    fun close()
}

interface PilotOpener {
    fun identity(): HostIdentity?

    suspend fun open(): PilotSession
}

fun userOrSystemKind(flags: Int): String {
    val system = flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
        flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
    return if (system) KIND_SYSTEM else KIND_USER
}

/** A user install and a system image are both eligible. Instant, shared-UID, and disabled hosts are not. */
fun identifyHost(facts: HostPackageFacts): HostIdentity? {
    if (!facts.enabled || facts.instant) return null
    if (!facts.sharedUserId.isNullOrEmpty()) return null
    if (!facts.servicePresent || !facts.serviceExported || !facts.serviceEnabled) return null
    val signer = normalizeSignerSha256(facts.signerSha256) ?: return null
    val kind = userOrSystemKind(facts.flags)
    if (kind != KIND_USER && kind != KIND_SYSTEM) return null
    return HostIdentity(HOST_PACKAGE, kind, signer)
}

fun normalizeSignerSha256(value: String?): String? {
    if (value.isNullOrBlank()) return null
    val hex = value.trim().lowercase().replace(":", "").replace(" ", "")
    if (hex.length != 64 || hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    return hex
}

fun parseSignerAllowlist(values: Iterable<String>): Set<String> =
    values.mapNotNull(::normalizeSignerSha256).toSet()

fun parseSignerAllowlist(raw: String?): Set<String> {
    if (raw.isNullOrBlank()) return emptySet()
    return parseSignerAllowlist(raw.split(',', '\n'))
}

fun sha256Hex(bytes: ByteArray): String? = try {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    buildString(digest.size * 2) {
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            append(HEX[value ushr 4])
            append(HEX[value and 0x0f])
        }
    }
} catch (_: NoSuchAlgorithmException) {
    null
}

/**
 * Callback contract: [ICatalogPilot.OK] keeps the exact item and date.
 * [ICatalogPilot.NO_DATE] keeps the exact item and requires an empty date.
 * A malformed payload is rejected by returning null.
 */
fun validateCallback(status: Int, item: String, returnBy: String): CatalogResult? = when (status) {
    ICatalogPilot.OK ->
        if (item.isBlank() || returnBy.isBlank()) null else CatalogResult(status, item, returnBy)
    ICatalogPilot.NO_DATE ->
        if (item.isBlank() || returnBy.isNotEmpty()) null else CatalogResult(status, item, "")
    ICatalogPilot.DENIED,
    ICatalogPilot.BUSY,
    ICatalogPilot.INVALID,
    ICatalogPilot.CANCELLED,
    ICatalogPilot.UNAVAILABLE,
    ICatalogPilot.TIMEOUT,
    -> CatalogResult(status, "", "")
    else -> null
}

/**
 * First inspection status wins. [seal] drops anything not yet accepted, including a late success
 * after stop, timeout, or binder death.
 */
internal class TerminalGate {
    private val lock = Any()
    private var sealed = false
    private var status: Int? = null

    fun offer(status: Int): Boolean = synchronized(lock) {
        if (sealed || this.status != null) return false
        this.status = status
        true
    }

    fun seal() = synchronized(lock) { sealed = true }

    fun status(): Int? = synchronized(lock) { status }
}

/** A synchronous lookup status is a refusal. Success is never taken from this return. */
fun immediateStatus(status: Int): Int = when (status) {
    ICatalogPilot.DENIED,
    ICatalogPilot.BUSY,
    ICatalogPilot.INVALID,
    ICatalogPilot.CANCELLED,
    ICatalogPilot.UNAVAILABLE,
    ICatalogPilot.NO_DATE,
    ICatalogPilot.TIMEOUT,
    -> status
    else -> ICatalogPilot.INVALID
}

private const val HEX = "0123456789abcdef"
