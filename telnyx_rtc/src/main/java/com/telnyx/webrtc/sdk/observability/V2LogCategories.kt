package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.LogCategory
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.LogEntryLevel

/**
 * JS parity (`@telnyx/webrtc-telemetry` logs.ts `categorizeLog`): a keyword guess of an SDK
 * log line's category. The backend re-derives categories; this keeps the same first guess.
 */
internal object V2LogCategories {
    private val ICE = Regex("""\bICE\b|candidate|ice(Connection|Gathering)State|gathering|\bSTUN\b|\bTURN\b""",
        RegexOption.IGNORE_CASE)
    private val MEDIA = Regex("""getUserMedia|\btrack\b|tracks|\bmute|unmute|device|microphone|speaker|\bcamera|""" +
        """RTCPeer|PeerConnection|\bSDP\b|localDescription|remoteDescription|\bstream\b|\bmedia\b|audio""",
        RegexOption.IGNORE_CASE)
    private val CONNECTION = Regex("""socket|connect|login|logged|gateway|REGED|session|token|telnyx_rtc|""" +
        """voice_sdk_id|region|\bping\b|keepalive|network""", RegexOption.IGNORE_CASE)
    private val CALL = Regex("""\bcall\b|calls\b|callId|hangup|hang up|invite|answer|\bbye\b|attach|ringing|""" +
        """ringback|ringtone|\bhold\b|unhold|dtmf|recover""", RegexOption.IGNORE_CASE)
    private val SOCKET = Regex("""socket|websocket""", RegexOption.IGNORE_CASE)

    fun categorize(level: LogEntryLevel, message: String): LogCategory = when {
        message.startsWith("ICE candidate error") -> LogCategory.ICE_CANDIDATE_ERROR
        level == LogEntryLevel.ERROR -> LogCategory.ERROR
        level == LogEntryLevel.WARN -> LogCategory.WARNING
        ICE.containsMatchIn(message) -> LogCategory.ICE
        CALL.containsMatchIn(message) && !SOCKET.containsMatchIn(message) ->
            if (MEDIA.containsMatchIn(message)) LogCategory.MEDIA else LogCategory.CALL
        MEDIA.containsMatchIn(message) -> LogCategory.MEDIA
        CONNECTION.containsMatchIn(message) -> LogCategory.CONNECTION
        else -> LogCategory.GENERAL
    }
}
