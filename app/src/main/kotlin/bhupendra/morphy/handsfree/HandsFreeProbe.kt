package bhupendra.morphy.handsfree

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import bhupendra.morphy.core.handsfree.HandsFreeCall
import bhupendra.morphy.core.handsfree.HandsFreeDeviceSignals
import bhupendra.morphy.core.handsfree.HandsFreeMode

/** Reads the lock screen and the current audio mode. A missing service fails closed. */
class HandsFreeProbe(context: Context) {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)

    fun keyguardLocked(): Boolean = keyguard?.isKeyguardLocked ?: true

    fun mode(): HandsFreeMode {
        val manager = audio ?: return HandsFreeMode.Other
        return HandsFreeDeviceSignals.mode(manager.mode)
    }

    fun call(): HandsFreeCall = HandsFreeDeviceSignals.call(mode())
}
