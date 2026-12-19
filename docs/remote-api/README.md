# Remote-control API catalog (#489 slice A)

Everything you can see and do in the EvenSteven UI, as data, for the
authenticated JSON remote-control API (arch-core B2 envelope v2 as
amended by the 2026-12-18 signing decision: length-prefixed framing,
guard canonical Ed25519 signing — see kat-vectors.json in
feature-api test resources — requestId idempotency, emergency numbers
hard-blocked, no redaction over an authenticated session).

| file | what |
|---|---|
| `ui-catalog.json` | 571 entries: one per screen/tab/dialog/sheet/menu/notification/control/field/state. Each has the proposed testTag `id`, parent, role, label (with string resource), states, actions, code path + file:line, data source + file:line, and baresip/Linphone parity. |
| `ui-catalog.md` | generated human-readable index of the same catalog. Do not edit by hand. |
| `partials/*.json` | per-area source partials the catalog is merged from (dialer/shell, history, contacts, messages, settings, accounts+network, in-call, notifications/onboarding/screening). |
| `telemetry-needs.md` | every read our lanes/tests currently make (166 patterns, 515 files mined), mapped to the `seen` field/query that replaces it; 61 gaps become explicit `seen.telemetry.*` fields. |
| `telemetry-patterns.json` | machine-readable companion of telemetry-needs (pattern, evidence, source files). |
| `api-schema.json` | JSON Schema (draft 2020-12) for the `seen` tree, `action` requests, wire envelope, and this catalog. |
| `device-check.md` | S20 + S25 uiautomator comparison against the catalog (redacted). |

Regenerate and verify (both run in CI):

```
python3 scripts/build_ui_catalog.py --root .          # merge partials -> json+md, coverage check
python3 scripts/build_ui_catalog.py --root . --check  # validate only
python3 scripts/check_testtags.py --root .            # testTag guard (baseline shrinks as tags land)
```

Coverage is script-verified: 100% of interactive sites
(`onClick`/`.clickable`/`.combinedClickable` in `app/src/main`) and
100% of `R.string.*` referenced from app Kotlin are accounted for by a
catalog entry. Each area was checked by an independent checker seat
(all AGREE; concrete fixes applied and re-validated).

Follow-ons (separate PRs, ids already decided here):

1. Apply the catalog `id`s as Compose `testTag`s area by area; delete
   the corresponding `scripts/testtag_allowlist.txt` baseline entries
   (187 interactive sites at `fb3000b7`) as each area lands.
2. Slice B/C/D/E implementation against `api-schema.json`
   (loopback + tsnet transports, `seen.get`, `action.*`).
3. Device dumps of in-call/incoming screens via the lab PBX (no calls
   were placed on the daily-driver handsets for this catalog).
