package com.telnyx.webrtc.sdk.observability

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Local queue drain only; WebSocket acceptance is neither an ACK nor durable delivery. */
internal suspend fun awaitV2TelemetryDrain(timeoutMs: Long, pendingCount: suspend () -> Int): Boolean =
    withTimeoutOrNull(timeoutMs.coerceIn(MIN_DRAIN_TIMEOUT_MS, MAX_DRAIN_TIMEOUT_MS)) {
        while (pendingCount() > 0) delay(DRAIN_POLL_INTERVAL_MS)
        true
    } ?: false

private const val MIN_DRAIN_TIMEOUT_MS = 0L
private const val MAX_DRAIN_TIMEOUT_MS = 1500L
private const val DRAIN_POLL_INTERVAL_MS = 25L
