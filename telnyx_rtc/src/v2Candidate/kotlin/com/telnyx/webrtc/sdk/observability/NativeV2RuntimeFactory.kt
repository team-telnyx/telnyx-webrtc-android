package com.telnyx.webrtc.sdk.observability

import android.os.Build
import android.util.Log
import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.*
import com.telnyx.webrtc.mobile.shared.observability.core.v2.*
import kotlinx.coroutines.CoroutineScope

private const val CALL_REPORT_V2_PROTO_TAG = "CallReportV2Proto"
private const val CALL_REPORT_V2_PROTOBUF_FRAME_PREFIX = "[call-report-v2-protobuf]"

internal fun createNativeV2Runtime(scope: CoroutineScope, client: TelnyxClient,
    config: CallReportV2Config, clock: V2Clock, onDisabled: () -> Unit): V2Runtime {
    val protobuf = BuildConfig.CALL_REPORT_V2_PROTOBUF
    val onFrame: ((String) -> Unit)? = when {
        protobuf && config.mirrorConsole -> ({ frame ->
            println(frame)
            if (frame.startsWith(CALL_REPORT_V2_PROTOBUF_FRAME_PREFIX)) {
                Log.i(CALL_REPORT_V2_PROTO_TAG, frame)
            }
        })
        protobuf -> ({ frame ->
            if (frame.startsWith(CALL_REPORT_V2_PROTOBUF_FRAME_PREFIX)) {
                Log.i(CALL_REPORT_V2_PROTO_TAG, frame)
            }
        })
        config.mirrorConsole -> ({ frame -> println(frame) })
        else -> null
    }
    Log.i(CALL_REPORT_V2_PROTO_TAG,
        if (protobuf) "wire_format=protobuf instance=" + client.callReportV2InstanceId else "wire_format=json")
    return V2Runtime(scope, client.callReportV2InstanceId,
        ClientInfo(if (config.development) ClientInfoEnvironment.DEVELOPMENT else ClientInfoEnvironment.PRODUCTION, ClientInfoSdk.ANDROID, BuildConfig.SDK_VERSION,
            ClientInfoOs.ANDROID, Build.VERSION.RELEASE, "Android-" + BuildConfig.SDK_VERSION),
        LoginType.SIP_CREDENTIALS, callReportV2Endpoint(config), clock,
        com.telnyx.webrtc.mobile.shared.observability.transport.ws.OkHttpV2SocketFactory(),
        captureOnly = config.captureOnly, enabled = config.enabled,
        onFrame = onFrame,
        sequenceProvider = client::nextCallReportV2Sequence, onDisabledByServer = onDisabled,
        frameCodec = if (protobuf) com.telnyx.webrtc.mobile.shared.observability.proto.V2ProtobufFrameCodec() else null)
}

internal const val NATIVE_V2_SERVER_GATE_SUPPORTED = true

/**
 * The candidate shared contract owns the six native-push families, so SDK-owned
 * observations decode through the exact shared decoder before the authenticated
 * observe call. A decode failure drops the observation only; it never blocks the
 * reporting boundary and never suppresses business errors.
 */
internal const val NATIVE_V2_TYPED_PUSH_SUPPORTED = true

internal fun decodeNativePushV2(name: String, json: String): EventPayload? = try {
    NativePushEvents.decode(name, json)
} catch (_: kotlinx.serialization.SerializationException) {
    null
}

internal const val NATIVE_V2_RETARGET_SUPPORTED = true

internal suspend fun retargetV2Runtime(runtime: V2Runtime, config: CallReportV2Config) {
    runtime.retargetBeforeFirstCredential(
        if (config.development) ClientInfoEnvironment.DEVELOPMENT else ClientInfoEnvironment.PRODUCTION,
        callReportV2Endpoint(config))
}
