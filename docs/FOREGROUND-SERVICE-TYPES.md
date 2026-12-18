# Foreground service types by call state (issue #2)

This matrix documents which foreground-service type mask each
`SipForegroundService` state passes to `startForeground`, which manifest
prerequisites gate it, and where the machine-checked proof lives. The doc
is pinned to the code by `scripts/test_fgs_type_docs.py`; the masks
themselves are audited against the manifest by
`scripts/check_foreground_service_types.py` (CI). If a row below stops
matching the code, the pinning test fails.

Every mask is decided upfront by the pure `FgsTypePolicy.stateMask`
policy (`service/FgsTypePolicy.kt`, pinned by `FgsTypePolicyTest`); no
call site invents a mask, and no failure ever switches to a different
type (see Failure semantics).

## Manifest declaration

`SipForegroundService` is declared with
`android:foregroundServiceType="phoneCall|dataSync|camera"` and the
permissions `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_PHONE_CALL`,
`FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_CAMERA`, and
`FOREGROUND_SERVICE_DATA_SYNC`.

- `FOREGROUND_SERVICE_TYPE_PHONE_CALL` — used by every ongoing-call and
  idle/registration path below.
- `FOREGROUND_SERVICE_TYPE_DATA_SYNC` — declared in the manifest union
  but passed by no call site: the former `onCreate` registration
  fallback was removed (issue #2), so no code path asserts it.
- `FOREGROUND_SERVICE_TYPE_CAMERA` — added only for video calls whose
  `CAMERA` permission is granted (see `showOngoingCallNotification`).
- `FOREGROUND_SERVICE_TYPE_MICROPHONE` — intentionally never passed:
  no call site in `SipForegroundService.kt` or `FgsTypePolicy.kt` uses
  the microphone type token. Audio capture runs under the declared call
  types; the `FOREGROUND_SERVICE_MICROPHONE` permission stays declared,
  but the type mask is never asserted.

Every type token actually passed is a subset of the manifest union
above. Enforcement is split: the checker enforces it
(`fgs-type-undeclared`) for the literal-type sites, while the two
conditional-mask sites (`showOngoingCallNotification`,
`clearCallNotification`) are allowlisted in the checker as zero-branch
sites and their masks are pinned by
`scripts/test_fg_service_types.py` (`test_runtime_types_subset_of_declared`
scans every `FOREGROUND_SERVICE_TYPE_*` token in the file against the
manifest union). A mutation experiment confirms the split: swapping
the ongoing mask's `PHONE_CALL` token for `MICROPHONE` passes the
checker alone (allowlisted wholesale) but fails that test. Checker
guard-dominance for zero sites remains a recorded hardening idea, not
current behaviour.

## State matrix

| State | Entry point | Notification | API 34+ mask | Pre-34 | Fallback |
|---|---|---|---|---|---|
| Registration / idle (service start) | `onCreate` | `STATUS_NOTIFICATION_ID` | `phoneCall` | type `0` (allowlisted) | failure → `fgs_start_failed` log + `stopSelf()` (no did-not-start crash, no type retry) |
| Ongoing active call (incl. active audio) | `showOngoingCallNotification` | `ONGOING_FOREGROUND_NOTIFICATION_ID` | `phoneCall\|camera` iff video call **and** `CAMERA` permission granted, else `phoneCall` | type `0` (allowlisted) | failure → `fgs_start_failed` log + plain notification (no FGS promotion, no type retry) |
| Recording while on a call | (none — no service call) | unchanged ongoing-call notification | unchanged: `microphone` type is never asserted (see below) | same | — |
| Incoming ringing | `showIncomingCallNotification` | incoming-call notification | no `startForeground` call — posts on the already-running service; `FgsTypePolicy` `RINGING` mask is `null` (no-op) | same | — |
| Call ended → idle restore | `clearCallNotification` | `STATUS_NOTIFICATION_ID` | `phoneCall` | type `0` (allowlisted) | `fgs_start_failed` log only; status notification not restored |
| Teardown | `onDestroy`, `onTaskRemoved`, `stopSelf()` paths | none posted | no `startForeground` call; `onDestroy` stops the #489 remote-control loopback server first, then push/Tailscale/SIP and cancels the scope, `onTaskRemoved` keeps the service alive (re-`start()`) only while an account/Tailscale/push feature is enabled or remote control is enabled | — | — |

API gates in code are `Build.VERSION.SDK_INT >=
Build.VERSION_CODES.UPSIDE_DOWN_CAKE` (API 34). Foreground service types
do not exist below Android 14, so the pre-34 branches pass the literal
type `0`; each such site is allowlisted with a mandatory reason in the
checker's `ZERO_TYPE_ALLOWLIST`
(`scripts/check_foreground_service_types.py`), which is the source of
truth for the zero-type suppressions. The checker also accepts the
legacy manifest-inheriting overloads; no site in `SipForegroundService`
relies on them for its typed paths.

## Failure semantics (no silent type switching)

- **Intended mask only.** Each transition asks `FgsTypePolicy.stateMask`
  for exactly one mask and passes that mask to `startForeground`. If
  that call fails, no code path retries with a different mask — neither
  the former `onCreate` `dataSync` fallback nor the former
  phoneCall-only retry after a camera-mask failure exists any more.
- **Structured failure log.** A failed intended mask logs one line,
  `fgs_start_failed state=<state> mask=<decimal> cause=<ExceptionSimpleName>`,
  and records the same `state=`/`mask=`/`cause=` triple in
  `lastFgsFailure` on the service. Only the exception category is
  logged — never its message or payload.
- **Degrade, don't switch.** Registration failure stops the service
  (`stopSelf()`, avoiding a did-not-start crash); ongoing-call failure
  falls back to the plain call notification for that update; idle
  restore failure only logs and leaves the status notification
  unrestored.
- **Camera permission absent is not a failure.** For a video call
  without the `CAMERA` permission the policy excludes the `camera` bit
  upfront, and the service logs the info line
  `camera_type_not_asserted state=ACTIVE_VIDEO mask=<decimal>`. No
  `fgs_start_failed` line is emitted for that case.
- **Successful transitions are recorded.** Each successful
  `startForeground` stores the asserted mask in `activeFgsType` and
  logs one line, `fgs_type state=<state> mask=<decimal>`, which is the
  greppable logcat complement to `dumpsys` (which shows e.g.
  `types=0x4` at idle).
- **Denied service starts.** The `start()` wrapper now returns
  `Boolean` (true iff `startForegroundService` dispatched without an
  exception) and logs `fgs_start_denied state=service_start` itself on
  failure. The boot caller logs `fgs_start_denied state=boot` and the
  incoming-SIP caller logs `fgs_start_denied state=incoming` when the
  returned value is false; other callers may ignore the return value.

## Prerequisites per state

- **Registration / idle:** service declared in the manifest with the
  type union above; the `startForeground` call inside `onCreate` is
  wrapped so a failure stops the service instead of crashing. The
  caller-side `start()` wrapper (which calls `startForegroundService`)
  returns whether the dispatch succeeded; if `startForegroundService`
  itself is refused `onCreate` never runs, and the wrapper plus the
  boot/incoming callers log `fgs_start_denied` (see above).
- **Ongoing call:** attempted only when `SDK_INT >= S` (API 31) and a
  service instance is live (`activeInstance != null`); otherwise no
  `startForeground` is attempted and a plain notification is posted.
  For the `camera` bit only — runtime `CAMERA` permission granted
  *and* the call is a video call; both are checked at notification
  time and decided by `FgsTypePolicy`. A missing `CAMERA` permission
  excludes the bit upfront (with a `camera_type_not_asserted` info
  line); an actual `startForeground` failure is recorded and falls
  back to a plain notification for that update, with no mask retry.
  Active call audio runs under this same `phoneCall` mask; there is no
  separate audio state and no `RECORD_AUDIO`-gated type promotion in
  the service.
- **Recording:** starting/stopping a call recording makes no
  `SipForegroundService` call and asserts no `microphone` type. This is
  an open decision, not a settled one: `docs/RECORDING.md` states the
  enabling change must add the `microphone` type while recording plus a
  permission-loss stop hook, and `PLAY-READINESS.md` leaves the
  microphone service type unchecked. Until that decision lands, the
  accurate statement is only that no call site passes the token.
- **Incoming ringing:** `showIncomingCallNotification` itself makes no
  `startForeground` call and posts on the already-running service;
  `FgsTypePolicy.stateMask(RINGING, ...)` returns `null` to document
  that no-op. The ringing *flow* first calls the `start()` wrapper
  (`UnifiedCallCoordinator` incoming path, before the incoming UI), so
  if the service was not already running, ringing may rely on a fresh
  background start, and the caller now learns via the returned
  `Boolean` whether that dispatch succeeded (logging
  `fgs_start_denied state=incoming` on false). The full-screen path
  is gated by `canUseFullScreenIntentCompat`.
- **Idle restore:** same `phoneCall` type as registration; the ongoing
  notification is cancelled only after the status start succeeds. If no
  service instance is live, the ongoing notification is cancelled and
  no `startForeground` is attempted at all.
- **Teardown:** `onDestroy` stops the #489 remote-control loopback
  server first, then push/Tailscale/SIP and cancels the scope without
  posting anything; `onTaskRemoved` re-starts the service
  (keep-alive) only when an enabled SIP account, embedded Tailscale,
  direct push, or the #489 remote-control enabled marker is present;
  the `stopSelf()` paths are the `onCreate`
  failure exit above and the no-feature-configured exit after
  account sync. No teardown path switches to an unrelated type.
- **Denied starts generally:** every failure path is `runCatching` plus
  a structured log line (exception simple name only); no site attempts
  a substitute type, and no caller branches on a failed start beyond
  the `fgs_start_denied` lines above. Revoking `CAMERA` takes effect
  for the mask at the next ongoing-notification update (the policy
  then returns `phoneCall`-only). Whether the declared-but-unused
  `dataSync` manifest type and the declared-but-unused
  `FOREGROUND_SERVICE_MICROPHONE` permission satisfy Play's
  foreground-service declarations is the open `PLAY-READINESS.md`
  gate; this doc records code behaviour only and decides neither.

## Verification

- `python3 scripts/check_foreground_service_types.py` — exit 0 with no
  unallowlisted findings (also run in CI).
- `python3 -m unittest scripts.test_fgs_type_docs` — pins this matrix
  to the type constants, entry points, and manifest declaration above.
- `python3 scripts/test_fg_service_types.py` — pins the failure-logging
  sites (start wrapper, `onCreate`, ongoing downgrade). Run it directly
  or via `python3 -m unittest`; both must execute the tests (a direct
  run that executes zero tests is a false green).
- `FgsTypePolicyTest` (unit tests) — pins the mask matrix, including
  camera granted/denied, video off, and the ringing no-op.
- On-device exercise of API 34+ type enforcement (invalid-type
  refusal paths) remains the device-side complement to this static
  proof.
