@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.LogCategory
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.LogEntryLevel
import com.telnyx.webrtc.mobile.shared.observability.core.v2.V2Clock
import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** W37 (JS parity groups 5, 6 and 11): session fan-out, socket detail, app state and log categories. */
class AndroidV2CaptureSessionFanoutTest {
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
        override fun wallTimestamp() = "2026-12-10T00:00:00.000Z"
    }
    private val options = V2CaptureOptions(false, false, false, 2, 5)
    private fun params(frames: List<String>) = frames.map {
        Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject
    }
    private fun List<JsonObject>.named(name: String) = filter { it["name"]!!.jsonPrimitive.content == name }
    private fun JsonObject.callId() = (this["ids"]!!.jsonObject["call_id"] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.payload() = this["payload"]!!.jsonObject
    private fun JsonObject.extra() = payload()["extra"]!!.jsonObject

    @Test fun `session facts during a live call go out once per live call`() = runBlocking {
        val client = client("fanout"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            sink.started(V2CaptureToken(), "a", false, false, true, options)
            sink.started(V2CaptureToken(), "b", true, false, true, options)
            sink.network("WIFI", true)
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            sink.authenticate("credential", "user", "secret")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"l1"}""")
            sink.signalingFrame("""{"id":"l1","result":{"message":"logged in"}}""", false)
            sink.signalingFrame("""{"id":"g","result":{"params":{"state":"REGED"}}}""", false)
            sink.ready()
            sink.gateway("REGED")
            sink.appState(true)
            sink.log("info", "Socket reconnect scheduled")
            val events = params(capture.capturedFrames())
            for (name in listOf("network_changed", "socket_connect_started", "socket_connected", "login_started",
                    "login_succeeded", "client_ready", "session_timings", "gateway_state", "app_state_changed", "logs")) {
                val stamped = events.named(name).mapNotNull { it.callId() }
                assertEquals(name, listOf("a", "b"), stamped.takeLast(2).sorted())
            }
            // Before any call the same facts stay unstamped.
            assertNull(events.named("socket_connect_started").first().callId())
        } finally { capture.shutdown() }
    }

    @Test fun `socket lifecycle carries attempts, traffic and transport state`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("socket"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            sink.network("WIFI", true, 25_000)
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 1_200
            sink.socketFailed("SocketTimeoutException", true)
            sink.socketClosed(null, null, failed = true, willReconnect = true, wasClean = false, bufferedBytes = 0)
            clock.nowMs = 2_000
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            clock.nowMs = 2_100
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            sink.signalingFrame("""{"method":"telnyx_rtc.ping","id":"p1"}""", true)
            clock.nowMs = 2_300
            sink.signalingFrame("""{"id":"p1","result":{}}""", false)
            sink.signalingFrame("""{"method":"telnyx_rtc.gatewayState","id":"g1"}""", true)
            clock.nowMs = 2_600
            sink.socketClosed(1001, "going away", failed = false, willReconnect = true, wasClean = true, bufferedBytes = 12)
            val events = params(capture.capturedFrames())
            val network = events.named("network_changed").single().payload()
            assertEquals(25.0, network["downlink_mbps"]!!.jsonPrimitive.double, 0.0)
            assertEquals("wifi", network["extra"]!!.jsonObject["connection_type"]!!.jsonPrimitive.content)
            val started = events.named("socket_connect_started")
            assertEquals(listOf(1.0, 2.0), started.map { it.extra()["attempt"]!!.jsonPrimitive.double })
            assertTrue(started.all { it.extra()["online"]!!.jsonPrimitive.boolean })
            assertEquals(2.0, events.named("socket_connected").single().extra()["attempt"]!!.jsonPrimitive.double, 0.0)
            val failed = events.named("socket_failed").single().payload()
            assertEquals(1006.0, failed["close_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, failed["attempt"]!!.jsonPrimitive.double, 0.0)
            assertTrue(failed["will_retry"]!!.jsonPrimitive.boolean)
            assertEquals("WEBSOCKET_CONNECTION_FAILED", failed["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
            assertEquals(200.0, failed["extra"]!!.jsonObject["elapsed_ms"]!!.jsonPrimitive.double, 0.0)
            assertFalse(failed["extra"]!!.jsonObject["was_clean"]!!.jsonPrimitive.boolean)
            // The never-opened attempt is socket_failed only, never also socket_closed.
            val closed = events.named("socket_closed").single().extra()
            assertTrue(closed["was_clean"]!!.jsonPrimitive.boolean)
            assertEquals(2.0, closed["frames_sent"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, closed["frames_received"]!!.jsonPrimitive.double, 0.0)
            assertEquals(300.0, closed["since_last_received_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(300.0, closed["since_last_sent_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(12.0, closed["buffered_amount"]!!.jsonPrimitive.double, 0.0)
            assertTrue(closed["online"]!!.jsonPrimitive.boolean)
        } finally { capture.shutdown() }
    }

    @Test fun `login failure reports attempt and duration`() = runBlocking {
        val clock = SteppingClock(5_000)
        val client = client("login-failed"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            sink.authenticate("credential", "user", "wrong")
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.login","id":"bad"}""")
            clock.nowMs = 5_250
            sink.rpcFailed("bad", -32001, "Authentication Required", false)
            val failed = params(capture.capturedFrames()).named("login_failed").single().payload()
            assertEquals("-32001", failed["error"]!!.jsonObject["server_code"]!!.jsonPrimitive.content)
            assertEquals(1.0, failed["extra"]!!.jsonObject["attempt"]!!.jsonPrimitive.double, 0.0)
            assertEquals(250.0, failed["extra"]!!.jsonObject["duration_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }

    @Test fun `foreground baseline is silent and transitions carry the previous state`() = runBlocking {
        val client = client("app-state"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.appStateSeed(false)
            sink.appState(false) // ON_START replayed by addObserver: not a change
            sink.appState(true)
            sink.appState(false)
            val changes = params(capture.capturedFrames()).named("app_state_changed").map { it.payload() }
            assertEquals(listOf("background", "foreground"), changes.map { it["state"]!!.jsonPrimitive.content })
            assertEquals(listOf("foreground", "background"), changes.map { it["previous_state"]!!.jsonPrimitive.content })
        } finally { capture.shutdown() }
    }

    @Test fun `inbound call rings, answers and carries state timing and peer extras`() = runBlocking {
        val clock = SteppingClock(10_000)
        val client = client("inbound"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "in-1", true, false, true, options)
            sink.state(token, com.telnyx.webrtc.sdk.model.CallState.CONNECTING) // native, before answer: no requesting
            clock.nowMs = 13_000
            sink.timing(token, "answer_called_ms")
            sink.peerState(token, "signaling_state", "HAVE_REMOTE_OFFER")
            sink.iceConnectionState(token, "CONNECTED")
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            sink.state(token, com.telnyx.webrtc.sdk.model.CallState.CONNECTING)
            clock.nowMs = 13_400
            sink.state(token, com.telnyx.webrtc.sdk.model.CallState.ACTIVE)
            val states = params(capture.capturedFrames()).named("call_state").map { it.payload() }
            assertEquals(listOf("new>new", "new>ringing", "ringing>answering", "answering>active"),
                states.map { "${it["previous_state"]!!.jsonPrimitive.content}>${it["state"]!!.jsonPrimitive.content}" })
            val active = states.last()["extra"]!!.jsonObject
            assertEquals(3_400.0, active["since_call_started_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(400.0, active["since_previous_state_ms"]!!.jsonPrimitive.double, 0.0)
            val peer = active["peer"]!!.jsonObject
            assertEquals("have-remote-offer", peer["signaling_state"]!!.jsonPrimitive.content)
            assertEquals("connected", peer["ice_connection_state"]!!.jsonPrimitive.content)
            assertEquals("connected", peer["connection_state"]!!.jsonPrimitive.content)
            assertFalse(states.first()["extra"]!!.jsonObject.containsKey("since_previous_state_ms"))
        } finally { capture.shutdown() }
    }

    @Test fun `log lines are categorized like the JS SDK`() {
        fun cat(level: LogEntryLevel, message: String) = V2LogCategories.categorize(level, message)
        assertEquals(LogCategory.ICE_CANDIDATE_ERROR, cat(LogEntryLevel.ERROR, "ICE candidate error 701"))
        assertEquals(LogCategory.ERROR, cat(LogEntryLevel.ERROR, "anything"))
        assertEquals(LogCategory.WARNING, cat(LogEntryLevel.WARN, "call quality"))
        assertEquals(LogCategory.ICE, cat(LogEntryLevel.DEBUG, "onIceCandidate: candidate:1 udp"))
        assertEquals(LogCategory.CALL, cat(LogEntryLevel.INFO, "Sending bye for call"))
        assertEquals(LogCategory.MEDIA, cat(LogEntryLevel.INFO, "answer with audio track"))
        assertEquals(LogCategory.CONNECTION, cat(LogEntryLevel.INFO, "Socket is closed: 1000"))
        assertEquals(LogCategory.GENERAL, cat(LogEntryLevel.INFO, "hello"))
    }
}
