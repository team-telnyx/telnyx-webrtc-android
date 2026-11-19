package com.telnyx.webrtc.common.notification

import com.telnyx.webrtc.common.TelnyxCommon
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation
import com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.UUID

/**
 * The receiver used to drop every End action from telemetry because the
 * generic CANCEL branch had no call identity, even though the ongoing-call
 * End intent carries the call metadata. END was declared on the push event
 * but never emitted anywhere.
 */
class CallNotificationActionTest {

    private val callId: UUID = UUID.randomUUID()

    @Before
    fun setUp() {
        // The tap observation path is only asserted pre-session: no reporting owner.
        TelnyxCommon.getInstance().resetTelnyxClient()
        TelnyxCommon.getInstance().clearPendingNativePushObservationsForTest()
    }

    @Test
    fun `answer notification state maps to answer action`() {
        assertEquals(CallReportV2PushEvent.Action.ANSWER,
            CallNotificationReceiver.actionFor(CallNotificationService.Companion.NotificationState.ANSWER.ordinal, callId))
    }

    @Test
    fun `reject notification state maps to reject action`() {
        assertEquals(CallReportV2PushEvent.Action.REJECT,
            CallNotificationReceiver.actionFor(CallNotificationService.Companion.NotificationState.REJECT.ordinal, callId))
    }

    @Test
    fun `cancel notification state with a call id maps to end action`() {
        assertEquals(CallReportV2PushEvent.Action.END,
            CallNotificationReceiver.actionFor(CallNotificationService.Companion.NotificationState.CANCEL.ordinal, callId))
    }

    @Test
    fun `cancel notification state without a call id has no action`() {
        assertNull(CallNotificationReceiver.actionFor(CallNotificationService.Companion.NotificationState.CANCEL.ordinal, null))
    }

    @Test
    fun `unknown notification state has no action`() {
        assertNull(CallNotificationReceiver.actionFor(Int.MAX_VALUE, callId))
    }

    @Test
    fun `notification answer tap records call_notification stage action with push id and surface`() {
        val metadataJson = PushMetaData(
            callerName = "caller", callerNumber = "+1000", callId = callId.toString()).toJson()
        val occurredAtEpochMs = 1_700_000_000_456L

        io.mockk.mockkStatic(android.os.SystemClock::class)
        io.mockk.every { android.os.SystemClock.elapsedRealtime() } returns 0L
        try {
            TelnyxCommon.getInstance().recordNotificationAnswerTap(
                metadataJson,
                pushId = "push-answer-1",
                surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
                occurredAtEpochMs = occurredAtEpochMs)
        } finally {
            io.mockk.unmockkStatic(android.os.SystemClock::class)
        }

        val buffered = TelnyxCommon.getInstance().pendingNativePushObservationSnapshot().single()
        val tap = buffered.observation as CallReportV2NativePushObservation.CallNotification
        assertEquals(CallReportV2NativePushObservation.STAGE_ACTION, tap.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API, tap.source)
        assertEquals(CallReportV2NativePushObservation.CALL_ACTION_ANSWER, tap.action)
        assertEquals(CallNotificationReceiver.ACTION_ID_ANSWER_INCOMING, tap.actionId)
        assertEquals(CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE, tap.surface)
        assertEquals(CallReportV2NativePushObservation.UI_OWNER_TELNYX_COMMON, tap.uiOwner)
        assertEquals("push-answer-1", requireNotNull(tap.push).pushId)
        assertEquals(occurredAtEpochMs, buffered.occurrenceEpochMs)
    }

    @Test
    fun `notification answer tap without a call identity stays unrecorded`() {
        val metadataJson = PushMetaData(
            callerName = "caller", callerNumber = "+1000", callId = "not-a-uuid").toJson()
        TelnyxCommon.getInstance().recordNotificationAnswerTap(
            metadataJson, pushId = null,
            surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
            occurredAtEpochMs = 1_700_000_000_456L)
        assertEquals(0,
            TelnyxCommon.getInstance().pendingNativePushObservationSnapshot().size)
    }

    @Test
    fun `receiver end tap without a call identity stays unrecorded`() {
        val metadata = PushMetaData(
            callerName = "caller", callerNumber = "+1000", callId = "not-a-uuid")
        CallNotificationReceiver.recordActionObservation(
            CallReportV2PushEvent.Action.END, metadata,
            pushId = null, surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
            occurredAtEpochMs = 1_700_000_000_456L)
        assertEquals(0,
            TelnyxCommon.getInstance().pendingNativePushObservationSnapshot().size)
    }
}
