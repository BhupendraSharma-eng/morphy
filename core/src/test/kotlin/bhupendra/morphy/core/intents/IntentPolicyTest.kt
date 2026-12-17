package bhupendra.morphy.core.intents

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class IntentPolicyTest {
    private val afternoon = LocalDateTime.of(2026, 12, 17, 15, 0)
    private val morning = LocalDateTime.of(2026, 12, 17, 6, 2)

    @Test fun `pause and play keep their meaning in both playback states`() {
        assertEquals(MediaEffect.Key(MediaVerb.Pause), resolveMedia("pause", playing = true))
        assertEquals(MediaEffect.Unchanged("Already paused."), resolveMedia("pause", playing = false))
        assertEquals(MediaEffect.Key(MediaVerb.Play), resolveMedia("play", playing = false))
        assertEquals(MediaEffect.Key(MediaVerb.Play), resolveMedia("resume", playing = false))
        assertEquals(MediaEffect.Unchanged("Already playing."), resolveMedia("play", playing = true))
        assertEquals(MediaEffect.Unchanged("Already playing."), resolveMedia("resume", playing = true))
    }

    @Test fun `stop is stop and an unknown command does not become play`() {
        assertEquals(MediaEffect.Key(MediaVerb.Stop), resolveMedia("stop", playing = true))
        assertEquals(MediaEffect.Key(MediaVerb.Stop), resolveMedia("stop", playing = false))
        assertTrue(resolveMedia("pause", playing = false) !is MediaEffect.Key)
        assertTrue(resolveMedia(null, playing = true) is MediaEffect.Rejected)
        assertTrue(resolveMedia("launch", playing = false) is MediaEffect.Rejected)
        assertTrue(resolveMedia("", playing = true) is MediaEffect.Rejected)
        val toggleWhilePlaying = resolveMedia("play_pause", playing = true)
        val toggleWhilePaused = resolveMedia("play_pause", playing = false)
        assertEquals(MediaVerb.Pause, (toggleWhilePlaying as MediaEffect.Key).verb)
        assertEquals(MediaVerb.Play, (toggleWhilePaused as MediaEffect.Key).verb)
    }

    @Test fun `spoken transport words stay explicit`() {
        assertEquals("pause", parseMediaUtterance("pause"))
        assertEquals("pause", parseMediaUtterance("pause the music"))
        assertEquals("stop", parseMediaUtterance("stop"))
        assertEquals("play", parseMediaUtterance("play"))
        assertEquals("resume", parseMediaUtterance("resume the song"))
        assertEquals("next", parseMediaUtterance("next"))
        assertNull(parseMediaUtterance("play lofi"))
        assertFalse(parseMediaUtterance("pause") == "play_pause")
        assertFalse(parseMediaUtterance("stop") == "play_pause")
    }

    @Test fun `ordinary timers become seconds and oversized ones are refused`() {
        assertEquals(TimerRequest.Start(600), parseTimerUtterance("timer 10 min"))
        assertEquals(TimerRequest.Start(90), parseTimerUtterance("timer 90 seconds"))
        assertEquals(TimerRequest.Start(7200), parseTimerUtterance("set a timer for 2 hours"))
        assertEquals(TimerRequest.Start(MAX_TIMER_SECONDS), parseTimerUtterance("timer 24 hours"))
        val huge = parseTimerUtterance("timer 999999999999")
        assertTrue(huge is TimerRequest.Rejected)
        assertTrue(parseTimerUtterance("timer ${Long.MAX_VALUE} hours") is TimerRequest.Rejected)
        assertTrue(parseTimerUtterance("timer 999999999999999999999") is TimerRequest.Rejected)
        assertTrue(parseTimerUtterance("timer 25 hours") is TimerRequest.Rejected)
        assertEquals(TimerRequest.Rejected("A timer has to be at least one second. I didn't start one."), parseTimerUtterance("timer 0"))
    }

    @Test fun `timer parts that do not fit are not shortened into a different timer`() {
        assertEquals(TimerRequest.Start(90), timerFromParts(0.0, 90.0))
        assertEquals(TimerRequest.Start(MAX_TIMER_SECONDS), timerFromParts(24.0 * 60.0, 0.0))
        val over = timerFromParts(24.0 * 60.0 + 1.0, 0.0)
        assertTrue(over is TimerRequest.Rejected)
        assertTrue(over !is TimerRequest.Start)
        assertTrue(timerFromParts(Double.POSITIVE_INFINITY, 0.0) is TimerRequest.Rejected)
        assertTrue(timerFromParts(Double.NaN, 1.0) is TimerRequest.Rejected)
        assertTrue(timerFromParts(0.0, 0.4) is TimerRequest.Rejected)
        assertTrue(timerFromParts(-5.0, 0.0) is TimerRequest.Rejected)
        assertNull(exactInt(7.5))
        assertEquals(7, exactInt(7.0))
    }

    @Test fun `an unqualified hour asks with both absolute next occurrences`() {
        val asked = parseAlarm("alarm 7", afternoon)
        assertTrue(asked is AlarmRequest.Confirm)
        val confirm = asked as AlarmRequest.Confirm
        assertEquals(listOf(7, 19), confirm.choices.map { it.hour })
        assertTrue(confirm.message.contains("7:00 AM on Fri 18 Dec"))
        assertTrue(confirm.message.contains("7:00 PM on Thu 17 Dec"))
        assertTrue(confirm.choices.all { it.setsRequestedTime })
        val early = parseAlarm("wake me up at 7", morning) as AlarmRequest.Confirm
        assertTrue(early.message.contains("7:00 AM on Thu 17 Dec"))
        assertTrue(early.message.contains("7:00 PM on Thu 17 Dec"))
    }

    @Test fun `today and tomorrow are not silently moved`() {
        val tonight = parseAlarm("alarm 7pm", afternoon)
        assertEquals(19, (tonight as AlarmRequest.Set).hour)
        assertEquals(LocalDateTime.of(2026, 12, 17, 19, 0), tonight.at)
        val tomorrowMorning = parseAlarm("alarm 7am tomorrow", afternoon)
        assertEquals(LocalDateTime.of(2026, 12, 18, 7, 0), (tomorrowMorning as AlarmRequest.Set).at)
        assertEquals("tomorrow", tomorrowMorning.day)
        val tomorrowEvening = parseAlarm("alarm 7pm tomorrow", afternoon)
        assertTrue(tomorrowEvening is AlarmRequest.Rejected)
        assertTrue((tomorrowEvening as AlarmRequest.Rejected).message.contains("7:00 PM on Fri 18 Dec"))
        assertTrue(tomorrowEvening.message.contains("7:00 PM on Thu 17 Dec"))
        val already = parseAlarm("alarm 7am today", afternoon)
        assertTrue(already is AlarmRequest.Rejected)
        assertTrue((already as AlarmRequest.Rejected).message.contains("7:00 AM on Thu 17 Dec"))
        assertTrue(already.message.contains("7:00 AM on Fri 18 Dec"))
        assertTrue(parseAlarm("alarm 19", morning) is AlarmRequest.Set)
        assertEquals(19, (parseAlarm("alarm 19:30", morning) as AlarmRequest.Set).hour)
    }

    @Test fun `an impossible clock time is not rewritten`() {
        assertTrue(parseAlarm("alarm 99", afternoon) is AlarmRequest.Rejected)
        assertTrue(parseAlarm("alarm 7:99", afternoon) is AlarmRequest.Rejected)
        assertTrue(parseAlarm("alarm 13pm", afternoon) is AlarmRequest.Rejected)
        assertTrue(parseAlarm("alarm 0am", afternoon) is AlarmRequest.Rejected)
        assertTrue(parseAlarm("alarm 7 please", afternoon) is AlarmRequest.None)
        val noon = parseAlarm("alarm 12pm", afternoon) as AlarmRequest.Set
        assertEquals(12, noon.hour)
        assertEquals(LocalDateTime.of(2026, 12, 18, 12, 0), noon.at)
    }

    @Test fun `two camera apps get different labels and exact names rank first`() {
        val labels = distinguishingLabels(
            listOf(
                LabeledApp("moto", "Camera", "com.motorola.camera3"),
                LabeledApp("aperture", "Camera", "org.lineageos.aperture"),
                LabeledApp("spotify", "Spotify", "com.spotify.music"),
            ),
        )
        assertEquals("Camera · Motorola", labels["moto"])
        assertEquals("Camera · Aperture", labels["aperture"])
        assertFalse(labels.containsKey("spotify"))
        val sameVendor = distinguishingLabels(
            listOf(
                LabeledApp("a", "Camera", "com.motorola.camera3"),
                LabeledApp("b", "Camera", "com.motorola.camera2"),
            ),
        )
        assertTrue(sameVendor.getValue("a") != sameVendor.getValue("b"))

        val ranked = rankApps(
            "camera",
            listOf(
                AppHit("photos", "Photos", usage = 1.0, picks = 4.0, launches = 100),
                AppHit("fx", "Camera FX", usage = 1.0, picks = 5.0, launches = 80),
                AppHit("moto", "Camera", usage = 0.1, picks = 0.0, launches = 1),
                AppHit("aperture", "Camera", usage = 0.2, picks = 0.0, launches = 2),
            ),
        )
        assertEquals(setOf("moto", "aperture"), ranked.take(2).map { it.id }.toSet())
        assertEquals("aperture", ranked[0].id)
        assertTrue(ranked.indexOfFirst { it.id == "fx" } == 2)
        assertTrue(ranked.none { it.id == "photos" })
        val byQualifier = rankApps(
            "aperture",
            listOf(AppHit("aperture", "Camera"), AppHit("aperture", "Camera · Aperture"), AppHit("moto", "Camera · Motorola")),
        )
        assertEquals(listOf("aperture"), byQualifier.map { it.id })
        assertFalse(keepForeignShortcut("camera", "Photos", setOf("Camera")))
        assertTrue(keepForeignShortcut("camera", "Camera", setOf("Camera")))
    }

    @Test fun `a colliding name has no default until the person picks one`() {
        assertNull(preferredId(listOf("moto", "aperture")) { 0.0 })
        assertNull(preferredId(listOf("moto", "aperture")) { 1.0 })
        assertEquals("moto", preferredId(listOf("moto", "aperture")) { if (it == "moto") 2.0 else 0.0 })
        assertEquals("only", preferredId(listOf("only")) { 0.0 })
    }
}
