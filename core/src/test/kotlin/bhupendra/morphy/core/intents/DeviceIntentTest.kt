package bhupendra.morphy.core.intents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class DeviceIntentTest {
    private val seven = LocalDateTime.of(2026, 12, 18, 7, 0, 30)
    private val six = LocalDateTime.of(2026, 12, 18, 6, 15)

    @Test fun `an unread phone stays unknown instead of zero off or online`() {
        assertNull(readableBattery(Integer.MIN_VALUE))
        assertNull(readableBattery(-1))
        assertNull(readableBattery(101))
        assertEquals(0, readableBattery(0))
        assertEquals(100, readableBattery(100))
        assertNull(storageBytes(-1, 10))
        assertNull(storageBytes(11, 10))
        assertNull(storageBytes(0, 0))
        assertEquals(3L to 10L, storageBytes(3, 10))
        assertEquals("unknown", formatByteSize(-1))

        val blank = answerPhone(PhoneQuestion.Overview, PhoneSnapshot())
        assertTrue(blank.contains("unknown"))
        assertFalse(blank.contains("0%"))
        assertFalse(blank.contains("off"))
        assertFalse(blank.contains("online"))
        assertFalse(blank.contains("not charging"))
        assertEquals("I can't read the battery.", answerPhone(PhoneQuestion.Battery, PhoneSnapshot()))
        assertEquals(
            "Battery is 40%. I can't tell whether it's charging.",
            answerPhone(PhoneQuestion.Battery, PhoneSnapshot(batteryPercent = 40)),
        )
        assertEquals("I haven't heard the flashlight state yet.", answerPhone(PhoneQuestion.Flashlight, PhoneSnapshot()))
        assertEquals("This phone has no flashlight.", answerPhone(PhoneQuestion.Flashlight, PhoneSnapshot(flashlight = FlashlightReading.Absent)))
        assertEquals("Flashlight is off.", answerPhone(PhoneQuestion.Flashlight, PhoneSnapshot(flashlight = FlashlightReading.On(false))))
        assertEquals("I can't tell the network.", answerPhone(PhoneQuestion.Network, PhoneSnapshot()))
        assertEquals("The phone is offline.", answerPhone(PhoneQuestion.Network, PhoneSnapshot(networkKnown = true, network = "")))
        assertNull(phoneQuestionFor("kitchen"))
        assertEquals(PhoneQuestion.Overview, phoneQuestionFor(null))
        assertNull(parsePhoneQuestion("battery settings"))
        assertNull(parsePhoneQuestion("volume 40"))
        assertNull(parsePhoneQuestion("flashlight"))
        assertEquals(PhoneQuestion.Flashlight, parsePhoneQuestion("is the flashlight on"))
    }

    @Test fun `an unknown settings page is refused and a toggle is only a handoff`() {
        val unknown = resolveSettingsPanel("kitchen")
        assertTrue(unknown is SettingsRequest.Rejected)
        assertFalse((unknown as SettingsRequest.Rejected).message.contains("Apps"))
        val apps = resolveSettingsPanel("apps") as SettingsRequest.Open
        assertEquals("android.settings.APPLICATION_SETTINGS", apps.page.action)
        val wifi = parseSettingsUtterance("turn on wifi") as SettingsRequest.Open
        assertEquals("wifi", wifi.page.id)
        assertEquals("on", wifi.page.change)
        assertEquals("android.settings.panel.action.WIFI", wifi.page.action)
        val told = settingsResult(wifi.page.label, wifi.page.change, launched = true)
        assertTrue(told.contains("I didn't turn Wi-Fi on."))
        assertTrue(told.contains("Opened Wi-Fi"))
        assertFalse(told.contains("Wi-Fi is on"))
        assertTrue(parseSettingsUtterance("turn on wifi and bluetooth") is SettingsRequest.Rejected)
        assertTrue(parseSettingsUtterance("wifi and bluetooth settings") is SettingsRequest.Rejected)
        assertTrue(parseSettingsUtterance("wifi") is SettingsRequest.None)
        assertEquals("wifi", (parseSettingsUtterance("wifi", allowBareAlias = true) as SettingsRequest.Open).page.id)
        assertTrue(parseSettingsUtterance("volume", allowBareAlias = true) is SettingsRequest.None)
        assertTrue(parseSettingsUtterance("battery", allowBareAlias = true) is SettingsRequest.None)
        assertTrue(parseSettingsUtterance("turn on the kitchen light") is SettingsRequest.None)
        assertEquals("battery", (parseSettingsUtterance("battery settings") as SettingsRequest.Open).page.id)
        assertEquals("Couldn't open Wi-Fi. Nothing else was opened.", settingsResult("Wi-Fi", null, launched = false))
        assertTrue(knownSettingsIds().containsAll(listOf("airplane", "hotspot", "battery_saver", "data_usage", "settings")))
    }

    @Test fun `only one exact contact number can be called`() {
        val mom = ContactRow("Mom", "5550100", ContactMatch.Exact)
        assertTrue(chooseCall("Mom", listOf(mom)) is CallChoice.Place)
        val two = chooseCall("Mom", listOf(mom, ContactRow("Mom", "5550199", ContactMatch.Exact)))
        assertTrue(two is CallChoice.Ask)
        assertTrue((two as CallChoice.Ask).message.contains("didn't call"))
        val sound = chooseCall("Mom", listOf(ContactRow("Maum", "5550100", ContactMatch.Partial)))
        assertTrue(sound is CallChoice.Ask)
        assertFalse(sound is CallChoice.Place)
        assertEquals(ContactMatch.Partial, contactMatch("Mom", "Mom", fromPhoneticPass = true))
        assertEquals("100\\%", escapeLike("100%"))
        assertEquals("a\\_b", escapeLike("a_b"))
        assertEquals("a\\\\b", escapeLike("a\\b"))
        assertEquals("%100\\%%", contactLikeNeedle("100%"))

        assertTrue(chooseCall("Mom", listOf(mom, mom.copy(number = "+5550100"))) is CallChoice.Ask)
        assertTrue(chooseCall("Mom", listOf(mom, mom.copy(number = "555-0100"))) is CallChoice.Place)
        for (raw in listOf("*123#", "5550100,42", "5550100;2", "123/456")) {
            assertTrue(parseDialNumber(raw) is DialRequest.Rejected)
            assertTrue(smsAddress(raw) is DialRequest.Rejected)
        }
        assertTrue(parseDialNumber("12") is DialRequest.Rejected)
        assertTrue(parseDialNumber("mom") is DialRequest.Rejected)
        assertTrue(parseDialNumber(null) is DialRequest.Rejected)
        assertEquals("5550100", (parseDialNumber("555-0100") as DialRequest.Number).shown)
        val dialer = dialResult("5550100", DialRoute.Dialer, launched = true)
        assertTrue(dialer.contains("not placed"))
        assertFalse(dialer.contains("Calling"))
        val failed = dialResult("5550100", DialRoute.Call, launched = false)
        assertTrue(failed.contains("didn't open the dialer"))
        val text = smsResult("5550100", accepted = true)
        assertTrue(text.contains("isn't confirmed"))
        assertFalse(text.contains("Sent"))
    }

    @Test fun `navigation does not pretend a pin is a route and a search does not invent a page`() {
        val missed = placeResult("home", PlaceKind.Navigate, PlaceLaunch.None)
        assertTrue(missed.contains("didn't open a pin"))
        assertFalse(missed.contains("Navigation started"))
        val pin = placeResult("cafe", PlaceKind.Show, PlaceLaunch.Pin)
        assertTrue(pin.contains("Navigation was not started"))
        assertTrue(parsePlaceUtterance("navigate to") is PlaceRequest.Rejected)
        assertEquals(PlaceRequest.Go("home"), parsePlaceUtterance("navigate to home"))
        assertEquals(PlaceRequest.Show("cafe"), parsePlaceUtterance("show cafe on the map"))
        assertTrue(parsePlaceUtterance("navigate to the") is PlaceRequest.Rejected)

        assertTrue(classifyLink("javascript:alert(1)") is LinkRequest.Rejected)
        assertTrue(classifyLink("intent://scan/#Intent;end") is LinkRequest.Rejected)
        assertTrue(classifyLink("file:///etc/passwd") is LinkRequest.Rejected)
        assertTrue(classifyLink("http://") is LinkRequest.Rejected)
        assertTrue(classifyLink("https://user:pass@example.com") is LinkRequest.Rejected)
        assertTrue(classifyLink("mailto:not-an-email") is LinkRequest.Rejected)
        assertTrue(classifyLink("tel:12") is LinkRequest.Rejected)
        assertTrue(classifyLink("geo:0,0?q=") is LinkRequest.Rejected)
        assertTrue(classifyLink("not a link") is LinkRequest.None)
        assertTrue(classifyLink("", required = true) is LinkRequest.Rejected)
        assertTrue(classifyLink("https://example.com/a") is LinkRequest.Handoff)
        assertTrue(classifyLink("mailto:a@b.com") is LinkRequest.Handoff)
        val search = browserSearchQuery("  ")
        assertTrue(search is SearchText.Rejected)
        assertTrue((search as SearchText.Rejected).message.contains("didn't open a browser"))
        val missedSearch = browserSearchResult("cats", launched = false)
        assertTrue(missedSearch.contains("didn't open a browser"))
        assertFalse(missedSearch.contains("google.com"))
    }

    @Test fun `volume and ringer and flashlight report only what was read back`() {
        assertTrue(volumeRequest(150.0, null) is VolumeRequest.Rejected)
        assertTrue(volumeRequest(10.5, "media") is VolumeRequest.Rejected)
        assertTrue(volumeRequest(null, "media") is VolumeRequest.Rejected)
        assertTrue(volumeRequest(40.0, "kitchen") is VolumeRequest.Rejected)
        val set = volumeRequest(40.0, null) as VolumeRequest.Set
        assertEquals(VolumeStream.Media, set.stream)
        assertEquals(40, set.percent)
        assertNull(parseVolumeUtterance("volume"))
        assertEquals(2, volumeStep(10, 15))
        assertEquals(13, volumePercent(2, 15))
        val nearest = volumeResult(VolumeStream.Media, 10, 15, applied = true, readBackStep = 2)
        assertTrue(nearest.contains("nearest step"))
        assertFalse(nearest.contains("is 10%"))
        val missed = volumeResult(VolumeStream.Media, 10, 15, applied = true, readBackStep = 0)
        assertTrue(missed.contains("didn't count that as set"))

        assertNull(parseRingerUtterance("silent"))
        assertNull(parseRingerUtterance("mute"))
        assertEquals(Ringer.Silent, (parseRingerUtterance("ringer silent") as RingerRequest.Set).mode)
        assertEquals(Ringer.Silent, (parseRingerUtterance("silent mode") as RingerRequest.Set).mode)
        assertEquals("Ringer is already silent.", ringerResult(Ringer.Silent, Ringer.Silent, accepted = true, after = Ringer.Silent))
        assertFalse(ringerShouldApply(Ringer.Silent, Ringer.Silent))
        val stuck = ringerResult(Ringer.Vibrate, Ringer.Normal, accepted = false, after = Ringer.Normal)
        assertTrue(stuck.contains("didn't open settings"))
        assertFalse(stuck.contains("Ringer is vibrate."))

        val before = TorchView(known = true, on = false)
        assertTrue(torchResult(absent = true, requestedOn = true, before = before, accepted = false, after = before).contains("no flashlight"))
        val pending = torchResult(absent = false, requestedOn = true, before = before, accepted = true, after = TorchView(known = false, on = false))
        assertTrue(pending.contains("hasn't confirmed"))
        assertFalse(pending.contains("Flashlight is on."))
        assertTrue(torchResult(absent = false, requestedOn = true, before = TorchView(true, true), accepted = true, after = TorchView(true, true)).contains("already on"))
    }

    @Test fun `an alarm is set only when the next alarm moves and a timer is never marked running`() {
        val moved = reportAlarm(seven, launched = true, before = six, after = seven)
        assertTrue(moved is ClockReport.Verified)
        assertTrue((moved as ClockReport.Verified).message.contains("Alarm set"))
        val already = reportAlarm(seven, launched = true, before = seven.plusSeconds(20), after = seven)
        assertTrue(already is ClockReport.Unconfirmed)
        assertFalse((already as ClockReport.Unconfirmed).message.contains("Alarm set"))
        val absent = reportAlarm(seven, launched = true, before = null, after = null)
        assertTrue(absent is ClockReport.Unconfirmed)
        val other = reportAlarm(seven, launched = true, before = null, after = six)
        assertTrue(other is ClockReport.Unconfirmed)
        assertTrue((other as ClockReport.Unconfirmed).message.contains(formatWhen(six.truncatedTo(java.time.temporal.ChronoUnit.MINUTES))))
        assertTrue(reportAlarm(seven, launched = false, before = null, after = seven) is ClockReport.Failed)

        val timer = reportTimer("10 min", launched = true)
        assertTrue(timer is ClockReport.Unconfirmed)
        assertTrue((timer as ClockReport.Unconfirmed).message.contains("didn't mark it running"))
        assertFalse(timer.message.contains("Timer set"))
        assertEquals("alarms", parseClockPage("open alarms"))
        assertEquals("timers", parseClockPage("show my timers"))
        assertNull(parseClockPage("alarm"))
        assertNull(parseClockPage("start timer"))
        assertTrue(clockPageResult("clock", launched = true).contains("didn't open the clock"))

        val assumed = draftEvent("Lunch", 1_000L, null) as EventDraft.Ready
        assertTrue(assumed.assumedEnd)
        assertEquals(3_601_000L, assumed.endMillis)
        assertTrue(draftEvent("Lunch", 5_000L, 5_000L) is EventDraft.Rejected)
        assertTrue(draftEvent("Lunch", 5_000L, 4_000L) is EventDraft.Rejected)
        val saved = eventResult(launched = true, assumedEnd = true)
        assertTrue(saved.contains("one-hour"))
        assertTrue(saved.contains("still have to save"))
        assertTrue(eventResult(launched = false, assumedEnd = false).contains("not saved"))
    }

    @Test fun `a shortcut opens only when one enabled verified label covers the goal`() {
        val camera = action("cam", "Scan QR", "Camera")
        assertTrue(selectAction("scan qr", listOf(camera)) is ActionSelection.Open)
        val tie = selectAction("scan qr", listOf(camera, action("scan", "Scan QR", "Scanner")))
        assertTrue(tie is ActionSelection.Ask)
        assertFalse((tie as ActionSelection.Ask).namedAppOnly)
        assertFalse(tie.partial)
        val foreign = selectAction("scan qr", listOf(camera.copy(destinationVerified = false)))
        assertTrue(foreign is ActionSelection.Refuse)
        assertTrue((foreign as ActionSelection.Refuse).message.contains("another app"))
        val off = selectAction("scan qr", listOf(camera.copy(enabled = false)))
        assertTrue(off is ActionSelection.Refuse)
        assertTrue((off as ActionSelection.Refuse).message.contains("turned off"))

        val chats = listOf(
            action("new", "New chat", "WhatsApp"),
            action("status", "Status", "WhatsApp"),
        )
        val named = selectAction("whatsapp", chats)
        assertTrue(named is ActionSelection.Ask)
        assertTrue((named as ActionSelection.Ask).namedAppOnly)
        assertFalse(named is ActionSelection.Open)

        val mom = action("mom", "Mom", "WhatsApp")
        val pool = listOf(mom, action("status2", "Status", "WhatsApp"), action("cam2", "Scan QR", "Camera"))
        assertEquals(listOf("mom"), matchActions("send mom photos on whatsapp", pool).map { it.id })
        val partial = selectAction("send mom photos on whatsapp", pool)
        assertTrue(partial is ActionSelection.Ask)
        assertTrue((partial as ActionSelection.Ask).partial)
        assertFalse(partial is ActionSelection.Open)
        assertEquals(listOf("mom"), (partial as ActionSelection.Ask).actions.map { it.id })

        val opened = actionResult(camera, launched = true)
        assertTrue(opened.contains("not a finished task"))
        val blocked = actionResult(camera.copy(destinationVerified = false), launched = true)
        assertTrue(blocked.contains("another app"))
        assertFalse(blocked.contains("Opened"))
    }

    private fun action(id: String, label: String, app: String) =
        ListedAction(id, label, appLabel = app, shownLabel = app, enabled = true, destinationVerified = true)
}
