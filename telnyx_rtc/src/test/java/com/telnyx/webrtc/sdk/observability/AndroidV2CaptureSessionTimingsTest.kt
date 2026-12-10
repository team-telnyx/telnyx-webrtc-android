@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.*
import com.telnyx.webrtc.mobile.shared.observability.core.v2.V2Clock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

/** Session timing chains (split out of AndroidV2CaptureTest to keep it under detekt LargeClass). */
class AndroidV2CaptureSessionTimingsTest {
    private fun client(id: String): TelnyxClient {
        val client = mockk<TelnyxClient>(relaxed = true)
        var sink: CallReportV2Ingress? = null
        val sequence = java.util.concurrent.atomic.AtomicLong()
        every { client.nextCallReportV2Sequence() } answers { sequence.incrementAndGet() }
        every { client.callReportV2InstanceId } returns id
        every { client.callReportV2ObservedPushProvider } returns
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        every { client.callReportV2 } answers { sink }
        every { client.callReportV2 = any() } answers { sink = firstArg() }
        return client
    }
    private class SteppingClock(var nowMs: Long) : V2Clock {
        override fun monotonicMs() = nowMs
        override fun wallTimestamp() = "2026-11-11T00:00:00.000Z"
    }
    private suspend fun timingsLast(capture: AndroidV2Capture): JsonObject =
        params(capture.capturedFrames()).last { it["name"]!!.jsonPrimitive.content == "session_timings" }["payload"]!!.jsonObject
    @Test fun `session timings measure chain start, login-to-ready and first-chain app wait`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("chain-timings"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_400
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_500
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"chain-one"}""")
            clock.nowMs = 1_600
            sink.signalingFrame("""{"id":"chain-one","result":{"message":"logged in"}}""", false)
            clock.nowMs = 3_000
            sink.ready()
            val timings = timingsLast(capture)
            assertEquals(1_000.0, timings["app_wait_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(2_000.0, timings["connect_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(400.0, timings["socket_connect_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(100.0, timings["login_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1_400.0, timings["login_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, timings["socket_attempts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, timings["login_attempts"]!!.jsonPrimitive.double, 0.0)
            // Reconnect chain: per-chain counters reset, openedAt/loginChainAt do not leak,
            // app_wait_ms stays a first-chain-only fact.
            clock.nowMs = 3_100
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 3_200
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 3_300
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"chain-two"}""")
            clock.nowMs = 3_400
            sink.signalingFrame("""{"id":"chain-two","result":{"message":"logged in"}}""", false)
            clock.nowMs = 3_600
            sink.ready()
            val reconnected = timingsLast(capture)
            assertFalse(reconnected.containsKey("app_wait_ms"))
            assertEquals(500.0, reconnected["connect_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(100.0, reconnected["socket_connect_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(100.0, reconnected["login_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(200.0, reconnected["login_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, reconnected["socket_attempts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, reconnected["login_attempts"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `socket retry before ready stays one chain measured from the first attempt`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("same-chain-retry"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_400
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_500
            sink.socketClosed(1011, "connection reset", failed = true)
            clock.nowMs = 2_000
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 2_400
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 2_500
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"retry"}""")
            clock.nowMs = 2_600
            sink.signalingFrame("""{"id":"retry","result":{"message":"logged in"}}""", false)
            clock.nowMs = 4_000
            sink.ready()
            val timings = timingsLast(capture)
            assertEquals(2.0, timings["socket_attempts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(3_000.0, timings["connect_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1_400.0, timings["socket_connect_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, timings["login_attempts"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `login retry before ready keeps chain start and cumulative attempts`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("login-retry"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_100
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_200
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"first"}""")
            sink.rpcFailed("first", 401, "bad token", willRetry = true)
            clock.nowMs = 2_000
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"second"}""")
            clock.nowMs = 2_100
            sink.signalingFrame("""{"id":"second","result":{"message":"logged in"}}""", false)
            clock.nowMs = 2_500
            sink.ready()
            val timings = timingsLast(capture)
            assertEquals(2.0, timings["login_attempts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(900.0, timings["login_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(400.0, timings["login_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1_500.0, timings["connect_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }

    @Test fun `connect chain starts at connect call before first socket attempt`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("connect-chain"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            clock.nowMs = 1_200
            sink.connectChainStarted()
            clock.nowMs = 1_700
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 2_000
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 2_100
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"cc"}""")
            clock.nowMs = 2_200
            sink.signalingFrame("""{"id":"cc","result":{"message":"logged in"}}""", false)
            clock.nowMs = 2_800
            sink.ready()
            val timings = timingsLast(capture)
            assertEquals(1_200.0, timings["app_wait_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1_600.0, timings["connect_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(300.0, timings["socket_connect_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, timings["socket_attempts"]!!.jsonPrimitive.double, 0.0)
            // After ready the chain is cleared: the next socketStarting begins a NEW chain.
            clock.nowMs = 3_000
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 3_400
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 3_500
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"cc2"}""")
            clock.nowMs = 3_600
            sink.signalingFrame("""{"id":"cc2","result":{"message":"logged in"}}""", false)
            clock.nowMs = 3_900
            sink.ready()
            val second = timingsLast(capture)
            assertFalse(second.containsKey("app_wait_ms"))
            assertEquals(1.0, second["socket_attempts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(900.0, second["connect_to_ready_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    private fun params(frames: List<String>) = frames.map {
        Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject
    }
}
