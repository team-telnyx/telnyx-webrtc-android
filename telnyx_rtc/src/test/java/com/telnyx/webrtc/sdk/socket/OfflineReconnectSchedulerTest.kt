@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.socket

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V2 parity gap #2: the offline recovery loop's backoff matches the JS
 * `BaseSession.reconnectDelay` (min(1000 * 2^(attempt-1), 30000) ms ± 25% jitter), attempts
 * stop when the network returns, and attempts stop when the reconnection timeout ends the
 * reconnection state.
 */
class OfflineReconnectSchedulerTest {
    private class ManualScheduler(
        private val stopAfterAttempt: Int = Int.MAX_VALUE,
    ) {
        val delays = mutableListOf<Long>()
        val attempts = mutableListOf<Int>()
        private val pending = ArrayDeque<() -> Unit>()
        private var stopped = false

        val scheduler = OfflineReconnectScheduler(
            attempt = { attempts.add(attempts.size + 1) },
            stopWhen = { stopped || attempts.size >= stopAfterAttempt },
            schedule = { delayMs, block ->
                delays.add(delayMs)
                pending.addLast(block)
            },
            jitterSource = { 0.5 },
        )

        fun runPending() {
            val block = pending.removeFirst()
            block()
        }

        fun hasPending() = pending.isNotEmpty()
        fun stop() {
            stopped = true
        }
    }

    @Test fun `backoff sequence follows the JS delay table`() {
        val offline = OfflineReconnectScheduler(
            attempt = {}, stopWhen = { false },
            schedule = { _, _ -> }, jitterSource = { 0.5 },
        )
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L),
            (1..5).map { attempt -> offline.delayMs(attempt) })
        assertEquals(30000L, offline.delayMs(6))
        assertEquals(30000L, offline.delayMs(7))
        assertEquals(30000L, offline.delayMs(60))
    }

    @Test fun `jitter stays within the JS plus minus quarter bounds and caps`() {
        val low = OfflineReconnectScheduler(attempt = {}, stopWhen = { false }, schedule = { _, _ -> }, jitterSource = { 0.0 })
        val high = OfflineReconnectScheduler(attempt = {}, stopWhen = { false }, schedule = { _, _ -> }, jitterSource = { 0.999999 })
        val mid = OfflineReconnectScheduler(attempt = {}, stopWhen = { false }, schedule = { _, _ -> }, jitterSource = { 0.5 })
        for (attempt in 1..6) {
            val lowDelay = low.delayMs(attempt)
            val highDelay = high.delayMs(attempt)
            val cappedBase = minOf(1000L * (1L shl (attempt - 1).coerceAtMost(5)), 30000L)
            assertEquals(cappedBase * 3 / 4, lowDelay)
            assertEquals(cappedBase, mid.delayMs(attempt))
            assertTrue("attempt $attempt upper jitter bound $highDelay", highDelay <= cappedBase * 5 / 4 + 1)
            assertTrue(highDelay > cappedBase * 5 / 4 - 2)
        }
    }

    @Test fun `attempts count up and reschedule until stopped`() {
        val manual = ManualScheduler(stopAfterAttempt = 4)
        manual.scheduler.start()
        assertEquals(1, manual.scheduler.pendingAttempt)
        assertEquals(1000L, manual.delays.first())
        for (expected in 1..3) {
            manual.runPending()
            assertEquals(expected, manual.attempts.size)
            assertTrue(manual.scheduler.isRunning)
        }
        manual.runPending()
        assertEquals(4, manual.attempts.size)
        // The attempt budget is exhausted: the predicate stopped rescheduling.
        assertFalse(manual.hasPending())
    }

    @Test fun `attempts stop when the network comes back`() {
        val manual = ManualScheduler()
        manual.scheduler.start()
        manual.runPending()
        assertEquals(1, manual.attempts.size)
        manual.stop()
        manual.runPending()
        assertEquals(1, manual.attempts.size)
        manual.scheduler.cancel()
        assertFalse(manual.scheduler.isRunning)
        assertFalse(manual.hasPending())
    }

    @Test fun `attempts stop at the reconnection timeout`() {
        val manual = ManualScheduler()
        manual.scheduler.start()
        manual.runPending()
        manual.runPending()
        assertEquals(2, manual.attempts.size)
        // The reconnection timeout clears the reconnecting state: the predicate stops the loop.
        manual.stop()
        manual.runPending()
        assertEquals(2, manual.attempts.size)
        assertFalse(manual.hasPending())
    }

    @Test fun `cancel skips a pending attempt`() {
        val manual = ManualScheduler()
        manual.scheduler.start()
        manual.runPending()
        assertEquals(1, manual.attempts.size)
        manual.scheduler.cancel()
        manual.runPending()
        assertEquals(1, manual.attempts.size)
        assertFalse(manual.hasPending())
    }

    @Test fun `start is idempotent`() {
        val manual = ManualScheduler()
        manual.scheduler.start()
        manual.scheduler.start()
        assertEquals(1, manual.scheduler.pendingAttempt)
        assertEquals(1, manual.delays.size)
    }

    @Test fun `real scheduling with coroutines runs the attempt after the delay`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val delays = mutableListOf<Long>()
        val latch = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val scheduler = OfflineReconnectScheduler(
            attempt = {
                finished.set(true)
                latch.countDown()
            },
            stopWhen = { finished.get() },
            schedule = { delayMs, block ->
                delays.add(delayMs)
                scope.launch {
                    kotlinx.coroutines.delay(delayMs)
                    block()
                }
            },
            jitterSource = { 0.5 },
        )
        try {
            scheduler.start()
            assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(listOf(1000L), delays)
        } finally {
            scope.cancel()
        }
    }
}
