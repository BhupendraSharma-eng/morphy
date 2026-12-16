package bhupendra.morphy.pilot

import android.content.Context
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.morphy.host.ICatalogPilot

/**
 * One catalog row from [ICatalogPilot]. [status] uses the AIDL constants.
 * [item] and [returnBy] are the callback strings, unmodified, or empty when the
 * status does not carry them.
 */
data class CatalogResult(
    val status: Int,
    val item: String,
    val returnBy: String,
)

/**
 * Looks up one of the four offline fixture SKUs through `org.morphy.host.CatalogPilotService`.
 *
 * [ICatalogPilot.lookup] returning [ICatalogPilot.OK] means the host accepted the request.
 * The row arrives on the callback: [ICatalogPilot.OK] is the exact item and return date,
 * and [ICatalogPilot.NO_DATE] is the item with an empty date.
 *
 * [approvedSignerSha256] is the reviewed host certificate allowlist (SHA-256, hex, colons optional).
 * Null reads [HOST_SIGNER_SHA256_META], which ships empty. An empty allowlist does not bind and
 * returns [ICatalogPilot.UNAVAILABLE]. A missing, mismatched, or dead host degrades the same way.
 * There is no local catalog and no other service.
 */
class CatalogClient constructor(
    private val opener: PilotOpener,
    approvedSigners: Set<String>,
    private val requestIds: () -> String,
    private val timeoutMs: Long,
    private val binderDispatcher: CoroutineDispatcher,
) {
    private val approvedSignerSha256: Set<String> = approvedSigners.mapNotNull(::normalizeSignerSha256).toSet()

    constructor(
        context: Context,
        approvedSignerSha256: Collection<String>? = null,
    ) : this(
        opener = AndroidPilotOpener(context.applicationContext),
        approvedSigners = approvedSignerSha256?.let(::parseSignerAllowlist)
            ?: allowlistFromManifest(context.applicationContext),
        requestIds = { UUID.randomUUID().toString() },
        timeoutMs = DEFAULT_TIMEOUT_MS,
        binderDispatcher = Dispatchers.IO,
    )

    suspend fun lookup(sku: String): CatalogResult {
        if (sku !in CATALOG_SKUS) return CatalogResult(ICatalogPilot.INVALID, "", "")
        if (approvedSignerSha256.isEmpty()) return unavailable()
        val result = withTimeoutOrNull(timeoutMs) {
            withContext(binderDispatcher) { perform(sku) }
        }
        return result ?: CatalogResult(ICatalogPilot.TIMEOUT, "", "")
    }

    private suspend fun perform(sku: String): CatalogResult {
        val identity = try {
            opener.identity()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return unavailable()
        } ?: return unavailable()
        if (identity.packageName != HOST_PACKAGE) return unavailable()
        if (identity.kind != KIND_USER && identity.kind != KIND_SYSTEM) return unavailable()
        if (identity.signerSha256 !in approvedSignerSha256) return unavailable()

        val session = try {
            opener.open()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return unavailable()
        }
        val requestId = requestIds()
        try {
            if (runCatching { UUID.fromString(requestId) }.isFailure) return unavailable()
            val version = try {
                session.version()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return unavailable()
            }
            if (version != ICatalogPilot.VERSION) return unavailable()
            return awaitCallback(session, requestId, sku)
        } finally {
            session.close()
        }
    }

    private suspend fun awaitCallback(session: PilotSession, requestId: String, sku: String): CatalogResult =
        suspendCancellableCoroutine { cont ->
            val once = AtomicBoolean(false)
            fun finish(result: CatalogResult) {
                if (!once.compareAndSet(false, true)) return
                cont.resume(result) { _, _, _ -> cancelQuietly(session, requestId) }
            }
            cont.invokeOnCancellation {
                if (once.compareAndSet(false, true)) cancelQuietly(session, requestId)
            }
            try {
                session.linkDeath { finish(unavailable()) }
                if (!cont.isActive) return@suspendCancellableCoroutine
                val accepted = session.lookup(requestId, sku) { id, status, item, returnBy ->
                    if (id != requestId) return@lookup
                    finish(validateCallback(status, item, returnBy) ?: CatalogResult(ICatalogPilot.INVALID, "", ""))
                }
                if (!cont.isActive) return@suspendCancellableCoroutine
                if (accepted != ICatalogPilot.OK) finish(CatalogResult(immediateStatus(accepted), "", ""))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                finish(unavailable())
            }
        }

    private fun cancelQuietly(session: PilotSession, requestId: String) {
        try {
            session.cancel(requestId)
        } catch (_: Exception) {
        }
    }

    private fun unavailable(): CatalogResult = CatalogResult(ICatalogPilot.UNAVAILABLE, "", "")

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
    }
}
