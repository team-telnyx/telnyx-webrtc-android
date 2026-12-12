package com.telnyx.webrtc.sdk.observability

import com.telnyx.webrtc.mobile.shared.observability.contract.v2.CallMediaChangedPayload
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.CallMediaChangedPayloadDtlsState
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.CallTotals
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.MediaChange
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * V2 parity (#9): the call_peer_state_changed emission policy — JS `_peerArea`. Only a record
 * with a typed tuple change may emit; every snapshot record's extra facts are stashed and ride
 * the next emitted typed peer-state event (that event's own keys win).
 */
internal object V2PeerStateDedupe {
    /** The peer-state kinds whose snapshot facts travel on the peer area, in wire order. */
    val PEER_STATE_KINDS = listOf("signaling_state", "ice_gathering_state", "ice_connection_state", "peer_connection_state")
    private val PEER_STATE_KEYS = mapOf("signaling_state" to "signaling_state", "ice_gathering_state" to "ice_gathering_state",
        "ice_connection_state" to "ice_connection_state", "peer_connection_state" to "connection_state")

    /** Browser spelling of the native enum (HAVE_LOCAL_OFFER -> have-local-offer). */
    fun jsPeerState(state: String) = state.lowercase(Locale.ROOT).replace('_', '-')

    /**
     * The typed call_peer_state_changed tuple (JS `_peerArea`): a record whose tuple equals the
     * last emitted one is suppressed and its extra facts are stashed.
     */
    fun peerStateTupleOf(
        peerStates: Map<String, String>,
        ice: String? = peerStates["ice_connection_state"],
        peerConnection: String? = peerStates["peer_connection_state"],
        dtls: CallMediaChangedPayloadDtlsState? = null,
        dtlsVersion: String? = null,
        srtpCipher: String? = null,
    ) = V2PeerStateTuple(
        iceState = ice,
        dtlsState = dtls?.name?.lowercase(Locale.ROOT),
        peerConnectionState = peerConnection,
        dtlsVersion = dtlsVersion,
        srtpCipher = srtpCipher,
    )

    /** The tuple an emitMedia record claims, with the snapshot's last-known DTLS facts. */
    fun peerStateTupleForMedia(peerStates: Map<String, String>, media: CallMediaChangedPayload,
        previous: CallMediaChangedPayload?) = peerStateTupleOf(peerStates,
        dtls = media.dtls_state ?: previous?.dtls_state,
        dtlsVersion = media.dtls_version ?: previous?.dtls_version,
        srtpCipher = media.srtp_cipher ?: previous?.srtp_cipher)

    /** #1: the runtime reducer drops the RTCP facts on peer replacement; the last observed value stays. */
    fun withRtcpRttFallback(typedTotals: CallTotals, totalSeconds: Double?, measurements: Double?): CallTotals {
        val averageMs = totalSeconds?.takeIf { it.isFinite() }
            ?.let { total -> measurements?.takeIf { it.isFinite() && it != 0.0 }
                ?.let { kotlin.math.round(total / it * MS_PER_SECOND) } }
        return typedTotals.copy(
            rtcp_rtt_avg_ms = typedTotals.rtcp_rtt_avg_ms ?: averageMs?.takeIf { it.isFinite() && it >= 0.0 })
    }

    /** The extra facts of a suppressed record (its `changed` marker is not a fact). */
    fun stashFacts(stash: JsonObject?, extra: JsonObject?): JsonObject? {
        val facts = extra?.filterKeys { it != "changed" }?.takeIf { it.isNotEmpty() } ?: return stash
        return JsonObject((stash ?: JsonObject(emptyMap())) + facts)
    }

    /** The stashed snapshot facts merged into an emitted peer-state event's extra (its own keys win). */
    fun mergedPeerStateExtra(stash: JsonObject?, own: JsonObject?): JsonObject = when {
        stash == null -> own ?: JsonObject(emptyMap())
        own == null -> stash
        else -> JsonObject(stash + own)
    }

    /** The `peer` snapshot a call_state/call_ended record carries. */
    fun peerStatesJson(states: Map<String, String>): JsonObject? =
        states.takeIf { it.isNotEmpty() }?.let { map ->
            buildJsonObject { PEER_STATE_KINDS.forEach { kind -> map[kind]?.let { put(PEER_STATE_KEYS.getValue(kind), it) } } }
        }

    /** JS TIMING_MARKS: ice-gathering-completed and the telemetry's cr2-peer-connecting. */
    fun peerTimingMark(kind: String, state: String): String? = when {
        kind == "ice_gathering_state" && state == "COMPLETE" -> "all_ice_candidates_gathered_ms"
        kind == "peer_connection_state" && state == "CONNECTING" -> "peer_connecting_ms"
        else -> null
    }

    /** The extra of a peer_state/remote_track record: the observed states plus the changed marker. */
    fun peerStateExtra(kind: String, state: String, prior: String?): JsonObject = buildJsonObject {
        put(kind, state.lowercase(Locale.ROOT))
        if (kind == "ice_connection_state") prior?.let { put("previous_ice_connection_state", it) }
        put("changed", buildJsonArray { add(if (kind == "remote_track") "remote_track" else "peer_state") })
    }

    /** The configuration snapshot: a peer-area record without a typed field, stashed for the next event. */
    fun peerConfigurationExtra(configuration: V2PeerConfiguration): JsonObject = buildJsonObject {
        put("changed", buildJsonArray { add("configuration") })
        put("peer_configuration", buildJsonObject {
            put("ice_transport_policy", if (configuration.relayOnly) "relay" else "all")
            put("ice_candidate_pool_size", configuration.candidatePoolSize)
            put("ice_server_count", configuration.iceServerCount)
            put("sdp_semantics", "unified-plan"); put("bundle_policy", "max-compat")
            configuration.rtcpMuxPolicy?.let { put("rtcp_mux_policy", it) }
            val servers = configuration.iceServers.mapNotNull { (url, hasCredential) ->
                V2NativeMedia.iceServerUrl(url)?.let { safe ->
                    buildJsonObject { put("url", safe); put("has_credential", hasCredential) }
                }
            }
            if (servers.isNotEmpty()) put("ice_servers", JsonArray(servers))
        })
    }

    /** The `peer` connection-states snapshot of a peer-media record, stashed for the next event. */
    fun peerStatesSnapshotExtra(merged: V2PeerMedia): JsonObject = buildJsonObject {
        merged.extra["peer"]?.let { put("peer", it) }
        put("changed", buildJsonArray { add("peer_state") })
    }

    /** True for a record that maps to call_peer_state_changed: pure ICE/DTLS states, or an untyped
     *  snapshot whose extra changes include peer_state (it is stashed, never emitted on its own). */
    fun isPeerStateRecord(changed: List<MediaChange>, extraChanges: List<String>): Boolean = when {
        changed.isEmpty() -> "peer_state" in extraChanges
        else -> changed.all { it == MediaChange.ICE_STATE || it == MediaChange.DTLS_STATE } &&
            extraChanges.all { it == "peer_state" }
    }

    /** #9: a peer-media record with no typed change whose only area groups are peer_state and
     *  input_device is a creation snapshot: its facts are stashed for the next typed event. */
    fun isPeerStateSnapshot(changed: List<MediaChange>, groups: Set<String>): Boolean =
        changed.isEmpty() && "peer_state" in groups && groups.all { it == "peer_state" || it == "input_device" }

    /** #9: the shared KMP CallMediaSplitter media groups, as the typed changes that list them. */
    private enum class MediaGroup(val changes: Set<MediaChange>) {
        CODEC(setOf(MediaChange.CODEC)),
        CANDIDATE_PAIR(setOf(MediaChange.CANDIDATE_PAIR)),
        PEER_STATE(setOf(MediaChange.ICE_STATE, MediaChange.DTLS_STATE)),
        AUDIO(setOf(MediaChange.SENDING, MediaChange.INPUT_DEVICE, MediaChange.OUTPUT_DEVICE, MediaChange.ECHO));

        companion object {
            fun of(change: MediaChange): MediaGroup? = entries.firstOrNull { change in it.changes }
        }
    }

    /**
     * #9: the shared KMP 0.2.11 CallMediaSplitter splits a record whose typed changes span more
     * than one media group into one record per group with data, listed or not; an unlisted group's
     * split record keeps its fields with an empty `changed` and rides the `extra.changed` marker,
     * which the mapper turns into a typed-field-less event. Android folds the unlisted groups'
     * typed fields away instead so only the listed groups carry data.
     */
    fun withoutUnlistedGroups(media: CallMediaChangedPayload, changed: List<MediaChange>): CallMediaChangedPayload {
        val listed = changed.mapNotNull { MediaGroup.of(it) }.toSet()
        if (listed.size <= 1) return media
        fun keep(group: MediaGroup) = group in listed
        return media.copy(
            codec_in = media.codec_in.takeIf { keep(MediaGroup.CODEC) },
            codec_out = media.codec_out.takeIf { keep(MediaGroup.CODEC) },
            target_bitrate_bps = media.target_bitrate_bps.takeIf { keep(MediaGroup.CODEC) },
            local_candidate = media.local_candidate.takeIf { keep(MediaGroup.CANDIDATE_PAIR) },
            remote_candidate = media.remote_candidate.takeIf { keep(MediaGroup.CANDIDATE_PAIR) },
            previous_local_candidate = media.previous_local_candidate.takeIf { keep(MediaGroup.CANDIDATE_PAIR) },
            previous_remote_candidate = media.previous_remote_candidate.takeIf { keep(MediaGroup.CANDIDATE_PAIR) },
            pair_changes = media.pair_changes.takeIf { keep(MediaGroup.CANDIDATE_PAIR) },
            ice_state = media.ice_state.takeIf { keep(MediaGroup.PEER_STATE) },
            dtls_state = media.dtls_state.takeIf { keep(MediaGroup.PEER_STATE) },
            srtp_cipher = media.srtp_cipher.takeIf { keep(MediaGroup.PEER_STATE) },
            dtls_version = media.dtls_version.takeIf { keep(MediaGroup.PEER_STATE) },
            peer_connection_state = media.peer_connection_state.takeIf { keep(MediaGroup.PEER_STATE) },
            previous_peer_connection_state = media.previous_peer_connection_state.takeIf { keep(MediaGroup.PEER_STATE) },
            previous_ice_state = media.previous_ice_state.takeIf { keep(MediaGroup.PEER_STATE) },
            previous_dtls_state = media.previous_dtls_state.takeIf { keep(MediaGroup.PEER_STATE) },
            sending = media.sending.takeIf { keep(MediaGroup.AUDIO) },
            input_device = media.input_device.takeIf { keep(MediaGroup.AUDIO) },
            output_device_label = media.output_device_label.takeIf { keep(MediaGroup.AUDIO) },
            input_device_count = media.input_device_count.takeIf { keep(MediaGroup.AUDIO) },
            output_device_count = media.output_device_count.takeIf { keep(MediaGroup.AUDIO) },
            echo_return_loss_db = media.echo_return_loss_db.takeIf { keep(MediaGroup.AUDIO) },
            echo_return_loss_enhancement_db = media.echo_return_loss_enhancement_db.takeIf { keep(MediaGroup.AUDIO) },
            muted = media.muted.takeIf { keep(MediaGroup.AUDIO) },
            system_muted = media.system_muted.takeIf { keep(MediaGroup.AUDIO) },
            direction = media.direction.takeIf { keep(MediaGroup.AUDIO) },
            input_settings = media.input_settings.takeIf { keep(MediaGroup.AUDIO) },
        )
    }
}

/**
 * V2 parity (#9): the typed call_peer_state_changed tuple — JS `_peerArea`'s schema fields.
 * `null` members mean "not yet known"; an unknown member becoming known is a change.
 */
internal data class V2PeerStateTuple(
    val iceState: String?,
    val dtlsState: String?,
    val peerConnectionState: String?,
    val dtlsVersion: String?,
    val srtpCipher: String?,
)

/** #1: round-trip seconds (RTCP) convert to milliseconds. */
private const val MS_PER_SECOND = 1000.0
