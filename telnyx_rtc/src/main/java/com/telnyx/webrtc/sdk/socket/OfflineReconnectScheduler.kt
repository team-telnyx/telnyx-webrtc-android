package com.telnyx.webrtc.sdk.socket

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

/**
 * The offline recovery loop (V2 parity gap #2, `BaseSession.reconnectDelay`): while offline
 * and recovering with live calls the SDK keeps making real connect attempts with the JS
 * backoff instead of waiting for the connectivity callback:
 * `delay = min(1000 * 2^(attempt - 1), 30000)` ms, jittered by ±25%.
 * Attempts stop when the network returns (the online callback cancels the loop and the
 * normal reconnect takes over), when the reconnection timeout fires, or when teardown
 * clears the reconnecting state.
 *
 * The scheduler is deliberately free of scheduling mechanics: [schedule] and
 * [jitterSource] are injected so unit tests can drive the sequence deterministically.
 */
internal class OfflineReconnectScheduler(
    private val attempt: () -> Unit,
    private val stopWhen: () -> Boolean,
    private val schedule: (delayMs: Long, block: () -> Unit) -> Unit,
    private val jitterSource: () -> Double = { Math.random() },
) {
    private val cancelled = AtomicBoolean(false)
    private val startedCalls = AtomicInteger(0)
    private val scheduledAttempts = AtomicInteger(0)

    /** One-based attempt number the loop is armed for (1 while the first is pending). */
    val pendingAttempt: Int get() = scheduledAttempts.get()

    val isRunning: Boolean get() = !cancelled.get()

    /** Arms the loop: the first attempt fires after [delayMs]' 1000 ms base backoff. */
    fun start() {
        if (startedCalls.getAndIncrement() != 0) return
        scheduleAttempt(1)
    }

    /** Stops rescheduling; a pending attempt that has not run yet is also skipped. */
    fun cancel() {
        cancelled.set(true)
    }

    /** Backoff before [attemptNumber]: min(1000 * 2^(attemptNumber - 1), 30000) ms ± 25%. */
    fun delayMs(attemptNumber: Int): Long {
        val base = if (attemptNumber - 1 >= DOUBLING_STEPS) {
            MAX_DELAY_MS
        } else {
            (BASE_DELAY_MS shl (attemptNumber - 1)).coerceAtMost(MAX_DELAY_MS)
        }
        val jitter = base * JITTER_FRACTION * (jitterSource() * JITTER_SPAN - 1.0)
        return (base + jitter).roundToLong()
    }

    private fun scheduleAttempt(attemptNumber: Int) {
        if (cancelled.get() || stopWhen()) return
        scheduledAttempts.incrementAndGet()
        schedule(delayMs(attemptNumber)) {
            if (cancelled.get() || stopWhen()) return@schedule
            attempt()
            scheduleAttempt(attemptNumber + 1)
        }
    }

    private companion object {
        /** JS BaseSession.reconnectDelay base for attempt 1. */
        const val BASE_DELAY_MS = 1000L
        /** JS cap for the exponential backoff. */
        const val MAX_DELAY_MS = 30000L
        /** JS jitter: ±25% of the computed delay. */
        const val JITTER_FRACTION = 0.25
        /** 1000 << 5 already exceeds the cap; attempts beyond this step use the cap. */
        const val DOUBLING_STEPS = 5
        /** Multiplier turning [0,1) into [-1,1) for the symmetric jitter. */
        const val JITTER_SPAN = 2.0
    }
}
