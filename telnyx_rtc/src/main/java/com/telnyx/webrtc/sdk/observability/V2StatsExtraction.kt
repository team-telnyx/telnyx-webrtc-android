package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.lib.RTCStatsReport
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.*
import com.telnyx.webrtc.mobile.shared.observability.core.v2.*

/**
 * Flattens a native RTCStatsReport into the V2 numeric snapshot (audio RTP, transport, the selected
 * candidate pair and media-playout rows). Stateless; split out of AndroidV2Capture's call ingress.
 */
internal object V2StatsExtraction {
    fun reportPrefix(stat: com.telnyx.webrtc.lib.RTCStats, selectedPair: String?): String? = when {
        stat.type == "candidate-pair" -> "pair".takeIf { stat.id == selectedPair }
        stat.type == "transport" -> "tr"
        // JS parity: media-playout rows qualify without a kind/mediaType member (the JS
        // collector takes every media-playout row); the audio gate below would drop them.
        stat.type == "media-playout" -> "play"
        stat.members["kind"] != "audio" && stat.members["mediaType"] != "audio" -> null
        else -> mapOf("media-playout" to "play", "media-source" to "src", "inbound-rtp" to "in",
            "outbound-rtp" to "out", "remote-inbound-rtp" to "rin", "remote-outbound-rtp" to "rout")[stat.type]
    }

    fun extract(report: RTCStatsReport): V2StatsSnapshot {
        val numbers = mutableMapOf<String, Double>()
        var pairId: String? = null
        val reports = report.statsMap.values
        val selectedPair = selectedPairId(reports)
        for (stat in reports) {
            val prefix = reportPrefix(stat, selectedPair) ?: continue
            if (prefix == "pair") pairId = stat.id
            collectNumericMembers(stat, prefix, numbers)
        }
        sumPairCounters(reports, numbers)
        return V2StatsSnapshot(numbers, pairId, pairChanges(reports))
    }

    /**
     * Pair counters the KMP reducer totals from `pairs.<field>` (call_ended totals pair_*, ice_*): the sum over
     * every candidate-pair row, not only the selected pair (KMP docs/call-report-v2/reference/stats.ts PAIR_COUNTERS,
     * tests/fixtures/v2-stats/README.md "pairs.* is the sum across candidate-pair reports"). Absent stays absent.
     */
    internal val PAIR_COUNTERS = listOf(
        "requestsSent", "responsesReceived", "bytesSent", "bytesReceived", "packetsSent", "packetsReceived",
        "packetsDiscardedOnSend", "bytesDiscardedOnSend", "requestsReceived", "responsesSent", "consentRequestsSent",
    )

    private fun sumPairCounters(reports: Collection<com.telnyx.webrtc.lib.RTCStats>,
        numbers: MutableMap<String, Double>) {
        for (stat in reports) {
            if (stat.type != "candidate-pair") continue
            for (field in PAIR_COUNTERS) {
                val value = (stat.members[field] as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: continue
                numbers["pairs.$field"] = (numbers["pairs.$field"] ?: 0.0) + value
            }
        }
    }

    private fun selectedPairId(reports: Collection<com.telnyx.webrtc.lib.RTCStats>): String? {
        val byTransport = reports.firstOrNull {
            it.type == "transport" && it.members["selectedCandidatePairId"] is String
        }?.members?.get("selectedCandidatePairId") as? String
        return byTransport ?: selectedPairFallbackId(reports)
    }

    private fun selectedPairFallbackId(reports: Collection<com.telnyx.webrtc.lib.RTCStats>): String? {
        val bySelected = reports.firstOrNull { it.type == "candidate-pair" && it.members["selected"] == true }?.id
        return bySelected ?: reports.firstOrNull {
            it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded"
        }?.id
    }

    private fun collectNumericMembers(stat: com.telnyx.webrtc.lib.RTCStats, prefix: String,
        numbers: MutableMap<String, Double>) {
        stat.members.forEach { (key, value) ->
            val number = (value as? Number)?.toDouble()
            if (number != null && number.isFinite()) numbers["$prefix.$key"] = number
        }
    }

    private fun pairChanges(reports: Collection<com.telnyx.webrtc.lib.RTCStats>): Double? {
        return reports.firstOrNull { it.type == "transport" }?.members
            ?.get("selectedCandidatePairChanges")?.let { (it as? Number)?.toDouble()?.takeIf { value -> value.isFinite() } }
    }
}
