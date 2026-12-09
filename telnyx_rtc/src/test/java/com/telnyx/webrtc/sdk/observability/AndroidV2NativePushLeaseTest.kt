@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Pending push lease lifecycle: pre-call push attribution, the missed and declined
 * push-only call records (one inbound call_started before the end record), invite
 * resolution, and same-id supersession. Same harness split as the ingress suite.
 */
class AndroidV2NativePushLeaseTest {
    private fun client(id: String): TelnyxClient {
        val client = mockk<TelnyxClient>(relaxed = true)
        var sink: CallReportV2Ingress? = null
        val sequence = java.util.concurrent.atomic.AtomicLong()
        every { client.nextCallReportV2Sequence() } answers { sequence.incrementAndGet() }
        every { client.callReportV2InstanceId } returns id
        every { client.callReportV2ObservedPushProvider } returns
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        every { client.callReportV2 } answers { sink }
        every { client.callReportV2 = any() } answers {
            sink = firstArg()
            var c: Class<*>? = client.javaClass
            while (c != null) {
                val field = c.getDeclaredFields().firstOrNull { it.name == "callReportV2" }
                if (field != null) {
                    field.isAccessible = true
                    field.set(client, sink)
                    break
                }
                c = c.superclass
            }
        }
        return client
    }

    private val options = V2CaptureOptions(false, false, false, 2, 5)
    private val pushCorrelation = CallReportV2NativePushObservation.Push(
        pushId = "push-local-1", provider = "fcm", channel = "fcm_data",
        messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL)

    private fun typed(client: TelnyxClient) = client.callReportV2!!

    private fun processingStarted() = CallReportV2NativePushObservation.PushNotification(
        stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
        source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation)

    private fun processingResult() = CallReportV2NativePushObservation.PushNotification(
        stage = CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT,
        source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation,
        outcome = CallReportV2NativePushObservation.OUTCOME_ACCEPTED)

    /** Valid ISO-8601 UTC stamp so protocol assertions are real. */
    private class SteppingClock(var nowMs: Long) : com.telnyx.webrtc.mobile.shared.observability.core.v2.V2Clock {
        override fun monotonicMs() = nowMs
        override fun wallTimestamp(): String = java.time.Instant.ofEpochMilli(nowMs).toString()
    }

    private fun params(frames: List<String>) = frames.map {
        val rpc = Json.parseToJsonElement(it).jsonObject
        assertEquals("telnyx_rtc.telemetry", rpc["method"]!!.jsonPrimitive.content)
        rpc.getValue("params").jsonObject
    }

    private fun pushEvents(frames: List<JsonObject>, name: String) =
        frames.filter { it["name"]!!.jsonPrimitive.content == name }

    @Test fun `pre-call push families carry the push metadata call id via the pending lease`() = runBlocking {
        assumeTrue("typed ingress required for pre-call push attribution", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("pending-push-call"); val capture = AndroidV2Capture(client)
        try {
            val sink = typed(client)
            val pushCallId = java.util.UUID.randomUUID()
            sink.pushPendingCall(pushCallId)
            sink.pushObservation(processingStarted())
            sink.pushObservation(processingResult())
            sink.pushObservation(CallReportV2NativePushObservation.PushAttachment(
                stage = CallReportV2NativePushObservation.ATTACHMENT_STARTED,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                push = pushCorrelation, attemptId = "attempt-1"))
            // Helper-scope call_notification flows through the same pre-call attribution.
            sink.pushObservation(CallReportV2NativePushObservation.CallNotification(
                stage = CallReportV2NativePushObservation.STAGE_ACTION,
                source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
                surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
                push = pushCorrelation))
            val preCall = params(capture.capturedFrames())
            // push_notification carries both processing stages; the other families one record.
            for ((family, expected) in listOf(Pair("push_notification", 2), Pair("push_attachment", 1),
                Pair("call_notification", 1))) {
                val records = preCall.filter { it["name"]!!.jsonPrimitive.content == family }
                assertEquals(family, expected, records.size)
                assertEquals(family, expected,
                    records.count { it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content == pushCallId.toString() })
            }
            // With the pending push call resolved by a real call (normal push flow: the
            // INVITE's socket id differs), the existing SDK-wide fanout stays intact.
            val token = V2CaptureToken()
            sink.started(token, "live-call", false, false, true, options)
            sink.releasePendingPushCall(resolved = true)
            sink.pushObservation(processingStarted())
            val live = pushEvents(params(capture.capturedFrames()), "push_notification").last()
            assertEquals("live-call", live["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `missed push cleanup ends the pending lease with one answered-false call_ended`() = runBlocking {
        assumeTrue("typed ingress required for the missed push call record", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(2_000)
        val client = client("missed-push"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            val pushCallId = java.util.UUID.randomUUID()
            sink.pushPendingCall(pushCallId)
            // Drain so the pending lease begins at the clock's current value, not after a
            // later clock step races the reporting worker.
            capture.capturedFrames()
            sink.pushObservation(processingStarted())
            clock.nowMs = 2_800
            // BYE before INVITE: the remote cause classifies the record exactly like a call.
            sink.releasePendingPushCall(resolved = false,
                terminated = com.telnyx.webrtc.sdk.model.CallTerminationReason(
                    cause = "USER_BUSY", causeCode = 17, sipCode = 486, sipReason = "Busy Here"))
            val events = params(capture.capturedFrames())
            val ended = events.filter { it["name"]!!.jsonPrimitive.content == "call_ended" }
            assertEquals("exactly one callee-side record for the push call", 1, ended.size)
            val payload = ended.single()["payload"]!!.jsonObject
            assertEquals(pushCallId.toString(), ended.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("busy", payload["end_reason"]!!.jsonPrimitive.content)
            assertEquals(false, payload["answered"]!!.jsonPrimitive.boolean)
            assertEquals("new", payload["last_state"]!!.jsonPrimitive.content)
            assertEquals(486.0, payload["sip_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals(800.0, payload["duration_ms"]!!.jsonPrimitive.double, 0.0)
            // The push-only call never emitted call_started from started(), so the missed
            // cleanup starts the lease inbound once, before the decline action and the end.
            val started = events.filter { it["name"]!!.jsonPrimitive.content == "call_started" }
            assertEquals(1, started.size)
            assertEquals(pushCallId.toString(), started.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("inbound",
                started.single()["payload"]!!.jsonObject["options"]!!.jsonObject["direction"]!!.jsonPrimitive.content)
            val states = events.filter { it["name"]!!.jsonPrimitive.content == "call_state" }
            assertEquals(1, states.size)
            assertEquals("new", states.single()["payload"]!!.jsonObject["state"]!!.jsonPrimitive.content)
            assertTrue(events.indexOf(started.single()) < events.indexOf(ended.single()))
            // A4: the missed cleanup also reports the SDK decline action for the same
            // push call, attributed to the pending lease (call_id = push metadata call id).
            val action = events.filter { it["name"]!!.jsonPrimitive.content == "call_action" }.single()
            assertEquals(pushCallId.toString(), action["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("decline", action["payload"]!!.jsonObject["action"]!!.jsonPrimitive.content)
            assertFalse(action["payload"]!!.jsonObject.containsKey("interaction_source"))
            // The decline action precedes the call record it explains.
            assertTrue(events.indexOf(action) < events.indexOf(ended.single()))
            // The released identity stops receiving further push observations: a later
            // observation with no active call and no pending lease stays SDK-scoped.
            sink.pushObservation(processingResult())
            val after = pushEvents(params(capture.capturedFrames()), "push_notification").last()
            assertNull(after["ids"]!!.jsonObject["call_id"])
            // A remote cancel of an unanswered inbound call maps to remote_hangup, like
            // iOS and web: only a local teardown stays cancelled.
            val second = java.util.UUID.randomUUID()
            sink.pushPendingCall(second)
            sink.releasePendingPushCall(resolved = false,
                terminated = com.telnyx.webrtc.sdk.model.CallTerminationReason(
                    cause = "ORIGINATOR_CANCEL", causeCode = 487, sipCode = 487, sipReason = "Request Terminated"))
            val secondEvents = params(capture.capturedFrames())
            val secondEnd = secondEvents.filter { it["name"]!!.jsonPrimitive.content == "call_ended" }.last()
            assertEquals(second.toString(), secondEnd["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("remote_hangup", secondEnd["payload"]!!.jsonObject["end_reason"]!!.jsonPrimitive.content)
            val secondStarts = secondEvents.filter {
                it["name"]!!.jsonPrimitive.content == "call_started" &&
                    it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content == second.toString() }
            assertEquals(1, secondStarts.size)
            assertEquals("inbound",
                secondStarts.single()["payload"]!!.jsonObject["options"]!!.jsonObject["direction"]!!.jsonPrimitive.content)
            assertTrue(secondEvents.indexOf(secondStarts.single()) < secondEvents.indexOf(secondEnd))
            // A session teardown with no observed cause stays cancelled, not failed.
            val third = java.util.UUID.randomUUID()
            sink.pushPendingCall(third)
            sink.releasePendingPushCall(resolved = false, terminated = null)
            val thirdEnd = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content == "call_ended" }.last()
            assertEquals(third.toString(), thirdEnd["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("cancelled", thirdEnd["payload"]!!.jsonObject["end_reason"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `missed cleanup skips the decline action when the sdk api already declined the push call`() = runBlocking {
        assumeTrue("typed ingress required for the decline-action dedup", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("missed-action-dedup"); val capture = AndroidV2Capture(client)
        try {
            val sink = typed(client)
            val pushCallId = java.util.UUID.randomUUID()
            sink.pushPendingCall(pushCallId)
            capture.capturedFrames()
            // An SDK API call_action (decline) already carried this push call id: the
            // background decline flow reports its own decline through the pending lease.
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_DECLINE,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                push = pushCorrelation,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API))
            val actions = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_action" }
            assertEquals(1, actions.size)
            assertEquals(pushCallId.toString(), actions.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            // The cleanup still ends the pending lease exactly once, without a second action.
            sink.releasePendingPushCall(resolved = false, terminated = null)
            val events = params(capture.capturedFrames())
            assertEquals("no second decline action", 1, events.count { it["name"]!!.jsonPrimitive.content == "call_action" })
            assertEquals("exactly one terminal record", 1, events.count { it["name"]!!.jsonPrimitive.content == "call_ended" })
        } finally { capture.shutdown() }
    }

    @Test fun `decline push completes the pending call with one action then a rejected call_ended`() = runBlocking {
        assumeTrue("typed ingress required for the decline push call record", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(3_000)
        val client = client("decline-push-completion"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            val pushCallId = java.util.UUID.randomUUID()
            sink.pushPendingCall(pushCallId)
            capture.capturedFrames()
            // The helper observed the delivery and the notification Reject tap before the
            // decline client bound its session; both drain on the pending lease when it
            // does, so every frame carries the push metadata call_id.
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_RECEIVED,
                source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
                push = pushCorrelation))
            sink.pushObservation(CallReportV2NativePushObservation.CallNotification(
                stage = CallReportV2NativePushObservation.STAGE_ACTION,
                source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
                surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
                action = CallReportV2NativePushObservation.CALL_ACTION_DECLINE,
                push = pushCorrelation))
            // The SDK decline boundary (completeDeclinePushCallReporting before the
            // background decline disconnect): one call_action(decline), then the pending
            // lease ends with the callee rejection record.
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_DECLINE,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                push = pushCorrelation,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API))
            sink.releasePendingPushCall(resolved = false, terminated = com.telnyx.webrtc.sdk.model.CallTerminationReason(
                cause = "CALL_REJECTED", causeCode = 21))
            val events = params(capture.capturedFrames())
            val declineFlow = events.filter { it["name"]!!.jsonPrimitive.content in
                listOf("push_notification", "call_notification", "call_action", "call_ended") }
            assertEquals(listOf("push_notification", "call_notification", "call_action", "call_ended"),
                declineFlow.map { it["name"]!!.jsonPrimitive.content })
            declineFlow.forEach {
                assertEquals(pushCallId.toString(), it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            }
            val action = declineFlow.single { it["name"]!!.jsonPrimitive.content == "call_action" }
            assertEquals("decline", action["payload"]!!.jsonObject["action"]!!.jsonPrimitive.content)
            assertEquals("sdk_api", action["payload"]!!.jsonObject["interaction_source"]!!.jsonPrimitive.content)
            val ended = declineFlow.single { it["name"]!!.jsonPrimitive.content == "call_ended" }
            assertEquals("rejected", ended["payload"]!!.jsonObject["end_reason"]!!.jsonPrimitive.content)
            assertEquals("CALL_REJECTED", ended["payload"]!!.jsonObject["cause"]!!.jsonPrimitive.content)
            assertEquals(21.0, ended["payload"]!!.jsonObject["cause_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals(false, ended["payload"]!!.jsonObject["answered"]!!.jsonPrimitive.boolean)
            assertEquals("new", ended["payload"]!!.jsonObject["last_state"]!!.jsonPrimitive.content)
            assertEquals("exactly one decline action", 1,
                events.count { it["name"]!!.jsonPrimitive.content == "call_action" })
            assertEquals("exactly one terminal record", 1,
                events.count { it["name"]!!.jsonPrimitive.content == "call_ended" })
            // The declined push-only call also carries exactly one inbound call_started
            // before the end record, even though the decline action was already recorded.
            val starts = events.filter { it["name"]!!.jsonPrimitive.content == "call_started" }
            assertEquals(1, starts.size)
            assertEquals(pushCallId.toString(), starts.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("inbound",
                starts.single()["payload"]!!.jsonObject["options"]!!.jsonObject["direction"]!!.jsonPrimitive.content)
            assertTrue(events.indexOf(starts.single()) < events.indexOf(events.single {
                it["name"]!!.jsonPrimitive.content == "call_ended" }))
        } finally { capture.shutdown() }
    }

    @Test fun `invite resolution stops pre-call attribution without inventing a pending record`() = runBlocking {
        assumeTrue("typed ingress required for pre-call push attribution", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("resolved-push"); val capture = AndroidV2Capture(client)
        try {
            val sink = typed(client)
            val pushCallId = java.util.UUID.randomUUID()
            sink.pushPendingCall(pushCallId)
            sink.pushObservation(processingStarted())
            // Normal push flow: the INVITE's socket call id differs from the push call id.
            val token = V2CaptureToken()
            sink.started(token, "signaling-call", true, false, true, options)
            sink.releasePendingPushCall(resolved = true)
            val events = params(capture.capturedFrames())
            assertEquals("no record is invented for the pending call_id when the real call takes over",
                0, events.count { it["name"]!!.jsonPrimitive.content == "call_ended" &&
                    it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content == pushCallId.toString() })
            // The real call owns the only call_started: the resolved push lease never emits
            // a synthetic start, so the answered flow keeps exactly one.
            val starts = events.filter { it["name"]!!.jsonPrimitive.content == "call_started" }
            assertEquals(1, starts.size)
            assertEquals("signaling-call", starts.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            // Pre-call attribution is over: an SDK-wide observation fans out to the real call.
            sink.pushObservation(processingResult())
            val after = pushEvents(params(capture.capturedFrames()), "push_notification").last()
            assertEquals("signaling-call", after["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `same-id started supersedes the pending lease and a newer push releases the old one`() = runBlocking {
        assumeTrue("typed ingress required for pre-call push attribution", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("superseded-push"); val capture = AndroidV2Capture(client)
        try {
            val sink = typed(client)
            // Push-when-active aliasing: the real call begins under the push call id, so the
            // same-id started() supersedes the pending lease without an extra record.
            val token = V2CaptureToken()
            val aliasedPush = java.util.UUID.randomUUID()
            sink.pushPendingCall(aliasedPush)
            sink.started(token, aliasedPush.toString(), true, false, true, options)
            sink.releasePendingPushCall(resolved = true)
            assertEquals(0, params(capture.capturedFrames())
                .count { it["name"]!!.jsonPrimitive.content == "call_ended" })
            // A brand-new push while a pending lease is live releases the previous pending
            // call as a missed call (it never reached a real Call) and re-attributes to the
            // new push call id.
            val firstPush = java.util.UUID.randomUUID()
            sink.pushPendingCall(firstPush)
            capture.capturedFrames()
            sink.pushObservation(processingStarted())
            val secondPush = java.util.UUID.randomUUID()
            sink.pushPendingCall(secondPush)
            val events = params(capture.capturedFrames())
            val superseded = events.filter { it["name"]!!.jsonPrimitive.content == "call_ended" }
            assertEquals(1, superseded.size)
            assertEquals(firstPush.toString(), superseded.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("cancelled", superseded.single()["payload"]!!.jsonObject["end_reason"]!!.jsonPrimitive.content)
            sink.pushObservation(processingStarted())
            val latest = pushEvents(params(capture.capturedFrames()), "push_notification").last()
            assertEquals(secondPush.toString(), latest["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
}
