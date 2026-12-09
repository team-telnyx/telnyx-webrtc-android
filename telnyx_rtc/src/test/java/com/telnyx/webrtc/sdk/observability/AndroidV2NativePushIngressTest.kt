@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.Call
import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.model.CallState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * SDK-owned typed native-push facts: exact six-family wire vocabulary, honest
 * absence vs observed zero/false, per-observation identity, the existing SDK-wide
 * per-active-call fanout rule, and a runtime without the typed decoders reporting
 * with legacy reporting intact. Variant-specific expectations are guarded with
 * Assume so the same harness is exercised by the parent on both variants.
 */
class AndroidV2NativePushIngressTest {
    private fun client(id: String): TelnyxClient {
        val client = mockk<TelnyxClient>(relaxed = true)
        var sink: CallReportV2Ingress? = null
        val sequence = java.util.concurrent.atomic.AtomicLong()
        every { client.nextCallReportV2Sequence() } answers { sequence.incrementAndGet() }
        every { client.callReportV2InstanceId } returns id
every { client.callReportV2ObservedPushProvider } returns
        com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        every { client.callReportV2 } answers { sink }
        // Real callOriginal paths (e.g. recordCallReportV2NativePushObservation) read the
        // actual backing field, not the mocked getter, so keep both in sync here.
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
    private val correlation = CallReportV2NativePushObservation.Push(
        pushId = "push-0002", provider = "fcm", channel = "fcm_data",
        messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL)
    private val observationCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** Fresh observation identity per invocation, so no two payloads share one id. */
    private fun payload(observation: CallReportV2NativePushObservation): JsonObject =
        observation.wirePayload { "obs-${observationCounter.incrementAndGet()}" }
            .let { Json.parseToJsonElement(it.toString()).jsonObject }

    /** Frames arrive as JSON-RPC envelopes; params carry the telemetry record itself. */
    private fun params(frames: List<String>) = frames.map {
        val rpc = Json.parseToJsonElement(it).jsonObject
        assertEquals("telnyx_rtc.telemetry", rpc["method"]!!.jsonPrimitive.content)
        rpc.getValue("params").jsonObject
    }

    private fun typed(client: TelnyxClient) = client.callReportV2!!
    private val pushCorrelation = CallReportV2NativePushObservation.Push(
        pushId = "push-local-1", provider = "fcm", channel = "fcm_data",
        messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL)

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

    private fun pushEvents(frames: List<JsonObject>, name: String) =
        frames.filter { it["name"]!!.jsonPrimitive.content == name }

    @Test fun `six families encode the exact pinned family names and typed fields`() {
        val push = payload(CallReportV2NativePushObservation.PushNotification(
            stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = correlation))
        assertEquals("push_notification", CallReportV2NativePushObservation.PushNotification(
            CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
            CallReportV2NativePushObservation.SOURCE_SDK_ENTRY).wireFamily())
        assertEquals("processing_started", push["stage"]!!.jsonPrimitive.content)
        assertEquals("sdk_entry", push["observation_source"]!!.jsonPrimitive.content)
        assertEquals("push-0002", push["push"]!!.jsonObject["push_id"]!!.jsonPrimitive.content)
        assertEquals("fcm", push["push"]!!.jsonObject["provider"]!!.jsonPrimitive.content)
        assertEquals("incoming_call", push["push"]!!.jsonObject["message_kind"]!!.jsonPrimitive.content)

        val notification = payload(CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_CONFIGURED,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
            uiOwner = CallReportV2NativePushObservation.UI_OWNER_TELNYX_COMMON,
            customUi = false,
            instrumentation = CallReportV2NativePushObservation.Instrumentation(
                receipt = CallReportV2NativePushObservation.INSTRUMENTED,
                presentation = CallReportV2NativePushObservation.INSTRUMENTED,
                actions = CallReportV2NativePushObservation.HOST_REPORTED,
                dismissal = CallReportV2NativePushObservation.UNAVAILABLE)))
        assertEquals("call_notification", CallReportV2NativePushObservation.CallNotification(
            CallReportV2NativePushObservation.STAGE_CONFIGURED,
            CallReportV2NativePushObservation.SOURCE_SDK_ENTRY).wireFamily())
        assertEquals("android_callstyle", notification["surface"]!!.jsonPrimitive.content)
        assertEquals("telnyx_common", notification["ui_owner"]!!.jsonPrimitive.content)
        assertFalse(notification["custom_ui"]!!.jsonPrimitive.boolean)
        assertEquals("instrumented", notification["instrumentation"]!!.jsonObject["receipt"]!!.jsonPrimitive.content)
        assertEquals("host_reported", notification["instrumentation"]!!.jsonObject["actions"]!!.jsonPrimitive.content)

        val attachment = payload(CallReportV2NativePushObservation.PushAttachment(
            stage = CallReportV2NativePushObservation.ATTACHMENT_RESULT,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            outcome = CallReportV2NativePushObservation.OUTCOME_SUCCEEDED,
            attemptId = "attempt-0001", push = correlation))
        assertEquals("push_attachment", CallReportV2NativePushObservation.PushAttachment(
            CallReportV2NativePushObservation.ATTACHMENT_STARTED,
            CallReportV2NativePushObservation.SOURCE_SDK_ENTRY).wireFamily())
        assertEquals("succeeded", attachment["outcome"]!!.jsonPrimitive.content)
        assertEquals("attempt-0001", attachment["attempt_id"]!!.jsonPrimitive.content)

        val action = payload(CallReportV2NativePushObservation.CallAction(
            action = CallReportV2NativePushObservation.CALL_ACTION_ANSWER,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            push = correlation,
            interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API))
        assertEquals("call_action", CallReportV2NativePushObservation.CallAction(
            CallReportV2NativePushObservation.CALL_ACTION_ANSWER,
            CallReportV2NativePushObservation.SOURCE_SDK_ENTRY).wireFamily())
        assertEquals("answer", action["action"]!!.jsonPrimitive.content)
        assertEquals("sdk_api", action["interaction_source"]!!.jsonPrimitive.content)

        val registration = payload(CallReportV2NativePushObservation.PushRegistration(
            state = CallReportV2NativePushObservation.REGISTRATION_TOKEN_AVAILABLE,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            provider = "fcm"))
        assertEquals("push_registration", CallReportV2NativePushObservation.PushRegistration(
            CallReportV2NativePushObservation.REGISTRATION_CONFIGURED,
            CallReportV2NativePushObservation.SOURCE_SDK_ENTRY).wireFamily())
        assertEquals("token_available", registration["state"]!!.jsonPrimitive.content)

        val diagnostic = payload(CallReportV2NativePushObservation.PushDiagnostic(
            kind = CallReportV2NativePushObservation.DIAGNOSTIC_FCM_MESSAGES_DELETED,
            source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK))
        assertEquals("push_diagnostic", CallReportV2NativePushObservation.PushDiagnostic(
            CallReportV2NativePushObservation.DIAGNOSTIC_FCM_MESSAGES_DELETED,
            CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK).wireFamily())
        assertEquals("fcm_messages_deleted", diagnostic["kind"]!!.jsonPrimitive.content)
        assertNull(diagnostic["push"])
        assertFalse(diagnostic.toString().contains("count"))
    }

    @Test fun `absent fields stay absent and observed zero false survive with future strings`() {
        val processing = payload(CallReportV2NativePushObservation.PushNotification(
            stage = CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT,
            source = "future_source", outcome = CallReportV2NativePushObservation.OUTCOME_ACCEPTED,
            durationMs = 0.0, extraJson = """{"note":"future-value","nested":{"flag":true,"n":2.5,"nil":null,"list":[1,2]}}"""))
        assertFalse(processing.containsKey("app_state"))
        assertFalse(processing.containsKey("reason"))
        assertFalse(processing.containsKey("push"))
        assertEquals(0.0, processing["duration_ms"]!!.jsonPrimitive.double, 0.0)
        assertEquals("future_source", processing["observation_source"]!!.jsonPrimitive.content)
        val extra = processing["extra"]!!.jsonObject
        assertEquals("future-value", extra["note"]!!.jsonPrimitive.content)
        assertTrue(extra["nested"]!!.jsonObject["flag"]!!.jsonPrimitive.boolean)
        assertEquals(2.5, extra["nested"]!!.jsonObject["n"]!!.jsonPrimitive.double, 0.0)
        assertTrue(extra["nested"]!!.jsonObject["nil"] is kotlinx.serialization.json.JsonNull)
        assertEquals(2, extra["nested"]!!.jsonObject["list"]!!.jsonArray.size)

        val presentation = payload(CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_RESULT,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            customUi = false, outcome = CallReportV2NativePushObservation.OUTCOME_SUCCEEDED,
            durationMs = 0.0))
        assertFalse(presentation["custom_ui"]!!.jsonPrimitive.booleanOrNull!!)
        assertFalse(presentation.containsKey("ui_owner"))
        assertFalse(presentation.containsKey("action_id"))
        assertFalse(presentation.containsKey("instrumentation"))
    }

    @Test fun `observation identity is fresh per observation and host supplied ids are preserved`() {
        val observation = CallReportV2NativePushObservation.CallAction(
            action = CallReportV2NativePushObservation.CALL_ACTION_END,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API)
        val first = payload(observation)["observation_id"]!!.jsonPrimitive.content
        val second = payload(observation)["observation_id"]!!.jsonPrimitive.content
        assertNotEquals(first, second)
        val named = observation.copy(observationId = "host-obs-1")
        assertEquals("host-obs-1", payload(named)["observation_id"]!!.jsonPrimitive.content)
        assertEquals("call_action", named.wireFamily())
    }

    @Test fun `capture without typed decoders reports typed support unavailable once and keeps legacy push reporting`() = runBlocking {
        assumeFalse("runtimes without the typed decoders report typed observations unavailable",
            NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("push-unavailable"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val callId = java.util.UUID.randomUUID()
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY))
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_ANSWER,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API))
            val logs = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(1, logs.size)
            val unavailable = logs.single()["payload"]!!.jsonObject
            assertEquals("native_push_typed_unavailable", unavailable["message"]!!.jsonPrimitive.content)
            val details = unavailable["details"]!!.jsonObject
            assertTrue(details["message"]!!.jsonPrimitive.content.contains("unavailable"))
            assertFalse(unavailable.keys.contains("push_notification"))
            assertFalse(unavailable.keys.contains("call_action"))

            // Legacy reporting stays the producer of record on runtimes without typed decoders.
            sink.pushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                observedAtEpochMs = 1_000, observedAtMonotonicMs = 10))
            val legacy = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(2, legacy.size)
            assertEquals("push_received", legacy.last()["payload"]!!.jsonObject["details"]!!.jsonObject["fact"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `typed observations never block business paths and keep old API intact`() {
        val client = client("push-isolated")
        every { client.recordCallReportV2NativePushObservation(any(), any(), any()) } answers { callOriginal() }
        every { client.recordCallReportV2PushEvent(any()) } answers { callOriginal() }
        // No reporting owner installed: both the legacy and typed host hooks are no-ops.
        client.recordCallReportV2NativePushObservation(CallReportV2NativePushObservation.PushNotification(
            stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY))
        client.recordCallReportV2PushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED,
            java.util.UUID.randomUUID()))
        // A throwing reporting owner is contained by the client hook, never call handling,
        // and the hook really did forward the observation to the live owner.
        val typedCalls = mutableListOf<CallReportV2NativePushObservation>()
        val legacyCalls = mutableListOf<CallReportV2PushEvent>()
        client.callReportV2 = mockk<CallReportV2Ingress>(relaxed = true).apply {
            every { pushObservation(capture(typedCalls), any(), any()) } throws IllegalStateException("telemetry-only")
            every { pushEvent(capture(legacyCalls)) } throws IllegalStateException("telemetry-only")
        }
        client.recordCallReportV2NativePushObservation(CallReportV2NativePushObservation.PushNotification(
            stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY))
        client.recordCallReportV2PushEvent(CallReportV2PushEvent(CallReportV2PushEvent.Fact.PUSH_RECEIVED,
            java.util.UUID.randomUUID()))
        assertEquals(1, typedCalls.size)
        assertEquals(1, legacyCalls.size)
        client.callReportV2 = null
    }

    @Test fun `run without typed decoders keeps push milestones absent from typed ingress on the live call`() = runBlocking {
        assumeFalse("runtimes without the typed decoders keep legacy milestones as the producer of record",
            NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("push-lease"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "push-call", true, false, true, options)
            sink.pushObservation(CallReportV2NativePushObservation.PushAttachment(
                stage = CallReportV2NativePushObservation.ATTACHMENT_STARTED,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                attemptId = "attempt-1"))
            val events = params(capture.capturedFrames())
            assertEquals(0, events.count { it["name"]!!.jsonPrimitive.content == "push_attachment" })
            assertEquals(1, events.count { it["name"]!!.jsonPrimitive.content == "call_started" })
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_ANSWER,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API), token = token)
            val after = params(capture.capturedFrames())
            assertEquals(0, after.count { it["name"]!!.jsonPrimitive.content == "call_action" })
            val staleToken = V2CaptureToken()
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_END,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API), token = staleToken)
            assertEquals(0, params(capture.capturedFrames()).count { it["name"]!!.jsonPrimitive.content == "call_action" })
        } finally { capture.shutdown() }
    }

    @Test fun `candidate variant maps attach start and call action to typed records`() = runBlocking {
        assumeTrue("candidate runtime required for typed ingress", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val client = client("push-typed-boundary"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "push-call", true, false, true, options)
            sink.pushObservation(CallReportV2NativePushObservation.PushAttachment(
                stage = CallReportV2NativePushObservation.ATTACHMENT_STARTED,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                attemptId = "attempt-1"))
            val events = params(capture.capturedFrames())
            val attachments = events.filter { it["name"]!!.jsonPrimitive.content == "push_attachment" }
            assertEquals(1, attachments.size)
            assertEquals("push-call", attachments.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("attempt-1",
                attachments.single()["payload"]!!.jsonObject["attempt_id"]!!.jsonPrimitive.content)
            val startedId = attachments.single()["payload"]!!.jsonObject["observation_id"]!!.jsonPrimitive.content
            assertTrue(startedId.isNotBlank())
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_ANSWER,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API), token = token)
            val actions = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "call_action" }
            assertEquals(1, actions.size)
            assertEquals("push-call", actions.single()["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertEquals("answer", actions.single()["payload"]!!.jsonObject["action"]!!.jsonPrimitive.content)
            val staleToken = V2CaptureToken()
            sink.pushObservation(CallReportV2NativePushObservation.CallAction(
                action = CallReportV2NativePushObservation.CALL_ACTION_END,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
                interactionSource = CallReportV2NativePushObservation.INTERACTION_SDK_API), token = staleToken)
            assertEquals(1, params(capture.capturedFrames()).count { it["name"]!!.jsonPrimitive.content == "call_action" })
        } finally { capture.shutdown() }
    }

    @Test fun `call state boundaries keep the existing non push reporting intact`() = runBlocking {
        val client = client("push-regression"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            val token = V2CaptureToken()
            sink.started(token, "call", false, false, true, options)
            sink.state(token, CallState.ACTIVE)
            val events = params(capture.capturedFrames())
            assertTrue(events.any { it["name"]!!.jsonPrimitive.content == "call_state" })
            assertFalse(events.any { it["name"]!!.jsonPrimitive.content == "push_notification" })
            assertFalse(events.any { it["name"]!!.jsonPrimitive.content == "call_action" })
        } finally { capture.shutdown() }
    }

    @Test fun `sdk captured stages pair duration from boundary monotonic values`() = runBlocking {
        assumeTrue("candidate runtime required for typed ingress", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(1_000)
        val client = client("pair-durations"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation))
            clock.nowMs = 1_400
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation,
                outcome = CallReportV2NativePushObservation.OUTCOME_ACCEPTED))
            val results = pushEvents(params(capture.capturedFrames()), "push_notification")
            assertEquals(2, results.size)
            assertEquals(400.0, results.last()["payload"]!!.jsonObject["duration_ms"]!!.jsonPrimitive.double, 0.0)
            assertEquals("1970-01-01T00:00:01.400Z", results.last()["timestamp"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `unknown push correlation never pairs and explicit zero stays present`() = runBlocking {
        assumeTrue("candidate runtime required for typed ingress", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(2_000)
        val client = client("pair-nulls"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY))
            clock.nowMs = 2_500
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY))
            val results = pushEvents(params(capture.capturedFrames()), "push_notification")
            assertEquals(2, results.size)
            assertNull(results.last()["payload"]!!.jsonObject["duration_ms"])
            clock.nowMs = 3_000
            sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT,
                source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation,
                durationMs = 0.0))
            val explicit = pushEvents(params(capture.capturedFrames()), "push_notification").last()
            assertEquals(0.0, explicit["payload"]!!.jsonObject["duration_ms"]!!.jsonPrimitive.double, 0.0)
        } finally { capture.shutdown() }
    }

    @Test fun `sdk wide observations fan out once per active call sharing identity`() = runBlocking {
        assumeTrue("candidate runtime required for typed ingress", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(5_000)
        val client = client("fanout-identity"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            val first = V2CaptureToken(); val second = V2CaptureToken()
            sink.started(first, "call-a", false, false, true, options)
            sink.started(second, "call-b", true, false, false, options)
            sink.pushObservation(processingStarted())
            val copies = pushEvents(params(capture.capturedFrames()), "push_notification")
            assertEquals(2, copies.size)
            assertEquals(listOf("call-a", "call-b"),
                copies.map { it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content }.sorted())
            val observationIds = copies.map { it["payload"]!!.jsonObject["observation_id"]!!.jsonPrimitive.content }
            assertEquals(observationIds[0], observationIds[1])
            val sequences = copies.map { it["sequence"]!!.jsonPrimitive.long }
            assertNotEquals(sequences[0], sequences[1])
            // Actual ended seam: both calls reach terminal teardown, so the same SDK-wide
            // observation then lands on zero active calls as one explicit SDK-scope record.
            sink.state(first, CallState.DONE())
            sink.peerClosing(first, null)
            sink.state(second, CallState.DONE())
            sink.peerClosing(second, null)
            sink.pushObservation(processingResult())
            val afterEnd = pushEvents(params(capture.capturedFrames()), "push_notification")
            assertEquals(3, afterEnd.size)
            val solo = afterEnd.last()
            assertNull(solo["ids"]!!.jsonObject["call_id"])
            assertEquals("processing_result", solo["payload"]!!.jsonObject["stage"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    @Test fun `runtime without typed decoders keeps a single unavailable record with sdk scope`() = runBlocking {
        assumeFalse("runtimes without the typed decoders report typed observations unavailable",
            NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(6_000)
        val client = client("unavailable-scope"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            sink.pushObservation(processingStarted())
            val logs = params(capture.capturedFrames()).filter { it["name"]!!.jsonPrimitive.content == "logs" }
            assertEquals(1, logs.size)
            assertEquals("native_push_typed_unavailable", logs.single()["payload"]!!.jsonObject["message"]!!.jsonPrimitive.content)
            assertNull(logs.single()["ids"]!!.jsonObject["call_id"])
        } finally { capture.shutdown() }
    }

    @Test fun `host occurrence epoch is preserved without invented scope or duration`() = runBlocking {
        assumeTrue("candidate runtime required for typed ingress", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(7_000)
        val client = client("host-occurrence"); val capture = AndroidV2Capture(client, clock = clock)
        try {
            val sink = typed(client)
            val received = CallReportV2NativePushObservation.PushNotification(
                stage = CallReportV2NativePushObservation.STAGE_RECEIVED,
                source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
                push = CallReportV2NativePushObservation.Push(
                    pushId = "push-host-1", providerMessageId = "msg-1", provider = "fcm",
                    channel = "fcm_data",
                    messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL))
            sink.pushObservation(received, occurrenceEpochMs = 1_700_000_000_000)
            val event = params(capture.capturedFrames()).single { it["name"]!!.jsonPrimitive.content == "push_notification" }
            val envelopeTimestamp = event["timestamp"]!!.jsonPrimitive.content
            // The genuine host callback time replaces the drain-time clock stamp.
            assertTrue(envelopeTimestamp.startsWith("2023-11-14T22:13:20"))
            assertNotEquals("1970-01-01T00:00:07.000Z", envelopeTimestamp)
            assertNull(event["payload"]!!.jsonObject["app_state"])
            assertNull(event["payload"]!!.jsonObject["duration_ms"])
        } finally { capture.shutdown() }
    }

    @Test fun `known call target scopes the record and foreign or stale tokens drop`() = runBlocking {
        assumeTrue("candidate runtime required for typed ingress", NATIVE_V2_TYPED_PUSH_SUPPORTED)
        val clock = SteppingClock(8_000)
        val client = client("call-target"); val capture = AndroidV2Capture(client, clock = clock)
        every { client.recordCallReportV2NativePushObservation(any(), any(), any()) } answers { callOriginal() }
        try {
            val sink = typed(client)
            val knownToken = V2CaptureToken()
            val foreignToken = V2CaptureToken()
            val known = mockk<Call>()
            every { known.v2CaptureToken } returns knownToken
            val foreign = mockk<Call>()
            every { foreign.v2CaptureToken } returns foreignToken
            sink.started(known.v2CaptureToken, "target-call", true, false, true, options)
            client.recordCallReportV2NativePushObservation(
                CallReportV2NativePushObservation.CallNotification(
                    stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED,
                    source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
                    surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CUSTOM_UI),
                call = known)
            val event = params(capture.capturedFrames()).single { it["name"]!!.jsonPrimitive.content == "call_notification" }
            assertEquals("target-call", event["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            client.recordCallReportV2NativePushObservation(
                CallReportV2NativePushObservation.CallNotification(
                    stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED,
                    source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API),
                call = foreign)
            assertEquals(1, params(capture.capturedFrames()).count { it["name"]!!.jsonPrimitive.content == "call_notification" })
            sink.state(known.v2CaptureToken, CallState.DONE())
            sink.peerClosing(known.v2CaptureToken, null)
            client.recordCallReportV2NativePushObservation(
                CallReportV2NativePushObservation.CallNotification(
                    stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED,
                    source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API),
                call = known)
            assertEquals(1, params(capture.capturedFrames()).count { it["name"]!!.jsonPrimitive.content == "call_notification" })
        } finally { capture.shutdown() }
    }

    @Test fun `observations keep boundary timestamps while the serialized owner is busy`() = runBlocking {
        assumeTrue("candidate runtime: the retarget guard latch only blocks the candidate worker",
            NATIVE_V2_TYPED_PUSH_SUPPORTED && NATIVE_V2_RETARGET_SUPPORTED)
        val clock = SteppingClock(9_000)
        val client = client("backlog-latch"); val capture = AndroidV2Capture(client, clock = clock)
        val release = CountDownLatch(1)
        val guardEntered = CountDownLatch(1)
        try {
            val sink = typed(client)
            sink.retarget(CallReportV2Config(captureOnly = true, mirrorConsole = false, development = true),
                guard = {
                    guardEntered.countDown()
                    try {
                        release.await(2, TimeUnit.SECONDS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    false
                },
                onApplied = {},
                onRejected = { })
            try {
                // Wait until the owner worker is provably inside the guard before recording;
                // the timestamps below are therefore captured during a real backlog and must
                // survive until the worker drains the queue.
                // A broken control must fail the test, not silently skip it.
                assertTrue("guard latch must engage within 2s", guardEntered.await(2, TimeUnit.SECONDS))
                clock.nowMs = 9_100
                sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                    stage = CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED,
                    source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation))
                clock.nowMs = 9_500
                sink.pushObservation(CallReportV2NativePushObservation.PushNotification(
                    stage = CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT,
                    source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, push = pushCorrelation,
                    outcome = CallReportV2NativePushObservation.OUTCOME_ACCEPTED))
            } finally {
                release.countDown()
            }
            val frames = params(capture.capturedFrames())
            val records = pushEvents(frames, "push_notification")
            assertEquals(2, records.size)
            assertEquals("1970-01-01T00:00:09.100Z", records[0]["timestamp"]!!.jsonPrimitive.content)
            assertEquals("1970-01-01T00:00:09.500Z", records[1]["timestamp"]!!.jsonPrimitive.content)
            assertEquals(400.0, records[1]["payload"]!!.jsonObject["duration_ms"]!!.jsonPrimitive.double, 0.0)
        } finally {
            capture.shutdown()
        }
    }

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
