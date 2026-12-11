package com.telnyx.webrtc.sdk

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.appcompat.app.AppCompatActivity
import com.telnyx.webrtc.sdk.observability.CallReportV2Ingress
import com.telnyx.webrtc.sdk.socket.TxSocket
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.testhelpers.BaseTest
import com.telnyx.webrtc.sdk.utilities.ConnectivityHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito

/**
 * V2 parity (#4): a duplicate online callback while a connect attempt is in flight must not
 * re-emit the online transition nor restart the connect; an open (stale) socket must never
 * block the reconnect recovery of a silent network drop.
 */
class TelnyxClientNetworkDebounceTest : BaseTest() {

    private val mockContext = mockk<Context>(relaxed = true)
    private val connectivityManager = mockk<ConnectivityManager>(relaxed = true)
    private val activeNetwork = mockk<Network>(relaxed = true)
    private val capabilities = mockk<NetworkCapabilities>(relaxed = true)
    private val audioManager = Mockito.spy(AudioManager::class.java)

    private lateinit var client: TelnyxClient
    private lateinit var capture: CallReportV2Ingress

    private fun inFlightSocket(inFlight: Boolean): TxSocket =
        mockk<TxSocket>(relaxed = true) { every { isConnectAttemptInFlight } returns inFlight }

    @Before
    fun setUp() {
        BuildConfig.IS_TESTING.set(true)
        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivityManager
        every { mockContext.getSystemService(AppCompatActivity.AUDIO_SERVICE) } returns audioManager
        every { connectivityManager.activeNetwork } returns activeNetwork
        every { connectivityManager.getNetworkCapabilities(activeNetwork) } returns capabilities
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns true
        every { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } returns true
        every { capabilities.linkDownstreamBandwidthKbps } returns 25000

        client = TelnyxClient(mockContext)
        capture = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = capture
        client.socket = inFlightSocket(true)
    }

    private fun callback(): ConnectivityHelper.NetworkCallback {
        val field = TelnyxClient::class.java.getDeclaredField("networkCallback")
        field.isAccessible = true
        return field.get(client) as ConnectivityHelper.NetworkCallback
    }

    private fun setReconnecting() {
        val reconnecting = TelnyxClient::class.java.getDeclaredField("reconnecting")
        reconnecting.isAccessible = true
        reconnecting.set(client, true)
        val config = TelnyxClient::class.java.getDeclaredField("credentialSessionConfig")
        config.isAccessible = true
        config.set(client, credentialConfig())
    }

    private fun credentialConfig() = CredentialConfig(
        sipUser = "user", sipPassword = "secret", sipCallerIDName = null,
        sipCallerIDNumber = null, fcmToken = null, ringtone = null, ringBackTone = null)

    @Test fun `a duplicate online callback while a connect is in flight does not re-observe`() {
        callback().onNetworkAvailable()
        callback().onNetworkAvailable()
        verify(exactly = 1) { capture.network(any(), any(), any()) }
    }

    @Test fun `an online callback while offline is still observed`() {
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns false
        callback().onNetworkAvailable()
        verify(exactly = 1) { capture.network(any(), any(), any()) }
    }

    @Test fun `a duplicate online callback with an open socket and no attempt in flight is observed again`() {
        client.socket = inFlightSocket(false)
        callback().onNetworkAvailable()
        callback().onNetworkAvailable()
        verify(exactly = 2) { capture.network(any(), any(), any()) }
    }

    @Test fun `a connect in flight blocks the online reconnect restart and an open socket does not`() {
        setReconnecting()
        assertFalse(client.shouldLaunchReconnectOnOnline())

        client.socket = inFlightSocket(false)
        assertTrue(client.shouldLaunchReconnectOnOnline())
    }
}
