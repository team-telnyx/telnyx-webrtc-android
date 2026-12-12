/*
 * Copyright © 2021 Telnyx LLC. All rights reserved.
 */

package com.telnyx.webrtc.common.notification

import com.telnyx.webrtc.common.TelnyxCommon
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.google.gson.Gson
import com.telnyx.webrtc.common.ProfileManager
import com.telnyx.webrtc.common.TelnyxViewModel
import com.telnyx.webrtc.common.util.toCredentialConfig
import com.telnyx.webrtc.common.util.toTokenConfig
import com.telnyx.webrtc.sdk.TelnyxClient
import com.telnyx.webrtc.sdk.model.PushMetaData
import com.telnyx.webrtc.sdk.model.SocketMethod
import com.telnyx.webrtc.sdk.model.SocketStatus
import com.telnyx.webrtc.sdk.model.TxServerConfiguration
import com.telnyx.webrtc.sdk.verto.receive.LoginResponse
import com.telnyx.webrtc.sdk.verto.receive.ReceivedMessageBody
import com.telnyx.webrtc.sdk.verto.receive.SocketResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Background service for handling call decline without launching the main application.
 * This service connects to the socket, sends a login message with decline_push parameter,
 * and then disconnects.
 */
class BackgroundCallDeclineService : Service() {

    companion object {
        const val EXTRA_TX_PUSH_METADATA = "tx_push_metadata"
        private const val CONNECTION_TIMEOUT_MS = 10000L // 10 seconds timeout
    private const val CALL_REPORT_V2_FLUSH_TIMEOUT_MS = 4000L

        /**
         * Starts the background call decline service.
         *
         * @param context The application context.
         * @param txPushMetadata The push metadata containing call information.
         */
        fun startService(context: Context, txPushMetadata: PushMetaData?) {
            val intent = Intent(context, BackgroundCallDeclineService::class.java).apply {
                putExtra(EXTRA_TX_PUSH_METADATA, txPushMetadata?.toJson())
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val operationLock = Any()
    private var activeOperation: DeclineOperation? = null

    private class DeclineOperation(val startId: Int) {
        var operationJob: Job? = null
        var timeoutJob: Job? = null
        var socketStatusJob: Job? = null
        var disconnectJob: Job? = null
        var telnyxClient: TelnyxClient? = null
        private var isCompleting = false

        fun markCompleting(): Boolean = synchronized(this) {
            if (isCompleting) {
                false
            } else {
                isCompleting = true
                true
            }
        }

        fun cancel(reason: String) {
            val cancellation = CancellationException(reason)
            operationJob?.cancel(cancellation)
            timeoutJob?.cancel(cancellation)
            socketStatusJob?.cancel(cancellation)
            disconnectJob?.cancel(cancellation)
        }

        fun disconnectClient(reason: String) {
            val client = telnyxClient ?: return
            disconnectClient(client, reason)
        }

        fun disconnectClient(client: TelnyxClient, reason: String) {
            if (telnyxClient === client) {
                telnyxClient = null
            }
            try {
                client.disconnect()
            } catch (e: Exception) {
                Timber.e(e, "Failed to disconnect background decline client: $reason")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.d("BackgroundCallDeclineService started")

        val txPushMetadataJson = intent?.getStringExtra(EXTRA_TX_PUSH_METADATA)
        val txPushMetadata = if (txPushMetadataJson != null) {
            try {
                Gson().fromJson(txPushMetadataJson, PushMetaData::class.java)
            } catch (e: Exception) {
                Timber.e(e, "Failed to parse push metadata")
                null
            }
        } else {
            null
        }

        if (txPushMetadata != null) {
            performBackgroundDecline(txPushMetadataJson, startId,
                runCatching { java.util.UUID.fromString(txPushMetadata.callId) }.getOrNull())
        } else {
            Timber.w("No push metadata provided, stopping service")
            stopServiceForStart(startId, "No push metadata provided")
        }

        return START_NOT_STICKY
    }

    /**
     * Performs the background call decline operation.
     *
     * @param txPushMetaData The push metadata as JSON string.
     * @param startId The service start id associated with this decline request.
     */
    private fun performBackgroundDecline(txPushMetaData: String?, startId: Int, pushCallId: java.util.UUID?) {
        val operation = DeclineOperation(startId)
        activateOperation(operation)

        operation.operationJob = serviceScope.launch {
            try {
                ProfileManager.getProfilesList(this@BackgroundCallDeclineService).lastOrNull()?.let { lastProfile ->
                    val fcmToken = lastProfile.fcmToken ?: ""
                    if (fcmToken.isBlank()) {
                        // The integration observed no usable token for this decline
                        // registration. This says nothing about what the provider returned.
                        runCatching {
                            com.telnyx.webrtc.common.TelnyxCommon.getInstance().recordV2NativePushObservation(
                                NativePushHelperObservations.tokenUnavailable(),
                                occurrenceEpochMs = System.currentTimeMillis())
                        }
                    }

                    if (!isActiveOperation(operation)) {
                        Timber.d("Skipping client creation for superseded background decline startId=${operation.startId}")
                        return@launch
                    }

                    val telnyxClient = TelnyxClient.createDeclinePushClient(applicationContext)
                    operation.telnyxClient = telnyxClient

                    if (!isActiveOperation(operation)) {
                        Timber.d("Disconnecting superseded background decline startId=${operation.startId}")
                        operation.disconnectClient(telnyxClient, "Superseded after background decline client creation")
                        return@launch
                    }

                    // A cold-process Reject does not create the normal Common client.
                    // Drain only this operation's call, never observations for another push.
                    pushCallId?.let { TelnyxCommon.getInstance().drainPushTelemetry(it, telnyxClient) }

                    // Set up timeout to ensure service doesn't run indefinitely
                    operation.timeoutJob = launch {
                        delay(CONNECTION_TIMEOUT_MS)
                        Timber.w("Background decline operation timed out")
                        finishAndStop(operation, "Background decline operation timed out")
                    }

                    // Observe socket responses to handle login success - must be done on main thread
                    operation.socketStatusJob = launch(Dispatchers.Main) {
                        telnyxClient.socketResponseFlow
                            .collectLatest { response ->
                                handleSocketResponse(response, operation)
                            }
                    }

                    if (!isActiveOperation(operation)) {
                        Timber.d("Skipping connect for superseded background decline startId=${operation.startId}")
                        return@launch
                    }

                    // Connect with decline_push parameter
                    if (!lastProfile.sipToken.isNullOrEmpty()) {
                        telnyxClient.connectWithDeclinePush(
                            serverConfigurationFor(lastProfile.isDev),
                            lastProfile.toTokenConfig(fcmToken).copy(autoReconnect = false),
                            txPushMetaData
                        )
                    } else {
                        telnyxClient.connectWithDeclinePush(
                            serverConfigurationFor(lastProfile.isDev),
                            lastProfile.toCredentialConfig(fcmToken).copy(autoReconnect = false),
                            txPushMetaData
                        )
                    }

                    if (!isActiveOperation(operation)) {
                        Timber.d("Disconnecting superseded background decline startId=${operation.startId}")
                        operation.disconnectClient(telnyxClient, "Superseded after background decline connect")
                        return@launch
                    }
                } ?: run {
                    Timber.w("No profile found, stopping service")
                    finishAndStop(operation, "No profile found")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error during background decline operation")
                finishAndStop(operation, "Error during background decline operation")
            }
        }
    }

    private fun activateOperation(operation: DeclineOperation) {
        val previousOperation = synchronized(operationLock) {
            activeOperation.also { activeOperation = operation }
        }

        previousOperation?.let { previous ->
            Timber.d(
                "Superseding background decline startId=${previous.startId} with startId=${operation.startId}"
            )
            previous.cancel("Superseded by newer background decline startId=${operation.startId}")
            previous.disconnectClient("Superseded by newer background decline")
            stopServiceForStart(previous.startId, "Superseded by newer background decline")
        }
    }

    /**
     * Handles socket responses during the decline operation.
     *
     * @param response The socket response.
     * @param operation The decline operation associated with this response collector.
     */
    private fun handleSocketResponse(response: SocketResponse<ReceivedMessageBody>, operation: DeclineOperation) {
        when (response.status) {
            SocketStatus.MESSAGERECEIVED -> {
                if (response.data?.method == SocketMethod.LOGIN.methodName) {
                    val loginResponse = response.data?.result as? LoginResponse
                    if (loginResponse != null) {
                        Timber.d("Login successful for decline operation, disconnecting")
                        // Login successful, now disconnect
                        finishAndStop(operation, "Background decline operation completed")
                    }
                }
            }
            SocketStatus.ERROR -> {
                Timber.e("Socket error during decline operation: ${response.errorMessage}")
                finishAndStop(operation, "Socket error during decline operation")
            }
            else -> {
                // Handle other statuses if needed
                Timber.d("Socket status: ${response.status}")
            }
        }
    }

    /**
     * Disconnects from the socket and stops the service.
     */
    private fun finishAndStop(operation: DeclineOperation, reason: String, disconnect: Boolean = true) {
        if (!operation.markCompleting()) {
            Timber.d("Ignoring duplicate finish for background decline startId=${operation.startId}")
            return
        }

        operation.disconnectJob = serviceScope.launch {
            try {
                operation.timeoutJob?.cancel()
                operation.socketStatusJob?.cancel()

                // The decline tap observed on the notification is the SDK decline boundary
                // for the push call: emit its call_action(decline) and the terminal
                // call_ended BEFORE the disconnect, then flush the bounded Call Report V2
                // queue while the transport is still alive. Rejection/login has already
                // completed; only this local cleanup may wait, with a hard bounded
                // best-effort budget; never wait for a server ACK. The flush is the same
                // contract as TelnyxClient.awaitCallReportV2Flush: drain (≤1.5 s, the
                // shared runtime's own cap) plus the 2 s proxy-forwarding linger before
                // the socket closes.
                if (disconnect) {
                    operation.telnyxClient?.completeDeclinePushCallReporting()
                    operation.telnyxClient?.awaitCallReportV2Flush(CALL_REPORT_V2_FLUSH_TIMEOUT_MS)
                }

                Timber.d("$reason, stopping service for startId=${operation.startId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error during disconnect")
            } finally {
                // Cancellation/supersession during the drain must still release this owner.
                if (disconnect) operation.disconnectClient(reason)
                clearActiveOperation(operation)
                stopServiceForStart(operation.startId, reason)
            }
        }
    }

    private fun isActiveOperation(operation: DeclineOperation): Boolean = synchronized(operationLock) {
        activeOperation === operation
    }

    private fun clearActiveOperation(operation: DeclineOperation) {
        synchronized(operationLock) {
            if (activeOperation === operation) {
                activeOperation = null
            }
        }
    }

    private fun stopServiceForStart(startId: Int, reason: String) {
        val stopped = stopSelfResult(startId)
        Timber.d("stopSelfResult($startId)=$stopped: $reason")
    }

    private fun serverConfigurationFor(isDev: Boolean): TxServerConfiguration {
        TelnyxViewModel.mockServerConfigOverride?.let { return it }
        return if (isDev) {
            TxServerConfiguration.development()
        } else {
            TxServerConfiguration.production()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        synchronized(operationLock) {
            activeOperation.also { activeOperation = null }
        }?.let { operation ->
            operation.cancel("BackgroundCallDeclineService onDestroy")
            operation.disconnectClient("BackgroundCallDeclineService onDestroy")
        }
        serviceScope.cancel(CancellationException("BackgroundCallDeclineService onDestroy"))

        Timber.d("BackgroundCallDeclineService destroyed")
    }
}
