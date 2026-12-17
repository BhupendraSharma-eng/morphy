package bhupendra.morphy.core.handsfree

import java.util.concurrent.atomic.AtomicInteger

/**
 * One hands-free generation. Stop invalidates the token so late socket, focus, and screenshot
 * callbacks do nothing. The microphone cannot be claimed until [markForeground] for this generation,
 * so a denied or abandoned foreground service never opens it. Reconnect keeps the microphone that
 * generation already opened. A new generation cannot open a second recorder until the first has released it.
 */
enum class ListenerSlot { Focus, Mode, Screenshot }

enum class MicClaim { Opened, AlreadyHeld, Busy, Closed }

enum class ListenerClaim { Opened, AlreadyHeld, Busy, Closed }

enum class Reconnect { KeepExistingMic, Abort }

enum class StopStep {
    InvalidateCallbacks,
    DismissNotification,
    InterruptPlayback,
    CancelWork,
    ReleaseAudio,
    CloseSocket,
}

object HandsFreeStopOrder {
    /** Notification dismissal is ahead of the socket close so Stop feels immediate. */
    val steps: List<StopStep> = listOf(
        StopStep.InvalidateCallbacks,
        StopStep.DismissNotification,
        StopStep.InterruptPlayback,
        StopStep.CancelWork,
        StopStep.ReleaseAudio,
        StopStep.CloseSocket,
    )
}

class HandsFreeSessionGate {
    private val generation = AtomicInteger(0)
    private val phase = AtomicInteger(OFF)
    private val micOwner = AtomicInteger(0)
    private val micOpened = AtomicInteger(0)
    private val micHeld = AtomicInteger(0)
    private val micPeak = AtomicInteger(0)
    private val listenerOwner = Array(ListenerSlot.entries.size) { AtomicInteger(0) }
    private val listenerOpens = Array(ListenerSlot.entries.size) { AtomicInteger(0) }
    private val foreground = AtomicInteger(0)

    fun tryStart(): Int? {
        if (!phase.compareAndSet(OFF, RUNNING)) return null
        return generation.incrementAndGet()
    }

    fun isOpen(token: Int): Boolean = token != 0 && phase.get() == RUNNING && generation.get() == token

    fun acceptCallback(token: Int): Boolean = isOpen(token)

    /** Runs [block] only while [token] is the live generation. Returns false after stop. */
    inline fun dispatch(token: Int, block: () -> Unit): Boolean {
        if (!acceptCallback(token)) return false
        block()
        return true
    }

    /**
     * Invalidates [token]. A second stop, or a stop for a generation that is not current, does nothing.
     * Listener slots are dropped here so a reconnect cannot stack a callback on the dead generation.
     */
    fun beginStop(token: Int): Boolean {
        if (token == 0) return false
        if (!generation.compareAndSet(token, token + 1)) return false
        phase.set(OFF)
        if (foreground.get() == token) foreground.compareAndSet(token, 0)
        ListenerSlot.entries.forEach { releaseListener(token, it) }
        return true
    }

    /** The microphone foreground service for [token] is up. False after stop, so a late promotion cannot arm the mic. */
    fun markForeground(token: Int): Boolean {
        if (!isOpen(token)) return false
        foreground.set(token)
        return isOpen(token)
    }

    fun isForegroundMarked(token: Int): Boolean = isOpen(token) && foreground.get() == token

    fun claimMic(token: Int): MicClaim {
        if (!isForegroundMarked(token)) return MicClaim.Closed
        while (true) {
            val owner = micOwner.get()
            if (owner == token) return MicClaim.AlreadyHeld
            if (owner != 0) return MicClaim.Busy
            if (!isOpen(token)) return MicClaim.Closed
            if (micOwner.compareAndSet(0, token)) {
                micOpened.incrementAndGet()
                micPeak.accumulateAndGet(micHeld.incrementAndGet()) { peak, now -> maxOf(peak, now) }
                return MicClaim.Opened
            }
        }
    }

    fun releaseMic(token: Int): Boolean {
        if (!micOwner.compareAndSet(token, 0)) return false
        micHeld.decrementAndGet()
        return true
    }

    fun micOpenCount(): Int = micOpened.get()

    fun micHolders(): Int = micHeld.get()

    fun peakConcurrentMics(): Int = micPeak.get()

    /** A dropped socket resumes on the same generation and must not open another recorder. */
    fun onReconnect(token: Int): Reconnect = if (isOpen(token)) Reconnect.KeepExistingMic else Reconnect.Abort

    fun acquireListener(token: Int, slot: ListenerSlot): ListenerClaim {
        if (!isOpen(token)) return ListenerClaim.Closed
        val owner = listenerOwner[slot.ordinal]
        while (true) {
            val cur = owner.get()
            if (cur == token) return ListenerClaim.AlreadyHeld
            if (cur != 0) return ListenerClaim.Busy
            if (!isOpen(token)) return ListenerClaim.Closed
            if (owner.compareAndSet(0, token)) {
                listenerOpens[slot.ordinal].incrementAndGet()
                return ListenerClaim.Opened
            }
        }
    }

    fun releaseListener(token: Int, slot: ListenerSlot) {
        listenerOwner[slot.ordinal].compareAndSet(token, 0)
    }

    fun listenerOpenCount(slot: ListenerSlot): Int = listenerOpens[slot.ordinal].get()

    private companion object {
        const val OFF = 0
        const val RUNNING = 1
    }
}
