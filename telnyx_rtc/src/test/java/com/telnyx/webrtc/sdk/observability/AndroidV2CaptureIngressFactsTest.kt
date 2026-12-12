@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidV2CaptureIngressFactsTest {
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

    @Test fun `ingress overflow drops the oldest queued commands and keeps reporting`() = runBlocking {
        val client = client("overflow"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            // Block the serialized worker inside a retarget guard so the ingress really fills.
            val release = CountDownLatch(1)
            val guardEntered = CountDownLatch(1)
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
            assertTrue("guard latch must engage within 2s", guardEntered.await(2, TimeUnit.SECONDS))
            // Fill the queue beyond capacity while the worker is blocked: 1050 > 1000.
            repeat(1050) { index -> sink.log("INFO", "overflow-$index") }
            release.countDown()
            val messages = params(capture.capturedFrames())
                .filter { it["name"]!!.jsonPrimitive.content == "logs" }
                .map { it["payload"]!!.jsonObject["message"]!!.jsonPrimitive.content }
            assertFalse("oldest dropped: 0", messages.contains("overflow-0"))
            assertFalse("oldest dropped: 49", messages.contains("overflow-49"))
            assertTrue(messages.contains("overflow-50"))
            assertTrue(messages.contains("overflow-1049"))
            assertEquals(1000, messages.count { it.startsWith("overflow-") })
            assertEquals("exactly the evicted oldest commands counted as dropped", 50, capture.droppedIngress)
            // Reporting never stopped: a later observation still reaches the frames.
            sink.log("INFO", "after-overflow")
            assertTrue(params(capture.capturedFrames()).any {
                it["name"]!!.jsonPrimitive.content == "logs" &&
                    it["payload"]!!.jsonObject["message"]!!.jsonPrimitive.content == "after-overflow"
            })
        } finally { capture.shutdown() }
    }

    @Test fun `call_started carries the observed fcm wiring in sdk_options`() = runBlocking {
        val client = client("push-provider-fcm")
        every { client.callReportV2ObservedPushProvider } returns
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.FCM
        val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.started(V2CaptureToken(), "provider-call", false, false, true, options)
            val payload = params(capture.capturedFrames())
                .first { it["name"]!!.jsonPrimitive.content == "call_started" }["payload"]!!.jsonObject
            assertEquals("fcm", payload["sdk_options"]!!.jsonObject["push_provider"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `call_started keeps push provider none until fcm wiring is observed`() = runBlocking {
        val client = client("push-provider-none")
        every { client.callReportV2ObservedPushProvider } returns
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.started(V2CaptureToken(), "provider-call-none", false, false, true, options)
            val payload = params(capture.capturedFrames())
                .first { it["name"]!!.jsonPrimitive.content == "call_started" }["payload"]!!.jsonObject
            assertEquals("none", payload["sdk_options"]!!.jsonObject["push_provider"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
    @Test fun `typed fcm observations mark the client push provider for later calls`() = runBlocking {
        val client = client("push-provider-typed")
        var observed = com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        every { client.observePushProviderFcm() } answers { observed = com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.FCM }
        every { client.callReportV2ObservedPushProvider } answers { observed }
        val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.pushObservation(CallReportV2NativePushObservation.PushRegistration(
                state = CallReportV2NativePushObservation.REGISTRATION_TOKEN_AVAILABLE,
                source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
                provider = "fcm"))
            sink.started(V2CaptureToken(), "provider-call-typed", false, false, true, options)
            val payload = params(capture.capturedFrames())
                .first { it["name"]!!.jsonPrimitive.content == "call_started" }["payload"]!!.jsonObject
            assertEquals("fcm", payload["sdk_options"]!!.jsonObject["push_provider"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }

    // JS parity (sender: an event without its own call ID goes out once per active call).
    @Test fun `device selection and inventory fan out once per live call`() = runBlocking {
        val client = client("devices"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.started(V2CaptureToken(), "a", false, false, true, options)
            sink.started(V2CaptureToken(), "b", true, false, true, options)
            val output = V2AudioDevice("android:1:output", "speaker", false)
            sink.devices(listOf(output)); sink.devices(listOf(output)); sink.outputDevice(output); sink.outputDevice(output)
            sink.devices(emptyList())
            val events = params(capture.capturedFrames())
            val inventory = events.filter { it["name"]!!.jsonPrimitive.content == "device_list_changed" }
            // Two inventory changes x two live calls; each record carries its call's ID.
            assertEquals(4, inventory.size)
            assertEquals(1, inventory.last()["payload"]!!.jsonObject["removed"]!!.jsonArray.size)
            assertEquals(setOf("a", "b"), inventory.map { it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content }.toSet())
            val selected = events.filter { it["name"]!!.jsonPrimitive.content == "output_device_changed" }
            assertEquals(setOf("a", "b"), selected.map { it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content }.toSet())
            assertEquals(2, selected.size)
        } finally { capture.shutdown() }
    }
}
