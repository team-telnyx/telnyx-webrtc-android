# Native push telemetry (Android SDK implementation)

Status: **published runtime 0.2.4**. This is the Android
side of the proposed native-push extension of contract 2.1 (six event families,
`native_push.proto`, contract head `1e88869ac1a5a6555d8e1156d54b674b7b7b9ea3c2`
pinned in `validation/native-push/inputs/`). The shared observability runtime
0.2.4 is published (JitPack `observability-{api,core,contract,proto,transport-ws}`),
so the default build resolves the public artifacts that own
`NativePushEvents.decode`, the protobuf V2 wire codec and the six typed families.
Local composite qualification still substitutes these coordinates through
`settings.gradle.kts` dependency substitution.

## Frozen interface

`NativePushEvents.decode(name: String, json: String): EventPayload` is the only
way SDK-owned observations reach the shared typed payloads. The Android SDK
builds the payload JSON from SDK-owned facts, hands it to that decoder inside
the candidate factory, and observes the decoded payload through the existing
authenticated `runtime.observe`. Nothing else about queueing, history, replay,
fanout, sequencing or authentication is duplicated: all of it stays in the
shared runtime.

## Capability split

| Variant | Typed six-family support | Behavior |
| --- | --- | --- |
| `v2Candidate` | yes (`NATIVE_V2_TYPED_PUSH_SUPPORTED = true`) | Factory decodes through `NativePushEvents.decode`, then observes; legacy push milestones are replaced by typed observations at migrated boundaries. Selected only for explicit local qualification builds (`callReportV2RuntimeDir`), where the shared modules are substituted with the local composite. |
| `v2Published` | yes (`NATIVE_V2_TYPED_PUSH_SUPPORTED = true`) since runtime 0.2.4 | Compiles against the published 0.2.4 dependency, which owns the typed decoders, the retarget API, the server gate and the protobuf frame codec; identical capabilities to `v2Candidate`. A runtime without the typed decoders would keep legacy `CallReportV2PushEvent` reporting and report every typed observation once as a generic `native_push_typed_unavailable` log — never a fake typed success. |

References to the shared symbols live in both source sets; with runtime 0.2.4 the
two factories are capability-equivalent. `main`, `v2Published`, and all public API
compile against 0.2.4.

## Source checklist: family → actual producer → owner

| Family | Boundary | Owner class | Status |
| --- | --- | --- | --- |
| `push_notification` | `processCallFromPush` — SDK-forwarded push processing (`processing_started`, `processing_result` with `outcome: accepted`) | automatic SDK | implemented (candidate) |
| `push_notification` | FCM service callback (`received`, `fcm_callback`) with the genuine callback time; incoming and cleanup pushes | optional helper (`telnyx_common`) | implemented (published 0.2.4 runtime) |
| `call_notification` | helper surfaces: channels/coverage declaration (`configured`), presentation requested, API result, receiver actions, removal requests | optional helper (`telnyx_common`) | implemented (candidate) |
| `call_notification` | custom UI stages (presentation, action, dismissal, capabilities) | explicit host hook | hook ready; missing host observations stay unknown |
| `push_attachment` | attach start (`login attach_call=true`, `attach_call` RPC) and result: `succeeded` at the real signaling-invite claim, `failed` with `invite_timeout` / `server_error` | automatic SDK | implemented (candidate) |
| `call_action` | `acceptCall` (answer), `endCall` (end), `completeDeclinePushCallReporting` (decline) — SDK API requests, never notification UI gestures | automatic SDK | implemented (candidate) |
| `push_registration` | FCM token states: `token_available` at onNewToken, `token_unavailable` when the integration observes no usable token | optional helper (`telnyx_common`) | implemented (candidate); token values never recorded |
| `push_registration` | further integration states | explicit host hook | hook ready; no producer invented |
| `push_diagnostic` | `fcm_messages_deleted` with no push context, no affected IDs, no counts | optional helper (`telnyx_common`) | implemented (candidate) |
| `push_diagnostic` | PushKit/CallKit diagnostics (iOS only) | explicit host hook or iOS helper | not implemented on Android by design |

Missing host observations are unknown, not failures. The helper routes typed facts
only through the SDK owner this process already has: without an owner nothing is
invented, coverage is not faked, and no arbitrary client is selected. No custom-notification
configuration or delegate takeover was added that does not already exist. The
public support query `TelnyxClient.isCallReportV2NativePushTypedSupported()`
reports build capability honestly (published 0.2.4: true); a void or
unavailable report states a capability gap and is never a delivery
acknowledgement.

Missing host observations are unknown, not failures. No custom-notification
configuration or delegate takeover was added that does not already exist. The
public support query `TelnyxClient.isCallReportV2NativePushTypedSupported()`
reports build capability honestly (published 0.2.4: true); a void or
unavailable report states a capability gap and is never a delivery
acknowledgement.

## Semantics implemented

- **Occurrence timestamps.** Wall-clock and monotonic timestamps are captured in
  the sink before async enqueue, so the envelope timestamp is the original
  occurrence time of each observation, never the drain time. SDK entrypoints
  capture the native wall and monotonic values together; a host that passes
  `occurrenceEpochMs` supplies its genuine callback time instead, and because
  that callback monotonic is unknown, no duration is computed from report
  arrival — only an explicit host duration is recorded. Duration pairing for
  SDK-captured stages happens on the serialized reporting owner from those
  captured occurrence values; two observations with unknown push correlation
  are never paired, and a measured zero is preserved as presence.
- **Observation identity.** Every observation carries an `observation_id` — the
  host's when supplied, otherwise a fresh SDK-generated UUID minted per sink
  invocation. No identity is reused across different boundary observations; the
  shared runtime preserves it across fanout copies and replay.
- **Correlation only when known.** `processCallFromPush` mints one
  integration-created `push_id` per forwarded processing and carries it through
  the attach start/result of that same delivery. That SDK-generated `push_id`
  correlates one locally-forwarded input: it links the observations the SDK
  produced from the input it was handed, and is never a proof that a unique
  provider delivery reached this process. `provider`, `channel`,
  `provider_message_id` are set only when genuinely known (never synthesized
  from call UUIDs); cleanup pushes reaching the SDK report `message_kind` when
  known. The decline boundary reports `message_kind: incoming_call` only when
  push metadata was actually provided.
- **Owner/lease.** SDK-scoped observations (no call) fan out through the shared
  runtime per active call; call-bound observations (`call_action`, the
  signaling-invite attach result) carry the live call lease with leg/session
  ids. A token whose call is gone (stale owner/lease) is rejected in the sink.
  While a push delivery is being processed before any Call object exists, the
  SDK-owned families carry the push metadata call_id instead: the capture holds
  a pending lease for that call id, so `push_notification`, `call_notification`
  and `push_attachment` frames carry `ids.call_id` from the push metadata and a
  callee-side call record can exist (see the pending-call lifecycle below).
- **Pending push call record.** The pending lease is superseded by the real
  Call's `started()` for the same id (push-when-active aliasing) and released
  with `resolved=true` when the INVITE's socket call id differs (no record is
  invented for the pending identity — matching the iOS placeholder behavior).
  Every cleanup without a real call — invite timeout, unmatched BYE before
  INVITE, attach failure, and session teardown — releases the pending lease as
  a missed call with exactly one `call_ended` (`answered=false`, classified
  from the observed cause the way the shared termination vocabulary does:
  busy/rejected/no_answer/cancelled; an unobserved cause stays `cancelled`).
  The background decline path completes the record itself before its disconnect:
  `completeDeclinePushCallReporting` emits the SDK decline `call_action` (the
  same shape as the in-app decline in `endCall`) and then releases the pending
  lease with `call_ended` (`end_reason: rejected`, cause `CALL_REJECTED`), so a
  decline from the notification produces a callee call record; the bounded
  drain that follows flushes both frames while the transport is still alive.
- **No double emission.** Legacy `push_metadata_processed`,
  `push_attach_started` and attach-outcome milestones are emitted only by a
  reporting runtime without the typed decoders; runtimes that own the typed
  decoders (published 0.2.4 and the local qualification candidate) emit the
  typed equivalent instead, so a single semantic observation never appears as
  both a generic fact and a typed event. The legacy public
  `CallReportV2PushEvent` constructor, API and
  PendingIntent dedup behavior are unchanged for hosts.
- **Durations.** Processing and attachment durations are measured inside the
  capture on its own clock, keyed by `push_id`/`attempt_id`; unmeasured stays
  unset, never zero-guessed. Measured zero is preserved as presence.
- **Telemetry isolation.** Every producer path is a narrow telemetry-only
  branch; observations are dropped on size overflow (16 KiB payload cap) or
  decode failure and never throw into business, UI, or FCM flows.

## Helper (telnyx_common) boundaries

- Receipt: `push_notification.received` from the real `onMessageReceived`, with the
  FCM message id as `provider_message_id` when the platform exposed one, `fcm_data`
  or `fcm_notification` as channel, and the classified `message_kind`. The helper
  mints one correlation id per locally-forwarded FCM input for its own chain (receipt,
  presentation, action, removal); it is not a provider delivery proof, and the SDK
  mints its own correlation for the SDK-side processing chain.
- Registration: `token_available` at `onNewToken` (state only, never the token value)
  and `token_unavailable` when the decline flow observes no usable token.
- Diagnostics: `fcm_messages_deleted` carries no push context, no affected IDs and no
  counts; ordinary shared fanout context on the envelope is never attribution.
- Presentation: `presentation_requested` at the real `notify()` boundary and
  `presentation_result` when the API call returns or fails; a failed result is
  recorded and the original error still propagates.
- Actions: the receiver's real action callbacks map to `answer`/`decline`/`end` with
  stable action ids; a SDK API request stays `call_action` and is never claimed as a
  notification action. A cancel without a call identity stays unreported: it is not a
  swipe dismissal.
- Removal: `removal_requested` where the helper actually asks the platform to remove a
  notification; the prompting cause is reported and outcomes are never inferred from
  the removal.

## Known gaps (follow-ups, not fake support)

- The pending push call record is attribution-only: the capture holds a lease so
  push families carry the push metadata call_id and missed-call cleanups end
  with one `call_ended`, but no `call_started` is fabricated for a call that
  never reached the SDK as a real Call. iOS's placeholder Call emits one; the
  Android Call object only exists after the INVITE arrives, and a duplicated
  `call_started` for push-when-active aliasing (same id) is avoided instead.
- iOS-side helpers and `NativePushEvents` consumers in the Apple factory are
  parent-owned; the Android factory mirrors the same frozen decode call.
