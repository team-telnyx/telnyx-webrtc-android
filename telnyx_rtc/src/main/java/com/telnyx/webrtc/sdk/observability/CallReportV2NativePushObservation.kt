package com.telnyx.webrtc.sdk.observability

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * SDK-owned typed facts for the six native-push telemetry families:
 * push_notification, call_notification, push_attachment, call_action,
 * push_registration and push_diagnostic.
 *
 * These types are owned by this SDK, not by the shared observability contract:
 * they carry only primitives and stay stable across reporting-runtime upgrades,
 * including reporting runtimes without the shared typed decoders, where each
 * observation is explicitly reported as such instead of being faked.
 *
 * Field names mirror the pinned native-push payload vocabulary, and domains are
 * open strings: a future surface, stage or owner value is valid data and travels
 * unmodified. Unset optional fields mean "not observed": an absent
 * [PushAttachment.durationMs] is unknown, never zero, and an explicit zero or
 * false that was really observed is preserved.
 *
 * [extraJson] carries only safe, unmodeled facts as a JSON object string. It must
 * never hold raw push payloads, tokens, credentials or caller PII, and it is parsed
 * as an object only at the reporting boundary, preserving nested objects, arrays,
 * booleans, numbers and nulls exactly as observed.
 */
sealed class CallReportV2NativePushObservation {

    /** Correlation for one push delivery across the observations it produces. */
    data class Push(
        val pushId: String? = null,
        val providerMessageId: String? = null,
        val provider: String? = null,
        val channel: String? = null,
        val messageKind: String? = null
    )

    /** Declared instrumentation coverage per notification observation point. */
    data class Instrumentation(
        val receipt: String? = null,
        val presentation: String? = null,
        val actions: String? = null,
        val dismissal: String? = null
    )

    /** What happened to a push notification payload itself. */
    data class PushNotification(
        val stage: String,
        val source: String,
        val push: Push? = null,
        val outcome: String? = null,
        val reason: String? = null,
        val durationMs: Double? = null,
        val appState: String? = null,
        val observationId: String? = null,
        val extraJson: String? = null
    ) : CallReportV2NativePushObservation()

    /** How a call notification was presented, and what came of it. */
    data class CallNotification(
        val stage: String,
        val source: String,
        val push: Push? = null,
        val surface: String? = null,
        val uiOwner: String? = null,
        val customUi: Boolean? = null,
        val action: String? = null,
        val actionId: String? = null,
        val outcome: String? = null,
        val reason: String? = null,
        val durationMs: Double? = null,
        val instrumentation: Instrumentation? = null,
        val observationId: String? = null,
        val extraJson: String? = null
    ) : CallReportV2NativePushObservation()

    /** Whether the SDK attached a call from the push, and the actual signaling invite matched. */
    data class PushAttachment(
        val stage: String,
        val source: String,
        val push: Push? = null,
        val outcome: String? = null,
        val reason: String? = null,
        val durationMs: Double? = null,
        val errorCode: String? = null,
        val attemptId: String? = null,
        val observationId: String? = null,
        val extraJson: String? = null
    ) : CallReportV2NativePushObservation()

    /** The requested answer/decline/end at the SDK boundary. An SDK action is a
     * SDK API request, never a notification UI gesture. */
    data class CallAction(
        val action: String,
        val source: String,
        val push: Push? = null,
        val interactionSource: String? = null,
        val observationId: String? = null,
        val extraJson: String? = null
    ) : CallReportV2NativePushObservation()

    /** Push credential and registration state as the SDK observes it. */
    data class PushRegistration(
        val state: String,
        val source: String,
        val provider: String? = null,
        val outcome: String? = null,
        val reason: String? = null,
        val errorCode: String? = null,
        val observationId: String? = null,
        val extraJson: String? = null
    ) : CallReportV2NativePushObservation()

    /** Platform-specific, deliberately scoped push diagnostics. */
    data class PushDiagnostic(
        val kind: String,
        val source: String,
        val outcome: String? = null,
        val reason: String? = null,
        val durationMs: Double? = null,
        val errorCode: String? = null,
        val action: String? = null,
        val push: Push? = null,
        val observationId: String? = null,
        val extraJson: String? = null
    ) : CallReportV2NativePushObservation()

    companion object {
        /** Observation sources: only [SOURCE_OS_CALLBACK] and [SOURCE_FCM_CALLBACK] may pair with
         * a "received" push_notification stage; SDK-forwarded boundaries report sdk_entry. */
        const val SOURCE_OS_CALLBACK = "os_callback"
        const val SOURCE_SDK_ENTRY = "sdk_entry"
        const val SOURCE_SDK_SIGNALING = "sdk_signaling"
        const val SOURCE_NOTIFICATION_API = "notification_api"
        const val SOURCE_HOST_UI = "host_ui"
        const val SOURCE_CALLKIT_API = "callkit_api"
        const val SOURCE_FCM_CALLBACK = "fcm_callback"

        /** Message kinds: what the integration believes the push is about. */
        internal const val PROVIDER_FCM = "fcm"
        internal const val CHANNEL_FCM_DATA = "fcm_data"
        const val MESSAGE_KIND_INCOMING_CALL = "incoming_call"
        const val MESSAGE_KIND_MISSED_CALL = "missed_call"
        const val MESSAGE_KIND_ANSWERED_ELSEWHERE = "answered_elsewhere"
        const val MESSAGE_KIND_UNKNOWN = "unknown"

        /** push_notification stages. */
        const val STAGE_RECEIVED = "received"
        const val STAGE_PROCESSING_STARTED = "processing_started"
        const val STAGE_PROCESSING_RESULT = "processing_result"

        /** call_notification stages. */
        const val STAGE_CONFIGURED = "configured"
        const val STAGE_PRESENTATION_REQUESTED = "presentation_requested"
        const val STAGE_PRESENTATION_RESULT = "presentation_result"
        const val STAGE_ACTION = "action"
        const val STAGE_DISMISSED = "dismissed"
        const val STAGE_REMOVAL_REQUESTED = "removal_requested"
        const val STAGE_CAPABILITIES_CHANGED = "capabilities_changed"

        /** push_attachment stages. */
        const val ATTACHMENT_STARTED = "started"
        const val ATTACHMENT_RESULT = "result"

        /** SDK call actions: the requested answer/decline/end. */
        const val CALL_ACTION_ANSWER = "answer"
        const val CALL_ACTION_DECLINE = "decline"
        const val CALL_ACTION_END = "end"

        /** call_action interaction sources: where the request came from. */
        const val INTERACTION_SDK_API = "sdk_api"
        const val INTERACTION_CALLKIT_BRIDGE = "callkit_bridge"
        const val INTERACTION_HOST_UI = "host_ui"
        const val INTERACTION_UNKNOWN = "unknown"

        /** push_registration states. */
        const val REGISTRATION_TOKEN_AVAILABLE = "token_available"
        const val REGISTRATION_TOKEN_UNAVAILABLE = "token_unavailable"
        const val REGISTRATION_CONFIGURED = "configured"
        const val REGISTRATION_DISABLED = "disabled"
        const val REGISTRATION_FAILED = "failed"

        /** push_diagnostic kinds. */
        const val DIAGNOSTIC_PUSHKIT_HANDLER_COMPLETED = "pushkit_handler_completed"
        const val DIAGNOSTIC_CALLKIT_ACTION_COMPLETED = "callkit_action_completed"
        const val DIAGNOSTIC_FCM_MESSAGES_DELETED = "fcm_messages_deleted"

        /** Instrumentation coverage values: declared capability, never runtime success. */
        const val INSTRUMENTED = "instrumented"
        const val HOST_REPORTED = "host_reported"
        const val UNAVAILABLE = "unavailable"
        const val INSTRUMENTATION_UNKNOWN = "unknown"

        /** Payload outcomes. */
        const val OUTCOME_ACCEPTED = "accepted"
        const val OUTCOME_REJECTED = "rejected"
        const val OUTCOME_IGNORED = "ignored"
        const val OUTCOME_SUCCEEDED = "succeeded"
        const val OUTCOME_FAILED = "failed"
        const val OUTCOME_CANCELLED = "cancelled"
        const val OUTCOME_SUPERSEDED = "superseded"
        const val OUTCOME_COMPLETED = "completed"
        const val OUTCOME_FULFILLED = "fulfilled"

        /** Notification surfaces and owners; both domains are open strings. */
        const val SURFACE_ANDROID_CALLSTYLE = "android_callstyle"
        const val SURFACE_ANDROID_NOTIFICATION = "android_notification"
        const val SURFACE_ANDROID_CUSTOM_UI = "android_custom_ui"
        const val SURFACE_IOS_CALLKIT = "ios_callkit"
        const val SURFACE_IOS_NOTIFICATION = "ios_notification"
        const val SURFACE_IOS_CUSTOM_UI = "ios_custom_ui"
        const val UI_OWNER_TELNYX_COMMON = "telnyx_common"
        const val UI_OWNER_HOST_APP = "host_app"
        const val UI_OWNER_SYSTEM_CALLKIT = "system_callkit"
    }

    /** Lifecycle scope at occurrence time, filled only when the observation did not carry one. */
    internal fun withFallbackAppState(value: String?): CallReportV2NativePushObservation = when {
        this is PushNotification && appState == null && value != null -> copy(appState = value)
        else -> this
    }

    /** The push context this observation carries, if any. */
    internal val pushContext: Push?
        get() = when (this) {
            is PushNotification -> push
            is CallNotification -> push
            is PushAttachment -> push
            is CallAction -> push
            is PushDiagnostic -> push
            is PushRegistration -> null
        }

    /**
     * The protobuf wire requires push_id, provider, channel and message_kind on every push
     * context (JSON accepts partial ones). A partial context made the frame fail encoding
     * after its sequence was allocated: the event was silently lost and the report showed a
     * gap. Fields this delivery already observed are reused via [known]; the remaining gaps
     * take the Android delivery facts (FCM data messages). A context without a push_id has no
     * correlation to complete and is dropped rather than invented.
     */
    internal fun withCompletedPush(known: Push?): CallReportV2NativePushObservation {
        val current = pushContext ?: return this
        val completed = completedPushContext(current, known)
        return if (completed == current) this else withPushContext(completed)
    }

    private fun withPushContext(completed: Push?): CallReportV2NativePushObservation = when (this) {
        is PushNotification -> copy(push = completed)
        is CallNotification -> copy(push = completed)
        is PushAttachment -> copy(push = completed)
        is CallAction -> copy(push = completed)
        is PushDiagnostic -> copy(push = completed)
        is PushRegistration -> this
    }

    private fun completedPushContext(current: Push, known: Push?): Push? {
        val id = current.pushId?.takeIf { it.isNotBlank() } ?: return null
        return Push(
            pushId = id,
            providerMessageId = current.providerMessageId ?: known?.providerMessageId,
            provider = current.provider?.takeIf { it.isNotBlank() } ?: known?.provider ?: PROVIDER_FCM,
            channel = current.channel?.takeIf { it.isNotBlank() } ?: known?.channel ?: CHANNEL_FCM_DATA,
            messageKind = current.messageKind?.takeIf { it.isNotBlank() } ?: known?.messageKind
                ?: MESSAGE_KIND_INCOMING_CALL)
    }

    /** The pinned family name for the payload, exactly as the shared contract expects it. */
    internal fun wireFamily(): String = when (this) {
        is PushNotification -> "push_notification"
        is CallNotification -> "call_notification"
        is PushAttachment -> "push_attachment"
        is CallAction -> "call_action"
        is PushRegistration -> "push_registration"
        is PushDiagnostic -> "push_diagnostic"
    }

    /**
     * Payload JSON with the exact pinned field names; the reporting factory decodes it
     * through the shared typed decoder, so the wire vocabulary stays in one place. The
     * observation identity is the caller's when present, otherwise a fresh one: each
     * observation is a real occurrence and no identity is reused across boundaries.
     */
    internal fun wirePayload(fresh: () -> String): JsonObject = when (this) {
        is PushNotification -> pushNotificationPayload(fresh)
        is CallNotification -> callNotificationPayload(fresh)
        is PushAttachment -> pushAttachmentPayload(fresh)
        is CallAction -> callActionPayload(fresh)
        is PushRegistration -> pushRegistrationPayload(fresh)
        is PushDiagnostic -> pushDiagnosticPayload(fresh)
    }

    private fun PushNotification.pushNotificationPayload(fresh: () -> String): JsonObject = buildJsonObject {
        put("stage", stage)
        put("observation_source", source)
        push?.let { put("push", it.wirePayload()) }
        outcome?.let { put("outcome", it) }
        reason?.let { put("reason", it) }
        durationMs?.let { put("duration_ms", it) }
        appState?.let { put("app_state", it) }
        put("observation_id", observationId ?: fresh())
        extraJson?.let { json -> put("extra", extraObject(json)) }
    }

    private fun CallNotification.callNotificationPayload(fresh: () -> String): JsonObject = buildJsonObject {
        put("stage", stage)
        put("observation_source", source)
        push?.let { put("push", it.wirePayload()) }
        surface?.let { put("surface", it) }
        uiOwner?.let { put("ui_owner", it) }
        customUi?.let { put("custom_ui", it) }
        action?.let { put("action", it) }
        actionId?.let { put("action_id", it) }
        outcome?.let { put("outcome", it) }
        reason?.let { put("reason", it) }
        durationMs?.let { put("duration_ms", it) }
        instrumentation?.let { put("instrumentation", instrumentationPayload(it)) }
        put("observation_id", observationId ?: fresh())
        extraJson?.let { json -> put("extra", extraObject(json)) }
    }

    private fun PushAttachment.pushAttachmentPayload(fresh: () -> String): JsonObject = buildJsonObject {
        put("stage", stage)
        put("observation_source", source)
        push?.let { put("push", it.wirePayload()) }
        outcome?.let { put("outcome", it) }
        reason?.let { put("reason", it) }
        durationMs?.let { put("duration_ms", it) }
        errorCode?.let { put("error_code", it) }
        attemptId?.let { put("attempt_id", it) }
        put("observation_id", observationId ?: fresh())
        extraJson?.let { json -> put("extra", extraObject(json)) }
    }

    private fun CallAction.callActionPayload(fresh: () -> String): JsonObject = buildJsonObject {
        put("action", action)
        put("observation_source", source)
        push?.let { put("push", it.wirePayload()) }
        interactionSource?.let { put("interaction_source", it) }
        put("observation_id", observationId ?: fresh())
        extraJson?.let { json -> put("extra", extraObject(json)) }
    }

    private fun PushRegistration.pushRegistrationPayload(fresh: () -> String): JsonObject = buildJsonObject {
        put("state", state)
        put("observation_source", source)
        provider?.let { put("provider", it) }
        outcome?.let { put("outcome", it) }
        reason?.let { put("reason", it) }
        errorCode?.let { put("error_code", it) }
        put("observation_id", observationId ?: fresh())
        extraJson?.let { json -> put("extra", extraObject(json)) }
    }

    private fun PushDiagnostic.pushDiagnosticPayload(fresh: () -> String): JsonObject = buildJsonObject {
        put("kind", kind)
        put("observation_source", source)
        outcome?.let { put("outcome", it) }
        reason?.let { put("reason", it) }
        durationMs?.let { put("duration_ms", it) }
        errorCode?.let { put("error_code", it) }
        action?.let { put("action", it) }
        push?.let { put("push", it.wirePayload()) }
        put("observation_id", observationId ?: fresh())
        extraJson?.let { json -> put("extra", extraObject(json)) }
    }

    private fun instrumentationPayload(value: Instrumentation): JsonObject = buildJsonObject {
        value.receipt?.let { put("receipt", it) }
        value.presentation?.let { put("presentation", it) }
        value.actions?.let { put("actions", it) }
        value.dismissal?.let { put("dismissal", it) }
    }

    private fun Push.wirePayload(): JsonObject = buildJsonObject {
        pushId?.let { put("push_id", it) }
        providerMessageId?.let { put("provider_message_id", it) }
        provider?.let { put("provider", it) }
        channel?.let { put("channel", it) }
        messageKind?.let { put("message_kind", it) }
    }

    /** Parsed only here, at the reporting boundary, as a Struct object; anything else throws. */
    private fun extraObject(extraJson: String): JsonObject = buildJsonObject {
        val element = com.telnyx.webrtc.mobile.shared.observability.contract.v2.V2Json.codec.parseToJsonElement(extraJson)
        if (element !is kotlinx.serialization.json.JsonObject) {
            throw kotlinx.serialization.SerializationException("native push extra must be a JSON object")
        }
        element.forEach { (key, value) -> put(key, value) }
    }
}
