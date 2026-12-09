/*
 * Copyright © 2021 Telnyx LLC. All rights reserved.
 */

package com.telnyx.webrtc.common.notification

import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent
import timber.log.Timber
import java.util.Locale
import java.util.UUID


/**
 * Result of classifying an FCM data payload into a push receipt.
 *
 * The parser is intentionally free of Android framework types so the receipt
 * decision stays unit-testable; only [PushReceipt.Unrecognized] reaches the
 * legacy notification fallback.
 */
internal sealed class PushReceipt {
    /** A cleanup push such as missed-call or answered-elsewhere; [kind] says which. */
    data class Cleanup(val kind: CallReportV2PushEvent.MessageKind, val callId: UUID?) : PushReceipt()

    /** A push carrying call metadata for an incoming call; [callId] is null unless it parses. */
    data class Incoming(val metadata: PushMetaData, val callId: UUID?) : PushReceipt()

    /** No recognizable message; the legacy notification path handles it. */
    object Unrecognized : PushReceipt()
}

/**
 * Parses an FCM data payload without assuming any key is present, so a push that is
 * missing `metadata` or `message` can never throw out of the FCM callback.
 */
internal object PushReceiptParser {
    fun parse(data: Map<String, String>): PushReceipt = parseKind(data[MESSAGE_KEY])?.let { kind ->
        PushReceipt.Cleanup(kind, callIdFromMetadata(data[METADATA_KEY]))
    } ?: parseIncoming(data)

    private fun parseKind(message: String?): CallReportV2PushEvent.MessageKind? = when (message) {
        MISSED_CALL -> CallReportV2PushEvent.MessageKind.MISSED_CALL
        ANSWERED_ELSEWHERE -> CallReportV2PushEvent.MessageKind.ANSWERED_ELSEWHERE
        else -> null
    }

    private fun parseIncoming(data: Map<String, String>): PushReceipt {
        val metadata = decodeMetadata(data[METADATA_KEY]) ?: return PushReceipt.Unrecognized
        return PushReceipt.Incoming(metadata, callIdFromMetadata(data[METADATA_KEY]))
    }

    private fun decodeMetadata(metadataJson: String?): PushMetaData? {
        val metadata = metadataJson ?: return null
        return try {
            Gson().fromJson(metadata, PushMetaData::class.java)
        } catch (_: JsonSyntaxException) {
            null
        }
    }

    /** Returns the call id only when the metadata is a JSON object carrying a valid UUID call id. */
    fun callIdFromMetadata(metadataJson: String?): UUID? {
        val metadata = decodeMetadata(metadataJson) ?: return null
        return metadata.callId?.let { value -> runCatching { UUID.fromString(value) }.getOrNull() }
    }

    private const val MESSAGE_KEY = "message"
    private const val METADATA_KEY = "metadata"
    const val MISSED_CALL = "Missed call!"
    const val ANSWERED_ELSEWHERE = "Answered Elsewhere"
}

class MyFirebaseMessagingService : FirebaseMessagingService() {

    private var callNotificationService: CallNotificationService? = null

    /** Maps incoming-call pushes to their push_id so cleanup pushes can reference them. */
    private val incomingPushIdStore: IncomingPushIdStore by lazy { IncomingPushIdStore.from(this) }

    /**
     * Called when message is received.
     *
     * @param remoteMessage Object representing the message received from Firebase Cloud Messaging.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val receiptEpochMs = System.currentTimeMillis()
        val receiptMonotonicMs = android.os.SystemClock.elapsedRealtime()
        Timber.d("Firebase message received")
        Timber.d("Message Received From Firebase Priority: ${remoteMessage.priority}")
        Timber.d("Message Received From Firebase: ${remoteMessage.originalPriority}")

        // Integration-created correlation for this one locally-forwarded input. It links
        // the observations this helper produced from one FCM callback and is never a
        // provider delivery proof; the SDK mints its own correlation for its own chain.
        val pushId = UUID.randomUUID().toString()
        val channel = if (remoteMessage.notification != null) CHANNEL_FCM_NOTIFICATION else CHANNEL_FCM_DATA

        when (val receipt = PushReceiptParser.parse(remoteMessage.data)) {
            is PushReceipt.Cleanup -> {
                Timber.d("Call notification cleanup message received: ${receipt.kind.name.lowercase(Locale.ROOT)}")
                val incomingPushId = receipt.callId?.let { incomingPushIdStore.lookup(it, receiptEpochMs) }
                recordPushReceipt(pushId, channel, receipt.callId, receipt.kind, remoteMessage.messageId,
                    receiptEpochMs, receiptMonotonicMs, incomingPushId)
                dismissIncomingCallNotification(pushId, receipt.kind, incomingPushId)
                runCatching { com.telnyx.webrtc.common.TelnyxCommon.getInstance().finishCleanupPushCall(receipt.callId) }
            }
            is PushReceipt.Incoming -> {
                receipt.callId?.let { incomingPushIdStore.remember(it, pushId, receiptEpochMs) }
                recordPushReceipt(pushId, channel, receipt.callId, messageKind = null, deliveryId = remoteMessage.messageId,
                    receiptEpochMs = receiptEpochMs, receiptMonotonicMs = receiptMonotonicMs)
                // Initialize CallNotificationService if needed
                if (callNotificationService == null) {
                    callNotificationService = CallNotificationService(this, CallNotificationReceiver::class.java)
                }
                callNotificationService?.showIncomingCallNotification(receipt.metadata, pushId, receiptEpochMs)
            }
            PushReceipt.Unrecognized -> {
                Timber.d("Push data did not contain a known message or valid call metadata; using legacy notification")
                startLegacyServiceWith(remoteMessage.data[METADATA_DATA_KEY])
            }
        }
    }

    private fun recordPushReceipt(pushId: String, channel: String, callId: UUID?,
        messageKind: CallReportV2PushEvent.MessageKind?,
        deliveryId: String?, receiptEpochMs: Long, receiptMonotonicMs: Long,
        incomingPushId: String? = null) {
        callId ?: return
        runCatching {
            com.telnyx.webrtc.common.TelnyxCommon.getInstance().recordV2NativePushObservation(
                NativePushHelperObservations.receipt(pushId, channel,
                    messageKind?.name?.lowercase(Locale.ROOT)
                        ?: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.MESSAGE_KIND_INCOMING_CALL,
                    deliveryId, incomingPushId),
                occurrenceEpochMs = receiptEpochMs,
                legacy = CallReportV2PushEvent(
                    CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                    messageKind = messageKind,
                    originId = CallReportV2PushEvent.originFor(
                        CallReportV2PushEvent.Fact.PUSH_RECEIVED, callId,
                        deliveryId = deliveryId, messageKind = messageKind),
                    observedAtEpochMs = receiptEpochMs, observedAtMonotonicMs = receiptMonotonicMs))
        }.onFailure { Timber.e(it, "Failed to record push receipt telemetry") }
    }

    /**
     * The application-scope onDeletedMessages callback. It carries no affected message
     * IDs and no counts, so the payload carries no push context and no loss attribution;
     * nothing here can mark an affected call.
     */
    override fun onDeletedMessages() {
        super.onDeletedMessages()
        runCatching {
            com.telnyx.webrtc.common.TelnyxCommon.getInstance().recordV2NativePushObservation(
                NativePushHelperObservations.fcmDeleted(),
                occurrenceEpochMs = System.currentTimeMillis())
        }.onFailure { Timber.e(it, "Failed to record FCM deletion diagnostic") }
    }

    /**
     * A real FCM token was observed as available to this integration. Token values are
     * never recorded; the state alone is the observation.
     */
    private fun recordTokenAvailable(occurredAtEpochMs: Long) {
        runCatching {
            com.telnyx.webrtc.common.TelnyxCommon.getInstance().recordV2NativePushObservation(
                NativePushHelperObservations.tokenAvailable(),
                occurrenceEpochMs = occurredAtEpochMs)
        }.onFailure { Timber.e(it, "Failed to record push registration telemetry") }
    }

    /**
     * The cleanup flow asked the platform to remove the incoming call notification.
     * This is the request only; the prompting cleanup kind is reported, never re-read
     * as a call outcome.
     */
    private fun dismissIncomingCallNotification(pushId: String, kind: CallReportV2PushEvent.MessageKind,
        incomingPushId: String?) {
        val removalEpochMs = System.currentTimeMillis()
        runCatching {
            com.telnyx.webrtc.common.TelnyxCommon.getInstance().recordV2NativePushObservation(
                NativePushHelperObservations.cleanupRemoval(pushId, kind.name.lowercase(Locale.ROOT),
                    incomingPushId),
                occurrenceEpochMs = removalEpochMs)
        }.onFailure { Timber.e(it, "Failed to record notification removal telemetry") }

        CallNotificationService.cancelNotification(this)

        val serviceIntent = Intent(this, LegacyCallNotificationService::class.java).apply {
            putExtra("action", LegacyCallNotificationService.STOP_ACTION)
            action = LegacyCallNotificationService.STOP_ACTION
        }
        stopService(serviceIntent)
    }

    private fun startLegacyServiceWith(metadata: String?) {
        val serviceIntent = Intent(this, LegacyCallNotificationService::class.java).apply {
            putExtra(METADATA_DATA_KEY, metadata)
        }
        startMessagingService(serviceIntent)
    }

    /**
     * Called if InstanceID token is updated. This may occur if the security of
     * the previous token had been compromised. Note that this is called when the InstanceID token
     * is initially generated so this is where you would retrieve the token.
     */
    override fun onNewToken(token: String) {
        recordTokenAvailable(System.currentTimeMillis())
        sendRegistrationToServer(token)
    }

    /**
     * Persist token to third-party servers.
     *
     * @param token The new token.
     */
    private fun sendRegistrationToServer(token: String) {
        Timber.d("Firebase registration token updated")
    }

    private fun startMessagingService(serviceIntent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    companion object {
        private const val METADATA_DATA_KEY = "metadata"

        const val CHANNEL_FCM_DATA = "fcm_data"
        const val CHANNEL_FCM_NOTIFICATION = "fcm_notification"

        const val ANSWER_REQUEST_CODE = 0
        const val REJECT_REQUEST_CODE = 1
        const val OPEN_TO_REPLY_REQUEST_CODE = 2
        const val END_CALL_REQUEST_CODE = 1202

        const val TX_PUSH_METADATA = "tx_push_metadata"

        const val EXT_KEY_DO_ACTION = "ext_key_do_action"
        const val ACT_ANSWER_CALL = "answer"
        const val ACT_REJECT_CALL = "reject"
        const val ACT_OPEN_TO_REPLY = "open_to_reply"
    }
}
