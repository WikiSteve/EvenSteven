# es-remote conformance harness (#489 tests 2, 3, 5)

Owner lane: rc-actions (`#489-B` board). Runner integration (matrix
report, parallel targets, red-cell gate) is rc-integrate/rc-transport's
`es-remote conformance` subcommand; these modules are the test-2/3/5
engines it calls. Wheel-building is deliberately not duplicated here.

- `catalog_parity.py` — test 2: seen ids vs `ui-catalog.json` (missing /
  extra / duplicate), both device DTO-v2 nested trees and wire
  `seenTree` shapes. Catalog resolution: `$ES_UI_CATALOG`, else
  `docs/remote-api/ui-catalog.json` (PR #502), else
  `fixtures/mini_catalog.json` (filtered from the real catalog; the
  3 count-sensitive tests skip without the real file).
- `action_equivalence.py` — test 3: same action via API (es-remote CLI
  adapter) and via real finger (`adb input tap` at seen-bounds center,
  `input text` for text fields), verdict on normalized-seen equality +
  screenshot equality (byte-exact; PIL pixel fallback when available).
  Volatile keys stripped: `capturedAtMs`, `timestampMs`, `tsMs`,
  `revision`, `exportedAtMs`, `takenAtMs`, and any key containing
  `duration`.
- `emergency_vectors.json` — test 5 vectors (138 cases, paths P1–P7:
  envelope target, TEXT arming, dialpad-armed call tap / KEY enter,
  DTMF, history/contacts rows, percent-encoding), with expected vs
  predicted-actual per Steve's rule; `EMERGENCY-AUDIT.md` is the
  guard-gap audit behind them (25 true mismatches at audit time).
  Guard fixes landed for the normalization gaps (pause-cut, +1/011
  prefixes, fullwidth fold, format-char strip — see
  `RemoteControlEnvelopeGuardTest.emergencyBypassFormsBlocked`);
  predicted-actual values in the vectors predate those fixes and are
  kept as the audit record. Remaining documented gap: history /
  contacts row taps dial stored numbers with no number visible to the
  planner — needs a placeCall-level guard (flagged to arch-core).

## CLI contract assumptions (adapter isolation points, verify vs W1)

`action_equivalence.CliApiTransport` isolates every assumption in
`build_seen_argv` / `build_act_argv` / response unwrapping:

- A1 seen argv: `[cli, "--serial", serial, "seen"]`
- A2 seen stdout: bare seen JSON **or** wire envelope `{v,requestId,result}`
- A3 act argv: `[cli, "--serial", serial, "act", ref, verb, value?]`,
  verbs `tap|long_press|text|key|dtmf|swipe`
- A4 act stdout: JSON wire response envelope (`result` / `error.code`)
- A5 exit code ignored when stdout parses as an envelope
- A6 value passed as a single argv token

When W1's `scripts/es-remote` lands, adjust only those functions and
re-run `test_action_equivalence`.

## Run

```
cd scripts/conformance && python3 -m unittest -v
```
