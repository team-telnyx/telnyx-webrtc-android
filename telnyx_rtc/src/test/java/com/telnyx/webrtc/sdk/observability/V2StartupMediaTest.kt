@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.lib.MediaStreamTrack
import com.telnyx.webrtc.lib.RtpCapabilities
import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** W43 (JS parity group 7): sdk_created permissions, devices and RTP capabilities. */
class V2StartupMediaTest {
    private fun capabilities(): RtpCapabilities {
        val opus = RtpCapabilities.CodecCapability().apply {
            mimeType = "audio/opus"; clockRate = 48000; numChannels = 2; kind = MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO
            parameters = linkedMapOf("minptime" to "10", "useinbandfec" to "1")
        }
        val pcmu = RtpCapabilities.CodecCapability().apply {
            mimeType = "audio/PCMU"; clockRate = 8000; numChannels = 1; parameters = emptyMap()
        }
        val ext = RtpCapabilities.HeaderExtensionCapability::class.java
            .getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance("urn:ietf:params:rtp-hdrext:ssrc-audio-level", 1, false)
        return RtpCapabilities::class.java.getDeclaredConstructor(List::class.java, List::class.java)
            .apply { isAccessible = true }
            .newInstance(listOf(opus, pcmu), listOf(ext))
    }

    @Test fun `capabilities map codecs and header extensions in the JS shape`() {
        val mapped = V2StartupMedia.capabilities(mapOf("audio_send" to capabilities(), "video_send" to null))
        assertEquals(setOf("audio_send"), mapped.keys)
        val send = mapped["audio_send"]!!.jsonObject
        val codecs = send["codecs"]!!.jsonArray.map { it.jsonObject }
        assertEquals("audio/opus", codecs[0]["mime_type"]!!.jsonPrimitive.content)
        assertEquals(48000, codecs[0]["clock_rate"]!!.jsonPrimitive.int)
        assertEquals(2, codecs[0]["channels"]!!.jsonPrimitive.int)
        assertEquals("minptime=10;useinbandfec=1", codecs[0]["sdp_fmtp_line"]!!.jsonPrimitive.content)
        // No fmtp parameters: the line is absent, like the JS capability.
        assertNull(codecs[1]["sdp_fmtp_line"])
        assertEquals(listOf("urn:ietf:params:rtp-hdrext:ssrc-audio-level"),
            send["header_extensions"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun `devices use the JS media device fields`() {
        val listed = V2StartupMedia.deviceList(listOf(
            V2AudioDevice("android:1:input", "microphone", true),
            V2AudioDevice("android:2:output", "speaker", false),
            V2AudioDevice("android:2:output", "speaker", false)))
        assertEquals(2, listed.size)
        assertEquals(setOf("device_id", "kind", "label"), listed[0].jsonObject.keys)
        assertEquals(listOf("audioinput", "audiooutput"), listed.map { it.jsonObject["kind"]!!.jsonPrimitive.content })
    }

    @Test fun `sdk created carries the startup media facts and they survive the typed protobuf`() = runBlocking {
        val client = mockk<TelnyxClient>(relaxed = true)
        var sink: CallReportV2Ingress? = null
        val sequence = java.util.concurrent.atomic.AtomicLong()
        every { client.nextCallReportV2Sequence() } answers { sequence.incrementAndGet() }
        every { client.callReportV2InstanceId } returns "startup-media"
        every { client.callReportV2ObservedPushProvider } returns
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        every { client.callReportV2 } answers { sink }
        every { client.callReportV2 = any() } answers { sink = firstArg() }
        val media = buildJsonObject {
            put("microphone_permission", "granted"); put("camera_permission", "denied")
            put("devices", V2StartupMedia.deviceList(listOf(V2AudioDevice("android:1:input", "microphone", true))))
            put("rtp_capabilities", V2StartupMedia.capabilities(mapOf("audio_receive" to capabilities())))
        }
        val capture = AndroidV2Capture(client, constructing = true, startupMedia = { media })
        try {
            client.callReportV2!!.creationFinished(12)
            val frame = capture.capturedFrames().map { Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject }
                .single { it["name"]!!.jsonPrimitive.content == "sdk_created" }
            val extra = frame["payload"]!!.jsonObject["extra"]!!.jsonObject
            for (key in media.keys) assertEquals(key, media[key], extra[key])
            val event = com.telnyx.webrtc.mobile.shared.observability.contract.v2.V2Json.codec.decodeFromJsonElement(
                com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientEvent.serializer(), frame)
            val proto = com.telnyx.webrtc.mobile.shared.observability.proto.ClientEventProtoMapper.toProto(event)
            assertTrue("$proto", proto is com.telnyx.webrtc.mobile.shared.observability.proto.ProtoMappingResult.Mapped)
            val bytes = (proto as com.telnyx.webrtc.mobile.shared.observability.proto.ProtoMappingResult.Mapped).value.encode()
            val back = CallReportV2ProtobufTestSupport.telemetryNotification(bytes)!!["params"]!!.jsonObject
            val backExtra = back["payload"]!!.jsonObject["extra"]!!.jsonObject
            for (key in media.keys) assertEquals(key, media[key], backExtra[key])
        } finally { capture.shutdown() }
    }
}
