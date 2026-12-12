package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.lib.PeerConnection
import com.telnyx.webrtc.lib.RTCStats
import com.telnyx.webrtc.lib.RTCStatsReport
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.*
import kotlinx.serialization.json.*
import kotlin.math.floor

/** Extract structured ICE/media facts. Addresses are stored as sent in the beta (contract 1.8); credentials never are. */
internal object V2NativeMedia {
    const val CANDIDATE_CORE_FIELDS = 8
    private const val MAX_METADATA_LENGTH = 128
    private const val MAX_URL_LENGTH = 4096
    private const val MAX_PRIORITY = 2147483647.0
    private const val MAX_PORT = 65535.0
    private const val CANDIDATE_PRIORITY_INDEX = 3
    private const val CANDIDATE_ADDRESS_INDEX = 4
    private const val CANDIDATE_PORT_INDEX = 5
    private const val FINGERPRINT_PREFIX = "a=fingerprint:"
    private const val REMOTE_CERTIFICATE_ALGORITHM = "remote_certificate_algorithm"
    private val FINGERPRINT_ALGORITHM = Regex("[a-z0-9-]{1,16}")

    /**
     * Removes "user[:password]@" from the URL's authority. The authority is anchored to the URL's actual
     * leading scheme (any `scheme:`/`scheme://` prefix, e.g. turn:, turns://, TURN:, stun:, https://), so
     * scheme-looking substrings inside userinfo (turn:alice:secret-stuns:stillsecret@host) can never be
     * mistaken for a new authority. The credential scan stops at path, query, fragment or whitespace
     * delimiters, and applies only to the first (leading) authority of this single server URL.
     */
    fun stripUrlCredentials(text: String): String {
        val match = leadingScheme.matchAt(text, 0) ?: return text
        return stripCredentialsFrom(text, match.value.length)
    }

    private fun stripCredentialsFrom(text: String, authorityStart: Int): String {
        val authorityEnd = credentialsEndIndex(text, authorityStart) ?: return text
        return text.removeRange(authorityStart, authorityEnd)
    }

    /** Index just past the userinfo terminator, or null when the authority carries no userinfo. */
    private fun credentialsEndIndex(text: String, authorityStart: Int): Int? {
        var at = -1
        var end = authorityStart
        while (end < text.length) {
            val c = text[end]
            if (isAuthorityDelimiter(c)) break
            if (c == '@') at = end
            end += 1
        }
        if (at == -1) return null
        return at + 1
    }

    private fun isAuthorityDelimiter(c: Char): Boolean =
        c == '/' || c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '?' || c == '#' || c == ';'

    private val leadingScheme = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*:(//)?")

    /** An ICE server URL as JS reports it (stripUrlCredentials), bounded. */
    fun iceServerUrl(url: String): String? = safeUrl(url)

    private fun safeUrl(url: String): String? =
        stripUrlCredentials(url.trim()).takeIf { it.isNotEmpty() }?.take(MAX_URL_LENGTH)

    /** Only canonical adapter types map; LOOPBACK and ADAPTER_TYPE_ANY have no contract value. */
    private fun networkType(adapter: PeerConnection.AdapterType?): IceCandidateNetworkType? = when (adapter) {
        PeerConnection.AdapterType.ETHERNET -> IceCandidateNetworkType.ETHERNET
        PeerConnection.AdapterType.WIFI -> IceCandidateNetworkType.WIFI
        PeerConnection.AdapterType.CELLULAR, PeerConnection.AdapterType.CELLULAR_2G,
        PeerConnection.AdapterType.CELLULAR_3G, PeerConnection.AdapterType.CELLULAR_4G,
        PeerConnection.AdapterType.CELLULAR_5G -> IceCandidateNetworkType.CELLULAR
        PeerConnection.AdapterType.VPN -> IceCandidateNetworkType.VPN
        PeerConnection.AdapterType.UNKNOWN -> IceCandidateNetworkType.UNKNOWN
        else -> null
    }

    private fun number(value: Any?, max: Double): Double? =
        (value as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 && it <= max && it == floor(it) }

    private fun sdpNumber(word: String?, max: Double): Double? =
        word?.toLongOrNull()?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 && it <= max }

    private val CANDIDATE_EXTRA_ATTRS = listOf("generation" to "candidate_generation",
        "network-id" to "network_id", "network-cost" to "network_cost")

    @Suppress("ReturnCount") // Reject malformed candidate components without manufacturing values.
    fun candidate(sdp: String, remote: Boolean, generation: Int, serverUrl: String? = null,
        adapterType: PeerConnection.AdapterType? = null): IceCandidatePayload? {
        val words = sdp.removePrefix("a=").trim().split(Regex("\\s+"))
        if (words.size < CANDIDATE_CORE_FIELDS || !words[0].startsWith("candidate:")) return null
        val typeIndex = words.indexOf("typ")
        val type = words.getOrNull(typeIndex + 1)?.uppercase()?.let { value ->
            IceCandidateCandidateType.values().firstOrNull { it.name == value }
        } ?: return null
        val protocol = IceCandidateProtocol.values().firstOrNull { it.name.equals(words[2], true) } ?: return null
        val component = when (words[1]) { "1" -> IceCandidatePayloadComponent.RTP; "2" -> IceCandidatePayloadComponent.RTCP; else -> return null }
        val tcpType = if (protocol == IceCandidateProtocol.TCP) {
            words.getOrNull(words.indexOf("tcptype") + 1)?.let { value ->
                IceCandidateTcpType.values().firstOrNull { it.name.equals(value, true) }
            }
        } else null
        return IceCandidatePayload(candidate_type = type, protocol = protocol,
            relay_protocol = relayProtocol(type, remote, serverUrl), network_type = networkType(adapterType),
            foundation = words[0].removePrefix("candidate:").takeIf { it.isNotEmpty() },
            priority = sdpNumber(words.getOrNull(CANDIDATE_PRIORITY_INDEX), MAX_PRIORITY),
            tcp_type = tcpType,
            address = words.getOrNull(CANDIDATE_ADDRESS_INDEX)?.takeIf { it.isNotEmpty() },
            port = sdpNumber(words.getOrNull(CANDIDATE_PORT_INDEX), MAX_PORT),
            url = serverUrl?.let(::safeUrl),
            side = if (remote) IceCandidatePayloadSide.REMOTE else IceCandidatePayloadSide.LOCAL,
            ice_generation = generation.toDouble(), component = component,
            extra = candidateExtra(words))
    }

    /**
     * JS RTCIceCandidate.relayProtocol: for a local relay candidate, the transport to the TURN
     * server that allocated it (turns: is TLS, ?transport=tcp is TCP, otherwise UDP).
     */
    private fun relayProtocol(type: IceCandidateCandidateType, remote: Boolean, serverUrl: String?): IceCandidateRelayProtocol? {
        if (remote || type != IceCandidateCandidateType.RELAY || serverUrl.isNullOrBlank()) return null
        val url = serverUrl.trim().lowercase()
        return when {
            url.startsWith("turns:") -> IceCandidateRelayProtocol.TLS
            url.contains("transport=tcp") -> IceCandidateRelayProtocol.TCP
            url.startsWith("turn:") -> IceCandidateRelayProtocol.UDP
            else -> null
        }
    }

    /** JS candidate extra: the SDP's generation, network-id and network-cost attributes, when numeric. */
    private fun candidateExtra(words: List<String>): JsonObject? {
        val attrs = (CANDIDATE_CORE_FIELDS until words.size - 1).associate { words[it] to words[it + 1] }
        val extra = buildJsonObject {
            CANDIDATE_EXTRA_ATTRS.forEach { (attr, key) ->
                attrs[attr]?.toLongOrNull()?.takeIf { it in 0..MAX_PRIORITY.toLong() }?.let { put(key, it) }
            }
        }
        return extra.takeIf { it.isNotEmpty() }
    }

    fun snapshot(report: RTCStatsReport): CallMediaChangedPayload {
        val rows = report.statsMap
        val transport = selectedTransport(rows)
        val pair = selectedPair(rows, transport)
        val source = audioMembers(rows, "media-source")
        val outbound = audioMembers(rows, "outbound-rtp")
        val inbound = audioMembers(rows, "inbound-rtp")
        val sourceNumber = sourceNumberProvider(source)
        return CallMediaChangedPayload(emptyList(),
            target_bitrate_bps = (outbound?.get("targetBitrate") as? Number)?.toDouble()?.takeIf { it.isFinite() },
            sending = outbound?.get("active") as? Boolean,
            pair_changes = (transport?.members?.get("selectedCandidatePairChanges") as? Number)?.toDouble()?.takeIf { it.isFinite() },
            extra = extrasFor(transport, pair, inbound, outbound, rows).takeIf { it.isNotEmpty() },
            codec_in = codec(rows, "inbound-rtp"), codec_out = codec(rows, "outbound-rtp"),
            local_candidate = selectedCandidate(rows, pair, "localCandidateId"), remote_candidate = selectedCandidate(rows, pair, "remoteCandidateId"),
            dtls_state = dtlsStateOf(transport), srtp_cipher = transport?.members?.get("srtpCipher") as? String,
            dtls_version = transport?.members?.get("tlsVersion") as? String,
            echo_return_loss_db = sourceNumber("echoReturnLoss"), echo_return_loss_enhancement_db = sourceNumber("echoReturnLossEnhancement"))
    }

    /**
     * The `a=fingerprint:<algorithm> <hash>` algorithm of a remote description (first line wins), lowercased like
     * the W3C certificate stats' `fingerprintAlgorithm`; null when absent or not a hash token.
     */
    fun sdpFingerprintAlgorithm(sdp: String): String? = sdp.lineSequence()
        .firstOrNull { it.startsWith(FINGERPRINT_PREFIX) }
        ?.removePrefix(FINGERPRINT_PREFIX)?.trim()?.substringBefore(' ')?.lowercase(java.util.Locale.ROOT)
        ?.takeIf { FINGERPRINT_ALGORITHM.matches(it) }

    /**
     * libwebrtc caches certificate stats per transport and refreshes them only on renegotiation, so an
     * offerer's stats can lack `remoteCertificateId` for the whole call. Once DTLS is connected the remote
     * certificate was verified against the remote SDP fingerprint, so its algorithm is the remote certificate's.
     * Measured stats always win; nothing is added before DTLS connects.
     */
    fun withRemoteCertificateFallback(media: CallMediaChangedPayload, sdpAlgorithm: String?): CallMediaChangedPayload =
        sdpAlgorithm
            ?.takeIf {
                media.dtls_state == CallMediaChangedPayloadDtlsState.CONNECTED &&
                    media.extra?.get(REMOTE_CERTIFICATE_ALGORITHM) == null
            }
            ?.let { algorithm ->
                media.copy(extra = JsonObject((media.extra ?: JsonObject(emptyMap())) +
                    (REMOTE_CERTIFICATE_ALGORITHM to JsonPrimitive(algorithm))))
            }
            ?: media

    private fun selectedTransport(rows: Map<String, RTCStats>): RTCStats? =
        rows.values.firstOrNull { it.type == "transport" && it.members["selectedCandidatePairId"] != null }
            ?: rows.values.firstOrNull { it.type == "transport" }

    private fun selectedPair(rows: Map<String, RTCStats>, transport: RTCStats?): RTCStats? {
        val byId = (transport?.members?.get("selectedCandidatePairId") as? String)?.let { rows[it] }
        return byId ?: selectedPairFallback(rows)
    }

    private fun selectedPairFallback(rows: Map<String, RTCStats>): RTCStats? {
        val bySelected = rows.values.firstOrNull { it.type == "candidate-pair" && it.members["selected"] == true }
        return bySelected ?: rows.values.firstOrNull {
            it.type == "candidate-pair" && it.members["nominated"] == true && it.members["state"] == "succeeded"
        }
    }

    private fun isAudioRow(row: RTCStats): Boolean =
        row.members["kind"] == "audio" || row.members["mediaType"] == "audio"

    private fun audioMembers(rows: Map<String, RTCStats>, type: String): Map<String, Any?>? =
        rows.values.firstOrNull { it.type == type && isAudioRow(it) }?.members

    private fun dtlsStateOf(transport: RTCStats?): CallMediaChangedPayloadDtlsState? =
        CallMediaChangedPayloadDtlsState.values().firstOrNull {
            it.name.equals(transport?.members?.get("dtlsState") as? String, true)
        }

    private fun sourceNumberProvider(source: Map<String, Any?>?): (String) -> Double? = { name ->
        (source?.get(name) as? Number)?.toDouble()?.takeIf { it.isFinite() }
    }

    private fun extrasFor(transport: RTCStats?, pair: RTCStats?,
        inbound: Map<String, Any?>?, outbound: Map<String, Any?>?, rows: Map<String, RTCStats>? = null): JsonObject = buildJsonObject {
        fun text(key: String, value: Any?) { (value as? String)?.let { put(key, it.take(MAX_METADATA_LENGTH)) } }
        fun number(key: String, value: Any?) { (value as? Number)?.toDouble()?.takeIf { it.isFinite() }?.let { put(key, it) } }
            text("ice_role", transport?.members?.get("iceRole"))
            text("dtls_role", transport?.members?.get("dtlsRole"))
            text("dtls_cipher", transport?.members?.get("dtlsCipher"))
            // JS stats.ts: the transport's certificate stats' fingerprintAlgorithm, per side.
            for (side in listOf("local", "remote")) {
                val id = transport?.members?.get("${side}CertificateId") as? String ?: continue
                text("${side}_certificate_algorithm", rows?.get(id)?.members?.get("fingerprintAlgorithm"))
            }
            text("pair_state", pair?.members?.get("state"))
            (pair?.members?.get("nominated") as? Boolean)?.let { put("pair_nominated", it) }
            number("ssrc_in", inbound?.get("ssrc")); number("ssrc_out", outbound?.get("ssrc"))
            text("mid", inbound?.get("mid") ?: outbound?.get("mid"))
    }
    @Suppress("ReturnCount") // Required codec fields are independent availability gates.
    private fun codec(rows: Map<String, RTCStats>, type: String): Codec? {
        val ref = rows.values.firstOrNull { it.type == type && (it.members["kind"] == "audio" || it.members["mediaType"] == "audio") }?.members?.get("codecId") as? String ?: return null
        val values = rows[ref]?.members ?: return null
        fun num(name: String) = (values[name] as? Number)?.toDouble()?.takeIf { it.isFinite() }
        return Codec(values["mimeType"] as? String ?: return null, num("clockRate") ?: return null,
            num("channels") ?: 1.0, num("payloadType") ?: return null, values["sdpFmtpLine"] as? String)
    }
    @Suppress("ReturnCount") // Incomplete native candidates are unavailable, never defaulted.
    private fun selectedCandidate(rows: Map<String, RTCStats>, pair: RTCStats?, ref: String): IceCandidate? {
        val values = (pair?.members?.get(ref) as? String)?.let { rows[it]?.members } ?: return null
        val type = IceCandidateCandidateType.values().firstOrNull { it.name.equals(values["candidateType"] as? String, true) } ?: return null
        val protocol = IceCandidateProtocol.values().firstOrNull { it.name.equals(values["protocol"] as? String, true) } ?: return null
        return IceCandidate(candidate_type = type, protocol = protocol,
            relay_protocol = IceCandidateRelayProtocol.values().firstOrNull { it.name.equals(values["relayProtocol"] as? String, true) },
            network_type = IceCandidateNetworkType.values().firstOrNull { it.name.equals(values["networkType"] as? String, true) },
            foundation = (values["foundation"] as? String)?.takeIf { it.isNotEmpty() },
            priority = number(values["priority"], MAX_PRIORITY),
            tcp_type = if (protocol == IceCandidateProtocol.TCP) {
                IceCandidateTcpType.values().firstOrNull { it.name.equals(values["tcpType"] as? String, true) }
            } else null,
            address = (values["address"] as? String)?.takeIf { it.isNotEmpty() } ?: (values["ip"] as? String)?.takeIf { it.isNotEmpty() },
            port = number(values["port"], MAX_PORT),
            url = (values["url"] as? String)?.let(::safeUrl))
    }
    fun changes(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?, pairChanged: Boolean): List<MediaChange> = buildList {
        fun changed(value: Any?, old: Any?) = value != null && value != old
        if (previous == null) add(MediaChange.INITIAL)
        if (codecChanged(next, previous)) add(MediaChange.CODEC)
        if (pairChanged || candidatePairChanged(next, previous)) add(MediaChange.CANDIDATE_PAIR)
        if (dtlsChanged(next, previous)) add(MediaChange.DTLS_STATE)
        if (changed(next.sending, previous?.sending)) add(MediaChange.SENDING)
        if (echoChanged(next, previous)) add(MediaChange.ECHO)
    }

    private fun codecChanged(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?): Boolean =
        next.codec_in != null && next.codec_in != previous?.codec_in ||
            next.codec_out != null && next.codec_out != previous?.codec_out ||
            next.target_bitrate_bps != null && next.target_bitrate_bps != previous?.target_bitrate_bps

    private fun candidatePairChanged(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?): Boolean =
        next.local_candidate != null && next.local_candidate != previous?.local_candidate ||
            next.remote_candidate != null && next.remote_candidate != previous?.remote_candidate

    private fun dtlsChanged(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?): Boolean {
        fun changed(value: Any?, old: Any?) = value != null && value != old
        if (listOf("dtls_role", "dtls_cipher", "local_certificate_algorithm", "remote_certificate_algorithm").any { changed(next.extra?.get(it), previous?.extra?.get(it)) }) return true
        return listOf(next.dtls_state to previous?.dtls_state, next.srtp_cipher to previous?.srtp_cipher,
            next.dtls_version to previous?.dtls_version).any { changed(it.first, it.second) }
    }

    private fun echoChanged(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?): Boolean =
        next.echo_return_loss_db != null && next.echo_return_loss_db != previous?.echo_return_loss_db ||
            next.echo_return_loss_enhancement_db != null &&
            next.echo_return_loss_enhancement_db != previous?.echo_return_loss_enhancement_db

    fun extraChanges(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?): List<String> =
        mapOf("peer_state" to listOf("pair_state", "pair_nominated"),
            "rtp_parameters" to listOf("ssrc_in", "ssrc_out", "mid")).filter { (_, keys) ->
            keys.any { next.extra?.get(it) != null && next.extra?.get(it) != previous?.extra?.get(it) }
        }.keys.toList()

    /** The typed media changes of one stats snapshot (device facts included, t029). */
    fun mediaChanges(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?, pairChanged: Boolean): List<MediaChange> =
        buildList {
            addAll(changes(next, previous, pairChanged))
            // t029: retained device facts participate in full-snapshot change detection so a
            // measured count/label update is never swallowed by snapshot dedup, and the marker
            // keeps the existing contract vocabulary (input_device / output_device).
            if (outputFactsChanged(next, previous)) add(MediaChange.OUTPUT_DEVICE)
            if (next.input_device_count != null && next.input_device_count != previous?.input_device_count) {
                add(MediaChange.INPUT_DEVICE)
            }
        }

    private fun outputFactsChanged(next: CallMediaChangedPayload, previous: CallMediaChangedPayload?): Boolean {
        if (next.output_device_label != previous?.output_device_label) return true
        return next.output_device_count != null && next.output_device_count != previous?.output_device_count
    }

    /** The extra of a media record: the snapshot extras plus the changed marker. */
    fun mergedExtra(media: CallMediaChangedPayload, previous: CallMediaChangedPayload?,
        extraChanges: List<String>): JsonObject {
        if (extraChanges.isEmpty()) return media.extra ?: previous?.extra ?: JsonObject(emptyMap())
        return buildJsonObject {
            media.extra?.forEach { (key, value) -> put(key, value) }
            put("changed", JsonArray(extraChanges.map { JsonPrimitive(it) }))
        }
    }

    /** The latest media facts are retained so a full snapshot never loses a carried field. */
    fun retainLatestMedia(media: CallMediaChangedPayload, previous: CallMediaChangedPayload?): CallMediaChangedPayload {
        return media.copy(codec_in = media.codec_in ?: previous?.codec_in, codec_out = media.codec_out ?: previous?.codec_out,
            local_candidate = media.local_candidate ?: previous?.local_candidate, remote_candidate = media.remote_candidate ?: previous?.remote_candidate,
            dtls_state = media.dtls_state ?: previous?.dtls_state,
            input_device_count = media.input_device_count ?: previous?.input_device_count,
            output_device_count = media.output_device_count ?: previous?.output_device_count,
            output_device_label = media.output_device_label ?: previous?.output_device_label)
    }

    /** JS ice_candidate extra: the m-line the candidate belongs to and the gathering state it arrived in. */
    fun candidateExtra(base: JsonObject?, line: V2CandidateLine?, gathering: String?): JsonObject? {
        val extra = buildJsonObject {
            base?.forEach { (key, value) -> put(key, value) }
            line?.mid?.takeIf { it.isNotBlank() }?.let { put("sdp_mid", it.take(MAX_METADATA_LENGTH)) }
            line?.mLineIndex?.takeIf { it >= 0 }?.let { put("sdp_m_line_index", it) }
            gathering?.let { put("ice_gathering_state", it) }
        }
        return extra.takeIf { it.isNotEmpty() }
    }
}
