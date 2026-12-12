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

/** V2 parity (#9): call_peer_state_changed dedupe and the fold of untyped peer_state snapshots into the
 *  next typed change (split out of AndroidV2CaptureMediaTest, which outgrew detekt LargeClass). */
class AndroidV2CapturePeerStateTest {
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

    private fun params(frames: List<String>) = frames.map {
        val rpc = Json.parseToJsonElement(it).jsonObject
        assertEquals("telnyx_rtc.telemetry", rpc["method"]!!.jsonPrimitive.content)
        rpc.getValue("params").jsonObject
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
            assertEquals("have_remote_offer",
                media[0]["extra"]!!.jsonObject["signaling_state"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `peer creation snapshots fold into the next typed peer state event`() = runBlocking {
        val client = client("peer-creation-fold"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.peerMedia(token, V2PeerMedia(null, null, buildJsonObject {
                put("peer", buildJsonObject {
                    put("signaling_state", "stable")
                    put("connection_state", "new")
                })
                put("native_input_track", buildJsonObject {
                    put("enabled", true)
                    put("ready_state", "live")
                })
            }))
            // #9: a creation snapshot without a typed field is never emitted; it is stashed.
            assertEquals(0, named(params(capture.capturedFrames()), "call_media_changed").size)
            sink.peerState(token, "peer_connection_state", "CONNECTING")
            // #9: the typed event carries the folded snapshot facts in its extra.
            val media = named(params(capture.capturedFrames()), "call_media_changed").map { it["payload"]!!.jsonObject }
            assertEquals(1, media.size)
            assertEquals("connecting", media[0]["peer_connection_state"]!!.jsonPrimitive.content)
            val extra = media[0]["extra"]!!.jsonObject
            assertEquals("new", extra["peer"]!!.jsonObject["connection_state"]!!.jsonPrimitive.content)
            assertEquals(true, extra["native_input_track"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        } finally { capture.shutdown() }
    }
    @Test fun `selected pair snapshots split into one record per listed media group`() = runBlocking {
        val client = client("pair-split"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            // First snapshot: full stats (codec, pair, sending, dtls new) establish the baseline.
            sink.stats(token, pairReport(pairState = null, nominated = null, dtls = "new", localAddress = "10.0.0.20"))
            val before = named(params(capture.capturedFrames()), "call_media_changed").size
            // Second snapshot: the pair moves and DTLS goes new -> connecting while the payload
            // still carries the full snapshot facts — the record's changes span two media groups.
            sink.stats(token, pairReport(dtls = "connecting", localAddress = "10.0.0.21"))
            val split = named(params(capture.capturedFrames()), "call_media_changed")
                .map { it["payload"]!!.jsonObject }.drop(before)
            // Records spanning more than one group carry null fields for every unlisted group.
            split.forEach { payload ->
                val groups = payload.splitterGroups()
                if (groups.size > 1) SplitGroup.entries.filterNot { it in groups }.forEach { group ->
                    group.fields.forEach { field -> assertTrue("unlisted $field must be null",
                        payload[field] == null || payload[field] is JsonNull) }
                }
            }
            // The splitter mirror then yields exactly one record per listed group and no
            // typed-field-less duplicate (the CODEC/AUDIO group records of the old shape).
            assertEquals(2, split.size)
            assertTrue(split.none { it.changedNames().isEmpty() })
            val peer = split.single { SplitGroup.PEER_STATE in it.splitterGroups() }
            assertEquals(listOf("dtls_state"), peer.changedNames())
            assertEquals("connecting", peer["dtls_state"]!!.jsonPrimitive.content)
            assertEquals("new", peer["previous_dtls_state"]!!.jsonPrimitive.content)
            val peerExtra = peer["extra"]!!.jsonObject
            assertEquals("succeeded", peerExtra["pair_state"]!!.jsonPrimitive.content)
            assertEquals(true, peerExtra["pair_nominated"]!!.jsonPrimitive.boolean)
            assertEquals("client", peerExtra["dtls_role"]!!.jsonPrimitive.content)
            assertEquals(111.0, peerExtra["ssrc_out"]!!.jsonPrimitive.double, 0.0)
            val pair = split.single { SplitGroup.CANDIDATE_PAIR in it.splitterGroups() }
            assertEquals("10.0.0.21", pair["local_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
            assertEquals("10.0.0.20",
                pair["previous_local_candidate"]!!.jsonObject["address"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `pair-only peer state facts ride the next typed peer state event`() = runBlocking {
        val client = client("pair-stash"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.stats(token, pairReport(pairState = null, nominated = null, dtls = "connected", sending = false, localAddress = "10.0.0.20"))
            sink.stats(token, pairReport(dtls = "connected", sending = false, localAddress = "10.0.0.21"))
            // The pair moves alone: the record goes out unchanged as a candidate-pair record...
            val media = named(params(capture.capturedFrames()), "call_media_changed").map { it["payload"]!!.jsonObject }
            assertEquals(2, media.count { it.changedNames().contains("candidate_pair") })
            // ...and its peer-state facts are stashed for the next typed peer-state event.
            sink.peerState(token, "peer_connection_state", "CONNECTING")
            val peer = named(params(capture.capturedFrames()), "call_media_changed")
                .map { it["payload"]!!.jsonObject }.last { it.containsKey("peer_connection_state") }
            val extra = peer["extra"]!!.jsonObject
            assertEquals("succeeded", extra["pair_state"]!!.jsonPrimitive.content)
            assertEquals(true, extra["pair_nominated"]!!.jsonPrimitive.boolean)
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

    /** Mirror of the KMP 0.2.11 CallMediaSplitter grouping: the wire names of the typed changes
     * that list each group, and the typed fields each group owns. */
    private enum class SplitGroup(val changes: Set<String>, val fields: Set<String>) {
        CODEC(setOf("codec"), setOf("codec_in", "codec_out", "target_bitrate_bps")),
        CANDIDATE_PAIR(setOf("candidate_pair"), setOf("local_candidate", "remote_candidate",
            "previous_local_candidate", "previous_remote_candidate", "pair_changes")),
        PEER_STATE(setOf("ice_state", "dtls_state"), setOf("ice_state", "dtls_state", "srtp_cipher",
            "dtls_version", "previous_ice_state", "previous_dtls_state",
            "peer_connection_state", "previous_peer_connection_state")),
        AUDIO(setOf("sending", "input_device", "output_device", "echo"),
            setOf("sending", "input_device", "output_device_label", "input_device_count", "output_device_count",
                "echo_return_loss_db", "echo_return_loss_enhancement_db", "muted", "direction"));

        companion object {
            fun of(change: String): SplitGroup? = entries.firstOrNull { change in it.changes }
        }
    }

    private fun JsonObject.changedNames(): List<String> =
        (this["changed"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList()

    private fun JsonObject.splitterGroups(): Set<SplitGroup> =
        changedNames().mapNotNull { SplitGroup.of(it) }.toSet()

    private fun pairReport(pairState: String? = "succeeded", nominated: Boolean? = true, selected: Boolean? = true,
        dtls: String = "connecting", sending: Boolean = true, localAddress: String = "10.0.0.21"): RTCStatsReport {
        fun row(id: String, type: String, members: Map<String, Any?>): RTCStats = mockk<RTCStats>().also {
            every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
        }
        val pair = mutableMapOf<String, Any?>("localCandidateId" to "local", "remoteCandidateId" to "remote")
        pairState?.let { pair["state"] = it }
        nominated?.let { pair["nominated"] = it }
        selected?.let { pair["selected"] = it }
        val rows = listOf(
            row("transport", "transport", mapOf<String, Any?>(
                "selectedCandidatePairId" to "pair-a", "dtlsState" to dtls,
                "dtlsRole" to "client", "iceRole" to "controlling",
                "srtpCipher" to "AES_CM_128_HMAC_SHA1_80", "tlsVersion" to "FEFD")),
            row("pair-a", "candidate-pair", pair),
            row("local", "local-candidate", mapOf<String, Any?>("candidateType" to "host", "protocol" to "udp",
                "foundation" to "f1", "priority" to 42, "address" to localAddress, "port" to 1)),
            row("remote", "remote-candidate", mapOf<String, Any?>("candidateType" to "host", "protocol" to "udp",
                "foundation" to "f2", "priority" to 41, "address" to "203.0.113.9", "port" to 2)),
            row("codec", "codec", mapOf<String, Any?>("mimeType" to "audio/opus", "clockRate" to 48000,
                "channels" to 2, "payloadType" to 111)),
            row("out", "outbound-rtp", mapOf<String, Any?>("kind" to "audio", "active" to sending,
                "ssrc" to 111.0, "codecId" to "codec")),
            row("in", "inbound-rtp", mapOf<String, Any?>("kind" to "audio", "codecId" to "codec", "ssrc" to 222.0,
                "packetsReceived" to 5.0)))
        return mockk<RTCStatsReport>().also { every { it.statsMap } returns rows.associateBy { r -> r.id } }
    }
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
}
