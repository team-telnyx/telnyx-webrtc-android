@file:Suppress("FunctionNaming")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

private const val PROTO_CODEC_CLASS =
    "com.telnyx.webrtc.mobile.shared.observability.proto.V2ProtobufFrameCodec"
private const val FRAME_CODEC_INTERFACE =
    "com.telnyx.webrtc.mobile.shared.observability.core.v2.V2FrameCodec"
private const val V2_RUNTIME_CLASS =
    "com.telnyx.webrtc.mobile.shared.observability.core.v2.V2Runtime"

class CallReportV2ProtobufCodecTest {
    private fun Class<*>.implementsInterface(className: String): Boolean {
        var c: Class<*>? = this
        while (c != null) {
            if (c.interfaces.any { it.name == className }) return true
            c = c.superclass
        }
        return false
    }

    @Test
    fun protobufFlagResolvesSharedCodecAndRuntimeFrameCodecParameter() {
        assumeTrue(BuildConfig.CALL_REPORT_V2_PROTOBUF)
        val codec = Class.forName(PROTO_CODEC_CLASS)
        assertTrue(codec.implementsInterface(FRAME_CODEC_INTERFACE))
        assertTrue(codec.declaredConstructors.any { it.parameterTypes.isEmpty() })
        val runtime = Class.forName(V2_RUNTIME_CLASS)
        assertTrue(runtime.declaredConstructors.any { ctor ->
            ctor.parameterTypes.any { it.name == FRAME_CODEC_INTERFACE }
        })
    }
}
