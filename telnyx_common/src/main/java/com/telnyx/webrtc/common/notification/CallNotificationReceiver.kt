/*
 * Copyright © 2021 Telnyx LLC. All rights reserved.
 */

package com.telnyx.webrtc.common.notification

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import com.google.gson.Gson
import com.telnyx.webrtc.common.TelnyxCommon
import com.telnyx.webrtc.sdk.model.PushMetaData
import timber.log.Timber
import android.content.Intent


/**
 * BroadcastReceiver for handling call notification actions - answer, reject, and cancel.
 *
 * The incoming-call notification's Answer intent targets the host activity directly, so
 * the host records that tap through [com.telnyx.webrtc.common.TelnyxCommon.recordNotificationAnswerTap];
 * this receiver observes the Reject and End broadcasts and records them here. An intent
 * routed to this receiver never starts an activity from the broadcast, so no notification
 * trampoline is introduced.
 *
 * The handleCancelCall method is used to end the call when the app is minimized and the notification 'End Call' button is clicked
 */
class CallNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        intent?.let {
            val notificationStateValue = it.getIntExtra(
                CallNotificationService.NOTIFICATION_ACTION,
                CallNotificationService.Companion.NotificationState.CANCEL.ordinal
            )

            val txPushMetadataJson = it.getStringExtra(MyFirebaseMessagingService.TX_PUSH_METADATA)
            val txPushMetadata = if (txPushMetadataJson != null) {
                Gson().fromJson(txPushMetadataJson, PushMetaData::class.java)
            } else {
                null
            }
            val pushId = it.getStringExtra(CallNotificationService.NOTIFICATION_PUSH_ID)
            val surface = it.getStringExtra(CallNotificationService.NOTIFICATION_SURFACE)

            val actionEpochMs = System.currentTimeMillis()
            val observedAction = observedActionFor(notificationStateValue, txPushMetadata)
            recordActionObservation(observedAction, txPushMetadata, pushId, surface, actionEpochMs)

            when (notificationStateValue) {
                CallNotificationService.Companion.NotificationState.ANSWER.ordinal -> {
                    Timber.d("Call answered from notification")
                    handleAnswerCall(context, txPushMetadata)
                }
                CallNotificationService.Companion.NotificationState.REJECT.ordinal -> {
                    Timber.d("Call rejected from notification")
                    handleRejectCall(context, txPushMetadata)
                }
                else -> {
                    Timber.d("Call cancelled from notification")
                    handleCancelCall()
                }
            }

            // The removal follows the observed action; it is the request only, and no
            // outcome is inferred from it. A bare cancel without a call identity stays
            // unreported rather than being called a user dismissal. The helper minted
            // correlation for the delivery that presented the notification joins the
            // removal so it links to the same push's earlier observations.
            if (observedAction != null) {
                com.telnyx.webrtc.common.TelnyxCommon.getInstance().recordV2NativePushObservation(
                    NativePushHelperObservations.removalRequested(actionName(observedAction), pushId),
                    occurrenceEpochMs = System.currentTimeMillis())
            }
            CallNotificationService.cancelNotification(context)
        }
    }

    private fun handleAnswerCall(context: Context, txPushMetadata: PushMetaData?) {
        txPushMetadata?.let {
            // Set handling push to true to prevent disconnect
            TelnyxCommon.getInstance().setHandlingPush(true)

            // Create an intent for the main activity to handle the call
            val targetActivityClass = getTargetActivityClass(context)
            targetActivityClass?.let { activityClass ->
                val intent = Intent(context, activityClass).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    action = Intent.ACTION_VIEW
                    putExtra(MyFirebaseMessagingService.EXT_KEY_DO_ACTION, MyFirebaseMessagingService.ACT_ANSWER_CALL)
                    putExtra(MyFirebaseMessagingService.TX_PUSH_METADATA, txPushMetadata.toJson())
                }
                val pendingIntent = PendingIntent.getActivity(
                    context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                pendingIntent.send()
            }
        }
    }

    private fun handleRejectCall(context: Context, txPushMetadata: PushMetaData?) {
        txPushMetadata?.let {
            // Use background service to decline the call without launching the app
            BackgroundCallDeclineService.startService(context, txPushMetadata)

            Timber.d("Started background call decline service for call rejection")
        }
    }

    private fun handleCancelCall() {
        // Handle call cancellation
        val currentCall = TelnyxCommon.getInstance().currentCall
        currentCall?.endCall(currentCall.callId)
    }

    private fun getTargetActivityClass(context: Context): Class<*>? {
        return try {
            val serviceInfo = context.packageManager.getServiceInfo(
                ComponentName(context, LegacyCallNotificationService::class.java),
                android.content.pm.PackageManager.GET_META_DATA
            )
            val activityClassName = serviceInfo.metaData?.getString("activity_class_name") ?: return null
            Class.forName(activityClassName)
        } catch (e: ClassNotFoundException) {
            Timber.e(e, "Failed to get target activity class")
            null
        }
    }

    companion object {
        internal const val ACTION_ID_ANSWER_INCOMING = "answer_incoming"
        internal const val ACTION_ID_REJECT_INCOMING = "reject_incoming"
        internal const val ACTION_ID_END_ONGOING = "end_ongoing"

        /**
         * Records the notification tap the receiver observed: one semantic observation per
         * variant, typed on supported owners, legacy otherwise, buffered with its original
         * occurrence time while no reporting owner is attached. The action is what this
         * receiver actually observed; it is never promoted to a click or to a call_action.
         * The incoming-call Answer intent targets the host activity directly, so the host
         * records that tap through [TelnyxCommon.recordNotificationAnswerTap] using this
         * same shared logic.
         */
        internal fun recordActionObservation(observedAction: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action?,
            txPushMetadata: PushMetaData?, pushId: String?, surface: String?, occurredAtEpochMs: Long) {
            val observedCallId = txPushMetadata?.callId?.let { value ->
                runCatching { java.util.UUID.fromString(value) }.getOrNull()
            } ?: return
            observedAction ?: return
            // One semantic observation per variant: typed on supported owners, legacy otherwise.
            val callTarget = if (observedAction ==
                    com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.END) {
                TelnyxCommon.getInstance().currentCall
            } else null
            TelnyxCommon.getInstance().recordV2NativePushObservation(
                NativePushHelperObservations.action(actionName(observedAction),
                    actionIdForAction(observedAction), pushId, surface),
                occurrenceEpochMs = occurredAtEpochMs,
                call = callTarget,
                legacy = com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent(
                    com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact.NOTIFICATION_ACTION,
                    observedCallId, action = observedAction))
        }

        /** The notification action the receiver observed for this state and call identity. */
        internal fun observedActionFor(notificationStateValue: Int, txPushMetadata: PushMetaData?):
                com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action? =
            txPushMetadata?.callId?.let { value ->
                runCatching { java.util.UUID.fromString(value) }.getOrNull()
            }?.let { callId -> actionFor(notificationStateValue, callId) }

        private fun actionIdForAction(action: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action): String =
            when (action) {
                com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.ANSWER -> ACTION_ID_ANSWER_INCOMING
                com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.REJECT -> ACTION_ID_REJECT_INCOMING
                com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.END -> ACTION_ID_END_ONGOING
            }

        private fun actionName(action: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action): String = when (action) {
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.ANSWER ->
                com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CALL_ACTION_ANSWER
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.REJECT ->
                com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CALL_ACTION_DECLINE
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.END ->
                com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.CALL_ACTION_END
        }

        /**
         * Maps a notification state to the observed user action for telemetry.
         *
         * The ongoing-call notification's End intent carries the call metadata,
         * so a user End action with a call id is observable; without it there is
         * no call identity to record.
         */
        internal fun actionFor(notificationStateValue: Int,
            callId: java.util.UUID?): com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action? =
            when (notificationStateValue) {
                CallNotificationService.Companion.NotificationState.ANSWER.ordinal ->
                    com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.ANSWER
                CallNotificationService.Companion.NotificationState.REJECT.ordinal ->
                    com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.REJECT
                CallNotificationService.Companion.NotificationState.CANCEL.ordinal ->
                    com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.END.takeIf { callId != null }
                else -> null
            }
    }
}
