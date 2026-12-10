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
import java.util.UUID
import org.mockito.Mockito

/**
 * t027 regression (reconnection timer ownership and gateway registration): an
 * expiry decision resolves only the call cycle its guard captured, a newest
 * confirmed login and a newer timer published between the guarded claim and the
 * teardown win without stale effects, and the gateway RPC correlation rejects
 * uncorrelated REGED responses while a healthy path registers and emits ready
 * in FIFO order. Same reflection-only access as the login-response suite.
 */
class TelnyxClientReconnectTimerTest : BaseTest() {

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

    private fun credentialConfig() = CredentialConfig(
        sipUser = "user", sipPassword = "secret", sipCallerIDName = null,
        sipCallerIDNumber = null, fcmToken = null, ringtone = null, ringBackTone = null)

    private fun armReconnectionTimer() {
        val m = TelnyxClient::class.java.getDeclaredMethod("startReconnectionTimer")
        m.isAccessible = true
        m.invoke(client)
    }

    /** AFTER-only seam check: the guard-local timer expiry is invoked reflectively. */
    private fun fireReconnectionTimeoutIfOwned(job: Job?, epoch: Long) {
        val m = TelnyxClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("fireReconnectionTimeoutIfOwned") &&
                it.parameterTypes.contentEquals(arrayOf(Job::class.java, Long::class.java))
        } ?: error("TelnyxClient.fireReconnectionTimeoutIfOwned(...) not found (fail-before)")
        m.isAccessible = true
        m.invoke(client, job, epoch)
    }

    /** Shared throwable slot for background-thread assertions. */
    private var staleError: java.util.concurrent.atomic.AtomicReference<Throwable>? = null

    private fun staleErrorRef(): java.util.concurrent.atomic.AtomicReference<Throwable> {
        if (staleError == null) staleError = java.util.concurrent.atomic.AtomicReference()
        return staleError!!
    }

    private fun requestGatewayStatusForTest() {
        val m = TelnyxClient::class.java.getDeclaredMethod("requestGatewayStatus")
        m.isAccessible = true
        m.invoke(client)
    }

    private fun currentGatewayRpcIdForTest(): String? {
        val pending = fieldOf("v2PendingGateway") as? Any ?: return null
        val rpcId = pending.javaClass.getDeclaredField("rpcId").apply { isAccessible = true }.get(pending)
        return rpcId as? String
    }

    private fun invokeOnGatewayStateResponseConfirmed(
        sentOn: TxSocket,
        responseId: String?,
        gatewayState: String,
        sessionId: String?,
    ) {
        val m = TelnyxClient::class.java.declaredMethods.first {
            it.name.startsWith("onGatewayStateResponseConfirmed") &&
                it.parameterTypes.contentEquals(
                    arrayOf(TxSocket::class.java, String::class.java, String::class.java, String::class.java))
        } ?: error("TelnyxClient.onGatewayStateResponseConfirmed not found (fail-before)")
        m.isAccessible = true
        m.invoke(client, sentOn, responseId, gatewayState, sessionId)
    }

    // ---- Reconnection timer ownership (positive/negative barrier) ----

    @Test
    fun `reconnection timeout fires only for the owning job and epoch`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        armReconnectionTimer()
        val job = fieldOf("reconnectTimeOutJob") as? Job
        val epoch = fieldOf("v2TimerEpoch") as? Long ?: -1L
        val victimCall = mockk<Call>(relaxed = true)
        val victimId = UUID.randomUUID()
        every { victimCall.currentSignalingCallId() } returns victimId
        client.calls[victimId] = victimCall

        fireReconnectionTimeoutIfOwned(job, epoch)

        assertTrue("an owned expiry resolves reconnecting",
            (fieldOf("reconnecting") as? Boolean) == false)
        // the captured victim gets its per-call teardown exactly once and is detached
        verify(exactly = 1) { victimCall.setReconnectionTimeout() }
        assertTrue("the victim is detached from the session", !client.calls.containsKey(victimId))
        // the global reset still fires; the client-level 45003 is not re-recorded in V2 because
        // the victim call already recorded its own give-up (no fatal error after call_ended)
        verify(exactly = 1) { reconnectSocket.callNotOngoing() }
        verify(exactly = 0) { ingress.error(any(), any()) }
        assertTrue("the owning expiry clears its timer", fieldOf("reconnectTimeOutJob") == null)
    }

    @Test
    fun `reconnection timeout without calls still records the client-level 45003`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        armReconnectionTimer()
        val job = fieldOf("reconnectTimeOutJob") as? Job
        val epoch = fieldOf("v2TimerEpoch") as? Long ?: -1L

        fireReconnectionTimeoutIfOwned(job, epoch)

        verify(exactly = 1) { ingress.error(match { it.code == 45003 }, null) }
    }

    @Test
    fun `a superseded reconnection timer expiry never tears down or clears a newer timer`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        armReconnectionTimer()
        val oldJob = fieldOf("reconnectTimeOutJob") as? Job
        val oldEpoch = fieldOf("v2TimerEpoch") as? Long ?: -1L
        // A newer cycle re-arms the timer (new job + new epoch) and owns a newer call.
        armReconnectionTimer()
        val newerJob = fieldOf("reconnectTimeOutJob") as? Job
        val newerCall = mockk<Call>(relaxed = true)
        val newerCallId = UUID.randomUUID()
        every { newerCall.currentSignalingCallId() } returns newerCallId
        client.calls[newerCallId] = newerCall

        fireReconnectionTimeoutIfOwned(oldJob, oldEpoch)

        // The newer cycle is untouched: reconnecting stays owned, the newer timer stays
        // armed, and the newer call is never torn down.
        assertTrue("the newer cycle keeps reconnecting", (fieldOf("reconnecting") as? Boolean) == true)
        assertTrue("the newer timer must remain armed", (fieldOf("reconnectTimeOutJob") as? Job) === newerJob)
        assertTrue("the newer timer must stay active", newerJob?.isActive == true)
        verify(exactly = 0) { newerCall.setReconnectionTimeout() }
        verify(exactly = 0) { reconnectSocket.callNotOngoing() }
        verify(exactly = 0) { ingress.error(any(), any()) }
    }

    @Test
    fun `an expiry decision that loses the race to a newest commit never fires afterwards`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        armReconnectionTimer()
        val job = fieldOf("reconnectTimeOutJob") as? Job
        val epoch = fieldOf("v2TimerEpoch") as? Long ?: -1L
        notePendingLoginForTimer("rpc-current", reconnectSocket)
        // The newest login commit resolves the reconnection before the expiry runs.
        invokeOnLoginResponseConfirmedForTimer(reconnectSocket, "rpc-current",
            loginResponseForTimer("rpc-current", "sess-current"))

        fireReconnectionTimeoutIfOwned(job, epoch)

        assertFalse("a resolved reconnection never fires the timeout afterwards",
            (fieldOf("reconnecting") as? Boolean) == true)
        verify(exactly = 0) { reconnectSocket.callNotOngoing() }
        verify(exactly = 1) { ingress.signaling(any(), any(), any()) }
    }

    // ---- Expiry claim vs newest login/newer timer between claim and teardown ----

    private fun notePendingLoginForTimer(rpcId: String, sentOn: TxSocket) {
        val m = TelnyxClient::class.java.getDeclaredMethod(
            "v2NotePendingLogin", String::class.java, TxSocket::class.java)
        m.isAccessible = true
        m.invoke(client, rpcId, sentOn)
    }

    private fun loginResponseForTimer(id: String, sessid: Any?): JsonObject {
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

    private fun invokeOnLoginResponseConfirmedForTimer(sentOn: TxSocket, responseId: String?, response: JsonObject) {
        val m = TelnyxClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("onLoginResponseConfirmed") &&
                it.parameterTypes.contentEquals(
                    arrayOf(TxSocket::class.java, String::class.java, JsonObject::class.java, Function0::class.java))
        } ?: TelnyxClient::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("onLoginResponseConfirmed") &&
                it.parameterTypes.contentEquals(
                    arrayOf(TxSocket::class.java, String::class.java, JsonObject::class.java))
        } ?: error("TelnyxClient.onLoginResponseConfirmed not found (fail-before)")
        m.isAccessible = true
        if (m.parameterTypes.size == 3) m.invoke(client, sentOn, responseId, response)
        else m.invoke(client, sentOn, responseId, response, { })
    }

    /**
     * Deterministic production-entrypoint barrier: the expiry commits its claim
     * under the owned guard (ownership + victim capture + irrevocable detach),
     * then parks at the existing timeout logger seam BEFORE the destructive work.
     * A newest confirmed login and a newer timer/call are published in another
     * actual thread while parked. Assertions: the newest session binds; the newer
     * call is never torn down; the newer timer is not cancelled; and no stale
     * global error/reset runs against the newer cycle's ownership.
     */
    @Test
    fun `a newest login and newer timer published between expiry claim and teardown win without stale effects`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", true)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLoginForTimer("rpc-current", reconnectSocket)
        armReconnectionTimer()
        val claimedJob = fieldOf("reconnectTimeOutJob") as? Job
        val claimedEpoch = fieldOf("v2TimerEpoch") as? Long ?: -1L

        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { ingress.log(any(), any()) } answers {
            if (secondArg<String>().contains("Reconnection timeout")) {
                inFlight.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            Unit
        }
        val expiry = Thread { fireReconnectionTimeoutIfOwned(claimedJob, claimedEpoch) }
        expiry.start()
        assertTrue("expiry reached the logger seam after its claim", inFlight.await(5, TimeUnit.SECONDS))

        // NEWEST LOGIN publishes and commits while the expiry thread is parked after
        // its guarded claim; a NEWER timer is armed and a NEWER call is registered.
        notePendingLoginForTimer("rpc-newest", reconnectSocket)
        invokeOnLoginResponseConfirmedForTimer(reconnectSocket, "rpc-newest",
            loginResponseForTimer("rpc-newest", "sess-newest"))
        armReconnectionTimer()
        val newerJob = fieldOf("reconnectTimeOutJob") as? Job
        val newerCall = mockk<Call>(relaxed = true)
        val newerCallId = UUID.randomUUID()
        every { newerCall.currentSignalingCallId() } returns newerCallId
        client.calls[newerCallId] = newerCall

        release.countDown()
        expiry.join(5_000)

        // zero stale teardown: the newer call is never torn down
        verify(exactly = 0) { newerCall.setReconnectionTimeout() }
        // no stale global error/reset against the newer cycle's ownership
        verify(exactly = 0) { ingress.error(any(), any()) }
        verify(exactly = 0) { reconnectSocket.callNotOngoing() }
        // no newer-timer cancellation
        assertTrue("the newer timer must remain armed", (fieldOf("reconnectTimeOutJob") as? Job) === newerJob)
        assertTrue("the newer timer must stay active", newerJob?.isActive == true)
        // the newest session binds and reconnecting stays resolved
        assertEquals("newest correlated response binds its session", "sess-newest", client.sessid)
        assertFalse((fieldOf("reconnecting") as? Boolean) == true)
    }
    // ---- B-WIN: auth owner publication precedes any capture auth/clear effect ----

    /**
     * B-WIN barrier: a newer auth entrypoint publishes its owner BEFORE its
     * capture authenticate (parked here via the existing ingress.authenticate
     * seam in another actual thread). An older login response dispatched during
     * the parked window must be rejected: its rpcId no longer matches the
     * publication. On the pre-correction source (owner published AFTER the
     * capture authenticate) the stale response binds the old session — functional
     * red; on the corrected source it binds nothing and the newest response binds.
     */
    @Test
    fun `a newer auth owner published before its capture auth rejects an older login response`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", false)
        setField("credentialSessionConfig", credentialConfig())
        notePendingLoginForTimer("rpc-old", reconnectSocket)
        val sessidBefore = client.sessid

        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val inFlight = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { ingress.authenticate(any(), any(), any()) } answers {
            events.add("authenticate")
            inFlight.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        every { ingress.signaling(any(), any(), any()) } answers {
            events.add("signaling:" + thirdArg<String>())
        }
        val newerAuth = Thread {
            try { client.credentialLogin(credentialConfig()) }
            catch (t: Throwable) { staleErrorRef().set(t) }
        }
        staleErrorRef().set(null)
        newerAuth.start()
        assertTrue("newer auth reached the capture authenticate seam", inFlight.await(5, TimeUnit.SECONDS))

        // THE OLD RESPONSE DISPATCHES while the newer auth is parked inside its
        // capture authenticate: the corrected owner publication happened first, so
        // the pending rpcId no longer matches the stale response.
        invokeOnLoginResponseConfirmedForTimer(reconnectSocket, "rpc-old",
            loginResponseForTimer("rpc-old", "sess-old"))

        release.countDown()
        newerAuth.join(5_000)
        staleErrorRef().get()?.let { throw AssertionError("newer auth failed", it) }

        // zero stale binds: the older response never binds
        assertEquals("older response must not bind an old session", sessidBefore, client.sessid)
        // the genuine newest response binds — its id is the rpcId the newer auth
        // published (the login RPC id), so the correlated commit matches it.
        val newestPendingId = fieldOf("v2PendingLogin")?.let { pending ->
            pending.javaClass.getDeclaredField("rpcId").apply { isAccessible = true }.get(pending) as? String
        } ?: error("no pending login publication")
        invokeOnLoginResponseConfirmedForTimer(reconnectSocket, newestPendingId,
            loginResponseForTimer(newestPendingId, "sess-newest"))
        assertEquals("newest correlated response binds its session", "sess-newest", client.sessid)
        // FIFO: the newer capture authenticate is recorded BEFORE the newest session
        // publication, and the stale session is never published on the corrected source.
        assertEquals(
            "capture FIFO: authenticate precedes the newest session; no stale session is published",
            listOf("authenticate", "signaling:sess-newest"), events)
    }

    // ---- B-GW: gateway RPC correlation ----

    /**
     * Stale REGED response: an uncorrelated gateway RPC response (wrong id) must
     * not complete a registration — no onLoginSuccessful side effects, no session
     * rebind, no ready. The genuine correlated response then completes normally.
     */
    @Test
    fun `a stale REGED gateway response cannot complete a newer auth registration`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", false)
        setField("waitingForReg", true)
        setField("credentialSessionConfig", credentialConfig())
        val sessidBefore = client.sessid

        requestGatewayStatusForTest()
        val gatewayRpcId = currentGatewayRpcIdForTest()

        // stale id
        invokeOnGatewayStateResponseConfirmed(reconnectSocket, "wrong-id", "REGED", "sess-old")

        assertEquals("stale REGED must not bind", sessidBefore, client.sessid)
        verify(exactly = 0) { ingress.signaling(any(), any(), withArg<String> { assertEquals("sess-old", it) }) }
        verify(exactly = 0) { ingress.ready() }

        // genuine correlated response
        invokeOnGatewayStateResponseConfirmed(reconnectSocket, gatewayRpcId, "REGED", "sess-gw")
        testDispatcher.scheduler.runCurrent()
        assertEquals("correlated REGED binds its session", "sess-gw", client.sessid)
        verify(exactly = 1) { ingress.signaling(any(), any(), withArg<String> { assertEquals("sess-gw", it) }) }
        verify(exactly = 1) { ingress.ready() }
        assertTrue((fieldOf("reconnectTimeOutJob") as? Job) == null)
    }

    /**
     * Healthy initial gateway path: login response bound the session context, the
     * correlated gateway RPC response completes registration (REGED) and the
     * client_ready/session_timings are emitted in FIFO order with the login
     * publication.
     */
    @Test
    fun `healthy initial gateway path registers and emits ready in FIFO order`() {
        val ingress = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = ingress
        setField("reconnecting", false)
        setField("waitingForReg", true)
        setField("credentialSessionConfig", credentialConfig())
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        every { ingress.signaling(any(), any(), any()) } answers {
            events.add("signaling:" + thirdArg<String>())
        }
        every { ingress.ready() } answers { events.add("ready") }
        // simulate the login response having already bound the session
        notePendingLoginForTimer("rpc-login", reconnectSocket)
        invokeOnLoginResponseConfirmedForTimer(reconnectSocket, "rpc-login", loginResponseForTimer("rpc-login", "sess-login"))

        requestGatewayStatusForTest()
        val gatewayRpcId = currentGatewayRpcIdForTest()

        invokeOnGatewayStateResponseConfirmed(reconnectSocket, gatewayRpcId, "REGED", "sess-gw")
        testDispatcher.scheduler.runCurrent()

        assertEquals("gateway REGED completes the registration with the server sessid", "sess-gw", client.sessid)
        // FIFO: the login publication precedes the gateway publication, and the
        // client_ready/session_timings (ready) follow the registration.
        assertEquals(
            "capture FIFO: login session precedes gateway session; ready last",
            listOf("signaling:sess-login", "signaling:sess-gw", "ready"), events)
    }
}
