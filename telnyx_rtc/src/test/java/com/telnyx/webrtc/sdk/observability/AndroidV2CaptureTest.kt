@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.model.CallState
import com.telnyx.webrtc.lib.RTCStatsReport
import com.telnyx.webrtc.lib.RTCStats
import io.mockk.*
import com.telnyx.webrtc.mobile.shared.observability.core.v2.V2Clock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

class AndroidV2CaptureTest {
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
    private val options = V2CaptureOptions(false, false, false, 2, 5)
    @Test fun `shutdown remains idempotent after disposal and reporter replacement`() = runBlocking {
        val client = client("disposed-owner")
        val old = AndroidV2Capture(client)
        client.callReportV2!!.dispose()
        val replacement = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2
            old.shutdown(); old.shutdown()
            assertSame(sink, client.callReportV2)
            assertTrue(sink!!.isActive())
        } finally { replacement.shutdown() }
    }
    @Test fun `OS microphone observations remain app scoped during calls`() = runBlocking {
        val client = client("os-facts"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "active-call", false, false, true, options)
            sink.nativeFact(V2NativeFact.MicrophonePermission(false))
            sink.nativeFact(V2NativeFact.MicrophoneSystemMute(true))
            val events = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(2, events.size)
            events.forEach { assertNull(it["ids"]!!.jsonObject["call_id"]) }
            val body = events.last()["payload"].toString()
            assertTrue(body.contains("microphone_system_mute_observed"))
            assertTrue(body.contains("android_os"))
            assertTrue(body.contains("microphone"))
            assertFalse(body.contains("silenced_count"))
        } finally { capture.shutdown() }
    }
    @Test fun `terminal ERROR with live peer closes exactly once despite teardown races`() = runBlocking {
        val client = client("closure-once"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "closure-call", false, false, true, options)
            sink.state(token, CallState.ERROR)
            sink.peerClosing(token, null)
            sink.state(token, CallState.ACTIVE)
            sink.peerClosing(token, report(5.0))
            val events = params(capture.capturedFrames())
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "call_ended" })
            val states = events.filter { it["name"]!!.jsonPrimitive.content == "call_state" }
            assertEquals(listOf("hangup"), states.map { it["payload"]!!.jsonObject["state"]!!.jsonPrimitive.content })
        } finally { capture.shutdown() }
    }
    @Test fun `network drop keeps the call recovering and a recovery attach ends the segment like JS`() = runBlocking {
        val client = client("attach-recovery"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val original = V2CaptureToken(); val reattached = V2CaptureToken()
            sink.started(original, "recovered-call", true, false, true, options)
            sink.state(original, CallState.ACTIVE)
            sink.state(original, CallState.DROPPED(com.telnyx.webrtc.sdk.model.CallNetworkChangeReason.NETWORK_LOST))
            suspend fun names() = params(capture.capturedFrames()).map { it["name"]!!.jsonPrimitive.content }
            assertFalse("a dropped network must not end the call", names().contains("call_ended"))
            sink.started(reattached, "recovered-call", true, true, true, options)
            sink.state(reattached, CallState.ACTIVE)
            val events = params(capture.capturedFrames())
            val ended = events.single { it["name"]!!.jsonPrimitive.content == "call_ended" }["payload"]!!.jsonObject
            assertEquals("network_lost", ended["end_reason"]!!.jsonPrimitive.content)
            assertEquals("NORMAL_CLEARING", ended["cause"]!!.jsonPrimitive.content)
            assertEquals(16.0, ended["cause_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals("sdk:attach-recovery", ended["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
            assertEquals("recovering", ended["last_state"]!!.jsonPrimitive.content)
            val states = events.filter { it["name"]!!.jsonPrimitive.content == "call_state" }
                .map { it["payload"]!!.jsonObject.let { p -> "${p["previous_state"]?.jsonPrimitive?.content}->${p["state"]!!.jsonPrimitive.content}" } }
            assertEquals(listOf("new->active", "active->recovering", "new->recovering", "recovering->active"), states)
            val order = events.map { it["name"]!!.jsonPrimitive.content }
            assertTrue(order.indexOf("call_ended") < order.lastIndexOf("call_started"))
            assertTrue(events.filter { it["name"]!!.jsonPrimitive.content in setOf("call_started", "call_state", "call_ended") }
                .all { it["ids"]!!.jsonObject["call_id"]?.jsonPrimitive?.content == "recovered-call" })
        } finally { capture.shutdown() }
    }
    @Test fun `reconnection giving up on a recovering call ends it network_lost with a cause`() = runBlocking {
        val client = client("recovery-exhausted"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "lost-call", false, false, true, options)
            sink.state(token, CallState.ACTIVE)
            sink.state(token, CallState.DROPPED(com.telnyx.webrtc.sdk.model.CallNetworkChangeReason.NETWORK_LOST))
            sink.state(token, CallState.ERROR)
            sink.peerClosing(token, null)
            val ended = params(capture.capturedFrames()).single { it["name"]!!.jsonPrimitive.content == "call_ended" }["payload"]!!.jsonObject
            assertEquals("network_lost", ended["end_reason"]!!.jsonPrimitive.content)
            assertEquals("RECOVERY_ON_TIMER_EXPIRE", ended["cause"]!!.jsonPrimitive.content)
            assertEquals(102.0, ended["cause_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals("sdk:reconnection-timeout", ended["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `media_permission is call scoped and carries the denial`() = runBlocking {
        val client = client("media-permission"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "mic-call", true, false, true, options)
            sink.mediaPermission(token, granted = true)
            sink.mediaPermission(token, granted = false)
            sink.mediaPermission(V2CaptureToken(), granted = true)
            val events = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "media_permission" }
            assertEquals(2, events.size)
            events.forEach { assertEquals("mic-call", it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content) }
            val (granted, denied) = events.map { it["payload"]!!.jsonObject }
            assertEquals("microphone", granted["kind"]!!.jsonPrimitive.content)
            assertTrue(granted["granted"]!!.jsonPrimitive.boolean)
            assertFalse(granted["after_recovery"]!!.jsonPrimitive.boolean)
            assertFalse(granted.containsKey("error"))
            assertFalse(denied["granted"]!!.jsonPrimitive.boolean)
            assertEquals("MEDIA_MICROPHONE_PERMISSION_DENIED", denied["error"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            assertEquals("42001", denied["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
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
    private fun report(packets: Double): RTCStatsReport {
        val inbound = mockk<RTCStats>()
        every { inbound.id } returns "audio-in"
        every { inbound.type } returns "inbound-rtp"
        every { inbound.members } returns mapOf("kind" to "audio", "packetsReceived" to packets,
            "bytesReceived" to packets * 100, "packetsLost" to 0.0)
        val report = mockk<RTCStatsReport>()
        every { report.statsMap } returns mapOf("audio-in" to inbound)
        return report
    }
    @Test fun `repeated and delayed states do not invent transitions after hangup`() = runBlocking {
        val client = client("state-dedupe"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "state-call", false, false, true, options)
            sink.state(token, CallState.ACTIVE); sink.state(token, CallState.ACTIVE)
            sink.state(token, CallState.HELD); sink.state(token, CallState.HELD)
            sink.state(token, CallState.DONE()); sink.state(token, CallState.ACTIVE)
            sink.state(token, CallState.DONE()); sink.peerClosing(token, null)
            val states = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_state" }
            assertEquals(listOf("active", "held", "hangup"), states.map { it["payload"]!!.jsonObject["state"]!!.jsonPrimitive.content })
        } finally { capture.shutdown() }
    }
    @Test fun `login_succeeded and client_ready carry the server results like JS`() = runBlocking {
        val client = client("server-results"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"login-1"}""")
            sink.signalingFrame("""{"id":"login-1","result":{"message":"logged in","sessid":"s-1"}}""", false)
            sink.signalingFrame("""{"id":"g-1","result":{"params":{"state":"REGED","call_report_id":"report-42"},"sessid":"s-1"}}""", false)
            sink.ready()
            val events = params(capture.capturedFrames())
            val login = events.single { it["name"]!!.jsonPrimitive.content == "login_succeeded" }["payload"]!!.jsonObject
            assertEquals("logged in", login["extra"]!!.jsonObject["server_result"]!!.jsonObject["message"]!!.jsonPrimitive.content)
            val ready = events.single { it["name"]!!.jsonPrimitive.content == "client_ready" }["payload"]!!.jsonObject["extra"]!!.jsonObject
            assertEquals("report-42", ready["call_report_id"]!!.jsonPrimitive.content)
            assertEquals("REGED", ready["gateway_state"]!!.jsonPrimitive.content)
            assertEquals("report-42", ready["server_result"]!!.jsonObject["call_report_id"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `authentication success matches current login response independently of readiness`() = runBlocking {
        val client = client("auth-boundary"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"current"}""")
            sink.signalingFrame("""{"id":"stale","result":{"message":"logged in"}}""", false)
            sink.signalingFrame("""{"id":"current","result":{"message":"logged in"}}""", true)
            assertFalse(params(capture.capturedFrames()).any { it["name"]!!.jsonPrimitive.content == "login_succeeded" })
            sink.signalingFrame("""{"id":"current","result":{"message":"logged in"}}""", false)
            sink.signalingFrame("""{"id":"current","result":{"message":"logged in"}}""", false)
            val beforeReady = params(capture.capturedFrames())
            assertEquals(1, beforeReady.count { it["name"]!!.jsonPrimitive.content == "login_succeeded" })
            assertFalse(beforeReady.any { it["name"]!!.jsonPrimitive.content == "client_ready" })
            sink.ready(); sink.ready()
            sink.authenticate("credential", "user", "secret"); sink.ready()
            // Readiness requires a matching successful login: the duplicate ready
            // and the ready after an unsuccessed re-authenticate must not emit.
            val events = params(capture.capturedFrames())
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "login_succeeded" })
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "client_ready" })
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"relogin"}""")
            sink.signalingFrame("""{"id":"relogin","result":{"message":"logged in"}}""", false)
            sink.ready()
            val refreshed = params(capture.capturedFrames())
            assertEquals(2, refreshed.count { it["name"]!!.jsonPrimitive.content == "client_ready" })
            val latestTimings = refreshed.last { it["name"]!!.jsonPrimitive.content == "session_timings" }["payload"]!!.jsonObject
            assertTrue(latestTimings["login_ms"]!!.jsonPrimitive.double >= 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `push observations preserve origin and original receipt time without active call inference`() = runBlocking {
        val client = client("push-facts"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "unrelated-call", false, false, true, options)
            val callId = java.util.UUID.randomUUID(); val originId = java.util.UUID.randomUUID()
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                originId = originId, observedAtEpochMs = 1000, observedAtMonotonicMs = 27))
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                originId = originId, observedAtEpochMs = 2000, observedAtMonotonicMs = 1027))
            val answer = CallReportV2PushEvent(CallReportV2PushEvent.Fact.NOTIFICATION_ACTION, callId,
                action = CallReportV2PushEvent.Action.ANSWER)
            sink.pushEvent(answer)
            sink.pushEvent(answer.copy(observedAtEpochMs = answer.observedAtEpochMs + 1))
            sink.pushEvent(answer.copy(action = CallReportV2PushEvent.Action.REJECT,
                originId = CallReportV2PushEvent.originFor(answer.fact, callId, CallReportV2PushEvent.Action.REJECT)))
            val event = params(capture.capturedFrames()).first { it["name"]!!.jsonPrimitive.content == "logs" }
            val details = event["payload"]!!.jsonObject["details"]!!.jsonObject
            assertEquals("push_received", details["fact"]!!.jsonPrimitive.content)
            assertEquals(callId.toString(), details["call_id"]!!.jsonPrimitive.content)
            assertEquals(originId.toString(), details["origin_id"]!!.jsonPrimitive.content)
            assertEquals(1000, details["observed_at_epoch_ms"]!!.jsonPrimitive.int)
            assertFalse(event["ids"].toString().contains("unrelated-call"))
            val logs = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(3, logs.size) // One receipt, one answer, one distinct reject.
            assertEquals("android_elapsed_realtime", details["clock_domain"]!!.jsonPrimitive.content)
            assertEquals(answer.originId, CallReportV2PushEvent(answer.fact, callId, answer.action).originId)
        } finally { capture.shutdown() }
    }
    @Test fun `push attach failures report error severity while milestones stay info`() = runBlocking {
        val client = client("push-severity"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val callId = java.util.UUID.randomUUID()
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                observedAtEpochMs = 1_000, observedAtMonotonicMs = 10))
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_ATTACH_STARTED, callId,
                originId = CallReportV2PushEvent.originFor(CallReportV2PushEvent.Fact.PUSH_ATTACH_STARTED, callId),
                observedAtEpochMs = 1_100, observedAtMonotonicMs = 20))
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_ATTACH_FAILED, callId,
                reason = CallReportV2PushEvent.Reason.INVITE_TIMEOUT,
                originId = CallReportV2PushEvent.originFor(CallReportV2PushEvent.Fact.PUSH_ATTACH_FAILED, callId),
                observedAtEpochMs = 1_200, observedAtMonotonicMs = 30))
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_ATTACH_FAILED, callId,
                reason = CallReportV2PushEvent.Reason.SERVER_ERROR,
                originId = CallReportV2PushEvent.originFor(CallReportV2PushEvent.Fact.PUSH_ATTACH_FAILED, callId,
                    deliveryId = "rpc-1"),
                observedAtEpochMs = 1_300, observedAtMonotonicMs = 40))
            val logs = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(4, logs.size)
            assertEquals(listOf("info", "info", "error", "error"), logs.map {
                it["payload"]!!.jsonObject["level"]!!.jsonPrimitive.content
            })
            logs.take(2).forEach { event ->
                val details = event["payload"]!!.jsonObject["details"]!!.jsonObject
                assertEquals("connection", event["payload"]!!.jsonObject["category"]!!.jsonPrimitive.content)
                assertFalse(details.containsKey("message_kind"))
            }
        } finally { capture.shutdown() }
    }
    @Test fun `cleanup push receipts carry message kind without colliding with incoming receipts`() = runBlocking {
        val client = client("push-cleanup"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val callId = java.util.UUID.randomUUID()
            val incoming = CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                originId = CallReportV2PushEvent.originFor(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                    deliveryId = "msg-1"),
                observedAtEpochMs = 2_000, observedAtMonotonicMs = 50)
            val cleanup = CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                messageKind = CallReportV2PushEvent.MessageKind.MISSED_CALL,
                originId = CallReportV2PushEvent.originFor(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                    deliveryId = "msg-1",
                    messageKind = CallReportV2PushEvent.MessageKind.MISSED_CALL),
                observedAtEpochMs = 2_500, observedAtMonotonicMs = 60)
            assertNotEquals(incoming.originId, cleanup.originId)
            sink.pushEvent(incoming)
            sink.pushEvent(cleanup)
            val logs = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(2, logs.size)
            val cleanupDetails = logs.last()["payload"]!!.jsonObject["details"]!!.jsonObject
            assertEquals("missed_call", cleanupDetails["message_kind"]!!.jsonPrimitive.content)
            assertEquals("push_received", cleanupDetails["fact"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `untokenized errors and warnings fan out to live calls like JS active call stamping`() = runBlocking {
        val client = client("errors-instance"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val first = V2CaptureToken(); val second = V2CaptureToken()
            sink.started(first, "first", false, false, true, options)
            sink.started(second, "second", true, false, true, options)
            sink.error(com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry.get(40001)!!, first)
            sink.error(com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry.get(46001)!!, null)
            sink.warning(com.telnyx.webrtc.sdk.model.TelnyxWarningRegistry.get(33001)!!, second)
            sink.warning(com.telnyx.webrtc.sdk.model.TelnyxWarningRegistry.get(34001)!!, null)
            val events = params(capture.capturedFrames())
            val errors = events.filter { it["name"]!!.jsonPrimitive.content == "error" }
            assertEquals(3, errors.size)
            assertEquals("first", errors[0]["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("call", errors[0]["payload"]!!.jsonObject["stage"]!!.jsonPrimitive.content)
            assertEquals("40001", errors[0]["payload"]!!.jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
            // The session error raised while both calls are live lands in both call reports.
            assertEquals(setOf("first", "second"), errors.drop(1).map { it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content }.toSet())
            errors.drop(1).forEach { assertEquals("login", it["payload"]!!.jsonObject["stage"]!!.jsonPrimitive.content) }
            val warnings = events.filter { it["name"]!!.jsonPrimitive.content == "call_warning" }
            assertEquals(listOf("second", "first", "second"), warnings.map { it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content })
            assertTrue(events.none { it["name"]!!.jsonPrimitive.content == "logs" })
        } finally { capture.shutdown() }
    }
    @Test fun `replaced call tokens cannot report errors into a replacement lease`() = runBlocking {
        val client = client("replacement-instance"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val old = V2CaptureToken(); val current = V2CaptureToken()
            sink.started(old, "same", false, false, true, options)
            sink.started(current, "same", false, true, true, options)
            sink.error(com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry.get(40001)!!, old)
            sink.warning(com.telnyx.webrtc.sdk.model.TelnyxWarningRegistry.get(33001)!!, old)
            sink.error(com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry.get(40002)!!, current)
            val errors = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "error" }
            assertEquals(1, errors.size)
            assertEquals("40002", errors.single()["payload"]!!.jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `session socket and network facts during a call carry the active call id`() = runBlocking {
        val client = client("in-call-session-facts"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.network("WIFI", true)
            sink.started(token, "live-call", true, false, true, options)
            sink.socketStarting("wss://rtc.telnyx.com", null, null)
            sink.socketOpened("wss://rtc.telnyx.com", "wss://rtc.telnyx.com", null, null)
            sink.socketClosed(1006, "Software caused connection abort", failed = true)
            sink.error(com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry.get(45002)!!, null)
            sink.network("NONE", false)
            sink.socketStarting("wss://rtc.telnyx.com", null, null)
            sink.socketFailed("Unable to resolve host", willRetry = true)
            sink.error(com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry.get(48001)!!, null)
            sink.network("WIFI", true)
            val events = params(capture.capturedFrames())
            fun callIdOf(e: JsonObject) = e["ids"]!!.jsonObject["call_id"]?.jsonPrimitive?.content
            val network = events.filter { it["name"]!!.jsonPrimitive.content == "network_changed" }
            assertEquals(listOf(null, "live-call", "live-call"), network.map(::callIdOf))
            assertEquals(listOf("initial", "offline", "online"),
                network.map { it["payload"]!!.jsonObject["extra"]!!.jsonObject["trigger"]!!.jsonPrimitive.content })
            assertEquals("none", network[1]["payload"]!!.jsonObject["network_type"]!!.jsonPrimitive.content)
            assertFalse(network[1]["payload"]!!.jsonObject["online"]!!.jsonPrimitive.boolean)
            listOf("socket_closed", "socket_failed").forEach { name ->
                assertEquals(name, "live-call", callIdOf(events.single { it["name"]!!.jsonPrimitive.content == name }))
            }
            val errors = events.filter { it["name"]!!.jsonPrimitive.content == "error" }
            assertEquals(listOf("45002", "48001"), errors.map { it["payload"]!!.jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content })
            errors.forEach { assertEquals("live-call", callIdOf(it)) }
        } finally { capture.shutdown() }
    }
    @Test fun `network callbacks deduplicate without inventing radio estimates`() = runBlocking {
        val client = client("network-instance"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.network("WIFI", true); sink.network("WIFI", true)
            sink.network("WIFI", false); sink.network("CELLULAR", true)
            val events = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "network_changed" }
            assertEquals(3, events.size)
            val payloads = events.map { it["payload"]!!.jsonObject }
            assertTrue(payloads.first()["initial"]!!.jsonPrimitive.boolean)
            assertFalse(payloads[1]["initial"]!!.jsonPrimitive.boolean)
            assertEquals("wifi", payloads[1]["network_type"]!!.jsonPrimitive.content)
            assertFalse(payloads[1]["online"]!!.jsonPrimitive.boolean)
            assertTrue(payloads.none { it.containsKey("effective_type") || it.containsKey("downlink_mbps") })
        } finally { capture.shutdown() }
    }
    @Test fun `sdk creation and observed app lifecycle retain instance and sequence`() = runBlocking {
        val client = client("lifecycle-instance")
        val capture = AndroidV2Capture(client)
        try {
            client.callReportV2!!.appState(false)
            client.callReportV2!!.appState(true)
            val events = params(capture.capturedFrames())
            assertEquals(listOf("sdk_created", "app_state_changed", "app_state_changed"),
                events.map { it["name"]!!.jsonPrimitive.content })
            assertEquals("foreground", events[1]["payload"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertEquals("background", events[2]["payload"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertTrue(events.all { it["ids"]!!.jsonObject["sdk_instance_id"]!!.jsonPrimitive.content == "lifecycle-instance" })
        } finally { capture.shutdown() }
    }
    private fun mediaReport(pairId: String = "pair-a", dtls: String = "connected", localAddress: String = "10.0.0.20"): RTCStatsReport {
        fun row(id: String, type: String, members: Map<String, Any>): RTCStats = mockk<RTCStats>().also {
            every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
        }
        val rows = listOf(
            row("transport", "transport", mapOf("selectedCandidatePairId" to pairId, "dtlsState" to dtls)),
            row(pairId, "candidate-pair", mapOf("localCandidateId" to "local", "remoteCandidateId" to "remote")),
            row("local", "local-candidate", mapOf("candidateType" to "relay", "protocol" to "udp", "relayProtocol" to "udp",
                "networkType" to "ethernet", "foundation" to "3412957284", "priority" to 41885695,
                "address" to localAddress, "port" to 57816, "url" to "turn:user:secret@turn.telnyx.com:3478?transport=udp")),
            row("remote", "remote-candidate", mapOf("candidateType" to "relay", "protocol" to "udp",
                "foundation" to "7f2a1b", "priority" to 41885694, "address" to "203.0.113.9", "port" to 17314)),
            row("codec", "codec", mapOf("mimeType" to "audio/opus", "clockRate" to 48000, "channels" to 2, "payloadType" to 111)),
            row("audio", "inbound-rtp", mapOf("kind" to "audio", "codecId" to "codec", "packetsReceived" to 5)))
        return mockk<RTCStatsReport>().also { every { it.statsMap } returns rows.associateBy { row -> row.id } }
    }
    @Test fun `gateway outcomes match only existing checks and close once`() = runBlocking {
        val client = client("gateway"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.gatewayCheckResult("unsolicited", "REGED")
            sink.gatewayCheckStarted("check"); sink.gatewayCheckResult("check", "REGED"); sink.gatewayCheckFailed("check", "late", true)
            sink.gatewayCheckStarted("failed"); sink.gatewayCheckFailed("failed", "write rejected", false)
            val events = params(capture.capturedFrames())
            assertEquals(2, events.count { it["name"]!!.jsonPrimitive.content == "gateway_check_started" })
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "gateway_check_succeeded" })
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "gateway_check_failed" })
        } finally { capture.shutdown() }
    }
    @Test fun `construction records actual finish or safely detaches on failure`() = runBlocking {
        val client = client("construction"); val capture = AndroidV2Capture(client, constructing = true)
        try {
            client.callReportV2!!.creationFinished(12)
            assertEquals(listOf("sdk_creation_started", "sdk_created"), params(capture.capturedFrames()).map { it["name"]!!.jsonPrimitive.content })
            val sink = client.callReportV2!!
            sink.creationFailed("IllegalStateException")
            kotlinx.coroutines.withTimeout(3000) { while (sink.isActive()) kotlinx.coroutines.delay(10) }
            assertNull(client.callReportV2)
        } finally { capture.shutdown() }
    }

    @Test fun `provider identities bind only to explicit live token and never enter metrics`() = runBlocking {
        val client = client("ids"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val first = V2CaptureToken(); val second = V2CaptureToken()
            sink.started(first, "first", false, false, true, options); sink.started(second, "second", false, false, true, options)
            sink.providerIds(first, "confirmed-leg", "confirmed-session")
            sink.state(first, CallState.ACTIVE); sink.state(second, CallState.ACTIVE)
            val states = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_state" }
            assertEquals("confirmed-leg", states.first()["ids"]!!.jsonObject["telnyx_leg_id"]!!.jsonPrimitive.content)
            assertFalse(states.last()["ids"]!!.jsonObject.containsKey("telnyx_leg_id"))
        } finally { capture.shutdown() }
    }
    @Test fun `nominated succeeded pair supports native reports lacking transport selection`() {
        val rows = mediaReport().statsMap.toMutableMap()
        rows.remove("transport")
        val pair = mockk<RTCStats>()
        every { pair.id } returns "pair-a"; every { pair.type } returns "candidate-pair"
        every { pair.members } returns mapOf("nominated" to true, "state" to "succeeded", "localCandidateId" to "local", "remoteCandidateId" to "remote")
        rows["pair-a"] = pair
        val report = mockk<RTCStatsReport>(); every { report.statsMap } returns rows
        val media = V2NativeMedia.snapshot(report)
        assertNotNull(media.local_candidate); assertNotNull(media.remote_candidate)
    }

    @Test fun `media-playout rows contribute playout metrics regardless of kind`() = runBlocking {
        fun row(id: String, type: String, members: Map<String, Any>): RTCStats = mockk<RTCStats>().also {
            every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
        }
        val report = mockk<RTCStatsReport>().also {
            every { it.statsMap } returns mapOf(
                "playout" to row("playout", "media-playout", mapOf(
                    "kind" to "video", "totalSamplesCount" to 4800.0,
                    "synthesizedSamplesDuration" to 0.5, "synthesizedSamplesEvents" to 2.0,
                    "totalPlayoutDelay" to 0.6)),
                "video-in" to row("video-in", "inbound-rtp", mapOf("kind" to "video", "packetsReceived" to 9.0)))
        }
        val client = client("playout-metrics"); val capture = AndroidV2Capture(client, clock = SteppingClock(3_000))
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "playout-metrics-call", false, false, true, options)
            sink.signaling(1, "voice-playout", "session-playout")
            sink.stats(token, report)
            val payload = params(capture.capturedFrames()).single {
                it["name"]!!.jsonPrimitive.content == "call_metrics"
            }["payload"]!!.jsonObject
            assertEquals(4800.0, payload["played_samples"]!!.jsonPrimitive.double, 0.0)
            assertEquals(500.0, payload["synthesized_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(2.0, payload["extra"]!!.jsonObject["synthesized_events"]!!.jsonPrimitive.double, 0.0)
            assertEquals(0.1, payload["playout_delay_ms"]!!.jsonPrimitive.double, 0.001)
            assertFalse(payload.containsKey("in_packets"))
            assertFalse(payload.containsKey("in_lost"))
        } finally { capture.shutdown() }
    }

}
