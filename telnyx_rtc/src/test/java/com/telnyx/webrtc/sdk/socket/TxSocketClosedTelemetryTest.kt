package com.telnyx.webrtc.sdk.socket

import android.content.Context
import android.media.AudioManager
import androidx.appcompat.app.AppCompatActivity
import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.observability.CallReportV2Ingress
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.testhelpers.BaseTest
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito

/**
 * V2 parity (#4): an aborted connect attempt is not a close — only a socket that reached
 * onOpen reports socket_closed on teardown.
 */
class TxSocketClosedTelemetryTest : BaseTest() {

    private val mockContext = mockk<Context>(relaxed = true)
    private val audioManager = Mockito.spy(AudioManager::class.java)
    private lateinit var client: TelnyxClient
    private lateinit var capture: CallReportV2Ingress

    @Before
    fun setUp() {
        BuildConfig.IS_TESTING.set(true)
        every { mockContext.getSystemService(AppCompatActivity.AUDIO_SERVICE) } returns audioManager
        client = spyk(TelnyxClient(mockContext))
        capture = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = capture
    }

    private fun reportingClientOf(socket: TxSocket) {
        val reportingClientField = TxSocket::class.java.getDeclaredField("reportingClient")
        reportingClientField.isAccessible = true
        reportingClientField.set(socket, client)
    }

    @Test fun `a fresh socket has no connect attempt in flight and a started connect does`() {
        val socket = TxSocket(host_address = "rtc.telnyx.com", port = 443)
        reportingClientOf(socket)
        assertFalse(socket.isConnectAttemptInFlight)
        socket.connectAttemptStarted = true
        assertTrue(socket.isConnectAttemptInFlight)
    }

    @Test fun `destroy of a socket that never opened reports no socket_closed`() {
        val socket = TxSocket(host_address = "rtc.telnyx.com", port = 443)
        reportingClientOf(socket)
        socket.connectAttemptStarted = true
        assertFalse(socket.socketGenerationOpened)
        socket.destroy()
        assertFalse(socket.isConnectAttemptInFlight)
        verify(exactly = 0) { capture.socketClosed(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `destroy of an opened socket reports the client close`() {
        val socket = TxSocket(host_address = "rtc.telnyx.com", port = 443)
        reportingClientOf(socket)
        socket.socketGenerationOpened = true
        socket.destroy()
        verify(exactly = 1) {
            capture.socketClosed(1000, "client_disconnect", failed = false, byClient = true,
                willReconnect = false, wasClean = null, bufferedBytes = null)
        }
    }
}
