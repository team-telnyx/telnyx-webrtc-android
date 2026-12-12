package com.telnyx.webrtc.sdk

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.gson.JsonObject
import com.telnyx.webrtc.sdk.model.LogLevel
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.model.Region
import com.telnyx.webrtc.sdk.model.TxServerConfiguration
import com.telnyx.webrtc.sdk.socket.TxSocket
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.testhelpers.BaseTest
import io.mockk.*
import io.mockk.impl.annotations.MockK
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests for VSDK-1218: a cached `voice_sdk_id` belongs to the region that
 * issued it. Reconnects to the same region must keep reusing it, while switching to a
 * different pinned region must not send the old id (or reconnect metadata built from it)
 * to the new region's socket.
 *
 * The tests drive the public `connect(...)` API and observe the [PushMetaData] the client
 * hands to [TxSocket.connectWithConnectionGuard], i.e. the exact value that later becomes
 * the `voice_sdk_id` query parameter of the WebSocket URL.
 */
class VoiceSdkIdRegionTest : BaseTest() {

    @get:Rule
    val instantExecutorRule: TestRule = InstantTaskExecutorRule()

    @MockK
    private lateinit var mockContext: Context

    @MockK
    private lateinit var connectivityManager: ConnectivityManager

    @MockK
    private lateinit var activeNetwork: Network

    @MockK
    private lateinit var capabilities: NetworkCapabilities

    private lateinit var client: TelnyxClient

    private val lastPushMetadata = AtomicReference<PushMetaData?>()
    private var connectLatch = CountDownLatch(1)

    @Before
    fun setUp() {
        MockKAnnotations.init(this, true, true, true)
        BuildConfig.IS_TESTING.set(true)

        every { mockContext.getSystemService(Context.AUDIO_SERVICE) } returns mockk<AudioManager>(relaxed = true)
        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { connectivityManager.activeNetwork } returns activeNetwork
        every { connectivityManager.getNetworkCapabilities(activeNetwork) } returns capabilities
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns true
        every {
            connectivityManager.registerNetworkCallback(
                any<NetworkRequest>(),
                any<ConnectivityManager.NetworkCallback>()
            )
        } just Runs
        every {
            connectivityManager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>())
        } just Runs

        mockkConstructor(NetworkRequest.Builder::class)
        every {
            anyConstructed<NetworkRequest.Builder>().addCapability(any()).addCapability(any()).build()
        } returns mockk<NetworkRequest>()

        // Keep connect() off the network: every TxSocket it creates is a mock. The push
        // metadata argument is recorded instead of opening a real WebSocket. Two stubs are
        // registered because the metadata argument is nullable and some MockK versions only
        // let `any()` match non-null values; both branches record the same thing.
        mockkConstructor(TxSocket::class)
        every { anyConstructed<TxSocket>().destroy() } just Runs
        every {
            anyConstructed<TxSocket>().connectWithConnectionGuard(
                any(),
                any(),
                any(),
                isNull<PushMetaData>(),
                any(),
                any(),
                any()
            )
        } answers { recordSocketConnect(invocation.args[3] as PushMetaData?) }
        every {
            anyConstructed<TxSocket>().connectWithConnectionGuard(
                any(),
                any(),
                any(),
                any<PushMetaData>(),
                any(),
                any(),
                any()
            )
        } answers { recordSocketConnect(invocation.args[3] as PushMetaData?) }

        client = TelnyxClient(mockContext)
    }

    @After
    fun tearDown() {
        // Constructor mocks are JVM-wide; release them so later test classes still see
        // real TxSocket instances and a real NetworkRequest builder.
        unmockkConstructor(TxSocket::class)
        unmockkConstructor(NetworkRequest.Builder::class)
        unmockkAll()
    }

    @Test
    fun `credential login reuses voice sdk id when pinned region is unchanged`() {
        awaitConnect { connectWithCredential(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")

        val metadata = awaitConnect { connectWithCredential(Region.US_CENTRAL) }

        assertEquals("central-voice-sdk-id", metadata?.voiceSdkId)
    }

    @Test
    fun `credential login drops voice sdk id when pinned region changes`() {
        awaitConnect { connectWithCredential(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")

        val metadata = awaitConnect { connectWithCredential(Region.US_WEST) }

        assertNull(
            metadata?.voiceSdkId,
            "The old region's voice_sdk_id must not reach the new region."
        )
    }

    @Test
    fun `region switch drops reconnect metadata built from the cached voice sdk id`() {
        awaitConnect { connectWithCredential(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")
        // A same-region reconnect turns the cached id into reconnect metadata.
        assertEquals(
            "central-voice-sdk-id",
            awaitConnect { connectWithCredential(Region.US_CENTRAL) }?.voiceSdkId
        )

        val metadata = awaitConnect { connectWithCredential(Region.US_WEST) }

        assertNull(
            metadata,
            "Reconnect metadata for the previous region must not be sent to the new region."
        )
    }

    @Test
    fun `token login reuses voice sdk id when pinned region is unchanged`() {
        awaitConnect { connectWithToken(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")

        val metadata = awaitConnect { connectWithToken(Region.US_CENTRAL) }

        assertEquals("central-voice-sdk-id", metadata?.voiceSdkId)
    }

    @Test
    fun `token login drops voice sdk id when pinned region changes`() {
        awaitConnect { connectWithToken(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")

        val metadata = awaitConnect { connectWithToken(Region.US_WEST) }

        assertNull(
            metadata?.voiceSdkId,
            "The old region's voice_sdk_id must not reach the new region."
        )
    }

    @Test
    fun `voice sdk id issued in the new region is reused for later reconnects`() {
        awaitConnect { connectWithCredential(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")
        awaitConnect { connectWithCredential(Region.US_WEST) }

        receiveClientReadyWithVoiceSdkId("west-voice-sdk-id")
        val metadata = awaitConnect { connectWithCredential(Region.US_WEST) }

        assertEquals("west-voice-sdk-id", metadata?.voiceSdkId)
    }

    @Test
    fun `automatic region selection still reuses the voice sdk id`() {
        awaitConnect { connectWithCredential(Region.AUTO) }
        receiveClientReadyWithVoiceSdkId("auto-voice-sdk-id")

        val metadata = awaitConnect { connectWithCredential(Region.AUTO) }

        assertEquals("auto-voice-sdk-id", metadata?.voiceSdkId)
    }

    @Test
    fun `region switch clears stale voice sdk id from the call report config`() {
        awaitConnect { connectWithCredential(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")
        assertEquals("central-voice-sdk-id", reportedVoiceSdkId())

        awaitConnect { connectWithCredential(Region.US_WEST) }

        assertNull(
            reportedVoiceSdkId(),
            "Call reports must not attribute media to the previous region's voice_sdk_id."
        )
    }

    @Test
    fun `credential login still forwards voice sdk id supplied by a push payload`() {
        awaitConnect { connectWithCredential(Region.US_CENTRAL) }
        receiveClientReadyWithVoiceSdkId("central-voice-sdk-id")

        val pushMetadata = PushMetaData(
            callerName = "Test Caller",
            callerNumber = "+10000000000",
            callId = "push-call-id",
            voiceSdkId = "push-voice-sdk-id"
        )
        val metadata = awaitConnect {
            connectWithCredential(Region.US_WEST, pushMetadata.toJson())
        }

        assertEquals("push-voice-sdk-id", metadata?.voiceSdkId)
    }

    private fun connectWithCredential(region: Region, pushMetadata: String? = null) {
        client.connect(
            providedServerConfig = TxServerConfiguration(),
            credentialConfig = CredentialConfig(
                sipUser = "test-user",
                sipPassword = "test-password",
                sipCallerIDName = "Test Caller",
                sipCallerIDNumber = "+10000000000",
                fcmToken = null,
                ringtone = null,
                ringBackTone = null,
                logLevel = LogLevel.NONE,
                autoReconnect = false,
                region = region,
                fallbackOnRegionFailure = false
            ),
            txPushMetaData = pushMetadata
        )
    }

    private fun connectWithToken(region: Region, pushMetadata: String? = null) {
        client.connect(
            providedServerConfig = TxServerConfiguration(),
            tokenConfig = TokenConfig(
                sipToken = "test-token",
                sipCallerIDName = "Test Caller",
                sipCallerIDNumber = "+10000000000",
                fcmToken = null,
                ringtone = null,
                ringBackTone = null,
                logLevel = LogLevel.NONE,
                autoReconnect = false,
                region = region,
                fallbackOnRegionFailure = false
            ),
            txPushMetaData = pushMetadata
        )
    }

    private fun receiveClientReadyWithVoiceSdkId(id: String) {
        // Keep onClientReady off its gateway-state timer so it only caches the id.
        setField("waitingForReg", false)
        client.onClientReady(JsonObject().apply { addProperty("voice_sdk_id", id) })
    }

    private fun reportedVoiceSdkId(): String? {
        val collector = client.debugDataCollector
        val field = collector.javaClass.getDeclaredField("voiceSDKID")
        field.isAccessible = true
        return field.get(collector) as String?
    }

    private fun recordSocketConnect(metadata: PushMetaData?): Job {
        lastPushMetadata.set(metadata)
        connectLatch.countDown()
        return mockk(relaxed = true)
    }

    private fun awaitConnect(connect: () -> Unit): PushMetaData? {
        connectLatch = CountDownLatch(1)
        lastPushMetadata.set(null)
        connect()
        assertTrue(
            connectLatch.await(10, TimeUnit.SECONDS),
            "Timed out waiting for the client to open a socket connection"
        )
        return lastPushMetadata.get()
    }

    private fun setField(name: String, value: Any?) {
        val field = TelnyxClient::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(client, value)
    }
}
