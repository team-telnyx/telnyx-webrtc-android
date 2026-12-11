package com.telnyx.webrtc.sdk.peer

import com.telnyx.webrtc.sdk.model.TelnyxWarningCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** V2 parity (#10): the gathering watchdog fires only when gathering never became usable. */
class IceGatheringSafetyDecisionTest {
    private val hostCandidate = "candidate:1 1 udp 2130706431 192.168.0.10 50000 typ host generation 0"
    private val srflxCandidate = "candidate:2 1 udp 1694498815 198.51.100.2 51000 typ srflx raddr 192.168.0.10 rport 50000"
    private val relayCandidate = "candidate:3 1 udp 41885439 198.51.100.7 49999 typ relay raddr 198.51.100.2 rport 51000"

    @Test fun `no candidates at all is a gathering empty warning`() {
        assertEquals(TelnyxWarningCode.ICE_GATHERING_EMPTY, Peer.iceGatheringSafetyWarning(0, false))
    }

    @Test fun `host only candidates after the window are a gathering timeout warning`() {
        assertEquals(TelnyxWarningCode.ICE_GATHERING_TIMEOUT, Peer.iceGatheringSafetyWarning(3, false))
    }

    @Test fun `a srflx or relay candidate clears the warning`() {
        assertNull(Peer.iceGatheringSafetyWarning(3, true))
        assertNull(Peer.iceGatheringSafetyWarning(0, true))
    }

    @Test fun `srflx and relay sdp candidates are usable, host is not`() {
        assertTrue(Peer.isUsableIceCandidateSdp(srflxCandidate))
        assertTrue(Peer.isUsableIceCandidateSdp(relayCandidate))
        assertFalse(Peer.isUsableIceCandidateSdp(hostCandidate))
        assertFalse(Peer.isUsableIceCandidateSdp(null))
        assertFalse(Peer.isUsableIceCandidateSdp("candidate:4 1 udp 1 10.0.0.1 9 typ prflx"))
    }
}
