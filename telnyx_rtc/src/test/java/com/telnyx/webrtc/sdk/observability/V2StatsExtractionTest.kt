@file:Suppress("FunctionNaming", "MagicNumber")

package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.lib.RTCStats
import com.telnyx.webrtc.lib.RTCStatsReport
import com.telnyx.webrtc.mobile.shared.observability.core.v2.V2StatsReducer
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** call_ended totals pair_* / ice_*: the KMP reducer totals them from `pairs.*`, the sum over every candidate pair. */
class V2StatsExtractionTest {
    private fun row(id: String, type: String, members: Map<String, Any>): RTCStats = mockk<RTCStats>().also {
        every { it.id } returns id; every { it.type } returns type; every { it.members } returns members
    }

    private fun report(vararg rows: RTCStats): RTCStatsReport =
        mockk<RTCStatsReport>().also { every { it.statsMap } returns rows.associateBy { row -> row.id } }

    private fun pair(id: String, scale: Long) = row(id, "candidate-pair", mapOf(
        "requestsSent" to 1 * scale, "responsesReceived" to 2 * scale, "bytesSent" to java.math.BigInteger.valueOf(3 * scale),
        "bytesReceived" to java.math.BigInteger.valueOf(4 * scale), "packetsSent" to 5 * scale, "packetsReceived" to 6 * scale,
        "packetsDiscardedOnSend" to 7 * scale, "bytesDiscardedOnSend" to java.math.BigInteger.valueOf(8 * scale),
        "requestsReceived" to java.math.BigInteger.valueOf(9 * scale), "responsesSent" to java.math.BigInteger.valueOf(10 * scale),
        "consentRequestsSent" to java.math.BigInteger.valueOf(11 * scale), "state" to "succeeded"))

    @Test fun `pairs counters sum every candidate pair while pair stays the selected one`() {
        val snapshot = V2StatsExtraction.extract(report(
            row("transport", "transport", mapOf("selectedCandidatePairId" to "pair-a")),
            pair("pair-a", 1), pair("pair-b", 10)))
        assertEquals("pair-a", snapshot.pairId)
        assertEquals(3.0, snapshot.numbers["pair.bytesSent"])
        V2StatsExtraction.PAIR_COUNTERS.forEachIndexed { index, field ->
            assertEquals(field, (index + 1) * 11.0, snapshot.numbers["pairs.$field"])
        }
    }

    @Test fun `absent pair counters stay absent`() {
        val snapshot = V2StatsExtraction.extract(report(row("pair-a", "candidate-pair", mapOf("bytesSent" to 5))))
        assertEquals(5.0, snapshot.numbers["pairs.bytesSent"])
        assertNull(snapshot.numbers["pairs.consentRequestsSent"])
        assertFalse(snapshot.numbers.keys.any { it.startsWith("pairs.") && it != "pairs.bytesSent" })
    }

    @Test fun `call_ended totals carry pair and ice counters from the sum`() {
        val reducer = V2StatsReducer()
        reducer.sample(V2StatsExtraction.extract(report(
            row("transport", "transport", mapOf("selectedCandidatePairId" to "pair-a", "bytesSent" to 99)),
            pair("pair-a", 1), pair("pair-b", 10))), 1000.0)
        val extra = reducer.totals().extra
        assertEquals(33.0, extra["pair_bytes_sent"])
        assertEquals(44.0, extra["pair_bytes_received"])
        assertEquals(55.0, extra["pair_packets_sent"])
        assertEquals(66.0, extra["pair_packets_received"])
        assertEquals(77.0, extra["pair_packets_discarded_on_send"])
        assertEquals(88.0, extra["pair_bytes_discarded_on_send"])
        assertEquals(99.0, extra["ice_requests_received"])
        assertEquals(110.0, extra["ice_responses_sent"])
        assertEquals(121.0, extra["ice_consent_requests"])
        assertEquals(11.0, extra["ice_requests"])
        assertEquals(22.0, extra["ice_responses"])
        assertEquals(99.0, extra["transport_bytes_sent"])
    }
}
