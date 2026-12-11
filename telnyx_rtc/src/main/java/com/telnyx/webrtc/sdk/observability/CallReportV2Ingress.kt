package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.lib.PeerConnection
import com.telnyx.webrtc.lib.RTCStatsReport
import com.telnyx.webrtc.sdk.model.CallState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.util.Locale

private const val REDACTED = "[REDACTED]"

/** JS sanitizeDetails: option keys that carry credentials (normalized, `-` == `_`). */
private val CREDENTIAL_KEYS = setOf(
    "password", "passwd", "token", "login_token", "telemetry_token",
    "access_token", "refresh_token", "jwt", "authorization",
)

/** Keys whose URL values may carry userinfo credentials (ice servers). */
private val ICE_SERVER_KEYS = setOf("iceservers", "iceserver")

/** JS isCredentialName: a custom header whose name carries a credential keeps its name only. */
internal fun isCredentialHeaderName(name: String): Boolean =
    Regex("auth|token|secret|passw|api[-_]?key|credential|cookie|session[-_]?key|jwt|signature", RegexOption.IGNORE_CASE)
        .containsMatchIn(name)

private fun normalizedKey(key: String): String = key.trim().replace('-', '_').lowercase(Locale.US)

/** JS sanitizeDetails: recursively redacts credential keys; every other value passes through. */
internal fun v2SanitizeValue(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> v2SanitizeObject(value)
    is JsonArray -> buildJsonArray { value.forEach { add(v2SanitizeValue(it)) } }
    else -> value
}

/** The JsonObject specialization: sanitizing a JsonObject always yields a JsonObject. */
private fun v2SanitizeObject(value: JsonObject): JsonObject = buildJsonObject {
    value.forEach { (key, element) ->
        when {
            normalizedKey(key) in CREDENTIAL_KEYS -> put(key, REDACTED)
            normalizedKey(key) in ICE_SERVER_KEYS -> put(key, stripIceServerCredentials(element))
            else -> put(key, v2SanitizeValue(element))
        }
    }
}

private fun stripIceServerCredentials(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> buildJsonObject { value.forEach { (key, element) -> put(key, stripIceServerCredentials(element)) } }
    is JsonArray -> buildJsonArray { value.forEach { add(stripIceServerCredentials(it)) } }
    else -> if (value is JsonPrimitive && value.isString) {
        JsonPrimitive(V2NativeMedia.stripUrlCredentials(value.content))
    } else value
}

private fun sanitizedHeader(name: String, value: String): JsonObject = buildJsonObject {
    put("name", name)
    put("value", if (isCredentialHeaderName(name)) REDACTED else value)
}

private fun List<Pair<String, String>>.sanitizedHeaders(): JsonArray = buildJsonArray {
    forEach { (name, value) -> add(sanitizedHeader(name, value)) }
}

/**
 * JS-shaped raw call options for `raw_call_options`: the camelCase options object the app
 * supplied (outbound) — `sanitizeDetails` redacts credential keys and credential header
 * values; ICE server credentials are stripped from any URL that carries userinfo.
 */
internal fun v2SanitizedRawCallOptions(
    callerName: String? = null,
    callerNumber: String? = null,
    destinationNumber: String? = null,
    clientState: String? = null,
    customHeaders: List<Pair<String, String>>? = null,
    preferredCodecs: List<String>? = null,
    debug: Boolean? = null,
    audio: Boolean? = null,
    video: Boolean? = null,
    mutedMicOnStart: Boolean? = null,
    echoCancellation: Boolean? = null,
    noiseSuppression: Boolean? = null,
    autoGainControl: Boolean? = null,
): JsonObject = v2SanitizeObject(buildJsonObject {
    callerName?.takeIf { it.isNotBlank() }?.let { put("callerName", it) }
    callerNumber?.takeIf { it.isNotBlank() }?.let { put("callerNumber", it) }
    destinationNumber?.takeIf { it.isNotBlank() }?.let { put("destinationNumber", it) }
    clientState?.takeIf { it.isNotEmpty() }?.let { put("clientState", it) }
    customHeaders?.takeIf { it.isNotEmpty() }?.let { headers -> put("customHeaders", headers.sanitizedHeaders()) }
    preferredCodecs?.takeIf { it.isNotEmpty() }?.let { codecs -> put("preferredCodecs", buildJsonArray { codecs.forEach { add(JsonPrimitive(it)) } }) }
    audio?.let { put("audio", it) }
    video?.let { put("video", it) }
    debug?.let { put("debug", it) }
    mutedMicOnStart?.let { put("mutedMicOnStart", it) }
    audioConstraints(echoCancellation, noiseSuppression, autoGainControl)?.let { put("audioConstraints", it) }
})

private fun audioConstraints(echoCancellation: Boolean?, noiseSuppression: Boolean?, autoGainControl: Boolean?): JsonObject? {
    val constraints = buildJsonObject {
        echoCancellation?.let { put("echoCancellation", it) }
        noiseSuppression?.let { put("noiseSuppression", it) }
        autoGainControl?.let { put("autoGainControl", it) }
    }
    return constraints.takeIf { it.isNotEmpty() }
}

/** Per-call identity, retained by the Call and its original Peer across delayed callbacks. */
internal data class V2CaptureOptions(val forceRelay: Boolean, val prefetch: Boolean,
    val customIce: Boolean,
    // t029: provenance versus effective ICE facts are reported separately and never mixed.
    // configuredIceServerCount: how many TURN/STUN server URLs this client was configured
    // with before derivation (the SDK defaults when the app set none; the client provides
    // these values, so their deeper origin is not asserted). effectiveIceServerCount: the
    // actual number of servers the native Peer builds for this call, SDK defaults included,
    // from the shared [Peer.iceServerPlan] — never a hardcoded or fabricated count.
    val configuredIceServerCount: Int,
    val effectiveIceServerCount: Int,
    // t027: call options as actually supplied/requested by the app or observed signaling.
    // Header VALUES are never carried; only sanitized names. Secrets/SDP never leave the
    // signaling path (see FIELD_DELTA.csv for per-field evidence).
    val callerName: String? = null,
    val callerNumber: String? = null,
    val destinationNumber: String? = null,
    // Sanitized app-supplied options: built by the call site (outbound args); {} for inbound.
    val rawCallOptions: JsonObject = JsonObject(emptyMap()),
    val customHeaderNames: List<String>? = null,
    val preferredCodecs: List<String>? = null,
    val useStereo: Boolean? = null,
    /** JS call_started.extra.ice_servers: the Peer's effective plan as (url, has_credential). */
    val iceServers: List<Pair<String, Boolean>> = emptyList())

internal sealed class V2NativeFact {
    data class MicrophoneMuteSet(val muted: Boolean) : V2NativeFact()
    data class SpeakerphoneRequested(val enabled: Boolean) : V2NativeFact()
    data class AudioOutputRequested(val device: com.telnyx.webrtc.sdk.model.AudioDevice) : V2NativeFact()
    object PushMetadataProcessed : V2NativeFact()
    data class MicrophonePermission(val granted: Boolean) : V2NativeFact()
    data class MicrophoneSystemMute(val muted: Boolean) : V2NativeFact()
}

internal data class V2PeerConfiguration(val relayOnly: Boolean, val candidatePoolSize: Int, val iceServerCount: Int,
    /** JS toIceServerInfo: one (url, has_credential) per URL; credentials are never carried. */
    val iceServers: List<Pair<String, Boolean>> = emptyList(), val rtcpMuxPolicy: String? = null)

/** t027: optional measured facts that tripped a warning; null fields stay null (honest unmeasured). */
internal data class V2WarningMeasurement(val metric: String?, val value: Double?, val threshold: Double?)

internal class V2CaptureToken

/** Native ingress only; the optional KMP adapter owns all reporting state and serialization. */
internal interface CallReportV2Ingress {
    fun started(token: V2CaptureToken, callId: String, inbound: Boolean, reattach: Boolean, trickle: Boolean, options: V2CaptureOptions)
    fun state(token: V2CaptureToken, state: CallState)
    /** True while the reporting owner holds live call leases; reconfiguration must not dispose it. */
    fun hasActiveCall(): Boolean = false
    fun sendsToServer(): Boolean = false
    fun sendsToServerForLogin(): Boolean = sendsToServer()
    fun collectsStats(): Boolean = true
    fun stats(token: V2CaptureToken, report: RTCStatsReport)
    /** The login RPC id about to go out; it rides on the next authenticate()'s login_started (JS rpc_id). */
    fun loginRpc(id: String) {}
    fun authenticate(type: String, identity: String?, secret: String?) {}
    fun connectChainStarted() {}
    fun socketStarting(url: String, finalUrl: String = url, region: String? = null, resumeVoiceSdkId: String? = null) {}
    fun socketOpened(url: String, finalUrl: String = url, region: String? = null, resumeVoiceSdkId: String? = null,
        protocol: String = "", extensions: String = "") {}
    fun socketClosed(code: Int?, reason: String?, failed: Boolean, byClient: Boolean = false, willReconnect: Boolean? = null,
        wasClean: Boolean? = null, bufferedBytes: Long? = null) {}
    fun signalingWriteStarted(text: String) {}
    fun signalingWriteRejected(text: String) {}
    fun signalingFrame(text: String, outbound: Boolean) {}
    fun ready() {}
    fun pushEvent(event: CallReportV2PushEvent) {}
    /**
     * SDK-owned typed native-push observation; the reporting factory owns family mapping.
     * [occurrenceEpochMs] preserves a genuinely observed callback time (host hooks) across
     * pre-initialization or queued reporting; absent, the boundary captures its own clock.
     */
    fun pushObservation(observation: CallReportV2NativePushObservation, token: V2CaptureToken? = null,
        occurrenceEpochMs: Long? = null) {}

    /**
     * The push call the SDK is processing before any Call object exists, identified by the
     * push metadata call_id. The capture holds its own lease for that call id so pre-call
     * push families (push_notification, call_notification, push_attachment) carry
     * `ids.call_id` from the push metadata instead of fanning out or staying empty. A real
     * [started] for the same id supersedes the pending lease; a newer push replaces it.
     */
    fun pushPendingCall(callId: java.util.UUID) {}

    /**
     * The pending push call ended without ever becoming a real Call: the invite timed out,
     * the server sent an unmatched BYE, the attach failed, or the session tore down. With
     * [resolved] the real signaling call took over (no record is invented for the pending
     * identity); otherwise the pending lease is finished with exactly one call_ended
     * (answered=false) so a callee-side record exists and the lease cannot linger.
     */
    fun releasePendingPushCall(resolved: Boolean,
        terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason? = null) {}

    /**
     * A cleanup push (missed call, answered elsewhere) ended the pending push call on a
     * device that never logged in for it: finish the lease with exactly one call_ended
     * (answered=false) and no SDK decline call_action, because nothing declined it here.
     */
    fun releasePendingPushCallAsCleanup() {}
    suspend fun awaitDrain(timeoutMs: Long): Boolean = true
    /** Diagnostic access to locally captured frames; empty for mock sinks. */
    suspend fun capturedFrames(): List<String> = emptyList()

    /**
     * Ordered, non-blocking environment/endpoint retarget request for the SAME reporting owner;
     * queued through the same ingress as authenticate. [guard] is evaluated on the reporting
     * worker immediately before the shared call, so superseded requests are refused without
     * touching the runtime. Queue acceptance does not imply application: exactly one of
     * [onApplied]/[onRejected] runs after the shared outcome, and a request dropped by a disposed
     * or replaced owner invokes neither callback.
     */
    fun retarget(requested: CallReportV2Config, guard: () -> Boolean, onApplied: () -> Unit, onRejected: (Throwable) -> Unit) {
        onRejected(UnsupportedOperationException("no reporting owner is attached for this client"))
    }
    fun creationFinished(durationMs: Long) {}
    fun creationFailed(errorName: String) {}
    fun devices(devices: List<V2AudioDevice>) {}
    fun outputDevice(device: V2AudioDevice) {}
    /** [offlineRetry]: the failure came from the offline recovery loop (JS canonical connect error). */
    fun socketFailed(message: String, willRetry: Boolean, offlineRetry: Boolean = false) {}
    fun gatewayCheckStarted(id: String) {}
    /** [serverResult]: the answer's params object as JSON text (JS serverResult). */
    fun gatewayCheckResult(id: String, state: String, serverResult: String? = null) {}
    fun gatewayCheckFailed(id: String, message: String, willRetry: Boolean) {}
    fun providerIds(token: V2CaptureToken, legId: String?, sessionId: String?) {}
    // [sipCallId]: the remote BYE's sip_call_id (JS BaseCall.hangup params.sip_call_id).
    fun termination(token: V2CaptureToken, local: Boolean, sipCallId: String? = null) {}
    /** signaled is JS-style eligibility at observation time, not socket/server acceptance. */
    fun candidate(token: V2CaptureToken, sdp: String, remote: Boolean, ufrag: String? = null, signaled: Boolean? = null,
        serverUrl: String? = null, adapterType: PeerConnection.AdapterType? = null,
        sdpMid: String? = null, sdpMLineIndex: Int? = null) {}
    fun description(token: V2CaptureToken, sdp: String, remote: Boolean) {}
    fun inputTrack(token: V2CaptureToken, enabled: Boolean, ended: Boolean = false, muted: Boolean? = null) {}
    fun peerConfiguration(token: V2CaptureToken, configuration: V2PeerConfiguration) {}
    fun peerMedia(token: V2CaptureToken, media: V2PeerMedia) {}
    fun peerState(token: V2CaptureToken, kind: String, state: String) {}
    fun network(type: String, online: Boolean, downlinkKbps: Int? = null) {}
    /** JS `media_permission`: the microphone permission answer for one call attempt. */
    fun mediaPermission(token: V2CaptureToken, granted: Boolean, afterRecovery: Boolean = false) {}
    /** JS `sdk:media-error`: the SDK ended this call because it could not capture the microphone. */
    fun mediaError(token: V2CaptureToken) {}
    fun nativeFact(fact: V2NativeFact, token: V2CaptureToken? = null) {}
    fun error(error: com.telnyx.webrtc.sdk.model.TelnyxError, token: V2CaptureToken?) {}
    // [extra]: the warning event's other fields (JS SwEvent.Warning reason/source...).
    fun warning(warning: com.telnyx.webrtc.sdk.model.TelnyxWarning, token: V2CaptureToken?,
        measurement: V2WarningMeasurement? = null, extra: Map<String, String> = emptyMap()) {}
    fun log(level: String, message: String) {}
    fun rpcFailed(id: String?, code: Int?, message: String, willRetry: Boolean) {}
    fun appState(background: Boolean) {}
    /** The app state when observation starts: a baseline, not a transition. */
    fun appStateSeed(background: Boolean) {}
    fun iceConnectionState(token: V2CaptureToken, state: String) {}
    /** [source]: JS gatewayState source, "result" for a polled answer, "notification" for a server push. */
    fun gateway(state: String, source: String? = null) {}
    fun timing(token: V2CaptureToken, field: String) {}
    fun suspendTelemetry() {}
    /** Resumes the independent telemetry transport with the credentials it already holds. */
    fun resumeTelemetry() {}
    /** Suspends the telemetry transport only if [stillDisconnected] holds on the serialized worker. */
    fun suspendTelemetryIf(stillDisconnected: () -> Boolean) {}
    fun dispose() {}
    fun isActive(): Boolean = true
    fun loginType(type: String)
    fun signaling(generation: Long, voiceSdkId: String?, sessionId: String?)
    fun peerClosing(token: V2CaptureToken, report: RTCStatsReport?)
}

/** The m-line a trickled candidate belongs to (IceCandidate.sdpMid / sdpMLineIndex). */
data class V2CandidateLine(val mid: String?, val mLineIndex: Int?)
