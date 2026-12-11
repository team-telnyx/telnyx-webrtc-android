package com.telnyx.webrtc.sdk.socket

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test

/** V2 parity (#5): the configured ws/wss URL keeps its scheme; the query only in final_url. */
class WebSocketUrlTest {
    @Test fun `configured wss url keeps the scheme, host and path`() {
        assertEquals(
            "wss://rtc.telnyx.com",
            websocketUrl("https://rtc.telnyx.com".toHttpUrl(), withQuery = false),
        )
        assertEquals(
            "wss://rtc.telnyx.com?voice_sdk_id=vs-1",
            websocketUrl("https://rtc.telnyx.com?voice_sdk_id=vs-1".toHttpUrl(), withQuery = true),
        )
    }

    @Test fun `plain ws scheme and non default ports are preserved`() {
        assertEquals(
            "ws://gw.example.test:14938/v3",
            websocketUrl("http://gw.example.test:14938/v3".toHttpUrl(), withQuery = false),
        )
        assertEquals(
            "wss://rtc.telnyx.com:49443?voice_sdk_id=vs-1&rtc_ip=10.0.0.5",
            websocketUrl("https://rtc.telnyx.com:49443?voice_sdk_id=vs-1&rtc_ip=10.0.0.5".toHttpUrl(), withQuery = true),
        )
    }

    @Test fun `default ports are omitted for the ws scheme`() {
        assertEquals("wss://rtc.telnyx.com", websocketUrl("https://rtc.telnyx.com:443/".toHttpUrl(), withQuery = false))
        assertEquals("ws://gw.example.test", websocketUrl("http://gw.example.test:80".toHttpUrl(), withQuery = false))
    }
}
