# Device check (#489 slice A, deliverable 5)

Date: 2026-12-18. Method: seat D1 via `es-phone` lock only
(`phone-state.py wake` + `uiautomator dump`). No PSTN/carrier calls, no
texts, no role/settings/account changes; message threads and contact
details never opened. Raw dumps are lab evidence (`device-raw/`, lab
hosts only); this summary is redacted — dynamic/personal node texts
(contact names, numbers, account URIs, IPs, timestamps) are not quoted.

## Versions

Both phones run `1.1.9-dev` (versionCode 12), matching the catalog base
`fb3000b7` (`app/build.gradle.kts`). S25 = SM-S938W (Android 17, SIM);
S20 = SM-G781W (Android 13, **no SIM** — `gsm.sim.state=ABSENT`).

## Screens reached on both phones

Recents (default tab), Favorites, Contacts, Messages (empty),
Lines & Settings sheet, Dialpad sheet. Node counts (S25/S20):
Recents 195/192, Favorites 38/38, Contacts 76/89, Messages 38/38,
Lines & Settings 61/73, Dialpad 67/57. Bottom nav = 4 tabs + Dialpad
FAB + Lines & Settings pill; there is no Settings tab (settings is a
sheet) — matches the catalog parents.

## testTags on device

Zero. The only resource-ids in any dump are framework
`android:id/content` / `navigationBarBackground`. This confirms the
source state at `fb3000b7` (0 `testTag` sites, no
`testTagsAsResourceId`) and is exactly what `check_testtags.py` now
guards in CI.

## Catalog-vs-dump comparison (static UI chrome only)

Static dump texts were compared with catalog label texts resolved via
`strings.xml`. All static application labels are accounted for by
catalog entries **except** the following, now recorded in the affected
catalog entries:

- Dialpad key letter sublabels (`ABC`, `DEF`, `GHI`, `JKL`, `MNO`,
  `PQRS`, `TUV`, `WXYZ`) — added as `sublabelText` on `dialpad_key_2`…`dialpad_key_9`.
- Lines badge composite (`"<n> SIM • SIP"` / `"<n> SIM"`,
  MainActivity.kt:642-647, hardcoded format) — recorded as states of
  `main_lines_badge_text` alongside `sip_badge`/`lines_badge`.
- Sheet affordances `Drag handle` / `Close sheet` are Material3
  `ModalBottomSheet` framework semantics (DialpadSheet.kt:205,
  LinesAndSettingsSheet.kt:213) — recorded as states of the sheet
  entries (swipe/scrim dismiss).

Explained non-gaps (dynamic composites, correctly not literal catalog
texts): `Call via SIM/SIP: <line>` (prefix resource + dynamic line
label), `Connected (<IP>) • No VPN slot used`, `Online • OK`, SIM/SIP
line names, and the S20-vs-S25 badge difference (`SIP` alone with no
SIM). Contact names/numbers on the Contacts tab are personal data and
are deliberately absent from the catalog.

## Not reached (explained gaps)

In-call, incoming-call, and notification screens were **not** dumped:
reaching them requires placing/receiving calls. Per the brief no calls
were placed from the daily-driver handsets; lab-PBX call screens remain
for a dedicated device-lane run. Those catalog areas (in-call controls,
incoming UI, notifications) are code-verified by the catalog and
checker seats, and are marked as such — the device-dump gap is
explicit, not hidden. Emulator dumps were not taken (no emulator seat
allocated on this host; emulator capacity is on VM seats); both
handsets cover the same `fb3000b7` build.

S20 caveats recorded by D1: app restores its last screen on launch
(dismissed with BACK only, nothing edited), bottom-tab labels sit in
the system-nav touch strip (item-centre taps used).
