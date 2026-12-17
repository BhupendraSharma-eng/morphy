package bhupendra.morphy.core.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MorphyBridgeContractTest {

    @Test
    fun snapshotRoundTripPreservesFieldsWithoutSecrets() {
        val original = BridgeSnapshot(
            aiEnabled = true,
            aiConfigured = true,
            themedIcons = true,
            doubleTapSleep = true,
            mood = "thinking",
            actingLabel = "Searching",
            inputDraft = "draft message",
            activeConversationId = "conv-42",
            parked = true,
            resumeOffer = BridgeResumeOffer("conv-42", "Trip plan", "draft message"),
            glanceSurface = buildJsonObject { put("id", "glance"); put("tone", "neutral") },
            emergency = BridgeEmergency("Mom", "WhatsApp", "Urgent", "Call me", 1234L, hasOpenAction = true),
            forYou = listOf(
                BridgeForYouItem(
                    threadKey = "t1",
                    who = "Alex",
                    app = "Messages",
                    pkg = "com.android.messaging",
                    summary = "Wants ETA",
                    replies = listOf("10 mins"),
                    at = 100L,
                )
            ),
            players = listOf(
                BridgePlayer("p1", "com.spotify.music", "Spotify", "Song", "Artist", playing = true, duration = 200_000L)
            ),
            workspace = BridgeWorkspace("w1", "running", "Checking", "Step 1", 555L),
            canvas = listOf(
                BridgeCanvasItem(kind = "user", key = "k1", text = "Hello"),
                BridgeCanvasItem(kind = "reply", key = "k2", text = "Hi there", streaming = false),
            ),
            conversations = listOf(
                BridgeConversationMeta("conv-42", "Trip plan", "Let's plan", 999L, working = false)
            ),
            spaces = BridgeSpaces(
                timers = listOf(BridgeTimer("Tea", 10_000L)),
                nextAlarmAt = 20_000L,
                activeRules = listOf(BridgeRule("r1", "Work", "Auto-reply", paused = false)),
                keptItems = listOf(BridgeKeptItem("kept1", "watch", "Flight", "On time", icon = "✈️")),
            ),
        )

        val encoded = MorphyBridgeContract.encodeSnapshot(original)
        val decoded = MorphyBridgeContract.decodeSnapshot(encoded)
        assertEquals(original, decoded)
        assertFalse(encoded.contains("apiKey"))
        assertFalse(encoded.contains("PendingIntent"))
    }

    @Test
    fun callerPolicyRejectsCrossProfileAndUnknownPackages() {
        val trustedSystem = BridgeSecurityPolicy.CallerCheck(
            packagesForUid = setOf("com.android.launcher3"),
            callerUserId = 0,
            selfUserId = 0,
            isSystemApp = true,
            callerSignerSha256 = setOf("abcd"),
            trustedSignerSha256 = emptySet(),
        )
        assertTrue(BridgeSecurityPolicy.isTrustedLauncherCaller(trustedSystem))

        val crossUser = trustedSystem.copy(callerUserId = 10)
        assertFalse(BridgeSecurityPolicy.isTrustedLauncherCaller(crossUser))

        val unknownPkg = trustedSystem.copy(packagesForUid = setOf("com.example.evil"))
        assertFalse(BridgeSecurityPolicy.isTrustedLauncherCaller(unknownPkg))

        val untrustedThirdParty = trustedSystem.copy(isSystemApp = false, callerSignerSha256 = setOf("deadbeef"))
        assertFalse(BridgeSecurityPolicy.isTrustedLauncherCaller(untrustedThirdParty))

        val pinnedNonSystem = untrustedThirdParty.copy(trustedSignerSha256 = setOf("DEADBEEF"))
        assertTrue(BridgeSecurityPolicy.isTrustedLauncherCaller(pinnedNonSystem))
    }

    @Test
    fun targetPolicyEnforcesPrimaryUserNonManagedAndOptInDebug() {
        val base = BridgeSecurityPolicy.TargetCheck(
            targetPackage = MorphyBridgeContract.MORPHY_PACKAGE,
            targetUserId = 0,
            selfUserId = 0,
            isPrimaryUser = true,
            isManagedProfile = false,
            isSystemApp = false,
            targetSignerSha256 = setOf("1234"),
            trustedSignerSha256 = emptySet(),
            matchesPlatformSigner = false,
            allowDebugCompanion = false,
        )
        assertFalse(BridgeSecurityPolicy.isTrustedCompanionTarget(base))
        assertTrue(BridgeSecurityPolicy.isTrustedCompanionTarget(base.copy(allowDebugCompanion = true)))
        assertTrue(BridgeSecurityPolicy.isTrustedCompanionTarget(base.copy(matchesPlatformSigner = true)))
        assertFalse(BridgeSecurityPolicy.isTrustedCompanionTarget(base.copy(isManagedProfile = true, matchesPlatformSigner = true)))
        assertFalse(BridgeSecurityPolicy.isTrustedCompanionTarget(base.copy(isPrimaryUser = false, matchesPlatformSigner = true)))
        assertFalse(BridgeSecurityPolicy.isTrustedCompanionTarget(base.copy(targetPackage = "com.other", matchesPlatformSigner = true)))
    }

    @Test
    fun launchIntentSanitizationNeverAutoSubmits() {
        val req = BridgeSecurityPolicy.sanitizeLaunchRequest("VOICE", "call mom", "  conv-1 ")
        assertEquals(MorphyBridgeContract.MODE_VOICE, req.mode)
        assertEquals("call mom", req.draft)
        assertEquals("conv-1", req.conversationId)
        assertFalse(req.autoSubmit)

        val unknownMode = BridgeSecurityPolicy.sanitizeLaunchRequest("evil_mode", null, "   ")
        assertEquals(MorphyBridgeContract.MODE_CONVERSATION, unknownMode.mode)
        assertEquals("", unknownMode.draft)
        assertNull(unknownMode.conversationId)
        assertFalse(unknownMode.autoSubmit)
    }
}
