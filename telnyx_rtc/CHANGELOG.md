## [3.8.4](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.8.4) (2026-12-04)

### Enhancement
- Upgrade the bundled WebRTC library from 1.1.0 to 1.2.0: the 17 `org.jni_zero.*` runtime classes are repackaged into `com.telnyx.webrtc.lib.jni_zero.*` and the native libraries are rebuilt, so the SDK no longer collides with other WebRTC AARs shipping the same classes (e.g. LiveKit's `io.github.webrtc-sdk:android` resolves `Duplicate class` errors when both are on the classpath). The dependency is now published via JitPack (`com.github.team-telnyx:telnyx-android-webrtc-library:1.2.0`) while the Maven Central publication is on hold pending quota

### Bug Fixing
- Fix a reattached push-when-active call being refused with `CALL DOES NOT EXIST` (-32002) after a Wi-Fi to cellular switch: since #820 a push-when-active call carries two ids (push `call_id` app-facing, INVITE `callID` signaling) and the reattach answer named the app-facing id, which the gateway does not know for that leg — the attach answer now always carries the signaling id (VSUP-378)
- Turn off full network-level logging in release builds: the OkHttp network interceptor logged the WebSocket handshake and bodies unconditionally; its level is now gated behind `BuildConfig.DEBUG`, matching the application-level interceptor (VSDK-1324)

## [3.8.3](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.8.3) (2026-11-27)

### Bug Fixing
- Fix calls remaining active but silent after a Wi-Fi loss and reconnection: a stale `gateway_down` close arriving moments after a re-attach could close the new socket while the `reconnecting` flag had already been cleared, cancelling the pending SDP answer and leaving the call ACTIVE with no audio; the reconnecting snapshot is now taken consistently inside the disconnect path, reconnection handling survives the race window, and abandoned recovery is signalled to the caller instead of leaving a silent active call

## [3.8.2](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.8.2) (2026-11-24)

### Bug Fixing
- Fix signaling deadlock that could cause ANRs and stuck hang-ups: `SignalingHealthMonitor`'s synchronized methods logged the ICE state via a blocking native `PeerConnection.iceConnectionState()` call serviced on the shared WebRTC factory signaling thread, while that same thread could concurrently deliver an ICE change into another `@Synchronized` method — both threads waited on each other, wedging the shared factory so no new call could be placed or answered until process restart (and the BYE was never sent nor the microphone released on hang-up). The last ICE state is now cached in a volatile field updated by the peer observer, so log snapshots no longer call into the native peer connection under the monitor lock (VSUP-365)

### Enhancement
- Add structured error & warning taxonomy: new `TelnyxErrorCode` and `TelnyxErrorRegistry` / `TelnyxWarningRegistry` expose stable, documented codes for socket, call and media failures with the same severity and IDs used by the JS SDK, so apps can branch on machine-readable failures instead of parsing messages (VSDK-393)

### Documentation
- Clarify web opt-in for simultaneous mobile push in the push-notification docs: nested web-client guidance under multi-device flows (VSUP-321)

## [3.8.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.8.1) (2026-11-05)

### Bug Fixing
- Fix native crashes during call teardown (double dispose and use-after-free): overlapping teardown paths (local hangup racing a remote BYE, or a network-recovery reset) could both run the peer close/dispose sequence, or the async stats handler could call `getLocalDescription()`/`getRemoteDescription()` on an already-freed native peer connection — teardown is now claimed atomically so a second caller is a no-op, the peer connection reference is cleared before close/dispose so late async readers see `null` instead of freed memory, and all SDP readers plus the stats timer use a null/disposed snapshot guard (VSUP-324)

## [3.8.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.8.0) (2026-10-23)

### Enhancement
- Add aggregated ICE/DTLS diagnostics to the call report: every call now records the same events the `ICE_DIAG` logcat stream carries (ICE server configuration with redacted credentials, candidate generation, remote candidate additions, ICE gathering/connection and peer connection state transitions, selected candidate pair changes, and answer-sent timestamps) into a new `iceDiagnostic` section in the report's stats array, regardless of the debug flag; each entry carries `tsMs` (event time as an ISO-8601 UTC string, same format as `intervalEndUtc`) and `msFromCallStart` (milliseconds since the call started, measured with the monotonic clock) (VSUP-295)
- Make Trickle ICE a session-wide option configured at login: new `useTrickleIce` flag in `CredentialConfig` and `TokenConfig` (defaults to `false`), applied to every call made or accepted in the session and toggleable at runtime via the new public `TelnyxClient.setUseTrickleIce()` (VSUP-305)
- Implement JS/iOS-parity per-call ICE restart and peer-connection recovery: a per-call `SignalingHealthMonitor` state machine covering transient disconnection debounce, ICE/peer-connection failure handling and correlated signaling health, with an application-triggered public ICE restart API that stays on the existing peer connection when possible and performs one bounded reattach fallback if media cannot recover (VSDK-678)
- Add `mobile_sdk_name` + `mobile_sdk_version` to outbound verto messages so Telnyx servers can distinguish core SDK traffic from Android Commons wrapper traffic; core identity `webrtc-android`, Commons identity `webrtc-android-commons`; legacy `User-Agent` field preserved unchanged (VSDK-767)
- Add detailed ICE/DTLS diagnostic logging on Peer connection state transitions, selected candidate pairs, gathering policy and answer timestamps — enable via `adb logcat -s ICE_DIAG:*` when investigating delayed audio after answer (VSUP-295)

### Bug Fixing
- Fix minified (R8-enabled) consumer apps failing call setup because the SDK AAR shipped without the consumer proguard rules that `defaultConfig` referenced: keep rules for Gson-serialized SDK models now ship inside the AAR and are applied automatically by consumer apps with shrinking enabled (no card — PR #882)
- Upgrade the bundled WebRTC library `com.telnyx.webrtc.lib:library` from 1.0.1 to 1.1.0 (WebRTC M144.7559.15), with embedded consumer proguard rules so minified consumer apps no longer strip JNI-referenced classes (no card — PR #883)

### Breaking
- Remove the per-call `useTrickleIce` parameters from `TelnyxClient.newInvite()`, `TelnyxClient.acceptCall()` and the `telnyx_common` call use cases (`SendInvite`, `AcceptCall`, `EndCurrentAndAcceptIncoming`, `HoldCurrentAndAcceptIncoming`, `AnswerIncomingPushCall`) — use the login config option or the session-wide setter instead (VSUP-305)

## [3.7.3](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.7.3) (2026-10-02)

### Enhancement
- Add `sendWebRTCStatsViaSocket` config option to `CredentialConfig` and `TokenConfig`, enabling WebRTC debug report frames (`debug_report_start`, `debug_report_data`, `debug_report_stop`) to be sent via socket without requiring `debug = true` (VSDK-728)

## [3.7.2](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.7.2) (2026-09-25)

### Bug Fixing
- Tolerate missing identifiers (`telnyx_session_id`, `telnyx_leg_id`) during call reattachment after network interruption (VSUP-238)
- Preserve pending push calls until INVITE cleanup (VSUP-205)
- Fix `deriveTurns443Url` edge cases and align TURNS host with JS SDK (VSUP-184)
- Align production TURNS defaults with JS SDK (VSDK-502)
- Fix token login ignoring configured `ringBackTone` (VSUP-243)

### Enhancement
- Decouple call quality metrics from debug flag — new `enableCallQualityReports` and `callQualityReportInterval` config options (VSDK-608)
- Remove `turn2.telnyx.com` from default ICE servers (VSDK-630)
- Upgrade `compileSdk` to 36 (Android 16) and `targetSdk` to 36 for all sample apps to meet Google Play deadline (31 August 2026). Update AGP from 8.6.1 to 8.7.3 (VSDK-469). Library modules (`telnyx_rtc`, `telnyx_common`) intentionally keep `targetSdkVersion 34` so SDK consumers are not forced onto the API 36 behavior band.
- Migrate to `EncryptedSharedPreferences` and restrict backup extraction (SEC-279)

## [3.7.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.7.1) (2026-07-28)

### Bug Fixing
- Fix pushWhenActive timing race: pass config's `pushWhenActive` directly to `processCallFromPush()` instead of relying on session config that hasn't been saved yet, so call ID remapping works on the push-when-active path

## [3.7.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.7.0) (2026-07-24)

### Enhancement
- Add TURNS port 443 as default ICE server fallback for networks that block non-standard ports (VSDK-281)
- Expose active calls by app-facing call ID for remapped push calls so `getActiveCalls()` returns the call ID the app sees, not the internal signaling ID

### Bug Fixing
- Harden WebSocket login against connect/disconnect race condition: guard duplicate `onOpen` callbacks, wrap GSON parse in try-catch with raw payload logging, and schedule automatic jittered retry on parse failure during initial connect (VSDK-441)
- Fix trickle ICE race in Peer.kt: guard `queuedCandidates` and `answerSent` with a `ReentrantLock` so ICE candidates generated during ANSWER flush are not lost, preventing `ConcurrentModificationException` and incomplete media negotiation (VSUP-148)
- Back `TelnyxClient.calls` with `ConcurrentHashMap` for thread safety under concurrent access from OkHttp socket dispatcher, public API, and call state callbacks (VSDK-335)
- Untrack `google-services.json` from sample apps to prevent leaking Firebase credentials; add templates with empty API keys (VSDK-349)
- Show disconnect button during connecting phase in Android demo app so users can cancel outbound calls before they ring (VSDK-352)
- Tear down active calls through proper per-call cleanup (stats reporter, call ID aliases, pending ICE candidates, latency tracking) when reconnection timeout fires after 60 seconds, so the app returns to profile selection state instead of leaving a stale call with a Disconnect button

## [3.6.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.6.1) (2026-07-17)

### Enhancement
- Auto-include `pn_late_fanout` alongside `push_when_active` in login `userVariables` for push-when-active multi-device routing
- Expose Compose test tags as resource IDs for Maestro/UiAutomator E2E test automation

### Bug Fixing
- Use the push payload `call_id` as the stable app-facing ID for push-when-active remaps while keeping the socket `callID` for answer/end signaling.
- Cancel decline service scope per startId and isolate decline-push client from main SDK client (VSDK-332)

## [3.6.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.6.0) (2026-07-16)

### Enhancement
- Auto-include `answered_device_token` in `telnyx_rtc.answer` from the configured `fcmToken` for push-when-active flows (VSDK-431)
- Add `pushWhenActive` support to `CredentialConfig` and `TokenConfig` so apps can opt in to receiving push notifications while a client is active. Default behavior is unchanged for existing users.
- Add `Answered Elsewhere` push cleanup handling to dismiss incoming call notifications and stop ringing services when a call is picked up on another device.
- Push answer and decline flows now correctly preserve the user-selected environment (production vs development) across app restarts and config recreations.
- Add guidance for push-when-active multi-device flows, answered-elsewhere cleanup, and missed-call notification handling in the push notification docs and sample READMEs.
- Add missing latency measurement milestones (WEBRTC-3426)

### Bug Fixing
- Store parent scope for discarded coroutine jobs in TelnyxClient to prevent coroutine leaks (VSDK-333)
- Bound cancellable scope in TelnyxCommon.observeConnectionMetrics to prevent connectivity subscription leak (VSDK-331)
- Fix MediaPlayer leak in playRingtone and uncaught NPE in playRingBackTone (VSDK-330)
- Fix CallTimings portal parsing (VSDK-170)

## [3.5.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.5.0) (2026-03-20)

### Enhancement
- WebRTC Call Stats and Troubleshooting Tool with JSON export and automatic upload to voice-sdk-proxy (WEBRTC-3227)
- Add ICE candidate pair details to Call Stats including connection state, network type, and candidate info (WEBRTC-3346)
- Add transport stats (dtlsState, iceState, srtpCipher, tlsVersion) to call report intervals (WEBRTC-3415)
- Add audioLevelAvg for inbound/outbound audio per stats interval (WEBRTC-3414)
- Add SDK latency measurement for WebRTC call establishment with milestone tracking (WEBRTC-3276)
- Handle telnyx_call_control_id in answer for Call Control integration (WEBRTC-3341)

### Bug Fixing
- Fix clientState truncation when payload exceeds 57 bytes due to Base64.DEFAULT newline insertion (ENGDESK-50462)
- Prevent SIGSEGV crash in WebRTCReporter stats timer after PeerConnection teardown

## [3.4.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.4.1) (2026-03-05)

### Enhancement
- Add conversation_id parameter to anonymous login methods for joining existing conversations (WEBRTC-3319)

### Bug Fixing
- Fix CallState.CONNECTING emitted on active call when receiving a second incoming call

## [3.4.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.4.0) (2025-02-18)

### Enhancement
- ICE Trickle Support for faster call setup
- Port TURN/STUN server configuration changes with custom ICE servers support
- Add DebugDataCollector for call debug logging
- Call Connection Benchmarking support
- Add answered_device_token parameter for push notification call answering
- Add DEV_TURN and DEV_STUN constants for development environment
- Support for starting calls with muted microphone (Invite/Answer muted)

### Bug Fixing
- Fix incorrect client ready state on failed login
- Retry with exponential backoff when server closes during reconnection

## [3.3.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.3.0) (2025-11-18)

### Enhancement
- Support for base64 encoded images in AI assistant messages
- Added AudioConstraints data class on invite and answer to allow for echoCancellation, noiseSuppression and autoGainControl

### Bug Fixing
- When TxSocket is now closing by close() instead of cancel() to prevent onError callback

## [3.2.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.2.0) (2025-10-22)

### Enhancement
- Connection State Exposure with DISCONNECTED, CONNECTED, RECONNECTING, CLIENT_READY states
- Expose Socket Connection Quality
- ICE Candidates Renegotiation

### Bug Fixing
- Preferred Audio Codec Implementation

## [3.1.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.1.0) (2025-08-27)

### Enhancement
- Anonymous Login + AI Agent related features 
- Preferred Codec implementation

## [3.0.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/3.0.0) (2025-07-17)

### Enhancement
- Implemented forceRelayCandidate parameter in Android WebRTC SDK.
- Migration from LiveData to Flows. (LiveData still supported for backward compatibility however methods are marked as deprecated)

## [2.0.2](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/2.0.2) (2025-06-17)

### Enhancement
- Add Region parameter available to be set. This allows developers to restrict connection only to some regions.
- Add parameter for prefetching ice candidates during call initiation.

### Bug Fixing
- Fixed an issue where the Termination Cause was always 'USER_BUSY' regardless of current call state. Now, when terminating an active call, the state will be 'NORMAL_CLEARING' and when rejecting an invite, the Termination Cause will be 'USER_BUSY'.

## [2.0.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/2.0.1) (2025-06-08)

### Enhancement
- Further enhance error handling by modifying SocketObserver's onError method signature to include the Error Code as well as the Message.

## [2.0.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/2.0.0) (2025-05-22)

### Enhancement
- Expose Call Termination Reasons in SDK and Surface Error Messages and Codes outside of the SDK. This allows developers to handle call termination reasons and error messages more effectively in their applications.

## [1.7.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.7.0) (2025-05-08)

### Enhancement
- Add Call Quality metrics to the SDK to provide insights into call performance and quality. This is handled on a per call basis via a debug parameter and is different to the debug parameter passed at a config level.

### Bug Fixing
- Ice Candidate Collection is now handled in the call object rather than universally in TelnyxClient, allowing for concurrent outgoing calls to be made without interference. This change improves the handling of multiple calls and ensures that each call's ICE candidates are managed independently.
- Connection is now recovered after Network lost

## [1.6.4](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.6.3) (2025-04-23)

### Bug Fixing
- Natively use transceivers to handle audio and video tracks instead of using separate streams. This change improves the handling of audio and video tracks in WebRTC calls, ensuring better compatibility with various devices and networks.
- Further enhance Ice Candidate Collection when answering calls to ensure more suitable candidates are used in the SDP.
- SDP Munging is now handled natively in the WebRTC library, which improves the overall performance and reliability of the call setup process.

## [1.6.3](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.6.3) (2025-04-08)

### Bug Fixing
- Enhanced Ice Candidate Collection when answering calls to ensure more suitable candidates are used in the SDP.

## [1.6.2](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.6.2) (2025-03-28)

### Bug Fixing
- Provide proper feedback when codec error occurs through the `onError` callback.
- Tag logs for easier identification.


## [1.6.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.6.1) (2025-03-20)

### Bug Fixing
- Fixed an issue where we were including local candidates in the SDP offer, which was causing issues with some networks.
- Adjusted the Peer class to also use the provided Logger when logging messages so that these can be used by a custom logger provided by the user (or our default logger if none is provided).

## [1.6.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.6.0) (2025-03-07)

### Enhancement
- Added reconnect timeout functionality to handle call reconnection failures.

## [1.5.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.5.0) (2025-03-07)

### Enhancement

- Disable Push Notification call is now simplified, no longer requiring parameters to be passed in the SDK. We instead use the last logged in user to disable push notifications. This Aligns with our iOS and Flutter implementations
- Added the ability to pass your own custom logger when connecting to redirect logs to your own logging system or log using a different chosen library.
- Added new CallStates to represent DROPPED and RECONNECTING states in regards to network drops while on a call.

### Bug Fixing
- Fixed an issue where listeners declared before connecting to the SDK would not receive events.

## [1.4.4](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.4.4) (2025-02-04)

### Enhancement

- Add Debug Stats ability by passing bool to Connection allowing you to see stats of calls in portal
- Remove BugSnag from SDK to reduce size as it is no longer required

## [1.4.3](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.4.3) (2025-01-22)

### Bug Fixing

- Fix missing STUN or TURN Candidates in SDP

## [1.4.2](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.4.2) (2024-11-18)

### Enhancement

- ICE candidates are no longer added to the peer connection after the establishment of the call to prevent use of ICE candidates that are not negotiated in the SDP.

## [1.4.2-beta](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.4.2-beta) (2024-10-31)

### Enhancement

- Implemented websocket and RTC peer reconnection logic in the event of a network disconnect or network switch.

## [1.4.1](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.4.1) (2024-10-31)

### Enhancement

- Implemented websocket and RTC peer reconnection logic in the event of a network disconnect or network switch.

## [1.4.0](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.4.0) (2024-09-18)

### Enhancement

- Updated WebRTC library and added reconnection logic for Socket and Voice-SDK-ID.

## [1.3.9](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.3.9) (2024-08-27)

### Bug Fixing

- Fixed SSL error on Android 8.1.

## [1.3.8](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.3.8) (2024-08-15)

### Enhancement

- Improved stability of WebRTC session reconnection logic.

## [1.3.7](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.3.7) (2024-08-01)

### Enhancement

- Added new ICE server configuration and enhanced logging for troubleshooting.

## [1.3.6](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.3.6) (2024-07-20)

### Bug Fixing

- Refactored audio handling logic for improved compatibility with low-end devices.

## [1.3.5](https://github.com/team-telnyx/telnyx-webrtc-android/releases/tag/1.3.5) - 2024-07-10

### Bug Fixing

- Fix JVM issue with the androidxlifecycle. The androidxlifecycle observer  onChanged(..) method was updated to  fun onChanged(value: T) which was previously fun onChanged(value: T) the cause of the issue.
