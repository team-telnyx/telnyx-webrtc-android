/*
 * Copyright © 2021 Telnyx LLC. All rights reserved.
 */

package com.telnyx.webrtc.sdk

import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.asLiveData
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonSyntaxException
import com.telnyx.webrtc.lib.SessionDescription
import com.telnyx.webrtc.sdk.TelnyxClient.Companion.TIMEOUT_DIVISOR
import com.telnyx.webrtc.sdk.model.AudioCodec
import com.telnyx.webrtc.sdk.model.AudioConstraints
import com.telnyx.webrtc.sdk.model.CallState
import com.telnyx.webrtc.sdk.model.CallNetworkChangeReason
import com.telnyx.webrtc.sdk.model.TelnyxErrorCode
import com.telnyx.webrtc.sdk.model.SocketMethod
import com.telnyx.webrtc.sdk.peer.Peer
import com.telnyx.webrtc.sdk.socket.TxSocket
import com.telnyx.webrtc.sdk.stats.CallQualityMetrics
import com.telnyx.webrtc.sdk.utilities.LatencyTracker
import com.telnyx.webrtc.sdk.utilities.Logger
import com.telnyx.webrtc.sdk.utilities.SdpUtils
import com.telnyx.webrtc.sdk.utilities.encodeBase64
import com.telnyx.webrtc.sdk.verto.receive.*
import com.telnyx.webrtc.sdk.verto.send.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.util.*
import java.util.Timer
import kotlin.concurrent.timerTask

/**
 * Data class to represent custom headers
 * @param name the name of the custom header
 * @param value the value of the custom header
 */
data class CustomHeaders(val name: String, val value: String)

/**
 * Class that represents a Call and handles all call related actions, including answering and ending a call.
 *
 * @param context the current application Context
 * @param client the [TelnyxClient] instance in use.
 * @param socket the [TxSocket] instance in use
 * @param sessionId the session ID of the user session
 * @param audioManager the [AudioManager] instance in use, used to change audio related settings.
 */
data class Call(
    val context: Context,
    val client: TelnyxClient,
    var socket: TxSocket,
    val sessionId: String,
    val audioManager: AudioManager,
    val providedTurn: String = Config.DEFAULT_TURN,
    val providedStun: String = Config.DEFAULT_STUN,
    internal val mutableCallStateFlow: MutableStateFlow<CallState> = MutableStateFlow(CallState.DONE()),
) {
    private fun emitCallError(code: Int, message: String? = null) =
        client.emitError(code, message, v2CaptureToken)

    private val v2Logger = com.telnyx.webrtc.sdk.observability.V2ScopedLogger { client.callReportV2 }
    
    /**
     * Callback for real-time call quality metrics
     * This is triggered whenever new WebRTC statistics are available
     */
    var onCallQualityChange: ((CallQualityMetrics) -> Unit)? = null

    companion object {
        const val ICE_CANDIDATE_DELAY: Long = 400L
        const val ICE_CANDIDATE_PERIOD: Long = 400L
    }

    internal val v2CaptureToken = com.telnyx.webrtc.sdk.observability.V2CaptureToken()

    /**
     * Telemetry-only push correlation for the push that produced this call, when the
     * actual SDK signaling invite claimed pending push state. Optional and never
     * invented: non-push calls and unclaimed invites stay unset.
     */
    internal var pushObservationCorrelation: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation.Push? = null

    /**
     * Formats a codec preference the way the canonical report expects:
     * `audio/<name>/<clockRate>[/<channels>]` (e.g. audio/PCMU/8000).
     */
    internal fun AudioCodec.v2PreferredCodecName(): String {
        val mime = mimeType.substringAfter('/').ifBlank { mimeType }
        return if (channels > 0) "audio/$mime/$clockRate/$channels" else "audio/$mime/$clockRate"
    }

    /**
     * The sanitized raw options this call was started with (JS raw_call_options), retained so
     * a recovery reattach leg carries the original leg's options instead of an empty object.
     */
    internal var v2RawCallOptions: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap())

    internal fun beginV2Capture(inbound: Boolean, reattach: Boolean = false,
                                callerName: String? = null, callerNumber: String? = null,
                                destinationNumber: String? = null, clientState: String? = null,
                                customHeaders: Map<String, String>? = null,
                                preferredCodecs: List<AudioCodec>? = null,
                                debug: Boolean? = null,
                                mutedMicOnStart: Boolean? = null,
                                audioConstraints: AudioConstraints? = null,
                                inheritedRawCallOptions: kotlinx.serialization.json.JsonObject? = null) {
        // Sanitized app-supplied options: only real app args (outbound) are included; an
        // inbound call_started keeps {} because the app has not supplied any option yet and
        // answer-time inputs are never back-filled. A recovery reattach carries the ORIGINAL
        // leg's options (JS parity) instead of an empty object.
        val headers = customHeaders?.map { (name, value) -> name to value }
        val rawCallOptions = when {
            reattach -> inheritedRawCallOptions ?: kotlinx.serialization.json.JsonObject(emptyMap())
            inbound -> kotlinx.serialization.json.JsonObject(emptyMap())
            else -> com.telnyx.webrtc.sdk.observability.v2SanitizedRawCallOptions(
                callerName = callerName, callerNumber = callerNumber,
                destinationNumber = destinationNumber, clientState = clientState,
                customHeaders = headers, preferredCodecs = preferredCodecs?.map { it.v2PreferredCodecName() },
                debug = debug, audio = true, video = false,
                mutedMicOnStart = mutedMicOnStart,
                echoCancellation = audioConstraints?.echoCancellation,
                noiseSuppression = audioConstraints?.noiseSuppression,
                autoGainControl = audioConstraints?.autoGainControl)
        }
        v2RawCallOptions = rawCallOptions
        client.callReportV2?.started(v2CaptureToken, currentSignalingCallId().toString(), inbound, reattach, useTrickleIce,
            com.telnyx.webrtc.sdk.observability.V2CaptureOptions(client.getForceRelayCandidate(),
                client.prefetchIceCandidates, providedTurn != Config.DEFAULT_TURN || providedStun != Config.DEFAULT_STUN,
                listOf(providedTurn, providedStun).count { it.isNotBlank() },
                Peer.effectiveIceServerCount(providedTurn, providedStun),
                callerName = callerName,
                callerNumber = callerNumber,
                destinationNumber = destinationNumber,
                rawCallOptions = rawCallOptions,
                customHeaderNames = customHeaders?.keys?.sorted(),
                preferredCodecs = preferredCodecs?.map { it.v2PreferredCodecName() },
                useStereo = if (inbound) null else false,
                iceServers = Peer.iceServerPlan(providedTurn, providedStun).mapNotNull { entry ->
                    com.telnyx.webrtc.sdk.observability.V2NativeMedia.iceServerUrl(entry.url)?.let { it to entry.withCredentials }
                }))
    }
    /**
     * JS parity (`media_permission`): records the microphone permission answer once per call
     * attempt (including each recovery reattach), before the answering/requesting transition.
     * A denial also raises MEDIA_MICROPHONE_PERMISSION_DENIED on this call.
     */
    internal fun observeV2MicrophonePermission(): Boolean {
        val granted = context.checkSelfPermission(
            android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        client.callReportV2?.mediaPermission(v2CaptureToken, granted)
        // The denial is recorded as an error on this call's report only (JS parity). It is not
        // pushed to errorFlow/socketResponse: the call is still being created at this point and
        // apps treat a call-less socket error as a session failure (E5 sample UI reset).
        if (!granted) com.telnyx.webrtc.sdk.model.TelnyxErrorRegistry
            .get(TelnyxErrorCode.MEDIA_MICROPHONE_PERMISSION_DENIED.code)
            ?.let { runCatching { client.callReportV2?.error(it, v2CaptureToken) } }
        return granted
    }

    internal var peerConnection: Peer? = null

    /** Immutable ICE mode captured when this call is created. */
    internal val useTrickleIce: Boolean = client.getUseTrickleIce()

    internal var earlySDP = false

    var inviteResponse: InviteResponse? = null
    var answerResponse: AnswerResponse? = null
    lateinit var callId: UUID
    internal var signalingCallId: UUID? = null

    internal var telnyxSessionId: UUID? = null
    internal var telnyxLegId: UUID? = null
    internal var telnyxCallControlId: String? = null

    val callStateFlow: StateFlow<CallState> = mutableCallStateFlow

    private val callStateLiveData = callStateFlow.asLiveData()

    // Ongoing call options
    // Mute toggle live data
    private val muteLiveData = MutableLiveData(false)

    // Hold toggle live data
    private val holdLiveData = MutableLiveData(false)

    // Loud speaker toggle live data
    private val loudSpeakerLiveData = MutableLiveData(false)

    // Per-call ICE candidate management
    private var iceCandidateTimer: Timer? = null
    
    // ICE parameters extracted from remote SDP for candidate enhancement
    internal var remoteIceParameters: SdpUtils.IceParameters? = null
    private val iceCandidateList: MutableList<String> = mutableListOf()
    private var outgoingInviteUUID: String? = null // To store the UUID for the outgoing invite message

    init {
        updateCallState(CallState.CONNECTING)

        // Ensure that loudSpeakerLiveData is correct based on possible options provided from client.
        loudSpeakerLiveData.postValue(audioManager.isSpeakerphoneOn)
    }

    /**
     * Sets the call state to the provided value
     * @param value the new call state
     */
    // DROPPED is a recoverable network loss: the report keeps the call in recovery
    // until it is reattached or reconnection finally gives up (JS parity).
    private fun CallState.isV2Terminal(): Boolean = when (this) {
        is CallState.DONE, CallState.ERROR -> true
        else -> false
    }

    internal fun updateCallState(value: CallState) {
        mutableCallStateFlow.value = value
        client.callReportV2?.state(v2CaptureToken, value)
        if (value.isV2Terminal() && (peerConnection == null || value !is CallState.DONE)) {
            client.callReportV2?.peerClosing(v2CaptureToken, null)
        }
        peerConnection?.onCallStateChanged(value)
    }

    /**
     * Initiates a new call invitation
     * @param callerName, the name to appear on the invitation
     * @param callerNumber, the number to appear on the invitation
     * @param destinationNumber, the number or SIP name that will receive the invitation
     * @param clientState, the provided client state.
     * @param customHeaders, optional custom SIP headers to include with the call
     * 
     *   Note that if you are calling a Telnyx AI Assistant,  Headers with the `X-` prefix
     *   will be mapped to dynamic variables in the AI assistant (e.g., `X-Account-Number` becomes `{{account_number}}`).
     *   Note: Hyphens in header names are converted to underscores in variable names.
     *
     * @param debug, when true, enables real-time call quality metrics
     * @see [Call]
     */
    fun newInvite(
        callerName: String,
        callerNumber: String,
        destinationNumber: String,
        clientState: String,
        customHeaders: Map<String, String>? = null,
        debug: Boolean = false
    ) {
        client.newInvite(
            callerName,
            callerNumber,
            destinationNumber,
            clientState,
            customHeaders,
            debug
        )
    }

    fun Map<String, String>.toCustomHeaders(): ArrayList<CustomHeaders> {
        val customHeaders = arrayListOf<CustomHeaders>()
        this.forEach {
            customHeaders.add(CustomHeaders(it.key, it.value))
        }
        return customHeaders
    }

    /**
     * Accepts an incoming call
     * Local user response with both local and remote SDPs
     * @param callId, the callId provided with the invitation
     * @param destinationNumber, the number or SIP name that will receive the invitation
     * @param customHeaders, optional custom SIP headers to include with the response
     * @param debug, when true, enables real-time call quality metrics
     * @see [Call]
     */
    fun acceptCall(
        callId: UUID,
        destinationNumber: String,
        customHeaders: Map<String, String>? = null,
        debug: Boolean = false
    ) {
        client.acceptCall(callId, destinationNumber, customHeaders, debug)
    }

    internal fun currentSignalingCallId(): UUID = signalingCallId ?: callId

    /**
     * Accepts an attach invitation
     * Functions the same as the acceptCall but changes the attach param to true
     * @param callId, the callId provided with the invitation
     * @param destinationNumber, the number or SIP name that will receive the invitation
     * @see [Call]
     */
    internal fun acceptReattachCall(callId: UUID, destinationNumber: String) {
        // The attach answer must carry the signaling (INVITE callID), not the app-facing
        // ID: for push-when-active calls the two differ (#820) and the gateway rejects
        // an attach answer named with the push call_id with CALL DOES NOT EXIST (-32002).
        val signalingCallId = client.signalingCallId(callId)
        if (!socket.isConnected) {
            // The socket this attach arrived on was closed before the answer could be sent
            // (e.g. gateway_down right after the attach). Reconnection retry logic owns the
            // recovery from here; do not touch the call state.
            Logger.w(
                message = "Call [$callId] - Reattach answer not sent: socket already closed. " +
                    "Leaving recovery to reconnection logic."
            )
            return
        }
        val uuid: String = UUID.randomUUID().toString()
        val sessionDescriptionString =
            peerConnection?.getLocalDescription()?.description
        if (sessionDescriptionString == null) {
            emitCallError(TelnyxErrorCode.INVALID_CALL_PARAMETERS.code) // INVALID_CALL_PARAMETERS — null SDP on reattach is a session precondition failure, not an SDP operation failure
            updateCallState(CallState.ERROR)
        } else {
            val answerBodyMessage = SendingMessageBody(
                uuid, SocketMethod.ATTACH.methodName,
                CallParams(
                    sessid = sessionId,
                    sdp = sessionDescriptionString,
                    dialogParams = CallDialogParams(
                        attach = true,
                        callId = signalingCallId,
                        destinationNumber = destinationNumber
                    ),
                    mobileSdkName = client.sdkIdentity.name,
                    mobileSdkVersion = client.sdkIdentity.version,
                )
            )
            if (socket.sendReturning(answerBodyMessage)) {
                updateCallState(CallState.ACTIVE)
                client.onReattachAnswerSent()
            } else {
                Logger.w(
                    message = "Call [$callId] - Reattach answer could not be sent. " +
                        "Leaving recovery to reconnection logic."
                )
            }
        }
    }

    /**
     * Ends an ongoing call with a provided callID, the unique UUID belonging to each call
     * @param callId, the callId provided with the invitation
     * @see [Call]
     */
    fun endCall(callId: UUID) {
        client.endCall(callId)
    }

    /**
     * Either mutes or unmutes the [AudioManager] based on the current [muteLiveData] value
     * @see [AudioManager]
     */
    fun onMuteUnmutePressed() {
        setMuteState(!muteLiveData.value!!)
    }

    /**
     * Sets the microphone mute state to a specific value
     * @param muted true to mute the microphone, false to unmute
     * @see [AudioManager]
     */
    fun setMuteState(muted: Boolean) {
        muteLiveData.postValue(muted)
        audioManager.isMicrophoneMute = muted
        client.callReportV2?.nativeFact(com.telnyx.webrtc.sdk.observability.V2NativeFact.MicrophoneMuteSet(muted), v2CaptureToken)

        // Track mute/unmute state change
        val state = if (muted) "muted" else "unmuted"
        client.debugDataCollector.onTrackStateChange(currentSignalingCallId(), "audio", state)
    }

    /**
     * Either enables or disables the [AudioManager] loudspeaker mode based on the current [loudSpeakerLiveData] value
     * @see [AudioManager]
     */
    fun onLoudSpeakerPressed() {
        client.callReportV2?.nativeFact(com.telnyx.webrtc.sdk.observability.V2NativeFact.SpeakerphoneRequested(!audioManager.isSpeakerphoneOn), v2CaptureToken)
        if (!audioManager.isSpeakerphoneOn) {
            loudSpeakerLiveData.postValue(true)
            audioManager.isSpeakerphoneOn = true
            // Track speaker output change
            client.debugDataCollector.onSpeakerOutputChange(currentSignalingCallId(), "LOUDSPEAKER", true)
            client.debugDataCollector.onAudioDeviceChange(currentSignalingCallId(), "Speaker enabled")
        } else {
            loudSpeakerLiveData.postValue(false)
            audioManager.isSpeakerphoneOn = false
            // Track speaker output change
            client.debugDataCollector.onSpeakerOutputChange(currentSignalingCallId(), "LOUDSPEAKER", false)
            client.debugDataCollector.onAudioDeviceChange(currentSignalingCallId(), "Speaker disabled")
        }
        Timber.e("audioManager.isSpeakerphoneOn ${audioManager.isSpeakerphoneOn}")
    }

    /**
     * Returns the current mute status
     * @return [Boolean]
     */
    fun getLoudSpeakerStatus(): Boolean {
        return loudSpeakerLiveData.value!!
    }


    /**
     * Either places a call on hold, or unholds a call based on the current [holdLiveData] value
     * @param callId, the unique UUID of the call you want to place or remove from hold with the [sendHoldModifier] method
     * @see [sendHoldModifier]
     */
    fun onHoldUnholdPressed(callId: UUID) {
        if (!holdLiveData.value!!) {
            holdLiveData.postValue(true)
            updateCallState(CallState.HELD)
            sendHoldModifier(callId, "hold")
        } else {
            holdLiveData.postValue(false)
            updateCallState(CallState.ACTIVE)
            sendHoldModifier(callId, "unhold")
        }
    }

    /**
     * Sends the hold modifier message to Telnyx, placing the specified call on hold or removing it from hold based on a provided holdAction value
     * @param callId, unique UUID of the call to modify
     * @param holdAction, the modification action to perform
     */
    private fun sendHoldModifier(callId: UUID, holdAction: String) {
        val signalingCallId = client.signalingCallId(callId)
        val uuid: String = UUID.randomUUID().toString()
        val modifyMessageBody = SendingMessageBody(
            id = uuid,
            method = SocketMethod.MODIFY.methodName,
            params = ModifyParams(
                sessid = sessionId,
                action = holdAction,
                dialogParams = CallDialogParams(
                    callId = signalingCallId,
                )
            )
        )
        if (!socket.sendReturning(modifyMessageBody)) {
            // JS parity (VSDK-393): hold/unhold send failure -> HOLD_FAILED
            // (JS BaseCall.hold()/unhold() reject the sendMessage promise and
            // call _handleChangeHoldStateError, which emits HOLD_FAILED; call
            // state changes only on the server response there, so roll back
            // the optimistic local state here to keep UI and server aligned)
            Logger.e(message = "Failed to send MODIFY ($holdAction) message")
            holdLiveData.postValue(!holdLiveData.value!!)
            updateCallState(if (holdAction == "hold") CallState.ACTIVE else CallState.HELD)
            emitCallError(TelnyxErrorCode.HOLD_FAILED.code)
        }
    }

    /**
     * Sends Dual-Tone Multi-Frequency tones down the current peer connection.
     * @param callId unique UUID of the call to send the DTMF INFO message to
     * @param tone This parameter is treated as a series of characters. The characters 0
     *              through 9, A through D, #, and * generate the associated DTMF tones. Unrecognized characters are ignored.
     */

    fun dtmf(callId: UUID, tone: String) {
        val signalingCallId = client.signalingCallId(callId)
        val uuid: String = UUID.randomUUID().toString()
        val infoMessageBody = SendingMessageBody(
            id = uuid,
            method = SocketMethod.INFO.methodName,
            params = InfoParams(
                sessid = sessionId,
                dtmf = tone,
                dialogParams = CallDialogParams(
                    callId = signalingCallId,
                )
            )
        )
        socket.send(infoMessageBody)
    }

    /**
     * Returns call state live data
     * @see [CallState]
     * @return [LiveData]
     */
    @Deprecated("Use `getCallState` instead", ReplaceWith("callStateFlow"))
    fun getCallState(): LiveData<CallState> = callStateLiveData

    /**
     * Returns mute state live data
     * @return [LiveData]
     */
    fun getIsMuteStatus(): LiveData<Boolean> = muteLiveData

    /**
     * Returns hold state live data
     * @return [LiveData]
     */
    fun getIsOnHoldStatus(): LiveData<Boolean> = holdLiveData

    /**
     * Returns loudspeaker state live data
     * @return [LiveData]
     */
    fun getIsOnLoudSpeakerStatus(): LiveData<Boolean> = loudSpeakerLiveData

    /**
     * Returns the TelnyxSessionId set as a response
     * from an invite or ringing socket call
     * @return [UUID]
     */
    fun getTelnyxSessionId(): UUID? {
        return telnyxSessionId
    }

    /**
     * Returns the TelnyxSessionId set as a response
     * from an invite or ringing socket call
     * @return [UUID]
     */
    fun getTelnyxLegId(): UUID? {
        return telnyxLegId
    }

    /**
     * Returns the Telnyx Call Control ID for outbound flows (parked & bridged).
     * This ID is received in the answer event and can be used for call control operations.
     *
     * @return The call control ID string, or null if not available (e.g., for inbound calls
     *         or when using older backend versions that don't provide this field)
     */
    fun getTelnyxCallControlId(): String? {
        return telnyxCallControlId
    }

    /**
     * Returns the actual audio codecs available from the WebRTC peer connection during this call.
     *
     * This method queries the actual codecs negotiated by WebRTC at runtime, providing accurate
     * information about which codecs are available for the current call. Unlike
     * [TelnyxClient.getSupportedAudioCodecs], which queries device hardware capabilities, this
     * method returns the exact codecs that WebRTC has negotiated and can use.
     *
     * **Important**: This method requires an active peer connection. It will return an empty list
     * if called before the peer connection is established (e.g., before the call is connected).
     *
     * **When to use this method**:
     * - During an active call to query the actual negotiated codecs
     * - To verify which codec preferences were successfully applied
     * - To debug codec negotiation issues
     *
     * **When to use [TelnyxClient.getSupportedAudioCodecs] instead**:
     * - Before initiating a call to estimate device capabilities
     * - To determine which codecs to pass as preferences
     *
     * @return List of [AudioCodec] objects representing the actual WebRTC-negotiated codecs,
     *         or empty list if no peer connection exists
     *
     * @see TelnyxClient.getSupportedAudioCodecs for pre-call device capability queries
     *
     * @sample
     * ```kotlin
     * // During an active call, check which codecs are being used
     * val call = telnyxClient.getActiveCalls().values.first()
     * val actualCodecs = call.getAvailableAudioCodecs()
     * println("WebRTC negotiated codecs: ${actualCodecs.map { it.mimeType }}")
     * ```
     */
    fun getAvailableAudioCodecs(): List<AudioCodec> {
        return peerConnection?.getAvailableAudioCodecs() ?: emptyList()
    }

    /**
     * Resets all call options, primarily hold, mute and loudspeaker state, as well as the earlySDP boolean value.
     * @return [LiveData]
     */
    internal fun resetCallOptions() {
        holdLiveData.postValue(false)
        muteLiveData.postValue(false)
        loudSpeakerLiveData.postValue(false)
        earlySDP = false
        // Reset the call-specific timer and list
        resetIceCandidateTimer()
    }


    /**
     * Converts a JSON array to a list of custom headers
     * @param jsonArray the JSON array to convert
     * @return a list of custom headers
     */
    fun JsonArray.toCustomHeaders(): ArrayList<CustomHeaders> {
        val customHeaders = arrayListOf<CustomHeaders>()
        return try {
            this.forEach {
                customHeaders.add(Gson().fromJson(it, CustomHeaders::class.java))
            }
            Timber.d("customHeaders: $customHeaders")
            customHeaders
        } catch (e: JsonSyntaxException) {
            Timber.e(e)
            customHeaders
        }

    }


    /**
     * Sets the call state to RECONNECTING when a call is being recovered
     */
    fun setCallRecovering() {
        updateCallState(CallState.RECONNECTING(CallNetworkChangeReason.NETWORK_SWITCH))
    }
    
    /**
     * Sets the call state to ERROR when reconnection timeout occurs
     */
    fun setReconnectionTimeout() {
        emitCallError(
            TelnyxErrorCode.RECONNECTION_EXHAUSTED.code,
            "Call reconnection timed out after ${TelnyxClient.RECONNECT_TIMEOUT / TIMEOUT_DIVISOR} seconds"
        ) // RECONNECTION_EXHAUSTED
        updateCallState(CallState.ERROR)
        v2Logger.e(null,"Call reconnection timed out after ${TelnyxClient.RECONNECT_TIMEOUT/TIMEOUT_DIVISOR} seconds")
    }

    /**
     * Internal function called by the Peer when a new ICE candidate is generated.
     * Adds the candidate to this Call's specific list.
     * @param candidate The ICE candidate string.
     */
    internal fun addIceCandidateInternal(candidate: String) {
        // Potentially add logic here if needed when a candidate is received,
        // but the primary action is adding it to the list for the timer.
        iceCandidateList.add(candidate)
        v2Logger.d(message = "Call [${currentSignalingCallId()}] received ICE candidate. List size: ${iceCandidateList.size}")
    }

    /**
     * Internal function to start the process for an outgoing call initiated by this Call object.
     * Creates the SDP offer and starts the ICE candidate gathering timer.
     */
    internal fun startOutgoingCallInternal(
        callerName: String,
        callerNumber: String,
        destinationNumber: String,
        clientState: String,
        customHeaders: Map<String, String>?,
        preferredCodecs: List<AudioCodec>? = null
    ) {
        // Ensure peerConnection is initialized for this Call instance before proceeding
        if (peerConnection == null) {
            v2Logger.e(message = "PeerConnection not initialized for Call [${currentSignalingCallId()}] before starting outgoing call.")
            emitCallError(TelnyxErrorCode.PEER_CLOSED_DURING_INIT.code) // PEER_CLOSED_DURING_INIT
            updateCallState(CallState.ERROR)
            return
        }

        outgoingInviteUUID = UUID.randomUUID().toString() // Generate UUID for the invite message

        // Create offer using this Call's peerConnection
        peerConnection?.createOfferForSdp(object : AppSdpObserver() {
            override fun onCreateSuccess(sessionDescription: SessionDescription?) {
                if (useTrickleIce) {
                    // For trickle ICE, send INVITE immediately without waiting for candidates
                    v2Logger.d(message = "Trickle ICE enabled - sending INVITE immediately for Call [${currentSignalingCallId()}]")

                    sendInviteImmediately(
                        callerName,
                        callerNumber,
                        destinationNumber,
                        clientState,
                        customHeaders,
                        preferredCodecs
                    )
                } else {
                    // For traditional ICE, wait for candidates
                    startIceCandidateTimer(
                        callerName,
                        callerNumber,
                        destinationNumber,
                        clientState,
                        customHeaders,
                        preferredCodecs
                    )
                }
            }

            override fun onCreateFailure(p0: String?) {
                 v2Logger.e(message = "Failed to create SDP offer for Call [${currentSignalingCallId()}]: $p0")
                 emitCallError(TelnyxErrorCode.SDP_CREATE_OFFER_FAILED.code) // SDP_CREATE_OFFER_FAILED
                 updateCallState(CallState.ERROR)
            }
        })
    }

    /**
     * Sends the INVITE message immediately for trickle ICE without waiting for candidates.
     */
    private fun sendInviteImmediately(
        callerName: String,
        callerNumber: String,
        destinationNumber: String,
        clientState: String,
        customHeaders: Map<String, String>?,
        preferredCodecs: List<AudioCodec>?
    ) {
        var sdpDescription = peerConnection?.getLocalDescription()?.description
        if (sdpDescription != null && outgoingInviteUUID != null) {
            // Add trickle ICE capability to SDP
            sdpDescription = SdpUtils.addTrickleIceCapability(sdpDescription)
            
            v2Logger.d(message = "Sending INVITE immediately with trickle ICE for Call [${currentSignalingCallId()}]")
            
            val inviteMessageBody = SendingMessageBody(
                id = outgoingInviteUUID!!,
                method = SocketMethod.INVITE.methodName,
                params = CallParams(
                    sessid = sessionId,
                    sdp = sdpDescription,
                    dialogParams = CallDialogParams(
                        callerIdName = callerName,
                        callerIdNumber = callerNumber,
                        clientState = clientState.encodeBase64(),
                        callId = callId,
                        destinationNumber = destinationNumber,
                        customHeaders = customHeaders?.toCustomHeaders() ?: arrayListOf(),
                        preferredCodecs = preferredCodecs
                    ),
                    trickle = true,
                    mobileSdkName = client.sdkIdentity.name,
                    mobileSdkVersion = client.sdkIdentity.version,
                )
            )
            if (!socket.sendReturning(inviteMessageBody)) {
                // JS parity (VSDK-393): invite send failure -> SDP_SEND_FAILED.
                // Skip the INVITE_SENT milestone so latency reporting does not
                // coexist with the send-failure error.
                Logger.e(message = "Failed to send INVITE (trickle) for Call [${currentSignalingCallId()}]")
                emitCallError(TelnyxErrorCode.SDP_SEND_FAILED.code)
            } else {
                // Track invite sent milestone
                client.latencyTracker.markCallMilestone(currentSignalingCallId(), LatencyTracker.MILESTONE_INVITE_SENT)
                client.callReportV2?.timing(v2CaptureToken, "sdp_sent_ms")
            }
        } else {
            if (sdpDescription == null) v2Logger.e(message = "Failed to get local SDP description for Call [${currentSignalingCallId()}]. Cannot send invite.")
            if (outgoingInviteUUID == null) v2Logger.e(message = "Missing outgoingInviteUUID for Call [${currentSignalingCallId()}]. Cannot send invite.")
            emitCallError(TelnyxErrorCode.INVALID_CALL_PARAMETERS.code) // INVALID_CALL_PARAMETERS
            updateCallState(CallState.ERROR)
        }
    }

    /**
     * Starts the timer that periodically checks for gathered ICE candidates and sends the invite.
     */
    private fun startIceCandidateTimer(
        callerName: String,
        callerNumber: String,
        destinationNumber: String,
        clientState: String,
        customHeaders: Map<String, String>?,
        preferredCodecs: List<AudioCodec>?
    ) {
        resetIceCandidateTimer() // Ensure any previous timer is cancelled
        iceCandidateTimer = Timer("call-${this.callId}-iceTimer") // Name the timer thread
        iceCandidateTimer?.schedule(
            timerTask {
                // Check this Call instance's list
                if (iceCandidateList.isNotEmpty()) {
                    // Send invite with gathered candidates
                    var sdpDescription = peerConnection?.getLocalDescription()?.description
                    if (sdpDescription != null && outgoingInviteUUID != null) {
                        // Add trickle ICE capability to SDP if trickle ICE is enabled
                        if (useTrickleIce) {
                            sdpDescription = SdpUtils.addTrickleIceCapability(sdpDescription)
                        }
                        
                        val inviteMessageBody = SendingMessageBody(
                            id = outgoingInviteUUID!!, // Use the stored UUID
                            method = SocketMethod.INVITE.methodName,
                            params = CallParams(
                                sessid = sessionId, // Use the session ID associated with this Call
                                sdp = sdpDescription,
                                dialogParams = CallDialogParams(
                                    callerIdName = callerName,
                                    callerIdNumber = callerNumber,
                                    clientState = clientState.encodeBase64(),
                                    callId = callId, // Use the specific call ID assigned to this Call instance
                                    destinationNumber = destinationNumber,
                                    customHeaders = customHeaders?.toCustomHeaders() ?: arrayListOf(),
                                    preferredCodecs = preferredCodecs
                                ),
                                trickle = if (useTrickleIce) true else null,
                                mobileSdkName = client.sdkIdentity.name,
                                mobileSdkVersion = client.sdkIdentity.version,
                            )
                        )
                        if (!socket.sendReturning(inviteMessageBody)) {
                            // JS parity (VSDK-393): invite send failure -> SDP_SEND_FAILED.
                            // Skip the INVITE_SENT milestone so latency reporting
                            // does not coexist with the send-failure error.
                            Logger.e(message = "Failed to send INVITE (non-trickle) for Call [${currentSignalingCallId()}]")
                            emitCallError(TelnyxErrorCode.SDP_SEND_FAILED.code)
                        } else {
                            // Track invite sent milestone
                            client.latencyTracker.markCallMilestone(currentSignalingCallId(), LatencyTracker.MILESTONE_INVITE_SENT)
                            client.callReportV2?.timing(v2CaptureToken, "sdp_sent_ms")
                        }
                        resetIceCandidateTimer() // Stop timer after sending
                    } else {
                         if (sdpDescription == null) v2Logger.e(message = "Failed to get local SDP description for Call [${currentSignalingCallId()}]. Cannot send invite.")
                         if (outgoingInviteUUID == null) v2Logger.e(message = "Missing outgoingInviteUUID for Call [${currentSignalingCallId()}]. Cannot send invite.")
                         resetIceCandidateTimer() // Reset timer even on failure
                         emitCallError(TelnyxErrorCode.INVALID_CALL_PARAMETERS.code) // INVALID_CALL_PARAMETERS
                         updateCallState(CallState.ERROR) // Mark call as errored if SDP/UUID is missing
                    }
                } else {
                    v2Logger.d(message = "Call [${currentSignalingCallId()}] - Event-ICE_CANDIDATE_DELAY - Waiting for STUN or TURN")
                }
            },
            ICE_CANDIDATE_DELAY, ICE_CANDIDATE_PERIOD
        )
    }


    /**
     * Resets the ICE candidate timer and clears the candidate list for this specific call.
     */
    private fun resetIceCandidateTimer() {
        iceCandidateTimer?.cancel()
        iceCandidateTimer?.purge()
        iceCandidateTimer = null
        iceCandidateList.clear()
        v2Logger.d(message =  "Call [${currentSignalingCallId()}] ICE candidate timer reset.")
    }

    /**
     * Restarts ICE for this active call without replacing the peer connection.
     *
     * The SDK creates an ICE-restart offer, exchanges it with Telnyx using an
     * `updateMedia` modify request, applies the answer, and verifies that
     * inbound media resumes. A failed restart uses the normal single-reattach
     * recovery fallback.
     *
     * @return `true` when the restart request was accepted. Returns `false`
     * when the call is not active, the signaling socket is disconnected, the
     * peer is unavailable, or another recovery is already in progress.
     */
    fun iceRestart(): Boolean =
        if (callStateFlow.value !is CallState.ACTIVE) {
            v2Logger.w(
                tag = "Call:IceRestart",
                message = "ICE restart skipped - call is not active",
            )
            false
        } else {
            // Reattach replaces the Call/Peer stored by TelnyxClient. Applications can still
            // temporarily hold the previous Call because its state flow is shared with the
            // replacement. Route the request to the canonical instance instead of asking the
            // disposed peer to restart ICE.
            val activeCall = client.getActiveCalls()[callId]
            if (activeCall != null && activeCall !== this) {
                v2Logger.d(
                    tag = "Call:IceRestart",
                    message = "Forwarding ICE restart to the current call instance after reattach",
                )
                activeCall.iceRestart()
            } else {
                restartIceOnCurrentPeer()
            }
        }

    private fun restartIceOnCurrentPeer(): Boolean {
        val peer = peerConnection
        return when {
            !client.isSocketConnected() -> {
                v2Logger.w(
                    tag = "Call:IceRestart",
                    message = "ICE restart skipped - signaling socket is not connected",
                )
                false
            }
            peer == null -> {
                v2Logger.e(
                    tag = "Call:IceRestart",
                    message = "ICE restart failed - peer connection is unavailable",
                )
                false
            }
            else -> peer.restartIce()
        }
    }

    /** Compatibility alias for the original demo/test API. */
    @Deprecated("Use iceRestart() instead", ReplaceWith("iceRestart()"))
    fun forceIceRenegotiationForTesting(): Boolean = iceRestart()
}
