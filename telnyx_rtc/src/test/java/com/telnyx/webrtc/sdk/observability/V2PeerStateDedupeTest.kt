package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.MediaChange
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** V2 parity (#9): untyped peer_state snapshots are folded into the next typed change, never emitted alone. */
class V2PeerStateDedupeTest {

    @Test fun `an untyped snapshot with peer_state among its extra changes is a peer state record`() {
        assertTrue(V2PeerStateDedupe.isPeerStateRecord(emptyList(), listOf("peer_state")))
        assertTrue(V2PeerStateDedupe.isPeerStateRecord(emptyList(), listOf("peer_state", "rtp_parameters")))
    }

    @Test fun `an untyped snapshot without peer_state keeps its own event`() {
        assertFalse(V2PeerStateDedupe.isPeerStateRecord(emptyList(), listOf("rtp_parameters")))
    }

    @Test fun `typed records keep the ICE and DTLS rule`() {
        assertTrue(V2PeerStateDedupe.isPeerStateRecord(listOf(MediaChange.DTLS_STATE), listOf("peer_state")))
        assertFalse(V2PeerStateDedupe.isPeerStateRecord(listOf(MediaChange.CANDIDATE_PAIR, MediaChange.DTLS_STATE), listOf("peer_state")))
    }
}
