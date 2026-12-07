package com.telnyx.webrtc.sdk

import android.content.Context
import android.media.AudioManager
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.gson.JsonObject
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.model.Region
import com.telnyx.webrtc.sdk.socket.TxSocket
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.utilities.ConnectivityHelper
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Exercises real TxSocket URL construction without opening a network connection. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class VoiceSdkIdPushRoutingTest(private val useToken: Boolean) {
    @get:Rule
    val instantExecutor = InstantTaskExecutorRule()

    private lateinit var client: TelnyxClient
    private var wasTesting = false
    private val credential = CredentialConfig("test-user", "test-password", "Caller", "1000", null, null, null)
    private val token = TokenConfig("test-token", "Caller", "1000", null, null, null)

    @Before
    fun setUp() {
        wasTesting = BuildConfig.IS_TESTING.getAndSet(true)
        Dispatchers.setMain(StandardTestDispatcher())
        mockkObject(ConnectivityHelper)
        every { ConnectivityHelper.isNetworkEnabled(any()) } returns true
        every { ConnectivityHelper.registerNetworkStatusCallback(any(), any()) } just Runs
        every { ConnectivityHelper.unregisterNetworkStatusCallback(any(), any()) } just Runs
        val context = mockk<Context>(relaxed = true)
        every { context.getSystemService(Context.AUDIO_SERVICE) } returns mockk<AudioManager>(relaxed = true)
        mockkConstructor(OkHttpClient::class)
        // The constructor mock is JVM-wide, so sockets leaked by earlier test classes
        // can hit it too. Each mocked WebSocket remembers its own request, and
        // connect() reads it back from this client's TxSocket only.
        every { anyConstructed<OkHttpClient>().newWebSocket(any(), any()) } answers {
            val request = firstArg<Request>()
            mockk<WebSocket>(relaxed = true) { every { request() } returns request }
        }
        client = TelnyxClient(context)
    }

    @After
    fun tearDown() {
        if (::client.isInitialized) client.disconnect()
        unmockkConstructor(OkHttpClient::class)
        unmockkObject(ConnectivityHelper)
        Dispatchers.resetMain()
        BuildConfig.IS_TESTING.set(wasTesting)
    }

    @Test
    fun `ordinary region switch discards previous push route after registration`() {
        connect(Region.US_CENTRAL, push("old-push-id"))
        ready()

        val request = connect(Region.US_WEST)

        assertNull(request.url.queryParameter("voice_sdk_id"))
        assertOldPushAbandoned()
    }

    @Test
    fun `ordinary region switch discards previous push route before registration`() {
        connect(Region.US_CENTRAL, push("old-push-id"))

        val request = connect(Region.US_WEST)

        assertNull(request.url.queryParameter("voice_sdk_id"))
        assertOldPushAbandoned()
    }

    @Test
    fun `ordinary same region connection keeps cached route but abandons pending push`() {
        connect(Region.US_CENTRAL, push("old-push-id"))
        ready()

        val request = connect(Region.US_CENTRAL)

        assertEquals("server-issued-id", request.url.queryParameter("voice_sdk_id"))
        assertOldPushAbandoned()
    }

    @Test
    fun `region switch preserves explicitly supplied new push`() {
        connect(Region.US_CENTRAL, push("old-push-id"))
        ready()
        val newPush = push("new-push-id")

        val request = connect(Region.US_WEST, newPush)

        assertEquals("new-push-id", request.url.queryParameter("voice_sdk_id"))
        assertEquals(newPush, field("pushMetaData"))
        assertEquals(true, field("isCallPendingFromPush"))
    }

    @Test
    fun `new push remains pending until current connection consumes it`() {
        val newPush = push("new-push-id")

        connect(Region.US_WEST, newPush)
        ready()

        assertEquals(newPush, field("pushMetaData"))
        assertEquals(true, field("isCallPendingFromPush"))
    }

    private fun connect(region: Region, push: PushMetaData? = null): Request {
        if (useToken) {
            client.connect(
                tokenConfig = token.copy(region = region, fallbackOnRegionFailure = false),
                txPushMetaData = push?.toJson()
            )
        } else {
            client.connect(
                credentialConfig = credential.copy(region = region, fallbackOnRegionFailure = false),
                txPushMetaData = push?.toJson()
            )
        }
        return awaitSocketRequest(client.socket)
    }

    /**
     * Waits until [socket] has opened its (mocked) WebSocket and returns the request it
     * used. TxSocket assigns its lateinit `webSocket` on the IO thread, so waiting here
     * also keeps a following ready() -> attachCall() -> send() from racing that assignment.
     */
    private fun awaitSocketRequest(socket: TxSocket): Request {
        val webSocketField = TxSocket::class.java.getDeclaredField("webSocket").apply { isAccessible = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            (webSocketField.get(socket) as WebSocket?)?.let { return it.request() }
            check(System.nanoTime() < deadline) { "TxSocket never opened a WebSocket" }
            Thread.sleep(5)
        }
    }

    private fun ready() {
        client.onGatewayStateReceived("REGED", "server-confirmed-session")
        client.onClientReady(JsonObject().apply { addProperty("voice_sdk_id", "server-issued-id") })
    }

    private fun push(id: String) = PushMetaData(
        callerName = "Test Caller",
        callerNumber = "1000",
        callId = "b6801c89-0451-4aa6-afd7-24b317da66a3",
        voiceSdkId = id
    )

    private fun assertOldPushAbandoned() {
        assertFalse(field("isCallPendingFromPush") as Boolean)
        assertNull(field("pendingPushAppCallId"))
        assertNull(field("pushInviteTimeoutJob"))
    }

    private fun field(name: String): Any? = TelnyxClient::class.java.getDeclaredField(name).run {
        isAccessible = true
        get(client)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "token={0}")
        fun authenticationFlows() = listOf(arrayOf(false), arrayOf(true))
    }
}
