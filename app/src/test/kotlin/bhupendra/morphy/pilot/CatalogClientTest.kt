package bhupendra.morphy.pilot

import android.content.pm.ApplicationInfo
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.morphy.host.ICatalogPilot

class CatalogClientTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(8)

    @Test
    fun acceptsOnlyTheFourFixtureSkus() {
        assertEquals(
            setOf("SKU-SOCK-01", "SKU-MUG-02", "SKU-CARD-03", "SKU-SHIRT-04"),
            CATALOG_SKUS,
        )
        val opener = FakeOpener(FakeSession())
        val client = client(opener)
        for (sku in listOf("", "  ", "sku-sock-01", "SKU-SOCK-01 ", "SKU-OTHER")) {
            val result = runBlocking { client.lookup(sku) }
            assertEquals(sku, ICatalogPilot.INVALID, result.status)
            assertEquals("", result.item)
            assertEquals("", result.returnBy)
        }
        assertEquals(0, opener.identityCalls)
        assertEquals(0, opener.openCalls)
    }

    @Test
    fun emptyAllowlistDoesNotBind() {
        val opener = FakeOpener(FakeSession())
        val result = runBlocking { client(opener, signers = emptySet()).lookup("SKU-SOCK-01") }
        assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
        assertEquals("", result.item)
        assertEquals("", result.returnBy)
        assertEquals(0, opener.identityCalls)
        assertEquals(0, opener.openCalls)
    }

    @Test
    fun signerMismatchDoesNotBindOrInventARow() {
        val opener = FakeOpener(FakeSession(), identity = identity(signer = "b".repeat(64)))
        val result = runBlocking { client(opener, signers = setOf("a".repeat(64))).lookup("SKU-SOCK-01") }
        assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
        assertEquals("", result.item)
        assertEquals("", result.returnBy)
        assertEquals(1, opener.identityCalls)
        assertEquals(0, opener.openCalls)
    }

    @Test
    fun colonFormSignerMatchesAndBothInstallKindsBind() {
        val signer = "ab".repeat(32)
        val allowlist = setOf(signer.chunked(2).joinToString(":").uppercase())
        for (kind in listOf(KIND_USER, KIND_SYSTEM)) {
            val session = FakeSession()
            val opener = FakeOpener(session, identity = identity(kind = kind, signer = signer))
            val result = runBlocking {
                val pending = flight { client(opener, signers = allowlist).lookup("SKU-MUG-02") }
                check(session.capturedSku == "SKU-MUG-02")
                session.callback(ICatalogPilot.OK, "Scout mug", "4 January")
                pending.await()
            }
            assertEquals(kind, ICatalogPilot.OK, result.status)
            assertEquals("Scout mug", result.item)
            assertEquals("4 January", result.returnBy)
            assertEquals(1, opener.openCalls)
        }
    }

    @Test
    fun missingHostAndFailedBindDegradeWithoutALocalAnswer() {
        val missing = FakeOpener(FakeSession(), identity = null)
        val missingResult = runBlocking { client(missing).lookup("SKU-SOCK-01") }
        assertEquals(ICatalogPilot.UNAVAILABLE, missingResult.status)
        assertEquals("", missingResult.item)
        assertEquals(0, missing.openCalls)

        val broken = FakeOpener(FakeSession(), openError = PilotUnavailable())
        val brokenResult = runBlocking { client(broken).lookup("SKU-SHIRT-04") }
        assertEquals(ICatalogPilot.UNAVAILABLE, brokenResult.status)
        assertEquals("", brokenResult.item)
        assertEquals("", brokenResult.returnBy)
        assertEquals(1, broken.openCalls)
    }

    @Test
    fun wrongProtocolDoesNotCallLookup() {
        val session = FakeSession().apply { version = 2 }
        val opener = FakeOpener(session)
        val result = runBlocking { client(opener).lookup("SKU-SOCK-01") }
        assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
        assertEquals("", result.item)
        assertNull(session.capturedSku)
        assertTrue(session.events.contains("close"))
        assertTrue(!session.events.contains("cancel"))
    }

    @Test
    fun requestIdsAreFreshUuids() = runBlocking {
        val ids = mutableListOf<String>()
        val session = FakeSession()
        val opener = FakeOpener(session)
        val client = client(opener, ids = { UUID.randomUUID().toString().also { ids += it } })
        val first = flight { client.lookup("SKU-SOCK-01") }
        val firstId = session.capturedId!!
        session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
        first.await()
        session.arm()
        val second = flight { client.lookup("SKU-SHIRT-04") }
        val secondId = session.capturedId!!
        session.callback(ICatalogPilot.OK, "Linen shirt", "1 March")
        second.await()
        assertEquals(listOf(firstId, secondId), ids)
        assertTrue(firstId != secondId)
        ids.forEach { id ->
            val parsed = UUID.fromString(id)
            assertEquals(4, parsed.version())
            assertEquals(id, parsed.toString())
        }
    }

    @Test
    fun nonUuidIsNotSent() {
        val session = FakeSession()
        val result = runBlocking { client(FakeOpener(session), ids = { "not-a-uuid" }).lookup("SKU-SOCK-01") }
        assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
        assertNull(session.capturedSku)
        assertEquals(listOf("close"), session.events)
    }

    @Test
    fun lookupOkWaitsForTheExactCallback() = runBlocking {
        val rows = listOf(
            Triple("SKU-SOCK-01", "Wool socks", "22 December"),
            Triple("SKU-MUG-02", "Scout mug", "4 January"),
            Triple("SKU-SHIRT-04", "Linen shirt", "1 March"),
        )
        for ((sku, item, date) in rows) {
            val session = FakeSession()
            val pending = flight { client(FakeOpener(session)).lookup(sku) }
            assertEquals(sku, session.capturedSku)
            assertEquals(ICatalogPilot.OK, session.accept)
            session.callback(ICatalogPilot.OK, item, date)
            val result = pending.await()
            assertEquals(ICatalogPilot.OK, result.status)
            assertEquals(item, result.item)
            assertEquals(date, result.returnBy)
            assertEquals(listOf("close"), session.events)
        }
    }

    @Test
    fun noDateKeepsTheItemAndAnEmptyDate() = runBlocking {
        val session = FakeSession()
        val pending = flight { client(FakeOpener(session)).lookup("SKU-CARD-03") }
        session.callback(ICatalogPilot.NO_DATE, "Transit card", "")
        val result = pending.await()
        assertEquals(ICatalogPilot.NO_DATE, result.status)
        assertEquals("Transit card", result.item)
        assertEquals("", result.returnBy)
    }

    @Test
    fun malformedCallbackIsInvalidAndDoesNotKeepAPartialRow() = runBlocking {
        val cases = listOf(
            Triple(ICatalogPilot.OK, "Wool socks", ""),
            Triple(ICatalogPilot.OK, "", "22 December"),
            Triple(ICatalogPilot.NO_DATE, "", ""),
            Triple(ICatalogPilot.NO_DATE, "Transit card", "22 December"),
            Triple(99, "Wool socks", "22 December"),
        )
        for ((status, item, date) in cases) {
            val session = FakeSession()
            val pending = flight { client(FakeOpener(session)).lookup("SKU-SOCK-01") }
            session.callback(status, item, date)
            val result = pending.await()
            assertEquals(status.toString(), ICatalogPilot.INVALID, result.status)
            assertEquals("", result.item)
            assertEquals("", result.returnBy)
        }
    }

    @Test
    fun failureCallbackDropsAnyPayload() = runBlocking {
        for (status in listOf(
            ICatalogPilot.DENIED,
            ICatalogPilot.BUSY,
            ICatalogPilot.INVALID,
            ICatalogPilot.CANCELLED,
            ICatalogPilot.UNAVAILABLE,
            ICatalogPilot.TIMEOUT,
        )) {
            val session = FakeSession()
            val pending = flight { client(FakeOpener(session)).lookup("SKU-SOCK-01") }
            session.callback(status, "Wool socks", "22 December")
            val result = pending.await()
            assertEquals(status, result.status)
            assertEquals("", result.item)
            assertEquals("", result.returnBy)
        }
    }

    @Test
    fun immediateRefusalDoesNotWaitForACallback() = runBlocking {
        for (status in listOf(
            ICatalogPilot.DENIED,
            ICatalogPilot.BUSY,
            ICatalogPilot.INVALID,
            ICatalogPilot.CANCELLED,
            ICatalogPilot.UNAVAILABLE,
            ICatalogPilot.NO_DATE,
            ICatalogPilot.TIMEOUT,
            42,
        )) {
            val session = FakeSession().apply { accept = status }
            val result = client(FakeOpener(session)).lookup("SKU-SOCK-01")
            assertEquals(status.toString(), if (status == 42) ICatalogPilot.INVALID else status, result.status)
            assertEquals("", result.item)
            assertEquals("", result.returnBy)
            assertEquals(listOf("close"), session.events)
            session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
            assertEquals("", result.item)
        }
    }

    @Test
    fun wrongRequestIdIsIgnoredUntilTheMatchingCallback() = runBlocking {
        val session = FakeSession()
        val pending = flight { client(FakeOpener(session)).lookup("SKU-SOCK-01") }
        session.callback(ICatalogPilot.OK, "nope", "nope", id = "other-request")
        assertTrue(!pending.isCompleted)
        session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
        val result = pending.await()
        assertEquals("Wool socks", result.item)
        assertEquals("22 December", result.returnBy)
    }

    @Test
    fun duplicateCallbackKeepsTheFirstOutcome() = runBlocking {
        val session = FakeSession()
        val pending = flight { client(FakeOpener(session)).lookup("SKU-SOCK-01") }
        session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
        session.callback(ICatalogPilot.NO_DATE, "Transit card", "")
        val result = pending.await()
        assertEquals(ICatalogPilot.OK, result.status)
        assertEquals("Wool socks", result.item)
        assertEquals("22 December", result.returnBy)
    }

    @Test
    fun reentrantCallbackCompletesWithoutWaiting() = runBlocking {
        val session = FakeSession().apply { reenter = true }
        val result = client(FakeOpener(session)).lookup("SKU-SOCK-01")
        assertEquals(ICatalogPilot.OK, result.status)
        assertEquals("Wool socks", result.item)
        assertEquals("22 December", result.returnBy)
        assertTrue(session.events.contains("close"))
    }

    @Test
    fun cancellationCancelsTheSameUuidAndClosesImmediately() = runBlocking {
        val session = FakeSession()
        val pending = flight { client(FakeOpener(session), timeoutMs = 30_000).lookup("SKU-SOCK-01") }
        val id = session.capturedId!!
        val started = System.nanoTime()
        pending.cancel()
        pending.join()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 1_000)
        assertTrue(pending.isCancelled)
        assertEquals(listOf("cancel:$id", "close"), session.events)
        session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
        assertTrue(pending.isCancelled)
    }

    @Test
    fun binderDeathReturnsUnavailableAndClosesWithoutWaiting() = runBlocking {
        val session = FakeSession()
        val pending = flight { client(FakeOpener(session), timeoutMs = 30_000).lookup("SKU-SOCK-01") }
        val started = System.nanoTime()
        session.die()
        val result = withTimeout(1_000) { pending.await() }
        session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 1_000)
        assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
        assertEquals("", result.item)
        assertEquals("", result.returnBy)
        assertEquals(listOf("close"), session.events)
    }

    @Test
    fun synchronousRefusalBeatsAnInCallSuccess() = runBlocking {
        for (status in listOf(
            ICatalogPilot.DENIED,
            ICatalogPilot.BUSY,
            ICatalogPilot.INVALID,
            ICatalogPilot.CANCELLED,
            ICatalogPilot.UNAVAILABLE,
            ICatalogPilot.NO_DATE,
            ICatalogPilot.TIMEOUT,
            42,
        )) {
            val session = FakeSession().apply {
                accept = status
                reenter = true
            }
            val result = client(FakeOpener(session)).lookup("SKU-SOCK-01")
            val expected = if (status == 42) ICatalogPilot.INVALID else status
            assertEquals(status.toString(), expected, result.status)
            assertEquals(status.toString(), "", result.item)
            assertEquals(status.toString(), "", result.returnBy)
            assertEquals(status.toString(), listOf("close"), session.events)
        }
    }

    @Test
    fun timeoutCancelsAndDoesNotFallBack() = runBlocking {
        val session = FakeSession()
        val started = System.nanoTime()
        val result = client(FakeOpener(session), timeoutMs = 300).lookup("SKU-SOCK-01")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(ICatalogPilot.TIMEOUT, result.status)
        assertEquals("", result.item)
        assertEquals("", result.returnBy)
        assertTrue(elapsedMs < 3_000)
        assertEquals("cancel:${session.capturedId}", session.events[0])
        assertEquals("close", session.events[1])
        session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
        assertEquals(ICatalogPilot.TIMEOUT, result.status)
        assertEquals("", result.item)
        assertEquals("", result.returnBy)
    }

    @Test(timeout = 8_000)
    fun lookupSuspendsInsteadOfBlockingTheCallerThread() {
        val session = FakeSession()
        val worker = Executors.newSingleThreadExecutor()
        val dispatcher = worker.asCoroutineDispatcher()
        val client = client(FakeOpener(session), dispatcher = dispatcher, timeoutMs = 5_000)
        try {
            runBlocking {
                val pending = async(dispatcher) { client.lookup("SKU-SOCK-01") }
                assertTrue(session.started.get(2, TimeUnit.SECONDS) != null)
                val ping = CompletableFuture<Boolean>()
                worker.execute { ping.complete(true) }
                assertEquals(true, ping.get(1, TimeUnit.SECONDS))
                val delivered = CompletableFuture<Unit>()
                worker.execute {
                    session.callback(ICatalogPilot.OK, "Wool socks", "22 December")
                    delivered.complete(Unit)
                }
                assertTrue(delivered.get(1, TimeUnit.SECONDS) != null)
                val result = withTimeout(2_000) { pending.await() }
                assertEquals(ICatalogPilot.OK, result.status)
                assertEquals("Wool socks", result.item)
                assertEquals("22 December", result.returnBy)
            }
        } finally {
            dispatcher.close()
            worker.shutdownNow()
        }
    }

    @Test
    fun remoteFailureWhileCallingDegradesAndCloses() = runBlocking {
        val session = FakeSession().apply { lookupError = IllegalStateException("dead") }
        val result = client(FakeOpener(session)).lookup("SKU-SOCK-01")
        assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
        assertEquals("", result.item)
        assertTrue(session.events.contains("close"))
    }

    @Test
    fun unknownHostKindOrPackageDoesNotBind() {
        for (identity in listOf(
            HostIdentity(HOST_PACKAGE, "profile", SIGNER),
            HostIdentity("com.example.other", KIND_SYSTEM, SIGNER),
        )) {
            val opener = FakeOpener(FakeSession(), identity = identity)
            val result = runBlocking { client(opener).lookup("SKU-SOCK-01") }
            assertEquals(ICatalogPilot.UNAVAILABLE, result.status)
            assertEquals("", result.item)
            assertEquals(0, opener.openCalls)
        }
    }

    @Test
    fun explicitComponentIsTheCatalogPilotService() {
        assertEquals("org.morphy.host", HOST_PACKAGE)
        assertEquals("org.morphy.host.CatalogPilotService", HOST_CLASS)
        assertEquals("bhupendra.morphy.pilot.HOST_SIGNER_SHA256", HOST_SIGNER_SHA256_META)
    }
}

class CatalogPilotRulesTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(8)

    @Test
    fun userAndSystemPackagesAreEligible() {
        assertEquals(KIND_SYSTEM, userOrSystemKind(ApplicationInfo.FLAG_SYSTEM))
        assertEquals(
            KIND_SYSTEM,
            userOrSystemKind(ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP),
        )
        assertEquals(KIND_USER, userOrSystemKind(0))
        assertEquals(KIND_USER, userOrSystemKind(ApplicationInfo.FLAG_EXTERNAL_STORAGE))
        val signer = "cd".repeat(32)
        assertEquals(KIND_USER, identifyHost(facts(flags = 0, signer = signer))?.kind)
        assertEquals(KIND_SYSTEM, identifyHost(facts(flags = ApplicationInfo.FLAG_SYSTEM, signer = signer))?.kind)
    }

    @Test
    fun disabledInstantSharedOrUnsignedHostsAreRejected() {
        val signer = "cd".repeat(32)
        assertNull(identifyHost(facts(signer = signer, enabled = false)))
        assertNull(identifyHost(facts(signer = signer, instant = true)))
        assertNull(identifyHost(facts(signer = signer, sharedUserId = "android.uid.system")))
        assertNull(identifyHost(facts(signer = null)))
        assertNull(identifyHost(facts(signer = "zz")))
        assertNull(identifyHost(facts(signer = signer, servicePresent = false)))
        assertNull(identifyHost(facts(signer = signer, serviceExported = false)))
        assertNull(identifyHost(facts(signer = signer, serviceEnabled = false)))
    }

    @Test
    fun allowlistParsesHexAndDropsGarbage() {
        assertEquals(emptySet<String>(), parseSignerAllowlist(null as String?))
        assertEquals(emptySet<String>(), parseSignerAllowlist("   "))
        val hex = "ab".repeat(32)
        assertEquals(setOf(hex), parseSignerAllowlist("${hex.chunked(2).joinToString(":")}, not-a-cert"))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256Hex(byteArrayOf()),
        )
        assertNull(currentSignerSha256(null))
    }

    @Test
    fun aSealedInspectionDropsALateSuccess() {
        val gate = TerminalGate()
        assertTrue(gate.offer(ICatalogPilot.UNAVAILABLE))
        assertFalse(gate.offer(ICatalogPilot.OK))
        assertEquals(ICatalogPilot.UNAVAILABLE, gate.status())
        val late = TerminalGate()
        late.seal()
        assertFalse(late.offer(ICatalogPilot.OK))
        assertNull(late.status())
        val first = TerminalGate()
        assertTrue(first.offer(ICatalogPilot.OK))
        first.seal()
        assertFalse(first.offer(ICatalogPilot.TIMEOUT))
        assertEquals(ICatalogPilot.OK, first.status())
    }

    @Test
    fun callbackContractMatchesTheAid() {
        val ok = validateCallback(ICatalogPilot.OK, "Wool socks", "22 December")
        assertEquals(CatalogResult(ICatalogPilot.OK, "Wool socks", "22 December"), ok)
        val missing = validateCallback(ICatalogPilot.NO_DATE, "Transit card", "")
        assertEquals(CatalogResult(ICatalogPilot.NO_DATE, "Transit card", ""), missing)
        assertNull(validateCallback(ICatalogPilot.OK, "Wool socks", ""))
        assertNull(validateCallback(ICatalogPilot.NO_DATE, "Transit card", "1 March"))
        assertEquals(ICatalogPilot.BUSY, immediateStatus(ICatalogPilot.BUSY))
        assertEquals(ICatalogPilot.INVALID, immediateStatus(ICatalogPilot.OK))
        assertEquals(ICatalogPilot.INVALID, immediateStatus(99))
    }
}

private val SIGNER = "aa".repeat(32)

private fun identity(kind: String = KIND_SYSTEM, signer: String = SIGNER) =
    HostIdentity(HOST_PACKAGE, kind, signer)

private suspend fun CoroutineScope.flight(body: suspend () -> CatalogResult): Deferred<CatalogResult> {
    val pending = async { body() }
    yield()
    return pending
}

private fun client(
    opener: PilotOpener,
    signers: Set<String> = setOf(SIGNER),
    timeoutMs: Long = 30_000,
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ids: () -> String = { UUID.randomUUID().toString() },
) = CatalogClient(opener, signers, ids, timeoutMs, dispatcher)

private fun facts(
    flags: Int = 0,
    signer: String?,
    enabled: Boolean = true,
    instant: Boolean = false,
    sharedUserId: String? = null,
    servicePresent: Boolean = true,
    serviceExported: Boolean = true,
    serviceEnabled: Boolean = true,
) = HostPackageFacts(
    enabled = enabled,
    flags = flags,
    sharedUserId = sharedUserId,
    servicePresent = servicePresent,
    serviceExported = serviceExported,
    serviceEnabled = serviceEnabled,
    instant = instant,
    signerSha256 = signer,
)

private class FakeOpener(
    private val session: FakeSession,
    private val identity: HostIdentity? = identity(),
    private val openError: Exception? = null,
) : PilotOpener {
    var identityCalls: Int = 0
    var openCalls: Int = 0

    override fun identity(): HostIdentity? {
        identityCalls += 1
        return identity
    }

    override suspend fun open(): PilotSession {
        openCalls += 1
        openError?.let { throw it }
        return session
    }
}

private class FakeSession : PilotSession {
    var version: Int = ICatalogPilot.VERSION
    var accept: Int = ICatalogPilot.OK
    var lookupError: Exception? = null
    var reenter: Boolean = false
    var capturedId: String? = null
    var capturedSku: String? = null
    val started: CompletableFuture<Unit> = CompletableFuture()
    val events: MutableList<String> = mutableListOf()
    private var finished: ((String, Int, String, String) -> Unit)? = null
    private var death: (() -> Unit)? = null
    private var dead = false

    override fun version(): Int = version

    override fun lookup(
        requestId: String,
        sku: String,
        onFinished: (requestId: String, status: Int, item: String, returnBy: String) -> Unit,
    ): Int {
        capturedId = requestId
        capturedSku = sku
        finished = onFinished
        started.complete(Unit)
        lookupError?.let { throw it }
        if (reenter) onFinished(requestId, ICatalogPilot.OK, "Wool socks", "22 December")
        return accept
    }

    override fun cancel(requestId: String) {
        events += "cancel:$requestId"
    }

    override fun linkDeath(onDeath: () -> Unit) {
        death = onDeath
        if (dead) onDeath()
    }

    override fun close() {
        events += "close"
    }

    fun callback(status: Int, item: String, date: String, id: String? = null) {
        val request = id ?: capturedId ?: return
        finished?.invoke(request, status, item, date)
    }

    fun die() {
        dead = true
        death?.invoke()
    }

    fun arm() {
        capturedId = null
        capturedSku = null
        finished = null
    }
}
