package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.*
import com.telnyx.webrtc.mobile.shared.observability.proto.V2ProtobufFrameCodec
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Device 2026-12-02: partial push contexts failed protobuf encoding and were silently lost. */
class CallReportV2PushContextCompletionTest {
    private fun encodes(obs: CallReportV2NativePushObservation): String {
        val payload = decodeNativePushV2(obs.wireFamily(), obs.wirePayload { "obs-1" }.toString())
            ?: return "decode failed"
        val event = ClientEvent(SchemaVersion.V_2_1, 1, "2026-12-02T17:24:38.000Z", LoginType.SIP_CREDENTIALS,
            ClientInfo(ClientInfoEnvironment.DEVELOPMENT, ClientInfoSdk.ANDROID, "3.8.2", ClientInfoOs.ANDROID, "17", "Android-3.8.2"),
            KnownIds(UUID.randomUUID().toString(), null, null, UUID.randomUUID().toString(), null, null), payload, 1L)
        return V2ProtobufFrameCodec().encode(event).toString()
    }

    private val partials = listOf(
        CallReportV2NativePushObservation.CallAction(
            action = CallReportV2NativePushObservation.CALL_ACTION_DECLINE,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            push = CallReportV2NativePushObservation.Push(pushId = "p-1",
                messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL),
            interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API),
        CallReportV2NativePushObservation.PushNotification(
            stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            push = CallReportV2NativePushObservation.Push(pushId = "p-1",
                messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL)))

    @Test
    fun `partial push contexts fail protobuf before completion and encode after it`() {
        partials.forEach { obs ->
            assertTrue(encodes(obs).contains("is required"), "precondition: ${obs.wireFamily()} partial context fails")
            assertTrue(encodes(obs.withCompletedPush(null)).startsWith("Ok("), "${obs.wireFamily()} completed encodes")
        }
    }

    @Test
    fun `completion reuses the fields the delivery already observed`() {
        val known = CallReportV2NativePushObservation.Push(pushId = "p-1", providerMessageId = "0:abc",
            provider = "fcm", channel = "fcm_notification", messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_MISSED_CALL)
        val ctx = partials[0].withCompletedPush(known).pushContext!!
        assertEquals("fcm_notification", ctx.channel)
        assertEquals("0:abc", ctx.providerMessageId)
        assertEquals(CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL, ctx.messageKind, "own fields win")
    }

    @Test
    fun `a context without push_id is dropped, never invented`() {
        val obs = CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_ACTION,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            push = CallReportV2NativePushObservation.Push(provider = "fcm"))
        assertNull(obs.withCompletedPush(null).pushContext)
    }
}
