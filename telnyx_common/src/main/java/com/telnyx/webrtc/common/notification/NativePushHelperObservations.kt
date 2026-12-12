package com.telnyx.webrtc.common.notification

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation

/**
 * Extra key that links a cleanup delivery's observations back to the incoming_call
 * push that first presented the call, so missed/answered-elsewhere deliveries can be
 * correlated with the incoming push by id instead of by payload.
 */
internal const val EXTRA_KEY_INCOMING_PUSH_ID = "incoming_push_id"

/**
 * Builds (or merges into) the `extra` object carrying the incoming push correlation.
 * Existing extra keys are preserved; a malformed or absent extra starts a new object.
 */
internal fun extraWithIncomingPushId(existing: String?, incomingPushId: String?): String? {
    incomingPushId ?: return existing
    val extra = existing?.let { parsed ->
        runCatching { Gson().fromJson(parsed, JsonObject::class.java) }.getOrNull()
    } ?: JsonObject()
    extra.addProperty(EXTRA_KEY_INCOMING_PUSH_ID, incomingPushId)
    return extra.toString()
}

/**
 * SDK-owned typed native-push facts observed by this helper. Every value here comes
 * from a boundary the helper actually observed: the FCM service callback, the
 * notification presentation API, the notification action receiver, and the removal
 * requests it issues. Nothing is invented: no swipe dismissal, no fullscreen-launch
 * click, no OS observers beyond the callbacks the helper already runs.
 */
internal object NativePushHelperObservations {

    /**
     * Declared coverage for a helper-owned surface. Dismissal stays unset: no dismissal
     * callback is wired, and an ordinary cancel is never a dismissal observation.
     */
    fun coverage(surface: String): CallReportV2NativePushObservation.CallNotification =
        CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_CONFIGURED,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            surface = surface,
            uiOwner = CallReportV2NativePushObservation.UI_OWNER_TELNYX_COMMON,
            instrumentation = CallReportV2NativePushObservation.Instrumentation(
                receipt = CallReportV2NativePushObservation.INSTRUMENTED,
                presentation = CallReportV2NativePushObservation.INSTRUMENTED,
                actions = CallReportV2NativePushObservation.INSTRUMENTED))

    /** A genuine FCM callback handed the payload over; stage received is only ever reported here. */
    fun receipt(pushId: String, channel: String, messageKind: String?,
        providerMessageId: String?, incomingPushId: String? = null): CallReportV2NativePushObservation.PushNotification =
        CallReportV2NativePushObservation.PushNotification(
            stage = CallReportV2NativePushObservation.STAGE_RECEIVED,
            source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            push = CallReportV2NativePushObservation.Push(
                pushId = pushId,
                providerMessageId = providerMessageId,
                provider = "fcm",
                channel = channel,
                messageKind = messageKind),
            extraJson = extraWithIncomingPushId(null, incomingPushId))

    /** The cleanup flow asked the platform to remove the incoming call notification. */
    fun cleanupRemoval(pushId: String, messageKind: String,
        incomingPushId: String? = null): CallReportV2NativePushObservation.CallNotification =
        CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_REMOVAL_REQUESTED,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            push = CallReportV2NativePushObservation.Push(
                pushId = pushId,
                messageKind = messageKind),
            reason = messageKind,
            extraJson = extraWithIncomingPushId(null, incomingPushId))

    /** A real FCM token was observed as available; the token value is never recorded. */
    fun tokenAvailable(): CallReportV2NativePushObservation.PushRegistration =
        CallReportV2NativePushObservation.PushRegistration(
            state = CallReportV2NativePushObservation.REGISTRATION_TOKEN_AVAILABLE,
            source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK,
            provider = "fcm")

    /** The integration observed no usable token; not a claim about the provider's answer. */
    fun tokenUnavailable(): CallReportV2NativePushObservation.PushRegistration =
        CallReportV2NativePushObservation.PushRegistration(
            state = CallReportV2NativePushObservation.REGISTRATION_TOKEN_UNAVAILABLE,
            source = CallReportV2NativePushObservation.SOURCE_SDK_ENTRY,
            provider = "fcm",
            reason = "integration_observed_no_usable_token")

    /** Application-scope onDeletedMessages: no push context, no IDs, no counts. */
    fun fcmDeleted(): CallReportV2NativePushObservation.PushDiagnostic =
        CallReportV2NativePushObservation.PushDiagnostic(
            kind = CallReportV2NativePushObservation.DIAGNOSTIC_FCM_MESSAGES_DELETED,
            source = CallReportV2NativePushObservation.SOURCE_FCM_CALLBACK)

    fun presentationRequested(surface: String, pushId: String?,
        messageKind: String?): CallReportV2NativePushObservation.CallNotification =
        CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_REQUESTED,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            surface = surface,
            uiOwner = CallReportV2NativePushObservation.UI_OWNER_TELNYX_COMMON,
            push = pushId?.let { id ->
                CallReportV2NativePushObservation.Push(
                    pushId = id,
                    provider = "fcm",
                    messageKind = messageKind)
            })

    fun presentationResult(surface: String, outcome: String, reason: String?, durationMs: Double?,
        pushId: String?, messageKind: String?): CallReportV2NativePushObservation.CallNotification =
        CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_PRESENTATION_RESULT,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            surface = surface,
            uiOwner = CallReportV2NativePushObservation.UI_OWNER_TELNYX_COMMON,
            push = pushId?.let { id ->
                CallReportV2NativePushObservation.Push(
                    pushId = id,
                    provider = "fcm",
                    messageKind = messageKind)
            },
            outcome = outcome,
            reason = reason,
            durationMs = durationMs)

    /**
     * The removal request only; the prompting cause is reported, never a call outcome.
     * The push correlation travels when the helper minted one for the delivery that
     * presented the notification, so the removal joins the same push's observations.
     */
    fun removalRequested(reason: String?, pushId: String? = null): CallReportV2NativePushObservation.CallNotification =
        CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_REMOVAL_REQUESTED,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            reason = reason,
            push = pushId?.let { id ->
                CallReportV2NativePushObservation.Push(
                    pushId = id,
                    provider = "fcm")
            })

    /**
     * A real notification action callback on a helper-owned surface. The action is what
     * the receiver actually observed; it is never promoted to a click or to a call_action.
     * Surface and push correlation travel only when the notification carried them.
     */
    fun action(action: String, actionId: String, pushId: String? = null,
        surface: String? = null): CallReportV2NativePushObservation.CallNotification =
        CallReportV2NativePushObservation.CallNotification(
            stage = CallReportV2NativePushObservation.STAGE_ACTION,
            source = CallReportV2NativePushObservation.SOURCE_NOTIFICATION_API,
            surface = surface,
            uiOwner = CallReportV2NativePushObservation.UI_OWNER_TELNYX_COMMON,
            action = action,
            actionId = actionId,
            push = pushId?.let { id ->
                CallReportV2NativePushObservation.Push(
                    pushId = id,
                    provider = "fcm")
            })
}
