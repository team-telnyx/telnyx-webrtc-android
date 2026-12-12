@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientEvent
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.V2Json
import com.telnyx.webrtc.mobile.shared.observability.proto.ClientEventProtoMapper
import com.telnyx.webrtc.mobile.shared.observability.proto.ProtoMappingResult
import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** W43 (JS parity group 7): login/gateway rpc ids, the gateway server result and source, call_started ICE detail. */
class AndroidV2CaptureConnectionDetailTest {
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
    private fun params(frames: List<String>) = frames.map {
        Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject
    }
    private fun List<JsonObject>.named(name: String) = filter { it["name"]!!.jsonPrimitive.content == name }
    private fun JsonObject.payload() = this["payload"]!!.jsonObject
    private fun JsonObject.extra() = payload()["extra"]!!.jsonObject

    /** The typed protobuf decodes whole numbers without a fraction (1.0 -> 1): compare numbers numerically. */
    private fun norm(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { norm(it.value) })
        is JsonArray -> JsonArray(e.map { norm(it) })
        is JsonPrimitive -> if (e.isString) e else e.doubleOrNull?.let { JsonPrimitive(it) } ?: e
    }

    /** Encodes one captured frame as the typed protobuf and decodes it back like the server. */
    private fun roundTrip(frame: JsonObject): JsonObject {
        val event = V2Json.codec.decodeFromJsonElement(ClientEvent.serializer(), frame)
        val proto = ClientEventProtoMapper.toProto(event)
        assertTrue("typed encode failed for ${frame["name"]}: $proto", proto is ProtoMappingResult.Mapped)
        val bytes = (proto as ProtoMappingResult.Mapped).value.encode()
        return CallReportV2ProtobufTestSupport.telemetryNotification(bytes)!!["params"]!!.jsonObject
    }

    @Test fun `login and gateway checks carry their rpc ids, a bounded server result and the state source`() = runBlocking {
        val client = client("connection-detail"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.loginRpc("login-rpc-1")
            sink.authenticate("token", null, "secret-token")
            sink.gatewayCheckStarted("gw-rpc-1")
            sink.gatewayCheckResult("gw-rpc-1", "REGED",
                """{"state":"REGED","dc":"fr5-prod","region":"eu","call_report_id":"CRI1eyJ1IjABCDEFGHIJ2In0","secret":"x"}""")
            sink.gateway("REGED", "result")
            sink.gateway("UNREGED", "notification")
            sink.authenticate("token", null, "secret-token")
            val events = params(capture.capturedFrames())

            val logins = events.named("login_started")
            assertEquals("login-rpc-1", logins[0].extra()["rpc_id"]!!.jsonPrimitive.content)
            // The announced id belongs to one login only.
            assertNull(logins[1].extra()["rpc_id"])

            assertEquals("gw-rpc-1", events.named("gateway_check_started").single().extra()["rpc_id"]!!.jsonPrimitive.content)
            val succeeded = events.named("gateway_check_succeeded").single().extra()
            assertEquals("gw-rpc-1", succeeded["rpc_id"]!!.jsonPrimitive.content)
            val server = succeeded["server_result"]!!.jsonObject
            assertEquals(setOf("state", "dc", "region", "call_report_id"), server.keys)
            assertEquals("CRI1eyJ1Ij...2In0", server["call_report_id"]!!.jsonPrimitive.content)
            assertEquals("fr5-prod", server["dc"]!!.jsonPrimitive.content)

            assertEquals(listOf("result", "notification"),
                events.named("gateway_state").map { it.extra()["source"]!!.jsonPrimitive.content })

            // The typed protobuf keeps every new extra field.
            for (name in listOf("login_started", "gateway_check_started", "gateway_check_succeeded", "gateway_state")) {
                val back = roundTrip(events.named(name).first())
                assertEquals(name, norm(events.named(name).first().extra()), norm(back.extra()))
            }
        } finally { capture.shutdown() }
    }

    @Test fun `the server result keeps only the allowlisted string fields`() {
        assertNull(v2GatewayServerResult("""{"secret":"x"}"""))
        assertNull(v2GatewayServerResult("not json"))
        assertEquals("...", v2GatewayServerResult(
            """{"call_report_id":"short"}""")!!["call_report_id"]!!.jsonPrimitive.content)
    }

    @Test fun `local candidates carry their m-line, the gathering state and the relay transport`() = runBlocking {
        val client = client("candidate-line"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "x-1", false, false, true, V2CaptureOptions(false, false, false, 2, 5))
            sink.peerState(token, "ice_gathering_state", "GATHERING")
            sink.candidate(token, "candidate:1 1 udp 41885439 203.0.113.9 50000 typ relay raddr 0.0.0.0 rport 0 generation 0",
                remote = false, serverUrl = "turns:turn.telnyx.com:443?transport=tcp", sdpMid = "0", sdpMLineIndex = 0)
            sink.candidate(token, "candidate:2 1 udp 2122260223 192.0.2.10 40000 typ host generation 0 network-id 1",
                remote = true, sdpMid = "0", sdpMLineIndex = 0)
            val candidates = params(capture.capturedFrames()).named("ice_candidate").map { it.payload() }
            val local = candidates.single { it["side"]!!.jsonPrimitive.content == "local" }
            assertEquals("tls", local["relay_protocol"]!!.jsonPrimitive.content)
            assertEquals("0", local["extra"]!!.jsonObject["sdp_mid"]!!.jsonPrimitive.content)
            assertEquals(0, local["extra"]!!.jsonObject["sdp_m_line_index"]!!.jsonPrimitive.int)
            assertEquals("gathering", local["extra"]!!.jsonObject["ice_gathering_state"]!!.jsonPrimitive.content)
            val remote = candidates.single { it["side"]!!.jsonPrimitive.content == "remote" }
            assertNull(remote["relay_protocol"])
            assertNull(remote["extra"]!!.jsonObject["ice_gathering_state"])
            assertEquals(1, remote["extra"]!!.jsonObject["network_id"]!!.jsonPrimitive.int)
            val frame = params(capture.capturedFrames()).named("ice_candidate").first()
            assertEquals(norm(frame.extra()), norm(roundTrip(frame).extra()))
            assertEquals("tls", roundTrip(frame).payload()["relay_protocol"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `call started lists the effective ice servers without credentials and the online state`() = runBlocking {
        val client = client("ice-servers"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.network("WIFI", true)
            val plan = com.telnyx.webrtc.sdk.peer.Peer.iceServerPlan(
                com.telnyx.webrtc.sdk.Config.DEFAULT_TURN, com.telnyx.webrtc.sdk.Config.DEFAULT_STUN)
            val servers = plan.mapNotNull { e -> V2NativeMedia.iceServerUrl(e.url)?.let { it to e.withCredentials } }
            sink.started(V2CaptureToken(), "x-1", false, false, true,
                V2CaptureOptions(false, false, false, 2, plan.size, iceServers = servers))
            val started = params(capture.capturedFrames()).named("call_started").single()
            val listed = started.extra()["ice_servers"]!!.jsonArray.map { it.jsonObject }
            assertEquals(plan.size, listed.size)
            assertEquals(plan.map { it.withCredentials }, listed.map { it["has_credential"]!!.jsonPrimitive.boolean })
            assertTrue(listed.all { it.keys == setOf("url", "has_credential") })
            assertFalse(started.toString().contains("password", ignoreCase = true))
            assertEquals(true, started.extra()["online"]!!.jsonPrimitive.boolean)
            assertEquals(norm(started.extra()), norm(roundTrip(started).extra()))
        } finally { capture.shutdown() }
    }
}
