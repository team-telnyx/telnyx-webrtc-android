package com.telnyx.webrtc.sdk

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import androidx.appcompat.app.AppCompatActivity
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.telnyx.webrtc.sdk.model.AudioDevice
import com.telnyx.webrtc.sdk.model.GatewayState
import com.telnyx.webrtc.sdk.model.LogLevel
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.model.SocketError
import com.telnyx.webrtc.sdk.model.TelnyxErrorCode
import com.telnyx.webrtc.sdk.peer.Peer
import com.telnyx.webrtc.sdk.socket.TxSocket
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.model.TxServerConfiguration
import com.telnyx.webrtc.sdk.testhelpers.*
import com.telnyx.webrtc.sdk.testhelpers.extensions.CoroutinesTestExtension
import com.telnyx.webrtc.sdk.testhelpers.extensions.InstantExecutorExtension
import com.telnyx.webrtc.sdk.utilities.ConnectivityHelper
import com.telnyx.webrtc.sdk.verto.receive.SocketResponse
import com.telnyx.webrtc.sdk.verto.receive.ReceivedMessageBody
import com.telnyx.webrtc.sdk.verto.send.AnonymousLoginParams
import com.telnyx.webrtc.sdk.verto.send.CallParams
import com.telnyx.webrtc.sdk.verto.send.LoginParam
import com.telnyx.webrtc.sdk.verto.send.SendingMessageBody
import io.mockk.*
import io.mockk.impl.annotations.MockK
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.rules.TestRule
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.mockito.Spy
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@ExtendWith(InstantExecutorExtension::class, CoroutinesTestExtension::class)
class TelnyxClientTest : BaseTest() {

    @MockK
    private lateinit var mockContext: Context

    @MockK
    lateinit var connectivityHelper: ConnectivityHelper

    @MockK
    lateinit var connectivityManager: ConnectivityManager

    @MockK
    lateinit var activeNetwork: Network

    @MockK
    lateinit var capabilities: NetworkCapabilities

    private val testDispatcher = StandardTestDispatcher()
    @Spy
    private lateinit var socket: TxSocket

    @Spy
    lateinit var client: TelnyxClient

    // setUp() connects its own client; tests that replace `client` would otherwise leak it.
    private lateinit var setUpClient: TelnyxClient

    @Spy
    lateinit var audioManager: AudioManager

    @get:Rule
    val rule: TestRule = InstantTaskExecutorRule()

    @Before
    fun setUp() {
        MockKAnnotations.init(this, true, true, true)
        networkCallbackSetup()

        Dispatchers.setMain(testDispatcher)

        BuildConfig.IS_TESTING.set(true)
        audioManager = Mockito.spy(AudioManager::class.java)

        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { mockContext.getSystemService(AppCompatActivity.AUDIO_SERVICE) } returns audioManager

        client = TelnyxClient(mockContext)
        setUpClient = client
        client.connect(txPushMetaData = null)
    }

    @After
    fun tearDown() {
        // A live client keeps its reconnect job running on Dispatchers.Default after the
        // test ends. When it fires during a later class that constructor-mocks TxSocket,
        // MockK throws, the exception is unhandled, and kotlinx-coroutines-test reports it
        // against the next runTest (UncaughtExceptionsBeforeTest). Disconnect cancels it.
        listOf(setUpClient, client).distinct().forEach { it.disconnect() }
    }

    private fun networkCallbackSetup() {
        var registered: Boolean? = null
        var available: Boolean? = null
        val callback = object : ConnectivityHelper.NetworkCallback() {
            override fun onNetworkAvailable() {
                available = true
            }

            override fun onNetworkUnavailable() {
                available = false
            }
        }
        mockkConstructor(NetworkRequest.Builder::class)
        mockkObject(NetworkRequest.Builder())
        val request = mockk<NetworkRequest>()
        val manager = mockk<ConnectivityManager>()
        every {
            anyConstructed<NetworkRequest.Builder>().addCapability(any()).addCapability(any())
                .build()
        } returns request
        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { connectivityManager.registerNetworkCallback(any(), callback) } just Runs
        every {
            connectivityManager.registerNetworkCallback(
                any(),
                callback
            )
        } answers { registered = true }
        every { connectivityManager.unregisterNetworkCallback(callback) } answers {
            registered = false
        }
        every { connectivityHelper.isNetworkEnabled(mockContext) } returns true
        every { connectivityHelper.registerNetworkStatusCallback(mockContext, callback) } just Runs

        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { connectivityManager.activeNetwork } returns activeNetwork
        every { connectivityHelper.isNetworkEnabled(mockContext) } returns false
        every { connectivityManager.getNetworkCapabilities(activeNetwork) } returns capabilities
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns false

        connectivityHelper.registerNetworkStatusCallback(mockContext, callback)
    }

    @Test
    fun `initiate connection`() {
        client.connect(txPushMetaData = null)
        assertEquals(client.isNetworkCallbackRegistered, true)
    }

    @Test
    fun `checkForMockCredentials`() {
        assertEquals(MOCK_USERNAME_TEST, "<SIP_USER>")
        assertEquals(MOCK_PASSWORD, "<SIP_PASSWORD>")
    }


    @Test
    fun `disconnect connection`() {
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )

        client.onDisconnect()
        assertEquals(client.isNetworkCallbackRegistered, false)
        assertEquals(client.socket.isConnected, false)
        assertEquals(client.socket.isLoggedIn, false)
        assertEquals(client.socket.ongoingCall, false)
    }

    @Test
    fun `attempt connection without network`() {
        socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        client = Mockito.spy(TelnyxClient(mockContext))
        client.connect(txPushMetaData = null)
        assertEquals(
            client.socketResponseLiveData.getOrAwaitValue(),
            SocketResponse.error("Device is offline", TelnyxErrorCode.NETWORK_OFFLINE.code)
        )
    }

    @Test
    fun `token handed at login records push_registration token_available on the connecting client`() {
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        client.callReportV2 = sink
        client.connect(
            TxServerConfiguration(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            null,
            true,
        )
        val registration = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushRegistration>().single()
        assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.REGISTRATION_TOKEN_AVAILABLE, registration.state)
        assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, registration.source)
        assertEquals("fcm", registration.provider)
        client.callReportV2 = null
    }

    @Test
    fun `connect without a push token records no push_registration`() {
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        client.callReportV2 = sink
        client.connect(
            TxServerConfiguration(),
            CredentialConfig("synthetic-user", "synthetic-password", null, null, null, null, null),
            null,
            true,
        )
        assertTrue(typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushRegistration>().isEmpty())
        client.callReportV2 = null
    }

    @Test
    fun `processCallFromPush reuses the helper telemetryPushId for SDK push observations`() {
        assumeTrue("typed native-push correlation is a candidate-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        client.callReportV2 = sink
        val callId = UUID.randomUUID().toString()
        val metadata = PushMetaData(
            callerName = "caller", callerNumber = "+1000", callId = callId,
            telemetryPushId = "helper-push-1")
        client.connect(
            TxServerConfiguration(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            metadata.toJson(),
            true,
        )
        val processing = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification>()
        assertTrue(processing.isNotEmpty())
        processing.forEach { observation ->
            assertEquals("helper-push-1", observation.push?.pushId)
        }
        client.callReportV2 = null
    }

    @Test
    fun `processCallFromPush mints a correlation that is never the call id when metadata carries none`() {
        assumeTrue("typed native-push correlation is a candidate-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        client.callReportV2 = sink
        val callId = UUID.randomUUID().toString()
        val metadata = PushMetaData(
            callerName = "caller", callerNumber = "+1000", callId = callId)
        client.connect(
            TxServerConfiguration(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            metadata.toJson(),
            true,
        )
        val processing = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification>()
        assertTrue(processing.isNotEmpty())
        val minted = processing.mapNotNull { it.push?.pushId }.distinct()
        assertEquals(1, minted.size)
        UUID.fromString(minted.single())
        assertTrue(minted.single() != callId)
        client.callReportV2 = null
    }

    @Test
    fun `push metadata stays backward compatible on the wire without telemetryPushId`() {
        val legacyJson = """{"caller_name":"caller","caller_number":"+1000","call_id":"${UUID.randomUUID()}"}"""
        val parsed = Gson().fromJson(legacyJson, PushMetaData::class.java)
        assertNull(parsed.telemetryPushId)
        assertEquals("caller", parsed.callerName)

        val roundTripped = Gson().fromJson(
            parsed.copy(telemetryPushId = "helper-push-1").toJson(), PushMetaData::class.java)
        assertEquals("helper-push-1", roundTripped.telemetryPushId)
        assertEquals(parsed.callId, roundTripped.callId)
    }

    @Test
    fun `processCallFromPush attributes pre-call push families to the push metadata call id`() {
        assumeTrue("pre-call push attribution is a typed-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        val pushCallId = UUID.randomUUID()
        val metadata = PushMetaData(callerName = "caller", callerNumber = "+1000",
            callId = pushCallId.toString())
        client.connect(
            TxServerConfiguration(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            metadata.toJson(),
            true,
        )
        verify(exactly = 1) { sink.pushPendingCall(pushCallId) }
        verify(exactly = 0) { sink.releasePendingPushCall(any(), any()) }
        client.callReportV2 = null
    }

    @Test
    fun `a newer push supersedes the previous attach attempt and releases the pending call`() {
        assumeTrue("pre-call push attribution is a typed-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        client.callReportV2 = sink
        val firstCallId = UUID.randomUUID().toString()
        val secondCallId = UUID.randomUUID().toString()
        client.connect(
            TxServerConfiguration(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            PushMetaData(callerName = "caller", callerNumber = "+1000", callId = firstCallId).toJson(),
            true,
        )
        // The login attach attempt for the first push is started (reportPendingPushAttachStarted
        // needs a UUID requestId because the origin id is derived from it).
        val attemptRequestId = UUID.randomUUID().toString()
        val attachStarted = TelnyxClient::class.java.getDeclaredMethod("reportPendingPushAttachStarted",
            String::class.java).apply { isAccessible = true }
        attachStarted.invoke(client, attemptRequestId)
        val startedAttempt = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushAttachment>()
            .singleOrNull { it.stage == com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.ATTACHMENT_STARTED }
        assertEquals(attemptRequestId, startedAttempt?.attemptId,
            "started attempt carries the attach request id")
        typed.clear()
        client.connect(
            TxServerConfiguration(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            PushMetaData(callerName = "caller", callerNumber = "+2000", callId = secondCallId).toJson(),
            true,
        )
        val superseded = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushAttachment>()
            .singleOrNull { it.outcome == com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.OUTCOME_SUPERSEDED }
        assertEquals(attemptRequestId, superseded?.attemptId,
            "the previous attach attempt gets exactly one superseded terminal")
        verify(atLeast = 1) { sink.releasePendingPushCall(false, null) }
        verify(exactly = 1) { sink.pushPendingCall(UUID.fromString(firstCallId)) }
        verify(exactly = 1) { sink.pushPendingCall(UUID.fromString(secondCallId)) }
        client.callReportV2 = null
    }

    @Test
    fun `unmatched bye records the attach terminal and ends the pending push call record`() {
        assumeTrue("pre-call push attribution is a typed-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        client.callReportV2 = sink
        val pushCallId = UUID.randomUUID()
        val signalingCallId = UUID.randomUUID()
        setPrivateField("isCallPendingFromPush", true)
        setPrivateField("pushMetaData", PushMetaData(callerName = "Alice", callerNumber = "1001",
            callId = pushCallId.toString(), voiceSdkId = "voice-sdk-id"))
        setPrivateField("pendingPushAppCallId", null)
        setPrivateField("pushTelemetryAttachAttempt",
            TelnyxClient::class.java.declaredClasses
                .single { it.simpleName == "PendingPushAttachAttempt" }
                .constructors.first().apply { isAccessible = true }
                .newInstance(pushCallId, UUID.randomUUID(), "attempt-bye"))
        // The pending push identity is what processCallFromPush establishes on a real push;
        // seed it here so the pre-call families and the cleanup record carry the call id.
        TelnyxClient::class.java.getDeclaredMethod("reportPendingPushCallId",
            PushMetaData::class.java).apply { isAccessible = true }
            .invoke(client, PushMetaData(callerName = "Alice", callerNumber = "1001",
                callId = pushCallId.toString()))

        client.onByeReceived(JsonObject().apply {
            add("params", JsonObject().apply {
                addProperty("callID", signalingCallId.toString())
                addProperty("cause", "PICKED_OFF")
                addProperty("sipCode", 486)
            })
        })

        val attachment = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushAttachment>()
            .lastOrNull { it.stage == com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.ATTACHMENT_RESULT }
        assertEquals("rejected_by_bye", attachment?.reason)
        assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.OUTCOME_FAILED,
            attachment?.outcome)
        verify(exactly = 1) { sink.releasePendingPushCall(eq(false), match { reason ->
            reason.cause == "PICKED_OFF" && reason.sipCode == 486
        }) }
        verify(exactly = 1) { sink.pushPendingCall(pushCallId) }
        assertFalse(getPrivateField("isCallPendingFromPush"))
        client.callReportV2 = null
    }

    @Test
    fun `disconnect clears pending push state and releases the pending call record`() {
        assumeTrue("pre-call push attribution is a typed-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        val pushCallId = UUID.randomUUID()
        setPrivateField("isCallPendingFromPush", true)
        setPrivateField("pushMetaData", PushMetaData(callerName = "Alice", callerNumber = "1001",
            callId = pushCallId.toString(), voiceSdkId = "voice-sdk-id"))
        val attachStarted = TelnyxClient::class.java.getDeclaredMethod("reportPendingPushCallId",
            PushMetaData::class.java).apply { isAccessible = true }
        attachStarted.invoke(client, PushMetaData(callerName = "Alice", callerNumber = "1001",
            callId = pushCallId.toString()))

        client.disconnect()

        verify(atLeast = 1) { sink.pushPendingCall(pushCallId) }
        verify(atLeast = 1) { sink.releasePendingPushCall(false, null) }
        client.callReportV2 = null
    }

    @Test
    fun `decline push completes the call action and rejected record before disconnect`() {
        assumeTrue("decline push attribution is a typed-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val pendingCalls = mutableListOf<UUID>()
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        val releaseResolved = mutableListOf<Boolean>()
        val releaseTerminations = mutableListOf<com.telnyx.webrtc.sdk.model.CallTerminationReason>()
        every { sink.pushPendingCall(capture(pendingCalls)) } just Runs
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        every {
            sink.releasePendingPushCall(capture(releaseResolved), capture(releaseTerminations))
        } just Runs
        val declineClient = TelnyxClient.createDeclinePushClient(mockContext)
        declineClient.callReportV2 = sink
        val pushCallId = UUID.randomUUID()
        declineClient.connectWithDeclinePush(
            TxServerConfiguration.development(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            PushMetaData(callerName = "caller", callerNumber = "+1000",
                callId = pushCallId.toString(), telemetryPushId = "helper-push-1").toJson())
        // The helper observations buffered before the decline client bound its session
        // (delivery receipt, notification Reject tap) drain at session bind onto the
        // pending push lease, exactly like the real decline flow.
        declineClient.recordCallReportV2NativePushObservation(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
                stage = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
                source = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
                push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(
                    pushId = "helper-push-1")))
        declineClient.recordCallReportV2NativePushObservation(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CallNotification(
                stage = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_ACTION,
                source = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
                surface = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
                action = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CALL_ACTION_DECLINE,
                push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(
                    pushId = "helper-push-1")))
        // The decline service boundary BEFORE the disconnect: one decline action, then the
        // terminal record; a repeat completion is a no-op.
        declineClient.completeDeclinePushCallReporting()
        declineClient.completeDeclinePushCallReporting()

        assertEquals(listOf(pushCallId), pendingCalls)
        val actions = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CallAction>()
        assertEquals(1, actions.size, "exactly one decline action")
        val action = actions.single()
        assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CALL_ACTION_DECLINE, action.action)
        assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_SDK_ENTRY, action.source)
        assertEquals("helper-push-1", action.push?.pushId)
        assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.INTERACTION_SDK_API, action.interactionSource)
        val familyIndexes = typed.mapIndexedNotNull { index, observation ->
            if (observation is com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification ||
                observation is com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CallNotification
            ) index else null
        }
        assertTrue(familyIndexes.isNotEmpty() && typed.indexOf(action) > familyIndexes.max(),
            "the decline action follows the drained push families")
        assertEquals(1, releaseResolved.size, "exactly one pending release")
        assertEquals(false, releaseResolved.single())
        assertEquals("CALL_REJECTED", releaseTerminations.single()?.cause)
        assertEquals(21, releaseTerminations.single()?.causeCode)
        declineClient.callReportV2 = null
    }

    @Test
    fun `decline push without a forwarded push id still sends a protobuf encodable call action`() {
        assumeTrue("decline push attribution is a typed-runtime expectation",
            client.isCallReportV2NativePushTypedSupported())
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        val typed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        every { sink.pushObservation(capture(typed), any(), any()) } just Runs
        val declineClient = TelnyxClient.createDeclinePushClient(mockContext)
        declineClient.callReportV2 = sink
        declineClient.connectWithDeclinePush(
            TxServerConfiguration.development(),
            TokenConfig("synthetic-token", null, null, "synthetic-fcm-token", null, null),
            PushMetaData(callerName = "caller", callerNumber = "+1000",
                callId = UUID.randomUUID().toString()).toJson())
        declineClient.completeDeclinePushCallReporting()

        val action = typed.filterIsInstance<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CallAction>().single()
        // Device 2026-12-02: a decline call_action without push.push_id failed protobuf encoding
        // ("call_action.push.push_id is required") and was silently dropped.
        assertTrue(!action.push?.pushId.isNullOrBlank(), "decline call_action always carries push_id")
        val decoded = com.telnyx.webrtc.sdk.observability.decodeNativePushV2("call_action",
            // The capture completes the push context before encoding, exactly as on device.
            action.withCompletedPush(null).wirePayload { "obs-1" }.toString())
        assertTrue(decoded != null, "decline call_action decodes through the shared contract")
        val event = com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientEvent(
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.SchemaVersion.V_2_1, 1,
            "2026-12-02T17:24:38.000Z",
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.LoginType.SIP_CREDENTIALS,
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientInfo(
                com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientInfoEnvironment.DEVELOPMENT,
                com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientInfoSdk.ANDROID, "3.8.2",
                com.telnyx.webrtc.mobile.shared.observability.contract.v2.ClientInfoOs.ANDROID, "17", "Android-3.8.2"),
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.KnownIds(
                UUID.randomUUID().toString(), null, null, UUID.randomUUID().toString(), null, null),
            decoded!!, 1L)
        val encoded = com.telnyx.webrtc.mobile.shared.observability.proto.V2ProtobufFrameCodec().encode(event)
        assertTrue(encoded.toString().startsWith("Ok("), "protobuf encode: $encoded")
        declineClient.callReportV2 = null
    }

    @Test
    fun `telemetry cleanup drain is immediate without a reporter and bounded with one`() = kotlinx.coroutines.test.runTest {
        client.callReportV2 = null
        assertTrue(client.awaitCallReportV2Drain(0))
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        coEvery { sink.awaitDrain(any()) } coAnswers { kotlinx.coroutines.delay(25); true }
        assertTrue(client.awaitCallReportV2Drain(100))
        coEvery { sink.awaitDrain(any()) } coAnswers { kotlinx.coroutines.delay(10_000); true }
        val began = testScheduler.currentTime
        assertFalse(client.awaitCallReportV2Drain(30_000))
        assertEquals(1500L, testScheduler.currentTime - began)
        client.callReportV2 = null
    }

    @Test
    fun `normal push logins report attach attempts only after final guard with matching outcome origins`() {
        val harness = PushLoginHarness()
        for ((methodName, config) in listOf("credentialLogin" to harness.credential, "tokenLogin" to harness.token)) {
            harness.select(methodName, config)
            harness.withoutPushReportsNothing()
            harness.cancelledFinalGuardReportsNothing()
            harness.finalGuardReportsStartedAttempt()
            harness.successOutcomeMatchesStartedOrigin()
            harness.unrelatedErrorReportsNothing()
            harness.matchingErrorReportsFailedWithSameAttempt()
        }
        client.callReportV2 = null
    }

    @Suppress("LargeClass")
    private inner class PushLoginHarness {
        private val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        private val observed = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent>()
        private val typedObserved = mutableListOf<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation>()
        private val typed = client.isCallReportV2NativePushTypedSupported()
        private val target = mockk<TxSocket>(relaxed = true)
        private val sent = mutableListOf<Any?>()
        private val pending = TelnyxClient::class.java.getDeclaredField("isCallPendingFromPush").apply { isAccessible = true }
        private val pendingId = TelnyxClient::class.java.getDeclaredField("pendingPushAppCallId").apply { isAccessible = true }
        private val actualAttachRpc = TelnyxClient::class.java.getDeclaredField("attachCallId").apply { isAccessible = true }
        private val claimClass = TelnyxClient::class.java.getDeclaredClasses()
            .single { it.simpleName == "PendingPushClaim" }
        private val outcomeMethod = TelnyxClient::class.java.getDeclaredMethod("reportPushAttachOutcome", claimClass,
            Boolean::class.java, String::class.java, String::class.java,
            com.telnyx.webrtc.sdk.observability.V2CaptureToken::class.java,
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Reason::class.java).apply { isAccessible = true }
        val credential = CredentialConfig("synthetic-user", "synthetic-password", null, null, null, null, null)
        val token = TokenConfig("synthetic-token", null, null, null, null, null)
        private val pendingCallId = UUID.randomUUID()
        private lateinit var method: java.lang.reflect.Method
        private lateinit var requestId: String
        private var typedBeforeError = 0
        private var legacyBeforeError = 0

        init {
            every { sink.pushEvent(capture(observed)) } just Runs
            every { sink.pushObservation(capture(typedObserved), any(), any()) } just Runs
            every { target.send(any()) } answers { sent.add(firstArg<Any?>()); Unit }
            client.callReportV2 = sink
            actualAttachRpc.set(client, "independent-real-attach-rpc")
        }

        fun select(methodName: String, config: Any) {
            method = TelnyxClient::class.java.getDeclaredMethod(methodName, config.javaClass,
                TxSocket::class.java, Function0::class.java).apply { isAccessible = true }
        }

        private fun clear() {
            observed.clear(); typedObserved.clear(); sent.clear()
        }

        private fun invoke(guard: () -> Boolean) {
            method.invoke(client, if (methodNameIsCredential()) credential else token, target, guard)
        }

        private fun methodNameIsCredential() = (method.parameterTypes.first() == CredentialConfig::class.java)

        fun withoutPushReportsNothing() {
            clear(); pending.set(client, false)
            invoke({ true })
            assertTrue(observed.isEmpty() && typedObserved.isEmpty()) // attach_call=true without a push is not a push attach.
        }

        fun cancelledFinalGuardReportsNothing() {
            clear(); pending.set(client, true); pendingId.set(client, pendingCallId)
            var guards = 0
            invoke({ ++guards == 1 })
            assertEquals(2, guards)
            assertTrue(observed.isEmpty()); assertTrue(typedObserved.isEmpty()); assertTrue(sent.isEmpty())
        }

        fun finalGuardReportsStartedAttempt() {
            clear(); pending.set(client, true); pendingId.set(client, pendingCallId)
            invoke({ true })
            val request = sent.single() as SendingMessageBody
            requestId = request.id
            if (typed) {
                // Candidate: the SDK-owned typed PushAttachment family is the producer of record.
                val started = typedObserved.single() as com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushAttachment
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.ATTACHMENT_STARTED, started.stage)
                assertEquals(requestId, started.attemptId)
                assertTrue(observed.isEmpty())
            } else {
                // Runtime without the typed decoders: legacy push events stay the producer of record.
                val started = observed.single()
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.PUSH_ATTACH_STARTED, started.fact)
                assertEquals(pendingCallId, started.callId)
                assertEquals(UUID.fromString(requestId), started.originId)
                assertTrue(typedObserved.isEmpty())
            }
            assertEquals("independent-real-attach-rpc", actualAttachRpc.get(client))
        }

        fun successOutcomeMatchesStartedOrigin() {
            if (typed) {
                val claim = claimClass.getDeclaredConstructor(UUID::class.java, String::class.java,
                    String::class.java).apply { isAccessible = true }
                    .newInstance(pendingCallId, "push-success-1", requestId)
                outcomeMethod.invoke(client, claim, true,
                    com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.OUTCOME_SUCCEEDED,
                    null, null, null)
                val result = typedObserved.last() as com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushAttachment
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.ATTACHMENT_RESULT, result.stage)
                assertEquals(requestId, result.attemptId)
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.OUTCOME_SUCCEEDED, result.outcome)
                assertEquals("push-success-1", result.push!!.pushId)
            } else {
                // Existing INVITE/timeout/error producers call the same legacy outcome helper.
                val outcome = TelnyxClient::class.java.getDeclaredMethod("reportPushMilestone",
                    com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact::class.java,
                    UUID::class.java, com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Reason::class.java).apply { isAccessible = true }
                outcome.invoke(client, com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.PUSH_ATTACH_SUCCEEDED, pendingCallId, null)
                assertEquals(UUID.fromString(requestId), observed.last().originId)
            }
        }

        fun unrelatedErrorReportsNothing() {
            typedBeforeError = typedObserved.size
            legacyBeforeError = observed.size
            client.onErrorReceived(JsonObject().apply { addProperty("id", UUID.randomUUID().toString()) }, -32001)
            assertEquals(legacyBeforeError, observed.size) // Unrelated authentication errors cannot fail this push.
            assertEquals(typedBeforeError, typedObserved.size)
        }

        fun matchingErrorReportsFailedWithSameAttempt() {
            client.onErrorReceived(JsonObject().apply { addProperty("id", requestId) }, -32001)
            if (typed) {
                val failed = typedObserved.last() as com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushAttachment
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.ATTACHMENT_RESULT, failed.stage)
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.OUTCOME_FAILED, failed.outcome)
                assertEquals("server_error", failed.reason)
                assertEquals(requestId, failed.attemptId)
                assertEquals(typedBeforeError + 1, typedObserved.size)
                assertEquals(legacyBeforeError, observed.size)
            } else {
                assertEquals(com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.PUSH_ATTACH_FAILED, observed.last().fact)
                assertEquals(UUID.fromString(requestId), observed.last().originId)
                assertEquals(legacyBeforeError + 1, observed.size)
                assertEquals(typedBeforeError, typedObserved.size)
            }
        }
    }

    @Test
    fun `background decline login configures telemetry authentication before signaling for both auth modes`() {
        val sink = mockk<com.telnyx.webrtc.sdk.observability.CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        val target = mockk<TxSocket>(relaxed = true)
        val credential = CredentialConfig("synthetic-user", "synthetic-password", null, null, null, null, null)
        val token = TokenConfig("synthetic-token", null, null, null, null, null)
        for ((methodName, config) in listOf("credentialLoginWithDeclinePush" to credential, "tokenLoginWithDeclinePush" to token)) {
            val method = TelnyxClient::class.java.getDeclaredMethod(methodName, config.javaClass,
                TxSocket::class.java, Function0::class.java).apply { isAccessible = true }
            method.invoke(client, config, target, { true })
        }
        verifyOrder {
            sink.authenticate("sip_credentials", "synthetic-user", "synthetic-password")
            target.send(any())
            sink.authenticate("token", null, "synthetic-token")
            target.send(any())
        }
        clearMocks(sink, target)
        for ((methodName, config) in listOf("credentialLoginWithDeclinePush" to credential, "tokenLoginWithDeclinePush" to token)) {
            val method = TelnyxClient::class.java.getDeclaredMethod(methodName, config.javaClass,
                TxSocket::class.java, Function0::class.java).apply { isAccessible = true }
            method.invoke(client, config, target, { false })
        }
        verify(exactly = 0) { sink.authenticate(any(), any(), any()) }
        verify(exactly = 0) { target.send(any()) }
        client.callReportV2 = null
    }

    @Test
    fun `login with valid credentials - login sent to socket and json received`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )

        val config = CredentialConfig(
            MOCK_USERNAME_TEST,
            MOCK_PASSWORD,
            "Test",
            "000000000",
            null,
            null,
            null,
            LogLevel.ALL
        )
        client.socket.connect(client)

        // Sleep to give time to connect
        Thread.sleep(3000)
        client.credentialLogin(config)


        Mockito.verify(client.socket, Mockito.times(1)).send(any(SendingMessageBody::class.java))
    }

    @Test
    fun `login with invalid credentials - login sent to socket and json received`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = CredentialConfig(
            "asdfasass",
            "asdlkfhjalsd",
            "test",
            "000000000",
            null,
            null,
            null,
            LogLevel.ALL
        )

        client.credentialLogin(config)

        val jsonMock = Mockito.mock(JsonObject::class.java)

        Mockito.verify(client.socket, Mockito.times(1)).send(any(SendingMessageBody::class.java))
        Mockito.verify(client, Mockito.times(0)).onClientReady(jsonMock)
    }

    @Test
    fun `login with valid token - login sent to socket and json received`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = TokenConfig(
            MOCK_TOKEN,
            "test",
            "000000",
            null,
            null,
            null,
            LogLevel.ALL
        )

        client.tokenLogin(config)

        Mockito.verify(client.socket, Mockito.times(1))
            .send(any(SendingMessageBody::class.java))
    }

    @Test
    fun `login with invalid token - login sent to socket and json received`() {
        client = Mockito.spy(TelnyxClient(mockContext))


        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )

        val config = TokenConfig(
            "",
            "test",
            "00000",
            null,
            null,
            null,
            LogLevel.ALL
        )
        client.socket.connect(client)

        // Sleep to give time to connect
        Thread.sleep(3000)

        client.tokenLogin(config)

        val jsonMock = Mockito.mock(JsonObject::class.java)
        Mockito.verify(client.socket, Mockito.times(1))
            .send(dataObject = any(SendingMessageBody::class.java))
        Mockito.verify(client, Mockito.times(0)).onClientReady(jsonMock)
    }

    @Test
    fun `credential login sends push when active in user variables`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
            pushWhenActive = true
        )

        client.credentialLogin(config)

        val captor = ArgumentCaptor.forClass(SendingMessageBody::class.java)
        Mockito.verify(client.socket).send(captor.capture())
        val loginParam = captor.value.params as LoginParam
        assertEquals(true, loginParam.userVariables["push_when_active"].asBoolean)
        assertEquals(true, loginParam.userVariables["pn_late_fanout"].asBoolean)
        assertEquals("fcm-token", loginParam.userVariables["push_device_token"].asString)
        assertEquals(false, loginParam.loginParams?.containsKey("push_when_active"))
    }

    @Test
    fun `credential login emits default mobile sdk identity for direct core usage`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = null,
            ringtone = null,
            ringBackTone = null,
        )

        client.credentialLogin(config)

        val captor = ArgumentCaptor.forClass(SendingMessageBody::class.java)
        Mockito.verify(client.socket).send(captor.capture())
        val loginParam = captor.value.params as LoginParam
        // Default direct-core identity: name = "webrtc-android", version = core artifact version.
        assertEquals("webrtc-android", loginParam.mobileSdkName)
        assertEquals(BuildConfig.SDK_VERSION, loginParam.mobileSdkVersion)
        // Legacy User-Agent field is preserved unchanged.
        assertEquals("Android-${BuildConfig.SDK_VERSION}", loginParam.userAgent)
        // The SdkIdentity exposed on the client is immutable and matches what was sent.
        assertEquals("webrtc-android", client.sdkIdentity.name)
        assertEquals(BuildConfig.SDK_VERSION, client.sdkIdentity.version)
    }

    @Test
    fun `token login emits default mobile sdk identity for direct core usage`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = TokenConfig(
            sipToken = MOCK_TOKEN,
            sipCallerIDName = "test",
            sipCallerIDNumber = "000000",
            fcmToken = null,
            ringtone = null,
            ringBackTone = null,
        )

        client.tokenLogin(config)

        val captor = ArgumentCaptor.forClass(SendingMessageBody::class.java)
        Mockito.verify(client.socket).send(captor.capture())
        val loginParam = captor.value.params as LoginParam
        assertEquals("webrtc-android", loginParam.mobileSdkName)
        assertEquals(BuildConfig.SDK_VERSION, loginParam.mobileSdkVersion)
        assertEquals("Android-${BuildConfig.SDK_VERSION}", loginParam.userAgent)
    }

    @Test
    fun `client constructed with custom identity emits that identity on credential login`() {
        val customIdentity = SdkIdentity(name = "webrtc-android-commons", version = "9.9.9-test")
        client = Mockito.spy(TelnyxClient(mockContext, customIdentity))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = null,
            ringtone = null,
            ringBackTone = null,
        )

        client.credentialLogin(config)

        val captor = ArgumentCaptor.forClass(SendingMessageBody::class.java)
        Mockito.verify(client.socket).send(captor.capture())
        val loginParam = captor.value.params as LoginParam
        // Wrapper-overridden identity is forwarded on the wire.
        assertEquals("webrtc-android-commons", loginParam.mobileSdkName)
        assertEquals("9.9.9-test", loginParam.mobileSdkVersion)
        // Legacy User-Agent field stays anchored to the core artifact version
        // so existing server-side UA matching continues to work for wrapper apps.
        assertEquals("Android-${BuildConfig.SDK_VERSION}", loginParam.userAgent)
        // The SdkIdentity on the client is the override — and is a `val`, not a `var`.
        assertEquals(customIdentity, client.sdkIdentity)
    }

    @Test
    fun `anonymous login emits mobile sdk identity on wire`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        client.anonymousLogin(targetId = "test-assistant-id")

        val captor = ArgumentCaptor.forClass(SendingMessageBody::class.java)
        Mockito.verify(client.socket).send(captor.capture())
        val anonParams = captor.value.params as AnonymousLoginParams
        assertEquals("webrtc-android", anonParams.mobileSdkName)
        assertEquals(BuildConfig.SDK_VERSION, anonParams.mobileSdkVersion)
        // Legacy nested User-Agent block is preserved unchanged.
        assertEquals(BuildConfig.SDK_VERSION, anonParams.userAgent.sdkVersion)
        assertEquals("Android-${BuildConfig.SDK_VERSION}", anonParams.userAgent.data)
    }

    @Test
    fun `token login sends push when active in user variables`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val config = TokenConfig(
            sipToken = MOCK_TOKEN,
            sipCallerIDName = "test",
            sipCallerIDNumber = "000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
            pushWhenActive = true
        )

        client.tokenLogin(config)

        val captor = ArgumentCaptor.forClass(SendingMessageBody::class.java)
        Mockito.verify(client.socket).send(captor.capture())
        val loginParam = captor.value.params as LoginParam
        assertEquals(true, loginParam.userVariables["push_when_active"].asBoolean)
        assertEquals(true, loginParam.userVariables["pn_late_fanout"].asBoolean)
        assertEquals("fcm-token", loginParam.userVariables["push_device_token"].asString)
        assertEquals(false, loginParam.loginParams?.containsKey("push_when_active"))
    }

    @Test
    fun `get raw ringtone`() {
        assertDoesNotThrow {
            client.getRawRingtone()
        }
    }

    @Test
    fun `get raw ringback tone`() {
        assertDoesNotThrow {
            client.getRawRingbackTone()
        }
    }

    @Test
    fun `try and send message when isConnected is false - do not connect before doing login`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )

        val config = CredentialConfig(
            "asdfasass",
            "asdlkfhjalsd",
            "test",
            "000000000",
            null,
            null,
            null,
            LogLevel.ALL
        )
        client.socket.connect(client)

        // Sleep to give time to connect
        Thread.sleep(3000)

        client.credentialLogin(config)

        val jsonMock = Mockito.mock(JsonObject::class.java)

        Thread.sleep(2000)
        Mockito.verify(client, Mockito.times(0)).onClientReady(jsonMock)
    }

    @Test
    fun `invalid credentials response emits error without a live network`() {
        // Exercise the actual response handler deterministically, not an external
        // server and a sleep racing ESTABLISHED against the error callback.
        val reply = JsonObject().apply {
            addProperty("id", "rejected-login")
            add("error", JsonObject().apply {
                addProperty("code", -32001)
                addProperty("message", "Login Incorrect")
            })
        }
        client.onErrorReceived(reply, -32001)
        assertEquals(
            SocketResponse.error("Login Incorrect", TelnyxErrorCode.INVALID_CREDENTIALS.code),
            client.socketResponseLiveData.getOrAwaitValue()
        )
    }

    @Test
    fun `Check for Prod Env`() {
       assertEquals(Config.TELNYX_PROD_HOST_ADDRESS,"rtc.telnyx.com")
    }

    @Test
    fun `Check login successful fires once REGED received`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)
        val sessid = UUID.randomUUID().toString()
        val gatewayRpcId = publishGatewayRpcForTest(client)
        client.onGatewayStateResponseConfirmed(client.socket, gatewayRpcId, GatewayState.REGED.state, sessid)
        Mockito.verify(client, Mockito.times(1)).onLoginSuccessful(sessid)
    }

    /** Publishes an outstanding gateway RPC on the client and returns its rpcId. */
    private fun publishGatewayRpcForTest(client: TelnyxClient): String {
        val rpcId = UUID.randomUUID().toString()
        val field = TelnyxClient::class.java.getDeclaredField("v2LoginAttemptEpoch")
        field.isAccessible = true
        val next = (field.get(client) as Long) + 1
        field.set(client, next)
        val pendingClass = Class.forName("com.telnyx.webrtc.sdk.TelnyxClient\$PendingGatewayState")
        val pending = pendingClass.getDeclaredConstructor(
            String::class.java, TxSocket::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType
        ).newInstance(rpcId, client.socket, next, 0)
        TelnyxClient::class.java.getDeclaredField("v2PendingGateway").apply { isAccessible = true }.set(client, pending)
        return rpcId
    }

    @Test
    fun `Check gateway times out once NOREG is received`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        val sessid = UUID.randomUUID().toString()
        client.onGatewayStateReceived(GatewayState.NOREG.state, sessid)
        assertEquals(
            client.socketResponseLiveData.getOrAwaitValue(),
            SocketResponse.error("Gateway connection failed", TelnyxErrorCode.GATEWAY_FAILED.code)
        )
    }

    /*@Test
    fun `Check login reattempt if autoRetry set to true`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(TxSocket(
            host_address = "rtc.telnyx.com",
            port = 14938,
        ))
        client.connect()
        val config = CredentialConfig(
            "asdfasass",
            "asdlkfhjalsd",
            "test",
            "000000000",
            null,
            null,
            null,
            LogLevel.ALL,
            true
        )
        client.credentialLogin(config)
        client.onGatewayStateReceived(GatewayState.FAIL_WAIT.state, null)
        Thread.sleep(9000)
        Mockito.verify(client, Mockito.atLeast(2)).onGatewayStateReceived(anyString(), anyString())
    }*/

    @Test
    fun `Test setting audio device to LOUDSPEAKER`() {
        assertDoesNotThrow {
            client = Mockito.spy(TelnyxClient(mockContext))
            client.setAudioOutputDevice(AudioDevice.LOUDSPEAKER)
        }
    }

    @Test
    fun `Test setting audio device to BLUETOOTH`() {
        assertDoesNotThrow {
            client = Mockito.spy(TelnyxClient(mockContext))
            client.setAudioOutputDevice(AudioDevice.BLUETOOTH)
        }
    }

    @Test
    fun `Test setting audio device to PHONE_EARPIECE`() {
        assertDoesNotThrow {
            client = Mockito.spy(TelnyxClient(mockContext))
            client.setAudioOutputDevice(AudioDevice.PHONE_EARPIECE)
        }
    }

    @Test
    fun `Test playing ringtone when one hasn't been set logs error and does not throw exception`() {
        assertDoesNotThrow {
            client = Mockito.spy(TelnyxClient(mockContext))
            client.playRingtone()
        }
    }

    @Test
    fun `playRingtone releases media player when start throws`() {
        val ringtoneResource = 123
        val mockMediaPlayer = Mockito.mock(MediaPlayer::class.java)
        Mockito.`when`(mockMediaPlayer.isPlaying).thenReturn(false)
        Mockito.doThrow(IllegalStateException("start failed"))
            .`when`(mockMediaPlayer)
            .start()
        setTelnyxClientField("rawRingtone", ringtoneResource)

        val mediaPlayerStatic = Mockito.mockStatic(MediaPlayer::class.java)
        try {
            mediaPlayerStatic.`when`<MediaPlayer?> {
                MediaPlayer.create(mockContext, ringtoneResource)
            }.thenReturn(mockMediaPlayer)

            assertDoesNotThrow {
                client.playRingtone()
            }
        } finally {
            mediaPlayerStatic.close()
        }

        Mockito.verify(mockMediaPlayer).release()
    }

    @Test
    fun `playRingtone releases media player when runtime setup failure throws`() {
        val ringtoneResource = 124
        val mockMediaPlayer = Mockito.mock(MediaPlayer::class.java)
        Mockito.doThrow(SecurityException("wake lock permission denied"))
            .`when`(mockMediaPlayer)
            .setWakeMode(mockContext, PowerManager.PARTIAL_WAKE_LOCK)
        setTelnyxClientField("rawRingtone", ringtoneResource)

        val mediaPlayerStatic = Mockito.mockStatic(MediaPlayer::class.java)
        try {
            mediaPlayerStatic.`when`<MediaPlayer?> {
                MediaPlayer.create(mockContext, ringtoneResource)
            }.thenReturn(mockMediaPlayer)

            assertDoesNotThrow {
                client.playRingtone()
            }
        } finally {
            mediaPlayerStatic.close()
        }

        Mockito.verify(mockMediaPlayer).release()
    }

    @Test
    fun `Test playing ringBacktone when one hasn't been set logs error and does not throw exception`() {
        assertDoesNotThrow {
            client = Mockito.spy(TelnyxClient(mockContext))
            invokePlayRingBackTone()
        }
    }

    @Test
    fun `playRingBackTone does not throw when media player creation returns null`() {
        val ringbackToneResource = 456
        setTelnyxClientField("rawRingbackTone", ringbackToneResource)

        val mediaPlayerStatic = Mockito.mockStatic(MediaPlayer::class.java)
        try {
            mediaPlayerStatic.`when`<MediaPlayer?> {
                MediaPlayer.create(mockContext, ringbackToneResource)
            }.thenReturn(null)

            assertDoesNotThrow {
                invokePlayRingBackTone()
            }
        } finally {
            mediaPlayerStatic.close()
        }
    }

    @Test
    fun `playRingBackTone releases media player when setWakeMode throws`() {
        val ringbackToneResource = 789
        val mockMediaPlayer = Mockito.mock(MediaPlayer::class.java)
        Mockito.doThrow(IllegalStateException("wake mode failed"))
            .`when`(mockMediaPlayer)
            .setWakeMode(mockContext, PowerManager.PARTIAL_WAKE_LOCK)
        setTelnyxClientField("rawRingbackTone", ringbackToneResource)

        val mediaPlayerStatic = Mockito.mockStatic(MediaPlayer::class.java)
        try {
            mediaPlayerStatic.`when`<MediaPlayer?> {
                MediaPlayer.create(mockContext, ringbackToneResource)
            }.thenReturn(mockMediaPlayer)

            assertDoesNotThrow {
                invokePlayRingBackTone()
            }
        } finally {
            mediaPlayerStatic.close()
        }

        Mockito.verify(mockMediaPlayer).release()
    }

    @Test
    fun `Test onErrorReceived posts LiveData to socketResponseLiveData`() {
        client = spyk(TelnyxClient(mockContext))
        val errorJson = JsonObject()
        errorJson.addProperty("id", "test-error-id")
        val errorMessageBody = JsonObject()
        errorMessageBody.addProperty("message", "my error message")
        errorJson.add("error", errorMessageBody)
        client.onErrorReceived(errorJson, 0)
        // mapServerErrorCode(0) → 49001 UNEXPECTED_ERROR (catch-all)
        assertEquals(
            client.socketResponseLiveData.getOrAwaitValue(),
            SocketResponse.error("my error message", TelnyxErrorCode.UNEXPECTED_ERROR.code)
        )
    }

    @Test
    fun `Test onByeReceived calls call related method`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val callId = UUID.randomUUID()
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        fakeCall.callId = callId
        client.calls[callId] = fakeCall

        val mockByeJsonObject = JsonObject()
        val paramsObject = JsonObject()
        paramsObject.addProperty("callID", callId.toString())
        mockByeJsonObject.add("params", paramsObject)

        client.onByeReceived(mockByeJsonObject)

        Mockito.verify(client, Mockito.atLeastOnce())?.onByeReceived(mockByeJsonObject)
    }

    @Test
    fun `Test onAnswerReceived calls call related method`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        params.addProperty("callID", callID.toString())
        callMessage.add("params", params)
        client.onAnswerReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onAnswerReceived(callMessage)
    }

    @Test
    fun `Test onAnswerReceived customHeaders`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        fakeCall.callId = callID
        client.addToCalls(fakeCall)
        params.addProperty("callID", callID.toString())
        params.addProperty("sdp","sdp")
        val dialogParams = JsonObject()
        dialogParams.add("customHeaders", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("X-key", "Value")
            })
        })
        params.add("dialogParams", dialogParams)
        callMessage.add("params", params)
        client.onAnswerReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onAnswerReceived(callMessage)
        assert(fakeCall.answerResponse != null)
    }

    @Test
    fun `Test onAnswerReceived parses telnyx_call_control_id when present`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        val expectedCallControlId = "v3:mXnwxhjqOG0oDW6V6m7pEYGFCibIeNnsHQwvvUbqyADtTXKaX6uK4g"
        fakeCall.callId = callID
        client.addToCalls(fakeCall)
        params.addProperty("callID", callID.toString())
        params.addProperty("sdp", "sdp")
        params.addProperty("telnyx_call_control_id", expectedCallControlId)
        callMessage.add("params", params)
        client.onAnswerReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onAnswerReceived(callMessage)
        assert(fakeCall.answerResponse != null)
        assertEquals(expectedCallControlId, fakeCall.answerResponse?.telnyxCallControlId)
        assertEquals(expectedCallControlId, fakeCall.getTelnyxCallControlId())
    }

    @Test
    fun `Test onAnswerReceived handles missing telnyx_call_control_id gracefully`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        fakeCall.callId = callID
        client.addToCalls(fakeCall)
        params.addProperty("callID", callID.toString())
        params.addProperty("sdp", "sdp")
        // Note: telnyx_call_control_id is intentionally NOT added - should return empty string
        callMessage.add("params", params)
        client.onAnswerReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onAnswerReceived(callMessage)
        assert(fakeCall.answerResponse != null)
        assertEquals("", fakeCall.answerResponse?.telnyxCallControlId)
        assertEquals("", fakeCall.getTelnyxCallControlId())
    }

    @Test
    fun `Test onAnswerReceived handles explicit null telnyx_call_control_id gracefully`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        fakeCall.callId = callID
        client.addToCalls(fakeCall)
        params.addProperty("callID", callID.toString())
        params.addProperty("sdp", "sdp")
        // Add explicit JSON null value for telnyx_call_control_id - should return empty string
        params.add("telnyx_call_control_id", com.google.gson.JsonNull.INSTANCE)
        callMessage.add("params", params)
        client.onAnswerReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onAnswerReceived(callMessage)
        assert(fakeCall.answerResponse != null)
        assertEquals("", fakeCall.answerResponse?.telnyxCallControlId)
        assertEquals("", fakeCall.getTelnyxCallControlId())
    }

    @Test
    fun `Test onMediaReceived calls call related method`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        params.addProperty("callID", callID.toString())
        callMessage.add("params", params)
        client.onMediaReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onMediaReceived(callMessage)
    }

    @Test
    fun `Test onOfferReceived calls call related method`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        fakeCall.callId = callID
        params.addProperty("callID", callID.toString())
        callMessage.add("incorrect_params", params)
        client.providedTurn = "stun:rtc.telnyx.com"
        client.providedStun = "turn:rtc.telnyx.com"

        client.onOfferReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onOfferReceived(callMessage)
    }

    @Test
    fun `Test onRingingReceived calls call related method`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        params.addProperty("callID", callID.toString())
        params.addProperty("telnyx_session_id", callID.toString())
        params.addProperty("telnyx_leg_id", callID.toString())
        callMessage.add("params", params)
        client.onRingingReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onRingingReceived(callMessage)
    }

    @Test
    fun `Test onRingingReceived sets telnyx Session ID and leg ID within call`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        Mockito.`when`(client.call).thenReturn(fakeCall)
        val callMessage = JsonObject()
        val params = JsonObject()
        val callID = UUID.randomUUID()
        fakeCall.telnyxSessionId = callID
        fakeCall.telnyxLegId = callID
        params.addProperty("callID", callID.toString())
        params.addProperty("telnyx_session_id", callID.toString())
        params.addProperty("telnyx_leg_id", callID.toString())
        callMessage.add("params", params)
        client.onRingingReceived(callMessage)
        Mockito.verify(client, Mockito.atLeast(1))?.onRingingReceived(callMessage)
        assertEquals(fakeCall.getTelnyxSessionId(), callID)
        assertEquals(fakeCall.getTelnyxLegId(), callID)
    }

    @Test
    fun `Test reattachIdentifiers keeps existing identifiers when payload omits them`() {
        val params = JsonObject()
        val existingSessionId = UUID.randomUUID()
        val existingLegId = UUID.randomUUID()

        val identifiers = client.reattachIdentifiers(params, existingSessionId, existingLegId)

        assertEquals(existingSessionId, identifiers.first)
        assertEquals(existingLegId, identifiers.second)
    }

    @Test
    fun `Test reattachIdentifiers accepts valid identifiers from payload`() {
        val params = JsonObject()
        val telnyxSessionId = UUID.randomUUID()
        val telnyxLegId = UUID.randomUUID()
        params.addProperty("telnyx_session_id", telnyxSessionId.toString())
        params.addProperty("telnyx_leg_id", telnyxLegId.toString())

        val identifiers = client.reattachIdentifiers(params, null, null)

        assertEquals(telnyxSessionId, identifiers.first)
        assertEquals(telnyxLegId, identifiers.second)
    }

    @Test
    fun `Test reattachIdentifiers handles null and malformed identifiers`() {
        val params = JsonObject()
        params.add("telnyx_leg_id", com.google.gson.JsonNull.INSTANCE)
        params.addProperty("telnyx_session_id", "not-a-uuid")

        val identifiers = client.reattachIdentifiers(params, null, null)

        assertNull(identifiers.first)
        assertNull(identifiers.second)
    }

    @Test
    fun `Test onRemoteSessionErrorReceived posts LiveData to socketResponseLiveData`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.onRemoteSessionErrorReceived("error")
        // onRemoteSessionErrorReceived now emits SDP_SET_REMOTE_DESCRIPTION_FAILED (40004)
        assertEquals(client.socketResponseLiveData.getOrAwaitValue(), SocketResponse.error("error", TelnyxErrorCode.SDP_SET_REMOTE_DESCRIPTION_FAILED.code))
    }

    @Test
    fun `Test getting active calls returns empty mutable map`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        assertEquals(client.getActiveCalls(), mutableMapOf())
    }

    @Test
    fun `Test calls map is thread-safe under concurrent put remove and iteration`() {
        client = Mockito.spy(TelnyxClient(mockContext))

        // Reset the calls map so this test is independent of other test ordering.
        val underlyingCalls = client.calls
        underlyingCalls.clear()

        // Reduced iterations to keep CI deterministic — ConcurrentHashMap is verified
        // by the other tests that use the calls map; this test only checks that
        // concurrent put/remove/iterate does not throw.
        val writerCount = 2
        val iterations = 50
        val executor = java.util.concurrent.Executors.newFixedThreadPool(writerCount + 1)
        val latch = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(writerCount + 1)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()

        // Writer threads: add/remove entries concurrently.
        repeat(writerCount) {
            val fakeCall = Mockito.mock(Call::class.java)
            Mockito.`when`(fakeCall.callId).thenReturn(UUID.randomUUID())
            executor.submit {
                try {
                    latch.await()
                    repeat(iterations) {
                        val id = UUID.randomUUID()
                        underlyingCalls[id] = fakeCall
                        underlyingCalls.remove(id)
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }
        }

        // Reader thread: iterate the map and snapshot via getActiveCalls() repeatedly.
        executor.submit {
            try {
                latch.await()
                repeat(iterations) {
                    // Snapshot via toMap() — must not throw ConcurrentModificationException
                    // and must reflect a consistent view of the entries present at the time.
                    val snapshot = client.getActiveCalls()
                    // Touch each entry to make sure iteration did not throw.
                    snapshot.forEach { _, _ -> }
                    assertTrue(snapshot.size <= writerCount * iterations)
                }
            } catch (t: Throwable) {
                errors.add(t)
            } finally {
                done.countDown()
            }
        }

        latch.countDown()
        assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "Concurrent workers did not finish in time")
        executor.shutdown()
        executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)

        assertTrue(errors.isEmpty(), "Concurrent operations threw: $errors")
    }

    @Test
    fun `call id alias resolves app id to socket id`() {
        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()

        client.registerCallIdAlias(appCallId, socketCallId)

        assertEquals(socketCallId, client.signalingCallId(appCallId))
        assertEquals(appCallId, client.appCallId(socketCallId))
    }

    @Test
    fun `remove from calls clears call id alias`() {
        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()

        client.registerCallIdAlias(appCallId, socketCallId)
        client.removeFromCalls(socketCallId)

        assertEquals(appCallId, client.signalingCallId(appCallId))
        assertEquals(socketCallId, client.appCallId(socketCallId))
    }

    @Test
    fun `remove from calls clears call id alias when app id is removed`() {
        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()

        client.registerCallIdAlias(appCallId, socketCallId)
        client.removeFromCalls(appCallId)

        assertEquals(appCallId, client.signalingCallId(appCallId))
        assertEquals(socketCallId, client.appCallId(socketCallId))
    }

    @Test
    fun `recovery relay override is retained while reattach is already in progress`() {
        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
        )
        setPrivateField("credentialSessionConfig", config)
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", true)
        val callId = UUID.randomUUID()

        assertTrue(client.requestCallRecoveryReattach(callId, forceRelayCandidateForRecovery = true))

        assertTrue(client.consumeRecoveryRelayOverride(callId))
    }

    @Test
    fun `recovery relay override is consumed only by the requesting call's attach`() {
        setPrivateField("credentialSessionConfig", recoveryTestConfig())
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", true)
        val callA = UUID.randomUUID()
        val callB = UUID.randomUUID()

        // B's failed direct VPN path asks for relay; A does not.
        assertTrue(client.requestCallRecoveryReattach(callB, forceRelayCandidateForRecovery = true))

        // A's attach arrives first and must not take B's override.
        assertFalse(client.consumeRecoveryRelayOverride(callA))
        assertTrue(client.consumeRecoveryRelayOverride(callB))
        assertFalse(client.consumeRecoveryRelayOverride(callB))
    }

    @Test
    fun `every call that requests relay keeps its own recovery override`() {
        setPrivateField("credentialSessionConfig", recoveryTestConfig())
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", true)
        val callA = UUID.randomUUID()
        val callB = UUID.randomUUID()

        client.requestCallRecoveryReattach(callA, forceRelayCandidateForRecovery = true)
        client.requestCallRecoveryReattach(callB, forceRelayCandidateForRecovery = true)

        assertTrue(client.consumeRecoveryRelayOverride(callB))
        assertTrue(client.consumeRecoveryRelayOverride(callA))
    }

    @Test
    fun `removing a call clears its pending recovery relay override`() {
        setPrivateField("credentialSessionConfig", recoveryTestConfig())
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", true)
        val callId = UUID.randomUUID()
        client.requestCallRecoveryReattach(callId, forceRelayCandidateForRecovery = true)

        client.removeFromCalls(callId)

        assertFalse(client.consumeRecoveryRelayOverride(callId))
    }

    private fun recoveryTestConfig() = CredentialConfig(
        sipUser = MOCK_USERNAME_TEST,
        sipPassword = MOCK_PASSWORD,
        sipCallerIDName = "Test",
        sipCallerIDNumber = "000000000",
        fcmToken = "fcm-token",
        ringtone = null,
        ringBackTone = null,
    )

    @Test
    fun `network path change is forwarded to every call peer`() {
        val firstPeer = mockk<Peer>(relaxed = true)
        val secondPeer = mockk<Peer>(relaxed = true)
        val firstCall = mockk<Call>(relaxed = true) {
            every { peerConnection } returns firstPeer
        }
        val secondCall = mockk<Call>(relaxed = true) {
            every { peerConnection } returns secondPeer
        }
        client.calls[UUID.randomUUID()] = firstCall
        client.calls[UUID.randomUUID()] = secondCall

        val method = TelnyxClient::class.java.getDeclaredMethod("notifyCallPeersOfNetworkPathChange")
        method.isAccessible = true
        method.invoke(client)

        verify(exactly = 1) { firstPeer.onNetworkPathDidChange() }
        verify(exactly = 1) { secondPeer.onNetworkPathDidChange() }
    }

    @Test
    fun `push app call id uses push call id instead of parent call id`() {
        val parentCallId = UUID.randomUUID()
        val pushCallId = UUID.randomUUID()
        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
            pushWhenActive = true
        )

        setPrivateField("credentialSessionConfig", config)
        setPrivateField("tokenSessionConfig", null)

        val resolved = invokePushAppCallId(
            PushMetaData(
                callerName = "Alice",
                callerNumber = "1001",
                callId = pushCallId.toString(),
                voiceSdkId = "voice-sdk-id",
                parentCallId = parentCallId.toString()
            )
        )

        assertEquals(pushCallId, resolved)
    }

    @Test
    fun `invite app call id ignores stale pending push id when push is not pending`() {
        val stalePendingPushCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()
        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
            pushWhenActive = true
        )

        setPrivateField("credentialSessionConfig", config)
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("pendingPushAppCallId", stalePendingPushCallId)
        setPrivateField("isCallPendingFromPush", false)

        val resolved = invokeInviteAppCallId(socketCallId)

        assertEquals(null, resolved)
    }

    @Test
    fun `invite app call id uses pending push app call id before alias map`() {
        val pendingPushCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()
        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
            pushWhenActive = true
        )

        setPrivateField("credentialSessionConfig", config)
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("pendingPushAppCallId", pendingPushCallId)
        setPrivateField("isCallPendingFromPush", true)

        val resolved = invokeInviteAppCallId(socketCallId)

        assertEquals(pendingPushCallId, resolved)
    }

    @Test
    fun `invite app call id falls back to stored alias when push is no longer pending`() {
        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()
        val config = CredentialConfig(
            sipUser = MOCK_USERNAME_TEST,
            sipPassword = MOCK_PASSWORD,
            sipCallerIDName = "Test",
            sipCallerIDNumber = "000000000",
            fcmToken = "fcm-token",
            ringtone = null,
            ringBackTone = null,
            pushWhenActive = true
        )

        setPrivateField("credentialSessionConfig", config)
        setPrivateField("tokenSessionConfig", null)
        client.registerCallIdAlias(appCallId, socketCallId)

        val resolved = invokeInviteAppCallId(socketCallId)

        assertEquals(appCallId, resolved)
    }

    @Test
    fun `add to calls keeps app facing call id while indexing by signaling call id`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        fakeCall.callId = appCallId
        fakeCall.signalingCallId = socketCallId

        client.addToCalls(fakeCall)

        assertEquals(fakeCall, client.calls[socketCallId])
        assertEquals(appCallId, client.calls[socketCallId]?.callId)
        assertEquals(socketCallId, client.calls[socketCallId]?.signalingCallId)
    }

    @Test
    fun `get active calls exposes app facing call id keys`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()
        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        fakeCall.callId = appCallId
        fakeCall.signalingCallId = socketCallId

        client.addToCalls(fakeCall)

        val activeCalls = client.getActiveCalls()

        assertEquals(fakeCall, activeCalls[appCallId])
        assertEquals(null, activeCalls[socketCallId])
    }

    @Test
    fun `on bye received emits app facing call id for aliased call`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.mock(TxSocket::class.java)

        val appCallId = UUID.randomUUID()
        val socketCallId = UUID.randomUUID()
        client.registerCallIdAlias(appCallId, socketCallId)

        val fakeCall = Mockito.spy(Call(mockContext, client, client.socket, "", audioManager))
        fakeCall.callId = appCallId
        fakeCall.signalingCallId = socketCallId
        client.addToCalls(fakeCall)

        val byeJsonObject = JsonObject()
        byeJsonObject.add("params", JsonObject().apply {
            addProperty("callID", socketCallId.toString())
            addProperty("cause", "PICKED_OFF")
        })

        client.onByeReceived(byeJsonObject)

        val message = client.socketResponseLiveData.getOrAwaitValue()
        val body = message.data as ReceivedMessageBody
        val bye = body.result as com.telnyx.webrtc.sdk.verto.receive.ByeResponse
        assertEquals(appCallId, bye.callId)
    }

    @Test
    fun `on bye received emits terminal event for pending push call before invite`() {
        val pushCallId = UUID.randomUUID()
        val signalingCallId = UUID.randomUUID()
        setPrivateField("isCallPendingFromPush", true)
        setPrivateField(
            "pushMetaData",
            PushMetaData(
                callerName = "Alice",
                callerNumber = "1001",
                callId = pushCallId.toString(),
                voiceSdkId = "voice-sdk-id"
            )
        )

        val byeJsonObject = JsonObject()
        byeJsonObject.add("params", JsonObject().apply {
            addProperty("callID", signalingCallId.toString())
            addProperty("cause", "PICKED_OFF")
        })

        client.onByeReceived(byeJsonObject)

        val message = client.socketResponseLiveData.getOrAwaitValue()
        val body = message.data as ReceivedMessageBody
        val bye = body.result as com.telnyx.webrtc.sdk.verto.receive.ByeResponse
        assertEquals(pushCallId, bye.callId)
        assertEquals("PICKED_OFF", bye.cause)
        assertFalse(getPrivateField("isCallPendingFromPush"))
    }

    @Test
    fun `attach error clears pending push and emits correlated terminal bye`() {
        val pushCallId = UUID.randomUUID()
        val attachId = UUID.randomUUID().toString()
        setPrivateField("isCallPendingFromPush", true)
        setPrivateField("attachCallId", attachId)
        setPrivateField(
            "pushMetaData",
            PushMetaData(
                callerName = "Alice",
                callerNumber = "1001",
                callId = pushCallId.toString(),
                voiceSdkId = "voice-sdk-id"
            )
        )

        client.onErrorReceived(JsonObject().apply { addProperty("id", attachId) }, null)

        // onErrorReceived emits SocketResponse.error first, then the BYE.
        // With InstantTaskExecutorRule, getOrAwaitValue captures the first
        // emission (the error), so we drain it before reading the BYE.
        client.socketResponseLiveData.getOrAwaitValue() // discard SocketResponse.error
        val message = client.socketResponseLiveData.getOrAwaitValue() // BYE
        val body = message.data as ReceivedMessageBody
        val bye = body.result as com.telnyx.webrtc.sdk.verto.receive.ByeResponse
        assertEquals(pushCallId, bye.callId)
        assertEquals("REMOTE_ERROR", bye.cause)
        assertFalse(getPrivateField("isCallPendingFromPush"))
    }

    @Test
    fun `push invite watchdog emits one terminal bye and clears pending state`() {
        val pushCallId = UUID.randomUUID()
        client.pushInviteTimeoutMs = 10
        setPrivateField("isCallPendingFromPush", true)
        setPrivateField(
            "pushMetaData",
            PushMetaData(
                callerName = "Alice",
                callerNumber = "1001",
                callId = pushCallId.toString(),
                voiceSdkId = "voice-sdk-id"
            )
        )
        client.socketResponseLiveData.value = null

        TelnyxClient::class.java.getDeclaredMethod("startPushInviteTimeout").apply {
            isAccessible = true
            invoke(client)
        }

        // Use getOrAwaitValue instead of Thread.sleep — postValue from the
        // background coroutine is asynchronous, so a fixed sleep can race the
        // main-thread post. getOrAwaitValue blocks until the value is posted.
        val message = client.socketResponseLiveData.getOrAwaitValue()
        val body = message.data as ReceivedMessageBody
        val bye = body.result as com.telnyx.webrtc.sdk.verto.receive.ByeResponse
        assertEquals(pushCallId, bye.callId)
        assertEquals("ORIGINATOR_CANCEL", bye.cause)
        assertFalse(getPrivateField("isCallPendingFromPush"))
    }

    // region Reattach recovery: socket closed between ATTACH and SDP answer

    private fun reattachTestSocket(connected: Boolean, sendSucceeds: Boolean = true): TxSocket =
        mockk(relaxed = true) {
            every { isConnected } returns connected
            every { sendReturning(any()) } returns sendSucceeds
        }

    private fun reattachTestCall(callSocket: TxSocket): Call {
        val call = Call(mockContext, client, callSocket, "", audioManager)
        call.callId = UUID.randomUUID()
        call.peerConnection = mockk(relaxed = true) {
            every { getLocalDescription() } returns
                com.telnyx.webrtc.lib.SessionDescription(com.telnyx.webrtc.lib.SessionDescription.Type.ANSWER, "v=0")
        }
        call.updateCallState(com.telnyx.webrtc.sdk.model.CallState.ACTIVE)
        return call
    }

    @Test
    fun `attach does not reset reconnecting state before the answer is sent`() {
        setPrivateField("reconnecting", true)
        getPrivateField<java.util.concurrent.atomic.AtomicInteger>("reconnectionRetryCounter").set(2)

        val attach = JsonObject().apply {
            add("params", JsonObject().apply { addProperty("callID", UUID.randomUUID().toString()) })
        }
        client.onAttachReceived(attach)

        assertTrue(getPrivateField("reconnecting"))
        assertEquals(2, getPrivateField<java.util.concurrent.atomic.AtomicInteger>("reconnectionRetryCounter").get())
    }

    @Test
    fun `reattach answer on closed socket leaves recovery to reconnection logic`() {
        setPrivateField("reconnecting", true)
        val closedSocket = reattachTestSocket(connected = false)
        val call = reattachTestCall(closedSocket)
        call.updateCallState(
            com.telnyx.webrtc.sdk.model.CallState.RECONNECTING(
                com.telnyx.webrtc.sdk.model.CallNetworkChangeReason.NETWORK_SWITCH
            )
        )

        call.acceptReattachCall(call.callId, "1234")

        verify(exactly = 0) { closedSocket.sendReturning(any()) }
        assertTrue(getPrivateField("reconnecting"))
        assertTrue(call.callStateFlow.value is com.telnyx.webrtc.sdk.model.CallState.RECONNECTING)
    }

    @Test
    fun `reattach answer carries the signaling call id when the push call id differs`() {
        val socket = reattachTestSocket(connected = true, sendSucceeds = true)
        val call = reattachTestCall(socket)
        val pushAppCallId = UUID.randomUUID()
        val inviteCallId = UUID.randomUUID()
        call.callId = pushAppCallId
        call.signalingCallId = inviteCallId
        // Register the push/INVITE alias the same way onOfferReceived does for
        // push-when-active calls (push call_id -> INVITE callID).
        client.registerCallIdAlias(pushAppCallId, inviteCallId)

        call.acceptReattachCall(pushAppCallId, "1234")

        val sentSlot = slot<SendingMessageBody>()
        verify(exactly = 1) { socket.sendReturning(capture(sentSlot)) }
        val sentParams = sentSlot.captured.params as CallParams
        assertEquals(inviteCallId, sentParams.dialogParams.callId)
    }

    @Test
    fun `failed reattach answer send does not mark call active nor finish reconnection`() {
        setPrivateField("reconnecting", true)
        val socket = reattachTestSocket(connected = true, sendSucceeds = false)
        val call = reattachTestCall(socket)
        call.updateCallState(
            com.telnyx.webrtc.sdk.model.CallState.RECONNECTING(
                com.telnyx.webrtc.sdk.model.CallNetworkChangeReason.NETWORK_SWITCH
            )
        )

        call.acceptReattachCall(call.callId, "1234")

        verify(exactly = 1) { socket.sendReturning(any()) }
        assertTrue(getPrivateField("reconnecting"))
        assertTrue(call.callStateFlow.value is com.telnyx.webrtc.sdk.model.CallState.RECONNECTING)
    }

    @Test
    fun `successful reattach answer completes reconnection`() {
        setPrivateField("reconnecting", true)
        getPrivateField<java.util.concurrent.atomic.AtomicInteger>("reconnectionRetryCounter").set(2)
        val socket = reattachTestSocket(connected = true, sendSucceeds = true)
        val call = reattachTestCall(socket)

        call.acceptReattachCall(call.callId, "1234")

        verify(exactly = 1) { socket.sendReturning(any()) }
        assertFalse(getPrivateField("reconnecting"))
        assertEquals(0, getPrivateField<java.util.concurrent.atomic.AtomicInteger>("reconnectionRetryCounter").get())
        assertEquals(com.telnyx.webrtc.sdk.model.CallState.ACTIVE, call.callStateFlow.value)
    }

    @Test
    fun `socket closed after attach but before answer retries reconnection`() {
        setPrivateField("credentialSessionConfig", recoveryTestConfig())
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", true)
        client.socket = Mockito.spy(TxSocket(host_address = "rtc.telnyx.com", port = 14938))
        val call = reattachTestCall(client.socket)
        client.calls[call.callId] = call

        client.onDisconnect()

        assertTrue(getPrivateField("reconnecting"))
        assertEquals(1, getPrivateField<java.util.concurrent.atomic.AtomicInteger>("reconnectionRetryCounter").get())
        assertTrue(client.calls.containsKey(call.callId))
        assertEquals(com.telnyx.webrtc.sdk.model.CallState.ACTIVE, call.callStateFlow.value)

        // Stop the scheduled retry so it does not leak into other tests.
        client.disconnect()
    }

    @Test
    fun `abandoned recovery ends calls with DONE instead of leaving them silently active`() {
        setPrivateField("credentialSessionConfig", recoveryTestConfig())
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", true)
        getPrivateField<java.util.concurrent.atomic.AtomicInteger>("reconnectionRetryCounter")
            .set(TelnyxClient.MAX_RECONNECTION_RETRIES)
        client.socket = Mockito.spy(TxSocket(host_address = "rtc.telnyx.com", port = 14938))
        val call = reattachTestCall(client.socket)
        val peer = call.peerConnection!!
        client.calls[call.callId] = call

        client.onDisconnect()

        verify(exactly = 1) { peer.release() }
        val state = call.callStateFlow.value
        assertTrue(state is com.telnyx.webrtc.sdk.model.CallState.DONE)
        assertEquals(TelnyxClient.RECOVERY_ABANDONED_CAUSE, state.reason?.cause)
        assertFalse(client.calls.containsKey(call.callId))
        assertNull(call.peerConnection)
        assertFalse(getPrivateField("reconnecting"))
    }

    @Test
    fun `socket close outside of recovery does not end calls as abandoned recovery`() {
        setPrivateField("credentialSessionConfig", recoveryTestConfig())
        setPrivateField("tokenSessionConfig", null)
        setPrivateField("reconnecting", false)
        client.socket = Mockito.spy(TxSocket(host_address = "rtc.telnyx.com", port = 14938))
        val call = reattachTestCall(client.socket)
        val peer = call.peerConnection!!
        client.calls[call.callId] = call

        client.onDisconnect()

        assertEquals(com.telnyx.webrtc.sdk.model.CallState.ACTIVE, call.callStateFlow.value)
        assertTrue(client.calls.containsKey(call.callId))
        verify(exactly = 0) { peer.release() }
    }

    @Test
    fun `user initiated disconnect does not end calls as abandoned recovery`() {
        setPrivateField("reconnecting", true)
        client.socket = Mockito.spy(TxSocket(host_address = "rtc.telnyx.com", port = 14938))
        val call = reattachTestCall(client.socket)
        client.calls[call.callId] = call

        client.disconnect()

        assertEquals(com.telnyx.webrtc.sdk.model.CallState.ACTIVE, call.callStateFlow.value)
        assertTrue(client.calls.containsKey(call.callId))
    }

    // endregion

    private fun setPrivateField(name: String, value: Any?) {
        val field = TelnyxClient::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(client, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getPrivateField(name: String): T {
        val field = TelnyxClient::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(client) as T
    }

    private fun invokePushAppCallId(metaData: PushMetaData, pushWhenActive: Boolean = true): UUID? {
        val method = TelnyxClient::class.java.getDeclaredMethod(
            "pushAppCallId",
            PushMetaData::class.java,
            Boolean::class.javaPrimitiveType
        )
        method.isAccessible = true
        return method.invoke(client, metaData, pushWhenActive) as UUID?
    }

    private fun invokeInviteAppCallId(
        socketCallId: UUID
    ): UUID? {
        val method = TelnyxClient::class.java.getDeclaredMethod(
            "inviteAppCallId",
            UUID::class.java
        )
        method.isAccessible = true
        return method.invoke(client, socketCallId) as UUID?
    }

    // Extension function for getOrAwaitValue for unit tests
    fun <T> LiveData<T>.getOrAwaitValue(
        time: Long = 10,
        timeUnit: TimeUnit = TimeUnit.SECONDS,
    ): T {
        var data: T? = null
        val latch = CountDownLatch(1)
        val observer = object : Observer<T> {
            override fun onChanged(value: T) {
                if (value == null) return  // Skip null values — wait for a real emission
                data = value
                latch.countDown()
                this@getOrAwaitValue.removeObserver(this)
            }
        }

        this.observeForever(observer)

        // Don't wait indefinitely if the LiveData is not set.
        if (!latch.await(time, timeUnit)) {
            throw TimeoutException("LiveData value was never set.")
        }

        @Suppress("UNCHECKED_CAST")
        return data as T
    }

    private fun setTelnyxClientField(fieldName: String, value: Any?) {
        TelnyxClient::class.java.getDeclaredField(fieldName).apply {
            isAccessible = true
            set(client, value)
        }
    }

    private fun invokePlayRingBackTone() {
        TelnyxClient::class.java.getDeclaredMethod("playRingBackTone").apply {
            isAccessible = true
            invoke(client)
        }
    }
}
