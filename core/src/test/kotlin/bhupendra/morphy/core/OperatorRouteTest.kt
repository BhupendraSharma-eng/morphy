package bhupendra.morphy.core

import bhupendra.morphy.core.operator.Attention
import bhupendra.morphy.core.operator.BeginRequest
import bhupendra.morphy.core.operator.CapabilityEntry
import bhupendra.morphy.core.operator.CapabilityRegistry
import bhupendra.morphy.core.operator.ChangeKind
import bhupendra.morphy.core.operator.ContractResult
import bhupendra.morphy.core.operator.DeathWatch
import bhupendra.morphy.core.operator.FakeExecutionHost
import bhupendra.morphy.core.operator.NodeAction
import bhupendra.morphy.core.operator.PROTOCOL
import bhupendra.morphy.core.operator.PerformCall
import bhupendra.morphy.core.operator.ReasonCode
import bhupendra.morphy.core.operator.RouteDecision
import bhupendra.morphy.core.operator.RouteInput
import bhupendra.morphy.core.operator.SCREEN_LEFT_ALONE
import bhupendra.morphy.core.operator.ScreenBackendNeed
import bhupendra.morphy.core.operator.StructuredCandidate
import bhupendra.morphy.core.operator.UnavailableQuietHost
import bhupendra.morphy.core.operator.afterQuietFailure
import bhupendra.morphy.core.operator.backendNeed
import bhupendra.morphy.core.operator.parseAttention
import bhupendra.morphy.core.operator.parseModelPerform
import bhupendra.morphy.core.operator.selectRoute
import bhupendra.morphy.core.operator.shortcutDestinationVerified
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorRouteTest {

    private fun api(id: String = "lookup-api", breadth: Int = 0) = StructuredCandidate(
        id = id, label = "Order API", ownerPackage = "com.example.shop",
        opensVisibleActivity = false, destinationVerified = true, grantBreadth = breadth,
    )

    private fun shortcut(id: String = "chat", verified: Boolean = true) = StructuredCandidate(
        id = id, label = "Open chat", ownerPackage = "com.example.shop",
        opensVisibleActivity = true, destinationVerified = verified,
    )

    private fun quietReady() = RouteInput(
        quietSupported = true, quietConsent = true, hostAvailable = true, hostCompatible = true,
    )

    private fun rejected(input: RouteInput) = selectRoute(input) as RouteDecision.Rejected

    @Test fun `narrowest checked structured route wins and an unchecked shortcut is not launched`() {
        val decision = selectRoute(RouteInput(structured = listOf(shortcut("wide"), api(), shortcut("bad", verified = false))))
        val chosen = decision as RouteDecision.Structured
        assertEquals("lookup-api", chosen.chosen.id)
        assertTrue(chosen.alternatives.none { it.id == "bad" })
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `an unchecked shortcut alone is ambiguous and does not become visible help`() {
        val decision = rejected(RouteInput(structured = listOf(shortcut(verified = false))))
        assertEquals(ReasonCode.AMBIGUOUS_DESTINATION, decision.code)
        assertTrue(decision.explanation.contains(SCREEN_LEFT_ALONE))
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `quiet runs only when the flow is tested, consented, and the host is compatible`() {
        assertEquals(RouteDecision.Quiet, selectRoute(quietReady()))
        assertEquals(ScreenBackendNeed.QuietHost, selectRoute(quietReady()).backendNeed())
    }

    @Test fun `a second quiet session is busy and holds no screen`() {
        val decision = rejected(quietReady().copy(sessionBusy = true))
        assertEquals(ReasonCode.BUSY, decision.code)
        assertTrue(decision.nextAction.contains("wait"))
        assertTrue(decision.explanation.contains(SCREEN_LEFT_ALONE))
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `a missing host is reported and is not turned into visible help`() {
        val decision = rejected(quietReady().copy(hostAvailable = false, hostCompatible = false))
        assertEquals(ReasonCode.HOST_UNAVAILABLE, decision.code)
        assertTrue(decision.explanation.contains("MorphyHost is not available"))
        assertTrue(decision.explanation.contains(SCREEN_LEFT_ALONE))
        assertFalse(decision.nextAction.contains("accessibility"))
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `an incompatible host stays quiet-side`() {
        val decision = rejected(quietReady().copy(hostCompatible = false))
        assertEquals(ReasonCode.HOST_INCOMPATIBLE, decision.code)
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `quiet without consent asks instead of starting`() {
        assertEquals(ReasonCode.CONSENT_REQUIRED, rejected(quietReady().copy(quietConsent = false)).code)
    }

    @Test fun `an ordinary request with no quiet flow is unsupported and names the missing host`() {
        val decision = rejected(RouteInput())
        assertEquals(ReasonCode.UNSUPPORTED, decision.code)
        assertTrue(decision.explanation.contains("MorphyHost is not available"))
        assertTrue(decision.explanation.contains(SCREEN_LEFT_ALONE))
        assertTrue(decision.nextAction.contains("Open with me"))
    }

    @Test fun `visible assistance requires an explicit choice and does not need the host`() {
        val decision = selectRoute(quietReady().copy(explicitAttention = Attention.Visible, hostAvailable = false))
        assertEquals(RouteDecision.Visible, decision)
        assertEquals(ScreenBackendNeed.VisibleAccessibility, decision.backendNeed())
        assertEquals(Attention.Visible, parseAttention(" Visible "))
        assertNull(parseAttention(null))
        assertNull(parseAttention("auto"))
    }

    @Test fun `asking for quiet does not open a visible shortcut or the physical screen when the host is missing`() {
        val decision = rejected(RouteInput(
            explicitAttention = Attention.Quiet,
            structured = listOf(shortcut()),
            hostAvailable = false,
        ))
        assertEquals(ReasonCode.HOST_UNAVAILABLE, decision.code)
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `a direct api still wins when quiet was requested`() {
        val decision = selectRoute(quietReady().copy(explicitAttention = Attention.Quiet, structured = listOf(api(), shortcut())))
        assertEquals("lookup-api", (decision as RouteDecision.Structured).chosen.id)
    }

    @Test fun `a failed quiet session cannot be recovered as visible assistance`() {
        val decision = afterQuietFailure(ReasonCode.STALE_OBSERVATION, "The tree changed.")
        assertEquals(ReasonCode.STALE_OBSERVATION, decision.code)
        assertTrue(decision.explanation.contains(SCREEN_LEFT_ALONE))
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
        ReasonCode.entries.forEach { code ->
            assertEquals(ScreenBackendNeed.None, afterQuietFailure(code, "stopped").backendNeed())
        }
    }

    @Test fun `declining structured routes does not fall through to the physical screen`() {
        val decision = rejected(RouteInput(structured = listOf(api()), structuredDeclined = true))
        assertEquals(ReasonCode.UNSUPPORTED, decision.code)
        assertEquals(ScreenBackendNeed.None, decision.backendNeed())
    }

    @Test fun `destination check rejects only a declared foreign package`() {
        assertTrue(shortcutDestinationVerified("com.example.shop", null))
        assertTrue(shortcutDestinationVerified("com.example.shop", "com.example.shop"))
        assertFalse(shortcutDestinationVerified("com.example.shop", "com.other"))
    }

    @Test fun `the m0 host client and capability registry admit no quiet flow`() {
        val host = UnavailableQuietHost.view()
        assertFalse(host.available)
        assertFalse(host.compatible)
        assertEquals(listOf(ReasonCode.HOST_UNAVAILABLE), host.report.reasonCodes)
        val registry = CapabilityRegistry(listOf(
            CapabilityEntry("com.example.shop", "lookup", tested = true, access = "orders", sideEffects = "none",
                usesNetwork = false, confirmation = "allow lookup", verification = "fixture"),
            CapabilityEntry("com.example.shop", "lookup", version = "9", tested = false, access = "orders",
                sideEffects = "none", usesNetwork = false, confirmation = "allow lookup", verification = "untested"),
        ))
        assertEquals("com.example.shop", registry.quietLookup("com.example.shop")?.packageName)
        // A tested entry with no version pin covers later versions. An untested pin does not.
        assertEquals("com.example.shop", registry.quietLookup("com.example.shop", "9")?.packageName)
        assertNull(CapabilityRegistry(listOf(
            CapabilityEntry("com.example.shop", "lookup", version = "9", tested = false, access = "orders",
                sideEffects = "none", usesNetwork = false, confirmation = "allow lookup", verification = "untested"),
        )).quietLookup("com.example.shop", "9"))
        assertNull(CapabilityRegistry().quietLookup("com.example.shop"))
    }
}

class ExecutionContractTest {

    private fun hostSession(death: DeathWatch = DeathWatch()): Pair<FakeExecutionHost, bhupendra.morphy.core.operator.ExecutionSession> {
        val host = FakeExecutionHost()
        val begun = host.begin(lookupRequest(host), death)
        check(begun is ContractResult.Ok) { (begun as ContractResult.Failed).explanation }
        return host to begun.value
    }

    private fun lookupRequest(host: FakeExecutionHost, deadlineMs: Long = host.nowMs + 5_000) = BeginRequest(
        callerUid = 7, androidUser = 0, targetPackage = "com.example.shop", targetVersion = "3",
        operation = "lookup", deadlineMs = deadlineMs,
    )

    private fun read(host: FakeExecutionHost, sessionId: String, generation: Long, handle: String, requestId: String, displayId: Int? = null) =
        host.perform(PerformCall(
            sessionId = sessionId, generation = generation, handle = handle, action = NodeAction.Read,
            requestId = requestId, callerUid = 7, androidUser = 0, packageName = "com.example.shop", displayId = displayId,
        ))

    @Test fun `begin binds the caller and capabilities describe protocol 1`() {
        val (host, session) = hostSession()
        val report = host.capabilities()
        assertEquals(PROTOCOL, report.protocolMin)
        assertEquals(PROTOCOL, report.protocolMax)
        assertTrue(report.buildSupported)
        assertTrue(report.operations.contains("lookup"))
        assertEquals(7, session.callerUid)
        assertEquals(0, session.androidUser)
        assertEquals("com.example.shop", session.targetPackage)
        assertEquals("3", session.targetVersion)
        assertEquals("lookup", session.operation)
        assertEquals(42, session.displayId)
        val seen = host.observe(session.id) as ContractResult.Ok
        assertEquals(1L, seen.value.generation)
        assertEquals(720, seen.value.geometry.widthPx)
        assertEquals(1280, seen.value.geometry.heightPx)
        assertEquals(240, seen.value.geometry.dpi)
        assertEquals(1L, seen.value.geometry.revision)
        assertFalse(seen.value.pixelOnly)
        assertTrue(seen.value.nodes.any { it.text == "Order ••••78" })
        assertTrue(seen.value.nodes.any { it.password && it.text == "••••" && !it.text.contains("1234") })
        assertTrue(seen.value.nodes.all { it.handle != it.text && !it.handle.contains("Order") })
    }

    @Test fun `a second begin is busy until the first session is released`() {
        val (host, first) = hostSession()
        val busy = host.begin(lookupRequest(host), DeathWatch())
        assertEquals(ReasonCode.BUSY, (busy as ContractResult.Failed).code)
        assertEquals(0, host.appliedCount(first.id))
        host.cancel(first.id)
        val next = host.begin(lookupRequest(host), DeathWatch())
        assertTrue(next is ContractResult.Ok)
    }

    @Test fun `perform rechecks the grant and replays a request id`() {
        val (host, session) = hostSession()
        val seen = (host.observe(session.id) as ContractResult.Ok).value
        val button = seen.nodes.first { it.role == "Button" }
        val first = read(host, session.id, seen.generation, button.handle, "req-1")
        assertFalse((first as ContractResult.Ok).value.replayed)
        val again = read(host, session.id, seen.generation, button.handle, "req-1")
        assertTrue((again as ContractResult.Ok).value.replayed)
        assertEquals(1, host.appliedCount(session.id))
        val activate = host.perform(PerformCall(
            session.id, seen.generation, button.handle, NodeAction.Activate, "req-2",
            7, 0, "com.example.shop",
        ))
        assertEquals(ReasonCode.DENIED, (activate as ContractResult.Failed).code)
        val password = seen.nodes.first { it.password }
        val typed = read(host, session.id, seen.generation, password.handle, "req-3")
        assertEquals(ReasonCode.DENIED, (typed as ContractResult.Failed).code)
        assertEquals(1, host.appliedCount(session.id))
    }

    @Test fun `stale handles and foreign displays cannot authorize an action`() {
        val (host, session) = hostSession()
        val seen = (host.observe(session.id) as ContractResult.Ok).value
        val handle = seen.nodes.first().handle
        host.change(session.id, ChangeKind.Content)
        val stale = read(host, session.id, seen.generation, handle, "stale")
        assertEquals(ReasonCode.STALE_OBSERVATION, (stale as ContractResult.Failed).code)
        val refreshed = (host.observe(session.id) as ContractResult.Ok).value
        val oldHandle = read(host, session.id, refreshed.generation, handle, "old-handle")
        assertEquals(ReasonCode.STALE_OBSERVATION, (oldHandle as ContractResult.Failed).code)
        host.change(session.id, ChangeKind.Geometry)
        val geometry = (host.observe(session.id) as ContractResult.Ok).value
        assertEquals(2L, geometry.geometry.revision)
        val wrongDisplay = read(host, session.id, geometry.generation, geometry.nodes.first().handle, "display", displayId = 0)
        assertEquals(ReasonCode.DENIED, (wrongDisplay as ContractResult.Failed).code)
        val wrongUid = host.perform(PerformCall(
            session.id, geometry.generation, geometry.nodes.first().handle, NodeAction.Read, "uid",
            callerUid = 99, androidUser = 0, packageName = "com.example.shop",
        ))
        assertEquals(ReasonCode.DENIED, (wrongUid as ContractResult.Failed).code)
        assertEquals(0, host.appliedCount(session.id))
    }

    @Test fun `a pixel frame cannot authorize an action`() {
        val (host, session) = hostSession()
        host.setPixelOnly(session.id, true)
        val frame = (host.observe(session.id) as ContractResult.Ok).value
        assertTrue(frame.pixelOnly)
        assertTrue(frame.nodes.isEmpty())
        val refused = read(host, session.id, frame.generation, "guessed", "pixel")
        assertEquals(ReasonCode.PIXEL_ONLY, (refused as ContractResult.Failed).code)
        assertEquals(0, host.appliedCount(session.id))
    }

    @Test fun `model actions cannot carry coordinates intents or commands`() {
        listOf("x", "y", "intent", "command", "displayId").forEach { key ->
            val refused = parseModelPerform(mapOf(key to "1", "action" to "read", "handle" to "h", "requestId" to "r", "generation" to "1"))
            assertEquals(ReasonCode.DENIED, (refused as ContractResult.Failed).code)
        }
        val parsed = parseModelPerform(mapOf("action" to "read", "handle" to "h", "requestId" to "r", "generation" to "4"))
        assertEquals(NodeAction.Read, (parsed as ContractResult.Ok).value.action)
    }

    @Test fun `cancel close expiry death and restart revoke the grant without a second action`() {
        val death = DeathWatch()
        val (host, session) = hostSession(death)
        val seen = (host.observe(session.id) as ContractResult.Ok).value
        val handle = seen.nodes.first { it.role == "Button" }.handle
        assertTrue(read(host, session.id, seen.generation, handle, "once") is ContractResult.Ok)
        val ack = host.cancel(session.id)
        assertTrue(ack.acknowledged && ack.fenced && !ack.already)
        assertEquals(listOf("fence:${session.id}", "ack:${session.id}"), host.events())
        assertTrue(host.cancel(session.id).already)
        val replay = read(host, session.id, seen.generation, handle, "once")
        assertTrue((replay as ContractResult.Ok).value.replayed)
        val fresh = read(host, session.id, seen.generation, handle, "new")
        assertEquals(ReasonCode.CANCELLED, (fresh as ContractResult.Failed).code)
        assertEquals(1, host.appliedCount(session.id))

        val (openHost, openSession) = hostSession()
        val firstClose = openHost.close(openSession.id)
        assertTrue(firstClose.fenced && !firstClose.already)
        assertTrue(openHost.close(openSession.id).already)
        val closed = openHost.observe(openSession.id)
        assertEquals(ReasonCode.REVOKED, (closed as ContractResult.Failed).code)

        val (expiring, expiringSession) = hostSession()
        expiring.nowMs = expiringSession.deadlineMs + 1
        val expired = expiring.observe(expiringSession.id)
        assertEquals(ReasonCode.EXPIRED, (expired as ContractResult.Failed).code)

        val watch = DeathWatch()
        val (dying, dyingSession) = hostSession(watch)
        watch.die()
        val revoked = dying.observe(dyingSession.id)
        assertEquals(ReasonCode.REVOKED, (revoked as ContractResult.Failed).code)

        val (restarted, restartedSession) = hostSession()
        restarted.restart()
        val gone = restarted.observe(restartedSession.id)
        assertEquals(ReasonCode.REVOKED, (gone as ContractResult.Failed).code)
    }

    @Test fun `a redirect of the top window is refused after a fresh observation`() {
        val (host, session) = hostSession()
        host.setTopPackage(session.id, "com.other.app")
        val seen = (host.observe(session.id) as ContractResult.Ok).value
        val refused = read(host, session.id, seen.generation, seen.nodes.first().handle, "redirect")
        val failure = refused as ContractResult.Failed
        assertEquals(ReasonCode.DENIED, failure.code)
        assertTrue(failure.explanation.contains("com.other.app"))
        assertEquals(0, host.appliedCount(session.id))
    }
}

class VisibleChoiceTest {
    @Test fun `only the latest original button authorizes one visible invocation`() {
        data class Button(val task: String)
        val choices = bhupendra.morphy.core.operator.OneShotChoice<Button>()
        val old = choices.issue(Button("lookup"))
        val live = choices.issue(old.copy())
        assertFalse(choices.consume(old))
        assertFalse(choices.consume(live.copy()))
        assertTrue(choices.consume(live))
        assertFalse(choices.consume(live))
    }
}
