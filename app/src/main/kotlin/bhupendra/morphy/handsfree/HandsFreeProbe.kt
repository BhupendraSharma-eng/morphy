package bhupendra.morphy.handsfree

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.telephony.TelephonyManager
import bhupendra.morphy.core.handsfree.HandsFreeCall
import bhupendra.morphy.core.handsfree.HandsFreeDeviceSignals
import bhupendra.morphy.core.handsfree.HandsFreeMode

/** Reads the lock screen, the current audio mode, and a call when the platform will say. A missing service fails closed. */
class HandsFreeProbe(context: Context) {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val phone = context.getSystemService(TelephonyManager::class.java)

    fun keyguardLocked(): Boolean {
        val guard = keyguard ?: return true
        return guard.isKeyguardLocked || guard.isDeviceLocked
    }

    fun mode(): HandsFreeMode {
        val manager = audio ?: return HandsFreeMode.Other
        return HandsFreeDeviceSignals.mode(manager.mode)
    }

    @Suppress("DEPRECATION")
    fun call(): HandsFreeCall {
        val state = phone?.let { runCatching { it.callState }.getOrNull() }
        return HandsFreeDeviceSignals.combinedCall(mode(), state)
    }
}
