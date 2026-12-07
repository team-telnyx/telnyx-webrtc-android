@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.common.notification

import com.google.gson.JsonObject
import com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The helper's genuinely observed boundaries map to the six native-push families with
 * exact typed fields: FCM receipt, token state without token values, deletion diagnostic
 * without attribution, presentation request/result, real receiver actions, and removal
 * requests. Nothing here invents a swipe, a click, or a delivery; the wire encoding of
 * these SDK-owned facts is asserted in the telnyx_rtc module tests.
 */
class NativePushHelperObservationsTest {

    @Test fun `fcm receipt carries the callback identity without payload content`() {
        val observation = NativePushHelperObservations.receipt(
            "push-1", MyFirebaseMessagingService.CHANNEL_FCM_DATA,
            CallReportV2NativePushObservation.MESSAGE_KIND_MISSED_CALL, "message-id-1")
        assertEquals(CallReportV2NativePushObservation.STAGE_RECEIVED, observation.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK, observation.source)
        val push = requireNotNull(observation.push)
        assertEquals("push-1", push.pushId)
        assertEquals("message-id-1", push.providerMessageId)
        assertEquals("fcm", push.provider)
        assertEquals("fcm_data", push.channel)
        assertEquals("missed_call", push.messageKind)
        assertNull(observation.extraJson)
        assertNull(observation.outcome)
    }

    @Test fun `receipt keeps an explicit message kind and never guesses an unknown one`() {
        val observation = NativePushHelperObservations.receipt(
            "push-2", MyFirebaseMessagingService.CHANNEL_FCM_NOTIFICATION,
            CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL, null)
        assertEquals("incoming_call", requireNotNull(observation.push).messageKind)
        assertEquals("fcm_notification", requireNotNull(observation.push).channel)
        assertNull(requireNotNull(observation.push).providerMessageId)
        assertEquals("received", observation.stage)
        // An unknown kind stays absent: production never infers a kind it was not given.
        val unknown = NativePushHelperObservations.receipt(
            "push-5", MyFirebaseMessagingService.CHANNEL_FCM_NOTIFICATION, null, null)
        assertNull(requireNotNull(unknown.push).messageKind)
    }

    @Test fun `token states never carry token values`() {
        val available = NativePushHelperObservations.tokenAvailable()
        assertEquals("token_available", available.state)
        assertEquals("fcm_callback", available.source)
        assertEquals("fcm", available.provider)
        assertNull(available.outcome)
        assertNull(available.reason)
        val unavailable = NativePushHelperObservations.tokenUnavailable()
        assertEquals("token_unavailable", unavailable.state)
        assertEquals("integration_observed_no_usable_token", unavailable.reason)
    }

    @Test fun `deletion diagnostic has no push attribution, ids or counts`() {
        val observation = NativePushHelperObservations.fcmDeleted()
        assertEquals("fcm_messages_deleted", observation.kind)
        assertEquals("fcm_callback", observation.source)
        assertNull(observation.push)
        assertNull(observation.outcome)
        assertNull(observation.extraJson)
        assertNull(observation.durationMs)
        assertNull(observation.action)
    }

    @Test fun `presentation request and result observe the api boundary`() {
        val requested = NativePushHelperObservations.presentationRequested(
            CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE, "push-3",
            CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL)
        assertEquals(CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED, requested.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API, requested.source)
        assertEquals("android_callstyle", requested.surface)
        assertEquals("telnyx_common", requested.uiOwner)
        assertEquals("push-3", requireNotNull(requested.push).pushId)
        assertNull(requested.outcome)
        assertNull(requested.durationMs)

        val result = NativePushHelperObservations.presentationResult(
            CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
            CallReportV2NativePushObservation.OUTCOME_SUCCEEDED, null, 0.0, "push-3",
            CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL)
        assertEquals(CallReportV2NativePushObservation.STAGE_PRESENTATION_RESULT, result.stage)
        assertEquals("succeeded", result.outcome)
        assertEquals(0.0, requireNotNull(result.durationMs), 0.0)
        val failed = NativePushHelperObservations.presentationResult(
            CallReportV2NativePushObservation.SURFACE_ANDROID_NOTIFICATION,
            CallReportV2NativePushObservation.OUTCOME_FAILED, "SecurityException", null, null, null)
        assertEquals("failed", failed.outcome)
        assertEquals("SecurityException", failed.reason)
        assertNull(failed.durationMs)
        assertNull(failed.push)
    }

    @Test fun `removal request stays a request without outcome inference`() {
        val cleanup = NativePushHelperObservations.cleanupRemoval(
            "push-4", CallReportV2NativePushObservation.MESSAGE_KIND_ANSWERED_ELSEWHERE)
        assertEquals(CallReportV2NativePushObservation.STAGE_REMOVAL_REQUESTED, cleanup.stage)
        assertEquals("answered_elsewhere", cleanup.reason)
        assertEquals("push-4", requireNotNull(cleanup.push).pushId)
        val bare = NativePushHelperObservations.removalRequested(null)
        assertEquals(CallReportV2NativePushObservation.STAGE_REMOVAL_REQUESTED, bare.stage)
        assertNull(bare.reason)
        assertNull(bare.surface)
        assertNull(bare.uiOwner)
    }

    @Test fun `decline and cleanup removal requests carry the helper push correlation`() {
        val decline = NativePushHelperObservations.removalRequested(
            CallReportV2NativePushObservation.CALL_ACTION_DECLINE, "push-decline-1")
        assertEquals(CallReportV2NativePushObservation.STAGE_REMOVAL_REQUESTED, decline.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API, decline.source)
        assertEquals("decline", decline.reason)
        val declinePush = requireNotNull(decline.push)
        assertEquals("push-decline-1", declinePush.pushId)
        assertEquals("fcm", declinePush.provider)

        val cleanup = NativePushHelperObservations.cleanupRemoval(
            "push-cleanup-1", CallReportV2NativePushObservation.MESSAGE_KIND_MISSED_CALL)
        assertEquals(CallReportV2NativePushObservation.STAGE_REMOVAL_REQUESTED, cleanup.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API, cleanup.source)
        assertEquals("missed_call", cleanup.reason)
        assertEquals("push-cleanup-1", requireNotNull(cleanup.push).pushId)

        // No minted correlation -> none invented.
        assertNull(NativePushHelperObservations.removalRequested("decline", null).push)
    }

    @Test fun `receiver actions map to real callbacks with stable action ids`() {
        val answer = NativePushHelperObservations.action(
            CallReportV2NativePushObservation.CALL_ACTION_ANSWER,
            CallNotificationReceiver.ACTION_ID_ANSWER_INCOMING,
            "push-6", CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE)
        assertEquals(CallReportV2NativePushObservation.STAGE_ACTION, answer.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API, answer.source)
        assertEquals("answer", answer.action)
        assertEquals("answer_incoming", answer.actionId)
        assertEquals("telnyx_common", answer.uiOwner)
        assertEquals(CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE, answer.surface)
        assertEquals("push-6", requireNotNull(answer.push).pushId)
        assertNull(answer.outcome)
        // Surface and correlation stay absent when the notification did not carry them.
        val legacySurface = NativePushHelperObservations.action(
            CallReportV2NativePushObservation.CALL_ACTION_DECLINE,
            CallNotificationReceiver.ACTION_ID_REJECT_INCOMING)
        assertNull(legacySurface.surface)
        assertNull(legacySurface.push)
        val end = NativePushHelperObservations.action(
            CallReportV2NativePushObservation.CALL_ACTION_END,
            CallNotificationReceiver.ACTION_ID_END_ONGOING)
        assertEquals("end", end.action)
        assertEquals("end_ongoing", end.actionId)
    }

    @Test fun `cleanup observations carry the incoming push id extra when known`() {
        val receipt = NativePushHelperObservations.receipt(
            "push-cleanup-2", MyFirebaseMessagingService.CHANNEL_FCM_DATA,
            CallReportV2NativePushObservation.MESSAGE_KIND_MISSED_CALL, "message-id-2", "incoming-7")
        val receiptExtra = requireNotNull(receipt.extraJson)
        assertEquals("incoming-7",
            com.google.gson.JsonParser.parseString(receiptExtra).asJsonObject
                .get(EXTRA_KEY_INCOMING_PUSH_ID).asString)

        val removal = NativePushHelperObservations.cleanupRemoval(
            "push-cleanup-3", CallReportV2NativePushObservation.MESSAGE_KIND_ANSWERED_ELSEWHERE, "incoming-8")
        val removalExtra = requireNotNull(removal.extraJson)
        assertEquals("incoming-8",
            com.google.gson.JsonParser.parseString(removalExtra).asJsonObject
                .get(EXTRA_KEY_INCOMING_PUSH_ID).asString)

        // Without a mapping the key is omitted entirely, never synthesized.
        val bareReceipt = NativePushHelperObservations.receipt(
            "push-cleanup-4", MyFirebaseMessagingService.CHANNEL_FCM_DATA,
            CallReportV2NativePushObservation.MESSAGE_KIND_MISSED_CALL, null)
        assertNull(bareReceipt.extraJson)
        val bareRemoval = NativePushHelperObservations.cleanupRemoval(
            "push-cleanup-5", CallReportV2NativePushObservation.MESSAGE_KIND_MISSED_CALL)
        assertNull(bareRemoval.extraJson)
    }

    @Test fun `incoming pushes are unaffected and extra merging preserves existing keys`() {
        // An incoming_call receipt carries no incoming_push_id extra of its own.
        val incoming = NativePushHelperObservations.receipt(
            "push-incoming-1", MyFirebaseMessagingService.CHANNEL_FCM_NOTIFICATION,
            CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL, "message-id-3")
        assertNull(incoming.extraJson)

        // Merging keeps pre-existing extra keys.
        val merged = requireNotNull(
            extraWithIncomingPushId("""{"custom_kind":"replayed"}""", "incoming-9"))
        val extra = com.google.gson.JsonParser.parseString(merged).asJsonObject
        assertEquals("replayed", extra.get("custom_kind").asString)
        assertEquals("incoming-9", extra.get(EXTRA_KEY_INCOMING_PUSH_ID).asString)

        // Absent or malformed existing extra never breaks the correlation.
        assertEquals("""{"incoming_push_id":"incoming-10"}""",
            extraWithIncomingPushId(null, "incoming-10"))
        assertEquals("incoming-10",
            com.google.gson.JsonParser.parseString(
                requireNotNull(extraWithIncomingPushId("not-json", "incoming-10"))
            ).asJsonObject.get(EXTRA_KEY_INCOMING_PUSH_ID).asString)

        // No incoming push id to add: the original extra is untouched.
        assertTrue(extraWithIncomingPushId("""{"custom_kind":"replayed"}""", null).let { json ->
            com.google.gson.JsonParser.parseString(json).asJsonObject
                .has(EXTRA_KEY_INCOMING_PUSH_ID).not()
        })
    }

    @Test fun `coverage declares what the helper instruments and leaves dismissal unset`() {
        val declared = NativePushHelperObservations.coverage(
            CallReportV2NativePushObservation.SURFACE_ANDROID_NOTIFICATION)
        assertEquals(CallReportV2NativePushObservation.STAGE_CONFIGURED, declared.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, declared.source)
        val instrumentation = requireNotNull(declared.instrumentation)
        assertEquals("instrumented", instrumentation.receipt)
        assertEquals("instrumented", instrumentation.presentation)
        assertEquals("instrumented", instrumentation.actions)
        assertNull(instrumentation.dismissal)
        assertNull(declared.customUi)
    }
}
