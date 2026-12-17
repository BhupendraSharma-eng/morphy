package bhupendra.morphy.core.workspace

import bhupendra.morphy.core.catalog.CatalogCodes
import bhupendra.morphy.core.catalog.CatalogReading
import bhupendra.morphy.core.catalog.CONSENT_DECLINED
import bhupendra.morphy.core.catalog.STOPPED_BEFORE_READ
import bhupendra.morphy.core.catalog.presentCatalog
import bhupendra.morphy.core.catalog.stoppedCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class WorkspaceTest {

    private fun workspace(clock: AtomicLong = AtomicLong(1_000L)): Workspace {
        val n = AtomicInteger()
        return Workspace(clock = { clock.get() }, ids = { "task-${n.incrementAndGet()}" })
    }

    @Test fun `a new workspace is idle and carries no clock`() {
        val state = workspace().state.value
        assertEquals("", state.id)
        assertEquals(WorkspacePhase.IDLE, state.phase)
        assertEquals("", state.title)
        assertEquals("", state.detail)
        assertEquals(0L, state.startedAtMs)
        assertNull(workspaceNotice(WorkspacePhase.IDLE))
    }

    @Test fun `approval stamps elapsedRealtime and a second open is refused`() {
        val clock = AtomicLong(4_200L)
        val ws = workspace(clock)
        val id = ws.beginApproval("Allow this lookup?", "Wool socks")
        assertEquals("task-1", id)
        val opened = ws.state.value
        assertEquals(WorkspacePhase.APPROVAL, opened.phase)
        assertEquals("Allow this lookup?", opened.title)
        assertEquals("Wool socks", opened.detail)
        assertEquals(4_200L, opened.startedAtMs)

        clock.set(9_000L)
        assertNull(ws.beginApproval("Allow this lookup?", "Scout mug"))
        assertEquals(id, ws.state.value.id)
        assertEquals(WorkspacePhase.APPROVAL, ws.state.value.phase)
        assertEquals(4_200L, ws.state.value.startedAtMs)
        assertEquals("Wool socks", ws.state.value.detail)
    }

    @Test fun `running keeps the start clock and cannot be skipped from idle`() {
        val ws = workspace()
        assertFalse(ws.markRunning("missing", "Looking up your return window", "Wool socks"))
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(ws.markRunning(id, "Looking up your return window", "Wool socks"))
        val running = ws.state.value
        assertEquals(WorkspacePhase.RUNNING, running.phase)
        assertEquals(1_000L, running.startedAtMs)
        assertNull(ws.beginApproval("Allow this lookup?", "Linen shirt"))
        assertFalse(ws.markRunning(id, "again", "again"))
    }

    @Test fun `consent is not success and a declined task cannot later succeed`() {
        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        val verified = presentCatalog(
            CatalogReading(CatalogCodes.OK, "Wool socks", "2 January"),
            "Wool socks",
            "17 Dec, 6:00 am",
        )
        assertTrue(verified.verified)
        assertFalse(ws.finishCatalog(id, verified))
        assertEquals(WorkspacePhase.APPROVAL, ws.state.value.phase)
        assertFalse(ws.state.value.title.contains("January"))

        assertTrue(ws.declineConsent(id))
        val declined = ws.state.value
        assertEquals(WorkspacePhase.CANCELLED, declined.phase)
        assertEquals("Cancelled", declined.title)
        assertEquals(CONSENT_DECLINED, declined.detail)
        assertEquals(1_000L, declined.startedAtMs)
        assertFalse(ws.finishCatalog(id, verified))
        assertEquals(WorkspacePhase.CANCELLED, ws.state.value.phase)
        assertFalse(ws.succeed(id, verified.title, verified.note))
    }

    @Test fun `a stop before the read is cancelled and does not invent a deadline`() {
        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Transit card"))
        assertTrue(ws.stopBeforeRead(id))
        assertEquals(WorkspacePhase.CANCELLED, ws.state.value.phase)
        assertEquals(STOPPED_BEFORE_READ, ws.state.value.detail)
        assertFalse(ws.state.value.detail.contains("Return by"))
        assertFalse(ws.stopBeforeRead(id))
        assertFalse(ws.cancel("other", "Stopped", "nope"))
        assertEquals(id, ws.state.value.id)
    }

    @Test fun `only a verified running read succeeds`() {
        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(ws.markRunning(id, "Looking up your return window", "Wool socks"))
        val verified = presentCatalog(
            CatalogReading(CatalogCodes.OK, "Wool socks", "2 January"),
            "Wool socks",
            "17 Dec, 6:00 am",
        )
        assertEquals(WorkspacePhase.SUCCEEDED, catalogTerminal(verified))
        assertTrue(ws.finishCatalog(id, verified))
        assertEquals(WorkspacePhase.SUCCEEDED, ws.state.value.phase)
        assertEquals(verified.title, ws.state.value.title)
        assertTrue(ws.state.value.title.contains("2 January"))
        assertEquals(1_000L, ws.state.value.startedAtMs)
        assertFalse(ws.cancel(id, "Stopped", "too late"))
        assertEquals(WorkspacePhase.SUCCEEDED, ws.state.value.phase)
        assertEquals(verified.title, ws.state.value.title)
    }

    @Test fun `a missing deadline and a host failure are not success`() {
        val cases = listOf(
            CatalogCodes.OK to "",
            CatalogCodes.NO_DATE to "",
            CatalogCodes.DENIED to "",
            CatalogCodes.BUSY to "",
            CatalogCodes.INVALID to "",
            CatalogCodes.UNAVAILABLE to "",
            CatalogCodes.TIMEOUT to "",
            99 to "2 January",
        )
        cases.forEach { (status, date) ->
            val ws = workspace()
            val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
            assertTrue(ws.markRunning(id, "Looking up your return window", "Wool socks"))
            val shown = presentCatalog(CatalogReading(status, "Wool socks", date), "Wool socks", "now")
            assertFalse(shown.verified)
            assertEquals(WorkspacePhase.FAILED, catalogTerminal(shown))
            assertTrue("$status", ws.finishCatalog(id, shown))
            assertEquals("$status", WorkspacePhase.FAILED, ws.state.value.phase)
            assertFalse("$status ${ws.state.value.title}", ws.state.value.title.startsWith("Return by"))
            assertFalse("$status ${ws.state.value.detail}", ws.state.value.detail.contains("January"))
            val late = presentCatalog(
                CatalogReading(CatalogCodes.OK, "Wool socks", "2 January"),
                "Wool socks",
                "now",
            )
            assertFalse("$status", ws.finishCatalog(id, late))
            assertFalse("$status", ws.succeed(id, "Return by 2 January", "no"))
            assertEquals("$status", WorkspacePhase.FAILED, ws.state.value.phase)
            assertFalse("$status", ws.state.value.title.contains("January"))
        }
    }

    @Test fun `a host cancel and a stop during the read are cancelled not failed`() {
        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Scout mug"))
        assertTrue(ws.markRunning(id, "Looking up your return window", "Scout mug"))
        val host = presentCatalog(CatalogReading(CatalogCodes.CANCELLED, "Scout mug", "2 January"), "Scout mug", "now")
        assertEquals(WorkspacePhase.CANCELLED, catalogTerminal(host))
        assertTrue(ws.finishCatalog(id, host))
        assertEquals(WorkspacePhase.CANCELLED, ws.state.value.phase)
        assertFalse(ws.state.value.title.contains("January"))

        val other = workspace()
        val running = checkNotNull(other.beginApproval("Allow this lookup?", "Linen shirt"))
        assertTrue(other.markRunning(running, "Looking up your return window", "Linen shirt"))
        val shown = stoppedCatalog("Linen shirt")
        assertEquals(WorkspacePhase.CANCELLED, catalogTerminal(shown))
        assertTrue(other.stopWhileReading(running, "Linen shirt"))
        assertEquals("Stopped", other.state.value.title)
        assertEquals(shown.note, other.state.value.detail)
        assertFalse(other.state.value.detail.contains("Return by"))
    }

    @Test fun `a stale id cannot cancel or finish the task that replaced it`() {
        val ws = workspace()
        val first = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(ws.stopBeforeRead(first))
        val second = checkNotNull(ws.beginApproval("Allow this lookup?", "Scout mug"))
        assertTrue(ws.markRunning(second, "Looking up your return window", "Scout mug"))
        val verified = presentCatalog(CatalogReading(CatalogCodes.OK, "Wool socks", "9 May"), "Wool socks", "now")
        assertFalse(ws.finishCatalog(first, verified))
        assertFalse(ws.cancel(first, "Stopped", "stale"))
        assertFalse(ws.succeed(first, verified.title, verified.note))
        assertEquals(second, ws.state.value.id)
        assertEquals(WorkspacePhase.RUNNING, ws.state.value.phase)
        assertEquals("Scout mug", ws.state.value.detail)
        assertFalse(ws.state.value.title.contains("May"))
    }

    @Test fun `process loss is not a deadline and a late result cannot replace it`() {
        val open = workspace()
        val consent = checkNotNull(open.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(open.loseProcess(consent))
        assertEquals(WorkspacePhase.CANCELLED, open.state.value.phase)
        assertEquals(STOPPED_BEFORE_READ, open.state.value.detail)
        assertFalse(open.state.value.detail.contains("Return by"))
        val verified = presentCatalog(
            CatalogReading(CatalogCodes.OK, "Wool socks", "2 January"),
            "Wool socks",
            "now",
        )
        assertFalse(open.finishCatalog(consent, verified))
        assertFalse(open.loseProcess(consent))
        assertEquals(WorkspacePhase.CANCELLED, open.state.value.phase)

        val running = workspace()
        val id = checkNotNull(running.beginApproval("Allow this lookup?", "Scout mug"))
        assertTrue(running.markRunning(id, "Looking up your return window", "Scout mug"))
        assertTrue(running.loseProcess(id))
        assertEquals(WorkspacePhase.FAILED, running.state.value.phase)
        assertEquals("The lookup didn't finish", running.state.value.title)
        assertFalse(running.state.value.title.contains("January"))
        assertFalse(running.state.value.detail.contains("January"))
        assertFalse(running.finishCatalog(id, verified))
        assertFalse(running.succeed(id, verified.title, verified.note))
        assertEquals(WorkspacePhase.FAILED, running.state.value.phase)

        val done = workspace()
        val finished = checkNotNull(done.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(done.markRunning(finished, "Looking up your return window", "Wool socks"))
        assertTrue(done.finishCatalog(finished, verified))
        assertFalse(done.loseProcess(finished))
        assertEquals(WorkspacePhase.SUCCEEDED, done.state.value.phase)
        assertEquals(verified.title, done.state.value.title)
        assertFalse(done.loseProcess("other"))
    }

    @Test fun `process loss and a verified result cannot both commit`() {
        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(ws.markRunning(id, "Looking up your return window", "Wool socks"))
        val verified = presentCatalog(
            CatalogReading(CatalogCodes.OK, "Wool socks", "2 January"),
            "Wool socks",
            "now",
        )
        val ready = CountDownLatch(1)
        val done = CountDownLatch(2)
        val commits = AtomicInteger()
        Thread {
            ready.await()
            if (ws.finishCatalog(id, verified)) commits.incrementAndGet()
            done.countDown()
        }.start()
        Thread {
            ready.await()
            if (ws.loseProcess(id)) commits.incrementAndGet()
            done.countDown()
        }.start()
        ready.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, commits.get())
        assertTrue(ws.state.value.phase == WorkspacePhase.SUCCEEDED || ws.state.value.phase == WorkspacePhase.FAILED)
        if (ws.state.value.phase == WorkspacePhase.FAILED) {
            assertFalse(ws.state.value.title.contains("January"))
            assertFalse(ws.state.value.detail.contains("January"))
        }
    }

    @Test fun `idle clears only a finished task`() {
        val open = workspace()
        val running = checkNotNull(open.beginApproval("Allow this lookup?", "Wool socks"))
        assertFalse(open.idle(running))
        assertEquals(WorkspacePhase.APPROVAL, open.state.value.phase)
        assertTrue(open.markRunning(running, "Looking up your return window", "Wool socks"))
        assertFalse(open.idle(running))
        assertEquals(WorkspacePhase.RUNNING, open.state.value.phase)
        assertEquals(running, open.state.value.id)

        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(ws.declineConsent(id))
        assertTrue(ws.idle(id))
        assertEquals(WorkspacePhase.IDLE, ws.state.value.phase)
        assertEquals("", ws.state.value.id)
        val next = checkNotNull(ws.beginApproval("Allow this lookup?", "Transit card"))
        assertFalse(ws.idle(id))
        assertEquals(next, ws.state.value.id)
        assertEquals(WorkspacePhase.APPROVAL, ws.state.value.phase)
    }

    @Test fun `concurrent opens leave a single approval`() {
        val ws = workspace()
        val ready = CountDownLatch(1)
        val done = CountDownLatch(8)
        val wins = java.util.concurrent.ConcurrentLinkedQueue<String>()
        repeat(8) {
            Thread {
                ready.await()
                ws.beginApproval("Allow this lookup?", "Wool socks")?.let(wins::add)
                done.countDown()
            }.start()
        }
        ready.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, wins.size)
        assertEquals(wins.single(), ws.state.value.id)
        assertEquals(WorkspacePhase.APPROVAL, ws.state.value.phase)
    }

    @Test fun `success and cancel cannot both commit`() {
        val ws = workspace()
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        assertTrue(ws.markRunning(id, "Looking up your return window", "Wool socks"))
        val verified = presentCatalog(CatalogReading(CatalogCodes.OK, "Wool socks", "2 January"), "Wool socks", "now")
        val ready = CountDownLatch(1)
        val done = CountDownLatch(2)
        val commits = AtomicInteger()
        Thread {
            ready.await()
            if (ws.finishCatalog(id, verified)) commits.incrementAndGet()
            done.countDown()
        }.start()
        Thread {
            ready.await()
            if (ws.stopWhileReading(id, "Wool socks")) commits.incrementAndGet()
            done.countDown()
        }.start()
        ready.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, commits.get())
        assertTrue(ws.state.value.phase == WorkspacePhase.SUCCEEDED || ws.state.value.phase == WorkspacePhase.CANCELLED)
        if (ws.state.value.phase == WorkspacePhase.CANCELLED) assertFalse(ws.state.value.title.contains("January"))
    }

    @Test fun `notification copy has no deadline order or catalog id and stop leaves with the task`() {
        val leaked = listOf("Return by", "January", "December", "ord-", "SKU-", "INR", "1001")
        WorkspacePhase.entries.forEach { phase ->
            val notice = workspaceNotice(phase) ?: return@forEach
            val text = "${notice.title}\n${notice.text}"
            leaked.forEach { bit -> assertFalse("$phase $text", text.contains(bit)) }
            val open = phase == WorkspacePhase.APPROVAL || phase == WorkspacePhase.RUNNING
            assertEquals(phase.name, open, notice.ongoing)
            assertEquals(phase.name, open, notice.stoppable)
        }
        assertEquals("Looking up your return window", workspaceNotice(WorkspacePhase.RUNNING)!!.title)
    }

    @Test fun `elapsed start converts to the notification wall clock without moving the state clock`() {
        assertEquals(4_500L, wallClockAtElapsed(startedAtElapsed = 1_000L, nowElapsed = 1_500L, nowWall = 5_000L))
        val clock = AtomicLong(1_000L)
        val ws = workspace(clock)
        val id = checkNotNull(ws.beginApproval("Allow this lookup?", "Wool socks"))
        clock.set(1_800L)
        assertTrue(ws.markRunning(id, "Looking up your return window", "Wool socks"))
        assertEquals(1_000L, ws.state.value.startedAtMs)
        assertEquals(8_200L, wallClockAtElapsed(ws.state.value.startedAtMs, nowElapsed = 1_800L, nowWall = 9_000L))
    }
}
