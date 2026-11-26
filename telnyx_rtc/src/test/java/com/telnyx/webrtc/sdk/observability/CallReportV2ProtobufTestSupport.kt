package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientEvent
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.V2Json
import com.telnyx.webrtc.mobile.shared.observability.proto.ClientEventProtoMapper
import com.telnyx.webrtc.mobile.shared.observability.proto.ProtoMappingResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import telnyx.webrtc.telemetry.v2.ClientEvent as ProtoClientEvent

/**
 * Shared test-side decode for the opt-in protobuf wire format: one BINARY WebSocket frame
 * carries a single `telnyx.webrtc.telemetry.v2.ClientEvent` message. Decoding uses the same
 * shared mapper the candidate builds use, then re-renders the contract event as the JSON
 * notification the text path would deliver, so binary frames can be fed to the exact same
 * assertions the text path feeds. Login and control RPCs stay TEXT frames.
 */
object CallReportV2ProtobufTestSupport {
    fun telemetryNotification(bytes: ByteArray): JsonObject? = try {
        val proto = ProtoClientEvent.ADAPTER.decode(bytes)
        when (val mapped = ClientEventProtoMapper.fromProto(proto)) {
            is ProtoMappingResult.Mapped -> buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "telnyx_rtc.telemetry")
                put("params", V2Json.codec.encodeToJsonElement(ClientEvent.serializer(), mapped.value))
            }
            is ProtoMappingResult.Failed -> null
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Binary frames carry com.squareup.wire.Instant-normalized ISO-8601 timestamps: an
     * all-zero millisecond fraction is dropped by the wire round trip, so wire/capture
     * comparisons must accept same-instant spellings instead of exact text.
     */
    fun sameTimestamp(a: String?, b: String?): Boolean =
        a != null && b != null &&
            (a == b || runCatching { java.time.Instant.parse(a) == java.time.Instant.parse(b) }.getOrDefault(false))
}
