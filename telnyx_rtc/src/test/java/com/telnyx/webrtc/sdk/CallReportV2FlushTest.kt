package com.telnyx.webrtc.sdk

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.telnyx.webrtc.sdk.observability.CallReportV2Ingress
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import io.mockk.MockKAnnotations
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * t057: the Call Report V2 flush contract (drain + linger) awaited before a call
 * foreground service stops. The shared reporting runtime 0.2.10 exposes no
 * acknowledgement or in-flight count (`V2RuntimeSnapshot` carries pending/dropped/
 * queued-byte counters only; transport-ws has no per-frame acks), so a flush is
 * exactly the existing drain plus the existing proxy-forwarding linger.
 */
class CallReportV2FlushTest {

    @MockK
    private lateinit var mockContext: Context

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var client: TelnyxClient

    @Before
    fun setUp() {
        MockKAnnotations.init(this, true, true, true)
        Dispatchers.setMain(testDispatcher)
        BuildConfig.IS_TESTING.set(true)
        every { mockContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns mockk(relaxed = true)
        every { mockContext.getSystemService(AppCompatActivity.AUDIO_SERVICE) } returns mockk(relaxed = true)
        client = TelnyxClient(mockContext)
    }

    @After
    fun tearDown() {
        client.callReportV2 = null
        Dispatchers.resetMain()
    }

    @Test
    fun `flush is prompt without a reporting owner`() = runTest(testDispatcher) {
        client.callReportV2 = null
        val began = testScheduler.currentTime
        assertTrue(client.awaitCallReportV2Flush())
        assertEquals(0, testScheduler.currentTime - began)
    }

    @Test
    fun `flush is prompt when reporting is capture-only`() = runTest(testDispatcher) {
        val sink = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        every { sink.sendsToServer() } returns false

        val began = testScheduler.currentTime
        assertTrue(client.awaitCallReportV2Flush())

        assertEquals(0, testScheduler.currentTime - began)
        coVerify(exactly = 0) { sink.awaitDrain(any()) }
    }

    @Test
    fun `flush is prompt when the server disabled reporting`() = runTest(testDispatcher) {
        val sink = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        client.callReportV2DisabledByServer.set(true)

        val began = testScheduler.currentTime
        assertTrue(client.awaitCallReportV2Flush())

        assertEquals(0, testScheduler.currentTime - began)
        coVerify(exactly = 0) { sink.awaitDrain(any()) }
    }

    @Test
    fun `flush drains then lingers before returning true`() = runTest(testDispatcher) {
        val sink = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        every { sink.sendsToServer() } returns true
        coEvery { sink.awaitDrain(any()) } returns true

        val began = testScheduler.currentTime
        assertTrue(client.awaitCallReportV2Flush())

        // Drain is immediate; the linger is the existing 2 s proxy-forwarding window.
        assertEquals(TelnyxClient.CALL_REPORT_V2_DISCONNECTED_PUSH_LINGER_MS,
            testScheduler.currentTime - began)
        // Drain budget = overall cap (4000) minus the linger.
        coVerify(exactly = 1) { sink.awaitDrain(2_000L) }
    }

    @Test
    fun `flush is bounded when the drain never completes`() = runTest(testDispatcher) {
        val sink = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        every { sink.sendsToServer() } returns true
        coEvery { sink.awaitDrain(any()) } coAnswers { delay(60_000); true }

        val began = testScheduler.currentTime
        assertFalse(client.awaitCallReportV2Flush())

        // Drain budget (2000) plus the unconditional linger (2000) = the overall cap.
        assertEquals(TelnyxClient.CALL_REPORT_V2_FLUSH_TIMEOUT_MS, testScheduler.currentTime - began)
    }

    @Test
    fun `disconnected push reporting keeps the shared drain contract without the linger`() = runTest(testDispatcher) {
        val sink = mockk<CallReportV2Ingress>(relaxed = true)
        client.callReportV2 = sink
        // The session-bound-once flag is private; the reporting path needs it to treat the
        // owner as a disconnected reporter. (The linger variant is covered by the flush
        // tests above, which share the same drain-then-linger implementation.)
        TelnyxClient::class.java.getDeclaredField("callReportV2SessionBoundOnce")
            .apply { isAccessible = true }.set(client, true)
        coEvery { sink.awaitDrain(any()) } returns true

        assertTrue(client.recordCallReportV2NativePushObservationsWhileDisconnected(
            observations = emptyList(),
            timeoutMs = TelnyxClient.CALL_REPORT_V2_DISCONNECTED_PUSH_DRAIN_TIMEOUT_MS,
            suspendAfter = false))

        coVerify(exactly = 1) { sink.awaitDrain(any()) }
        verify(exactly = 0) { sink.suspendTelemetryIf(any()) }
    }
}
