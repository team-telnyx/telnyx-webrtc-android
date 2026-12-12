package com.telnyx.webrtc.sdk.observability

import android.os.SystemClock
import com.telnyx.webrtc.lib.PeerConnection
import com.telnyx.webrtc.lib.RTCStatsReport
import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.model.TelnyxErrorCode
import com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry
import com.telnyx.webrtc.sdk.model.CallState as NativeCallState
import com.telnyx.webrtc.sdk.telnyx_rtc.BuildConfig
import com.telnyx.webrtc.sdk.utilities.Logger
import com.telnyx.webrtc.mobile.shared.observability.contract.v2.*
import com.telnyx.webrtc.mobile.shared.observability.core.v2.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/** Thin native integration. Shared runtime owns schemas, sequencing, metrics and independent transport. */
class AndroidV2Capture internal constructor(private val client: TelnyxClient,
    private val config: CallReportV2Config = CallReportV2Config(captureOnly = true, mirrorConsole = false),
    private val constructing: Boolean = false,
    clock: V2Clock = systemClock(),
    private val suppressCreationEvents: Boolean = false,
    startupFacts: V2StartupFacts? = null,
    /** JS sdk_created permissions, devices and RTP capabilities; injectable for tests. */
    private val startupMedia: (android.content.Context) -> JsonObject = V2StartupMedia::facts) {
    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        fun systemClock(): V2Clock = object : V2Clock {
            override fun monotonicMs() = System.nanoTime() / NANOS_PER_MS
            override fun wallTimestamp(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
        }
        // JS parity: the reporting ingress is a bounded queue of 1000 that drops the
        // oldest queued command when full, keeps reporting, and counts the drops.
        const val INGRESS_CAPACITY = 1000
        const val MAX_PUSH_ORIGIN_HISTORY = 256
        const val MAX_ACTIVE_CALLS = 128
        const val SAMPLE_INTERVAL_MS = 1000L
        const val MAX_SIGNALING_BYTES = 64 * 1024
        // Bound for a single typed native-push payload; oversized observations are dropped,
        // never truncated, and never block the reporting boundary.
        const val APP_STATE_BACKGROUND = "background"
        const val APP_STATE_FOREGROUND = "foreground"
        const val MAX_PENDING_ATTACH_BEGINS = 16
        const val MAX_DEVICE_COUNT = 128
        const val MAX_GATEWAY_CHECKS = 16
        const val GATEWAY_CHECK_TIMEOUT_MS = 3000L
        const val MAX_DETAIL_LENGTH = 256
        /** RFC 6455 1006: the connection closed without a close frame (browser code for a failed connect). */
        const val WEBSOCKET_ABNORMAL_CLOSURE = 1006.0
        /** V2 parity (#2): the offline recovery attempts report the JS session's canonical connect failure. */
        const val SOCKET_FAILED_CONNECT_MESSAGE = "WebSocket closed before the connection was established"
        const val WEBSOCKET_CONNECTION_FAILED_CODE = "45001"
        const val WEBSOCKET_CONNECTION_FAILED = "WEBSOCKET_CONNECTION_FAILED"
        const val KBPS_PER_MBPS = 1000.0
        const val MAX_WARNING_EXTRA_LENGTH = 256
        val EXTRA_TIMINGS = setOf("ice_checking_ms", "peer_connecting_ms", "first_packet_sent_ms")
        /** JS `_codecArea` extras: RTP parameters and mid travel on call_codec_changed. */
        val CODEC_AREA_KEYS = setOf("send_parameters", "receive_parameters", "mid")
        const val MAX_PROVIDER_ID_LENGTH = 128
        const val MAX_ICE_SERVERS = 8
        const val MAX_CANDIDATE_LENGTH = 4096
        const val MAX_CANDIDATES_PER_DESCRIPTION = 256
        const val MAX_CANDIDATES_PER_CALL = 512
        val BUSY_SIP_CODES = setOf(486, 600)
        val NO_ANSWER_SIP_CODES = setOf(480, 408)
        // Missed-push call cause classification (shared termination vocabulary parity).
        const val CAUSE_CODE_USER_BUSY = 17
        const val CAUSE_CODE_CALL_REJECTED = 21
        const val SIP_CODE_CALL_REJECTED = 603
        const val CAUSE_CODE_NO_USER_RESPONSE = 18
        const val CAUSE_CODE_NO_ANSWER = 19
        const val CAUSE_CODE_ORIGINATOR_CANCEL = 487
        const val CAUSE_CODE_NORMAL_CLEARING = 16
        const val CAUSE_CODE_RECOVERY_ON_TIMER_EXPIRE = 102
        // JS hangup initiators (webrtc-telemetry-js call.ts mapEndReason / BaseCall.ts).
        const val INITIATOR_REMOTE_BYE = "remote:telnyx_rtc.bye"
        const val INITIATOR_MEDIA_ERROR = "sdk:media-error"
        // The server's reply to telnyx_rtc.invite (JS: Requesting -> Trying).
        const val INVITE_ACCEPTED_MESSAGE = "CALL CREATED"
        // Every remote-BYE outcome of endReasonFor (JS: initiator remote:telnyx_rtc.bye).
        val REMOTE_BYE_END_REASONS = setOf(CallEndReason.REMOTE_HANGUP, CallEndReason.BUSY, CallEndReason.NO_ANSWER)
        const val MISSED_FAILED_SIP_CODE_MIN = 400
        // One delivery, one complete push context: the retained known contexts stay bounded.
        const val MAX_KNOWN_PUSH_CONTEXTS = 32
        // t029: hard cap on playout observations per call (lifetime, retained across peer
        // replacement) so alternating observations can never emit every tick indefinitely.
        const val PLAYOUT_OBSERVATION_CAP = 6
        /**
         * JS call_started.extra: the configured server count, the effective ICE servers (url and whether a
         * credential exists, never the credential) and whether the device was online when the call started.
         */
        fun callStartedExtra(options: V2CaptureOptions, online: Boolean?): JsonObject = buildJsonObject {
            put("ice_servers_configured_count", options.configuredIceServerCount.toDouble())
            if (options.iceServers.isNotEmpty()) put("ice_servers", buildJsonArray {
                options.iceServers.take(MAX_ICE_SERVERS).forEach { (url, credential) ->
                    add(buildJsonObject { put("url", url.take(MAX_DETAIL_LENGTH)); put("has_credential", credential) })
                }
            })
            online?.let { put("online", it) }
        }
    }
    // t029: startup provenance. The facts must be held from construction: the creation
    // events are enqueued by the constructor before any caller can observe them, so the
    // emission must read a value that is already published (never a later write). When
    // unset, facts are read live from the host environment at emission time.
    private val startupFacts: V2StartupFacts? = startupFacts

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = clock
    @Volatile private var effectiveConfig: CallReportV2Config = config
    private var typedNativePushUnavailableReported = false
    // Occurrence-clock pairing for typed native-push stages: durations are measured on
    // this capture's own clock, keyed by the push correlation and the attach attempt.
    private var pushProcessingBeganAt: Pair<String?, Long>? = null
    private val attachBeganAt = mutableMapOf<String, Long>()
    @Volatile private var anonymousUpload = false
    private val runtime = createNativeV2Runtime(scope, client, config, clock) {
        client.callReportV2DisabledByServer.set(true)
        detachLifecycle()
    }
    private val ingress = Channel<suspend () -> Unit>(INGRESS_CAPACITY)
    private val dropped = AtomicLong()
    private val ingressStopped = java.util.concurrent.atomic.AtomicBoolean(false)
    private val overflowLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private data class Capture(val lease: V2CallLease, val began: Long, var state: CallState = CallState.NEW,
        var answered: Boolean = false, var samples: Int = 0, var lastSample: Long? = null,
        var terminal: NativeCallState? = null, var answeredAt: Long? = null,
        val timings: MutableMap<String, Double> = mutableMapOf(), val inbound: Boolean,
        var legId: String? = null, var providerSessionId: String? = null,
        var localEnd: Boolean? = null, var timingsSent: Boolean = false,
        var peerMedia: V2PeerMedia? = null, var media: CallMediaChangedPayload? = null, var mediaPairId: String? = null,
        var rtpParametersSent: JsonObject? = null,
        // JS _audioArea: app mute (SDK setMuteState), the last audio record sent, the initial input announce.
        var muted: Boolean? = null, var audioAreaSent: CallMediaChangedPayload? = null, var inputAnnounced: Boolean = false,
        var iceGeneration: Int = 1, var remoteIceGeneration: Int = 1, var localUfrag: String? = null, var remoteUfrag: String? = null,
        var gatheringStartedAt: Long? = null, var remoteDescriptionAt: Long? = null,
        // Remote SDP a=fingerprint algorithm: remote_certificate_algorithm fallback once DTLS connects.
        var remoteFingerprintAlgorithm: String? = null,
        val candidates: MutableSet<String> = mutableSetOf(),
        // t027: latest measured device counts (null until the observer first delivers an
        // inventory; 0 is a measured known-empty). Retained so every subsequent full media
        // snapshot keeps the counts instead of only the transient device-change event.
        var measuredInputDeviceCount: Double? = null, var measuredOutputDeviceCount: Double? = null,
        // t029: last emitted playout observation for change-dedup (call-owned, resets on peer replacement).
        var playoutObservation: JsonObject? = null,
        // t029: lifetime emission counters for the hard cap (retained across peer replacement).
        var playoutEmissions: Int = 0,
        var playoutCapNoticed: Boolean = false,
        // #9: the last EMITTED call_peer_state_changed typed tuple (JS `_lastPeer`) and the
        // snapshot facts stashed from suppressed extra-only records, merged into the next
        // emitted peer-state event's extra (that event's own keys win).
        var peerStateTuple: V2PeerStateTuple? = null,
        var peerStateExtraStash: JsonObject? = null,
        // #1: the peer states last observed for this call, kept across peer replacement, and
        // the last observed RTCP RTT facts, so the attach-recovery call_ended can still carry
        // the same extra/totals the normal path builds from a live peer.
        val retainedPeerStates: MutableMap<String, String> = mutableMapOf(),
        var lastRtcpRttTotalSeconds: Double? = null,
        var lastRtcpRttMeasurements: Double? = null,
        // FIX4: the call was still recovering a network loss when it became terminal.
        var recoveryExhausted: Boolean = false,
        // #3 (JS call_state parity): a drop while the call is live no longer moves the
        // emitted V2 state out of active; recovery is only remembered here until the
        // reattach reports the recovering transition.
        var recoveringAfterDrop: Boolean = false,
        // #3 (JS call_state parity): the reattached leg awaits its reconnect's client_ready
        // before the recovering -> active transition; the ready attempt value when the leg
        // was attached marks the baseline (a client_ready after that is the reconnect's).
        var awaitedReadyBaseline: Double? = null,
        // #3 (JS call_state parity): media/answer activated before the reconnect's
        // client_ready; the recovering -> active transition is queued for that moment.
        var pendingActiveAfterReady: Boolean = false,
        // E5 (JS sdk:media-error): the SDK ended this call because the microphone was denied.
        var mediaFailed: Boolean = false,
        // W37 (JS call_state.extra): the last observed peer states (JS readPeerStates) and when
        // the previous call_state went out.
        val peerStates: MutableMap<String, String> = mutableMapOf(), var lastStateAt: Long? = null,
        // W37 (JS call_ended.extra): peers seen, emitted candidates, the peer states at hangup
        // and the remote BYE's sip_call_id.
        var peerConnections: Int = 0, var localCandidates: Int = 0, var remoteCandidates: Int = 0,
        var hangupPeer: JsonObject? = null, var sipCallId: String? = null,
        // W43 (JS Call._lastPair): the last reported selected pair, kept across peer replacement
        // so the first pair on a recovered peer still names the pair it replaced.
        var lastPair: Pair<com.telnyx.webrtc.mobile.shared.observability.contract.v2.IceCandidate?,
            com.telnyx.webrtc.mobile.shared.observability.contract.v2.IceCandidate?>? = null)
    private var login = LoginType.SIP_CREDENTIALS
    private var loginMethod: LoginMethod = LoginMethod.SipCredentials("")
    private var readyAttempt = -1.0
    private var socketAttempts = 0.0
    private var loginAttempts = 0.0
    private var loginRpcId: String? = null
    /** JS login_started.extra.rpc_id: the login RPC id announced just before authenticate(). */
    private var announcedLoginRpc: String? = null
    private var loginAt: Long? = null
    private var loginSucceededAt: Long? = null
    /** Params of the latest inbound REGED answer, reported on the next client_ready (JS parity). */
    private var readyParams: JsonObject? = null
    private var socketAt: Long? = null
    private var openedAt: Long? = null
    private var chainStartedAt: Long? = null
    private var firstSocketStartedAt: Long? = null
    private var loginChainAt: Long? = null
    private var appWaitMs: Double? = null
    private var emittedAppWait = false
    private var firstTimingsEmitted = false
    private var connectedOnce = false
    private var reconnect = false
    private var socketClosed = true
    private var attemptOpened = false
    private var attemptFailed = false
    // JS parity (socket_closed.extra): frames and last frame times of the current signaling socket.
    private var framesSent = 0L
    private var framesReceived = 0L
    private var lastFrameSentAt: Long? = null
    private var lastFrameReceivedAt: Long? = null
    private var previousGateway: GatewayState? = null
    private var previousNetwork: Pair<NetworkChangedPayloadNetworkType, Boolean>? = null
    // t027: last values confirmed via updateSignalingContext (client-owned across
    // reconnect logins; the server re-confirms them on the next CLIENT_READY).
    private var lastSignaledGeneration: Long? = null
    private var lastSignaledVoiceSdkId: String? = null
    private var audioObserver: V2AudioDeviceObserver? = null
    private var microphoneObserver: V2MicrophoneObserver? = null
    // t027: null = device observer has not delivered an inventory yet (count unknown);
    // empty = observer delivered and the inventory is known-empty (count is measured 0).
    private var deviceInventory: List<V2AudioDevice>? = null
    private var outputDevice: V2AudioDevice? = null
    private var appState: AppState? = null
    private data class GatewayCheck(val number: Double, val began: Long, val rpcId: String)
    private var gatewayChecks = mutableMapOf<String, GatewayCheck>()
    private var gatewayCheckCount = 0.0
    private val calls = mutableMapOf<V2CaptureToken, Capture>()
    private val observedPushOrigins = linkedSetOf<Pair<CallReportV2PushEvent.Fact, java.util.UUID>>()
    // Pre-call push identity: the push metadata call_id the SDK is processing before any
    // Call object exists. Pre-call push families are attributed to this lease so the
    // envelope carries ids.call_id from the push metadata; a real started() for the same
    // id supersedes it, and every other pending-state end releases it (see below).
    private var pendingPushCallId: java.util.UUID? = null
    private var pendingPushLease: V2CallLease? = null
    private var pendingPushBeganAt: Long? = null
    // Whether an SDK API call_action was already recorded for the pending push call; the
    // missed-cleanup decline action is skipped when one was.
    private var pendingPushActionEmitted = false

    // Classification mirrors the shared termination vocabulary (see iOS NativeV2Termination):
    // a missed push call is answered=false, so only remote causes and cancellation map here.
    private val worker = scope.launch {
        for (command in ingress) {
            try {
                command()
            } catch (_: CancellationException) {
                coroutineContext.ensureActive()
                dropped.incrementAndGet()
            } catch (_: Exception) {
                dropped.incrementAndGet()
            }
        }
    }
    /** Pairs one started stage with its own result from captured occurrence monotonic values. */



    /** Host-supplied genuine callback time, rendered with the canonical telemetry format. */
    private fun submit(action: suspend () -> Unit) {
        if (client.callReportV2DisabledByServer.get()) {
            // Disabled: nothing is enqueued anymore.
        } else if (ingressStopped.get()) {
            // Reporting already stopped (disposal or server gate): nothing is enqueued anymore.
            dropped.incrementAndGet()
        } else if (ingress.trySend(action).isSuccess) {
            overflowLogged.set(false)
        } else {
            // Queue full: drop the oldest queued command to make room and keep reporting
            // (JS ingress semantics). The drop count stays observable on the capture.
            if (ingress.tryReceive().isSuccess) dropped.incrementAndGet()
            if (!ingress.trySend(action).isSuccess) dropped.incrementAndGet()
            if (overflowLogged.compareAndSet(false, true)) {
                com.telnyx.webrtc.sdk.utilities.Logger.w(
                    message = "Call Report V2 ingress overflow; oldest queued command dropped; total dropped=$droppedIngress")
            }
        }
    }
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lifecycleObserver: androidx.lifecycle.LifecycleEventObserver? = null
    private fun detachLifecycle() {
        mainHandler.post {
            audioObserver?.stop()
            audioObserver = null
            microphoneObserver?.stop()
            microphoneObserver = null
            lifecycleObserver?.let { androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.removeObserver(it) }
            lifecycleObserver = null
        }
    }
    /** True while this capture is still the active reporting owner for its client. */
    private fun stillCurrentOwner(): Boolean = client.callReportV2 === sink
    /**
     * JS parity (#3): call_state recovering follows the JS reattach timing. The drop keeps a
     * live leg active; the old leg goes recovering only at the recovery attach, and the
     * reattached leg reports active only after its reconnect's client_ready.
     */
    private object CallRecoveryOps {
        /** A call that ends while still recovering exhausted its recovery (network_lost). */
        fun markRecoveryExhausted(call: Capture, terminalState: Boolean) {
            val recovering = call.state == CallState.RECOVERING || call.recoveringAfterDrop
            if (terminalState && call.terminal == null && recovering) call.recoveryExhausted = true
        }

        /** True when [mapped] must not be emitted now (absorbed drop or deferred activation). */
        fun holdsRecoveryTransition(owner: AndroidV2Capture, call: Capture, mapped: CallState, state: NativeCallState): Boolean =
            absorbsDrop(call, mapped, state) || defersActiveUntilReady(owner, call, mapped)

        // The drop itself does not move a live V2 leg out of active.
        private fun absorbsDrop(call: Capture, mapped: CallState, state: NativeCallState): Boolean {
            val drop = state is NativeCallState.RECONNECTING || state is NativeCallState.DROPPED
            val absorbed = drop && mapped == CallState.RECOVERING && call.state == CallState.ACTIVE
            if (absorbed) call.recoveringAfterDrop = true
            if (state is NativeCallState.ACTIVE) call.recoveringAfterDrop = false
            return absorbed
        }

        // An activation before the reconnect's client_ready is queued for that moment.
        private fun defersActiveUntilReady(owner: AndroidV2Capture, call: Capture, mapped: CallState): Boolean {
            val baseline = call.awaitedReadyBaseline
            if (mapped != CallState.ACTIVE || baseline == null) return false
            val waiting = owner.readyAttempt == baseline
            if (waiting) call.pendingActiveAfterReady = true else call.awaitedReadyBaseline = null
            return waiting
        }

        /**
         * The reattached segment starts in recovery, then goes active. The deferral only arms
         * while the reconnect's login already succeeded and its client_ready is still pending;
         * otherwise the transition is emitted on the first activation as before.
         */
        suspend fun startReattachedLeg(owner: AndroidV2Capture, capture: Capture, timestamp: String, began: Long) {
            with(CallIngressOps) { owner.observeCallState(capture, CallState.RECOVERING, CallState.NEW, timestamp, began) }
            capture.state = CallState.RECOVERING
            capture.answered = true
            val readyPending = owner.loginSucceededAt != null && owner.readyAttempt != owner.loginAttempts
            capture.awaitedReadyBaseline = owner.readyAttempt.takeIf { readyPending }
        }
    }

    /** Call/media/push/stats ingress implementations, owned by the reporting sink. */
    private object CallIngressOps {




















    fun AndroidV2Capture.candidateImpl(token: V2CaptureToken, sdp: String, remote: Boolean, ufrag: String?, signaled: Boolean?,
            serverUrl: String?, adapterType: PeerConnection.AdapterType?, line: V2CandidateLine? = null) {
            if (sdp.length > MAX_CANDIDATE_LENGTH) return
            val timestamp = clock.wallTimestamp()
            val observedAt = clock.monotonicMs()
            val observedUfrag = Regex("(?:^| )ufrag ([^ ]+)").find(sdp)?.groupValues?.get(1)?.take(MAX_DETAIL_LENGTH) ?: ufrag?.take(MAX_DETAIL_LENGTH)
            submit { calls[token]?.let { call ->
                updateIceGeneration(call, observedUfrag, remote)
                emitCandidate(call, sdp, remote, timestamp, signaled, observedAt, serverUrl, adapterType, line)
            } }
    }


    fun AndroidV2Capture.descriptionImpl(token: V2CaptureToken, sdp: String, remote: Boolean) {
            if (sdp.length > MAX_SIGNALING_BYTES) return
            // Parse before enqueueing: do not retain SDP/credentials in the command queue.
            val ufrag = sdp.lineSequence().firstOrNull { it.startsWith("a=ice-ufrag:") }?.removePrefix("a=ice-ufrag:")?.trim()?.take(MAX_DETAIL_LENGTH)
            val candidates = sdp.lineSequence().filter { it.startsWith("a=candidate:") }.take(MAX_CANDIDATES_PER_DESCRIPTION).toList()
            val fingerprintAlgorithm = if (remote) V2NativeMedia.sdpFingerprintAlgorithm(sdp) else null
            val timestamp = clock.wallTimestamp()
            val observedAt = clock.monotonicMs()
            submit {
                val call = calls[token] ?: return@submit
                updateIceGeneration(call, ufrag, remote)
                if (remote) call.remoteDescriptionAt = observedAt
                fingerprintAlgorithm?.let { call.remoteFingerprintAlgorithm = it }
                candidates.forEach { emitCandidate(call, it, remote, timestamp, observedAt = observedAt) }
            }
    }


    fun AndroidV2Capture.inputTrackImpl(token: V2CaptureToken, enabled: Boolean, ended: Boolean, muted: Boolean?) {
            val timestamp = clock.wallTimestamp()
            submit {
                val call = calls[token] ?: return@submit
                val input = muted?.let { InputDevice("microphone", enabled, it,
                    if (ended) InputDeviceReadyState.ENDED else InputDeviceReadyState.LIVE) }
                val measuredInputCount = deviceCount { it.input }
                call.measuredInputDeviceCount = measuredInputCount ?: call.measuredInputDeviceCount
                // JS: the device in use when the call starts is announced once with initial = true.
                val initial = (!call.inputAnnounced).takeIf { it }
                call.inputAnnounced = true
                runtime.observe(EventPayload.InputDeviceChanged(DeviceChangedPayload(DeviceInfo("call-microphone", "microphone"),
                    device_count = measuredInputCount, initial = initial)), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
                runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(listOf(MediaChange.INPUT_DEVICE), input_device = input,
                    input_device_count = measuredInputCount)), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
            }
    }


    fun AndroidV2Capture.peerConfigurationImpl(token: V2CaptureToken, configuration: V2PeerConfiguration) {
            val timestamp = clock.wallTimestamp()
            submit {
                val call = calls[token] ?: return@submit
                // #9: a configuration snapshot carries no typed tuple change: its facts are
                // always stashed and ride the next emitted peer-state event.
                call.stashPeerStateExtra(V2PeerStateDedupe.peerConfigurationExtra(configuration))
            }
    }


    fun AndroidV2Capture.peerMediaImpl(token: V2CaptureToken, media: V2PeerMedia) {
            val timestamp = clock.wallTimestamp()
            submit {
                val call = calls[token] ?: return@submit
                val previous = call.peerMedia
                val merged = media.mergedWith(previous)
                if (merged == previous) return@submit
                call.peerMedia = merged
                val groups = merged.areaGroups(previous)
                val changed = merged.typedChanges(previous)
                if (merged.sending != null) {
                    // JS areas: peer-connection states on call_peer_state_changed, the rest on call_audio_changed.
                    if (merged.extra["peer"] != previous?.extra?.get("peer")) {
                        // #9: the peer states snapshot carries no typed tuple change: its facts
                        // are always stashed for the next emitted peer-state event.
                        call.stashPeerStateExtra(V2PeerStateDedupe.peerStatesSnapshotExtra(merged))
                    }
                    emitAudioArea(call, timestamp)
                } else if (groups.isNotEmpty() || changed.isNotEmpty()) {
                    val extra = buildJsonObject {
                        merged.extra.filterKeys { it !in CODEC_AREA_KEYS }.forEach { (key, value) -> put(key, value) }
                        if (groups.isNotEmpty()) put("changed", JsonArray(groups.map { JsonPrimitive(it) }))
                    }
                    // #9: a groups-only peer_state record carries no typed field: always stash.
                    if (V2PeerStateDedupe.isPeerStateSnapshot(changed, groups)) {
                        call.stashPeerStateExtra(extra)
                    } else {
                        runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(changed = changed,
                            sending = merged.sending, input_device = merged.input, extra = extra)),
                            timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
                    }
                }
                emitRtpParameters(call, timestamp)
            }
    }


    fun AndroidV2Capture.peerStateImpl(token: V2CaptureToken, kind: String, state: String) {            val timestamp = clock.wallTimestamp()
            val observedAt = clock.monotonicMs()
            submit {
                val call = calls[token] ?: return@submit
                if (kind == "ice_gathering_state" && state == "GATHERING") call.gatheringStartedAt = observedAt
                val prior = call.peerStates[kind]?.takeIf { it != V2PeerStateDedupe.jsPeerState(state) }
                val peerStateKind = kind in V2PeerStateDedupe.PEER_STATE_KINDS
                if (peerStateKind) {
                    call.peerStates[kind] = V2PeerStateDedupe.jsPeerState(state)
                    // #1: retained across peer replacement for the attach-recovery call_ended.
                    call.retainedPeerStates[kind] = V2PeerStateDedupe.jsPeerState(state)
                }
                if (call.peerConnections == 0) call.peerConnections = 1
                V2PeerStateDedupe.peerTimingMark(kind, state)?.let { call.timings.putIfAbsent(it, (observedAt - call.began).toDouble()) }
                val extra = V2PeerStateDedupe.peerStateExtra(kind, state, prior)
                // #9: only a typed peer_connection_state change may emit call_peer_state_changed;
                // every snapshot record's facts are stashed for the next typed event.
                when {
                    kind == "peer_connection_state" ->
                        emitConnectionState(call, V2PeerStateDedupe.jsPeerState(state), prior, extra, timestamp)
                    peerStateKind -> call.stashPeerStateExtra(extra)
                    else -> runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(emptyList(),
                        extra = extra)), timestamp, call.lease,
                        telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
                }
            }
    }

    /** #9: the typed peer_connection_state record emits iff the typed tuple changed; otherwise
     * its extra facts are stashed for the next emitted peer-state event. */
    private suspend fun AndroidV2Capture.emitConnectionState(call: Capture, state: String, prior: String?,
                                                             extra: JsonObject, timestamp: String) {
        val tuple = V2PeerStateDedupe.peerStateTupleOf(call.peerStates)
        if (call.peerStateTuple != null && tuple == call.peerStateTuple) {
            call.stashPeerStateExtra(extra)
            return
        }
        call.peerStateTuple = tuple
        runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(emptyList(),
            peer_connection_state = state, previous_peer_connection_state = prior,
            extra = call.takePeerStateStash(extra))),
            timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }

    // #9: the typed call_peer_state_changed tuple is owned by V2PeerStateDedupe (JS `_peerArea`):
    // a record without a typed tuple change is stashed, never emitted.

    /** #9: stash this suppressed peer-state record's extra facts (its `changed` marker is not a fact). */
    private fun Capture.stashPeerStateExtra(extra: JsonObject?) {
        peerStateExtraStash = V2PeerStateDedupe.stashFacts(peerStateExtraStash, extra)
    }

    /** #9: merge the stashed snapshot facts into an emitted peer-state event's extra (its own keys win). */
    private fun Capture.takePeerStateStash(own: JsonObject?): JsonObject {
        val extra = V2PeerStateDedupe.mergedPeerStateExtra(peerStateExtraStash, own)
        peerStateExtraStash = null
        return extra
    }


    fun AndroidV2Capture.startedImpl(token: V2CaptureToken, callId: String, inbound: Boolean, reattach: Boolean, trickle: Boolean, options: V2CaptureOptions) {
            val timestamp = clock.wallTimestamp()
            val began = clock.monotonicMs()
            submit {
                val recovered = if (reattach) calls.entries.firstOrNull { it.value.lease.callId == callId && it.value.terminal == null } else null
                if (recovered != null) {
                    calls.remove(recovered.key)
                    endRecoveredSegment(recovered.value, began, timestamp)
                }
                if (calls.size >= MAX_ACTIVE_CALLS) { dropped.incrementAndGet(); return@submit }
                calls.entries.removeAll { it.value.lease.callId == callId }
                val capture = Capture(runtime.beginCall(callId), began, inbound = inbound)
                if (pendingPushCallId?.toString() == callId) {
                    // The real Call took over the pending push identity (push-when-active
                    // aliasing): the pending lease is superseded by this same-id lease.
                    pendingPushCallId = null
                    pendingPushLease = null
                    pendingPushBeganAt = null
                }
                // t029: seed this call from the measured global device cache. The counts come from
                // the last delivered inventory (null = observer never delivered one, unknown);
                // the label comes from the latest known output selection, which is an OS-wide
                // communication-device fact shared by this client's calls — never inferred from
                // the inventory. Seeds persist into every later full media snapshot.
                capture.measuredInputDeviceCount = deviceCount { it.input } ?: capture.measuredInputDeviceCount
                capture.measuredOutputDeviceCount = deviceCount { !it.input } ?: capture.measuredOutputDeviceCount
                calls[token] = capture
                runtime.observe(EventPayload.CallStarted(CallStartedPayload(CallOptions(
                    direction = if (inbound) CallOptionsDirection.INBOUND else CallOptionsDirection.OUTBOUND,
                    caller_number = options.callerNumber?.takeIf { it.isNotBlank() },
                    caller_name = options.callerName?.takeIf { it.isNotBlank() },
                    destination_number = options.destinationNumber?.takeIf { it.isNotBlank() },
                    audio = BooleanOrConstraints.Enabled(true), video = BooleanOrConstraints.Enabled(false),
                    trickle_ice = trickle, force_relay_candidate = options.forceRelay, prefetch_ice_candidates = options.prefetch,
                    keep_connection_alive_on_socket_close = null, custom_ice_servers = options.customIce,
                    ice_servers_count = options.effectiveIceServerCount.toDouble(),
                    use_stereo = options.useStereo, use_sdp_as_bandwidth = null, remote_element_provided = null,
                    local_element_provided = null, mic_id_provided = false, speaker_id_provided = null,
                    camera_id_provided = null, is_reattach = reattach,
                    preferred_codecs = options.preferredCodecs?.takeIf { it.isNotEmpty() },
                    custom_header_names = options.customHeaderNames?.takeIf { it.isNotEmpty() }),
                // t027: sanitized app-supplied call options (names only for custom headers;
                // secrets/tokens/SDP are never in options — see FIELD_DELTA.csv).
                options.rawCallOptions,
                // A8: the live SDK options snapshot (login configuration and the push
                // wiring this client observed) rides on every call_started.
                sdk_options = v2CallSdkOptions(),
                // t029: the configured server-URL count stays separate from the effective
                // count in ice_servers_count (provenance, not the runtime peer state).
                extra = callStartedExtra(options, previousNetwork?.second))), timestamp, capture.lease)
                // JS parity (E1): an outbound call's state path starts at new (previous new).
                // JS parity: every non-recovered call starts at new (previous new); an inbound
                // invite then rings (VertoHandler Invite -> setState(Ringing)).
                if (!reattach) observeCallState(capture, CallState.NEW, CallState.NEW, timestamp, began)
                if (inbound && !reattach) {
                    observeCallState(capture, CallState.RINGING, CallState.NEW, timestamp, began)
                    capture.state = CallState.RINGING
                }
                if (recovered != null) CallRecoveryOps.startReattachedLeg(this@startedImpl, capture, timestamp, began)
                // JS: the output in use when the call starts, announced once with initial = true.
                outputDevice?.let { device ->
                    runtime.observe(EventPayload.OutputDeviceChanged(DeviceChangedPayload(DeviceInfo(device.id, device.label),
                        device_count = capture.measuredOutputDeviceCount, initial = true)), timestamp, capture.lease)
                }
            }
    }

    /**
     * A recovery attach replaces the live call segment (JS `sdk:attach-recovery`): the old
     * segment ends network_lost with NORMAL_CLEARING before the same-id lease is reissued.
     */
    private suspend fun AndroidV2Capture.endRecoveredSegment(call: Capture, endedAt: Long, timestamp: String) {
        if (call.state != CallState.RECOVERING) {
            observeCallState(call, CallState.RECOVERING, call.state, timestamp, endedAt)
            call.state = CallState.RECOVERING
        }
        val totals = runtime.callTotals(call.lease) ?: return
        call.hangupPeer = V2PeerStateDedupe.peerStatesJson(call.retainedPeerStates) ?: call.hangupPeer
        emitTimings(call, timestamp, complete = false)
        runtime.observe(EventPayload.CallEnded(callEndedPayload(call,
            V2PeerStateDedupe.withRtcpRttFallback(totals.toCallTotals(), call.lastRtcpRttTotalSeconds,
                call.lastRtcpRttMeasurements), endedAt, finalStats = false,
            totals.toCallEndedExtra(), recoveryInitiator = "sdk:attach-recovery")),
            timestamp, lease = call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }



    fun AndroidV2Capture.mediaPermissionImpl(token: V2CaptureToken, granted: Boolean, afterRecovery: Boolean) {
            val timestamp = clock.wallTimestamp()
            submit {
                val call = calls[token] ?: return@submit
                runtime.observe(EventPayload.MediaPermission(MediaPermissionPayload(MediaPermissionKind.MICROPHONE, granted, afterRecovery,
                    error = if (granted) null else TelnyxErrorRegistry.get(TelnyxErrorCode.MEDIA_MICROPHONE_PERMISSION_DENIED.code)
                        ?.let { ErrorInfo(it.name, it.message, it.code.toString()) })),
                    timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
            }
    }

    fun AndroidV2Capture.mediaErrorImpl(token: V2CaptureToken) = submit {
        calls[token]?.mediaFailed = true
    }

    fun AndroidV2Capture.stateImpl(token: V2CaptureToken, state: NativeCallState) {
            val timestamp = clock.wallTimestamp()
            val observedAt = clock.monotonicMs()
            submit {
                val call = calls[token] ?: return@submit
                CallRecoveryOps.markRecoveryExhausted(call, isTerminalCallState(state))
                if (observeTerminalState(call, state, timestamp)) return@submit
                // Terminal teardown may race a delayed nonterminal callback.
                if (call.terminal != null) return@submit
                val mapped = mapCallState(state, call.inbound) ?: return@submit
                if (CallRecoveryOps.holdsRecoveryTransition(this@stateImpl, call, mapped, state)) return@submit
                // JS: a late reply never moves an outbound call from trying back to requesting.
                if (mapped == call.state || (mapped == CallState.REQUESTING && call.state == CallState.TRYING)) return@submit
                observeCallState(call, mapped, call.state, timestamp, observedAt)
                call.state = mapped
                if (mapped == CallState.ACTIVE) callAnsweredNow(call, observedAt, timestamp)
            }
    }

    private fun isTerminalCallState(state: NativeCallState): Boolean =
        state is NativeCallState.DONE || state is NativeCallState.ERROR

    private suspend fun AndroidV2Capture.observeTerminalState(call: Capture, state: NativeCallState, timestamp: String): Boolean {
        if (!isTerminalCallState(state)) return false
        return observeTerminal(call, state, timestamp)
    }

    // Teardown owns terminal capture, after the last observed stats snapshot.
    private suspend fun AndroidV2Capture.observeTerminal(call: Capture, state: NativeCallState, timestamp: String): Boolean {
        if (call.terminal == null) {
            call.terminal = state
            call.hangupPeer = peerStatesJson(call)
            observeCallState(call, CallState.HANGUP, call.state, timestamp)
        }
        return true
    }

    // JS parity (E1): ringing is inbound-only; an outbound invite in flight is requesting.
    // An inbound call rings from call_started and answers from answer_called (W37): its
    // native connecting/ringing callbacks never move it back to requesting.
    private fun mapCallState(state: NativeCallState, inbound: Boolean): CallState? = when (state) {
        NativeCallState.ACTIVE -> CallState.ACTIVE
        NativeCallState.HELD -> CallState.HELD
        is NativeCallState.RECONNECTING, is NativeCallState.DROPPED, NativeCallState.RENEGOTIATING -> CallState.RECOVERING
        else -> if (inbound) null else CallState.REQUESTING
    }

    /**
     * JS `CallTelemetry.onState`: every call_state carries since_call_started_ms,
     * since_previous_state_ms (after the first) and the peer states known at that moment.
     */
    suspend fun AndroidV2Capture.observeCallState(call: Capture, state: CallState, previous: CallState?,
                                                          timestamp: String, at: Long = clock.monotonicMs()) {
        val extra = buildJsonObject {
            put("since_call_started_ms", (at - call.began).coerceAtLeast(0).toDouble())
            call.lastStateAt?.let { put("since_previous_state_ms", (at - it).coerceAtLeast(0).toDouble()) }
            peerStatesJson(call)?.let { put("peer", it) }
        }
        call.lastStateAt = at
        runtime.observe(EventPayload.CallState(CallStatePayload(state, previous, extra)), timestamp, call.lease,
            telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }

    private fun peerStatesJson(call: Capture): JsonObject? = V2PeerStateDedupe.peerStatesJson(call.peerStates)

    private suspend fun AndroidV2Capture.callAnsweredNow(call: Capture, observedAt: Long, timestamp: String) {
        call.answered = true
        if (call.answeredAt == null) call.answeredAt = observedAt
        call.timings.putIfAbsent("call_active_ms", (observedAt - call.began).toDouble())
        maybeEmitTimings(call, timestamp)
    }

    /**
     * #3 (JS call_state parity): the queued recovering -> active transition of a reattached
     * leg, emitted right after its reconnect's client_ready and session_timings.
     */
    suspend fun AndroidV2Capture.emitDeferredActive(call: Capture, observedAt: Long, timestamp: String) {
        if (call.terminal != null) return
        if (call.state != CallState.RECOVERING) return
        call.awaitedReadyBaseline = null
        observeCallState(call, CallState.ACTIVE, CallState.RECOVERING, timestamp, observedAt)
        call.state = CallState.ACTIVE
        callAnsweredNow(call, observedAt, timestamp)
    }


    private fun recordFirstPackets(call: Capture, numbers: Map<String, Double>, sampled: Long) {
        if ((numbers["in.packetsReceived"] ?: 0.0) > 0) {
            call.timings.putIfAbsent("first_packet_received_ms", (sampled - call.began).toDouble())
        }
        // JS extra.first_packet_sent_ms: the first stats sample with outbound packets.
        if ((numbers["out.packetsSent"] ?: 0.0) > 0) {
            call.timings.putIfAbsent("first_packet_sent_ms", (sampled - call.began).toDouble())
        }
    }

    fun AndroidV2Capture.statsImpl(token: V2CaptureToken, report: RTCStatsReport) {
            if (!sink.collectsStats()) return
            val sampled = clock.monotonicMs()
            val timestamp = clock.wallTimestamp()
            val snapshot = V2StatsExtraction.extract(report)
            val media = V2NativeMedia.snapshot(report)
            submit {
                val call = calls[token] ?: return@submit
                observePlayout(call, report, timestamp)
                recordFirstPackets(call, snapshot.numbers, sampled)
                // t027: full media snapshots keep the latest measured device counts so the
                // report's latest row never loses them to a transient device-change event.
                // t029: the retained label is the latest known output selection — an OS-wide
                // communication-device fact shared by this client's calls, never inferred from
                // the device inventory. Unknown selection stays null.
                val mediaWithCounts = V2NativeMedia.withRemoteCertificateFallback(media.copy(
                    input_device_count = media.input_device_count ?: call.measuredInputDeviceCount,
                    output_device_count = media.output_device_count ?: call.measuredOutputDeviceCount,
                    output_device_label = media.output_device_label ?: outputDevice?.label), call.remoteFingerprintAlgorithm)
                emitMedia(call, mediaWithCounts, timestamp, sampled, snapshot.pairId)
                val previous = call.lastSample
                if (previous != null && sampled - previous < SAMPLE_INTERVAL_MS) return@submit
                val recorded = runtime.sampleStatsRecordedAt(call.lease, snapshot,
                    (previous?.let { sampled - it } ?: SAMPLE_INTERVAL_MS).toDouble(), timestamp)
                if (recorded) call.samples++
                // #1: the last observed RTCP RTT facts survive peer replacement, so the
                // attach-recovery call_ended carries the same totals the normal path has.
                call.lastRtcpRttTotalSeconds = snapshot.numbers["rin.totalRoundTripTime"]
                call.lastRtcpRttMeasurements = snapshot.numbers["rin.roundTripTimeMeasurements"]
                call.lastSample = sampled
            }
    }


    fun AndroidV2Capture.iceConnectionStateImpl(token: V2CaptureToken, state: String) {
            val timestamp = clock.wallTimestamp()
            val parsed = CallMediaChangedPayloadIceState.values().firstOrNull { it.name.equals(state, ignoreCase = true) } ?: return
            val observedAt = clock.monotonicMs()
            submit {
                val call = calls[token] ?: return@submit
                val previous = call.peerStates["ice_connection_state"]?.let { prior ->
                    CallMediaChangedPayloadIceState.values().firstOrNull { it.name.equals(prior.replace('-', '_'), ignoreCase = true) }
                }?.takeIf { it != parsed }
                call.peerStates["ice_connection_state"] = V2PeerStateDedupe.jsPeerState(state)
                // #1: retained across peer replacement for the attach-recovery call_ended.
                call.retainedPeerStates["ice_connection_state"] = V2PeerStateDedupe.jsPeerState(state)
                // JS cr2-ice-checking (a telemetry extra).
                if (state.equals("CHECKING", ignoreCase = true)) call.timings.putIfAbsent("ice_checking_ms", (observedAt - call.began).toDouble())
                // #9: a repeat callback carries no new typed tuple, so it is suppressed.
                val tuple = V2PeerStateDedupe.peerStateTupleOf(call.peerStates, ice = V2PeerStateDedupe.jsPeerState(state))
                if (call.peerStateTuple != null && tuple == call.peerStateTuple) return@submit
                call.peerStateTuple = tuple
                runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(
                    changed = listOf(MediaChange.ICE_STATE), ice_state = parsed, previous_ice_state = previous,
                    extra = call.takePeerStateStash(null))), timestamp, call.lease,
                    telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
            }
    }


    fun AndroidV2Capture.timingImpl(token: V2CaptureToken, field: String) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                val call = calls[token] ?: return@submit
                call.timings.putIfAbsent(field, (observedAt - call.began).toDouble())
                val answering = call.inbound && call.terminal == null && call.state == CallState.RINGING
                if (answering && field == "answer_called_ms") {
                    observeCallState(call, CallState.ANSWERING, CallState.RINGING, timestamp, observedAt)
                    call.state = CallState.ANSWERING
                }
                maybeEmitTimings(call, timestamp)
            }
    }


    fun AndroidV2Capture.peerClosingImpl(token: V2CaptureToken, report: RTCStatsReport?) {
            val closedAt = clock.monotonicMs()
            val timestamp = clock.wallTimestamp()
            val finalSnapshot = report?.let { V2StatsExtraction.extract(it) }
            submit {
            val call = calls[token] ?: return@submit
            if (peerReplacedWhileLive(call)) return@submit
            calls.remove(token)
            recordFinalSnapshot(call, finalSnapshot, closedAt, timestamp)
            val totals = runtime.callTotals(call.lease) ?: return@submit
            emitTimings(call, timestamp, complete = false)
            // JS parity: hangup -> destroy, then call_ended (BaseCall setState(Destroy) -> _finalize).
            observeCallState(call, CallState.DESTROY, CallState.HANGUP, timestamp, closedAt)
            val payload = callEndedPayload(call, totals.toCallTotals(), closedAt, finalSnapshot != null,
                totals.toCallEndedExtra())
            runtime.observe(EventPayload.CallEnded(payload), timestamp, lease = call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
        }
    }

    private fun callEndedPayload(call: Capture, totals: com.telnyx.webrtc.mobile.shared.observability.contract.v2.CallTotals,
        closedAt: Long, finalStats: Boolean, totalsExtra: JsonObject? = null, recoveryInitiator: String? = null): CallEndedPayload {
        val termination = (call.terminal as? NativeCallState.DONE)?.reason
        // Reconnection gave up on a recovering call: network_lost with Q.850 102
        // (RECOVERY_ON_TIMER_EXPIRE) instead of a generic failure.
        val exhausted = call.recoveryExhausted && call.terminal is NativeCallState.ERROR
        val recovery = recoveryInitiator != null
        val endReason = when {
            recovery -> CallEndReason.NETWORK_LOST
            exhausted -> CallEndReason.NETWORK_LOST
            call.mediaFailed -> CallEndReason.FAILED
            else -> endReasonFor(call, termination)
        }
        return CallEndedPayload(endReason,
            cause = callEndedCause(recovery, exhausted, termination),
            cause_code = callEndedCauseCode(recovery, exhausted, termination),
            sip_code = termination?.sipCode?.toDouble(), sip_reason = termination?.sipReason, last_state = call.state,
            answered = call.answered, duration_ms = (closedAt - call.began).toDouble(),
            talk_ms = call.answeredAt?.let { (closedAt - it).toDouble() }, metrics_samples = call.samples.toDouble(), totals = totals,
            extra = buildJsonObject {
                put("final_stats_source", callEndedFinalStatsSource(finalStats, recovery))
                (recoveryInitiator ?: hangupInitiator(call, endReason, exhausted))?.let { put("hangup_initiator", it) }
                call.sipCallId?.let { put("sip_call_id", it) }
                call.hangupPeer?.let { put("peer", it) }
                put("peer_connections", call.peerConnections.toDouble())
                put("ice_restarts", (call.iceGeneration - 1).coerceAtLeast(0).toDouble())
                put("local_candidates", call.localCandidates.toDouble())
                put("remote_candidates", call.remoteCandidates.toDouble())
                // Android getStats has no failure path (callback only): no interval is lost.
                put("stats_failures", 0.0)
                put("final_stats", finalStats)
                // JS buildTotals: the reducer's totals beyond the contract go to extra.totals.
                totalsExtra?.forEach { (key, value) -> put(key, value) }
            })
    }

    // The attach-recovery leg ends network_lost with Q.850 16 (NORMAL_CLEARING).
    private fun callEndedCause(recovery: Boolean, exhausted: Boolean,
        termination: com.telnyx.webrtc.sdk.model.CallTerminationReason?): String? = when {
        recovery -> "NORMAL_CLEARING"
        exhausted -> "RECOVERY_ON_TIMER_EXPIRE"
        else -> termination?.cause
    }

    private fun callEndedCauseCode(recovery: Boolean, exhausted: Boolean,
        termination: com.telnyx.webrtc.sdk.model.CallTerminationReason?): Double? = when {
        recovery -> CAUSE_CODE_NORMAL_CLEARING.toDouble()
        exhausted -> CAUSE_CODE_RECOVERY_ON_TIMER_EXPIRE.toDouble()
        else -> termination?.causeCode?.toDouble()
    }

    private fun callEndedFinalStatsSource(finalStats: Boolean, recovery: Boolean): String = when {
        finalStats -> "before_peer_disposal"
        recovery -> "last_observed_snapshot"
        else -> "last_observed_snapshot_timeout"
    }

    // JS parity: who ended it. Every remote BYE, answered or not (E1), is remote:telnyx_rtc.bye.
    // Local missed/declined/cancelled stay untouched while those are open spec questions.
    private fun hangupInitiator(call: Capture, endReason: CallEndReason, exhausted: Boolean): String? = when {
        exhausted -> "sdk:reconnection-timeout"
        call.mediaFailed -> INITIATOR_MEDIA_ERROR
        endReason == CallEndReason.LOCAL_HANGUP -> "app:call.hangup"
        call.localEnd == false && endReason in REMOTE_BYE_END_REASONS -> INITIATOR_REMOTE_BYE
        else -> null
    }

    private suspend fun AndroidV2Capture.peerReplacedWhileLive(call: Capture): Boolean {
        if (call.terminal != null) return false
        runtime.peerReplaced(call.lease)
        call.peerConnections = maxOf(call.peerConnections, 1) + 1
        call.peerStates.clear()
        // #9: facts stashed for a replaced peer are stale; the typed tuple memory follows
        // JS `_lastSent` and is intentionally kept across the replacement.
        call.peerStateExtraStash = null
        call.iceGeneration++; call.remoteIceGeneration++
        call.localUfrag = null; call.remoteUfrag = null; call.candidates.clear()
        call.gatheringStartedAt = null; call.remoteDescriptionAt = null
        call.media = null; call.mediaPairId = null; call.peerMedia = null
        call.playoutObservation = null
        return true
    }


    private suspend fun AndroidV2Capture.recordFinalSnapshot(call: Capture, finalSnapshot: V2StatsSnapshot?,
        closedAt: Long, timestamp: String) {
        if (finalSnapshot == null) return
        if (runtime.sampleStatsRecordedAt(call.lease, finalSnapshot,
            (call.lastSample?.let { closedAt - it } ?: SAMPLE_INTERVAL_MS).coerceAtLeast(1).toDouble(), timestamp)) call.samples++
    }

    private fun endReasonFor(call: Capture, termination: com.telnyx.webrtc.sdk.model.CallTerminationReason?): CallEndReason = when {
        call.terminal is NativeCallState.DROPPED -> CallEndReason.NETWORK_LOST
        call.terminal is NativeCallState.ERROR -> CallEndReason.FAILED
        call.localEnd == true -> if (call.answered) CallEndReason.LOCAL_HANGUP
            else if (call.inbound) CallEndReason.REJECTED else CallEndReason.CANCELLED
        call.localEnd == false && call.answered -> CallEndReason.REMOTE_HANGUP
        call.localEnd == false && isRemoteBusy(termination) -> CallEndReason.BUSY
        call.localEnd == false && isRemoteNoAnswer(termination) -> CallEndReason.NO_ANSWER
        call.localEnd == false -> CallEndReason.REMOTE_HANGUP
        else -> CallEndReason.UNKNOWN
    }

    private fun isRemoteBusy(termination: com.telnyx.webrtc.sdk.model.CallTerminationReason?): Boolean =
        termination?.cause in listOf("USER_BUSY", "CALL_REJECTED_BUSY") || termination?.sipCode in BUSY_SIP_CODES

    private fun isRemoteNoAnswer(termination: com.telnyx.webrtc.sdk.model.CallTerminationReason?): Boolean =
        termination?.cause in listOf("NO_ANSWER", "NO_USER_RESPONSE", "ORIGINATOR_CANCEL_TIMEOUT") ||
            termination?.sipCode in NO_ANSWER_SIP_CODES


    fun AndroidV2Capture.updateIceGeneration(call: Capture, ufrag: String?, remote: Boolean) {
        if (ufrag == null) return
        val previous = if (remote) call.remoteUfrag else call.localUfrag
        if (previous != null && previous != ufrag) {
            if (remote) {
                call.remoteIceGeneration++
                // The stale remote-description anchor must not measure a newer generation.
                call.remoteDescriptionAt = null
            } else call.iceGeneration++
            call.candidates.removeAll { it.startsWith(if (remote) "remote:" else "local:") }
        }
        if (remote) call.remoteUfrag = ufrag else call.localUfrag = ufrag
    }


    suspend fun AndroidV2Capture.emitCandidate(call: Capture, sdp: String, remote: Boolean, timestamp: String,
        signaled: Boolean? = null, observedAt: Long? = null, serverUrl: String? = null,
        adapterType: PeerConnection.AdapterType? = null, line: V2CandidateLine? = null) {
        val parsed = V2NativeMedia.candidate(sdp, remote, if (remote) call.remoteIceGeneration else call.iceGeneration,
            serverUrl, adapterType) ?: return
        // Local: time since the observed gathering start; remote: since the remote description arrived.
        val sinceMs = if (remote) call.remoteDescriptionAt?.let { observedAt?.minus(it) }
        else call.gatheringStartedAt?.let { observedAt?.minus(it) }
        // Preserve the first observation only: never invent a second false→true candidate occurrence.
        val candidate = parsed.copy(signaled = signaled.takeUnless { remote },
            since_gathering_started_ms = sinceMs?.toDouble()?.takeIf { it >= 0 && it.isFinite() },
            extra = V2NativeMedia.candidateExtra(parsed.extra, line, call.peerStates["ice_gathering_state"].takeUnless { remote }))
        val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(sdp.removePrefix("a=").trim().split(Regex("\\s+")).take(V2NativeMedia.CANDIDATE_CORE_FIELDS).joinToString(" ").toByteArray())
            .joinToString("") { "%02x".format(it) }
        val key = (if (remote) "remote:" else "local:") + fingerprint
        if (call.candidates.size >= MAX_CANDIDATES_PER_CALL || !call.candidates.add(key)) return
        runtime.observe(EventPayload.IceCandidate(candidate), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
        if (call.peerConnections == 0) call.peerConnections = 1
        if (remote) call.remoteCandidates++ else call.localCandidates++
    }


    suspend fun AndroidV2Capture.emitMedia(call: Capture, media: CallMediaChangedPayload, timestamp: String, observedAt: Long, pairId: String?) {
        val previous = call.media
        val changed = V2NativeMedia.mediaChanges(media, previous, pairId != null && pairId != call.mediaPairId)
        val extraChanges = V2NativeMedia.extraChanges(media, previous)
        val extra = V2NativeMedia.mergedExtra(media, previous, extraChanges)
        emitMediaRecord(call, media, previous, changed, extraChanges, extra, timestamp)
        if (pairId != null) call.mediaPairId = pairId
        call.media = V2NativeMedia.retainLatestMedia(media, previous)
        emitRtpParameters(call, timestamp)
        if (media.dtls_state == CallMediaChangedPayloadDtlsState.CONNECTED) {
            call.timings.putIfAbsent("dtls_connected_ms", (observedAt - call.began).toDouble())
            maybeEmitTimings(call, timestamp)
        }
    }

    /** #9: only a record that maps to call_peer_state_changed takes part in the tuple dedupe:
     * a pure ICE/DTLS record emits once per typed tuple change (its facts otherwise stashed),
     * while codec / candidate-pair records are emitted unchanged. */
    private suspend fun AndroidV2Capture.emitMediaRecord(call: Capture, media: CallMediaChangedPayload,
        previous: CallMediaChangedPayload?, changed: List<MediaChange>, extraChanges: List<String>,
        extra: JsonObject, timestamp: String) {
        val tuple = V2PeerStateDedupe.peerStateTupleForMedia(call.peerStates, media, previous)
        when {
            V2PeerStateDedupe.isPeerStateRecord(changed, extraChanges) && changed.isNotEmpty() ->
                emitTypedPeerState(call, media, previous, changed, tuple, extra, timestamp)
            V2PeerStateDedupe.isPeerStateRecord(changed, extraChanges) -> call.stashPeerStateExtra(extra)
            changed.any { it == MediaChange.ICE_STATE || it == MediaChange.DTLS_STATE } -> {
                call.peerStateTuple = tuple
                observeMedia(call, media, previous, changed, call.takePeerStateStash(extra), timestamp)
            }
            changed.isNotEmpty() || extraChanges.isNotEmpty() -> {
                // #9: a stats record carrying the peer_state extra change without an ICE/DTLS typed
                // change goes out as another group's record: its facts also ride the next typed
                // peer-state event.
                if ("peer_state" in extraChanges) call.stashPeerStateExtra(extra)
                observeMedia(call, media, previous, changed, extra, timestamp)
            }
        }
    }

    /** #9: a record with a typed ICE/DTLS change emits iff the typed tuple changed; otherwise
     * its extra facts are stashed for the next emitted peer-state event. */
    private suspend fun AndroidV2Capture.emitTypedPeerState(call: Capture, media: CallMediaChangedPayload,
        previous: CallMediaChangedPayload?, changed: List<MediaChange>, tuple: V2PeerStateTuple,
        extra: JsonObject, timestamp: String) {
        if (call.peerStateTuple != null && tuple == call.peerStateTuple) {
            call.stashPeerStateExtra(extra)
            return
        }
        call.peerStateTuple = tuple
        observeMedia(call, media, previous, changed, call.takePeerStateStash(extra), timestamp)
    }


    /**
     * JS `_audioArea`: call_audio_changed carries sending, the app mute (SDK setMuteState, else a
     * disabled track), the negotiated direction and the applied input processing; the requested
     * direction, the input ready state and the remote track go in extra. Sent when any of it changes.
     */
    suspend fun AndroidV2Capture.emitAudioArea(call: Capture, timestamp: String) {
        val media = call.peerMedia
        val sending = media?.sending ?: return
        val input = media.extra["native_input_track"] as? JsonObject
        val trackDisabled = (input?.get("enabled") as? JsonPrimitive)?.booleanOrNull?.not()
        val record = CallMediaChangedPayload(listOf(MediaChange.SENDING), sending = sending, input_device = media.input,
            muted = call.muted ?: trackDisabled,
            direction = (media.extra["transceiver_current_direction"] as? JsonPrimitive)?.contentOrNull,
            input_settings = media.inputSettings,
            extra = buildJsonObject {
                media.extra["transceiver_direction"]?.let { put("requested_direction", it) }
                input?.get("ready_state")?.let { put("input_ready_state", it) }
                media.extra["remote_track"]?.let { put("remote_track", it) }
            })
        val sent = call.audioAreaSent
        if (record == sent) return
        call.audioAreaSent = record
        val changed = listOfNotNull(MediaChange.SENDING, MediaChange.INPUT_DEVICE.takeIf { media.input != sent?.input_device })
        runtime.observe(EventPayload.CallMediaChanged(record.copy(changed = changed)), timestamp, call.lease,
            telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }

    /**
     * JS `_codecArea`: call_codec_changed carries the codecs plus the sender/receiver RTP parameters
     * and mid in extra. The parameters wait for the first stats codec (a codec record needs one) and
     * are re-sent only when they change.
     */
    private suspend fun AndroidV2Capture.emitRtpParameters(call: Capture, timestamp: String) {
        val media = call.media?.takeIf { it.codec_in != null || it.codec_out != null }
        val rtp = JsonObject(call.peerMedia?.extra.orEmpty().filterKeys { it in CODEC_AREA_KEYS })
        if (media == null || rtp.isEmpty() || rtp == call.rtpParametersSent) return
        call.rtpParametersSent = rtp
        runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(listOf(MediaChange.CODEC),
            codec_in = media.codec_in, codec_out = media.codec_out, target_bitrate_bps = media.target_bitrate_bps,
            extra = rtp)), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }

    private suspend fun AndroidV2Capture.observeMedia(call: Capture, media: CallMediaChangedPayload,
        previous: CallMediaChangedPayload?, changed: List<MediaChange>, extra: JsonObject, timestamp: String) {
        // #9: the shared KMP CallMediaSplitter emits one record per media group with data; a group
        // whose typed change is not listed would produce a typed-field-less duplicate keyed by
        // extra.changed, so its fields are folded away first.
        val split = V2PeerStateDedupe.withoutUnlistedGroups(media, changed)
        val pairMoved = MediaChange.CANDIDATE_PAIR in changed
        val lastPair = call.lastPair?.takeIf { pairMoved && it != (split.local_candidate to split.remote_candidate) }
        if (pairMoved && (split.local_candidate != null || split.remote_candidate != null)) {
            call.lastPair = split.local_candidate to split.remote_candidate
        }
        val payload = split.copy(changed = changed, extra = extra,
            previous_local_candidate = (previous?.local_candidate ?: lastPair?.first).takeIf { pairMoved },
            previous_remote_candidate = (previous?.remote_candidate ?: lastPair?.second).takeIf { pairMoved },
            previous_ice_state = previous?.ice_state?.takeIf { MediaChange.ICE_STATE in changed && it != split.ice_state },
            previous_dtls_state = previous?.dtls_state?.takeIf { MediaChange.DTLS_STATE in changed && it != split.dtls_state })
        runtime.observe(EventPayload.CallMediaChanged(payload), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }


    suspend fun AndroidV2Capture.maybeEmitTimings(call: Capture, timestamp: String) {
        if (call.answered && "dtls_connected_ms" in call.timings) emitTimings(call, timestamp, true)
    }


    suspend fun AndroidV2Capture.emitTimings(call: Capture, timestamp: String, complete: Boolean) {
        if (call.timingsSent) return
        call.timingsSent = true
        val (extras, fields) = call.timings.entries.partition { it.key in EXTRA_TIMINGS }
        val json = buildJsonObject {
            put("complete", complete)
            fields.forEach { (field, elapsed) -> put(field, elapsed) }
            // JS: the telemetry's own marks are call_timings extras, not schema fields.
            if (extras.isNotEmpty()) put("extra", buildJsonObject { extras.forEach { (field, elapsed) -> put(field, elapsed) } })
        }
        val payload = V2Json.codec.decodeFromJsonElement(CallTimingsPayload.serializer(), json)
        runtime.observe(EventPayload.CallTimings(payload), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }


    suspend fun AndroidV2Capture.observePlayout(call: Capture, report: RTCStatsReport, timestamp: String) {
        val observation = V2PlayoutDiagnostic.observe(report)
        if (observation == call.playoutObservation) return
        call.playoutObservation = observation
        if (call.playoutEmissions >= PLAYOUT_OBSERVATION_CAP) {
            if (!call.playoutCapNoticed) {
                call.playoutCapNoticed = true
                runtime.observe(EventPayload.Logs(LogEntry(LogEntryLevel.INFO, LogCategory.MEDIA,
                    "playout_observation_capped", details = buildJsonObject {
                        put("cap", PLAYOUT_OBSERVATION_CAP.toDouble())
                        put("emitted", call.playoutEmissions.toDouble())
                    })), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
            }
            return
        }
        call.playoutEmissions++
        runtime.observe(EventPayload.Logs(LogEntry(LogEntryLevel.INFO, LogCategory.MEDIA,
            "playout_stats_observation", details = observation)), timestamp, call.lease,
            telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
    }



    }



    /** Socket/login/lifecycle ingress implementations, owned by the reporting sink. */
    private object SessionIngressOps {
    fun AndroidV2Capture.errorImpl(error: com.telnyx.webrtc.sdk.model.TelnyxError, token: V2CaptureToken?) {
            val timestamp = clock.wallTimestamp()
            submit {
                val call = token?.let { calls[it] }
                // A stale peer must not fall back to the currently active call or SDK scope.
                if (token != null && call == null) return@submit
                val info = ErrorInfo(error.name, error.message, error.code.toString())
                val coded = CodedErrorInfo(error.name, error.message, error.code.toString())
                val payload = when (TelnyxErrorCode.values().firstOrNull { it.code == error.code }) {
                    TelnyxErrorCode.MEDIA_MICROPHONE_PERMISSION_DENIED,
                    TelnyxErrorCode.MEDIA_DEVICE_NOT_FOUND,
                    TelnyxErrorCode.MEDIA_GET_USER_MEDIA_FAILED,
                    TelnyxErrorCode.UNABLE_READ_AUDIO_INPUT_ON_DEVICE_CHANGE -> ErrorPayload.Media(coded, error.fatal)
                    TelnyxErrorCode.SDP_CREATE_OFFER_FAILED,
                    TelnyxErrorCode.SDP_CREATE_ANSWER_FAILED,
                    TelnyxErrorCode.SDP_SET_LOCAL_DESCRIPTION_FAILED,
                    TelnyxErrorCode.SDP_SET_REMOTE_DESCRIPTION_FAILED,
                    TelnyxErrorCode.SDP_SEND_FAILED,
                    TelnyxErrorCode.HOLD_FAILED,
                    TelnyxErrorCode.INVALID_CALL_PARAMETERS,
                    TelnyxErrorCode.BYE_SEND_FAILED,
                    TelnyxErrorCode.SUBSCRIBE_FAILED,
                    TelnyxErrorCode.PEER_CLOSED_DURING_INIT,
                    TelnyxErrorCode.ICE_RESTART_FAILED,
                    TelnyxErrorCode.SESSION_NOT_REATTACHED -> ErrorPayload.Call(coded, error.fatal)
                    TelnyxErrorCode.GATEWAY_FAILED -> ErrorPayload.Gateway(info, error.fatal)
                    TelnyxErrorCode.LOGIN_FAILED,
                    TelnyxErrorCode.INVALID_CREDENTIALS,
                    TelnyxErrorCode.AUTHENTICATION_REQUIRED -> ErrorPayload.Login(info, error.fatal)
                    TelnyxErrorCode.WEBSOCKET_CONNECTION_FAILED,
                    TelnyxErrorCode.WEBSOCKET_ERROR,
                    TelnyxErrorCode.RECONNECTION_EXHAUSTED,
                    TelnyxErrorCode.NETWORK_OFFLINE -> ErrorPayload.Socket(info, error.fatal)
                    TelnyxErrorCode.UNEXPECTED_ERROR, null -> ErrorPayload.Sdk(info, error.fatal)
                }
                // An untokenized (client/socket) error raised while calls are live belongs to
                // those calls' reports (recorder fan-out), like JS stamping the active call_id.
                runtime.observe(EventPayload.Error(payload), timestamp, call?.lease, telnyxLegId = call?.legId, telnyxSessionId = call?.providerSessionId)
            }
    }

    fun AndroidV2Capture.warningImpl(warning: com.telnyx.webrtc.sdk.model.TelnyxWarning, token: V2CaptureToken?,
            measurement: V2WarningMeasurement?, extra: Map<String, String> = emptyMap()) {
            val timestamp = clock.wallTimestamp()
            submit {
                val call = token?.let { calls[it] }
                if (token != null && call == null) return@submit
                val liveCalls = if (call != null) listOf(call) else calls.values.filter { it.terminal == null }
                if (liveCalls.isNotEmpty()) {
                    liveCalls.forEach { live ->
                        // JS warningPayload: lower-case name, the SDK name and message plus the
                        // event's other fields under extra.
                        runtime.observe(EventPayload.CallWarning(CallWarningPayload(warning.code.toDouble(), warning.name.lowercase(),
                            metric = measurement?.metric, value = measurement?.value, threshold = measurement?.threshold,
                            extra = buildJsonObject {
                                put("sdk_name", warning.name); put("message", warning.message)
                                extra.forEach { (key, value) -> put(key, value.take(MAX_WARNING_EXTRA_LENGTH)) }
                            })), timestamp, live.lease, telnyxLegId = live.legId, telnyxSessionId = live.providerSessionId)
                    }
                } else {
                    // V2 has call_warning, not sdk_warning. Session warnings stay SDK-scoped logs.
                    runtime.observe(EventPayload.Logs(LogEntry(LogEntryLevel.WARN,
                        LogCategory.CONNECTION, warning.message,
                        buildJsonObject { put("code", warning.code); put("name", warning.name) })), timestamp, noActiveCall = true)
                }
            }
    }

    suspend fun AndroidV2Capture.awaitDrainImpl(timeoutMs: Long): Boolean {
            var synchronizedIngress = false
            return awaitV2TelemetryDrain(timeoutMs) {
                if (!synchronizedIngress) {
                    val barrier = CompletableDeferred<Unit>()
                    ingress.send { barrier.complete(Unit) }
                    barrier.await()
                    synchronizedIngress = true
                }
                runtime.snapshot().pendingCount
            }
    }

    fun AndroidV2Capture.retargetImpl(requested: CallReportV2Config, guard: () -> Boolean, onApplied: () -> Unit, onRejected: (Throwable) -> Unit) {
            retargetRejection(requested)?.let {
                onRejected(it)
                return
            }
            val delivered = ingress.trySend {
                if (!stillCurrentOwner()) return@trySend
                if (!guard()) {
                    onRejected(IllegalStateException(
                        "Call Report V2 retarget request superseded by a newer configuration"))
                    return@trySend
                }
                runRetarget(requested, onApplied, onRejected)
            }
            if (delivered.isFailure) {
                onRejected(IllegalStateException("Call Report V2 ingress is full; retarget request rejected"))
            }
    }

    fun AndroidV2Capture.retargetRejection(requested: CallReportV2Config): Throwable? = when {
            requested.enabled != effectiveConfig.enabled || requested.captureOnly != effectiveConfig.captureOnly ||
                requested.mirrorConsole != effectiveConfig.mirrorConsole -> IllegalArgumentException(
                "Call Report V2 retargeting only supports environment or endpoint changes; " +
                    "the requested configuration also changes reporting mode")
            !NATIVE_V2_RETARGET_SUPPORTED -> UnsupportedOperationException(
                "retargetBeforeFirstCredential is unavailable in this observability runtime; " +
                    "environment or endpoint changes require a reporting runtime with retarget capability")
            client.callReportV2DisabledByServer.get() -> IllegalStateException(
                "telemetry was disabled by the server; retarget refused")
            else -> null
        }

    suspend fun AndroidV2Capture.runRetarget(requested: CallReportV2Config, onApplied: () -> Unit, onRejected: (Throwable) -> Unit) {
            val outcome = runCatching { retargetV2Runtime(runtime, requested) }
            when {
                outcome.isSuccess -> if (stillCurrentOwner()) {
                    effectiveConfig = requested
                    onApplied()
                }
                outcome.exceptionOrNull() is CancellationException -> {
                    coroutineContext.ensureActive()
                    onRejected(outcome.exceptionOrNull() ?: return)
                }
                else -> {
                    val failure = outcome.exceptionOrNull() ?: return
                    onRejected(failure)
                }
            }
        }

    fun AndroidV2Capture.creationFinishedImpl(durationMs: Long) {
            val timestamp = clock.wallTimestamp()
            submit { runtime.observe(EventPayload.SdkCreated(SdkCreatedPayload(durationMs.coerceAtLeast(0).toDouble(),
                listOf(client.callReportV2InstanceId),
                extra = startupExtra(runCatching { startupMedia(client.context) }.getOrNull()))),
                timestamp, noActiveCall = true) }
    }

    fun AndroidV2Capture.creationFailedImpl(errorName: String) {
            val timestamp = clock.wallTimestamp()
            submit {
                try { runtime.observe(EventPayload.SdkCreationFailed(SdkCreationFailedPayload(
                    CodedErrorInfo(errorName.take(MAX_PROVIDER_ID_LENGTH), "Native SDK initialization failed", "SDK_INITIALIZATION_FAILED"))), timestamp, noActiveCall = true) }
                finally { try { runtime.shutdown() } finally { scope.cancel() } }
            }
            ingressStopped.set(true)
            if (client.callReportV2 === sink) client.callReportV2 = null
            detachLifecycle()
            ingress.close()
    }

    fun AndroidV2Capture.devicesImpl(devices: List<V2AudioDevice>) {
            val timestamp = clock.wallTimestamp()
            submit {
                val next = devices.distinctBy { it.id }.take(MAX_DEVICE_COUNT)
                fun listed(device: V2AudioDevice) = ListedDevice(device.id, device.label,
                    if (device.input) DeviceKind.AUDIOINPUT else DeviceKind.AUDIOOUTPUT)
                val before = deviceInventory.orEmpty().associateBy { it.id }
                val after = next.associateBy { it.id }
                if (before == after && deviceInventory != null) return@submit
                runtime.observe(EventPayload.DeviceListChanged(DeviceListChangedPayload(next.map(::listed),
                    next.filter { it.id !in before }.map(::listed), deviceInventory.orEmpty().filter { it.id !in after }.map(::listed))),
                    timestamp)
                deviceInventory = next
                // t029: an inventory change re-measures both device-kind counts for every live
                // call even when the selected output did not change. A previously unknown
                // inventory (call count null) becomes measured here; the counts are the same
                // OS inventory for all of this client's calls, never a per-call guess.
                val measuredInput = next.count { it.input }.toDouble()
                val measuredOutput = next.count { !it.input }.toDouble()
                calls.values.forEach { call ->
                    call.measuredInputDeviceCount = measuredInput
                    call.measuredOutputDeviceCount = measuredOutput
                }
            }
    }

    fun AndroidV2Capture.outputDeviceImpl(device: V2AudioDevice) {
            val timestamp = clock.wallTimestamp()
            submit {
                if (outputDevice == device) return@submit
                outputDevice = device
                val measuredOutputCount = deviceCount { !it.input }
                calls.values.forEach { call -> call.measuredOutputDeviceCount = measuredOutputCount ?: call.measuredOutputDeviceCount }
                runtime.observe(EventPayload.OutputDeviceChanged(DeviceChangedPayload(DeviceInfo(device.id, device.label),
                    device_count = measuredOutputCount)), timestamp)
                // AudioManager communication output is shared by this client's concurrent calls.
                calls.values.forEach { call -> runtime.observe(EventPayload.CallMediaChanged(CallMediaChangedPayload(
                    listOf(MediaChange.OUTPUT_DEVICE), output_device_label = device.label,
                    output_device_count = measuredOutputCount)), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId) }
            }
    }

    fun AndroidV2Capture.socketFailedImpl(message: String, willRetry: Boolean, offlineRetry: Boolean) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                if (attemptOpened || attemptFailed) return@submit
                attemptFailed = true
                // JS parity (#2): an offline recovery attempt reports the session's canonical
                // connect error (code 45001, WebSocket closed before it could be established);
                // other failures keep the observed throwable identity.
                val errorInfo = if (offlineRetry)
                    CodedErrorInfo("SocketError", SOCKET_FAILED_CONNECT_MESSAGE, WEBSOCKET_CONNECTION_FAILED_CODE)
                else CodedErrorInfo("SocketError", message.take(MAX_DETAIL_LENGTH), WEBSOCKET_CONNECTION_FAILED)
                runtime.observe(EventPayload.SocketFailed(SocketFailedPayload(
                errorInfo,
                close_code = WEBSOCKET_ABNORMAL_CLOSURE, attempt = socketAttempts.coerceAtLeast(1.0),
                will_retry = willRetry, extra = buildJsonObject {
                    put("was_clean", false)
                    socketAt?.let { put("elapsed_ms", (observedAt - it).coerceAtLeast(0)) }
                    put("online", onlineNow())
                })), timestamp) }
    }

    /** JS navigator.onLine: the last observed validated-network fact (online until known otherwise). */
    private fun AndroidV2Capture.onlineNow(): Boolean = previousNetwork?.second ?: true

    fun AndroidV2Capture.gatewayCheckStartedImpl(id: String) {
            val timestamp = clock.wallTimestamp(); val began = clock.monotonicMs()
            submit {
                if (id in gatewayChecks || gatewayChecks.size >= MAX_GATEWAY_CHECKS) return@submit
                val check = GatewayCheck(++gatewayCheckCount, began, id.take(MAX_PROVIDER_ID_LENGTH)); gatewayChecks[id] = check
                runtime.observe(EventPayload.GatewayCheckStarted(GatewayCheckStartedPayload(check.number,
                    extra = buildJsonObject { put("rpc_id", check.rpcId) })), timestamp)
                scope.launch {
                    delay(GATEWAY_CHECK_TIMEOUT_MS)
                    submit expire@ {
                        val expired = gatewayChecks.remove(id) ?: return@expire
                        runtime.observe(EventPayload.GatewayCheckFailed(GatewayCheckFailedPayload(expired.number,
                            ErrorInfo("GatewayCheckError", "Gateway check timed out"), client.socketFailureWillRetry())),
                            clock.wallTimestamp())
                    }
                }
            }
    }

    fun AndroidV2Capture.gatewayCheckResultImpl(id: String, state: String, serverResult: String?) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                val check = gatewayChecks.remove(id) ?: return@submit
                val mapped = GatewayState.values().firstOrNull { it.name == state } ?: GatewayState.UNKNOWN
                runtime.observe(EventPayload.GatewayCheckSucceeded(GatewayCheckSucceededPayload(check.number, mapped, state,
                    (observedAt - check.began).coerceAtLeast(0).toDouble(), extra = buildJsonObject {
                        put("rpc_id", check.rpcId)
                        v2GatewayServerResult(serverResult)?.let { put("server_result", it) }
                    })), timestamp)
            }
    }

    fun AndroidV2Capture.gatewayCheckFailedImpl(id: String, message: String, willRetry: Boolean) {
            val timestamp = clock.wallTimestamp()
            submit {
                val check = gatewayChecks.remove(id) ?: return@submit
                runtime.observe(EventPayload.GatewayCheckFailed(GatewayCheckFailedPayload(check.number,
                    ErrorInfo("GatewayCheckError", message.take(MAX_DETAIL_LENGTH)), willRetry)), timestamp)
            }
    }

    fun AndroidV2Capture.networkImpl(type: String, online: Boolean, downlinkKbps: Int?) {
            val timestamp = clock.wallTimestamp()
            submit {
                val mapped = NetworkChangedPayloadNetworkType.values().firstOrNull { it.name == type } ?: NetworkChangedPayloadNetworkType.UNKNOWN
                val current = mapped to online
                if (current == previousNetwork) return@submit
                val previous = previousNetwork
                // JS parity: offline/online transitions name their trigger, and while a call is
                // active the shared fact is stamped with that call (recorder fan-out).
                val trigger = when {
                    previous == null -> "initial"
                    previous.second && !online -> "offline"
                    !previous.second && online -> "online"
                    else -> "connection_change"
                }
                // JS parity: downlink_mbps is the platform's downstream estimate (Android:
                // NetworkCapabilities.linkDownstreamBandwidthKbps); effective_type and rtt_ms have
                // no permission-free Android source and stay unset.
                runtime.observe(EventPayload.NetworkChanged(NetworkChangedPayload(previous == null, mapped, online,
                    downlink_mbps = downlinkKbps?.takeIf { online && it > 0 }?.let { it / KBPS_PER_MBPS },
                    extra = buildJsonObject {
                        put("trigger", trigger)
                        put("connection_type", type.lowercase(Locale.ROOT))
                    })), timestamp)
                previousNetwork = current
            }
    }

    fun AndroidV2Capture.authenticateImpl(type: String, identity: String?, secret: String?) {
            anonymousUpload = type == "anonymous"
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                login = resolveLoginType(type, identity)
                loginMethod = resolveLoginMethod(login, identity, secret)
                loginRpcId = null
                loginAt = observedAt; loginSucceededAt = null; loginAttempts++
                if (loginAttempts == 1.0) loginChainAt = observedAt
                updateSignalingContextForLogin()
                runtime.configure(credentialsFor(login, identity, secret))
                runtime.resumeTelemetry()
                // t027: canonical resume_session_id is the sessid asked to resume — the
                // reconnect login re-sends the prior server session; a first login has
                // nothing to resume, so it stays null (never the freshly generated id).
                runtime.observe(EventPayload.LoginStarted(LoginStartedPayload(loginMethod, reconnect,
                    resume_session_id = if (reconnect) client.sessid.takeIf { it.isNotBlank() } else null,
                    extra = buildJsonObject {
                        put("attempt", loginAttempts)
                        announcedLoginRpc?.let { put("rpc_id", it) }
                    })), timestamp)
                announcedLoginRpc = null
            }
    }

    private fun resolveLoginType(type: String, identity: String?): LoginType = when {
        type == "token" -> LoginType.TOKEN
        type == "anonymous" -> LoginType.ANONYMOUS
        identity?.startsWith("gencred") == true -> LoginType.GENCRED
        else -> LoginType.SIP_CREDENTIALS
    }

    private fun resolveLoginMethod(login: LoginType, identity: String?, secret: String?): LoginMethod = when (login) {
        LoginType.TOKEN -> LoginMethod.Token()
        LoginType.ANONYMOUS -> LoginMethod.Anonymous(secret ?: "unknown", identity ?: "unknown")
        LoginType.GENCRED -> LoginMethod.Gencred(identity ?: "")
        else -> LoginMethod.SipCredentials(identity ?: "")
    }

    // t027: a reconnect login preserves this connection's generation and
    // this instance's voice_sdk_id (both client-owned; the next
    // CLIENT_READY re-confirms them). The server-issued session id is
    // cleared until the gateway re-registers, so metric samples stay
    // refused until the session is actually confirmed again.
    private suspend fun AndroidV2Capture.updateSignalingContextForLogin() {
        if (reconnect && login != LoginType.ANONYMOUS) {
            runtime.updateSignalingContext(lastSignaledGeneration, lastSignaledVoiceSdkId, null, login)
        } else {
            runtime.updateSignalingContext(null, null, null, login)
        }
    }

    // Anonymous transitions clear prior account credentials before any new frames.
    private fun credentialsFor(login: LoginType, identity: String?, secret: String?): JsonObject? = when (login) {
        LoginType.ANONYMOUS -> null
        LoginType.TOKEN -> buildJsonObject { put("login_token", secret ?: "") }
        else -> buildJsonObject { put("login", identity ?: ""); put("passwd", secret ?: "") }
    }

    fun AndroidV2Capture.connectChainStartedImpl() {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit { ensureChain(observedAt) }
    }

    fun AndroidV2Capture.socketStartingImpl(url: String, finalUrl: String, region: String?, resumeVoiceSdkId: String?) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                ensureChain(observedAt)
                if (firstSocketStartedAt == null) firstSocketStartedAt = observedAt
                socketAt = observedAt; socketAttempts++; socketClosed = false; attemptOpened = false; attemptFailed = false
                framesSent = 0; framesReceived = 0; lastFrameSentAt = null; lastFrameReceivedAt = null
                reconnect = connectedOnce
                // V2 parity (#5): url is the configured ws/wss target without the query; the
                // query (voice_sdk_id, rtc_ip, rtc_port) travels only in final_url, so the
                // rtc endpoint is parsed from there.
                val (rtcIp, rtcPort) = parseRtcEndpoint(finalUrl)
                runtime.observe(EventPayload.SocketConnectStarted(SocketConnectStartedPayload(url, finalUrl,
                    region = region, rtc_ip = rtcIp, rtc_port = rtcPort,
                    resume_voice_sdk_id = resumeVoiceSdkId?.takeIf { it.isNotBlank() },
                    use_canary_server = false,
                    skip_last_voice_sdk_id = false, skip_trailing = false, is_reconnect = reconnect,
                    extra = buildJsonObject { put("attempt", socketAttempts); put("online", onlineNow()) })), timestamp)
            }
    }

    fun AndroidV2Capture.socketOpenedImpl(url: String, finalUrl: String, region: String?, resumeVoiceSdkId: String?,
            protocol: String, extensions: String) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                openedAt = observedAt; connectedOnce = true; socketClosed = false; attemptOpened = true
                val resolved = parseRtcEndpoint(finalUrl).let { parsed ->
                    if (parsed.first == null && parsed.second == null) parseRtcEndpoint(url) else parsed
                }
                runtime.observe(EventPayload.SocketConnected(SocketConnectedPayload(url, finalUrl,
                    region = region, rtc_ip = resolved.first, rtc_port = resolved.second,
                    resume_voice_sdk_id = resumeVoiceSdkId?.takeIf { it.isNotBlank() },
                    use_canary_server = false,
                    skip_last_voice_sdk_id = false, skip_trailing = false,
                    connect_duration_ms = (observedAt - (socketAt ?: observedAt)).toDouble(),
                    // JS parity (#6): ws.protocol / ws.extensions are "" when the server sent none.
                    extra = buildJsonObject {
                        put("attempt", socketAttempts)
                        put("protocol", protocol)
                        put("extensions", extensions)
                    })), timestamp)
            }
    }

    fun AndroidV2Capture.socketClosedImpl(code: Int?, reason: String?, failed: Boolean, byClient: Boolean, willReconnect: Boolean?,
                                          wasClean: Boolean?, bufferedBytes: Long?) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                if (socketClosed) return@submit
                socketClosed = true
                if (failed && !attemptOpened) return@submit
                runtime.observe(EventPayload.SocketClosed(SocketClosedPayload(code?.toDouble(), reason,
                    if (byClient) SocketClosedPayloadClosedBy.CLIENT else if (failed) SocketClosedPayloadClosedBy.NETWORK else SocketClosedPayloadClosedBy.SERVER,
                    (observedAt - (openedAt ?: observedAt)).toDouble(),
                    will_reconnect = willReconnect,
                    // JS parity (socketEnded): the socket's traffic and the transport state at close.
                    extra = buildJsonObject {
                        wasClean?.let { put("was_clean", it) }
                        put("frames_sent", framesSent)
                        put("frames_received", framesReceived)
                        lastFrameReceivedAt?.let { put("since_last_received_ms", (observedAt - it).coerceAtLeast(0)) }
                        lastFrameSentAt?.let { put("since_last_sent_ms", (observedAt - it).coerceAtLeast(0)) }
                        bufferedBytes?.let { put("buffered_amount", it) }
                        put("online", onlineNow())
                    })), timestamp)
            }
    }

    fun AndroidV2Capture.signalingWriteStartedImpl(text: String) {
            val id = loginRequestId(text) ?: return
            submit { loginRpcId = id }
    }

    fun AndroidV2Capture.signalingWriteRejectedImpl(text: String) {
            val id = loginRequestId(text) ?: return
            submit { if (loginRpcId == id) loginRpcId = null }
    }

    fun AndroidV2Capture.signalingFrameImpl(text: String, outbound: Boolean) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                if (outbound) { framesSent++; lastFrameSentAt = observedAt } else { framesReceived++; lastFrameReceivedAt = observedAt }
            }
            if (text.toByteArray(Charsets.UTF_8).size > MAX_SIGNALING_BYTES) {
                dropped.incrementAndGet()
            } else {
                val raw = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null }
                if (raw != null) submit {
                    val id = (raw["id"] as? JsonPrimitive)?.contentOrNull
                    val result = raw["result"] as? JsonObject
                    // Authentication and gateway registration are separate boundaries.
                    // Only the response to the accepted current login RPC proves auth.
                    if (isLoginSuccessResponse(outbound, id, raw, result)) {
                        loginRpcId = null
                        loginSucceededAt = observedAt
                        runtime.observe(EventPayload.LoginSucceeded(LoginSucceededPayload(loginMethod, reconnect,
                            (observedAt - (loginAt ?: observedAt)).coerceAtLeast(0).toDouble(),
                            // JS parity: the server's whole login result goes under extra.
                            extra = buildJsonObject {
                                put("attempt", loginAttempts)
                                if (result != null && result.isNotEmpty()) put("server_result", result)
                            })), timestamp)
                    }
                    // JS parity: client_ready reports the REGED answer's params.
                    val params = result?.get("params") as? JsonObject
                    if (!outbound && !raw.containsKey("error") &&
                        (params?.get("state") as? JsonPrimitive)?.contentOrNull == "REGED") {
                        readyParams = params
                    }
                    runtime.observe(EventPayload.SignalingMessage(SignalingMessagePayload(
                    if (outbound) SignalingMessagePayloadDirection.SENT else SignalingMessagePayloadDirection.RECEIVED,
                    // V2 parity gap #7: the telemetry copy redacts the Android push token; the
                    // frame actually sent to the server is the untouched raw JSON.
                    V2SignalingRedaction.sanitized(raw))), timestamp)
                    inviteAccepted(outbound, raw, result, timestamp) }
            }
    }

    /** JS parity (E1): the server's invite reply moves an outbound call from requesting to trying. */
    private suspend fun AndroidV2Capture.inviteAccepted(outbound: Boolean, raw: JsonObject, result: JsonObject?, timestamp: String) {
        val accepted = !outbound && !raw.containsKey("error") &&
            (result?.get("message") as? JsonPrimitive)?.contentOrNull == INVITE_ACCEPTED_MESSAGE
        val callId = if (accepted) (result?.get("callID") as? JsonPrimitive)?.contentOrNull else null
        // JS: only a call still requesting moves; media/answer may already have moved it on.
        val call = callId?.let { id ->
            calls.values.firstOrNull { it.lease.callId == id && !it.inbound && it.terminal == null && it.state == CallState.REQUESTING }
        } ?: return
        with(CallIngressOps) { observeCallState(call, CallState.TRYING, CallState.REQUESTING, timestamp) }
        call.state = CallState.TRYING
    }

    fun AndroidV2Capture.isLoginSuccessResponse(outbound: Boolean, id: String?, raw: JsonObject, result: JsonObject?): Boolean =
        isCurrentLoginAttempt(outbound, id) && isAcceptedLoginResult(raw, result)


    fun AndroidV2Capture.isCurrentLoginAttempt(outbound: Boolean, id: String?): Boolean =
        !outbound && id != null && id == loginRpcId


    fun AndroidV2Capture.isAcceptedLoginResult(raw: JsonObject, result: JsonObject?): Boolean =
        (result?.get("message") as? JsonPrimitive)?.contentOrNull == "logged in" &&
            !raw.containsKey("error") && loginSucceededAt == null


    fun AndroidV2Capture.logImpl(level: String, message: String) {
            val timestamp = clock.wallTimestamp()
            if (message.toByteArray(Charsets.UTF_8).size > MAX_SIGNALING_BYTES) { dropped.incrementAndGet(); return }
            val parsed = mapLogEntryLevel(level) ?: return
            submit { runtime.observe(EventPayload.Logs(LogEntry(parsed, V2LogCategories.categorize(parsed, message), message)), timestamp) }
    }

    /** JS logs.level vocabulary is debug/info/warn/error; Android trace/VERBOSE maps to debug (#12). */
    private fun mapLogEntryLevel(level: String): LogEntryLevel? = when (level.uppercase(Locale.ROOT)) {
        "TRACE", "VERBOSE" -> LogEntryLevel.DEBUG
        "DEBUG" -> LogEntryLevel.DEBUG
        "INFO" -> LogEntryLevel.INFO
        "WARN", "WARNING" -> LogEntryLevel.WARN
        "ERROR" -> LogEntryLevel.ERROR
        else -> null
    }

    fun AndroidV2Capture.rpcFailedImpl(id: String?, code: Int?, message: String, willRetry: Boolean) {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit {
                if (id == null || id != loginRpcId) return@submit
                loginRpcId = null
                runtime.observe(EventPayload.LoginFailed(LoginFailedPayload(loginMethod, reconnect,
                    CodedErrorInfo("LoginError", message.take(MAX_SIGNALING_BYTES), "LOGIN_FAILED", server_code = code?.toString()),
                    will_retry = willRetry, extra = buildJsonObject {
                        put("attempt", loginAttempts)
                        loginAt?.let { put("duration_ms", (observedAt - it).coerceAtLeast(0)) }
                    })), timestamp)
            }
    }

    fun AndroidV2Capture.appStateImpl(background: Boolean) {
            val timestamp = clock.wallTimestamp()
            submit {
                val next = if (background) AppState.BACKGROUND else AppState.FOREGROUND
                if (appState != next) {
                    runtime.observe(EventPayload.AppStateChanged(AppStateChangedPayload(next, appState,
                        extra = buildJsonObject { put("trigger", if (background) "on_stop" else "on_start") })), timestamp)
                    appState = next
                }
            }
    }

    /**
     * JS parity: the state at attach is the baseline, not a change (JS reads it at creation
     * and reports transitions only). A foreground start is the runtime's default and stays
     * silent; a background start is still reported, as it changes the sender's retry policy.
     */
    fun AndroidV2Capture.appStateSeedImpl(background: Boolean) {
            submit { if (appState == null && !background) appState = AppState.FOREGROUND }
    }

    fun AndroidV2Capture.readyImpl() {
            val timestamp = clock.wallTimestamp(); val observedAt = clock.monotonicMs()
            submit { reportReadiness(observedAt, timestamp) }
    }

    // JS parity: readiness is only reported for a matching successful
    // login; duplicates for the same attempt are suppressed.
    private suspend fun AndroidV2Capture.reportReadiness(observedAt: Long, timestamp: String) {
        if (loginAt == null || loginSucceededAt == null || readyAttempt == loginAttempts) return
        readyAttempt = loginAttempts
        val params = readyParams; readyParams = null
        val readyExtra = readyExtraFrom(params)
        observeClientReady(timestamp, readyExtra)
        observeSessionTimings(observedAt, timestamp, readyElapsed())
        firstTimingsEmitted = true
        chainStartedAt = null
        // JS parity (#3): the reattached leg's recovering -> active follows client_ready
        // and session_timings; an earlier activation is flushed here.
        calls.values.filter { call -> call.pendingActiveAfterReady }.forEach { call ->
            call.pendingActiveAfterReady = false
            with(CallIngressOps) { emitDeferredActive(call, observedAt, timestamp) }
        }
    }

    private fun readyExtraFrom(params: JsonObject?): JsonObject? {
        val p = params ?: return null
        return buildJsonObject {
            (p["call_report_id"] as? JsonPrimitive)?.contentOrNull?.let { put("call_report_id", it) }
            (p["state"] as? JsonPrimitive)?.contentOrNull?.let { put("gateway_state", it) }
            if (p.isNotEmpty()) put("server_result", p)
        }.takeIf { it.isNotEmpty() }
    }

    private suspend fun AndroidV2Capture.observeClientReady(timestamp: String, readyExtra: JsonObject?) {
        runtime.observe(EventPayload.ClientReady(ClientReadyPayload(reconnect, null, false, null,
            calls.values.map { it.lease.callId }, extra = readyExtra)), timestamp)
    }

    private fun AndroidV2Capture.readyElapsed(): Double? =
        loginSucceededAt?.let { it - (loginChainAt ?: loginAt ?: it) }?.coerceAtLeast(0)?.toDouble()

    private suspend fun AndroidV2Capture.observeSessionTimings(observedAt: Long, timestamp: String, elapsed: Double?) {
        runtime.observe(EventPayload.SessionTimings(SessionTimingsPayload(reconnect,
            (observedAt - client.callReportV2CreatedAtMs).toDouble(),
            chainStartedAt?.let { (observedAt - it).toDouble() } ?: (observedAt - (socketAt ?: observedAt)).toDouble(),
            app_wait_ms = if (!firstTimingsEmitted) appWaitMs else null,
            socket_connect_ms = openedAt?.let { opened ->
                (firstSocketStartedAt ?: socketAt)?.let { (opened - it).toDouble() } },
            login_ms = elapsed,
            login_to_ready_ms = loginSucceededAt?.let { (observedAt - it).coerceAtLeast(0).toDouble() },
            socket_attempts = socketAttempts, login_attempts = loginAttempts)), timestamp)
    }

    fun AndroidV2Capture.gatewayImpl(state: String, source: String?) {
            val timestamp = clock.wallTimestamp()
            submit {
                val mapped = GatewayState.values().firstOrNull { it.name == state } ?: GatewayState.UNKNOWN
                runtime.observe(EventPayload.GatewayState(GatewayStatePayload(mapped, state, previousGateway,
                    extra = buildJsonObject { source?.let { put("source", it) } })), timestamp)
                previousGateway = mapped
            }
    }

    fun AndroidV2Capture.disposeImpl() {
            ingressStopped.set(true)
            if (client.callReportV2 === sink) client.callReportV2 = null
            detachLifecycle()
            ingress.cancel()
            // Immediate revocation: do not drain already queued old-account observations.
            scope.cancel()
    }

    fun AndroidV2Capture.ensureChain(observedAt: Long) {
            if (chainStartedAt != null) return
            socketAttempts = 0.0
            loginAttempts = 0.0
            readyAttempt = -1.0
            chainStartedAt = observedAt
            firstSocketStartedAt = null
            openedAt = null
            loginChainAt = null
            loginAt = null
            loginSucceededAt = null
            if (!emittedAppWait) {
                emittedAppWait = true
                appWaitMs = (observedAt - client.callReportV2CreatedAtMs).coerceAtLeast(0).toDouble()
            }
        }

    fun AndroidV2Capture.loginRequestId(text: String): String? {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_SIGNALING_BYTES) return null
        val raw = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null }
        val method = (raw?.get("method") as? JsonPrimitive)?.contentOrNull
        return if (method in listOf("login", "telnyx_rtc.login", "anonymous_login", "telnyx_rtc.anonymous_login"))
            (raw?.get("id") as? JsonPrimitive)?.contentOrNull else null
    }
    }
    /** Push/native-push observation and pending-push-lease ingress implementations. */
    private object PushIngressOps {

    fun AndroidV2Capture.missedEndReason(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?): CallEndReason =
        when {
            isMissedBusyTermination(terminated) -> CallEndReason.BUSY
            isMissedRejectedTermination(terminated) -> CallEndReason.REJECTED
            isMissedNoAnswerTermination(terminated) -> CallEndReason.NO_ANSWER
            isMissedRemoteCancel(terminated) || isMissedNormalClearing(terminated) -> CallEndReason.REMOTE_HANGUP
            (terminated?.sipCode ?: 0) >= MISSED_FAILED_SIP_CODE_MIN -> CallEndReason.FAILED
            else -> CallEndReason.CANCELLED
        }

    fun AndroidV2Capture.isMissedBusyTermination(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) =
        terminated?.cause?.uppercase(Locale.ROOT) == "USER_BUSY" || terminated?.causeCode == CAUSE_CODE_USER_BUSY ||
            terminated?.sipCode in BUSY_SIP_CODES

    fun AndroidV2Capture.isMissedRejectedTermination(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) =
        terminated?.cause?.uppercase(Locale.ROOT) == "CALL_REJECTED" ||
            terminated?.causeCode == CAUSE_CODE_CALL_REJECTED || terminated?.sipCode == SIP_CODE_CALL_REJECTED

    fun AndroidV2Capture.isMissedNoAnswerTermination(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) =
        terminated?.cause?.uppercase(Locale.ROOT) in listOf("NO_USER_RESPONSE", "NO_ANSWER") ||
            terminated?.causeCode in listOf(CAUSE_CODE_NO_USER_RESPONSE, CAUSE_CODE_NO_ANSWER) ||
            terminated?.sipCode in NO_ANSWER_SIP_CODES

    fun AndroidV2Capture.isMissedRemoteCancel(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) =
        terminated?.cause?.uppercase(Locale.ROOT) == "ORIGINATOR_CANCEL" ||
            terminated?.causeCode == CAUSE_CODE_ORIGINATOR_CANCEL ||
            terminated?.sipCode == CAUSE_CODE_ORIGINATOR_CANCEL

    fun AndroidV2Capture.isMissedNormalClearing(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) =
        terminated?.cause?.uppercase(Locale.ROOT) == "NORMAL_CLEARING" ||
            terminated?.causeCode == CAUSE_CODE_NORMAL_CLEARING

    fun AndroidV2Capture.newObservationId(): String = java.util.UUID.randomUUID().toString()

    fun AndroidV2Capture.measuredStageDuration(observation: CallReportV2NativePushObservation, occurredAtMs: Long): Double? =
        when (observation) {
            is CallReportV2NativePushObservation.PushNotification ->
                pushProcessingDuration(observation.stage, observation.push?.pushId, occurredAtMs)
            is CallReportV2NativePushObservation.PushAttachment ->
                pushAttachmentDuration(observation.stage, observation.attemptId, occurredAtMs)
            else -> null
        }

    fun AndroidV2Capture.pushProcessingDuration(stage: String?, pushId: String?, occurredAtMs: Long): Double? =
        when (stage) {
            CallReportV2NativePushObservation.STAGE_PROCESSING_STARTED -> {
                pushProcessingBeganAt = if (pushId != null) Pair(pushId, occurredAtMs) else null
                null
            }
            CallReportV2NativePushObservation.STAGE_PROCESSING_RESULT -> {
                val began = pushProcessingBeganAt
                    ?.takeIf { pushId != null && it.first == pushId }?.second
                pushProcessingBeganAt = null
                began?.let { (occurredAtMs - it).coerceAtLeast(0).toDouble() }
            }
            else -> null
        }

    fun AndroidV2Capture.pushAttachmentDuration(stage: String?, attemptId: String?, occurredAtMs: Long): Double? =
        when (stage) {
            CallReportV2NativePushObservation.ATTACHMENT_STARTED -> attemptId?.let { attach ->
                attachBeganAt[attach] = occurredAtMs
                if (attachBeganAt.size > MAX_PENDING_ATTACH_BEGINS) attachBeganAt.remove(attachBeganAt.keys.first())
                null
            }
            CallReportV2NativePushObservation.ATTACHMENT_RESULT ->
                attemptId?.let { attach -> attachBeganAt.remove(attach) }
                    ?.let { (occurredAtMs - it).coerceAtLeast(0).toDouble() }
            else -> null
        }

    fun AndroidV2Capture.formatOccurrence(epochMs: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(epochMs))

    fun AndroidV2Capture.pushObservationImpl(observation: CallReportV2NativePushObservation, token: V2CaptureToken?, occurrenceEpochMs: Long?) {
            if (!NATIVE_V2_TYPED_PUSH_SUPPORTED) {
                reportTypedPushUnavailable()
                return
            }
            // Occurrence identity is captured on the reporting boundary, before any async hop:
            // the fact snapshot is immutable and staging state is owned by the serialized worker.
            val occurredAtMs = clock.monotonicMs()
            val occurredAt = occurrenceEpochMs?.let { formatOccurrence(it) } ?: clock.wallTimestamp()
            val stateResolved = resolveFallbackAppState(observation, occurrenceEpochMs)
            val resolved = withCompletedPushContext(stateResolved)
            if (resolved.correlatedProvider == "fcm") client.observePushProviderFcm()
            val family = resolved.wireFamily()
            val snapshot = try {
                resolved.wirePayload { newObservationId() }
            } catch (_: kotlinx.serialization.SerializationException) {
                return
            }
            submit {
                observeResolvedPush(resolved, family, snapshot, token, occurrenceEpochMs, occurredAtMs, occurredAt)
            }
    }

    private fun AndroidV2Capture.reportTypedPushUnavailable() {
        // Occurrence of the capability note itself, before any async hop.
        val unavailableAt = clock.wallTimestamp()
        submit {
            if (typedNativePushUnavailableReported) return@submit
            typedNativePushUnavailableReported = true
            runtime.observe(EventPayload.Logs(LogEntry(LogEntryLevel.INFO, LogCategory.GENERAL,
                "native_push_typed_unavailable", buildJsonObject {
                    put("source", "android_sdk")
                    put("message", "typed native push telemetry is unavailable in this observability runtime")
                })), unavailableAt, noActiveCall = true)
        }
    }

    private fun AndroidV2Capture.resolveFallbackAppState(observation: CallReportV2NativePushObservation, occurrenceEpochMs: Long?): CallReportV2NativePushObservation {
        if (occurrenceEpochMs != null) return observation
        return observation.withFallbackAppState(when (appState) {
            AppState.BACKGROUND -> APP_STATE_BACKGROUND
            AppState.FOREGROUND -> APP_STATE_FOREGROUND
            else -> null
        })
    }

    // One delivery, one complete push context: later observations of the same push_id
    // reuse the fields its receipt observed (protobuf requires all of them).
    private fun AndroidV2Capture.withCompletedPushContext(stateResolved: CallReportV2NativePushObservation): CallReportV2NativePushObservation {
        return synchronized(knownPushContexts) {
            val incoming = stateResolved.pushContext
            val known = incoming?.pushId?.let { knownPushContexts[it] }
            val completed = stateResolved.withCompletedPush(known)
            if (isCompletePushContext(completed, incoming)) {
                rememberPushContext(completed)
            }
            completed
        }
    }

    private fun AndroidV2Capture.isCompletePushContext(completed: CallReportV2NativePushObservation,
        incoming: CallReportV2NativePushObservation.Push?): Boolean {
        val ctx = completed.pushContext
        return ctx?.pushId != null && incoming?.provider != null && incoming.channel != null
    }

    private fun AndroidV2Capture.rememberPushContext(completed: CallReportV2NativePushObservation) {
        val ctx = completed.pushContext ?: return
        val pushId = ctx.pushId ?: return
        knownPushContexts[pushId] = ctx
        while (knownPushContexts.size > MAX_KNOWN_PUSH_CONTEXTS) knownPushContexts.remove(knownPushContexts.keys.first())
    }

    private suspend fun AndroidV2Capture.observeResolvedPush(resolved: CallReportV2NativePushObservation, family: String, snapshot: JsonObject,
        token: V2CaptureToken?, occurrenceEpochMs: Long?, occurredAtMs: Long, occurredAt: String) {
        val call = token?.let { calls[it] }
        // A stale owner or lease drops; it never falls back to another call.
        if (token != null && call == null) return
        // Durations pair only SDK-captured boundaries (wall + monotonic taken together).
        // A host-reported observation with a backdated genuine callback time has no known
        // callback monotonic, so no duration is computed from report arrival; an explicit
        // duration the host supplied is preserved as-is.
        val measured = if (occurrenceEpochMs == null) measuredStageDuration(resolved, occurredAtMs) else null
        val payloadJson = payloadWithMeasuredDuration(snapshot, measured)
        // Decoded once; every per-call copy below reuses this exact payload and identity.
        val decoded = decodeNativePushV2(family, payloadJson) ?: return
        when {
            call != null -> runtime.observe(decoded, occurredAt, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
            observeForPendingLease(decoded, occurredAt) -> Unit
            else -> fanoutToActiveCalls(decoded, occurredAt)
        }
    }

    private fun AndroidV2Capture.payloadWithMeasuredDuration(snapshot: JsonObject, measured: Double?): String {
        if (measured == null || snapshot.containsKey("duration_ms")) return snapshot.toString()
        return buildJsonObject {
            snapshot.forEach { (key, value) -> put(key, value) }
            put("duration_ms", measured)
        }.toString()
    }

    // Pre-call push families belong to the push call the SDK is processing: the
    // pending lease carries the push metadata call_id, so the envelope carries
    // ids.call_id from the push metadata instead of fanning out to unrelated
    // active calls or staying empty.
    private suspend fun AndroidV2Capture.observeForPendingLease(decoded: EventPayload, occurredAt: String): Boolean {
        val lease = pendingPushLease ?: return false
        if (decoded is EventPayload.CallAction) pendingPushActionEmitted = true
        runtime.observe(decoded, occurredAt, lease)
        return true
    }

    private suspend fun AndroidV2Capture.fanoutToActiveCalls(decoded: EventPayload, occurredAt: String) {
        val activeCalls = calls.values.toList()
        if (activeCalls.isEmpty()) {
            runtime.observe(decoded, occurredAt, noActiveCall = true)
            return
        }
        activeCalls.forEach { active ->
            runtime.observe(decoded, occurredAt, active.lease, telnyxLegId = active.legId, telnyxSessionId = active.providerSessionId)
        }
    }

    fun AndroidV2Capture.pushPendingCallImpl(callId: java.util.UUID) {
            submit {
                if (pendingPushCallId == callId) return@submit
                // A newer push replaces the previous pending call: the previous pending lease
                // is finished as a missed call (it never reached a real Call), exactly once.
                releasePendingMissed(terminated = null)
                pendingPushCallId = callId
                pendingPushBeganAt = clock.monotonicMs()
                pendingPushLease = runtime.beginCall(callId.toString())
                pendingPushActionEmitted = false
            }
    }

    fun AndroidV2Capture.releasePendingPushCallImpl(resolved: Boolean,
            terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) {
            submit {
                if (resolved) {
                    // The real signaling call took over: keep the lease lifecycle untouched
                    // (a same-id started() already superseded it; a different id stays until
                    // the runtime releases it) and stop attributing pre-call push families.
                    pendingPushCallId = null
                    pendingPushLease = null
                    pendingPushBeganAt = null
                    pendingPushActionEmitted = false
                    return@submit
                }
                releasePendingMissed(terminated)
                pendingPushCallId = null
                pendingPushLease = null
                pendingPushBeganAt = null
            }
    }

    fun AndroidV2Capture.releasePendingPushCallAsCleanupImpl() {
            submit {
                pendingPushActionEmitted = true
                releasePendingMissed(terminated = null)
                pendingPushCallId = null
                pendingPushLease = null
                pendingPushBeganAt = null
                pendingPushActionEmitted = false
            }
    }

    suspend fun AndroidV2Capture.releasePendingMissed(terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) {
            val lease = pendingPushLease ?: return
            pendingPushLease = null
            val actionEmitted = pendingPushActionEmitted
            pendingPushActionEmitted = false
            val timestamp = clock.wallTimestamp()
            // A push-only call that never became a real Call never emitted call_started, so
            // the backend has no direction. Emit the inbound start on this lease exactly
            // once, before the decline action and the end record. A lease adopted by a real
            // Call already carries call_started from started(), so it never reaches here.
            emitPendingPushStart(timestamp, lease)
            if (NATIVE_V2_TYPED_PUSH_SUPPORTED && !actionEmitted) {
                val actionJson = buildJsonObject {
                    put("action", CallReportV2NativePushObservation.CALL_ACTION_DECLINE)
                    put("observation_source", CallReportV2NativePushObservation.SOURCE_SDK_ENTRY)
                    put("observation_id", newObservationId())
                }.toString()
                decodeNativePushV2("call_action", actionJson)?.let { runtime.observe(it, timestamp, lease) }
            }
            val endedAt = clock.monotonicMs()
            val totals = runCatching { runtime.callTotals(lease) }.getOrNull()
            val zero = com.telnyx.webrtc.mobile.shared.observability.contract.v2.CallTotals(
                in_packets = 0.0, in_bytes = 0.0, in_lost = 0.0, in_discarded = 0.0, out_packets = 0.0,
                out_bytes = 0.0, pair_changes = 0.0)
            runtime.observe(EventPayload.CallEnded(CallEndedPayload(
                end_reason = missedEndReason(terminated), cause = terminated?.cause,
                cause_code = terminated?.causeCode?.toDouble(), sip_code = terminated?.sipCode?.toDouble(),
                sip_reason = terminated?.sipReason, last_state = CallState.NEW, answered = false,
                duration_ms = (endedAt - (pendingPushBeganAt ?: endedAt)).coerceAtLeast(0).toDouble(),
                metrics_samples = 0.0, totals = totals?.toCallTotals() ?: zero)), timestamp, lease)
        }

    suspend fun AndroidV2Capture.emitPendingPushStart(timestamp: String, lease: V2CallLease) {
            runtime.observe(EventPayload.CallStarted(CallStartedPayload(CallOptions(
                direction = CallOptionsDirection.INBOUND,
                caller_number = null, caller_name = null, destination_number = null,
                audio = BooleanOrConstraints.Enabled(true), video = BooleanOrConstraints.Enabled(false),
                trickle_ice = false, force_relay_candidate = null, prefetch_ice_candidates = null,
                keep_connection_alive_on_socket_close = null, custom_ice_servers = false,
                ice_servers_count = 0.0, use_stereo = null, use_sdp_as_bandwidth = null,
                remote_element_provided = null, local_element_provided = null, mic_id_provided = false,
                speaker_id_provided = null, camera_id_provided = null, is_reattach = false,
                preferred_codecs = null, custom_header_names = null),
                buildJsonObject {}, sdk_options = v2CallSdkOptions())), timestamp, lease)
            runtime.observe(EventPayload.CallState(CallStatePayload(CallState.NEW)), timestamp, lease)
        }

    fun AndroidV2Capture.pushEventImpl(event: CallReportV2PushEvent) {
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(event.observedAtEpochMs))
            submit {
                if (!observedPushOrigins.add(event.fact to event.originId)) return@submit
                if (observedPushOrigins.size > MAX_PUSH_ORIGIN_HISTORY) observedPushOrigins.remove(observedPushOrigins.first())
                // Attach failures are final in the current flow (BYE follows); report them as errors,
                // not milestones. Milestones stay INFO. No other fact uses ERROR today.
                val level = when (event.fact) {
                    CallReportV2PushEvent.Fact.PUSH_ATTACH_FAILED -> LogEntryLevel.ERROR
                    else -> LogEntryLevel.INFO
                }
                runtime.observe(EventPayload.Logs(LogEntry(level, LogCategory.CONNECTION,
                    event.fact.name.lowercase(Locale.ROOT), buildJsonObject {
                        put("fact", event.fact.name.lowercase(Locale.ROOT)); put("fact_version", 1)
                        put("source", "android_native"); put("call_id", event.callId.toString())
                        put("origin_id", event.originId.toString()); put("observed_at_epoch_ms", event.observedAtEpochMs)
                        put("observed_at_monotonic_ms", event.observedAtMonotonicMs)
                        put("clock_domain", "android_elapsed_realtime")
                        event.action?.let { put("action", it.name.lowercase(Locale.ROOT)) }
                        event.messageKind?.let { put("message_kind", it.name.lowercase(Locale.ROOT)) }
                        event.reason?.let { put("reason", it.name.lowercase(Locale.ROOT)) }
                    })), timestamp, noActiveCall = true)
            }
    }

    fun AndroidV2Capture.nativeFactImpl(fact: V2NativeFact, token: V2CaptureToken?) {
            val (name, value) = nativeFactName(fact)
            val timestamp = clock.wallTimestamp()
            submit {
                val call = token?.let { calls[it] }
                if (token != null && call == null) return@submit
                if (fact is V2NativeFact.MicrophoneMuteSet && call != null) {
                    runtime.observe(micMuteChanged(fact), timestamp, call.lease, telnyxLegId = call.legId, telnyxSessionId = call.providerSessionId)
                    call.muted = fact.muted
                    with(CallIngressOps) { emitAudioArea(call, timestamp) }
                }
                // Native-only facts use canonical logs with structured details, not invented V2 events.
                runtime.observe(EventPayload.Logs(LogEntry(LogEntryLevel.INFO, LogCategory.MEDIA,
                    name, nativeFactDetails(fact, name, value))),
                    timestamp, call?.lease, noActiveCall = token == null)
            }
    }

    private fun nativeFactName(fact: V2NativeFact): Pair<String, String> = when (fact) {
        is V2NativeFact.MicrophoneMuteSet -> "microphone_mute_set" to fact.muted.toString()
        is V2NativeFact.SpeakerphoneRequested -> "speakerphone_requested" to fact.enabled.toString()
        is V2NativeFact.AudioOutputRequested -> "audio_output_requested" to fact.device.name
        V2NativeFact.PushMetadataProcessed -> "push_metadata_processed" to "received_by_sdk"
        is V2NativeFact.MicrophonePermission -> "microphone_permission_observed" to fact.granted.toString()
        is V2NativeFact.MicrophoneSystemMute -> "microphone_system_mute_observed" to fact.muted.toString()
    }

    private fun micMuteChanged(fact: V2NativeFact.MicrophoneMuteSet): EventPayload {
        val extra = buildJsonObject { put("microphone_muted_by_sdk", fact.muted) }
        return EventPayload.CallMediaChanged(CallMediaChangedPayload(listOf(MediaChange.INPUT_DEVICE), extra = extra))
    }

    private fun nativeFactDetails(fact: V2NativeFact, name: String, value: String): JsonObject = buildJsonObject {
        put("value", value); put("source", "android_sdk")
        if (fact is V2NativeFact.MicrophonePermission || fact is V2NativeFact.MicrophoneSystemMute) {
            put("fact", name); put("fact_version", 1); put("scope", "app")
            put("source", "android_os")
        }
        if (fact is V2NativeFact.MicrophonePermission) put("granted", fact.granted)
        if (fact is V2NativeFact.MicrophoneSystemMute) put("muted", fact.muted)
    }
    }



    private val sink: CallReportV2Ingress = object : CallReportV2Ingress {
        override fun error(error: com.telnyx.webrtc.sdk.model.TelnyxError, token: V2CaptureToken?) = with(SessionIngressOps) { errorImpl(error, token) }

        override fun warning(warning: com.telnyx.webrtc.sdk.model.TelnyxWarning, token: V2CaptureToken?,
            measurement: V2WarningMeasurement?, extra: Map<String, String>) =
            with(SessionIngressOps) { warningImpl(warning, token, measurement, extra) }

        override suspend  fun awaitDrain(timeoutMs: Long) = with(SessionIngressOps) { awaitDrainImpl(timeoutMs) }

        override suspend fun capturedFrames(): List<String> = this@AndroidV2Capture.capturedFrames()

        override fun retarget(requested: CallReportV2Config, guard: () -> Boolean, onApplied: () -> Unit, onRejected: (Throwable) -> Unit) = with(SessionIngressOps) { retargetImpl(requested, guard, onApplied, onRejected) }

        override fun pushObservation(observation: CallReportV2NativePushObservation, token: V2CaptureToken?, occurrenceEpochMs: Long?) = with(PushIngressOps) { pushObservationImpl(observation, token, occurrenceEpochMs) }

        override fun pushPendingCall(callId: java.util.UUID) = with(PushIngressOps) { pushPendingCallImpl(callId) }

        override fun releasePendingPushCall(resolved: Boolean,
            terminated: com.telnyx.webrtc.sdk.model.CallTerminationReason?) = with(PushIngressOps) { releasePendingPushCallImpl(resolved, terminated) }

        override fun releasePendingPushCallAsCleanup() = with(PushIngressOps) { releasePendingPushCallAsCleanupImpl() }

        override fun pushEvent(event: CallReportV2PushEvent) = with(PushIngressOps) { pushEventImpl(event) }

        override fun nativeFact(fact: V2NativeFact, token: V2CaptureToken?) = with(PushIngressOps) { nativeFactImpl(fact, token) }

        override fun creationFinished(durationMs: Long) = with(SessionIngressOps) { creationFinishedImpl(durationMs) }

        override fun creationFailed(errorName: String) = with(SessionIngressOps) { creationFailedImpl(errorName) }

        override fun devices(devices: List<V2AudioDevice>) = with(SessionIngressOps) { devicesImpl(devices) }

        override fun outputDevice(device: V2AudioDevice) = with(SessionIngressOps) { outputDeviceImpl(device) }

        override fun socketFailed(message: String, willRetry: Boolean, offlineRetry: Boolean) = with(SessionIngressOps) { socketFailedImpl(message, willRetry, offlineRetry) }

        override fun gatewayCheckStarted(id: String) = with(SessionIngressOps) { gatewayCheckStartedImpl(id) }

        override fun gatewayCheckResult(id: String, state: String, serverResult: String?) =
            with(SessionIngressOps) { gatewayCheckResultImpl(id, state, serverResult) }

        override fun gatewayCheckFailed(id: String, message: String, willRetry: Boolean) = with(SessionIngressOps) { gatewayCheckFailedImpl(id, message, willRetry) }

        override fun providerIds(token: V2CaptureToken, legId: String?, sessionId: String?) = submit {
            calls[token]?.let { call ->
                if (!legId.isNullOrBlank()) call.legId = legId.take(MAX_PROVIDER_ID_LENGTH)
                if (!sessionId.isNullOrBlank()) call.providerSessionId = sessionId.take(MAX_PROVIDER_ID_LENGTH)
            }
        }

        override fun termination(token: V2CaptureToken, local: Boolean, sipCallId: String?) = submit {
            calls[token]?.let {
                if (it.localEnd == null) it.localEnd = local
                if (!sipCallId.isNullOrBlank()) it.sipCallId = sipCallId.take(MAX_PROVIDER_ID_LENGTH)
            }
        }

        override fun candidate(token: V2CaptureToken, sdp: String, remote: Boolean, ufrag: String?, signaled: Boolean?,
            serverUrl: String?, adapterType: PeerConnection.AdapterType?, sdpMid: String?, sdpMLineIndex: Int?) =
            with(CallIngressOps) { candidateImpl(token, sdp, remote, ufrag, signaled, serverUrl, adapterType, V2CandidateLine(sdpMid, sdpMLineIndex)) }

        override fun description(token: V2CaptureToken, sdp: String, remote: Boolean) = with(CallIngressOps) { descriptionImpl(token, sdp, remote) }

        override fun inputTrack(token: V2CaptureToken, enabled: Boolean, ended: Boolean, muted: Boolean?) = with(CallIngressOps) { inputTrackImpl(token, enabled, ended, muted) }

        override fun peerConfiguration(token: V2CaptureToken, configuration: V2PeerConfiguration) = with(CallIngressOps) { peerConfigurationImpl(token, configuration) }

        override fun peerMedia(token: V2CaptureToken, media: V2PeerMedia) = with(CallIngressOps) { peerMediaImpl(token, media) }

        override fun peerState(token: V2CaptureToken, kind: String, state: String) = with(CallIngressOps) { peerStateImpl(token, kind, state) }

        override fun network(type: String, online: Boolean, downlinkKbps: Int?) = with(SessionIngressOps) { networkImpl(type, online, downlinkKbps) }
        override fun mediaPermission(token: V2CaptureToken, granted: Boolean, afterRecovery: Boolean) = with(CallIngressOps) { mediaPermissionImpl(token, granted, afterRecovery) }

        override fun mediaError(token: V2CaptureToken) = with(CallIngressOps) { mediaErrorImpl(token) }

        override fun started(token: V2CaptureToken, callId: String, inbound: Boolean, reattach: Boolean, trickle: Boolean, options: V2CaptureOptions) = with(CallIngressOps) { startedImpl(token, callId, inbound, reattach, trickle, options) }

        override fun state(token: V2CaptureToken, state: NativeCallState) = with(CallIngressOps) { stateImpl(token, state) }

        override fun collectsStats(): Boolean = !client.callReportV2DisabledByServer.get() && scope.isActive && !ingressStopped.get()

        override fun hasActiveCall(): Boolean = calls.isNotEmpty() || pendingPushLease != null

        override fun sendsToServerForLogin(): Boolean = config.enabled && !config.captureOnly && collectsStats()

        override fun sendsToServer(): Boolean = config.enabled && !config.captureOnly && !anonymousUpload &&
            collectsStats()

        override fun stats(token: V2CaptureToken, report: RTCStatsReport) = with(CallIngressOps) { statsImpl(token, report) }

        override fun loginRpc(id: String) = submit { announcedLoginRpc = id.take(MAX_PROVIDER_ID_LENGTH) }

        override fun authenticate(type: String, identity: String?, secret: String?) = with(SessionIngressOps) { authenticateImpl(type, identity, secret) }

        override fun connectChainStarted() = with(SessionIngressOps) { connectChainStartedImpl() }

        override fun socketStarting(url: String, finalUrl: String, region: String?, resumeVoiceSdkId: String?) = with(SessionIngressOps) { socketStartingImpl(url, finalUrl, region, resumeVoiceSdkId) }

        override fun socketOpened(url: String, finalUrl: String, region: String?, resumeVoiceSdkId: String?,
            protocol: String, extensions: String) = with(SessionIngressOps) { socketOpenedImpl(url, finalUrl, region, resumeVoiceSdkId, protocol, extensions) }

        override fun socketClosed(code: Int?, reason: String?, failed: Boolean, byClient: Boolean, willReconnect: Boolean?,
            wasClean: Boolean?, bufferedBytes: Long?) = with(SessionIngressOps) { socketClosedImpl(code, reason, failed, byClient, willReconnect, wasClean, bufferedBytes) }

        override fun signalingWriteStarted(text: String) = with(SessionIngressOps) { signalingWriteStartedImpl(text) }

        override fun signalingWriteRejected(text: String) = with(SessionIngressOps) { signalingWriteRejectedImpl(text) }

        override fun signalingFrame(text: String, outbound: Boolean) = with(SessionIngressOps) { signalingFrameImpl(text, outbound) }

        override fun log(level: String, message: String) = with(SessionIngressOps) { logImpl(level, message) }

        override fun rpcFailed(id: String?, code: Int?, message: String, willRetry: Boolean) = with(SessionIngressOps) { rpcFailedImpl(id, code, message, willRetry) }

        override fun iceConnectionState(token: V2CaptureToken, state: String) = with(CallIngressOps) { iceConnectionStateImpl(token, state) }

        override fun appState(background: Boolean) = with(SessionIngressOps) { appStateImpl(background) }
        override fun appStateSeed(background: Boolean) = with(SessionIngressOps) { appStateSeedImpl(background) }

        override fun ready() = with(SessionIngressOps) { readyImpl() }

        override fun gateway(state: String, source: String?) = with(SessionIngressOps) { gatewayImpl(state, source) }

        override fun timing(token: V2CaptureToken, field: String) = with(CallIngressOps) { timingImpl(token, field) }

        override fun suspendTelemetry() = submit { runtime.suspendTelemetry() }
        override fun resumeTelemetry() = submit { runtime.resumeTelemetry() }

        override fun suspendTelemetryIf(stillDisconnected: () -> Boolean) = submit {
            if (stillDisconnected()) runtime.suspendTelemetry()
        }

        override fun isActive(): Boolean = scope.isActive

        override fun dispose() = with(SessionIngressOps) { disposeImpl() }

        override fun loginType(type: String) = submit {
            login = when (type) { "token" -> LoginType.TOKEN; "anonymous" -> LoginType.ANONYMOUS; else -> LoginType.SIP_CREDENTIALS }
            runtime.updateSignalingContext(null, null, null, login)
        }

        override fun signaling(generation: Long, voiceSdkId: String?, sessionId: String?) = submit {
            if (generation > 0) lastSignaledGeneration = generation
            voiceSdkId?.takeIf { it.isNotBlank() }?.let { lastSignaledVoiceSdkId = it }
            runtime.updateSignalingContext(generation.takeIf { it > 0 }, voiceSdkId,
                sessionId?.takeIf { it.isNotBlank() }, login)
        }

        override fun peerClosing(token: V2CaptureToken, report: RTCStatsReport?) = with(CallIngressOps) { peerClosingImpl(token, report) }
    }






        private val knownPushContexts = LinkedHashMap<String, CallReportV2NativePushObservation.Push>()












        private fun deviceCount(match: (V2AudioDevice) -> Boolean): Double? =
            deviceInventory?.count(match)?.toDouble()


































    init {
        synchronized(client) {
            if (client.callReportV2 != null) {
                scope.cancel()
                error("V2 capture already installed for this client")
            }
            client.callReportV2 = sink
        }
        val timestamp = clock.wallTimestamp()
        if (!suppressCreationEvents) {
            if (constructing) submit {
                // t027: SDK options as they exist at construction time. The login
                // configuration (region, custom ICE servers, push provider, log
                // level) is applied later by connect()/login(); values that are not
                // known yet stay null/empty rather than being invented (the region
                // reports the SDK default, auto). Mapping lives in v2SdkOptions() so it
                // cannot drift from the derivation shared with call_started options.
                // raw_client_options: the construction-time client options, sanitized.
                val options = v2SdkOptions()
                runtime.observe(EventPayload.SdkCreationStarted(SdkCreationStartedPayload(
                    SdkOptions(login = options.login, debug = false, login_type = SdkOptionsLoginType.SIP_CREDENTIALS,
                        explicit_rtc_provided = false, use_canary = null, skip_trailing = false,
                        region = options.region,
                        keep_connection_alive_on_socket_close = null, hangup_on_before_unload = null,
                        trickle_ice = client.getUseTrickleIce(), prefetch_ice_candidates = client.prefetchIceCandidates,
                        force_relay_candidate = client.getForceRelayCandidate(), muted_mic_on_start = null,
                        push_when_active = null, early_sdp_answer = null, media_permissions_recovery = null,
                        ice_servers = options.iceServers, custom_ice_servers = options.customIceServers,
                        push_provider = SdkOptionsPushProvider.NONE, log_level = options.logLevel,
                        telemetry_enabled = config.enabled), V2RawClientOptions.of(client),
                    extra = startupExtra(buildJsonObject {
                        put("options_phase", "constructor_before_login_configuration")
                    })
                )), timestamp, noActiveCall = true)
            } else sink.creationFinished(client.callReportV2CreationDurationMs)
        }
        if (!BuildConfig.IS_TESTING.get()) client.observeV2Network()
        if (!BuildConfig.IS_TESTING.get()) mainHandler.post {
            if (!ingressStopped.get() && scope.isActive && !client.callReportV2DisabledByServer.get()) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    when (event) {
                        androidx.lifecycle.Lifecycle.Event.ON_START -> {
                            microphoneObserver?.refreshPermission()
                            sink.appState(false)
                        }
                        androidx.lifecycle.Lifecycle.Event.ON_STOP -> sink.appState(true)
                        else -> Unit
                    }
                }
                audioObserver = V2AudioDeviceObserver(client.context, sink).also { it.start() }
                microphoneObserver = V2MicrophoneObserver(client.context, sink).also { it.start() }
                lifecycleObserver = observer
                val lifecycle = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle
                // JS parity: the state at attach is the baseline; addObserver replays ON_START.
                sink.appStateSeed(!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
                lifecycle.addObserver(observer)
            }
        }
    }
    val droppedIngress: Long get() = dropped.get()

    /**
     * t027: SDK options as they exist at construction time. Only construction-time
     * state is read (no credentials, no tokens, no SDP); login-applied values
     * (custom ICE servers, push provider, log level) are unknown until
     * connect()/login() runs and stay at their honest null/empty defaults. The region
     * is the SDK default (Region.AUTO, as TelnyxConfig) until a login configures one.
     */
    private fun v2SdkOptions(): SdkOptionsSnapshot {
        // JS options.ice_servers: the effective plan a call uses (defaults included), with
        // credential presence only. Before login configuration the SDK defaults apply.
        val servers = com.telnyx.webrtc.sdk.peer.Peer.iceServerPlan(
            client.providedTurn?.takeIf { it.isNotBlank() } ?: com.telnyx.webrtc.sdk.Config.DEFAULT_TURN,
            client.providedStun?.takeIf { it.isNotBlank() } ?: com.telnyx.webrtc.sdk.Config.DEFAULT_STUN,
        ).mapNotNull { entry -> V2NativeMedia.iceServerUrl(entry.url)?.let { IceServerInfo(it, has_credential = entry.withCredentials) } }
            .distinctBy { it.url }
        return SdkOptionsSnapshot(
            login = null, // login configuration is applied by a later authenticate(); null is honest here
            // JS options.region: before login configuration the SDK default (TelnyxConfig Region.AUTO) applies.
            region = client.v2ConfiguredRegion ?: client.v2RegionHint
                ?: com.telnyx.webrtc.sdk.model.Region.AUTO.value,
            iceServers = servers,
            customIceServers = client.providedTurn != null || client.providedStun != null,
            logLevel = mapToSdkLogLevel(Logger.currentLevel),
        )
    }
    private data class SdkOptionsSnapshot(
        val login: String?, val region: String?, val iceServers: List<IceServerInfo>,
        val customIceServers: Boolean, val logLevel: SdkOptionsLogLevel,
    )

    /** Maps the SDK LogLevel to the V2 contract enum; unknown values map to OFF. */
    private fun mapToSdkLogLevel(level: com.telnyx.webrtc.sdk.model.LogLevel?): SdkOptionsLogLevel = when (level) {
        com.telnyx.webrtc.sdk.model.LogLevel.DEBUG -> SdkOptionsLogLevel.DEBUG
        com.telnyx.webrtc.sdk.model.LogLevel.INFO -> SdkOptionsLogLevel.INFO
        com.telnyx.webrtc.sdk.model.LogLevel.WARNING -> SdkOptionsLogLevel.WARN
        com.telnyx.webrtc.sdk.model.LogLevel.ERROR -> SdkOptionsLogLevel.ERROR
        else -> SdkOptionsLogLevel.OFF
    }

    suspend fun capturedFrames(): List<String> {
        val barrier = CompletableDeferred<Unit>()
        ingress.send { barrier.complete(Unit) }
        barrier.await()
        return runtime.capturedFrames()
    }
    suspend fun shutdown() {
        if (client.callReportV2 === sink) client.callReportV2 = null
        ingressStopped.set(true)
        detachLifecycle()
        ingress.close()
        try {
            worker.join()
            if (scope.isActive) runtime.shutdown()
        } catch (cancelled: CancellationException) {
            // dispose/reconfiguration may already have cancelled this reporting owner.
            // Do not swallow cancellation of the caller itself.
            currentCoroutineContext().ensureActive()
            if (scope.isActive) throw cancelled
        } finally { scope.cancel() }
    }
    /**
     * SDK options as they exist for a call report at call time: the current login
     * configuration and the push wiring this client has actually observed (FCM), so
     * call_started carries the JS-parity live snapshot instead of the honest
     * construction-time placeholder.
     */
    private fun v2CallSdkOptions(): SdkOptions {
        val snapshot = v2SdkOptions()
        return SdkOptions(
            login = snapshot.login,
            debug = false,
            login_type = when (login) {
                LoginType.TOKEN -> SdkOptionsLoginType.TOKEN
                LoginType.ANONYMOUS -> SdkOptionsLoginType.ANONYMOUS
                LoginType.GENCRED -> SdkOptionsLoginType.GENCRED
                else -> SdkOptionsLoginType.SIP_CREDENTIALS
            },
            explicit_rtc_provided = false,
            use_canary = null,
            skip_trailing = false,
            region = snapshot.region,
            keep_connection_alive_on_socket_close = null,
            hangup_on_before_unload = null,
            trickle_ice = client.getUseTrickleIce(),
            prefetch_ice_candidates = client.prefetchIceCandidates,
            force_relay_candidate = client.getForceRelayCandidate(),
            muted_mic_on_start = null,
            push_when_active = null,
            early_sdp_answer = null,
            media_permissions_recovery = null,
            ice_servers = snapshot.iceServers,
            custom_ice_servers = snapshot.customIceServers,
            push_provider = client.callReportV2ObservedPushProvider,
            log_level = snapshot.logLevel,
            telemetry_enabled = effectiveConfig.enabled,
        )
    }

    /** The push provider a typed observation genuinely observed, when one traveled with it. */
    private val CallReportV2NativePushObservation.correlatedProvider: String?
        get() = when (this) {
            is CallReportV2NativePushObservation.PushNotification -> push?.provider
            is CallReportV2NativePushObservation.CallNotification -> push?.provider
            is CallReportV2NativePushObservation.PushAttachment -> push?.provider
            is CallReportV2NativePushObservation.CallAction -> push?.provider
            is CallReportV2NativePushObservation.PushRegistration -> provider
            is CallReportV2NativePushObservation.PushDiagnostic -> push?.provider
        }

    /**
     * t029: startup provenance under the existing payload `extra`. Facts are read on the
     * reporting worker (never blocking construction) and only when actually readable;
     * anything unavailable is omitted rather than guessed.
     */
    private fun startupExtra(base: JsonObject? = null): JsonObject = buildJsonObject {
        base?.forEach { (key, value) -> put(key, value) }
        put("startup", (startupFacts ?: V2StartupFactsReader.read(client.context)).toJson())
    }

    /**
     * t029: bounded, change-deduped, call-owned playout observation. Emits only when the
     * observation changes, so there is no per-second flood; a reconnected peer starts a
     * fresh observation instead of carrying over the previous peer's state.
     */

}

/**
 * JS parity (session.ts): the rtc_ip/rtc_port values travel in the socket URL query
 * (push-recovery connects target the gateway that owns the call), so the socket
 * connect frames parse them from that query. Absent values stay absent — a normal
 * direct connect has no rtc_ip/rtc_port parameters and nothing is invented.
 */
internal fun parseRtcEndpoint(url: String?): Pair<String?, Double?> {
    val query = url?.takeIf { it.isNotBlank() }?.let { runCatching { java.net.URI(it).rawQuery }.getOrNull() }
        ?: return null to null
    var rtcIp: String? = null
    var rtcPort: Double? = null
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val separator = pair.indexOf('=')
        val rawKey = if (separator < 0) pair else pair.substring(0, separator)
        val rawValue = if (separator < 0) "" else pair.substring(separator + 1)
        val key = runCatching { java.net.URLDecoder.decode(rawKey, Charsets.UTF_8) }.getOrNull() ?: rawKey
        val value = runCatching { java.net.URLDecoder.decode(rawValue, Charsets.UTF_8) }.getOrNull() ?: rawValue
        when (key) {
            "rtc_ip" -> if (value.isNotBlank()) rtcIp = value
            "rtc_port" -> rtcPort = value.toDoubleOrNull()?.takeIf { it.isFinite() }
        }
    }
    return rtcIp to rtcPort
}
