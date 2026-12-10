package com.telnyx.webrtc.sdk.observability

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Process
import com.telnyx.webrtc.lib.RtpCapabilities
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * JS sdk_created extras sampled once at SDK creation: microphone/camera permission (read,
 * never requested), the available audio devices and the WebRTC RTP capabilities.
 */
internal object V2StartupMedia {
    private const val MAX_DEVICES = 32
    private const val MAX_CODECS = 48
    private const val MAX_HEADER_EXTENSIONS = 32
    private const val MAX_TEXT = 256

    fun facts(context: Context): JsonObject = buildJsonObject {
        permission(context, Manifest.permission.RECORD_AUDIO)?.let { put("microphone_permission", it) }
        permission(context, Manifest.permission.CAMERA)?.let { put("camera_permission", it) }
        audioDevices(context)?.let { put("devices", deviceList(it)) }
        com.telnyx.webrtc.sdk.peer.Peer.rtpCapabilities(context)?.let { put("rtp_capabilities", capabilities(it)) }
    }

    /** Android has no "prompt" answer without an Activity: a permission is granted or denied. */
    private fun permission(context: Context, name: String): String? = runCatching {
        if (context.checkPermission(name, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED) {
            "granted"
        } else {
            "denied"
        }
    }.getOrNull()

    private fun audioDevices(context: Context): List<V2AudioDevice>? = runCatching {
        val manager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        manager.getDevices(AudioManager.GET_DEVICES_ALL).flatMap { device ->
            buildList {
                if (device.isSource) add(device.toV2Device(input = true))
                if (device.isSink) add(device.toV2Device(input = false))
            }
        }.sortedBy { it.id }
    }.getOrNull()

    /** JS MediaDeviceInfo shape: device_id, kind (audioinput/audiooutput) and label. */
    fun deviceList(devices: List<V2AudioDevice>): JsonArray = buildJsonArray {
        devices.distinctBy { it.id }.take(MAX_DEVICES).forEach { device ->
            add(buildJsonObject {
                put("device_id", device.id.take(MAX_TEXT))
                put("kind", if (device.input) "audioinput" else "audiooutput")
                put("label", device.label.take(MAX_TEXT))
            })
        }
    }

    /** JS RTCRtpCapabilities: codecs (mime_type, clock_rate, channels, sdp_fmtp_line) and header extension URIs. */
    fun capabilities(byDirection: Map<String, RtpCapabilities?>): JsonObject = buildJsonObject {
        byDirection.forEach { (direction, caps) ->
            if (caps == null) return@forEach
            put(direction, buildJsonObject {
                put("codecs", buildJsonArray {
                    caps.codecs.orEmpty().take(MAX_CODECS).forEach { codec -> add(codec(codec)) }
                })
                put("header_extensions", buildJsonArray {
                    caps.headerExtensions.orEmpty().take(MAX_HEADER_EXTENSIONS).forEach { ext ->
                        ext.uri?.let { add(it.take(MAX_TEXT)) }
                    }
                })
            })
        }
    }

    private fun codec(codec: RtpCapabilities.CodecCapability): JsonObject = buildJsonObject {
        codec.mimeType?.let { put("mime_type", it.take(MAX_TEXT)) }
        codec.clockRate?.let { put("clock_rate", it) }
        codec.numChannels?.let { put("channels", it) }
        val fmtp = codec.parameters.orEmpty().entries.joinToString(";") { (key, value) ->
            if (value.isEmpty()) key else "$key=$value"
        }
        if (fmtp.isNotEmpty()) put("sdp_fmtp_line", fmtp.take(MAX_TEXT))
    }
}
