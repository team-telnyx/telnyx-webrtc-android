@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.SdkIdentity
import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JS-parity (PROD JS 2.28.2 / @telnyx/webrtc-telemetry): sdk_creation_started carries
 * options.region (the SDK default "auto" before login configuration) and a sanitized,
 * non-empty raw_client_options; send encodings carry the W3C priority/network_priority.
 */
class AndroidV2SdkCreationOptionsTest {

    private fun client(id: String, region: String? = null): TelnyxClient {
        val client = mockk<TelnyxClient>(relaxed = true)
        var sink: CallReportV2Ingress? = null
        val sequence = java.util.concurrent.atomic.AtomicLong()
        every { client.nextCallReportV2Sequence() } answers { sequence.incrementAndGet() }
        every { client.callReportV2InstanceId } returns id
        every { client.callReportV2ObservedPushProvider } returns
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SdkOptionsPushProvider.NONE
        every { client.callReportV2 } answers { sink }
        every { client.callReportV2 = any() } answers { sink = firstArg() }
        every { client.v2ConfiguredRegion } returns region
        every { client.v2RegionHint } returns null
        every { client.providedTurn } returns null
        every { client.providedStun } returns null
        every { client.sdkIdentity } returns SdkIdentity("webrtc-android", "9.9.9")
        every { client.getUseTrickleIce() } returns true
        return client
    }

    private suspend fun creationPayload(client: TelnyxClient): JsonObject {
        val capture = AndroidV2Capture(client, constructing = true, startupFacts = V2StartupFacts())
        try {
            val events = capture.capturedFrames().map { Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject }
            val started = events.first { (it["name"] as? JsonPrimitive)?.content == "sdk_creation_started" }
            return started.getValue("payload").jsonObject
        } finally { capture.shutdown() }
    }

    @Test fun `unconfigured region reports the SDK default auto`() = runBlocking {
        val payload = creationPayload(client("region-default"))
        assertEquals("auto", payload.getValue("options").jsonObject.getValue("region").jsonPrimitive.content)
    }

    @Test fun `a configured region wins over the default`() = runBlocking {
        val payload = creationPayload(client("region-configured", region = "eu"))
        assertEquals("eu", payload.getValue("options").jsonObject.getValue("region").jsonPrimitive.content)
    }

    @Test fun `raw client options carry the construction-time options`() = runBlocking {
        val raw = creationPayload(client("raw-options")).getValue("raw_client_options").jsonObject
        assertEquals("webrtc-android", raw.getValue("sdkIdentity").jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals("9.9.9", raw.getValue("sdkIdentity").jsonObject.getValue("version").jsonPrimitive.content)
        assertEquals("true", raw.getValue("useTrickleIce").jsonPrimitive.content)
        assertFalse(raw.containsKey("turn"))
    }

    @Test fun `sanitized redacts credential keys at any depth and keeps empty ones`() {
        val raw = V2RawClientOptions.sanitized(buildJsonObject {
            put("login", "user")
            put("password", "secret-1")
            put("login_token", "")
            put("nested", buildJsonObject { put("Access-Token", "secret-2"); put("keep", 1) })
            put("list", buildJsonArray { add(buildJsonObject { put("jwt", "secret-3") }) })
        })
        assertEquals("user", raw.getValue("login").jsonPrimitive.content)
        assertEquals("[REDACTED]", raw.getValue("password").jsonPrimitive.content)
        assertEquals("", raw.getValue("login_token").jsonPrimitive.content)
        assertEquals("[REDACTED]", raw.getValue("nested").jsonObject.getValue("Access-Token").jsonPrimitive.content)
        assertEquals("1", raw.getValue("nested").jsonObject.getValue("keep").jsonPrimitive.content)
        assertEquals("[REDACTED]", raw.getValue("list").jsonArray[0].jsonObject.getValue("jwt").jsonPrimitive.content)
        assertFalse(raw.toString().contains("secret"))
    }

    @Test fun `encoding priorities map to the W3C enum strings`() {
        assertEquals("very-low", V2PeerMediaReader.networkPriorityOf(0))
        assertEquals("low", V2PeerMediaReader.networkPriorityOf(1))
        assertEquals("medium", V2PeerMediaReader.networkPriorityOf(2))
        assertEquals("high", V2PeerMediaReader.networkPriorityOf(3))
        assertNull(V2PeerMediaReader.networkPriorityOf(7))
        assertEquals("very-low", V2PeerMediaReader.bitratePriorityOf(0.5))
        assertEquals("low", V2PeerMediaReader.bitratePriorityOf(1.0))
        assertEquals("medium", V2PeerMediaReader.bitratePriorityOf(2.0))
        assertEquals("high", V2PeerMediaReader.bitratePriorityOf(4.0))
        assertNull(V2PeerMediaReader.bitratePriorityOf(0.0))
        assertNull(V2PeerMediaReader.bitratePriorityOf(Double.NaN))
    }
}
