package bhupendra.morphy.core

import bhupendra.morphy.core.catalog.CatalogCodes
import bhupendra.morphy.core.catalog.CatalogReading
import bhupendra.morphy.core.catalog.CONSENT_DECLINED
import bhupendra.morphy.core.catalog.DemoCatalog
import bhupendra.morphy.core.catalog.DemoDecision
import bhupendra.morphy.core.catalog.DemoRoute
import bhupendra.morphy.core.catalog.LOCAL_SOURCE
import bhupendra.morphy.core.catalog.SCREEN_LEFT_ALONE
import bhupendra.morphy.core.catalog.decideDemo
import bhupendra.morphy.core.catalog.demoAuditDetail
import bhupendra.morphy.core.catalog.demoAuditResult
import bhupendra.morphy.core.catalog.demoPhrase
import bhupendra.morphy.core.catalog.maskReference
import bhupendra.morphy.core.catalog.presentCatalog
import bhupendra.morphy.core.catalog.redactCatalogText
import bhupendra.morphy.core.catalog.routeDemoLookup
import bhupendra.morphy.core.catalog.stoppedCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoCatalogTest {

    @Test fun `the fixture is exactly four skus and routing does not carry dates or prices`() {
        assertEquals(listOf("SKU-SOCK-01", "SKU-MUG-02", "SKU-CARD-03", "SKU-SHIRT-04"), DemoCatalog.items.map { it.sku })
        assertEquals(listOf("Wool socks", "Scout mug", "Transit card", "Linen shirt"), DemoCatalog.items.map { it.name })
        assertEquals(listOf("ord-1001", "ord-1002", "ord-1003", "ord-1004"), DemoCatalog.items.map { it.orderId })
        val ready = routeDemoLookup("Check the return deadline for my demo wool socks") as DemoRoute.Ready
        assertEquals("SKU-SOCK-01", ready.item.sku)
        assertFalse(ready.item.toString().contains("December"))
        assertFalse(ready.item.toString().contains("INR"))
    }

    @Test fun `each demo item and sku resolves to one lookup`() {
        assertSku("Check the return deadline for my demo wool socks", "SKU-SOCK-01")
        assertSku("What's the return window on the demo scout mug?", "SKU-MUG-02")
        assertSku("Can I still return my demo transit card?", "SKU-CARD-03")
        assertSku("When do I have to return the demo linen shirt?", "SKU-SHIRT-04")
        assertSku("Check the return deadline for my demo SKU-SOCK-01", "SKU-SOCK-01")
        assertSku("Find the return date for demo sku-mug-02", "SKU-MUG-02")
        assertSku("Look up my demo SKU-CARD-03", "SKU-CARD-03")
        assertSku("deadline for my demo SKU-SHIRT-04", "SKU-SHIRT-04")
        assertSku("Check the return deadline for demo ord-1001", "SKU-SOCK-01")
        assertSku("Check the return deadline for demo ord-1003", "SKU-CARD-03")
        assertSku("look up my demo wool sock", "SKU-SOCK-01")
        assertSku("check my demo linen shirts", "SKU-SHIRT-04")
    }

    @Test fun `a request without the word demo is left alone`() {
        listOf(
            "Check the return deadline for my wool socks",
            "What's the weather?",
            "show me a demo of the camera",
            "look up a demo of the camera",
            "This demonstration covers the return deadline",
            "buy milk",
            "hello",
            "start the return for my wool socks",
        ).forEach { text -> assertTrue(text, routeDemoLookup(text) is DemoRoute.Pass) }
    }

    @Test fun `a demo purchase or started return is refused without a date`() {
        listOf(
            "buy the demo wool socks",
            "start the return for my demo wool socks",
            "checkout the demo scout mug",
        ).forEach { text ->
            val miss = routeDemoLookup(text) as DemoRoute.Miss
            assertTrue(miss.message.contains("only look up"))
            assertTrue(miss.message.contains(SCREEN_LEFT_ALONE))
            assertFalse(miss.message.contains("December"))
            assertFalse(miss.message.contains("INR"))
        }
    }

    @Test fun `checking out a deadline still means a lookup`() {
        assertSku("check out the return deadline for my demo wool socks", "SKU-SOCK-01")
    }

    @Test fun `no item asks once and names every demo item`() {
        val clarify = routeDemoLookup("Check the return deadline for my demo order") as DemoRoute.Clarify
        assertEquals(DemoCatalog.items, clarify.options)
        assertTrue(clarify.question.contains("Which demo item"))
        assertFalse(clarify.question.contains("December"))
    }

    @Test fun `two matches ask once and only about those items`() {
        val clarify = routeDemoLookup("Check the return deadline for the demo socks and the mug") as DemoRoute.Clarify
        assertEquals(listOf("SKU-SOCK-01", "SKU-MUG-02"), clarify.options.map { it.sku })
        assertTrue(clarify.question.contains("Wool socks"))
        assertTrue(clarify.question.contains("Scout mug"))
        assertFalse(clarify.question.contains("Linen shirt"))
    }

    @Test fun `an unknown demo item is a miss and does not invent a deadline`() {
        val miss = routeDemoLookup("Check the return deadline for my demo bluetooth speaker") as DemoRoute.Miss
        assertTrue(miss.message.contains("Nothing in the offline demo catalog"))
        assertTrue(miss.message.contains(SCREEN_LEFT_ALONE))
        assertTrue(miss.message.contains("Wool socks"))
        assertFalse(miss.message.contains("December"))
        assertFalse(miss.message.contains("ord-1001"))
        assertFalse(miss.message.contains("INR"))
    }

    @Test fun `scout alone is not the mug`() {
        assertTrue(routeDemoLookup("Check the return deadline for my demo scout") is DemoRoute.Miss)
        assertSku("Check the return deadline for my demo scout mug", "SKU-MUG-02")
    }

    @Test fun `one clarification then a name a fresh request or a stop`() {
        val first = decideDemo("Check the return deadline for my demo order", null)
        val clarify = first.decision as DemoDecision.Clarify
        assertEquals(4, clarify.options.size)
        assertEquals(clarify.options, first.pending)

        val picked = decideDemo("wool socks", first.pending)
        assertEquals("SKU-SOCK-01", (picked.decision as DemoDecision.Ready).item.sku)
        assertNull(picked.pending)

        val messy = decideDemo("the socks or the mug", first.pending)
        val giveUp = messy.decision as DemoDecision.GiveUp
        assertNull(messy.pending)
        assertFalse(giveUp.message.contains("December"))

        val yes = decideDemo("yes", first.pending)
        assertTrue(yes.decision is DemoDecision.GiveUp)
        assertNull(yes.pending)

        val weather = decideDemo("what's the weather like outside", first.pending)
        assertTrue(weather.decision is DemoDecision.Ignore)
        assertNull(weather.pending)

        val command = decideDemo("open maps", first.pending)
        assertTrue(command.decision is DemoDecision.Ignore)
        assertNull(command.pending)

        val fresh = decideDemo("Check the return deadline for my demo linen shirt", first.pending)
        assertEquals("SKU-SHIRT-04", (fresh.decision as DemoDecision.Ready).item.sku)
        assertNull(fresh.pending)
    }

    @Test fun `a chip phrase routes back to the same sku`() {
        DemoCatalog.items.forEach { item ->
            assertSku(demoPhrase(item.name), item.sku)
        }
    }

    @Test fun `a verified date is the host date and an order id is masked`() {
        val shown = presentCatalog(
            CatalogReading(CatalogCodes.OK, "Wool socks | ord-1001", "22 December"),
            "Wool socks",
            "at 11:07 PM",
        )
        assertTrue(shown.verified)
        assertFalse(shown.failed)
        assertEquals("Return by 22 December", shown.title)
        assertEquals("Wool socks | ord-\u2022\u202201", shown.item)
        assertTrue(shown.note.contains(LOCAL_SOURCE))
        assertEquals("at 11:07 PM", shown.retrieved)
        assertNull(shown.retryPhrase)
        assertEquals("verified", shown.audit)
        assertFalse(shown.item.contains("ord-1001"))
        assertFalse(allText(shown).contains("INR"))
        assertFalse(allText(shown).contains("4 January"))
    }

    @Test fun `a prefixed host date is not doubled`() {
        val shown = presentCatalog(CatalogReading(CatalogCodes.OK, "Scout mug", "return by 4 January"), "Scout mug", "at 11:07 PM")
        assertEquals("Return by 4 January", shown.title)
        assertTrue(shown.verified)
    }

    @Test fun `ok without a date and no_date never show a supplied date`() {
        val blank = presentCatalog(CatalogReading(CatalogCodes.OK, "Transit card", "  "), "Transit card", "at 11:07 PM")
        val missing = presentCatalog(CatalogReading(CatalogCodes.NO_DATE, "Transit card", "22 December"), "Transit card", "at 11:07 PM")
        listOf(blank, missing).forEach { shown ->
            assertFalse(shown.verified)
            assertEquals("I couldn't verify the deadline", shown.title)
            assertEquals("no-date", shown.audit)
            assertTrue(shown.note.contains(LOCAL_SOURCE))
            assertTrue(shown.note.contains(SCREEN_LEFT_ALONE))
            assertFalse(allText(shown).contains("22"))
            assertFalse(allText(shown).contains("December"))
            assertNull(shown.retryPhrase)
        }
    }

    @Test fun `host failures stay on this phone and do not claim a deadline`() {
        val denied = presentCatalog(CatalogReading(CatalogCodes.DENIED, "", ""), "Wool socks", "at 11:07 PM")
        assertTrue(denied.failed)
        assertTrue(denied.title.contains("refused"))
        assertTrue(denied.note.contains(SCREEN_LEFT_ALONE))
        assertFalse(denied.title.startsWith("Return by"))
        assertNull(denied.retryPhrase)

        val busy = presentCatalog(CatalogReading(CatalogCodes.BUSY, "", ""), "Wool socks", "at 11:07 PM")
        assertTrue(busy.note.contains("didn't start a second"))
        assertEquals(demoPhrase("Wool socks"), busy.retryPhrase)
        assertEquals("busy", busy.audit)

        val unavailable = presentCatalog(CatalogReading(CatalogCodes.UNAVAILABLE, "", ""), "Linen shirt", "at 11:07 PM")
        assertTrue(unavailable.note.contains("didn't guess"))
        assertTrue(unavailable.note.contains(SCREEN_LEFT_ALONE))
        assertEquals("unavailable", unavailable.audit)

        val timeout = presentCatalog(CatalogReading(CatalogCodes.TIMEOUT, "", ""), "Scout mug", "at 11:07 PM")
        assertTrue(timeout.title.contains("timed out"))
        assertFalse(timeout.title.startsWith("Return by"))
        assertEquals(demoPhrase("Scout mug"), timeout.retryPhrase)

        val invalid = presentCatalog(CatalogReading(CatalogCodes.INVALID, "", ""), "Wool socks", "at 11:07 PM")
        assertEquals("invalid", invalid.audit)
        assertNull(invalid.retryPhrase)

        val cancelled = presentCatalog(CatalogReading(CatalogCodes.CANCELLED, "", ""), "Wool socks", "at 11:07 PM")
        assertFalse(cancelled.verified)
        assertEquals("cancelled", cancelled.audit)
        assertTrue(cancelled.note.contains(SCREEN_LEFT_ALONE))

        val unknown = presentCatalog(CatalogReading(99, "Wool socks", "22 December"), "Wool socks", "at 11:07 PM")
        assertFalse(unknown.verified)
        assertEquals("unknown", unknown.audit)
        assertFalse(allText(unknown).contains("22"))
        assertFalse(allText(unknown).contains("December"))
    }

    @Test fun `stop and decline copy does not invent a result`() {
        val stopped = stoppedCatalog("Wool socks")
        assertFalse(stopped.verified)
        assertEquals("stopped", stopped.audit)
        assertTrue(stopped.note.contains("don't have a deadline"))
        assertTrue(stopped.note.contains(SCREEN_LEFT_ALONE))
        assertEquals(demoPhrase("Wool socks"), stopped.retryPhrase)
        assertFalse(CONSENT_DECLINED.contains("Return by"))
        assertTrue(CONSENT_DECLINED.contains(SCREEN_LEFT_ALONE))
    }

    @Test fun `order ids mask every digit but the last two`() {
        assertEquals("ord-\u2022\u202201", maskReference("ord-1001"))
        assertEquals("ord-\u2022\u202202", maskReference("ord-1002"))
        assertEquals("", maskReference(""))
        assertEquals("Wool socks", redactCatalogText("Wool socks"))
        assertEquals("Wool socks", maskReference("Wool socks"))
    }

    @Test fun `the audit line records the route and consent and not a date`() {
        val detail = demoAuditDetail("SKU-SOCK-01", "allow")
        assertEquals(
            "app=Morphy display fixture; purpose=return deadline; route=SKU-SOCK-01; consent=allow; changes=none",
            detail,
        )
        assertFalse(detail.contains("December"))
        assertFalse(detail.contains("ord-1001"))
        assertEquals("verified; 40ms", demoAuditResult("verified", 40))
    }

    @Test fun `pilot status codes stay aligned with the aidl`() {
        assertEquals(0, CatalogCodes.OK)
        assertEquals(1, CatalogCodes.DENIED)
        assertEquals(2, CatalogCodes.BUSY)
        assertEquals(3, CatalogCodes.INVALID)
        assertEquals(4, CatalogCodes.CANCELLED)
        assertEquals(5, CatalogCodes.UNAVAILABLE)
        assertEquals(6, CatalogCodes.NO_DATE)
        assertEquals(7, CatalogCodes.TIMEOUT)
    }

    private fun assertSku(text: String, sku: String) {
        val ready = routeDemoLookup(text) as? DemoRoute.Ready
            ?: error("expected $sku for [$text] but got ${routeDemoLookup(text)}")
        assertEquals(text, sku, ready.item.sku)
    }

    private fun allText(shown: bhupendra.morphy.core.catalog.CatalogPresentation) =
        listOfNotNull(shown.title, shown.item, shown.retrieved, shown.note, shown.retryPhrase, shown.audit).joinToString("\n")
}
