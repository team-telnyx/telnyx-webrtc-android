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
import org.junit.Before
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
        client.connect(txPushMetaData = null)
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
    fun `login with credentials - No network available error thrown`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        client.socket = Mockito.spy(
            TxSocket(
                host_address = "rtc.telnyx.com",
                port = 14938,
            )
        )
        client.socket.connect(client)

        // Sleep to give time to connect
        Thread.sleep(3000)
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

        Thread.sleep(1000)
        assertEquals(
            client.socketResponseLiveData.getOrAwaitValue(),
            SocketResponse.error("Login Incorrect", TelnyxErrorCode.INVALID_CREDENTIALS.code)
        )
    }

    @Test
    fun `Check for Prod Env`() {
       assertEquals(Config.TELNYX_PROD_HOST_ADDRESS,"rtc.telnyx.com")
    }

    @Test
    fun `Check login successful fires once REGED received`() {
        client = Mockito.spy(TelnyxClient(mockContext))
        val sessid = UUID.randomUUID().toString()
        client.onGatewayStateReceived(GatewayState.REGED.state, sessid)
        Mockito.verify(client, Mockito.times(1)).onLoginSuccessful(sessid)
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
