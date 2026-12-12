package com.telnyx.webrtc.sdk.model

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

data class PushMetaData(
    @SerializedName("caller_name")
    val callerName: String,
    @SerializedName("caller_number")
    val callerNumber: String,
    @SerializedName("call_id")
    val callId: String,
    @SerializedName("voice_sdk_id")
    val voiceSdkId: String? = null,
    /**
     * Integration-created correlation for one push delivery, as minted by the helper at
     * FCM receipt. Carried into the SDK so the helper observations and the SDK-owned
     * observations of one push share one push_id; never derived from a call id and never
     * a provider delivery proof. Optional and additive: absent means the SDK mints its own.
     */
    @SerializedName("telnyx_telemetry_push_id")
    val telemetryPushId: String? = null,
    @SerializedName("rtc_ip")
    val rtcIP: String? = null,
    @SerializedName("rtc_port")
    val rtcPort: Int? = null,
    @SerializedName("parent_call_id")
    val parentCallId: String? = null,
    ) {
    fun toJson() : String {
      return   Gson() .toJson(this)
    }

}
