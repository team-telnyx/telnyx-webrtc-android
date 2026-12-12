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

    @Test fun `a server close frame is the socket end and the teardown close is not a second one`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("server-close"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.telnyx.com:14938")
            sink.socketOpened("wss://rtc.telnyx.com:14938")
            clock.nowMs = 2_340
            // TxSocket.onClosing (PROD 4014 gateway_down), then onDisconnect -> destroy() client close.
            sink.socketClosed(4014, "gateway_down", failed = false, willReconnect = true, wasClean = true, bufferedBytes = 0)
            sink.socketClosed(1000, "client_disconnect", failed = false, byClient = true, willReconnect = true, bufferedBytes = 0)
            val closed = params(capture.capturedFrames()).named("socket_closed").single().payload()
            assertEquals(4014.0, closed["close_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals("gateway_down", closed["reason"]!!.jsonPrimitive.content)
            assertEquals("server", closed["closed_by"]!!.jsonPrimitive.content)
            assertEquals(1340.0, closed["open_duration_ms"]!!.jsonPrimitive.double, 0.0)
            assertTrue(closed["will_reconnect"]!!.jsonPrimitive.boolean)
            assertTrue(closed["extra"]!!.jsonObject["was_clean"]!!.jsonPrimitive.boolean)
        } finally { capture.shutdown() }
    }

    @Test fun `log levels stay within the JS vocabulary and trace maps to debug`() = runBlocking {
        val client = client("log-levels"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.log("trace", "verbose sdk line")
            sink.log("TRACE", "upper verbose line")
            sink.log("info", "info line")
            sink.log("warn", "warn line")
            sink.log("error", "error line")
            sink.log("debug", "debug line")
            val levels = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content == "logs" }
                .map { it.payload()["level"]!!.jsonPrimitive.content }
            assertEquals(listOf("debug", "debug", "info", "warn", "error", "debug"), levels)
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

    @Test fun `call timings carry gathering complete and the JS telemetry extras`() = runBlocking {
        val clock = SteppingClock(20_000)
        val client = client("timings"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "t-1", false, false, true, options)
            clock.nowMs = 20_300; sink.iceConnectionState(token, "CHECKING")
            clock.nowMs = 20_350; sink.peerState(token, "peer_connection_state", "CONNECTING")
            clock.nowMs = 20_500; sink.peerState(token, "ice_gathering_state", "COMPLETE")
            clock.nowMs = 20_900
            sink.state(token, com.telnyx.webrtc.sdk.model.CallState.DONE(null)); sink.peerClosing(token, null)
            val timings = params(capture.capturedFrames()).named("call_timings").single().payload()
            assertEquals(500.0, timings["all_ice_candidates_gathered_ms"]!!.jsonPrimitive.double, 0.0)
            val extra = timings["extra"]!!.jsonObject
            assertEquals(300.0, extra["ice_checking_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(350.0, extra["peer_connecting_ms"]!!.jsonPrimitive.double, 0.0)
            assertFalse(timings.containsKey("ice_checking_ms"))
        } finally { capture.shutdown() }
    }

    @Test fun `call ended carries the JS peer, candidate and sip call id extras`() = runBlocking {
        val client = client("ended"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "e-1", false, false, true, options)
            sink.peerState(token, "signaling_state", "STABLE")
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            sink.candidate(token, "candidate:1 1 udp 2122260223 192.168.1.2 54321 typ host generation 0", false, "u1", true, null, null)
            sink.candidate(token, "candidate:2 1 udp 1686052607 85.1.2.3 54321 typ srflx raddr 192.168.1.2 rport 54321 generation 0", false, "u1", true, null, null)
            sink.candidate(token, "candidate:3 1 udp 2122260223 10.0.0.9 40000 typ host generation 0", true, "r1", null, null, null)
            sink.termination(token, local = false, sipCallId = "abc123@sip.telnyx.com")
            sink.state(token, com.telnyx.webrtc.sdk.model.CallState.DONE(null))
            sink.peerState(token, "peer_connection_state", "CLOSED") // after hangup: not in extra.peer
            sink.peerClosing(token, null)
            val extra = params(capture.capturedFrames()).named("call_ended").single().extra()
            assertEquals("abc123@sip.telnyx.com", extra["sip_call_id"]!!.jsonPrimitive.content)
            assertEquals(1.0, extra["peer_connections"]!!.jsonPrimitive.double, 0.0)
            assertEquals(0.0, extra["ice_restarts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(2.0, extra["local_candidates"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, extra["remote_candidates"]!!.jsonPrimitive.double, 0.0)
            assertEquals(0.0, extra["stats_failures"]!!.jsonPrimitive.double, 0.0)
            assertFalse(extra["final_stats"]!!.jsonPrimitive.boolean)
            val peer = extra["peer"]!!.jsonObject
            assertEquals("stable", peer["signaling_state"]!!.jsonPrimitive.content)
            assertEquals("connected", peer["connection_state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `sdk warnings carry the JS name, sdk name, message and event fields`() = runBlocking {
        val client = client("warnings"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "w-1", false, false, true, options)
            sink.warning(com.telnyx.webrtc.sdk.model.TelnyxWarningRegistry.get(36003)!!, token,
                extra = mapOf("reason" to "probe_timeout", "source" to "probe"))
            sink.warning(com.telnyx.webrtc.sdk.model.TelnyxWarningRegistry.get(33002)!!, token)
            val warnings = params(capture.capturedFrames()).named("call_warning").map { it.payload() }
            val signaling = warnings.single { it["code"]!!.jsonPrimitive.double == 36003.0 }
            assertEquals("signaling_recovery_required", signaling["name"]!!.jsonPrimitive.content)
            val extra = signaling["extra"]!!.jsonObject
            assertEquals("SIGNALING_RECOVERY_REQUIRED", extra["sdk_name"]!!.jsonPrimitive.content)
            assertEquals("Signaling recovery required", extra["message"]!!.jsonPrimitive.content)
            assertEquals("probe_timeout", extra["reason"]!!.jsonPrimitive.content)
            assertEquals("probe", extra["source"]!!.jsonPrimitive.content)
            val gathering = warnings.single { it["code"]!!.jsonPrimitive.double == 33002.0 }
            assertEquals("ice_gathering_timeout", gathering["name"]!!.jsonPrimitive.content)
            assertEquals(setOf("sdk_name", "message"), gathering["extra"]!!.jsonObject.keys)
        } finally { capture.shutdown() }
    }

    @Test fun `call ended keeps the reducer's extended totals under extra totals`() = runBlocking {
        val client = client("totals"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            val inbound = mockk<com.telnyx.webrtc.lib.RTCStats>().also {
                every { it.id } returns "in"; every { it.type } returns "inbound-rtp"
                every { it.members } returns mapOf("kind" to "audio", "packetsReceived" to 50.0,
                    "headerBytesReceived" to 600.0, "insertedSamplesForDeceleration" to 7.0)
            }
            val report = mockk<com.telnyx.webrtc.lib.RTCStatsReport>().also { every { it.statsMap } returns mapOf("in" to inbound) }
            sink.state(token, com.telnyx.webrtc.sdk.model.CallState.DONE(null))
            sink.peerClosing(token, report)
            val ended = params(capture.capturedFrames()).named("call_ended").single().payload()
            assertEquals(50.0, ended["totals"]!!.jsonObject["in_packets"]!!.jsonPrimitive.double, 0.0)
            val extended = ended["extra"]!!.jsonObject["totals"]!!.jsonObject
            assertEquals(600.0, extended["in_header_bytes"]!!.jsonPrimitive.double, 0.0)
            assertEquals(7.0, extended["in_inserted_samples"]!!.jsonPrimitive.double, 0.0)
            assertFalse(ended["totals"]!!.jsonObject.containsKey("in_header_bytes"))
        } finally { capture.shutdown() }
    }

    @Test fun `RTP parameters travel on the codec area once a codec is known`() = runBlocking {
        val client = client("codec-area"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            val rtp = buildJsonObject {
                put("peer", buildJsonObject { put("signaling_state", "stable") })
                put("send_parameters", buildJsonObject { put("rtcp_reduced_size", false) })
                put("mid", "0")
            }
            sink.peerMedia(token, V2PeerMedia(true, null, rtp))
            assertTrue(params(capture.capturedFrames()).named("call_media_changed").map { it.payload() }.none { (it["extra"] as? JsonObject)?.containsKey("send_parameters") == true })
            val inbound = mockk<com.telnyx.webrtc.lib.RTCStats>().also {
                every { it.id } returns "in"; every { it.type } returns "inbound-rtp"
                every { it.members } returns mapOf("kind" to "audio", "packetsReceived" to 5.0, "codecId" to "c")
            }
            val codec = mockk<com.telnyx.webrtc.lib.RTCStats>().also {
                every { it.id } returns "c"; every { it.type } returns "codec"
                every { it.members } returns mapOf("mimeType" to "audio/opus", "clockRate" to 48000L, "payloadType" to 111L)
            }
            val report = mockk<com.telnyx.webrtc.lib.RTCStatsReport>().also {
                every { it.statsMap } returns mapOf("in" to inbound, "c" to codec)
            }
            sink.stats(token, report)
            sink.stats(token, report)
            val codecArea = params(capture.capturedFrames()).named("call_media_changed").map { it.payload() }.filter { (it["extra"] as? JsonObject)?.containsKey("send_parameters") == true }
            assertEquals(1, codecArea.size)
            assertEquals(listOf("codec"), codecArea.single()["changed"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("audio/opus", codecArea.single()["codec_in"]!!.jsonObject["mime_type"]!!.jsonPrimitive.content)
            assertEquals("0", codecArea.single()["extra"]!!.jsonObject["mid"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `peer configuration carries ice servers without credentials and the rtcp mux policy`() = runBlocking {
        val client = client("peer-config"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            sink.peerConfiguration(token, V2PeerConfiguration(false, 0, 2,
                listOf("turn:user:secret@turn.example.com:3478?transport=tcp" to true, "stun:stun.example.com:3478" to false),
                "require"))
            // #9: the configuration snapshot is never emitted alone; it rides the typed event.
            assertEquals(0, params(capture.capturedFrames()).named("call_media_changed").size)
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            val config = params(capture.capturedFrames()).named("call_media_changed").single()
                .extra()["peer_configuration"]!!.jsonObject
            assertEquals("require", config["rtcp_mux_policy"]!!.jsonPrimitive.content)
            val servers = config["ice_servers"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf(true, false), servers.map { it["has_credential"]!!.jsonPrimitive.boolean })
            assertFalse(servers.any { "secret" in it["url"]!!.jsonPrimitive.content })
        } finally { capture.shutdown() }
    }

    @Test fun `ice candidates carry the JS generation and network attributes in extra`() {
        val candidate = V2NativeMedia.candidate(
            "candidate:1 1 udp 2122260223 10.0.0.1 5000 typ host generation 2 ufrag ab network-id 3 network-cost 10",
            false, 1)!!
        val extra = candidate.extra!!
        assertEquals(2L, extra["candidate_generation"]!!.jsonPrimitive.long)
        assertEquals(3L, extra["network_id"]!!.jsonPrimitive.long)
        assertEquals(10L, extra["network_cost"]!!.jsonPrimitive.long)
        assertNull(V2NativeMedia.candidate("candidate:1 1 udp 2122260223 10.0.0.1 5000 typ host", false, 1)!!.extra)
    }

    @Test fun `audio area carries mute, direction and applied input settings apart from the peer area`() = runBlocking {
        val client = client("audio-area"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            val extra = buildJsonObject {
                put("peer", buildJsonObject { put("signaling_state", "stable") })
                put("transceiver_direction", "sendrecv"); put("transceiver_current_direction", "sendrecv")
                put("native_input_track", buildJsonObject { put("enabled", true); put("ready_state", "live") })
            }
            val settings = com.telnyx.webrtc.mobile.shared.observability.contract.v2.AudioInputSettings(
                auto_gain_control = true, echo_cancellation = true, noise_suppression = false)
            sink.peerMedia(token, V2PeerMedia(true, null, extra, settings))
            sink.peerMedia(token, V2PeerMedia(true, null, extra, settings))
            sink.nativeFact(V2NativeFact.MicrophoneMuteSet(true), token)
            sink.peerState(token, "peer_connection_state", "CONNECTING")
            val media = params(capture.capturedFrames()).named("call_media_changed").map { it.payload() }
            val audio = media.filter { it["changed"]!!.jsonArray.any { c -> c.jsonPrimitive.content == "sending" } }
            assertEquals(2, audio.size)
            assertEquals(false, audio[0]["muted"]!!.jsonPrimitive.boolean)
            assertEquals(true, audio[1]["muted"]!!.jsonPrimitive.boolean)
            assertEquals("sendrecv", audio[0]["direction"]!!.jsonPrimitive.content)
            assertEquals(false, audio[0]["input_settings"]!!.jsonObject["noise_suppression"]!!.jsonPrimitive.boolean)
            assertEquals("sendrecv", audio[0]["extra"]!!.jsonObject["requested_direction"]!!.jsonPrimitive.content)
            assertEquals("live", audio[0]["extra"]!!.jsonObject["input_ready_state"]!!.jsonPrimitive.content)
            assertFalse(audio[0]["extra"]!!.jsonObject.containsKey("peer"))
            // #9: the peer states snapshot never emits alone; its facts ride the typed event.
            val peer = media.filter { (it["extra"] as? JsonObject)?.containsKey("peer") == true }
            assertEquals(1, peer.size)
            assertEquals("stable", peer.single()["extra"]!!.jsonObject["peer"]!!.jsonObject["signaling_state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `peer state records carry the previous ice and connection states`() = runBlocking {
        val client = client("prev-states"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            sink.iceConnectionState(token, "CHECKING")
            sink.iceConnectionState(token, "CONNECTED")
            sink.peerState(token, "peer_connection_state", "CONNECTING")
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            val media = params(capture.capturedFrames()).named("call_media_changed").map { it.payload() }
            val ice = media.filter { it.containsKey("ice_state") }
            assertNull(ice[0]["previous_ice_state"])
            assertEquals("checking", ice[1]["previous_ice_state"]!!.jsonPrimitive.content)
            val connection = media.filter { it.containsKey("peer_connection_state") }
            assertEquals(listOf("connecting", "connected"), connection.map { it["peer_connection_state"]!!.jsonPrimitive.content })
            assertNull(connection[0]["previous_peer_connection_state"])
            assertEquals("connecting", connection[1]["previous_peer_connection_state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `devices in use at call start are announced as initial`() = runBlocking {
        val client = client("initial-devices"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.outputDevice(V2AudioDevice("speaker", "Speaker", false))
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            sink.inputTrack(token, true, muted = false)
            sink.inputTrack(token, true, muted = true)
            val frames = params(capture.capturedFrames())
            val output = frames.named("output_device_changed").filter { it.callId() == "x-1" }
            assertEquals(true, output.single().payload()["initial"]!!.jsonPrimitive.boolean)
            val input = frames.named("input_device_changed").map { it.payload() }
            assertEquals(2, input.size)
            assertEquals(true, input[0]["initial"]!!.jsonPrimitive.boolean)
            assertNull(input[1]["initial"])
        } finally { capture.shutdown() }
    }

    @Test fun `the new audio, peer and codec records encode as typed protobuf and round trip`() = runBlocking {
        val client = client("proto-0211"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, options)
            sink.iceConnectionState(token, "CHECKING")
            sink.iceConnectionState(token, "CONNECTED")
            sink.peerState(token, "peer_connection_state", "CONNECTING")
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            val extra = buildJsonObject {
                put("transceiver_current_direction", "sendrecv"); put("mid", "0")
                put("send_parameters", buildJsonObject { put("rtcp_reduced_size", false) })
                put("native_input_track", buildJsonObject { put("enabled", true); put("ready_state", "live") })
            }
            sink.peerMedia(token, V2PeerMedia(true, null, extra,
                com.telnyx.webrtc.mobile.shared.observability.contract.v2.AudioInputSettings(echo_cancellation = true)))
            val inbound = mockk<com.telnyx.webrtc.lib.RTCStats>().also {
                every { it.id } returns "in"; every { it.type } returns "inbound-rtp"
                every { it.members } returns mapOf("kind" to "audio", "packetsReceived" to 5.0, "codecId" to "c")
            }
            val codec = mockk<com.telnyx.webrtc.lib.RTCStats>().also {
                every { it.id } returns "c"; every { it.type } returns "codec"
                every { it.members } returns mapOf("mimeType" to "audio/opus", "clockRate" to 48000L, "payloadType" to 111L)
            }
            sink.stats(token, mockk<com.telnyx.webrtc.lib.RTCStatsReport>().also {
                every { it.statsMap } returns mapOf("in" to inbound, "c" to codec)
            })
            val hits = mutableSetOf<String>()
            params(capture.capturedFrames()).named("call_media_changed").forEach { frame ->
                val event = com.telnyx.webrtc.mobile.shared.observability.contract.v2.V2Json.codec.decodeFromJsonElement(
                    com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientEvent.serializer(), frame)
                val proto = com.telnyx.webrtc.mobile.shared.observability.proto.ClientEventProtoMapper.toProto(event)
                assertTrue("typed encode failed for ${frame.payload()}: $proto",
                    proto is com.telnyx.webrtc.mobile.shared.observability.proto.ProtoMappingResult.Mapped)
                val bytes = (proto as com.telnyx.webrtc.mobile.shared.observability.proto.ProtoMappingResult.Mapped).value.encode()
                val back = CallReportV2ProtobufTestSupport.telemetryNotification(bytes)!!["params"]!!.jsonObject
                val payload = back.payload()
                when {
                    payload["previous_ice_state"] != null -> {
                        hits += "ice"; assertEquals("checking", payload["previous_ice_state"]!!.jsonPrimitive.content)
                    }
                    // Peer-area records (extra.changed) decode their typed states back into extra.
                    (payload["extra"] as? JsonObject)?.get("previous_peer_connection_state") != null -> {
                        hits += "connection"
                        assertEquals("connecting", payload["extra"]!!.jsonObject["previous_peer_connection_state"]!!.jsonPrimitive.content)
                    }
                    payload["input_settings"] != null -> {
                        hits += "audio"
                        assertEquals("sendrecv", payload["direction"]!!.jsonPrimitive.content)
                        assertEquals(true, payload["input_settings"]!!.jsonObject["echo_cancellation"]!!.jsonPrimitive.boolean)
                    }
                    payload["codec_in"] != null && (payload["extra"] as? JsonObject)?.containsKey("send_parameters") == true -> {
                        hits += "codec"; assertEquals("0", payload["extra"]!!.jsonObject["mid"]!!.jsonPrimitive.content)
                    }
                }
            }
            assertEquals(setOf("ice", "connection", "audio", "codec"), hits)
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
