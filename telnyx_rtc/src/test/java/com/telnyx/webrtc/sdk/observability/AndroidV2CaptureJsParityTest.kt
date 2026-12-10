@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.model.CallState
import com.telnyx.webrtc.sdk.model.CallTerminationReason
import com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry
import io.mockk.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

/** JS parity cells E1 (pre-answer remote BYE) and E5 (microphone denial), per E1-JS-SPEC / call.ts. */
class AndroidV2CaptureJsParityTest {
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
        Json.parseToJsonElement(it).jsonObject.getValue("params").jsonObject
    }
    private fun List<JsonObject>.named(name: String) = filter { it["name"]!!.jsonPrimitive.content == name }
    private fun List<JsonObject>.statePath() = named("call_state").map {
        it["payload"]!!.jsonObject.let { p -> "${p["previous_state"]?.jsonPrimitive?.content}->${p["state"]!!.jsonPrimitive.content}" }
    }

    @Test fun `E1 outbound bad destination goes requesting to trying and ends on the remote bye like JS`() = runBlocking {
        val client = client("e1-bad-dest"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "e1-call", false, false, true, options)
            sink.state(token, CallState.RINGING) // native outbound "dialing" state
            sink.signalingWriteStarted("""{"method":"telnyx_rtc.invite","id":"inv-1","params":{"dialogParams":{"callID":"e1-call"}}}""")
            sink.signalingFrame("""{"id":"inv-1","result":{"message":"CALL CREATED","callID":"e1-call"}}""", false)
            sink.state(token, CallState.RINGING) // a late native callback must not move trying back
            sink.termination(token, local = false)
            sink.state(token, CallState.DONE(CallTerminationReason("UNALLOCATED_NUMBER", 1, 404, "Invalid destination number D11"))); sink.peerClosing(token, null)
            val events = params(capture.capturedFrames())
            assertEquals(listOf("new->new", "new->requesting", "requesting->trying", "trying->hangup", "hangup->destroy"), events.statePath())
            val names = events.map { it["name"]!!.jsonPrimitive.content }
            assertTrue("destroy precedes call_ended", names.lastIndexOf("call_state") < names.indexOf("call_ended"))
            val ended = events.named("call_ended").single()["payload"]!!.jsonObject
            assertEquals("remote_hangup", ended["end_reason"]!!.jsonPrimitive.content)
            assertEquals("trying", ended["last_state"]!!.jsonPrimitive.content)
            assertFalse(ended["answered"]!!.jsonPrimitive.boolean)
            assertEquals("UNALLOCATED_NUMBER", ended["cause"]!!.jsonPrimitive.content)
            assertEquals(404.0, ended["sip_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals("remote:telnyx_rtc.bye", ended["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
            assertTrue("a remote bye is not an error", events.named("error").isEmpty())
        } finally { capture.shutdown() }
    }

    @Test fun `E1 invite reply for another call or an rpc error does not move the call to trying`() = runBlocking {
        val client = client("e1-other"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "mine", false, false, true, options)
            sink.state(token, CallState.RINGING)
            sink.signalingFrame("""{"id":"x","result":{"message":"CALL CREATED","callID":"someone-else"}}""", false)
            sink.signalingFrame("""{"id":"y","error":{"code":-32000},"result":{"message":"CALL CREATED","callID":"mine"}}""", false)
            sink.signalingFrame("""{"id":"z","result":{"message":"CALL CREATED","callID":"mine"}}""", true)
            assertEquals(listOf("new->new", "new->requesting"), params(capture.capturedFrames()).statePath())
        } finally { capture.shutdown() }
    }

    // JS: every call is constructed at new (BaseCall setState(New)), then an invite rings.
    @Test fun `inbound calls start at new and ring from the invite`() = runBlocking {
        val client = client("inbound-ringing"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "in-call", true, false, true, options)
            sink.state(token, CallState.RINGING)
            assertEquals(listOf("new->new", "new->ringing"), params(capture.capturedFrames()).statePath())
        } finally { capture.shutdown() }
    }

    @Test fun `E5 microphone denial ends the call failed with 42001 and sdk media-error`() = runBlocking {
        val client = client("e5-denied"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val token = V2CaptureToken()
            sink.started(token, "e5-call", false, false, true, options)
            sink.mediaPermission(token, granted = false)
            sink.error(TelnyxErrorRegistry.get(42001)!!, token)
            sink.mediaError(token)
            sink.state(token, CallState.DONE(CallTerminationReason("USER_BUSY", 17))); sink.peerClosing(token, null)
            val events = params(capture.capturedFrames())
            val permission = events.named("media_permission").single()["payload"]!!.jsonObject
            assertFalse(permission["granted"]!!.jsonPrimitive.boolean)
            assertEquals("42001", permission["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
            val error = events.named("error").single()
            assertEquals("e5-call", error["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content)
            assertTrue(error["payload"].toString().contains("42001"))
            val ended = events.named("call_ended").single()["payload"]!!.jsonObject
            assertEquals("failed", ended["end_reason"]!!.jsonPrimitive.content)
            assertEquals("sdk:media-error", ended["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
            assertEquals("USER_BUSY", ended["cause"]!!.jsonPrimitive.content)
            assertEquals(17.0, ended["cause_code"]!!.jsonPrimitive.double, 0.0)
            assertEquals("new", ended["last_state"]!!.jsonPrimitive.content)
            assertFalse(ended["answered"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("new->new", "new->hangup", "hangup->destroy"), events.statePath())
        } finally { capture.shutdown() }
    }

    @Test fun `answered remote hangup keeps remote bye initiator and local hangup keeps app initiator`() = runBlocking {
        val client = client("initiators"); val capture = AndroidV2Capture(client)
        try {
            val sink = client.callReportV2!!; val remote = V2CaptureToken(); val local = V2CaptureToken()
            sink.started(remote, "remote-call", true, false, true, options)
            sink.state(remote, CallState.ACTIVE)
            sink.termination(remote, local = false)
            sink.state(remote, CallState.DONE(CallTerminationReason("NORMAL_CLEARING", 16))); sink.peerClosing(remote, null)
            sink.started(local, "local-call", false, false, true, options)
            sink.state(local, CallState.ACTIVE)
            sink.termination(local, local = true)
            sink.state(local, CallState.DONE(CallTerminationReason("NORMAL_CLEARING", 16))); sink.peerClosing(local, null)
            val ended = params(capture.capturedFrames()).named("call_ended").associate {
                it["ids"]!!.jsonObject["call_id"]!!.jsonPrimitive.content to it["payload"]!!.jsonObject
            }
            assertEquals("remote:telnyx_rtc.bye", ended["remote-call"]!!["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
            assertEquals("app:call.hangup", ended["local-call"]!!["extra"]!!.jsonObject["hangup_initiator"]!!.jsonPrimitive.content)
        } finally { capture.shutdown() }
    }
}
