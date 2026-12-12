@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V2 parity gap #7: `signaling_message.raw.params.userVariables.push_device_token` is
 * redacted in the telemetry copy of the raw frame; every other value keeps its own
 * identity and the credential redaction of the shared runtime is untouched.
 */
class V2SignalingRedactionTest {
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

    private suspend fun signalingRaw(capture: AndroidV2Capture, outbound: Boolean): List<JsonObject> =
        capture.capturedFrames().map { Json.parseToJsonElement(it).jsonObject }
            .filter {
                val params = it["params"]!!.jsonObject
                params["name"]!!.jsonPrimitive.content == "signaling_message" &&
                    params["payload"]!!.jsonObject["direction"]!!.jsonPrimitive.content ==
                    if (outbound) "sent" else "received"
            }
            .map { it["params"]!!.jsonObject["payload"]!!.jsonObject["raw"]!!.jsonObject }

    @Test fun `login push device token is redacted and other user variables stay intact`() = runBlocking {
        val client = client("push-redact"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.started(V2CaptureToken(), "push-call", false, false, true, options)
            val login = """{"jsonrpc":"2.0","id":"login-1","method":"telnyx_rtc.login","params":{"login":"fixture-user","passwd":"fixture-secret","userVariables":{"push_device_token":"eNqz:APA91bVeryLongFcmToken142Characters","push_notification_provider":"android","other":"kept"}}}"""
            sink.signalingFrame(login, true)
            val raws = signalingRaw(capture, outbound = true)
            assertEquals(1, raws.size)
            val userVariables = raws.single()["params"]!!.jsonObject["userVariables"]!!.jsonObject
            assertEquals("[REDACTED]", userVariables["push_device_token"]!!.jsonPrimitive.content)
            assertEquals("android", userVariables["push_notification_provider"]!!.jsonPrimitive.content)
            assertEquals("kept", userVariables["other"]!!.jsonPrimitive.content)
            // The runtime credential redaction is unchanged: the login secret never reaches telemetry.
            val frames = capture.capturedFrames().joinToString()
            assertFalse(frames.contains("fixture-secret"))
            assertTrue(frames.contains("[REDACTED]"))
        } finally { capture.shutdown() }
    }

    @Test fun `push token variants redact and empty values pass through`() {
        fun tokenOf(variantKey: String, value: String): JsonPrimitive {
            val sanitized = V2SignalingRedaction.sanitized(
                Json.parseToJsonElement("""{"params":{"userVariables":{"$variantKey":"$value"}}}""").jsonObject)
            return sanitized["params"]!!.jsonObject["userVariables"]!!
                .jsonObject[variantKey] as JsonPrimitive
        }
        assertEquals("[REDACTED]", tokenOf("push_device_token", "token-value").content)
        assertEquals("[REDACTED]", tokenOf("pushDeviceToken", "token-value").content)
        assertEquals("[REDACTED]", tokenOf("PUSH-DEVICE-TOKEN", "token-value").content)
        assertEquals("", tokenOf("push_device_token", "").content)
        assertEquals("[REDACTED]", tokenOf("push_device_token", "x").content)
        assertEquals("[REDACTED]", tokenOf("push-device-token", "x").content)
    }

    @Test fun `redaction reaches nested objects and arrays and never mutates the input`() {
        val original = Json.parseToJsonElement(
            """{"jsonrpc":"2.0","params":{"userVariables":{"push_device_token":"token","nested":[
                {"keep":1},{"pushDeviceToken":"deep"}]},"outer":{"push_device_token":{"a":1}}}}"""
        ).jsonObject
        val sanitized = V2SignalingRedaction.sanitized(original)
        val userVariables = sanitized["params"]!!.jsonObject["userVariables"]!!.jsonObject
        assertEquals("[REDACTED]", userVariables["push_device_token"]!!.jsonPrimitive.content)
        val nested = userVariables["nested"] as JsonArray
        assertEquals(1.0, (nested[0] as JsonObject)["keep"]!!.jsonPrimitive.double, 0.0)
        assertEquals("[REDACTED]", (nested[1] as JsonObject)["pushDeviceToken"]!!.jsonPrimitive.content)
        assertEquals("[REDACTED]", sanitized["params"]!!.jsonObject["outer"]!!.jsonObject
            ["push_device_token"]!!.jsonPrimitive.content)
        // The input object is never mutated: the original still holds the token.
        assertEquals("token", original["params"]!!.jsonObject
            ["userVariables"]!!.jsonObject["push_device_token"]!!.jsonPrimitive.content)
        // Non-object/array scalar values that are not push tokens pass through unchanged.
        val passthrough = V2SignalingRedaction.sanitized(Json.parseToJsonElement("""{"a":1,"b":"x","c":null}""").jsonObject)
        assertEquals(1.0, passthrough["a"]!!.jsonPrimitive.double, 0.0)
        assertEquals("x", passthrough["b"]!!.jsonPrimitive.content)
        assertTrue(passthrough["c"] is kotlinx.serialization.json.JsonNull)
    }

    @Test fun `received frames keep their shape and only push tokens change`() = runBlocking {
        val client = client("push-redact-inbound"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!
            sink.started(V2CaptureToken(), "push-call-in", true, false, true, options)
            sink.signalingFrame("""{"method":"telnyx_rtc.ping","id":"p1","params":{"push_device_token":"tok"}}""", false)
            val raws = signalingRaw(capture, outbound = false)
            assertEquals(1, raws.size)
            assertEquals("[REDACTED]", raws.single()["params"]!!.jsonObject
                ["push_device_token"]!!.jsonPrimitive.content)
            assertEquals("telnyx_rtc.ping", raws.single()["method"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
}
