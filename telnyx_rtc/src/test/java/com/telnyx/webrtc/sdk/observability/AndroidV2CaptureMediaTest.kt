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

class AndroidV2CaptureMediaTest {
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

    private class SteppingClock(var nowMs: Long) : V2Clock {
        override fun monotonicMs() = nowMs
        override fun wallTimestamp() = "2026-11-11T00:00:00.000Z"
    }

    private fun params(frames: List<String>) = frames.map {
        val rpc = Json.parseToJsonElement(it).jsonObject
        assertEquals("telnyx_rtc.telemetry", rpc["method"]!!.jsonPrimitive.content)
        rpc.getValue("params").jsonObject
    }
    private fun report(packets: Double): RTCStatsReport {
        val stats = mockk<RTCStats>().also {
            every { it.id } returns "audio"
            every { it.type } returns "inbound-rtp"
            every { it.members } returns mapOf("kind" to "audio", "packetsReceived" to packets)
        }
        return mockk<RTCStatsReport>().also { every { it.statsMap } returns mapOf("audio" to stats) }
    }
    @Test fun `ICE media callbacks are scoped to current call lease`() = runBlocking {
        val client = client("ice-instance"); val capture = AndroidV2Capture(client)
        try {
            val old = V2CaptureToken(); val current = V2CaptureToken()
            client.callReportV2!!.started(old, "call", true, false, false, options)
            client.callReportV2!!.started(current, "call", true, true, false, options)
            client.callReportV2!!.iceConnectionState(old, "FAILED")
            client.callReportV2!!.iceConnectionState(current, "CONNECTED")
            client.callReportV2!!.iceConnectionState(current, "invented")
            val media = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_media_changed" }
            assertEquals(1, media.size)
            assertEquals("connected", media.single()["payload"]!!.jsonObject["ice_state"]!!.jsonPrimitive.content)
            assertEquals("call", media.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `login failures require the actual outbound login RPC and preserve retry fact`() = runBlocking {
        val client = client("login-instance"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.authenticate("sip_credentials", "synthetic", "must-never-be-captured")
            val login = """{"jsonrpc":"2.0","id":"login-id","method":"login","params":{"passwd":"must-never-be-captured"}}"""
            sink.signalingWriteStarted(login)
            // A fast error callback may arrive before the successful send call returns.
            sink.rpcFailed("login-id", -32001, "Login Incorrect", true)
            sink.signalingFrame(login, true)
            sink.rpcFailed("other-id", -32001, "not this request", false)
            sink.rpcFailed("login-id", -32001, "Login Incorrect", true)
            sink.rpcFailed("login-id", -32001, "duplicate", true)
            val frames = capture.capturedFrames()
            val failures = params(frames).filter { it["name"]!!.jsonPrimitive.content == "login_failed" }
            assertEquals(1, failures.size)
            assertTrue(failures.single()["payload"]!!.jsonObject["will_retry"]!!.jsonPrimitive.boolean)
            assertFalse(frames.joinToString().contains("must-never-be-captured"))
        } finally { capture.shutdown() }
    }
    @Test fun `two SDK clients sharing call ID cannot clear one another and terminal is once`() = runBlocking {
        val a = client("instance-a"); val b = client("instance-b")
        val captureA = AndroidV2Capture(a); val captureB = AndroidV2Capture(b)
        try {
            val tokenA = V2CaptureToken(); val tokenB = V2CaptureToken()
            a.callReportV2!!.started(tokenA, "same-call", false, false, true, options)
            b.callReportV2!!.started(tokenB, "same-call", true, false, false, options)
            a.callReportV2!!.signaling(1, "voice-a", "server-a")
            b.callReportV2!!.signaling(1, "voice-b", "server-b")
            a.callReportV2!!.state(tokenA, CallState.ACTIVE)
            a.callReportV2!!.state(tokenA, CallState.DONE())
            a.callReportV2!!.peerClosing(tokenA, report(10.0))
            a.callReportV2!!.peerClosing(tokenA, report(12.0))
            b.callReportV2!!.state(tokenB, CallState.ACTIVE)
            val eventsA = params(captureA.capturedFrames())
            val eventsB = params(captureB.capturedFrames())
            assertEquals(1, eventsA.count { it["name"]!!.jsonPrimitive.content == "call_ended" })
            assertEquals("instance-b", eventsB.last()["ids"]!!.jsonObject["sdk_instance_id"]!!.jsonPrimitive.content)
            assertEquals("same-call", eventsB.last()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertTrue(eventsA.zipWithNext().all { (x,y) -> x["sequence"]!!.jsonPrimitive.long < y["sequence"]!!.jsonPrimitive.long })
            val end = eventsA.last()["payload"]!!.jsonObject
            assertEquals(10.0, end["totals"]!!.jsonObject["in_packets"]!!.jsonPrimitive.double, 0.01)
            assertEquals("before_peer_disposal", end["extra"]!!.jsonObject["final_stats_source"]!!.jsonPrimitive.content)
        } finally { captureA.shutdown(); captureB.shutdown() }
    }
    @Test fun `reattach rejects delayed old peer terminal and sampling`() = runBlocking {
        val client = client("instance"); val capture = AndroidV2Capture(client)
        try {
            val old = V2CaptureToken(); val replacement = V2CaptureToken()
            client.callReportV2!!.started(old, "call", true, false, false, options)
            client.callReportV2!!.started(replacement, "call", true, true, false, options)
            client.callReportV2!!.state(old, CallState.DONE())
            client.callReportV2!!.peerClosing(old, report(100.0))
            client.callReportV2!!.state(replacement, CallState.ACTIVE)
            val events = params(capture.capturedFrames())
            // FIX4: the recovery attach itself ends the old segment (JS sdk:attach-recovery);
            // the delayed old DONE/peer close adds nothing after that.
            val ended = events.filter { it["name"]!!.jsonPrimitive.content == "call_ended" }
            assertEquals(1, ended.size)
            assertEquals("network_lost", ended.single()["payload"]!!.jsonObject["end_reason"]!!.jsonPrimitive.content)
            assertEquals("sdk:attach-recovery", ended.single()["payload"]!!.jsonObject["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
            val state = events.last { it["name"]!!.jsonPrimitive.content == "call_state" }
            assertEquals("active", state["payload"]!!.jsonObject["state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    private fun mediaReport(pairId: String = "pair-a", dtls: String = "connected", localAddress: String = "10.0.0.20",
        certificates: Boolean = false): RTCStatsReport {
        fun row(id: String, type: String, members: Map<String, Any>): RTCStats = mockk<RTCStats>().also {
            every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
        }
        val rows = listOf(
            row("transport", "transport", mapOf("selectedCandidatePairId" to pairId, "dtlsState" to dtls) +
                (if (certificates) mapOf("localCertificateId" to "cert-l", "remoteCertificateId" to "cert-r") else emptyMap())),
            row("cert-l", "certificate", mapOf("fingerprintAlgorithm" to "sha-256")),
            row("cert-r", "certificate", mapOf("fingerprintAlgorithm" to "sha-384")),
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
    @Test fun `canonical media keeps codec dtls and same-category pair reselection with complete selected candidates`() = runBlocking {
        val client = client("media"); val capture = AndroidV2Capture(client)
        try {
            val token = V2CaptureToken(); val sink = client.callReportV2!!
            sink.started(token, "call", false, false, true, options)
            sink.stats(token, mediaReport()); sink.stats(token, mediaReport("pair-b", localAddress = "10.0.0.21")); sink.stats(token, mediaReport("pair-b", localAddress = "10.0.0.21"))
            val frames = capture.capturedFrames()
            val media = params(frames).filter { it["name"]!!.jsonPrimitive.content == "call_media_changed" }
            fun withKey(key: String) = media.filter { it["payload"]!!.jsonObject.containsKey(key) }
            fun record(key: String, first: Boolean = true): kotlinx.serialization.json.JsonObject =
                (if (first) withKey(key).first() else withKey(key).last())["payload"]!!.jsonObject
            // Runtime 0.2.4 splits the call's first full snapshot into one record per media
            // group on the binary path; the pair reselection stays a single-group record.
            assertEquals(4, media.size)
            val codec = record("codec_in")
            assertEquals("audio/opus", codec["codec_in"]!!.jsonObject["mime_type"]!!.jsonPrimitive.content)
            val peer = record("dtls_state")
            assertEquals("connected", peer["dtls_state"]!!.jsonPrimitive.content)
            val firstLocal = record("local_candidate")["local_candidate"]!!.jsonObject
            assertEquals("relay", firstLocal["candidate_type"]!!.jsonPrimitive.content)
            assertEquals("udp", firstLocal["protocol"]!!.jsonPrimitive.content)
            assertEquals("udp", firstLocal["relay_protocol"]!!.jsonPrimitive.content)
            assertEquals("ethernet", firstLocal["network_type"]!!.jsonPrimitive.content)
            assertEquals("3412957284", firstLocal["foundation"]!!.jsonPrimitive.content)
            assertEquals(41885695.0, firstLocal["priority"]!!.jsonPrimitive.double, 0.0)
            assertEquals("10.0.0.20", firstLocal["address"]!!.jsonPrimitive.content)
            assertEquals(57816.0, firstLocal["port"]!!.jsonPrimitive.double, 0.0)
            assertEquals("turn:turn.telnyx.com:3478?transport=udp", firstLocal["url"]!!.jsonPrimitive.content)
            val last = media.last()["payload"]!!.jsonObject
            assertTrue(last["changed"]!!.jsonArray.any { it.jsonPrimitive.content == "candidate_pair" })
            assertEquals("10.0.0.21", last["local_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
            assertEquals("10.0.0.20", last["previous_local_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
            assertEquals("203.0.113.9", last["remote_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
            assertFalse(frames.joinToString().contains("user:secret"))
            assertFalse(frames.joinToString().contains("ice-ufrag"))
        } finally { capture.shutdown() }
    }
    @Test fun `the dtls certificate algorithms come from the transport's certificate stats`() = runBlocking {
        val client = client("media-certs"); val capture = AndroidV2Capture(client)
        try {
            val token = V2CaptureToken(); val sink = client.callReportV2!!
            sink.started(token, "call", false, false, true, options)
            sink.stats(token, mediaReport(certificates = true))
            val extras = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_media_changed" }
                .mapNotNull { it["payload"]!!.jsonObject["extra"] as? JsonObject }
            val withCert = extras.first { it.containsKey("local_certificate_algorithm") }
            assertEquals("sha-256", withCert["local_certificate_algorithm"]!!.jsonPrimitive.content)
            assertEquals("sha-384", withCert["remote_certificate_algorithm"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `the first pair on a replaced peer still names the pair it replaced (JS lastPair)`() = runBlocking {
        val client = client("media-replaced"); val capture = AndroidV2Capture(client)
        try {
            val token = V2CaptureToken(); val sink = client.callReportV2!!
            sink.started(token, "call", false, false, true, options)
            sink.stats(token, mediaReport())
            sink.peerClosing(token, null)
            sink.stats(token, mediaReport("pair-b", localAddress = "10.0.0.21"))
            val pairs = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_media_changed" }
                .map { it["payload"]!!.jsonObject }.filter { it.containsKey("local_candidate") }
            assertEquals(2, pairs.size)
            assertNull(pairs[0]["previous_local_candidate"])
            assertEquals("10.0.0.21", pairs[1]["local_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
            assertEquals("10.0.0.20", pairs[1]["previous_local_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
            assertEquals("203.0.113.9", pairs[1]["previous_remote_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `timing completes once in either active dtls ordering and rejects false completion`() = runBlocking {
        val client = client("timings"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            repeat(3) { index ->
                val token = V2CaptureToken(); sink.started(token, "call-$index", true, false, true, options)
                if (index == 0) sink.stats(token, mediaReport())
                sink.state(token, CallState.ACTIVE)
                if (index == 1) sink.stats(token, mediaReport())
                sink.timing(token, "sdp_sent_ms"); sink.state(token, CallState.DONE()); sink.peerClosing(token, null)
            }
            val timings = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_timings" }
            assertEquals(3, timings.size)
            assertEquals(listOf(true, true, false), timings.map { it["payload"]!!.jsonObject["complete"]!!.jsonPrimitive.boolean })
        } finally { capture.shutdown() }
    }
    @Test fun `end reasons follow explicit initiator and call direction not SIP guesswork`() = runBlocking {
        val client = client("terminal"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val cases = listOf(Triple(true, true, false), Triple(false, true, false), Triple(false, true, true), Triple(true, false, true), Triple(false, false, false))
            cases.forEachIndexed { index, (inbound, local, answered) ->
                val token = V2CaptureToken(); sink.started(token, "call-$index", inbound, false, true, options)
                if (answered) sink.state(token, CallState.ACTIVE)
                sink.termination(token, local); sink.state(token, CallState.DONE()); sink.peerClosing(token, null)
                sink.termination(token, !local); sink.peerClosing(token, null)
            }
            val ends = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_ended" }
            assertEquals(listOf("rejected", "cancelled", "local_hangup", "remote_hangup", "remote_hangup"),
                ends.map { it["payload"]!!.jsonObject["end_reason"]!!.jsonPrimitive.content })
            // JS parity (E1): every remote bye names its initiator, answered or not.
            assertEquals(listOf(null, null, "app:call.hangup", "remote:telnyx_rtc.bye", "remote:telnyx_rtc.bye"),
                ends.map { it["payload"]!!.jsonObject["extra"]?.jsonObject?.get("hangup_initiator")?.jsonPrimitive?.content })
        } finally { capture.shutdown() }
    }
    @Test fun `candidate signaled is optional local eligibility not accepted-write transition`() = runBlocking {
        val client = client("candidate-eligibility"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "candidate-call", false, false, true, options)
            val candidate = "candidate:1 1 UDP 123 10.0.0.9 10000 typ host"
            sink.candidate(token, candidate, false, "first", signaled = true)
            // Re-observation/description cannot turn a candidate into another occurrence.
            sink.candidate(token, candidate, false, "first", signaled = false)
            sink.description(token, "a=ice-ufrag:first\r\na=$candidate", false)
            sink.candidate(token, "candidate:2 1 UDP 123 10.0.0.9 10001 typ host", false, "first")
            sink.candidate(token, "candidate:3 1 UDP 123 10.0.0.9 10002 typ host", false, "first", signaled = false)
            sink.candidate(token, candidate, true, "remote", signaled = true)
            val events = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "ice_candidate" }
            assertEquals(4, events.size)
            val payloads = events.map { it["payload"]!!.jsonObject }
            assertEquals(true, payloads[0]["signaled"]!!.jsonPrimitive.boolean)
            assertTrue(payloads[1]["signaled"] == null || payloads[1]["signaled"] is JsonNull)
            assertEquals(false, payloads[2]["signaled"]!!.jsonPrimitive.boolean)
            assertTrue(payloads[3]["signaled"] == null || payloads[3]["signaled"] is JsonNull)
        } finally { capture.shutdown() }
    }
    @Test fun `candidate restart before description has one new generation and stores fields as sent`() = runBlocking {
        val client = client("candidates"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            val candidate = "candidate:1 1 UDP 123 10.0.0.9 10000 typ host"
            sink.candidate(token, candidate, false, "first")
            sink.description(token, "a=ice-ufrag:first\r\na=$candidate", false)
            sink.candidate(token, "$candidate ufrag second", false, "first")
            sink.description(token, "a=ice-ufrag:second\r\na=$candidate", false)
            sink.candidate(token, candidate, true, "remote")
            val frames = capture.capturedFrames()
            val candidates = params(frames).filter { it["name"]!!.jsonPrimitive.content == "ice_candidate" }
            assertEquals(listOf(1.0, 2.0, 1.0), candidates.map { it["payload"]!!.jsonObject["ice_generation"]!!.jsonPrimitive.double })
            assertEquals(listOf("local", "local", "remote"), candidates.map { it["payload"]!!.jsonObject["side"]!!.jsonPrimitive.content })
            val payload = candidates[0]["payload"]!!.jsonObject
            assertEquals("1", payload["foundation"]!!.jsonPrimitive.content)
            assertEquals(123.0, payload["priority"]!!.jsonPrimitive.double, 0.0)
            assertEquals("10.0.0.9", payload["address"]!!.jsonPrimitive.content)
            assertEquals(10000.0, payload["port"]!!.jsonPrimitive.double, 0.0)
            assertFalse(frames.joinToString().contains("ice-ufrag"))
            assertFalse(frames.joinToString().contains("a=candidate:"))
        } finally { capture.shutdown() }
    }
    @Test fun `candidate since_gathering uses the observed gathering start and stays unknown otherwise`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("gathering"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "gathering-call", false, false, true, options)
            clock.nowMs = 1_100
            sink.candidate(token, "candidate:1 1 udp 1 10.0.0.1 5000 typ host", false, "a")
            clock.nowMs = 1_200
            sink.peerState(token, "ice_gathering_state", "GATHERING")
            clock.nowMs = 1_500
            sink.candidate(token, "candidate:2 1 udp 2 10.0.0.2 5001 typ host", false, "a")
            clock.nowMs = 1_700
            sink.description(token, "a=ice-ufrag:b\r\na=candidate:3 1 udp 3 10.0.0.3 5002 typ host", true)
            clock.nowMs = 1_900
            sink.candidate(token, "candidate:4 1 udp 4 10.0.0.4 5003 typ host", true, "b")
            val payload = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content == "ice_candidate" }
                .map { it["payload"]!!.jsonObject }
            assertNull(payload[0]["since_gathering_started_ms"])
            assertEquals(300.0, payload[1]["since_gathering_started_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(0.0, payload[2]["since_gathering_started_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(200.0, payload[3]["since_gathering_started_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `remote candidate after ufrag change has no stale description anchor until the new description`() = runBlocking {
        val clock = SteppingClock(1_000)
        val client = client("remote-anchor"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "remote-anchor-call", false, false, true, options)
            clock.nowMs = 1_100
            sink.description(token, "a=ice-ufrag:one\r\na=candidate:1 1 udp 1 10.0.0.1 5000 typ host", true)
            clock.nowMs = 1_400
            sink.candidate(token, "candidate:1 1 udp 1 10.0.0.1 5000 typ host", true, "one")
            clock.nowMs = 1_700
            sink.candidate(token, "candidate:2 1 udp 2 10.0.0.2 5001 typ host", true, "two")
            clock.nowMs = 2_100
            sink.description(token, "a=ice-ufrag:three\r\na=candidate:3 1 udp 3 10.0.0.3 5002 typ host", true)
            clock.nowMs = 2_400
            sink.candidate(token, "candidate:4 1 udp 4 10.0.0.4 5003 typ host", true, "three")
            val payload = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content == "ice_candidate" }
                .map { it["payload"]!!.jsonObject }
            assertEquals(listOf(1.0, 2.0, 3.0, 3.0), payload.map { it["ice_generation"]!!.jsonPrimitive.double })
            assertEquals(0.0, payload[0]["since_gathering_started_ms"]!!.jsonPrimitive.double, 0.0)
            assertNull(payload[1]["since_gathering_started_ms"])
            assertEquals(0.0, payload[2]["since_gathering_started_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals(300.0, payload[3]["since_gathering_started_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `ice payloads carry json numbers while metrics counters keep integer tokens`() = runBlocking {
        val client = client("tokens"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "tokens-call", false, false, true, options)
            sink.candidate(token, "candidate:3412957284 1 udp 41885695 198.51.100.112 57816 typ relay", false, "first")
            sink.signaling(1, "voice-1", "session-1")
            sink.stats(token, mediaReport())
            val frames = capture.capturedFrames()
            val ice = params(frames).first { it["name"]!!.jsonPrimitive.content == "ice_candidate" }["payload"]!!.jsonObject
            assertFalse(ice["priority"]!!.jsonPrimitive.isString)
            assertEquals(41885695.0, ice["priority"]!!.jsonPrimitive.double, 0.0)
            assertEquals(57816.0, ice["port"]!!.jsonPrimitive.double, 0.0)
            assertFalse(ice["priority"]!!.jsonPrimitive.content.contains("e-"))
            val counters = setOf("interval_ms", "in_packets", "in_bytes", "in_lost", "in_discarded", "out_packets", "out_bytes")
            val metrics = params(frames).filter { it["name"]!!.jsonPrimitive.content == "call_metrics" }
            assertTrue(metrics.isNotEmpty())
            val integerToken = Regex("-?[0-9]+")
            metrics.forEach { frame ->
                val payload = frame["payload"]!!.jsonObject
                payload.keys.filter { it in counters }.forEach { key ->
                    val value = payload[key]!!.jsonPrimitive
                    assertTrue(value.isString.not())
                    assertTrue("payload=$payload", integerToken.matches(value.content))
                }
            }
        } finally { capture.shutdown() }
    }
    @Test fun `socket end is exclusively failed before open and closed after open`() = runBlocking {
        val client = client("socket"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://example.test"); sink.socketFailed("IOException", true); sink.socketClosed(null, null, true)
            sink.socketStarting("wss://example.test"); sink.socketOpened("wss://example.test")
            sink.socketFailed("IOException", false); sink.socketClosed(null, null, true)
            val events = params(capture.capturedFrames())
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "socket_failed" })
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "socket_closed" })
        } finally { capture.shutdown() }
    }
    @Test fun `socket frames carry rtc ip and port parsed from the socket url query`() = runBlocking {
        val client = client("rtc-endpoint"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("https://rtc.example.test/?voice_sdk_id=vs-1&rtc_ip=10.0.0.5&rtc_port=5678")
            sink.socketOpened("https://rtc.example.test/?voice_sdk_id=vs-1&rtc_ip=10.0.0.5&rtc_port=5678",
                finalUrl = "https://rtc.example.test/?voice_sdk_id=vs-1&rtc_ip=10.0.0.5&rtc_port=5678")
            val events = params(capture.capturedFrames())
            val started = events.single { it["name"]!!.jsonPrimitive.content == "socket_connect_started" }["payload"]!!.jsonObject
            assertEquals("10.0.0.5", started["rtc_ip"]!!.jsonPrimitive.content)
            assertEquals(5678.0, started["rtc_port"]!!.jsonPrimitive.double, 0.0)
            val connected = events.single { it["name"]!!.jsonPrimitive.content == "socket_connected" }["payload"]!!.jsonObject
            assertEquals("10.0.0.5", connected["rtc_ip"]!!.jsonPrimitive.content)
            assertEquals(5678.0, connected["rtc_port"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `socket frames without rtc endpoint in the url stay absent`() = runBlocking {
        val client = client("rtc-endpoint-absent"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.example.test")
            sink.socketOpened("wss://rtc.example.test", finalUrl = "wss://rtc.example.test/?voice_sdk_id=vs-1")
            val events = params(capture.capturedFrames())
            assertEquals(listOf("socket_connect_started", "socket_connected"),
                events.filter { it["name"]!!.jsonPrimitive.content.startsWith("socket_connect") }
                    .map { it["name"]!!.jsonPrimitive.content })
            events.filter { it["name"]!!.jsonPrimitive.content.startsWith("socket_connect") }.forEach {
                assertFalse(it["payload"]!!.jsonObject.containsKey("rtc_ip"))
                assertFalse(it["payload"]!!.jsonObject.containsKey("rtc_port"))
            }
        } finally { capture.shutdown() }
    }
    @Test fun `socket connected falls back to the dialed url query when the final url drops it`() = runBlocking {
        val client = client("rtc-endpoint-fallback"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("https://rtc.example.test/?voice_sdk_id=vs-1&rtc_ip=10.0.0.5&rtc_port=5678")
            sink.socketOpened("https://rtc.example.test/?voice_sdk_id=vs-1&rtc_ip=10.0.0.5&rtc_port=5678",
                finalUrl = "wss://redirected.example.test")
            val connected = params(capture.capturedFrames()).single {
                it["name"]!!.jsonPrimitive.content == "socket_connected"
            }["payload"]!!.jsonObject
            assertEquals("10.0.0.5", connected["rtc_ip"]!!.jsonPrimitive.content)
            assertEquals(5678.0, connected["rtc_port"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    @Test fun `socket url keeps the configured ws scheme and the query only in final_url`() = runBlocking {
        val client = client("socket-urls"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val url = "wss://rtc.telnyx.com"
            val finalUrl = "wss://rtc.telnyx.com?voice_sdk_id=vs-1&rtc_ip=10.0.0.5&rtc_port=5678"
            sink.socketStarting(url, finalUrl)
            sink.socketOpened(url, finalUrl)
            val events = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content.startsWith("socket_") }
            assertEquals(listOf("socket_connect_started", "socket_connected"),
                events.map { it["name"]!!.jsonPrimitive.content })
            events.forEach { frame ->
                val payload = frame["payload"]!!.jsonObject
                assertEquals(url, payload["url"]!!.jsonPrimitive.content)
                assertFalse("url has no query", payload["url"]!!.jsonPrimitive.content.contains("?"))
                assertTrue("url uses the ws scheme", payload["url"]!!.jsonPrimitive.content.startsWith("wss://"))
                assertEquals(finalUrl, payload["final_url"]!!.jsonPrimitive.content)
                assertTrue("final_url keeps the query", payload["final_url"]!!.jsonPrimitive.content.contains("voice_sdk_id=vs-1"))
                assertEquals("10.0.0.5", payload["rtc_ip"]!!.jsonPrimitive.content)
                assertEquals(5678.0, payload["rtc_port"]!!.jsonPrimitive.double, 0.0)
            }
        } finally { capture.shutdown() }
    }
    @Test fun `socket connected carries the negotiated protocol and extensions, empty when absent`() = runBlocking {
        val client = client("socket-protocol"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.socketStarting("wss://rtc.example.test")
            sink.socketOpened("wss://rtc.example.test",
                protocol = "chat", extensions = "permessage-deflate; client_max_window_bits")
            sink.socketStarting("wss://rtc.example.test")
            sink.socketOpened("wss://rtc.example.test")
            val events = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content == "socket_connected" }
            val withHeaders = events.first()["payload"]!!.jsonObject["extra"]!!.jsonObject
            assertEquals("chat", withHeaders["protocol"]!!.jsonPrimitive.content)
            assertEquals("permessage-deflate; client_max_window_bits", withHeaders["extensions"]!!.jsonPrimitive.content)
            val withoutHeaders = events.last()["payload"]!!.jsonObject["extra"]!!.jsonObject
            assertEquals("", withoutHeaders["protocol"]!!.jsonPrimitive.content)
            assertEquals("", withoutHeaders["extensions"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `identical peer state tuples are emitted once`() = runBlocking {
        val client = client("peer-dedupe"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.stats(token, peerStateReport(pairState = "succeeded"))
            val afterFirst = named(params(capture.capturedFrames()), "call_media_changed")
            sink.stats(token, peerStateReport(pairState = "succeeded", nominated = true))
            val all = named(params(capture.capturedFrames()), "call_media_changed")
            assertEquals(afterFirst, all)
        } finally { capture.shutdown() }
    }
    @Test fun `configuration snapshots ride the next typed peer state event`() = runBlocking {
        val client = client("peer-config-stash"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            sink.peerConfiguration(token, V2PeerConfiguration(false, 0, 2, listOf("turn:turn.example.com:3478" to true)))
            sink.iceConnectionState(token, "DISCONNECTED")
            val media = named(params(capture.capturedFrames()), "call_media_changed")
            assertEquals(2, media.size)
            assertEquals("connected", media[0]["payload"]!!.jsonObject["peer_connection_state"]!!.jsonPrimitive.content)
            val afterConfig = media[1]["payload"]!!.jsonObject
            assertEquals("disconnected", afterConfig["ice_state"]!!.jsonPrimitive.content)
            assertEquals("all",
                afterConfig["extra"]!!.jsonObject["peer_configuration"]!!.jsonObject["ice_transport_policy"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `peer state snapshots before a typed change are stashed for the next typed event`() = runBlocking {
        val client = client("peer-snapshot-stash"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.peerState(token, "signaling_state", "HAVE_REMOTE_OFFER")
            // #9: a snapshot record without a typed field is never emitted; it is stashed.
            assertEquals(0, named(params(capture.capturedFrames()), "call_media_changed").size)
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            // #9: the typed event is still emitted, carrying the stashed snapshot facts.
            val media = named(params(capture.capturedFrames()), "call_media_changed").map { it["payload"]!!.jsonObject }
            assertEquals(1, media.size)
            assertEquals("connected", media[0]["peer_connection_state"]!!.jsonPrimitive.content)
            assertEquals("have-remote-offer",
                media[0]["extra"]!!.jsonObject["signaling_state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `ice state changes carry the previous state like JS`() = runBlocking {
        val client = client("ice-transitions"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.iceConnectionState(token, "NEW")
            sink.iceConnectionState(token, "CHECKING")
            val ice = named(params(capture.capturedFrames()), "call_media_changed")
                .map { it["payload"]!!.jsonObject }.filter { it.containsKey("ice_state") }
            assertEquals(listOf("new", "checking"), ice.map { it["ice_state"]!!.jsonPrimitive.content })
            assertNull(ice[0]["previous_ice_state"])
            assertEquals("new", ice[1]["previous_ice_state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    private fun named(frames: List<kotlinx.serialization.json.JsonObject>, eventName: String) =
        frames.filter { it["name"]!!.jsonPrimitive.content == eventName }

    private fun peerStateReport(pairState: String? = "succeeded", nominated: Boolean? = null): RTCStatsReport {
        fun row(id: String, type: String, members: Map<String, Any?>): RTCStats = mockk<RTCStats>().also {
            every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
        }
        val pair = mutableMapOf<String, Any?>("localCandidateId" to "local", "remoteCandidateId" to "remote")
        pairState?.let { pair["state"] = it }
        nominated?.let { pair["nominated"] = it }
        val rows = listOf(
            row("transport", "transport", mapOf<String, Any?>(
                "selectedCandidatePairId" to "pair-a", "dtlsState" to "connected",
                "srtpCipher" to "AES_CM_128_HMAC_SHA1_80", "tlsVersion" to "FEFD",
                "dtlsRole" to "client", "iceRole" to "controlling", "dtlsCipher" to "ECDHE_ECDSA_AES_128_GCM_SHA256")),
            row("pair-a", "candidate-pair", pair),
            row("local", "local-candidate", mapOf<String, Any?>("candidateType" to "host", "protocol" to "udp",
                "foundation" to "f1", "priority" to 42, "address" to "10.0.0.2", "port" to 1)),
            row("remote", "remote-candidate", mapOf<String, Any?>("candidateType" to "host", "protocol" to "udp",
                "foundation" to "f2", "priority" to 41, "address" to "10.0.0.3", "port" to 2)))
        return mockk<RTCStatsReport>().also { every { it.statsMap } returns rows.associateBy { r -> r.id } }
    }
    @Test fun `attach recovery call_ended carries the last observed counters peer snapshot and rtcp rtt`() = runBlocking {
        val client = client("attach-recovery"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.peerState(token, "peer_connection_state", "CONNECTED")
            sink.candidate(token, "candidate:1 1 udp 2122260223 192.168.1.2 54321 typ host generation 0",
                remote = false, ufrag = "u1")
            sink.candidate(token, "candidate:2 1 udp 1686052607 85.1.2.3 54321 typ srflx raddr 192.168.1.2 rport 54321 generation 0",
                remote = false, ufrag = "u1")
            sink.candidate(token, "candidate:3 1 udp 2122260223 10.0.0.9 40000 typ host generation 0", remote = true, ufrag = "r1")
            sink.stats(token, rtcpReport())
            sink.peerClosing(token, null)
            sink.started(V2CaptureToken(), "call", true, true, true, options)
            val ended = named(params(capture.capturedFrames()), "call_ended").single()["payload"]!!.jsonObject
            val extra = ended["extra"]!!.jsonObject
            assertEquals("sdk:attach-recovery", extra["hangup_initiator"]!!.jsonPrimitive.content)
            assertEquals("last_observed_snapshot", extra["final_stats_source"]!!.jsonPrimitive.content)
            assertEquals(false, extra["final_stats"]!!.jsonPrimitive.boolean)
            assertEquals(0.0, extra["stats_failures"]!!.jsonPrimitive.double, 0.0)
            assertEquals(2.0, extra["peer_connections"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, extra["ice_restarts"]!!.jsonPrimitive.double, 0.0)
            assertEquals(2.0, extra["local_candidates"]!!.jsonPrimitive.double, 0.0)
            assertEquals(1.0, extra["remote_candidates"]!!.jsonPrimitive.double, 0.0)
            assertEquals("connected", extra["peer"]!!.jsonObject["connection_state"]!!.jsonPrimitive.content)
            assertEquals("network_lost", ended["end_reason"]!!.jsonPrimitive.content)
            assertEquals("NORMAL_CLEARING", ended["cause"]!!.jsonPrimitive.content)
            assertEquals(16.0, ended["cause_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals(50.0, ended["totals"]!!.jsonObject["rtcp_rtt_avg_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }
    private fun rtcpReport(totalSeconds: Double = 0.1, measurements: Double = 2.0): RTCStatsReport {
        fun row(id: String, type: String, members: Map<String, Any?>): RTCStats = mockk<RTCStats>().also {
            every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
        }
        val rows = listOf(
            row("rin", "remote-inbound-rtp", mapOf("kind" to "audio", "totalRoundTripTime" to totalSeconds,
                "roundTripTimeMeasurements" to measurements, "roundTripTime" to totalSeconds)),
            row("in", "inbound-rtp", mapOf("kind" to "audio", "packetsReceived" to 12.0)))
        return mockk<RTCStatsReport>().also { every { it.statsMap } returns rows.associateBy { r -> r.id } }
    }
    @Test fun `rtc endpoint parser reads url encoded values and tolerates malformed urls`() {
        assertEquals("10.0.0.5" to 5678.0, parseRtcEndpoint("https://h/?rtc_ip=10.0.0.5&rtc_port=5678"))
        assertEquals("a b" to null, parseRtcEndpoint("https://h/?rtc_ip=a%20b&rtc_port=x"))
        assertEquals(null to null, parseRtcEndpoint("wss://rtc.example.test"))
        assertEquals(null to null, parseRtcEndpoint("not a url"))
        assertEquals("::1" to 443.0, parseRtcEndpoint("https://h/?rtc_ip=%3A%3A1&rtc_port=443"))
    }
}
