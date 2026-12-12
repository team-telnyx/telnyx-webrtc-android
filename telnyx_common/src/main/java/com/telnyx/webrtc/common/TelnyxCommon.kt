package com.telnyx.webrtc.common

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.Observer
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.telnyx.webrtc.common.BuildConfig
import com.telnyx.webrtc.common.service.CallForegroundService
import com.telnyx.webrtc.common.notification.CallNotificationService
import com.telnyx.webrtc.sdk.Call
import com.telnyx.webrtc.sdk.SdkIdentity
import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.model.AudioCodec
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.model.SocketConnectionMetrics
import com.telnyx.webrtc.sdk.model.SocketConnectionQuality
import com.telnyx.webrtc.sdk.stats.CallQualityMetrics
import com.telnyx.webrtc.sdk.stats.ICECandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.*

/**
 * Singleton class responsible for managing Telnyx client and call states.
 * Important members:
 * currentCall - reference to call which is currently active
 * heldCalls - flow with list of currently holded calls
 */
class TelnyxCommon private constructor() {
    private var sharedPreferences: SharedPreferences? = null
    private val sharedPreferencesKey = "telnyx_prefs_v2"
    private val legacySharedPreferencesKey = "TelnyxCommonSharedPreferences"
    private val migrationCompleteKey = "migrated_to_encrypted"

    // Process-local only: no raw push payload and no client constructed solely for telemetry.
    private val pendingPushTelemetry = ArrayDeque<com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent>()
    private val observedPushOrigins = linkedSetOf<Pair<com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Fact, java.util.UUID>>()

    /**
     * Pre-session typed native-push observations, kept with the wall-clock time they
     * actually occurred so a later attach reports them where and when they happened.
     * Process-local only: no raw push payload is stored; correlation lives on the
     * observation itself and delivery/replay stays owned by the KMP reporting layer.
     * Call scoping is deliberately not carried: without an owner at occurrence time
     * no call binding was ever observed, so the flush records SDK-wide under the
     * existing per-active-call fanout rule instead of guessing one.
     */
    internal class PendingNativePushObservation internal constructor(
        val observation: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation,
        val occurrenceEpochMs: Long?,
    )

    private val pendingNativePushObservations = ArrayDeque<PendingNativePushObservation>()
    private var droppedNativePushObservationCount = 0L
    @Synchronized
    fun recordPushTelemetry(event: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent) {
        if (!observedPushOrigins.add(event.fact to event.originId)) return
        if (observedPushOrigins.size > OBSERVED_PUSH_ORIGIN_HISTORY) observedPushOrigins.remove(observedPushOrigins.first())
        val client = _telnyxClient
        if (client != null) client.recordCallReportV2PushEvent(event)
        else {
            if (pendingPushTelemetry.size >= PENDING_PUSH_TELEMETRY_BUFFER_LIMIT) pendingPushTelemetry.removeFirst()
            pendingPushTelemetry.addLast(event)
        }
    }

    /** Arms the dedicated decline owner to receive the buffered observations once its
     * decline login session binds (the legacy facts for this push call still drain now,
     * unchanged); delivery waits so the observations are serialized on the owner's
     * configured environment, not before it is known. */
    @Synchronized
    internal fun drainPushTelemetry(callId: java.util.UUID, owner: TelnyxClient) {
        owner.onSessionBound = { drainPendingNativePushObservations(owner) }
        val matching = pendingPushTelemetry.filter { it.callId == callId }
        pendingPushTelemetry.removeAll { it.callId == callId }
        matching.forEach(owner::recordCallReportV2PushEvent)
    }

    /**
     * Routes one genuinely observed native-push fact to a reporting owner that can
     * currently report. Typed observations are recorded only through the owner this
     * process already has while its login session is bound: without an SDK owner, or
     * while the owner is attached but disconnected (for example after the app's
     * onStop disconnect), nothing is delivered, coverage is not faked, and no arbitrary
     * client is selected — the observation is buffered with its original occurrence
     * time and handed over when the owner binds a login session on its configured
     * environment, so it lands in the same report as the later events. Before an owner
     * exists (or with a reporting runtime without the typed decoders) the optional
     * legacy fact, when supplied, follows the existing preinit bridge unchanged.
     */
    fun recordV2NativePushObservation(observation: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation,
        occurrenceEpochMs: Long? = null, call: Call? = null,
        legacy: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent? = null) {
        val client = _telnyxClient
        if (client != null && client.isSessionBound && client.isCallReportV2NativePushTypedSupported()) {
            try {
                client.recordCallReportV2NativePushObservation(observation, occurrenceEpochMs, call)
            } catch (_: Exception) { /* Telemetry cannot fail helper flows. */ }
            return
        }
        if (cleanupPushTelemetryRequested(legacy) &&
            reportCleanupPushThroughDetachedOwner(client, observation, occurrenceEpochMs, legacy)) {
            return
        }
        if (client == null || !client.isSessionBound) {
            bufferPendingNativePushObservation(observation, occurrenceEpochMs)
        }
        legacy?.let { recordPushTelemetry(it) }
    }

    /** A cleanup push (missed call, answered elsewhere) reports through a disconnected owner. */
    private fun cleanupPushTelemetryRequested(legacy: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent?): Boolean =
        legacy?.messageKind != null || cleanupPushCallId != null

    // A cleanup push (missed call, answered elsewhere) is usually the last thing this
    // process sees for the call: the app's background Disconnect reset the singleton and
    // no login follows. Report it now through the last owner that bound a session (it
    // still holds its telemetry credentials and environment), together with the buffered
    // incoming-call observations, under the push call's id. Incoming-call pushes keep the
    // buffer: the push-triggered login drains them to the new owner.
    private fun reportCleanupPushThroughDetachedOwner(
        client: TelnyxClient?,
        observation: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation,
        occurrenceEpochMs: Long?,
        legacy: com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent?,
    ): Boolean {
        val cleanupKind = legacy?.messageKind
        val reporter = client?.takeIf { !it.isSessionBound && it.canReportCallReportV2WhileDisconnected }
            ?: detachedReportingOwner?.takeIf { client?.isSessionBound != true && it.canReportCallReportV2WhileDisconnected }
        if (reporter == null || !reporter.isCallReportV2NativePushTypedSupported()) return false
        if (cleanupKind != null) cleanupPushCallId = legacy.callId
        val callId = cleanupPushCallId
        val batch = takePendingNativePushObservations() + (observation to occurrenceEpochMs)
        // The transport stays open: finishCleanupPushCall ends the call, lingers and
        // suspends once, so the whole cleanup goes out in one telemetry window.
        submitDisconnectedPushTelemetry {
            reporter.recordCallReportV2NativePushObservationsWhileDisconnected(
                batch, pushCallId = callId, suspendAfter = false)
        }
        return true
    }

    /** Push call a cleanup push is reporting through a disconnected owner, until finished. */
    @Volatile
    private var cleanupPushCallId: java.util.UUID? = null

    /** Serial, off the FCM thread: delivery never delays the notification cleanup. */
    private val disconnectedPushTelemetry = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "call-report-v2-push").apply { isDaemon = true }
    }

    private fun submitDisconnectedPushTelemetry(task: () -> Unit): java.util.concurrent.Future<*>? =
        runCatching { disconnectedPushTelemetry.submit { runCatching(task) } }.getOrNull()

    /**
     * The cleanup flow for [callId] is done (receipt and notification removal recorded):
     * finish that push call's record with one call_ended when it is being reported through
     * a disconnected owner. No-op otherwise; a bound owner ends the call from signaling.
     */
    fun finishCleanupPushCall(callId: java.util.UUID?) {
        val pending = cleanupPushCallId
        if (pending == null || (callId != null && callId != pending)) return
        cleanupPushCallId = null
        val reporter = cleanupTelemetryOwner ?: return
        val delivery = submitDisconnectedPushTelemetry {
            reporter.recordCallReportV2NativePushObservationsWhileDisconnected(
                emptyList(), pushCallId = pending, endPushCallAsCleanup = true)
        }
        // Off the main thread (the FCM callback), keep the callback alive until the cleanup
        // telemetry is out: a cached app process may be frozen as soon as it returns.
        val onMainThread = runCatching {
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        }.getOrDefault(false)
        if (!onMainThread) {
            runCatching { delivery?.get(CLEANUP_PUSH_TELEMETRY_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    /** The reporting owner for a cleanup push, or null when neither can report. */
    private val cleanupTelemetryOwner: TelnyxClient?
        get() {
            val client = _telnyxClient
            return client?.takeIf { !it.isSessionBound && it.canReportCallReportV2WhileDisconnected }
                ?: detachedReportingOwner?.takeIf { client?.isSessionBound != true && it.canReportCallReportV2WhileDisconnected }
        }

    /** Test only: waits for queued disconnected-owner deliveries. */
    internal fun awaitDisconnectedPushTelemetryForTest() {
        disconnectedPushTelemetry.submit { }.get(AWAIT_DISCONNECTED_PUSH_TELEMETRY_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Synchronized
    private fun takePendingNativePushObservations(): List<Pair<com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation, Long?>> {
        val batch = pendingNativePushObservations.map { it.observation to it.occurrenceEpochMs }
        pendingNativePushObservations.clear()
        return batch
    }

    @Synchronized
    private fun bufferPendingNativePushObservation(
        observation: com.telnyx.webrtc.sdk.observability.CallReportV2NativePushObservation,
        occurrenceEpochMs: Long?) {
        if (pendingNativePushObservations.size >= PENDING_NATIVE_PUSH_BUFFER_LIMIT) {
            pendingNativePushObservations.removeFirst()
            droppedNativePushObservationCount++
        }
        pendingNativePushObservations.addLast(PendingNativePushObservation(observation, occurrenceEpochMs))
    }

    /**
     * Records an incoming-call notification Answer tap observed by the host activity.
     * The notification's Answer intent targets the host activity directly, so this is
     * the boundary where the tap is actually observed: exactly one semantic observation
     * per tap is produced (typed on supported owners, legacy otherwise), with its real
     * occurrence time, buffered while no reporting owner is attached. A tap without a
     * parsable call identity stays unrecorded rather than being attributed elsewhere.
     *
     * @param txPushMetadataJson the push metadata JSON carried by the notification intent.
     * @param pushId the correlation id minted for the FCM delivery that presented the
     * notification, when the helper carried it.
     * @param surface the notification surface the tap was observed on
     * (`android_callstyle` or `android_notification`), when known.
     * @param occurredAtEpochMs the wall-clock time the tap was observed.
     */
    fun recordNotificationAnswerTap(txPushMetadataJson: String?, pushId: String?,
        surface: String?, occurredAtEpochMs: Long) {
        val txPushMetadata = txPushMetadataJson?.let { json ->
            runCatching { com.google.gson.Gson().fromJson(json, PushMetaData::class.java) }.getOrNull()
        }
        com.telnyx.webrtc.common.notification.CallNotificationReceiver.recordActionObservation(
            com.telnyx.webrtc.sdk.observability.CallReportV2PushEvent.Action.ANSWER,
            txPushMetadata, pushId, surface, occurredAtEpochMs)
    }

    /**
     * Hands every buffered pre-session observation to the reporting owner once its
     * login session is bound on the configured environment, in original occurrence
     * order and with the original occurrence time. A client build that cannot record
     * typed observations keeps its queue; nothing is invented.
     */
    @Synchronized
    internal fun drainPendingNativePushObservations(owner: TelnyxClient) {
        if (!owner.isSessionBound || !owner.isCallReportV2NativePushTypedSupported()) return
        while (pendingNativePushObservations.isNotEmpty()) {
            val pending = pendingNativePushObservations.removeFirst()
            try {
                owner.recordCallReportV2NativePushObservation(
                    pending.observation, pending.occurrenceEpochMs, null)
            } catch (_: Exception) { /* Telemetry cannot fail drain flows. */ }
        }
    }

    @Synchronized
    internal fun pendingNativePushObservationCount(): Int = pendingNativePushObservations.size

    @Synchronized
    internal fun pendingNativePushObservationSnapshot(): List<PendingNativePushObservation> =
        pendingNativePushObservations.toList()

    @Synchronized
    internal fun droppedNativePushObservationCounter(): Long = droppedNativePushObservationCount

    /** Test isolation only: production never clears buffered observations on reset. */
    @Synchronized
    internal fun clearPendingNativePushObservationsForTest() {
        pendingNativePushObservations.clear()
        droppedNativePushObservationCount = 0
        detachedReportingOwner = null
        cleanupPushCallId = null
    }

    private var _telnyxClient: TelnyxClient? = null
    val telnyxClient
        get() = _telnyxClient

    private var _currentCall: Call? = null
    val currentCall
        get() = _currentCall

    /**
     * Dispatcher for the deferred call-service stop: the flush outlives the call object and
     * must never run on the main thread or block hang-up UX. Injectable for deterministic tests.
     */
    @Volatile
    internal var callServiceFlushDispatcher: CoroutineDispatcher = Dispatchers.Default
    /** The single in-flight deferred stop; all access is serialized on [TelnyxCommon] itself. */
    private var pendingCallServiceStop: Job? = null

    private val _heldCalls = MutableStateFlow<List<Call>>(emptyList())
    val heldCalls: StateFlow<List<Call>>
        get() = _heldCalls

    /**
     * State flow for call quality metrics of the current call.
     * Observe this flow to display real-time call quality metrics in the UI.
     */
    private val _callQualityMetrics = MutableStateFlow<CallQualityMetrics?>(null)
    val callQualityMetrics: StateFlow<CallQualityMetrics?> = _callQualityMetrics.asStateFlow()

    /**
     * State flow for socket connection metrics.
     * Observe this flow to display real-time connection quality in the UI.
     */
    private val _connectionMetrics = MutableStateFlow<SocketConnectionMetrics?>(null)
    val connectionMetrics: StateFlow<SocketConnectionMetrics?> = _connectionMetrics.asStateFlow()
    private var connectionMetricsScope: CoroutineScope? = null

    private val holdStatusObservers: MutableMap<Call, Observer<Boolean>> = mutableMapOf()

    private var _handlingPush = false
    val handlingPush
        get() = _handlingPush

    companion object {
        /** Drain (≤4 s) + linger (2 s) + margin; FCM allows ~10 s for a high-priority message. */
        private const val CLEANUP_PUSH_TELEMETRY_WAIT_MS = 8_000L
        private const val OBSERVED_PUSH_ORIGIN_HISTORY = 128
        private const val AWAIT_DISCONNECTED_PUSH_TELEMETRY_SECONDS = 5L
        private const val PENDING_PUSH_TELEMETRY_BUFFER_LIMIT = 32
        /** Upper bound for pre-session native-push observations; oldest is dropped first. */
        private const val PENDING_NATIVE_PUSH_BUFFER_LIMIT = 64

        /** Hard cap for the deferred call-service stop: settle + Call Report V2 flush. */
        internal const val CALL_REPORT_V2_FGS_FLUSH_MAX_MS = 4_000L
        /**
         * Lets the terminal records enqueue before the flush: the peer's final stats capture
         * runs within 250 ms of the hang-up, so the `call_ended`/summary records exist by then.
         */
        internal const val CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS = 500L

        @Volatile
        private var instance: TelnyxCommon? = null

        /**
         * SDK identity for traffic emitted from the [TelnyxCommon] wrapper.
         *
         * The wrapper identifies itself as `webrtc-android-commons` (the published
         * Commons artifact) so Telnyx can distinguish Commons-wrapped traffic
         * from direct core usage on the wire. The version is sourced from
         * [BuildConfig.COMMONS_VERSION], which is tied to the Commons module's
         * `versionName` — the single authoritative Android Commons version
         * source tied to publishing/build metadata.
         */
        val commonsSdkIdentity: SdkIdentity = SdkIdentity(
            name = "webrtc-android-commons",
            version = BuildConfig.COMMONS_VERSION,
        )

        /**
         * Returns the singleton instance of TelnyxCommon.
         *
         * @return The singleton instance.
         */
        fun getInstance(): TelnyxCommon {
            return instance ?: synchronized(this) {
                instance ?: TelnyxCommon().also { instance = it }
            }
        }
    }

    /**
     * Sets the current active call.
     * Updates the internal `_currentCall` reference, starts/stops the call service,
     * and sets up/clears call quality updates accordingly.
     *
     * `_currentCall` writes are serialized with the deferred call-service stop guard so a
     * stop that is waiting for the Call Report V2 flush can never fire after a new call
     * became current.
     *
     * @param context The application context.
     * @param call The new current call, or null if there is no active call.
     */
    internal fun setCurrentCall(context: Context, call: Call?) {
        call?.let { newCall ->
            telnyxClient?.getActiveCalls()?.get(newCall.callId)?.let {
                synchronized(this) { _currentCall = it }
                // Start the CallForegroundService - if one is not already running
                startCallService(context, it)
                // Setup call quality updates for the new current call
                setupCallQualityUpdates(it)
            }
        } ?: run {
            synchronized(this) { _currentCall = null }
            // if we have no active call, stop the CallForegroundService
            stopCallService(context)
            // Clear call quality updates as there is no current call
            setupCallQualityUpdates(null)
            // reset handling push flag, even if we were not previously handling push
            _handlingPush = false
        }
    }

    /**
     * Registers a call to observe its hold status.
     * When the hold status changes, `updateHeldCalls` is triggered.
     *
     * @param call The call to register.
     */
    internal fun registerCall(call: Call) {
        val holdStatusObserver = Observer<Boolean> { _ ->
            updateHeldCalls()
        }
        holdStatusObservers[call] = holdStatusObserver
        call.getIsOnHoldStatus().observeForever(holdStatusObserver)
    }

    /**
     * Unregisters a call, removing its hold status observer.
     *
     * @param callId The UUID of the call to unregister.
     */
    internal fun unregisterCall(callId: UUID) {
        holdStatusObservers.entries.find { it.key.callId == callId }?.let { entry ->
            entry.key.getIsOnHoldStatus().removeObserver(entry.value)
        }
    }

    /**
     * Starts the `CallForegroundService` if it's not already running.
     * Uses call details to provide information for the service notification.
     *
     * When the service is already running (for example a deferred stop is waiting for the
     * Call Report V2 flush), the ongoing-call notification is refreshed so a stale
     * "call ended" state cannot linger while a new call is active.
     *
     * @param viewContext The context, preferably from a View or Activity.
     * @param call The call for which the service is being started.
     */
    private fun startCallService(viewContext: Context, call: Call?) {
        val pushMetaData = PushMetaData(
            callerName = call?.inviteResponse?.callerIdName ?: "Active Call",
            callerNumber =  call?.inviteResponse?.callerIdNumber ?: "",
            callId =  call?.callId.toString(),
        )

        // Check if the service is already running
        if (CallForegroundService.isServiceRunning(viewContext)) {
            Timber.d("CallForegroundService is already running, refreshing its ongoing call notification")
            CallNotificationService.notifyOngoingCall(viewContext, pushMetaData)
            return
        }

        try {
            // Start the foreground service
            CallForegroundService.startService(viewContext, pushMetaData)
            Timber.d("Started CallForegroundService for ongoing call")
        } catch (e: IllegalStateException) {
            Timber.e(e, "Failed to start CallForegroundService: ${e.message}")
        }
    }

    /**
     * Stops the `CallForegroundService` after a call ends.
     *
     * The stop is deferred until the Call Report V2 records for the ended call are flushed
     * (t057): a background app's network is blocked ~5 s after it leaves the foreground, so
     * stopping the foreground service immediately would queue the final records
     * (`call_ended`, last metrics, call summary) until the next push or foreground.
     * The hang-up UX is unchanged: the ongoing notification is switched to a silent
     * "call ended" state immediately and only the service lifetime is extended.
     *
     * The wait runs on an app-scoped coroutine with a hard cap
     * ([CALL_REPORT_V2_FGS_FLUSH_MAX_MS]); it never blocks the caller. Guards:
     * - a new call that became current during the wait keeps the service (the guard runs
     *   under the same lock that serializes `_currentCall`);
     * - repeated stop requests are coalesced into one wait and one stop.
     *
     * @param context The application context.
     */
    internal fun stopCallService(context: Context) {
        val appContext = context.applicationContext
        try {
            if (!CallForegroundService.isServiceRunning(appContext)) return
            synchronized(this) {
                // Coalesce: one pending stop is enough; it ends with at most one stop.
                if (pendingCallServiceStop?.isActive == true) return
                // The visible "call ended" state changes immediately: replace the ongoing
                // call notification with a silent ending one for the (bounded) flush window.
                CallNotificationService.notifyCallEnding(appContext)
                val client = _telnyxClient
                val flushScope = CoroutineScope(SupervisorJob() + callServiceFlushDispatcher)
                pendingCallServiceStop = flushScope.launch {
                    try {
                        withTimeoutOrNull(CALL_REPORT_V2_FGS_FLUSH_MAX_MS) {
                            // Let the terminal records enqueue first: the peer's final
                            // stats capture runs within 250 ms of the hang-up.
                            delay(CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
                            client?.awaitCallReportV2Flush(
                                CALL_REPORT_V2_FGS_FLUSH_MAX_MS - CALL_REPORT_V2_FGS_FLUSH_SETTLE_MS)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Timber.e(e, "Call Report V2 flush before call service stop failed")
                    } finally {
                        synchronized(this@TelnyxCommon) {
                            pendingCallServiceStop = null
                            // A new call that became current during the wait, or another call
                            // that is still active on the client, keeps the service.
                            if (_currentCall == null && _telnyxClient?.getActiveCalls().isNullOrEmpty()) {
                                try {
                                    CallForegroundService.stopService(appContext)
                                    Timber.d("Stopped CallForegroundService after the Call Report V2 flush")
                                } catch (e: IllegalStateException) {
                                    Timber.e(e, "Failed to stop CallForegroundService: ${e.message}")
                                }
                            }
                        }
                        flushScope.cancel()
                    }
                }
            }
        } catch (e: IllegalStateException) {
            Timber.e(e, "Failed to stop CallForegroundService: ${e.message}")
        }
    }

    /**
     * Retrieves the singleton `TelnyxClient` instance, creating it if necessary.
     *
     * The client is constructed with the [commonsSdkIdentity] so every
     * outbound verto message emitted via this wrapper carries
     * `mobile_sdk_name = "webrtc-android-commons"` and `mobile_sdk_version` matching
     * the Commons module's `versionName`.
     *
     * @param context The application context, needed for client initialization.
     * @return The singleton `TelnyxClient` instance.
     */
    internal fun getTelnyxClient(context: Context): TelnyxClient {
        return _telnyxClient ?: synchronized(this) {
            _telnyxClient ?: TelnyxClient(context.applicationContext, commonsSdkIdentity).also {
                _telnyxClient = it
                // Buffered pre-session observations are delivered when this client binds
                // a login session on its configured environment (after login confirmed),
                // never at bare attach — the environment is not known before then.
                it.onSessionBound = {
                    detachedReportingOwner = null
                    drainPendingNativePushObservations(it)
                }
                while (pendingPushTelemetry.isNotEmpty()) it.recordCallReportV2PushEvent(pendingPushTelemetry.removeFirst())
                observeConnectionMetrics(it)
            }
        }
    }

    /**
     * Applies the trickle ICE preference to the active client session (if any).
     *
     * The session-wide value is normally initialized from `CredentialConfig`/`TokenConfig`
     * at login time; calling this afterwards updates the live session so changes take
     * effect for subsequent calls without reconnecting. If no client is active yet,
     * the value will be picked up from the login config when the user connects.
     *
     * @param enabled True to enable trickle ICE for the session, false to disable it.
     */
    internal fun setSessionTrickleIce(enabled: Boolean) {
        _telnyxClient?.setUseTrickleIce(enabled)
    }

    /**
     * Observes connection metrics from the TelnyxClient and updates the state flow.
     *
     * @param client The TelnyxClient instance to observe
     */
    private fun observeConnectionMetrics(client: TelnyxClient) {
        cancelConnectionMetricsObserver()
        val metricsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        connectionMetricsScope = metricsScope
        metricsScope.launch {
            client.socketConnectionMetricsFlow.collect { metrics ->
                _connectionMetrics.value = metrics
                Timber.d("Connection Quality: ${metrics.quality}, Interval: ${metrics.averageIntervalMs}ms, Jitter: ${metrics.jitterMs}ms")
            }
        }
    }

    private fun cancelConnectionMetricsObserver() {
        connectionMetricsScope?.cancel()
        connectionMetricsScope = null
    }

    /**
     * Resets the singleton `TelnyxClient` instance to null.
     * This forces the client to be re-initialized on the next call to `getTelnyxClient`.
     */
    internal fun resetTelnyxClient() {
        cancelConnectionMetricsObserver()
        _connectionMetrics.value = null
        // Keep a disconnected owner that already bound a session for native-push
        // telemetry only; it is released as soon as a new client binds its session.
        _telnyxClient?.takeIf { it.canReportCallReportV2WhileDisconnected }?.let { detachedReportingOwner = it }
        _telnyxClient = null
    }

    /** Last owner that bound a session before the singleton was reset; native-push telemetry only. */
    @Volatile
    private var detachedReportingOwner: TelnyxClient? = null


    /**
     * Retrieves the singleton encrypted `SharedPreferences` instance for TelnyxCommon.
     * Uses EncryptedSharedPreferences (AES-256) to protect SIP credentials at rest.
     *
     * On first call after upgrade from a previous version, migrates any existing
     * plaintext preferences to the encrypted store and deletes the old file.
     *
     * @param context The application context, needed for accessing SharedPreferences.
     * @return The singleton encrypted `SharedPreferences` instance.
     */
    internal fun getSharedPreferences(context: Context): SharedPreferences {
        return sharedPreferences ?: synchronized(this) {
            sharedPreferences ?: buildEncryptedPrefs(context).also { prefs ->
                sharedPreferences = prefs
                migrateFromLegacyPrefs(context, prefs)
            }
        }
    }

    /**
     * Creates an EncryptedSharedPreferences instance backed by the Android Keystore.
     */
    private fun buildEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            sharedPreferencesKey,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /**
     * One-time migration from the old plaintext SharedPreferences to the new encrypted store.
     * Reads all key-value pairs from the legacy store, writes them to the encrypted store,
     * then deletes the legacy file so the data only exists in encrypted form.
     */
    private fun migrateFromLegacyPrefs(context: Context, encryptedPrefs: SharedPreferences) {
        if (encryptedPrefs.getBoolean(migrationCompleteKey, false)) return

        val legacyPrefs = context.getSharedPreferences(legacySharedPreferencesKey, Context.MODE_PRIVATE)
        val allEntries = legacyPrefs.all

        if (allEntries.isNotEmpty()) {
            val editor = encryptedPrefs.edit()
            for ((key, value) in allEntries) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Set<*> -> @Suppress("UNCHECKED_CAST")
                    (value as Set<String>).let { editor.putStringSet(key, it) }
                }
            }
            editor.putBoolean(migrationCompleteKey, true)
            editor.apply()

            // Delete the legacy plaintext preferences file (API 24+; on API 23 the
            // legacy file is simply cleared in place instead).
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                context.deleteSharedPreferences(legacySharedPreferencesKey)
            } else {
                legacyPrefs.edit().clear().apply()
            }
            Timber.i("Migrated ${allEntries.size} entries from legacy plaintext SharedPreferences to encrypted store")
        } else {
            // No legacy data — just mark migration as complete
            encryptedPrefs.edit().putBoolean(migrationCompleteKey, true).apply()
        }
    }

    /**
     * Sets the internal flag indicating whether a push notification is currently being handled.
     *
     * @param value The new value for the flag.
     */
    internal fun setHandlingPush(value: Boolean) {
        _handlingPush = value
    }

    /**
     * Updates the `_holdedCalls` state flow with the list of currently held calls
     * by filtering the active calls from the `TelnyxClient`.
     */
    private fun updateHeldCalls() {
        _heldCalls.value = telnyxClient?.getActiveCalls()?.entries?.filter { it.value.getIsOnHoldStatus().value == true }?.map { it.value } ?: emptyList()
    }

    /**
     * Sets up or tears down the call quality metric updates for a given call.
     * This should typically be the current active call.
     *
     * @param call The call to monitor, or null to clear metrics and stop monitoring.
     */
    private fun setupCallQualityUpdates(call: Call?) {
        // Clear callback for any previously monitored call that is not the new current call
        // (Includes the case where the previous current call is ending)
        telnyxClient?.getActiveCalls()?.values?.filter { it != call }?.forEach {
            if (it.onCallQualityChange != null) {
                it.onCallQualityChange = null
                Timber.d("Cleared call quality callback for previous call: ${it.callId}")
            }
        }

        if (call == null) {
            // Clear metrics if the new state is no active call
            if (_callQualityMetrics.value != null) {
                _callQualityMetrics.value = null
                Timber.d("Cleared call quality metrics as no call is active.")
            }
        } else {
            // Setup callback for the new current call if it doesn't have one already
            if (call.onCallQualityChange == null) {
                call.onCallQualityChange = { metrics: CallQualityMetrics ->
                    _callQualityMetrics.value = metrics
                }
                Timber.d("Set up call quality callback for current call: ${call.callId}")
            }
        }
    }

    /**
     * Returns a list of supported audio codecs available on the device.
     * This is a convenience method that delegates to the TelnyxClient.
     *
     * @param context The application context
     * @return List of [AudioCodec] objects representing the supported audio codecs
     */
    fun getSupportedAudioCodecs(context: Context): List<AudioCodec> {
        return getTelnyxClient(context).getSupportedAudioCodecs()
    }

}
