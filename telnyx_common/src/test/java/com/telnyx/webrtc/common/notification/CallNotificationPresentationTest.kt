package com.telnyx.webrtc.common.notification

import com.telnyx.webrtc.common.TelnyxCommon
import com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Presentation observations carry the occurrence time the helper observed at the
 * notify() boundary, so a buffered pre-session observation keeps when it happened
 * instead of being re-stamped when the reporting owner flushes it.
 */
class CallNotificationPresentationTest {

    @Before
    fun setUp() {
        // The presentation path is only asserted pre-session: no reporting owner, so the
        // observation is buffered and its occurrence time is inspectable.
        TelnyxCommon.getInstance().resetTelnyxClient()
        TelnyxCommon.getInstance().clearPendingNativePushObservationsForTest()
    }

    @Test
    fun `presentation observation is buffered with the supplied occurrence time`() {
        val occurredAtEpochMs = 1_700_000_999_123L

        CallNotificationService.recordPresentationObservation(
            stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED,
            surface = CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
            outcome = null, reason = null, durationMs = null,
            pushId = "push-pres-1",
            messageKind = CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL,
            occurredAtEpochMs = occurredAtEpochMs)

        val buffered = TelnyxCommon.getInstance().pendingNativePushObservationSnapshot().single()
        val presentation = buffered.observation as CallReportV2NativePushObservation.CallNotification
        assertEquals(CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED, presentation.stage)
        assertEquals(CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API, presentation.source)
        assertEquals("push-pres-1", requireNotNull(presentation.push).pushId)
        assertEquals(CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE, presentation.surface)
        assertEquals(occurredAtEpochMs, buffered.occurrenceEpochMs)
    }
}
