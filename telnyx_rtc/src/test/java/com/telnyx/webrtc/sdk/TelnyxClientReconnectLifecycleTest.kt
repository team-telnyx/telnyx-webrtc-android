package com.telnyx.webrtc.sdk

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.appcompat.app.AppCompatActivity
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.gson.JsonObject
import com.telnyx.webrtc.sdk.observability.CallReportV2Ingress
import com.telnyx.webrtc.sdk.socket.TxSocket
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.testhelpers.BaseTest
import com.telnyx.webrtc.sdk.utilities.ConnectivityHelper
import io.mockk.MockKAnnotations
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.mockito.Mockito

/**
 * t027 regression (client lifecycle): a reconnect login response may only bind
 * the session when it correlates with the LATEST outstanding LOGIN RPC on the
 * same socket; wrong-id, failed, stale-attempt, and non-string sessid responses
 * must never bind identity or touch readiness. A correlated confirmation then
 * resolves the reconnection state machine and cancels the stale 60s reconnection
 * timer, and the CLIENT_READY push emits client_ready for the reconnect.
 *
 * Reflection-only access to pre-existing private members so this suite compiles
 * unchanged against the base (fail-before) and candidate (pass-after) sources;
 * the new seam itself is invoked through getDeclaredMethod, so the fail-before
 * run reports NoSuchMethodException instead of a compile error.
 */
class TelnyxClientReconnectLifecycleTest : BaseTest() {

    @get:Rule
    val rule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()

    private val mockContext = mockk<Context>(relaxed = true)
    private val connectivityHelper = mockk<ConnectivityHelper>(relaxed = true)
    private val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
    private val activeNetwork = mockk<Network>(relaxed = true)
    private val capabilities = mockk<NetworkCapabilities>(relaxed = true)
    private val audioManager = Mockito.spy(AudioManager::class.java)

    private lateinit var client: TelnyxClient
    private lateinit var reconnectSocket: TxSocket

    @Before
    fun setUp() {
        MockKAnnotations.init(this, true, true, true)
        Dispatchers.setMain(testDispatcher)
        BuildConfig.IS_TESTING.set(true)

        val networkCallback = object : ConnectivityHelper.NetworkCallback() {
            override fun onNetworkAvailable() = Unit
            override fun onNetworkUnavailable() = Unit
        }
        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { connectivityManager.activeNetwork } returns activeNetwork
        every { connectivityManager.getNetworkCapabilities(activeNetwork) } returns capabilities
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns false
        every { connectivityHelper.registerNetworkStatusCallback(mockContext, networkCallback) } just Runs
        every { mockContext.getSystemService(AppCompatActivity.AUDIO_SERVICE) } returns audioManager

        client = TelnyxClient(mockContext)
        reconnectSocket = mockk<TxSocket>(relaxed = true)
        client.socket = reconnectSocket
    }

    private fun setField(name: String, value: Any?) {
        val f = TelnyxClient::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(client, value)
    }

    private fun fieldOf(name: String): Any? {
        val f = TelnyxClient::class.java.getDeclaredField(name)
        f.isAccessible = true
        return f.get(client)
    }

    private fun notePendingLogin(rpcId: String, sentOn: TxSocket) {
        val m = TelnyxClient::class.java.getDeclaredMethod(
            "v2NotePendingLogin", String::class.java, TxSocket::class.java)
        m.isAccessible = true
        m.invoke(client, rpcId, sentOn)
    }

    private fun invokeOnLoginResponseConfirmed(sentOn: TxSocket, responseId: String?, response: JsonObject) {
        invokeOnLoginResponseConfirmedWithBarrier(sentOn, responseId, response) {}
    }

    private fun lookupLoginConfirmMethod(): java.lang.reflect.Method {
        val m = TelnyxClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("onLoginResponseConfirmed") &&
                it.parameterTypes.contentEquals(
                    arrayOf(TxSocket::class.java, String::class.java, JsonObject::class.java, Function0::class.java))
        } ?: TelnyxClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("onLoginResponseConfirmed") &&
                it.parameterTypes.contentEquals(
                    arrayOf(TxSocket::class.java, String::class.java, JsonObject::class.java))
        } ?: error("no onLoginResponseConfirmed seam found; methods=" +
            TelnyxClient::class.java.declaredMethods
                .filter { it.name.startsWith("onLoginResponseConfirmed") }.joinToString { it.name + it.parameterTypes.contentToString() })
        return m
    }

    /**
     * Deterministic supersession barrier: [barrier] runs inside the login-commit
     * guard after the response has passed the dispatch checks and BEFORE any
     * session/capture/isLoggedIn/timer side effect. Publishing a newer same-socket
     * auth (or swapping the socket) there reproduces the exact races the linearizable
     * commit must reject.
     */
    private fun invokeOnLoginResponseConfirmedWithBarrier(
        sentOn: TxSocket,
        responseId: String?,
        response: JsonObject,
        barrier: () -> Unit,
    ) {
        val m = lookupLoginConfirmMethod()
        if (m.parameterTypes.size == 3) m.invoke(client, sentOn, responseId, response)
        else m.invoke(client, sentOn, responseId, response, barrier)
    }

    private fun loginResponse(id: String, sessid: Any?): JsonObject {
        val result = JsonObject().apply {
            addProperty("message", "logged in")
            when (sessid) {
                is String -> addProperty("sessid", sessid)
                is Boolean -> addProperty("sessid", sessid)
                is Number -> addProperty("sessid", sessid)
            }
        }
        return JsonObject().apply {
            addProperty("id", id)
            add("result", result)
        }
    }

    private fun credentialConfig() = CredentialConfig(
        sipUser = "user", sipPassword = "secret", sipCallerIDName = null,
        sipCallerIDNumber = null, fcmToken = null, ringtone = null, ringBackTone = null)

    private fun armReconnectingWithPending() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLogin("rpc-current", reconnectSocket)
    }

    private fun armReconnectionTimer() {
        val m = TelnyxClient::class.java.getDeclaredMethod("startReconnectionTimer")
        m.isAccessible = true
        m.invoke(client)
    }

    @Test
    fun `correlated reconnect login response binds the confirmed session and resolves the reconnection machine`() {
        armReconnectingWithPending()
        armReconnectionTimer()

        invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-current",
            loginResponse("rpc-current", "sess-current"))

        assertEquals("sessid must bind the server-confirmed session of the correlated response",
            "sess-current", client.sessid)
        assertEquals("recorder context must carry the confirmed session id",
            "sess-current", fieldOf("callReportV2ServerSessionId") as? String)
        assertFalse("the correlated confirmation must resolve the reconnection state machine",
            (fieldOf("reconnecting") as? Boolean) == true)
        assertFalse("the stale reconnection timer must be cancelled by the resolution",
            (fieldOf("reconnectTimeOutJob") as? Job)?.isActive == true)
    }

    @Test
    fun `reconnect login confirmation cancels the stale reconnection timer`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLogin("rpc-current", reconnectSocket)
        armReconnectionTimer()
        assertTrue("timer must be armed before resolution",
            (fieldOf("reconnectTimeOutJob") as? Job)?.isActive == true)

        invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-current",
            loginResponse("rpc-current", "sess-current"))

        assertFalse("60s reconnection timer must be cancelled on a confirmed reconnect login",
            (fieldOf("reconnectTimeOutJob") as? Job)?.isActive == true)
        assertFalse("reconnecting must be resolved", (fieldOf("reconnecting") as? Boolean) == true)
    }

    @Test
    fun `a wrong-id login response never binds the session`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        notePendingLogin("rpc-current", reconnectSocket)
        val sessidBefore = client.sessid

        invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-other",
            loginResponse("rpc-other", "sess-attacker"))

        assertEquals("sessid must stay unchanged when the response does not correlate",
            sessidBefore, client.sessid)
        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue("reconnecting stays in progress when the response does not correlate",
            (fieldOf("reconnecting") as? Boolean) == true)
    }

    @Test
    fun `a stale login response from a superseded attempt is rejected`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        notePendingLogin("rpc-first", reconnectSocket)
        // a newer auth attempt on the same socket supersedes the first
        notePendingLogin("rpc-second", reconnectSocket)

        invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-first",
            loginResponse("rpc-first", "sess-old"))

        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue("state must remain reconnecting", (fieldOf("reconnecting") as? Boolean) == true)
    }

    @Test
    fun `a failed login response never binds or resolves`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        notePendingLogin("rpc-current", reconnectSocket)
        val failed = JsonObject().apply {
            addProperty("id", "rpc-current")
            add("error", JsonObject().apply { addProperty("message", "bad login") })
        }

        invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-current", failed)

        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue("state must remain reconnecting", (fieldOf("reconnecting") as? Boolean) == true)
    }

    @Test
    fun `a non-string or blank sessid response never binds`() {
        val sessids = listOf<Any?>(true, 12345, "", null)
        for (sessid in sessids) {
            val ingress = mockk<CallReportV2Ingress>(relaxed = true)
            client.callReportV2 = ingress
            setField("reconnecting", true)
            notePendingLogin("rpc-current", reconnectSocket)

            invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-current",
                loginResponse("rpc-current", sessid))

            verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
            assertTrue("rejected response must not resolve reconnecting: sessid=$sessid",
                (fieldOf("reconnecting") as? Boolean) == true)
        }
    }

    @Test
    fun `a response from a foreign socket is rejected`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        notePendingLogin("rpc-current", reconnectSocket)
        val foreign = mockk<TxSocket>(relaxed = true)

        invokeOnLoginResponseConfirmed(foreign, "rpc-current",
            loginResponse("rpc-current", "sess-foreign"))

        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue("state must remain reconnecting", (fieldOf("reconnecting") as? Boolean) == true)
    }

    @Test
    fun `client ready push emits ready once the reconnect login is confirmed`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("waitingForReg", false)
        every { reconnectSocket.isLoggedIn } returns true

        val params = JsonObject().apply { addProperty("voice_sdk_id", "voice-current") }
        val m = TelnyxClient::class.java.getDeclaredMethod("onClientReady", JsonObject::class.java)
        m.isAccessible = true
        m.invoke(client, params)

        verify(exactly = 1) { ingress.ready() }
    }

    @Test
    fun `a reconnect client ready polls the gateway as an observation only`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("waitingForReg", false)
        every { reconnectSocket.isLoggedIn } returns true
        val sent = mutableListOf<Any?>()
        every { reconnectSocket.send(captureNullable(sent)) } just Runs

        val m = TelnyxClient::class.java.getDeclaredMethod("onClientReady", JsonObject::class.java)
        m.isAccessible = true
        m.invoke(client, JsonObject().apply { addProperty("voice_sdk_id", "voice-current") })

        // JS parity: VertoHandler ClientReady -> _checkGateway on every client_ready.
        val poll = sent.filterIsInstance<com.telnyx.webrtc.sdk.verto.send.SendingMessageBody>()
            .single { it.method == "telnyx_rtc.gatewayState" }
        verify(exactly = 1) { ingress.ready() }

        val gw = TelnyxClient::class.java.declaredMethods.first {
            it.name.startsWith("onGatewayStateResponseConfirmed") &&
                it.parameterTypes.contentEquals(
                    arrayOf(TxSocket::class.java, String::class.java, String::class.java, String::class.java))
        }
        gw.isAccessible = true
        gw.invoke(client, reconnectSocket, poll.id, "NOREG", "sess-1")

        verify(exactly = 1) { ingress.gateway("NOREG", "result") }
        // Observation only: no registration/readiness/error side effects.
        verify(exactly = 1) { ingress.ready() }
        assertEquals(false, fieldOf("waitingForReg"))
        assertEquals(null, fieldOf("v2ObservedGatewayRpcId"))
    }

    @Test
    fun `no gateway observation poll without call reporting`() {
        client.callReportV2 = null
        setField("waitingForReg", false)
        every { reconnectSocket.isLoggedIn } returns true
        val sent = mutableListOf<Any?>()
        every { reconnectSocket.send(captureNullable(sent)) } just Runs

        val m = TelnyxClient::class.java.getDeclaredMethod("onClientReady", JsonObject::class.java)
        m.isAccessible = true
        m.invoke(client, JsonObject())

        assertTrue(sent.filterIsInstance<com.telnyx.webrtc.sdk.verto.send.SendingMessageBody>()
            .none { it.method == "telnyx_rtc.gatewayState" })
    }

    @Test
    fun `a newer same-socket login published at the commit barrier supersedes the stale response`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLogin("rpc-old", reconnectSocket)
        val sessidBefore = client.sessid
        val isNewerTimerArmed = { (fieldOf("reconnectTimeOutJob") as? Job)?.isActive == true }

        invokeOnLoginResponseConfirmedWithBarrier(reconnectSocket, "rpc-old",
            loginResponse("rpc-old", "sess-old")) {
            // NEWER SAME-SOCKET AUTH publishes between the old response's dispatch and
            // its commit — under the same owned guard (production publishes via
            // v2NotePendingLogin; the guard makes this transition atomic).
            notePendingLogin("rpc-newer", reconnectSocket)
            // the newer reconnect cycle re-arms the reconnection timer (owned by the same guard)
            armReconnectionTimer()
            assertTrue(isNewerTimerArmed())
        }

        // STALE RESPONSE: zero binds, zero capture publication, no readiness, no timer cancellation.
        assertEquals("stale response must not bind an old session", sessidBefore, client.sessid)
        assertEquals("recorder context must not be restored by a stale response",
            null, fieldOf("callReportV2ServerSessionId") as? String)
        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue("reconnecting must remain owned by the newer cycle",
            (fieldOf("reconnecting") as? Boolean) == true)
        assertTrue("a stale response must not cancel the newer reconnection timer", isNewerTimerArmed())

        // The GENUINE newest response succeeds and resolves the reconnect machine.
        invokeOnLoginResponseConfirmedWithBarrier(reconnectSocket, "rpc-newer",
            loginResponse("rpc-newer", "sess-newest")) {}
        assertEquals("newest correlated response binds its session", "sess-newest", client.sessid)
        assertEquals("newest response restores the recorder context", "sess-newest",
            fieldOf("callReportV2ServerSessionId") as? String)
        verify(exactly = 1) { ingress.signaling(any(), any(), any()) }
        assertFalse("the newest resolution clears reconnecting",
            (fieldOf("reconnecting") as? Boolean) == true)
        assertFalse("the newest resolution cancels its reconnection timer", isNewerTimerArmed())
    }

    @Test
    fun `a socket replacement at the commit barrier rejects the stale response and the new socket binds`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLogin("rpc-old", reconnectSocket)
        val replacementSocket = mockk<TxSocket>(relaxed = true)
        val sessidBefore = client.sessid

        invokeOnLoginResponseConfirmedWithBarrier(reconnectSocket, "rpc-old",
            loginResponse("rpc-old", "sess-old")) {
            // SOCKET REPLACEMENT between the old response's dispatch and its commit
            // (production: reconnectToSocket's guard-held swap) plus the newer pending.
            client.socket = replacementSocket
            notePendingLogin("rpc-newest", replacementSocket)
        }

        // STALE RESPONSE: zero binds against the replaced socket.
        assertEquals("stale response must not bind across a replaced socket",
            sessidBefore, client.sessid)
        assertEquals(null, fieldOf("callReportV2ServerSessionId") as? String)
        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue((fieldOf("reconnecting") as? Boolean) == true)
        assertFalse("the replaced socket must not be marked logged in by a stale response",
            replacementSocket.isLoggedIn)

        // The GENUINE newest response on the new socket binds.
        invokeOnLoginResponseConfirmedWithBarrier(replacementSocket, "rpc-newest",
            loginResponse("rpc-newest", "sess-newest")) {}
        assertEquals("newest response binds the new socket's session", "sess-newest", client.sessid)
        assertEquals("sess-newest", fieldOf("callReportV2ServerSessionId") as? String)
        verify(exactly = 1) { ingress.signaling(any(), any(), any()) }
        // the commit marks the CURRENT socket logged in
        verify { replacementSocket.isLoggedIn = true }
    }
    // ---- Functional snapshot-vs-apply race (Gson parser seam; no production test hook) ----

    /**
     * Functional reproduction of the snapshot-vs-apply ownership race: the
     * response's `result` object is a mock whose parser seam blocks AFTER the
     * pending snapshot/checks and BEFORE any side effect. While blocked, a newer
     * same-socket auth publishes (and arms a newer reconnection timer) in another
     * actual thread. On the pre-correction source (e6bb) the stale response then
     * binds the old sessid, marks the current socket logged in and cancels the
     * newer timer - functional red. On the corrected linearizable commit the
     * blocked parse happens before the guard, so the newer publication wins the
     * ownership check and the stale response binds nothing; the genuine newest
     * response then binds. (Mock-based; the recorder call order proves that the
     * stale session is never published after the newer authenticate.)
     */
    @Test
    fun `a newer same-socket auth published during the parser seam cannot be bound by a stale response`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLogin("rpc-old", reconnectSocket)
        val sessidBefore = client.sessid
        val realResult = loginResult("sess-old")
        val responseMock = mockk<JsonObject>(relaxed = true)
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { responseMock.getAsJsonObject("result") } answers {
            inFlight.countDown()
            release.await(5, TimeUnit.SECONDS)
            realResult
        }
        val staleError = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val stale = Thread {
            try {
                invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-old", responseMock)
                java.io.File("build/probe-parser-seam.txt").appendText(
                    "THREAD-DONE sessid=" + client.sessid + " callReportV2ServerSessionId=" +
                        fieldOf("callReportV2ServerSessionId") + "\n")
            }
            catch (t: Throwable) { staleError.set(t) }
        }
        stale.start()
        assertTrue("response reached the parser seam", inFlight.await(5, TimeUnit.SECONDS))

        // NEWER SAME-SOCKET AUTH publishes while the old response is in flight.
        notePendingLogin("rpc-newer", reconnectSocket)
        armReconnectionTimer() // the newer reconnect cycle owns the timer
        ingress.authenticate("sip_credentials", "user", "secret")

        release.countDown()
        stale.join(5_000)
        staleError.get()?.let { throw AssertionError("stale dispatch failed", it) }

        // Zero stale side effects: the newer publication owns the session decision.
        assertEquals("stale response must not bind an old session", sessidBefore, client.sessid)
        assertEquals("recorder context must not be restored by a stale response",
            null, fieldOf("callReportV2ServerSessionId") as? String)
        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue("reconnecting must remain owned by the newer cycle",
            (fieldOf("reconnecting") as? Boolean) == true)
        assertTrue("a stale response must not cancel the newer reconnection timer",
            (fieldOf("reconnectTimeOutJob") as? Job)?.isActive == true)

        // The GENUINE newest response binds and resolves.
        invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-newer",
            loginResponse("rpc-newer", "sess-newest"))
        assertEquals("newest correlated response binds its session", "sess-newest", client.sessid)
        assertEquals("sess-newest", fieldOf("callReportV2ServerSessionId") as? String)
        assertFalse("the newest resolution clears reconnecting",
            (fieldOf("reconnecting") as? Boolean) == true)
        assertFalse("the newest resolution cancels its reconnection timer",
            (fieldOf("reconnectTimeOutJob") as? Job)?.isActive == true)
    }

    /**
     * Socket replacement variant: while the stale response sits in the parser
     * seam, the reconnect cycle bumps the connection generation, swaps the socket
     * (guard-held in production) and publishes the newer pending; the stale
     * response must bind nothing (and, on e6bb, it must not stamp the newer
     * generation with the old session).
     */
    @Test
    fun `a socket replacement during the parser seam rejects the stale response and the new socket binds`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLogin("rpc-old", reconnectSocket)
        val replacementSocket = mockk<TxSocket>(relaxed = true)
        val sessidBefore = client.sessid
        val realResult = loginResult("sess-old")
        val responseMock = mockk<JsonObject>(relaxed = true)
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { responseMock.getAsJsonObject("result") } answers {
            inFlight.countDown()
            release.await(5, TimeUnit.SECONDS)
            realResult
        }
        val staleError = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val stale = Thread {
            try { invokeOnLoginResponseConfirmed(reconnectSocket, "rpc-old", responseMock) }
            catch (t: Throwable) { staleError.set(t) }
        }
        stale.start()
        assertTrue("response reached the parser seam", inFlight.await(5, TimeUnit.SECONDS))

        // SOCKET REPLACEMENT + newer pending (production reconnectToSocket sequence):
        nextConnectionGenerationForTest()
        synchronized(client) { client.socket = replacementSocket }
        notePendingLogin("rpc-newest", replacementSocket)
        armReconnectionTimer()
        ingress.authenticate("sip_credentials", "user", "secret")

        release.countDown()
        stale.join(5_000)
        staleError.get()?.let { throw AssertionError("stale dispatch failed", it) }

        assertEquals("stale response must not bind across a replaced socket",
            sessidBefore, client.sessid)
        assertEquals(null, fieldOf("callReportV2ServerSessionId") as? String)
        verify(exactly = 0) { ingress.signaling(any(), any(), any()) }
        assertTrue((fieldOf("reconnecting") as? Boolean) == true)
        assertFalse("the replaced socket must not be marked logged in by a stale response",
            replacementSocket.isLoggedIn)

        invokeOnLoginResponseConfirmed(replacementSocket, "rpc-newest",
            loginResponse("rpc-newest", "sess-newest"))
        assertEquals("newest response binds the new socket's session", "sess-newest", client.sessid)
        assertEquals("sess-newest", fieldOf("callReportV2ServerSessionId") as? String)
        verify { replacementSocket.isLoggedIn = true }
    }

    /**
     * Builds the real login RESULT object behind a mocked response envelope:
     * the client reads `response.getAsJsonObject("result")?.get("sessid")`, so the
     * mocked envelope's result access must yield the inner result object.
     */
    private fun loginResult(sessid: String): JsonObject {
        val result = JsonObject()
        result.addProperty("message", "logged in")
        result.addProperty("sessid", sessid)
        return result
    }

    private fun nextConnectionGenerationForTest() {
        val m = TelnyxClient::class.java.getDeclaredMethod("nextConnectionGeneration")
        m.isAccessible = true
        m.invoke(client)
    }
}
