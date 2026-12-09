/*
 * Copyright © 2021 Telnyx LLC. All rights reserved.
 */

package com.telnyx.webrtc.common.notification

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.getSystemService
import com.telnyx.webrtc.common.R
import com.telnyx.webrtc.common.TelnyxCommon
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation
import timber.log.Timber

/**
 * Service for handling call notifications using the modern CallStyle API
 */
class CallNotificationService @RequiresApi(Build.VERSION_CODES.O) constructor(
    private val context: Context,
    private val notificationReceiverClass: Class<*>
) {

    companion object {
        const val CHANNEL_ID = "telnyx_call_notification_channel"
        const val CHANNEL_ONGOING_ID = "telnyx_call_ongoing_channel"
        const val NOTIFICATION_ID = 1234
        const val NOTIFICATION_ACTION = "NOTIFICATION_ACTION"
        const val NOTIFICATION_PUSH_ID = "NOTIFICATION_PUSH_ID"
        const val NOTIFICATION_SURFACE = "NOTIFICATION_SURFACE"

        enum class NotificationState(val value: Int) {
            ANSWER(0),
            REJECT(1),
            CANCEL(2);
        }

        /**
         * Cancel notification and dismiss from system UI. Call sites that can report
         * the removal themselves call this after recording; no removal is inferred here.
         */
        fun cancelNotification(context: Context) {
            context.getSystemService<NotificationManager>()?.cancel(NOTIFICATION_ID)
        }

        /**
         * Replaces the foreground service's ongoing-call notification with a silent
         * "call ended" one for the bounded window in which the service stays up so the
         * Call Report V2 records can flush (t057). The channel is importance-low and the
         * notification is silent: no new prompt, no sound, no vibration.
         */
        internal fun notifyCallEnding(context: Context) {
            runCatching {
                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID,
                    createCallEndingNotification(context))
            }.onFailure { Timber.e(it, "Failed to update the call notification to the ending state") }
        }

        /**
         * Posts the ongoing-call notification directly. Used when the service is already
         * running and a new call became current: the stale "call ended" state left by a
         * deferred stop is replaced immediately.
         */
        internal fun notifyOngoingCall(context: Context, txPushMetaData: PushMetaData) {
            runCatching {
                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID,
                    createOngoingCallNotificationFor(context, txPushMetaData,
                        CallNotificationReceiver::class.java))
            }.onFailure { Timber.e(it, "Failed to refresh the ongoing call notification") }
        }

        /** Silent "call ended" replacement used while the deferred stop flushes Call Report V2. */
        internal fun createCallEndingNotification(context: Context): Notification =
            NotificationCompat.Builder(context, CHANNEL_ONGOING_ID)
                .setSmallIcon(R.drawable.ic_stat_contact_phone)
                .setContentTitle("Call ended")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .build()

        /**
         * Builds the ongoing-call notification without an instance. The full-screen intent
         * falls back to the launcher activity when the host activity class is unknown; the
         * hang-up broadcast targets the receiver the helper was constructed with.
         */
        internal fun createOngoingCallNotificationFor(context: Context, txPushMetaData: PushMetaData,
            notificationReceiverClass: Class<*>): Notification {
            // Get the target activity class
            val targetActivityClass = try {
                val activityClassName = activityClassNameFor(context)
                if (activityClassName.isNotEmpty()) Class.forName(activityClassName) else null
            } catch (e: ClassNotFoundException) {
                Timber.e(e, "Failed to get target activity class")
                null
            }

            // Intent for full screen activity
            val fullScreenIntent = if (targetActivityClass != null) {
                Intent(context, targetActivityClass).apply {
                    flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                }
            } else {
                // Fallback to a generic launcher intent if we can't get the specific activity
                Intent().apply {
                    action = Intent.ACTION_MAIN
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }
            }

            val fullScreenPendingIntent = PendingIntent.getActivity(
                context, 0, fullScreenIntent, PendingIntent.FLAG_MUTABLE
            )

            // End call intent
            val endCallIntent = Intent(context, CallNotificationReceiver::class.java)
            endCallIntent.putExtra(NOTIFICATION_ACTION, NotificationState.CANCEL.ordinal)
            endCallIntent.putExtra(NOTIFICATION_SURFACE,
                CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE)
            endCallIntent.putExtra(
                MyFirebaseMessagingService.TX_PUSH_METADATA,
                txPushMetaData.toJson()
            )
            val endCallPendingIntent = PendingIntent.getBroadcast(
                context,
                MyFirebaseMessagingService.END_CALL_REQUEST_CODE,
                endCallIntent,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            // Create caller person
            val caller = Person.Builder()
                .setName(txPushMetaData.callerName)
                .setImportant(true)
                .build()

            // Build notification
            return NotificationCompat.Builder(context, CHANNEL_ONGOING_ID)
                .setSmallIcon(R.drawable.ic_stat_contact_phone)
                .setFullScreenIntent(fullScreenPendingIntent, false)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setStyle(
                    NotificationCompat.CallStyle.forOngoingCall(
                        caller,
                        endCallPendingIntent
                    )
                )
                .build()
        }

        /** The host activity class name from the LegacyCallNotificationService metadata, or "". */
        private fun activityClassNameFor(context: Context): String =
            try {
                context.packageManager.getServiceInfo(
                    ComponentName(context, LegacyCallNotificationService::class.java),
                    PackageManager.GET_META_DATA
                ).metaData?.getString("activity_class_name") ?: ""
            } catch (e: PackageManager.NameNotFoundException) {
                Timber.e(e, "Failed to get target activity class")
                ""
            }

        /**
         * One presentation observation at the real notify() boundary. The occurrence time
         * the caller observed is carried through unchanged so a buffered observation keeps
         * the time it happened, never the time it was flushed.
         */
        internal fun recordPresentationRequested(surface: String, pushId: String?,
            messageKind: String?, occurredAtEpochMs: Long?) {
            record(NativePushHelperObservations.presentationRequested(surface, pushId, messageKind),
                occurredAtEpochMs)
        }

        internal fun recordPresentationResult(surface: String, outcome: String?, reason: String?,
            durationMs: Double?, pushId: String?, messageKind: String?, occurredAtEpochMs: Long?) {
            val confirmed = outcome ?: return
            record(NativePushHelperObservations.presentationResult(surface, confirmed, reason,
                durationMs, pushId, messageKind), occurredAtEpochMs)
        }

        private fun record(observation: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation,
            occurredAtEpochMs: Long?) {
            runCatching {
                TelnyxCommon.getInstance().recordV2NativePushObservation(observation,
                    occurrenceEpochMs = occurredAtEpochMs)
            }
        }

        /**
         * The removal is requested at the cancel boundary; that moment is the occurrence
         * and is carried through so buffering never rewrites when it happened.
         */
        internal fun recordRemovalObservation(reason: String?) {
            runCatching {
                TelnyxCommon.getInstance().recordV2NativePushObservation(
                    NativePushHelperObservations.removalRequested(reason),
                    occurrenceEpochMs = System.currentTimeMillis())
            }
        }
    }

    /**
     * Declared coverage for the surfaces this helper owns. Issued once per process,
     * only through an attached owner; without one nothing is declared. Dismissal is
     * left unset because no dismissal callback is wired: an ordinary cancel is a
     * removal request, never a user dismissal observation.
     */
    private val declaredSurfaces = mutableSetOf<String>()

    /** Surface and the notification the platform will present. */
    private data class IncomingPresentation(val notification: Notification, val surface: String)

    private fun recordConfigured(surface: String) {
        val shouldRecord = synchronized(declaredSurfaces) { declaredSurfaces.add(surface) }
        if (!shouldRecord) return
        runCatching {
            TelnyxCommon.getInstance().recordV2NativePushObservation(
                NativePushHelperObservations.coverage(surface))
        }
    }

    private val notificationManager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        createNotificationChannels()
        recordConfigured(CallReportV2NativePushObservation.SURFACE_ANDROID_NOTIFICATION)
        recordConfigured(CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannels() {
        val managerCompat = NotificationManagerCompat.from(context)

        // Create incoming call channel
        val incomingCallChannel = NotificationChannel(
            CHANNEL_ID,
            "Incoming Call Notifications",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setLegacyStreamType(AudioManager.STREAM_RING)
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .build()
            )
            enableLights(true)
            enableVibration(true)
        }

        // Create ongoing call channel
        val ongoingCallChannel = NotificationChannel(
            CHANNEL_ONGOING_ID,
            "Ongoing Call Notifications",
            NotificationManager.IMPORTANCE_LOW
        )

        managerCompat.createNotificationChannels(listOf(incomingCallChannel, ongoingCallChannel))
    }

    /**
     * Show incoming call notification. The request and its API result are observed at
     * the real notify() boundary; a failed result is reported and the original error
     * keeps propagating so telemetry never changes existing behavior.
     */
    @JvmOverloads
    fun showIncomingCallNotification(txPushMetaData: PushMetaData, pushId: String? = null,
        occurredAtEpochMs: Long? = null) {
        Timber.d("Showing incoming call notification: ${txPushMetaData.toJson()}")
        val presentation = try {
            createIncomingCallNotification(txPushMetaData, pushId)
        } catch (failure: Exception) {
            // A broken activity class or missing metadata must never crash the FCM
            // callback; fall back to a plain notification so the push still surfaces.
            Timber.e(failure, "Falling back to basic incoming call notification")
            IncomingPresentation(basicIncomingCallNotification(txPushMetaData),
                CallReportV2NativePushObservation.SURFACE_ANDROID_NOTIFICATION)
        }
        presentNotification(presentation.notification, presentation.surface, pushId,
            CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL, occurredAtEpochMs = null)
    }

    private fun presentNotification(notification: Notification, surface: String, pushId: String?,
        messageKind: String?, occurredAtEpochMs: Long?) {
        val beganAtMs = android.os.SystemClock.elapsedRealtime()
        val requestedAtEpochMs = System.currentTimeMillis()
        recordPresentationRequested(surface, pushId = pushId, messageKind = messageKind,
            occurredAtEpochMs = occurredAtEpochMs ?: requestedAtEpochMs)
        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (failure: Exception) {
            recordPresentationResult(surface, outcome = CallReportV2NativePushObservation.OUTCOME_FAILED,
                reason = failure.javaClass.simpleName,
                durationMs = (android.os.SystemClock.elapsedRealtime() - beganAtMs).coerceAtLeast(0).toDouble(),
                pushId = pushId, messageKind = messageKind, occurredAtEpochMs = null)
            throw failure
        }
        recordPresentationResult(surface, outcome = CallReportV2NativePushObservation.OUTCOME_SUCCEEDED,
            reason = null,
            durationMs = (android.os.SystemClock.elapsedRealtime() - beganAtMs).coerceAtLeast(0).toDouble(),
            pushId = pushId, messageKind = messageKind, occurredAtEpochMs = System.currentTimeMillis())
    }

    private fun basicIncomingCallNotification(txPushMetaData: PushMetaData): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_contact_phone)
            .setContentTitle("Incoming Call : ${txPushMetaData.callerName}")
            .setContentText("Incoming call from: ${txPushMetaData.callerNumber} ")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

    /**
     * Show ongoing call notification. Presentation request and API result are observed
     * at the real notify() boundary; failures keep their original propagation.
     */
    fun showOngoingCallNotification(txPushMetaData: PushMetaData) {
        Timber.d("Showing ongoing call notification: ${txPushMetaData.toJson()}")
        presentNotification(createOngoingCallNotification(txPushMetaData),
            CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE,
            pushId = null, messageKind = null, occurredAtEpochMs = null)
    }

    /**
     * Cancel notification. The removal is the request only; no outcome or dismissal
     * is inferred from it.
     */
    fun cancelNotification() {
        recordRemovalObservation(reason = null)
        notificationManager.cancel(NOTIFICATION_ID)
    }

    private fun createIncomingCallNotification(txPushMetaData: PushMetaData, pushId: String?): IncomingPresentation {
        val targetActivityClass = Class.forName(getActivityClassName())
        // One push delivery, one push_id: the helper correlation travels inside the
        // forwarded metadata so the SDK reuses it instead of minting its own.
        val forwardedMetadata = txPushMetaData.copy(telemetryPushId = pushId)

        // Intent for full screen activity
        val fullScreenIntent = Intent(context, targetActivityClass).apply {
            action = Intent.ACTION_VIEW
            putExtra(MyFirebaseMessagingService.EXT_KEY_DO_ACTION, MyFirebaseMessagingService.ACT_OPEN_TO_REPLY)
            putExtra(MyFirebaseMessagingService.TX_PUSH_METADATA, forwardedMetadata.toJson())
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context, MyFirebaseMessagingService.OPEN_TO_REPLY_REQUEST_CODE, fullScreenIntent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // The surface is decided here so the action taps can report what was actually used.
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val keyguardLocked = keyguardManager.isKeyguardLocked
        val surface = if (keyguardLocked) {
            CallReportV2NativePushObservation.SURFACE_ANDROID_NOTIFICATION
        } else {
            CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE
        }

        // Answer call intent - the tap is observed by the host activity, which records it
        // through TelnyxCommon.recordNotificationAnswerTap with its real occurrence time.
        val answerResultIntent = Intent(context, targetActivityClass).apply {
            action = Intent.ACTION_VIEW
            putExtra(MyFirebaseMessagingService.EXT_KEY_DO_ACTION, MyFirebaseMessagingService.ACT_ANSWER_CALL)
            putExtra(MyFirebaseMessagingService.TX_PUSH_METADATA, forwardedMetadata.toJson())
            putExtra(NOTIFICATION_PUSH_ID, pushId)
            putExtra(NOTIFICATION_SURFACE, surface)
        }
        val answerPendingIntent = PendingIntent.getActivity(
            context, MyFirebaseMessagingService.ANSWER_REQUEST_CODE, answerResultIntent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Reject call intent - use broadcast receiver instead of opening main activity
        val rejectResultIntent = Intent(context, notificationReceiverClass).apply {
            putExtra(NOTIFICATION_ACTION, NotificationState.REJECT.ordinal)
            putExtra(MyFirebaseMessagingService.TX_PUSH_METADATA, forwardedMetadata.toJson())
            putExtra(NOTIFICATION_PUSH_ID, pushId)
            putExtra(NOTIFICATION_SURFACE, surface)
        }
        val rejectPendingIntent = PendingIntent.getBroadcast(
            context, MyFirebaseMessagingService.REJECT_REQUEST_CODE, rejectResultIntent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // Create caller person
        val caller = Person.Builder()
            .setName(txPushMetaData.callerName)
            .setImportant(true)
            .build()

        if (keyguardLocked) {
            // The screen is locked—build a notification without a full-screen intent.
            return IncomingPresentation(NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_contact_phone)
                .setContentTitle("Incoming Call : ${txPushMetaData.callerName}")
                .setContentText("Incoming call from: ${txPushMetaData.callerNumber} ")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setContentIntent(fullScreenPendingIntent)
                .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                .addAction(
                    R.drawable.ic_call_white,
                    MyFirebaseMessagingService.ACT_ANSWER_CALL, answerPendingIntent
                )
                .addAction(
                    R.drawable.ic_call_end_white,
                    MyFirebaseMessagingService.ACT_REJECT_CALL, rejectPendingIntent
                )
                .setOngoing(true)
                .setAutoCancel(false)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build(),
                CallReportV2NativePushObservation.SURFACE_ANDROID_NOTIFICATION)
        } else {
            // The screen is unlocked. Build a call style notification with a full-screen intent.
            return IncomingPresentation(NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_contact_phone)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setStyle(
                    NotificationCompat.CallStyle.forIncomingCall(
                        caller,
                        rejectPendingIntent,
                        answerPendingIntent
                    )
                )
                .setFullScreenIntent(fullScreenPendingIntent, true)
                .build(),
                CallReportV2NativePushObservation.SURFACE_ANDROID_CALLSTYLE)
        }
    }

    /**
     * Create an ongoing call notification
     * This is used by the CallForegroundService to show a persistent notification
     * during active calls when the app is minimized
     */
    fun createOngoingCallNotification(txPushMetaData: PushMetaData): Notification =
        createOngoingCallNotificationFor(context, txPushMetaData, notificationReceiverClass)

    private fun getActivityClassName(): String = activityClassNameFor(context)
}