package com.telnyx.webrtc.common

import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.telnyx.webrtc.sdk.model.SocketConnectionMetrics
import com.telnyx.webrtc.sdk.model.SocketConnectionQuality
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelnyxCommonTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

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
    }

    @After
    fun tearDown() {
        telnyxCommon.resetTelnyxClient()
        telnyxCommon.clearPendingNativePushObservationsForTest()
        Dispatchers.resetMain()
    }

    @Test
    fun coldPushRejectDrainsOnlyMatchingFactsToDedicatedOwnerOnce() {
        val callId = java.util.UUID.randomUUID()
        val unrelatedCallId = java.util.UUID.randomUUID()
        val owner = mockk<com.telnyx.webrtc.sdk.TelnyxClient>(relaxed = true)
        val otherOwner = mockk<com.telnyx.webrtc.sdk.TelnyxClient>(relaxed = true)
        val receipt = com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent(
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
            observedAtEpochMs = 1000, observedAtMonotonicMs = 10)
        val reject = com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent(
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.NOTIFICATION_ACTION, callId,
            action = com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.REJECT,
            observedAtEpochMs = 1100, observedAtMonotonicMs = 110)
        val unrelated = receipt.copy(callId = unrelatedCallId, originId = java.util.UUID.randomUUID())
        telnyxCommon.recordPushTelemetry(receipt)
        telnyxCommon.recordPushTelemetry(unrelated)
        telnyxCommon.recordPushTelemetry(reject)
        telnyxCommon.recordPushTelemetry(reject.copy(observedAtEpochMs = 1200))
        assertNull(telnyxCommon.telnyxClient) // No Activity or normal-client construction.
        telnyxCommon.drainPushTelemetry(callId, owner)
        telnyxCommon.drainPushTelemetry(callId, owner)
        io.mockk.verify(exactly = 1) { owner.recordCallReportV2PushEvent(receipt) }
        io.mockk.verify(exactly = 1) { owner.recordCallReportV2PushEvent(reject) }
        io.mockk.verify(exactly = 0) { owner.recordCallReportV2PushEvent(unrelated) }
        telnyxCommon.drainPushTelemetry(unrelatedCallId, otherOwner)
        io.mockk.verify(exactly = 1) { otherOwner.recordCallReportV2PushEvent(unrelated) }
    }

    @Test
    fun pendingPushQueueIsBoundedAndKeepsNewest32WithoutPayloads() {
        val owner = mockk<com.telnyx.webrtc.sdk.TelnyxClient>(relaxed = true)
        val events = (0 until 35).map {
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent(
                com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.PUSH_RECEIVED,
                java.util.UUID.randomUUID(), observedAtEpochMs = it.toLong(), observedAtMonotonicMs = it.toLong())
        }
        events.forEach(telnyxCommon::recordPushTelemetry)
        events.forEach { telnyxCommon.drainPushTelemetry(it.callId, owner) }
        events.take(3).forEach { event -> io.mockk.verify(exactly = 0) { owner.recordCallReportV2PushEvent(event) } }
        events.drop(3).forEach { event -> io.mockk.verify(exactly = 1) { owner.recordCallReportV2PushEvent(event) } }
    }

    @Test
    fun preSessionNativePushObservationIsBufferedAndDeliveredWithOriginalOccurrenceTimeOnAttach() {
        val observation = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(pushId = "push-buffered"))
        val occurredAtEpochMs = 1_700_000_000_123L
        // No owner attached (app backgrounded): the observation is kept, not dropped.
        telnyxCommon.recordV2NativePushObservation(observation, occurrenceEpochMs = occurredAtEpochMs)
        assertNull(telnyxCommon.telnyxClient)
        assertEquals(1, telnyxCommon.pendingNativePushObservationCount())

        // The push-triggered owner binds its session and receives the buffered observation
        // with the original occurrence time, so it lands where it happened, not when flushed.
        val owner = mockk<com.telnyx.webrtc.sdk.TelnyxClient>(relaxed = true)
        every { owner.isCallReportV2NativePushTypedSupported() } returns true
        every { owner.isSessionBound } returns true
        telnyxCommon.drainPendingNativePushObservations(owner)
        io.mockk.verify(exactly = 1) {
            owner.recordCallReportV2NativePushObservation(observation, occurredAtEpochMs, null)
        }
        assertEquals(0, telnyxCommon.pendingNativePushObservationCount())
    }

    @Test
    fun preSessionNativePushBufferIsBoundedAndDropsOldestWithACounter() {
        val observations = (0 until 66).map {
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
                com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
                com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
                push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(
                    pushId = "push-$it"))
        }
        observations.forEachIndexed { index, observation ->
            telnyxCommon.recordV2NativePushObservation(observation, occurrenceEpochMs = index.toLong())
        }
        assertEquals(64, telnyxCommon.pendingNativePushObservationCount())
        assertEquals(2, telnyxCommon.droppedNativePushObservationCounter())

        val owner = mockk<com.telnyx.webrtc.sdk.TelnyxClient>(relaxed = true)
        every { owner.isCallReportV2NativePushTypedSupported() } returns true
        every { owner.isSessionBound } returns true
        telnyxCommon.drainPendingNativePushObservations(owner)
        observations.take(2).forEach { oldest ->
            io.mockk.verify(exactly = 0) {
                owner.recordCallReportV2NativePushObservation(oldest, any(), any())
            }
        }
        observations.drop(2).forEachIndexed { index, observation ->
            io.mockk.verify(exactly = 1) {
                owner.recordCallReportV2NativePushObservation(observation, (index + 2).toLong(), null)
            }
        }
    }

    @Test
    fun observationIsBufferedWhileTheAttachedClientCannotReport() {
        // An owner exists (for example recreated after the app's onStop disconnect) but
        // its login session is not bound: nothing may be handed to it, because its
        // instance would never deliver.
        val client = telnyxCommon.getTelnyxClient(context)
        org.junit.Assert.assertFalse(client.isSessionBound)
        val observation = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(pushId = "push-stale-owner"))

        telnyxCommon.recordV2NativePushObservation(observation, occurrenceEpochMs = 1_700_000_000_123L)

        // Delivery returns before buffering, so a buffered count of 1 proves nothing was handed over.
        assertEquals(1, telnyxCommon.pendingNativePushObservationCount())
    }

    @Test
    fun cleanupPushOnAPreviouslyBoundDisconnectedOwnerIsReportedNowWithTheBufferedOnes() {
        // Samsung DEV missed call e2ce4679: the incoming and missed-call pushes arrived after
        // the background disconnect and were buffered until the process was killed.
        val earlier = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(pushId = "push-incoming"))
        val missed = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(
                pushId = "push-missed", messageKind = "missed_call"))
        telnyxCommon.recordV2NativePushObservation(earlier, occurrenceEpochMs = 1_000L)
        assertEquals(1, telnyxCommon.pendingNativePushObservationCount())

        val client = telnyxCommon.getTelnyxClient(context)
        val owner = io.mockk.spyk(client)
        every { owner.isCallReportV2NativePushTypedSupported() } returns true
        every { owner.isSessionBound } returns false
        every { owner.canReportCallReportV2WhileDisconnected } returns true
        every { owner.recordCallReportV2NativePushObservationsWhileDisconnected(any(), any()) } returns true
        val field = TelnyxCommon::class.java.getDeclaredField("_telnyxClient").apply { isAccessible = true }
        field.set(telnyxCommon, owner)

        telnyxCommon.recordV2NativePushObservation(missed, occurrenceEpochMs = 2_000L)

        io.mockk.verify(exactly = 1) {
            owner.recordCallReportV2NativePushObservationsWhileDisconnected(
                listOf(earlier to 1_000L, missed to 2_000L), any())
        }
        assertEquals(0, telnyxCommon.pendingNativePushObservationCount())
    }

    @Test
    fun aResetOwnerThatBoundBeforeStillReportsBackgroundPushes() {
        // Samsung DEV missed call 35c66bdc: the app's Disconnect use case reset the singleton
        // on onStop, so the later incoming and missed-call pushes found no client.
        val missed = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(
                pushId = "push-missed", messageKind = "missed_call"))
        val owner = io.mockk.spyk(telnyxCommon.getTelnyxClient(context))
        every { owner.isCallReportV2NativePushTypedSupported() } returns true
        every { owner.isSessionBound } returns false
        every { owner.canReportCallReportV2WhileDisconnected } returns true
        every { owner.recordCallReportV2NativePushObservationsWhileDisconnected(any(), any()) } returns true
        TelnyxCommon::class.java.getDeclaredField("_telnyxClient").apply { isAccessible = true }.set(telnyxCommon, owner)

        telnyxCommon.resetTelnyxClient()
        assertNull(telnyxCommon.telnyxClient)
        telnyxCommon.recordV2NativePushObservation(missed, occurrenceEpochMs = 3_000L)

        io.mockk.verify(exactly = 1) {
            owner.recordCallReportV2NativePushObservationsWhileDisconnected(listOf(missed to 3_000L), any())
        }
        assertEquals(0, telnyxCommon.pendingNativePushObservationCount())
    }

    @Test
    fun aNeverBoundOwnerCannotReportWhileDisconnected() {
        val client = telnyxCommon.getTelnyxClient(context)
        org.junit.Assert.assertFalse(client.canReportCallReportV2WhileDisconnected)
        org.junit.Assert.assertFalse(client.recordCallReportV2NativePushObservationsWhileDisconnected(emptyList()))
    }

    @Test
    fun bufferedObservationsDrainOnlyOnceTheSessionBindsInOrderWithOriginalTimes() {
        val first = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(pushId = "push-first"))
        val second = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push(pushId = "push-second"))
        telnyxCommon.recordV2NativePushObservation(first, occurrenceEpochMs = 1_000L)
        telnyxCommon.recordV2NativePushObservation(second, occurrenceEpochMs = 2_000L)
        val owner = mockk<com.telnyx.webrtc.sdk.TelnyxClient>(relaxed = true)
        every { owner.isCallReportV2NativePushTypedSupported() } returns true

        // Before the login session binds, nothing drains.
        every { owner.isSessionBound } returns false
        telnyxCommon.drainPendingNativePushObservations(owner)
        io.mockk.verify(exactly = 0) { owner.recordCallReportV2NativePushObservation(any(), any(), any()) }
        assertEquals(2, telnyxCommon.pendingNativePushObservationCount())

        // Login confirmed: the buffered observations drain in occurrence order, each
        // with its original time.
        every { owner.isSessionBound } returns true
        telnyxCommon.drainPendingNativePushObservations(owner)
        io.mockk.verifyOrder {
            owner.recordCallReportV2NativePushObservation(first, 1_000L, null)
            owner.recordCallReportV2NativePushObservation(second, 2_000L, null)
        }
        assertEquals(0, telnyxCommon.pendingNativePushObservationCount())
    }

    @Test
    fun attachArmsTheSessionBoundDrainAndPreLoginDrainIsANoOp() {
        val client = telnyxCommon.getTelnyxClient(context)
        val observation = com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.PushNotification(
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.STAGE_RECEIVED,
            com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK)
        telnyxCommon.recordV2NativePushObservation(observation, occurrenceEpochMs = 1_700_000_000_123L)
        assertEquals(1, telnyxCommon.pendingNativePushObservationCount())

        // Attach arms the delivery hook; while the session is unbound the hook is a no-op
        // and the observation stays buffered for the next bind.
        org.junit.Assert.assertNotNull(client.onSessionBound)
        client.onSessionBound?.invoke()
        assertEquals(1, telnyxCommon.pendingNativePushObservationCount())
    }

    @Test
    fun resetTelnyxClientCancelsPreviousConnectionMetricsCollector() = runTest(testDispatcher) {
        val firstClient = telnyxCommon.getTelnyxClient(context)
        val initialMetrics = SocketConnectionMetrics(quality = SocketConnectionQuality.GOOD)

        firstClient.pingPong(initialMetrics)
        runCurrent()

        assertEquals(initialMetrics, telnyxCommon.connectionMetrics.value)

        telnyxCommon.resetTelnyxClient()

        assertNull(telnyxCommon.connectionMetrics.value)

        firstClient.pingPong(SocketConnectionMetrics(quality = SocketConnectionQuality.POOR))
        runCurrent()

        assertNull(telnyxCommon.connectionMetrics.value)
    }

    @Test
    fun commonsClientCarriesAndroidCommonsSdkIdentity() {
        // The Commons wrapper must construct a TelnyxClient whose
        // sdkIdentity matches the Commons artifact (name = "webrtc-android-commons",
        // version = BuildConfig.COMMONS_VERSION) so every outbound verto
        // message emitted via the wrapper carries the Commons identity on
        // the wire.
        val client = telnyxCommon.getTelnyxClient(context)
        assertEquals("webrtc-android-commons", client.sdkIdentity.name)
        assertEquals(BuildConfig.COMMONS_VERSION, client.sdkIdentity.version)
        // The companion-level identity constant is the single authoritative
        // source the wrapper uses; the client's identity must equal it.
        assertEquals(TelnyxCommon.commonsSdkIdentity, client.sdkIdentity)
        // And the Commons version itself is tied to the Commons module's
        // publishing/build metadata — it must be non-empty so callers can
        // rely on it as a wire-level identifier.
        assert(BuildConfig.COMMONS_VERSION.isNotBlank()) {
            "COMMONS_VERSION must not be blank — check telnyx_common/build.gradle"
        }
    }
}
