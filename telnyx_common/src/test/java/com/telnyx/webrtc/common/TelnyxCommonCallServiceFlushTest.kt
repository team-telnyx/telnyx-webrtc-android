package com.telnyx.webrtc.common

import android.content.Context
import com.telnyx.webrtc.common.notification.CallNotificationService
import com.telnyx.webrtc.common.service.CallForegroundService
import com.telnyx.webrtc.sdk.Call
import com.telnyx.webrtc.sdk.TelnyxClient
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * t057: the call foreground service must stay up while the Call Report V2 records for
 * the ended call are flushed (drain + linger), with a hard cap, because a background
 * app's network is blocked ~5 s after it leaves the foreground. Hang-up UX and the
 * notification state change immediately; only the service lifetime is extended.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TelnyxCommonCallServiceFlushTest {

    private val testDispatcher = StandardTestDispatcher()
    private val telnyxCommon = TelnyxCommon.getInstance()
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = mockk(relaxed = true)
        every { context.applicationContext } returns context
        telnyxCommon.resetTelnyxClient()
        telnyxCommon.clearPendingNativePushObservationsForTest()
        setCurrentCall(null)
        telnyxCommon.callServiceFlushDispatcher = testDispatcher
        mockkObject(CallNotificationService.Companion)
        every { CallNotificationService.Companion.notifyCallEnding(any()) } just runs
        every { CallNotificationService.Companion.notifyOngoingCall(any(), any()) } just runs
        // Service lifecycle is stubbed: telnyx_common tests run on the unit-test android.jar
        // without Robolectric, where real Intent construction throws.
        mockkObject(CallForegroundService.Companion)
        every { CallForegroundService.Companion.isServiceRunning(any()) } returns false
        every { CallForegroundService.Companion.stopService(any()) } just runs
    }

    @After
    fun tearDown() {
        telnyxCommon.resetTelnyxClient()
        telnyxCommon.clearPendingNativePushObservationsForTest()
        setCurrentCall(null)
        unmockkAll()
        Dispatchers.resetMain()
    }

    private fun setCallServiceRunning(running: Boolean) {
        every { CallForegroundService.Companion.isServiceRunning(any()) } returns running
    }

    private fun setCurrentCall(call: Call?) {
        TelnyxCommon::class.java.getDeclaredField("_currentCall")
            .apply { isAccessible = true }.set(telnyxCommon, call)
    }

    private fun setClient(client: TelnyxClient?) {
        TelnyxCommon::class.java.getDeclaredField("_telnyxClient")
            .apply { isAccessible = true }.set(telnyxCommon, client)
    }

    @Test
    fun `service stop waits for the flush before stopping`() = runTest(testDispatcher) {
        val flushed = CompletableDeferred<Boolean>()
        val client = mockk<TelnyxClient>(relaxed = true)
        coEvery { client.awaitCallReportV2Flush(any()) } coAnswers { flushed.await() }
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.stopCallService(context)
        runCurrent()
        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
        runCurrent()

        // The flush is awaited after the settle window, while the service is still up.
        coVerify(exactly = 1) { client.awaitCallReportV2Flush(any()) }
        verify(exactly = 0) { CallForegroundService.Companion.stopService(any()) }

        flushed.complete(true)
        runCurrent()

        verify(exactly = 1) { CallForegroundService.Companion.stopService(any()) }
    }

    @Test
    fun `service stops at the cap when the flush never completes`() = runTest(testDispatcher) {
        val client = mockk<TelnyxClient>(relaxed = true)
        coEvery { client.awaitCallReportV2Flush(any()) } coAnswers { CompletableDeferred<Boolean>().await() }
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.stopCallService(context)
        runCurrent()
        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
        runCurrent()
        verify(exactly = 0) { CallForegroundService.Companion.stopService(any()) }

        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_MAX_MS -
            TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
        runCurrent()

        verify(exactly = 1) { CallForegroundService.Companion.stopService(any()) }
        assertEquals(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_MAX_MS, testScheduler.currentTime)
    }

    @Test
    fun `a new call during the wait keeps the service`() = runTest(testDispatcher) {
        val client = mockk<TelnyxClient>(relaxed = true)
        coEvery { client.awaitCallReportV2Flush(any()) } coAnswers { CompletableDeferred<Boolean>().await() }
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.stopCallService(context)
        runCurrent()
        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
        runCurrent()

        // A new call became current (the same lock-guarded write setCurrentCall performs).
        setCurrentCall(mockk<Call>(relaxed = true))

        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_MAX_MS)
        advanceUntilIdle()

        verify(exactly = 0) { CallForegroundService.Companion.stopService(any()) }
        coVerify(exactly = 1) { client.awaitCallReportV2Flush(any()) }
    }

    @Test
    fun `repeated stop requests are coalesced into one stop`() = runTest(testDispatcher) {
        val client = mockk<TelnyxClient>(relaxed = true)
        coEvery { client.awaitCallReportV2Flush(any()) } coAnswers { CompletableDeferred<Boolean>().await() }
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.stopCallService(context)
        telnyxCommon.stopCallService(context)

        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_MAX_MS)
        advanceUntilIdle()

        verify(exactly = 1) { CallForegroundService.Companion.stopService(any()) }
        coVerify(exactly = 1) { client.awaitCallReportV2Flush(any()) }
    }

    @Test
    fun `stop is prompt after the settle when reporting is disabled`() = runTest(testDispatcher) {
        val client = mockk<TelnyxClient>(relaxed = true)
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.stopCallService(context)
        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
        runCurrent()

        verify(exactly = 1) { CallForegroundService.Companion.stopService(any()) }
        assertEquals(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS, testScheduler.currentTime)
    }

    @Test
    fun `the ending notification replaces the ongoing one at the stop request`() = runTest(testDispatcher) {
        val client = mockk<TelnyxClient>(relaxed = true)
        coEvery { client.awaitCallReportV2Flush(any()) } coAnswers { CompletableDeferred<Boolean>().await() }
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.stopCallService(context)

        // Immediately, before the flush: the visible call-ended state changes now.
        verify(exactly = 1) { CallNotificationService.Companion.notifyCallEnding(any()) }
        advanceTimeBy(TelnyxCommon.CALL_REPORT_V2_FGS_FLUSH_MAX_MS)
        advanceUntilIdle()
        verify(exactly = 0) { CallNotificationService.Companion.notifyOngoingCall(any(), any()) }
    }

    @Test
    fun `a new call while the service runs refreshes the ongoing notification`() = runTest(testDispatcher) {
        val call = mockk<Call>(relaxed = true)
        val client = mockk<TelnyxClient>(relaxed = true)
        every { client.getActiveCalls() } returns mapOf(call.callId to call)
        setClient(client)
        setCallServiceRunning(true)

        telnyxCommon.setCurrentCall(context, call)

        // The service was already running: no restart, but the ongoing-call notification
        // is refreshed so a stale ending state cannot linger for the new call.
        verify(exactly = 0) { CallForegroundService.Companion.startService(any(), any()) }
        verify(exactly = 1) { CallNotificationService.Companion.notifyOngoingCall(any(), any()) }
    }
}
