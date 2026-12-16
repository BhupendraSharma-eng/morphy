package bhupendra.morphy.core.scoutdrop

import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.surface.Action
import bhupendra.morphy.core.surface.Block
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoutDropShareTest {

    @Test fun `the tool is a handoff and its schema has no location or peer`() = runTest {
        val props = SCOUT_DROP_SPEC.parameters["properties"] as JsonObject
        assertEquals(setOf("multiple"), props.keys)
        assertEquals(SCOUT_DROP_TOOL, SCOUT_DROP_SPEC.name)
        assertEquals(Risk.Handoff, SCOUT_DROP_SPEC.risk)
        assertTrue(SCOUT_DROP_SPEC.description.contains("AirDrop"))
        assertTrue(SCOUT_DROP_SPEC.description.contains("share via AirDrop"))
        assertTrue(SCOUT_DROP_SPEC.description.contains("delivered"))
        val forbidden = listOf("uri", "url", "path", "file", "files", "peer", "device", "target", "text", "link", "stream")
        assertTrue(forbidden.none { it in props.keys })
        var ran = false
        val tool = scoutDropTool {
            ran = true
            bhupendra.morphy.core.agent.ToolOutcome("ok")
        }
        assertEquals("ok", tool.run(buildJsonObject { }).result)
        assertTrue(ran)
    }

    @Test fun `only a bare AirDrop phrase skips the model`() {
        assertTrue(isDirectAirDropRequest("share via AirDrop"))
        assertTrue(isDirectAirDropRequest("  Share via airdrop! "))
        assertTrue(isDirectAirDropRequest("airdrop"))
        assertTrue(isDirectAirDropRequest("Air Drop this"))
        assertTrue(isDirectAirDropRequest("share this with Scout Drop"))
        assertFalse(isDirectAirDropRequest("share via AirDrop to Sam"))
        assertFalse(isDirectAirDropRequest("share /sdcard/a.jpg via airdrop"))
        assertFalse(isDirectAirDropRequest("share via airdrop content://secret/photo"))
        assertFalse(isDirectAirDropRequest("airdrop the photo"))
        assertFalse(isDirectAirDropRequest("open airdrop"))
        assertFalse(isDirectAirDropRequest("share via bluetooth"))
        assertFalse(isDirectAirDropRequest(""))
    }

    @Test fun `a path, link, peer, or nested value shares nothing and is not echoed`() {
        val uri = "content://secret/passport"
        val peer = "Living Room Speaker"
        val path = "/sdcard/DCIM/IMG.jpg"
        val cases = listOf(
            buildJsonObject { put("uri", uri); put("device", peer) },
            buildJsonObject { put("path", path) },
            buildJsonObject { put("url", "https://example.test/secret") },
            buildJsonObject { put("peer", "aa:bb:cc:dd:ee:ff") },
            buildJsonObject { put("multiple", JsonNull) },
            buildJsonObject { put("multiple", 2) },
            buildJsonObject { put("multiple", uri) },
            buildJsonObject { put("note", path) },
            buildJsonObject { put("files", buildJsonObject { put("uri", uri) }) },
        )
        cases.forEach { args ->
            val result = (session().start(args, env()) as ShareSession.Step.Stop).result
            assertEquals(ShareFailure.RejectedInput, result.failure)
            assertFalse(result.opened)
            assertFalse(result.delivered)
            assertFalse(result.claimsTransfer())
            assertFalse(result.message.contains(uri))
            assertFalse(result.message.contains(peer))
            assertFalse(result.message.contains("IMG.jpg"))
            assertFalse(result.message.contains("example.test"))
            assertTrue(surfaceFor(result).blocks.none { it is Block.Buttons })
        }
    }

    @Test fun `a missing or unusable Scout Drop target is unavailable even in the background`() {
        val missing = session().start(buildJsonObject { }, env(foreground = false, probe = TargetProbe(null, 0)))
            as ShareSession.Step.Stop
        assertEquals(ShareFailure.Unavailable, missing.result.failure)
        val foreign = readyProbe().copy(explicit = readyProbe().explicit!!.copy(packageName = "com.other.share"))
        val wrong = session().start(buildJsonObject { }, env(probe = TargetProbe(foreign.explicit, 1))) as ShareSession.Step.Stop
        assertEquals(ShareFailure.Unavailable, wrong.result.failure)
        val hidden = readyProbe().explicit!!.copy(exported = false)
        val unexported = session().start(buildJsonObject { }, env(probe = TargetProbe(hidden, 1))) as ShareSession.Step.Stop
        assertEquals(ShareFailure.Unavailable, unexported.result.failure)
        val mute = readyProbe().explicit!!.copy(send = false)
        val noSend = session().start(buildJsonObject { }, env(probe = TargetProbe(mute, 1))) as ShareSession.Step.Stop
        assertEquals(ShareFailure.Unavailable, noSend.result.failure)
        listOf(missing, wrong, unexported, noSend).forEach {
            assertFalse(it.result.opened)
            assertEquals(0, session().grantCount())
        }
    }

    @Test fun `two share handlers in the package are ambiguous and nothing opens`() {
        val step = session().start(buildJsonObject { }, env(probe = readyProbe().copy(packageSendHandlers = 2)))
            as ShareSession.Step.Stop
        assertEquals(ShareFailure.Ambiguous, step.result.failure)
        assertEquals(ShareMessages.AMBIGUOUS_TARGET, step.result.message)
        assertFalse(step.result.opened)
        assertTrue(step.result.message.contains("Nothing was shared"))
    }

    @Test fun `an explicit share activity is enough when the package query is empty`() {
        val relative = readyProbe().explicit!!.copy(className = ".ShareActivity")
        val probe = TargetProbe(relative, packageSendHandlers = 0)
        val pick = session().start(buildJsonObject { }, env(probe = probe))
        assertTrue(pick is ShareSession.Step.Pick)
    }

    @Test fun `background and a missing picker do not open a share`() {
        val background = session().start(buildJsonObject { put("multiple", true) }, env(foreground = false))
            as ShareSession.Step.Stop
        assertEquals(ShareFailure.BackgroundRestricted, background.result.failure)
        assertTrue(background.result.retryMultiple)
        val surface = surfaceFor(background.result)
        val button = (surface.blocks.filterIsInstance<Block.Buttons>().single().buttons.single().action) as Action.RunTool
        assertEquals(SCOUT_DROP_TOOL, button.name)
        assertEquals("""{"multiple":true}""", button.argsJson)
        assertFalse(button.argsJson.contains("uri"))
        assertFalse(button.argsJson.contains("file"))
        assertFalse(button.argsJson.contains("content"))
        val idle = session().start(buildJsonObject { }, env(pickerReady = false)) as ShareSession.Step.Stop
        assertEquals(ShareFailure.NotReady, idle.result.failure)
        assertTrue(surfaceFor(idle.result).blocks.none { it is Block.Buttons })
    }

    @Test fun `a second request does not replace the file choice in progress`() {
        val session = session()
        val first = session.start(buildJsonObject { }, env()) as ShareSession.Step.Pick
        val busy = session.start(buildJsonObject { }, env()) as ShareSession.Step.Stop
        assertEquals(ShareFailure.Busy, busy.result.failure)
        val sneaky = session.start(buildJsonObject { put("uri", "content://secret/a") }, env()) as ShareSession.Step.Stop
        assertEquals(ShareFailure.RejectedInput, sneaky.result.failure)
        val open = session.picked(first.id, Selection.Files(listOf(file())), env()) as ShareSession.Step.Open
        assertEquals(first.id, open.prepared.requestId)
    }

    @Test fun `cancelling or a late choice shares nothing`() {
        val session = session()
        val pick = session.start(buildJsonObject { }, env()) as ShareSession.Step.Pick
        val cancelled = session.picked(pick.id, Selection.Cancelled, env()) as ShareSession.Step.Stop
        assertEquals(ShareFailure.Cancelled, cancelled.result.failure)
        assertEquals(0, session.grantCount())
        val again = session.start(buildJsonObject { }, env()) as ShareSession.Step.Pick
        assertEquals(ShareMessages.CANCELLED, session.abandon(again.id).message)
        val late = session.picked(again.id, Selection.Files(listOf(file())), env()) as ShareSession.Step.Stop
        assertEquals(ShareMessages.STALE, late.result.message)
        assertFalse(late.result.opened)
        assertEquals(0, session.grantCount())
    }

    @Test fun `a file uri, a link, too many files, or a duplicate token is not opened`() {
        assertEquals(ShareFailure.RejectedInput, picked(Selection.Files(listOf(file(scheme = "other")))).failure)
        assertEquals(ShareFailure.RejectedInput, picked(Selection.Files(listOf(file(authority = false)))).failure)
        assertEquals(ShareFailure.RejectedInput, picked(Selection.Files(listOf(file(token = "../etc/passwd-aaaa")))).failure)
        val token = "0123456789abcdef"
        assertEquals(
            ShareFailure.RejectedInput,
            picked(Selection.Files(listOf(file(token), file(token = token)))).failure,
        )
        val many = Selection.Files(List(MAX_SHARED_FILES + 1) { file(token = "f%016d".format(it)) })
        assertEquals(ShareFailure.Ambiguous, picked(many, multiple = true).failure)
        assertEquals(ShareMessages.TOO_MANY, picked(Selection.Files(emptyList(), reportedCount = MAX_SHARED_FILES + 1)).message)
        assertEquals(ShareFailure.Ambiguous, picked(Selection.Files(listOf(file(), file("fedcba9876543210")))).failure)
    }

    @Test fun `one picked file prepares an explicit read-only send and does not claim delivery`() {
        val session = ShareSession(now = { 10_000L }, grantTtlMs = 5_000L, newId = { "request-identifier-1" })
        val pick = session.start(buildJsonObject { put("multiple", true) }, env()) as ShareSession.Step.Pick
        val open = session.picked(pick.id, Selection.Files(listOf(file(token = "photo-of-passport1"))), env())
            as ShareSession.Step.Open
        val prepared = open.prepared
        assertEquals(ACTION_SEND, prepared.action)
        assertEquals(SCOUT_DROP_PACKAGE, prepared.packageName)
        assertEquals(SCOUT_DROP_SHARE_CLASS, prepared.className)
        assertTrue(prepared.grantRead)
        assertEquals(0, session.grantCount())
        val plan = intentPlan(prepared)
        assertTrue(plan.isReviewed())
        assertFalse(plan.newTask)
        assertFalse(plan.grantWrite)
        assertFalse(plan.persistable)
        assertTrue(plan.grantRead)
        assertTrue(plan.includeClip)
        assertEquals("*/*", plan.mimeType)
        assertFalse(plan.copy(newTask = true).isReviewed())
        assertFalse(plan.copy(grantWrite = true).isReviewed())
        assertFalse(plan.copy(persistable = true).isReviewed())
        assertFalse(plan.copy(grantRead = false).isReviewed())
        assertFalse(plan.copy(includeClip = false).isReviewed())
        assertFalse(plan.copy(packageName = "com.other").isReviewed())
        assertFalse(plan.copy(className = "local.scout.drop.DropService").isReviewed())
        assertFalse(plan.copy(className = "local.scout.drop.MainActivity").isReviewed())
        assertFalse(plan.copy(className = ".ShareActivity").isReviewed())
        assertFalse(plan.copy(mimeType = "text/plain").isReviewed())
        assertFalse(plan.copy(action = ACTION_SEND, streamCount = 2).isReviewed())
        assertFalse(plan.copy(action = ACTION_SEND_MULTIPLE, streamCount = 1).isReviewed())
        assertFalse(plan.copy(streamCount = 0).isReviewed())
        assertFalse(plan.copy(action = "android.intent.action.VIEW").isReviewed())
        val result = session.launched(prepared)
        assertTrue(result.opened)
        assertFalse(result.delivered)
        assertNull(result.failure)
        assertTrue(result.message.startsWith("Share opened"))
        assertTrue(result.message.contains("Nothing has been delivered"))
        assertFalse(result.message.contains("passport"))
        assertFalse(result.message.contains("request-identifier"))
        assertFalse(result.claimsTransfer())
        assertEquals(result.message, (surfaceFor(result).blocks.single() as Block.Text).text)
        assertTrue(surfaceFor(result).blocks.none { it is Block.Buttons })
        assertEquals(15_000L, result.expiresAtMs)
        assertTrue(session.expire(14_999L).isEmpty())
        assertEquals(prepared.tokens, session.expire(15_000L))
        assertTrue(session.expire(15_000L).isEmpty())
        assertEquals(0, session.grantCount())
        assertFalse(session.launched(prepared).opened)
    }

    @Test fun `several files use send-multiple and one file does not`() {
        val session = session()
        val multiPick = session.start(buildJsonObject { put("multiple", true) }, env()) as ShareSession.Step.Pick
        val files = listOf(file(), file("fedcba9876543210"))
        val multi = session.picked(multiPick.id, Selection.Files(files), env()) as ShareSession.Step.Open
        assertEquals(ACTION_SEND_MULTIPLE, multi.prepared.action)
        assertEquals(2, intentPlan(multi.prepared).streamCount)
        assertTrue(intentPlan(multi.prepared).isReviewed())
        val singleSession = session()
        val singlePick = singleSession.start(buildJsonObject { put("multiple", false) }, env()) as ShareSession.Step.Pick
        val single = singleSession.picked(singlePick.id, Selection.Files(listOf(file())), env()) as ShareSession.Step.Open
        assertEquals(ACTION_SEND, single.prepared.action)
    }

    @Test fun `several files are refused when the activity cannot take them`() {
        val explicit = readyProbe().explicit!!.copy(sendMultiple = false)
        val session = session()
        val pick = session.start(
            buildJsonObject { put("multiple", true) },
            env(probe = TargetProbe(explicit, 1)),
        ) as ShareSession.Step.Pick
        val stopped = session.picked(
            pick.id,
            Selection.Files(listOf(file(), file("fedcba9876543210"))),
            env(probe = TargetProbe(explicit, 1)),
        ) as ShareSession.Step.Stop
        assertEquals(ShareMessages.NO_MULTI, stopped.result.message)
        assertEquals(0, session.grantCount())
        val one = session.start(buildJsonObject { }, env(probe = TargetProbe(explicit, 1))) as ShareSession.Step.Pick
        val open = session.picked(one.id, Selection.Files(listOf(file())), env(probe = TargetProbe(explicit, 1)))
        assertTrue(open is ShareSession.Step.Open)
    }

    @Test fun `leaving the foreground or a failed launch does not record a grant`() {
        val session = session()
        val pick = session.start(buildJsonObject { }, env()) as ShareSession.Step.Pick
        val background = session.picked(pick.id, Selection.Files(listOf(file())), env(foreground = false))
            as ShareSession.Step.Stop
        assertEquals(ShareFailure.BackgroundRestricted, background.result.failure)
        assertEquals(0, session.grantCount())
        val open = openSingle(session())
        val failed = session().let { fresh ->
            val prepared = openSingle(fresh)
            val result = fresh.fail(prepared.requestId, LaunchFailure.NotFound)
            assertEquals(ShareFailure.Unavailable, result.failure)
            assertFalse(result.opened)
            assertFalse(fresh.launched(prepared).opened)
            assertEquals(0, fresh.grantCount())
            result
        }
        assertFalse(failed.delivered)
        val armed = openSingle(session())
        val holder = session()
        val prepared = openSingle(holder)
        assertEquals(ShareMessages.CANCELLED, holder.cancelPrepared(prepared.requestId).message)
        assertFalse(holder.launched(prepared).opened)
        assertEquals(0, holder.grantCount())
        assertFalse(armed.grantRead.not())
    }

    @Test fun `a launch failure after the choice does not report the share opened`() {
        val session = session()
        val prepared = openSingle(session)
        assertEquals(ShareMessages.BACKGROUND_LAUNCH, session.fail(prepared.requestId, LaunchFailure.Background).message)
        assertEquals(0, session.grantCount())
        val rejected = session()
        val second = openSingle(rejected)
        assertEquals(ShareFailure.RejectedInput, rejected.fail(second.requestId, LaunchFailure.Rejected).failure)
        assertFalse(rejected.launched(second).opened)
    }

    @Test fun `the integration is not a quiet route and does not claim delivery`() {
        assertEquals(SCOUT_DROP_PACKAGE, SCOUT_DROP_INTEGRATION.packageName)
        assertEquals("share", SCOUT_DROP_INTEGRATION.operation)
        assertFalse(SCOUT_DROP_INTEGRATION.quietEligible)
        assertFalse(SCOUT_DROP_INTEGRATION.usesNetwork)
        assertTrue(SCOUT_DROP_INTEGRATION.verification.contains("Share opened"))
        assertTrue(SCOUT_DROP_INTEGRATION.verification.contains("not"))
        assertTrue(SCOUT_DROP_INTEGRATION.confirmation.contains("user picks"))
    }

    private fun session() = ShareSession(now = { 10_000L }, grantTtlMs = 5_000L)

    private fun readyProbe() = TargetProbe(
        explicit = ComponentMatch(
            packageName = SCOUT_DROP_PACKAGE,
            className = SCOUT_DROP_SHARE_CLASS,
            exported = true,
            send = true,
            sendMultiple = true,
        ),
        packageSendHandlers = 1,
    )

    private fun env(
        foreground: Boolean = true,
        pickerReady: Boolean = true,
        probe: TargetProbe = readyProbe(),
    ) = ShareEnvironment(foreground, pickerReady, probe)

    private fun file(
        token: String = "0123456789abcdef",
        scheme: String = "content",
        authority: Boolean = true,
    ) = PickedFile(token, scheme, authority)

    private fun picked(selection: Selection, multiple: Boolean = false): ShareResult {
        val session = session()
        val args = buildJsonObject { if (multiple) put("multiple", true) }
        val pick = session.start(args, env()) as ShareSession.Step.Pick
        return (session.picked(pick.id, selection, env()) as ShareSession.Step.Stop).result
    }

    private fun openSingle(session: ShareSession): PreparedShare {
        val pick = session.start(buildJsonObject { }, env()) as ShareSession.Step.Pick
        return (session.picked(pick.id, Selection.Files(listOf(file())), env()) as ShareSession.Step.Open).prepared
    }

    private fun ShareResult.claimsTransfer(): Boolean {
        val lower = message.lowercase()
        if (lower.contains("content:") || lower.contains("file:") || lower.contains("://")) return true
        if (opened && !lower.contains("nothing has been delivered")) return true
        if (lower.contains("delivered") && !lower.contains("nothing has been delivered")) return true
        return Regex("\\b(sent|transferred|completed)\\b").containsMatchIn(lower)
    }
}
