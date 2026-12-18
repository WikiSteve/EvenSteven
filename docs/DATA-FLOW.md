# EvenSteven — data-flow inventory (draft, issue #4)

Draft for maintainer review. This inventory was derived only from the source
tree in this copy (pinned at `5de0b91bd9c49a7825bc2a6c0dd793abf84c8bc7`); it is
not a merged-manifest or on-device capture. Every row carries a file:line or
manifest citation. Rows that the tree cannot answer are marked **UNKNOWN**
with what would resolve them (see §9). Nothing here invents an endpoint.

## Method and counts

- Permissions: every `android.permission.*` string in
  `app/src/main/AndroidManifest.xml`. **24** `<uses-permission>` entries
  (lines 6–35), plus **3** service-binding `android:permission=` strings
  (lines 148, 161, 174) = **27** distinct verbatim strings, all listed in §1.
- HTTP(S) hosts: case-insensitive regex
  `https?://([A-Za-z0-9.\-]+)(?::\d+)?` over text files in `app/src/main`
  plus `scripts/*.sh` (the method encoded in
  `scripts/test_data_flow_inventory.py`). That finds **6** hosts:
  `github.com`, `host`, `ntfy.example.com`, `ntfy.sh`, `schemas.android.com`,
  `unifiedpush.org`. `scripts/*.sh` contributes
  **0** hosts. A supplemental crude scan that also reads binary `.so` files
  finds one more string, `android.googlesource.com`, in
  `libmsamr.so`; it is listed in §2 as a non-source-text finding, not a
  contacted endpoint.
- Storage: `SharedPreferences` / SQLite / `filesDir` names taken from code
  (§3). A grep for `datastore|androidx.room|@Database|@Entity` over
  `app/src/main/java` returns no matches.
- Analytics/crash: searched `app/src/main`, `app/build.gradle.kts`, and
  `gradle/libs.versions.toml` for analytics/crash/Firebase/GMS identifiers
  (§6).

## 1. Permissions, grouped by purpose

Leaves = leaves the device when the feature is used. "Local" means the
permission's data is read/used on-device (it may still be sent onward by a
call, see §2–§5).

| Group | Permission (verbatim) | Purpose in this tree | Leaves device? | Citation |
|---|---|---|---|---|
| Network and connectivity | `android.permission.INTERNET` | SIP/RTP, direct-ntfy SSE, embedded Tailscale sockets | Yes — to user-configured SIP server, ntfy server, STUN, tailnet peers (§2) | `app/src/main/AndroidManifest.xml:6`; `app/src/main/java/org/evensteven/phone/push/DirectNtfyClient.kt:61` |
| Network and connectivity | `android.permission.ACCESS_NETWORK_STATE` | Network-recovery callback; refresh SIP registrations when a network appears | No (local state) | `app/src/main/AndroidManifest.xml:7`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:166-175` |
| Network and connectivity | `android.permission.ACCESS_WIFI_STATE` | Hold a Wi-Fi lock during SIP calls | No | `app/src/main/AndroidManifest.xml:8`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:141-153` |
| Microphone, audio and Bluetooth | `android.permission.RECORD_AUDIO` | Microphone capture for calls; requested at startup | Yes — call audio to the other party/provider (§5) | `app/src/main/AndroidManifest.xml:9`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:7`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1321` |
| Microphone, audio and Bluetooth | `android.permission.MODIFY_AUDIO_SETTINGS` | Audio routing/mode for calls (via the SIP engine) | No | `app/src/main/AndroidManifest.xml:11` |
| Microphone, audio and Bluetooth | `android.permission.BLUETOOTH_CONNECT` | Connect Bluetooth audio devices; requested on Android 12+ | No (device stays with the headset/Android audio stack) | `app/src/main/AndroidManifest.xml:12`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:15-17`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1446-1476`; `SipAudioDevicePolicy.kt:28-39` |
| Camera and video | `android.permission.CAMERA` | Camera capture for outgoing/accepted video calls; requested on demand only | Yes — video to the other party when video is sent | `app/src/main/AndroidManifest.xml:10`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:48-49`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1004`, `:1019`, `:1031-1035` |
| Phone, SIM and telephony | `android.permission.READ_PHONE_STATE` | Read call-capable SIM/phone accounts and subscription slot/label so the right line can be shown/used | No (labels/handles stay on-device) | `app/src/main/AndroidManifest.xml:21`; `app/src/main/java/org/evensteven/phone/data/SimDiscovery.kt:44-64`; `app/src/main/java/org/evensteven/phone/data/SimRepository.kt:38` |
| Phone, SIM and telephony | `android.permission.CALL_PHONE` | Place cellular calls via Telecom | Yes — dialled number goes to Android/carrier when a cellular call is placed | `app/src/main/AndroidManifest.xml:22`; `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt:298` |
| Phone, SIM and telephony | `android.permission.ANSWER_PHONE_CALLS` | Answer cellular calls as default phone app | No (call media handled by Android/carrier) | `app/src/main/AndroidManifest.xml:25`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:11` |
| Phone, SIM and telephony | `android.permission.MANAGE_OWN_CALLS` | Self-managed VoIP `ConnectionService` for SIP calls (separate from cellular) | No (signalling/media leave via §2 SIP rows) | `app/src/main/AndroidManifest.xml:28`; `app/src/main/AndroidManifest.xml:157-165` |
| Contacts and call log | `android.permission.READ_CONTACTS` | Contact names/numbers/photos for search, caller ID, favourites | No — read from the on-device contacts provider; names may appear in call UI/notifications locally | `app/src/main/AndroidManifest.xml:20`; `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt:1871-1881`; `app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt:671`, `:737-748` |
| Contacts and call log | `android.permission.READ_CALL_LOG` | Read Android system call history (only exercised as default phone app) | No | `app/src/main/AndroidManifest.xml:23`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:464`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:27-34` |
| Contacts and call log | `android.permission.WRITE_CALL_LOG` | Delete call-log entries the user selects (system records) | No (deletion is local to the device's call-log provider) | `app/src/main/AndroidManifest.xml:24`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:219-224` |
| Notifications, wake and boot | `android.permission.POST_NOTIFICATIONS` | Incoming/ongoing call and message notifications (Android 13+) | No — posted locally; content may be shown on the lock screen (§7) | `app/src/main/AndroidManifest.xml:15`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:12-14`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:230` |
| Notifications, wake and boot | `android.permission.USE_FULL_SCREEN_INTENT` | Full-screen incoming-call UI | No | `app/src/main/AndroidManifest.xml:16`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:344` |
| Notifications, wake and boot | `android.permission.WAKE_LOCK` | Keep device awake for calls/notifications | No | `app/src/main/AndroidManifest.xml:13` |
| Notifications, wake and boot | `android.permission.VIBRATE` | Vibration patterns for alerts | No | `app/src/main/AndroidManifest.xml:14`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:232` |
| Notifications, wake and boot | `android.permission.RECEIVE_BOOT_COMPLETED` | Restart SIP foreground service after boot / package replaced, if configured | No | `app/src/main/AndroidManifest.xml:17`; `app/src/main/java/org/evensteven/phone/service/BootReceiver.kt:17-21` |
| Foreground services | `android.permission.FOREGROUND_SERVICE` | Base permission for the SIP foreground service | No | `app/src/main/AndroidManifest.xml:31`; `app/src/main/AndroidManifest.xml:180-184` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_PHONE_CALL` | Foreground service during phone calls | No | `app/src/main/AndroidManifest.xml:32`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:65` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_MICROPHONE` | Foreground service while the microphone is in use | No | `app/src/main/AndroidManifest.xml:33` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_CAMERA` | Foreground service during video calls | No | `app/src/main/AndroidManifest.xml:34`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:426-432` |
| Foreground services | `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | Fallback/status foreground-service type inherited in the service declaration | No | `app/src/main/AndroidManifest.xml:35`; `app/src/main/AndroidManifest.xml:184`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:77` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_INCALL_SERVICE` | Restricts the default-phone `InCallService` to the system | No | `app/src/main/AndroidManifest.xml:148`; `app/src/main/AndroidManifest.xml:144-155` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_TELECOM_CONNECTION_SERVICE` | Restricts the self-managed VoIP `ConnectionService` to the system | No | `app/src/main/AndroidManifest.xml:161`; `app/src/main/AndroidManifest.xml:158-165` |
| Service binding (not `<uses-permission>`) | `android.permission.BIND_SCREENING_SERVICE` | Restricts the `CallScreeningService` to the system Telecom binder | No | `app/src/main/AndroidManifest.xml:174`; `app/src/main/AndroidManifest.xml:170-178` |

Notes on permissions **not** in the main manifest (verified absent there):
no location permission, and no carrier-SMS permission in `app/src/main`
(grep of `app/src/main` for `Telephony.Sms|SmsManager|READ_SMS|SEND_SMS|
RECEIVE_SMS` returns no matches; the optional `smsRoleProof` flavour is
off by default, `app/build.gradle.kts:20` and `app/build.gradle.kts:164-167`).
Library-merged permissions reported by Play tooling
(`scripts/play-permissions.txt:1-28`, e.g. `ACCESS_NOTIFICATION_POLICY`,
`BLUETOOTH`, `CHANGE_WIFI_MULTICAST_STATE`) are **not** declared in the main
manifest above and must be rechecked against a merged manifest — **UNKNOWN**
U4 in §9.

### Declared components scoped in this inventory

Manifest-declared activities/services/receivers/providers not covered
elsewhere above, each with its data scope (`scripts/check_data_flow.py`
requires every manifest component to be mentioned here):

| Kind | Component | Scope | Citation |
|---|---|---|---|
| activity | `CallIntentActivity` (`.ui.CallIntentActivity`) | Exported `tel:`/`sip:`/`sips:` CALL-intent entry with strict routing checks; the dialled URI is handled locally and routed per policy, nothing is sent by this activity itself | `app/src/main/AndroidManifest.xml:115` |
| activity | `InCallActivity` (`.ui.incall.InCallActivity`) | Active-call UI (`showWhenLocked`, `turnScreenOn`); local display only | `app/src/main/AndroidManifest.xml:134` |
| service | `EvenStevenInCallService` (`.telecom.EvenStevenInCallService`) | Default-phone `InCallService` UI for cellular calls (`BIND_INCALL_SERVICE`); call state/details stay on-device | `app/src/main/AndroidManifest.xml:145` |
| service | `VoipConnectionService` (`.telecom.VoipConnectionService`) | Self-managed VoIP `ConnectionService` for SIP calls (`BIND_TELECOM_CONNECTION_SERVICE`); signalling/media leave via the §2 SIP rows | `app/src/main/AndroidManifest.xml:159` |
| service | `ScreeningCallScreeningService` (`.telecom.ScreeningCallScreeningService`) | Call-screening role service (issue #35, `BIND_SCREENING_SERVICE`); caller presentation metadata is evaluated locally | `app/src/main/AndroidManifest.xml:171` |
| activity | `MainActivity` (`.ui.MainActivity`) | Launcher/dialer UI entry; local display and permission requests only | `app/src/main/AndroidManifest.xml:69` |
| service | `SipForegroundService` (`.service.SipForegroundService`) | Foreground service for registration/incoming/ongoing calls (typed; see `docs/FOREGROUND-SERVICE-TYPES.md` §9 U6 note) | `app/src/main/AndroidManifest.xml:181` |
| receiver | `BootReceiver` (`.service.BootReceiver`) | Boot/package-replaced receiver; restarts SIP registration only when configured | `app/src/main/AndroidManifest.xml:187` |
| receiver | `UnifiedPushReceiver` (`.push.UnifiedPushReceiver`) | UnifiedPush distributor callbacks; handles registration/wake material per §2 push row | `app/src/main/AndroidManifest.xml:204` |
| service | `RaiseToForegroundService` (`.push.RaiseToForegroundService`) | Brings the push path to foreground importance so a background wake can start the SIP service (Android 12+); local only | `app/src/main/AndroidManifest.xml:217` |
| receiver | `CallActionReceiver` (`.service.CallActionReceiver`) | Not exported; receives local notification call actions (answer/decline/hangup) only | `app/src/main/AndroidManifest.xml:199` |
| service | `FirebaseMessaging` (`org.linphone.core.tools.firebase.FirebaseMessaging`) | **Removal-only** merger instruction (`tools:node="remove"`): Linphone's optional Firebase service is never merged into the build (zero-GMS); no Firebase endpoint is contacted (§2) | `app/src/main/AndroidManifest.xml:227` |
| provider | `InitializationProvider` (`androidx.startup.InitializationProvider`, shell manifest) | **Removal-only** merger instruction (`tools:node="remove"`): AndroidX Startup initializer excluded from the standalone shell package so no library work starts before feature selection; CI verifies the packaged shell contains no provider | `shell/src/main/AndroidManifest.xml:34` |

## 2. Network endpoints actually contacted or referenced

| Category | Endpoint / host | What is sent / when | Leaves device? | Citation |
|---|---|---|---|---|
| User-configured SIP server | The domain (and outbound proxy) typed into / chosen per SIP account; no single fixed host | SIP REGISTER (username/auth, Contact, expiry `60–120s`), INVITE/message signalling and RTP media to that server/peer; re-registration and reconnect in background | Yes — to the chosen server and call peer | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:697-713`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:719`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:742` |
| Built-in SIP provider presets (defaults only; user-editable) | `192.168.1.10` (Local PBX), `pbx.ts.net` (Tailscale PBX), `sip.linphone.org`, `atlanta1.voip.ms`, `sip.telnyx.com`, `example.pstn.twilio.com`, `sip.onsip.com`, `callcentric.com`, `sipgate.de`, `fritz.box`, `sip.ovh.net`, `sip.zadarma.com`, `sipnet.ru`, `vpbx.mangosip.ru`, `sip.brastel.ne.jp`; Q-PBX and Custom start blank | Preset fills the account domain field; nothing is contacted merely by the preset existing | Only if the user saves/enables that account | `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:47-176` (`ProviderPreset`, moved from app `SipAccount.kt` in #11 slice 2; per-preset `defaultDomain` lines every 7-8 lines from 57) |
| STUN (public-address discovery) | `stun.zadarma.com` | Set on the Linphone NAT policy when the account domain is neither local nor a tailnet address; the STUN service can see the device's IP/port | Yes — IP/port to that STUN service | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:730-737`; `PRIVACY.md:13` |
| Direct ntfy push (optional, off by default) | Default `https://ntfy.sh`; otherwise the user-entered ntfy server URL (any `http(s)` host) | Long-lived GET SSE stream to `<server>/<topic>/sse`; `Authorization: Bearer …` header only if a token is set; User-Agent `EvenSteven/1.2` | Yes — topic, bearer token (if set), IP to that server | `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:41-46`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:108`; `app/src/main/java/org/evensteven/phone/push/DirectNtfyClient.kt:61-71` |
| UnifiedPush push (optional, off by default) | Distributor-supplied endpoint (no host is hard-coded in `app/src/main`); distributor discovered by package query for `com.tailscale.ipn`-style visibility and UnifiedPush REGISTER intent | Registration token/endpoint exchanged with the installed distributor; if RFC 8599 is enabled the endpoint is also placed in the SIP Contact parameters sent to the SIP registrar | Yes — endpoint/topic material to the chosen distributor, and to the SIP server if RFC 8599 is on (default off) | `app/src/main/AndroidManifest.xml:50-56`; `app/src/main/java/org/evensteven/phone/push/UnifiedPushProtocol.kt:28-48`; `app/src/main/java/org/evensteven/phone/push/PushModels.kt:95-103`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:47` |
| Embedded Tailscale (optional, off by default) | User-entered control URL, or blank (blank = tsnet library default; comment says "official Tailscale, or pass Headscale URL") | Device identity/authentication and tailnet coordination via the bundled `tsnet` bridge; SIP relayed over the tailnet to the account domain | Yes — to the chosen control plane / tailnet peers | `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:38-40`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:101`; `tailscale-bridge/bridge.go:176-178`; `tailscale-bridge/bridge.go:201-206` |
| System Tailscale app detection | Package `com.tailscale.ipn` (manifest `<queries>`); detection reads installed/IP state only in this app | This app can launch the separate Tailscale app and detects `100.64.0.0/10` / `*.ts.net` addresses to disable public STUN | No data sent by this app to that package; the other app's own flows are **UNKNOWN** here | `app/src/main/AndroidManifest.xml:52`; `app/src/main/java/org/evensteven/phone/network/TailscaleMonitor.kt:122-155` |
| Embedded-Tailscale SIP relay (loopback) | `127.0.0.1:<ephemeral port>` between liblinphone and tsnet | Local relay sockets; remote leg dialled over tsnet to the SIP account host | Local hop stays on-device; remote leg is the user-configured SIP row above | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:688-693`; `tailscale-bridge/sip_relay.go:433`; `tailscale-bridge/sip_relay.go:491` |
| VoIP-message transport | Sends via the configured SIP account's engine (SIP MESSAGE / chat room) | Message body/recipient to the SIP server/peer; stored locally (§3) | Yes — to the configured SIP service | `app/src/main/java/org/evensteven/phone/messaging/VoipMessageGateway.kt:59`; `app/src/main/java/org/evensteven/phone/messaging/VoipMessageGateway.kt:79-101`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:315-323` |
| In-app privacy notice (Settings) | Local raw asset only (`res/raw/privacy_notice.txt`); no network fetch by the dialog | Displays the stored notice text (kept byte-identical to `docs/PRIVACY-NOTICE-DRAFT.md` by the guard test); the repo-root `PRIVACY.md` host (`www.aitokenfurnace.com`, outside the `app/src/main` scan scope) is not contacted from app source | No | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:495-498`; `LinesAndSettingsSheet.kt:143`, `:395`, `:521-522`; `SettingsAppearanceSections.kt:378`, `:393` |
| SOCKS5 signaling proxy (optional, per account) | User-entered proxy host/port/username/password per SIP account; no fixed host | Account fields exist in source and the password joins the encrypted account blob; a pure-Kotlin SOCKS5 codec/handshake and route spec refuse bad or unsupported configurations, but whether the Linphone path traverses, clamps, or drops the hop is **UNKNOWN** (U11) — never silently fall back to a direct route in the spec | Conditional — only if a SOCKS5 account is configured and the engine applies it | `core-model/src/main/kotlin/org/evensteven/phone/model/SipAccountData.kt:18-23`; `data/SipAccountRecords.kt:54`; `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:185-188`, `sip/SignalingRoute.kt:129`, `:205-216` |
| TURN / relay-only media policy | **No TURN endpoint or credential field exists today** | `MediaRelayPolicy` (OFF/RELAY_PREFERRED/RELAY_ONLY) is stored per account, but RELAY_ONLY is refused by both engines and no TURN host is contacted | No — policy stored only; enforcement refuses rather than relays | `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:36-40`, `core-model/src/main/kotlin/org/evensteven/phone/model/SipAccountData.kt:27`; `sip/MediaRelayGuard.kt:16`, `:33`, `:40`; `sip/LinphoneEngine.kt:468-486` |
| Embedded-Tailscale login link | Runtime-supplied `loginUrl` from the tsnet bridge (no fixed host in source) | Opened in an external browser on tap | Yes — browser-side, when tapped | `app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt:473-485` |
| Firebase / Google push | **None found as a contacting endpoint.** Linphone's Firebase service is explicitly removed from the merged manifest; Firebase/GMS groups are excluded in Gradle | — | No | `app/src/main/AndroidManifest.xml:225-228`; `app/build.gradle.kts:186-189`; `app/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt:17` |
| VoIP.ms / Linphone provisioning API | **None found in source text.** `sip.linphone.org` and `atlanta1.voip.ms` appear only as preset SIP domains (§2 preset row); no provisioning HTTP host appears in the §Method host list | — | **UNKNOWN** whether the native Linphone SDK contacts a provisioning/account-assistant service at runtime (U2) | `core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt:76-89`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:127` |
| Update checks | **None found** in `app/src/main` (grep for update-check/package-install/download-APK patterns returned no app-code matches) | — | **UNKNOWN** store-side update channel (U3) | Method grep over `app/src/main/java` (see §9 U3) |
| HTTP host found by grep but **not** an endpoint | `schemas.android.com` | XML namespace URI in manifest/resources; never fetched | No | `app/src/main/AndroidManifest.xml:2-3` |
| HTTP host found by grep but **not** an endpoint | `ntfy.example.com` | Example placeholder in a settings hint string (all locales) | No | `app/src/main/res/values/strings.xml:287` |
| HTTP host found by grep but **not** an endpoint | `unifiedpush.org` | Documentation comment link to the UnifiedPush Android spec | No | `app/src/main/java/org/evensteven/phone/push/RaiseToForegroundService.kt:13` |
| HTTP host found by grep but **not** an endpoint | `host` (literal `https://host[:port][/basePath]`) | Generic format description in a code comment; the code accepts any user-entered host (direct-ntfy row above) | No | `app/src/main/java/org/evensteven/phone/push/PushModels.kt:34` |
| HTTP host found by grep but **not** an endpoint | `github.com` | Upstream source-attribution constant for the baresip native port (`https://github.com/baresip/baresip`); a compile-time provenance string, never fetched at runtime | No | `app/src/main/java/org/evensteven/phone/sip/baresip/NativeBaresipPort.kt:162` |
| Binary-only string (outside the text test scope) | `android.googlesource.com` | String embedded in `app/src/main/jniLibs/arm64-v8a/libmsamr.so` and `armeabi-v7a/libmsamr.so` (AMR plugin); no source-text reference | **UNKNOWN** — resolve by native-library string audit / runtime capture (U5) | `app/src/main/jniLibs/arm64-v8a/libmsamr.so` (binary string); crude binary grep only |

## 3. On-device storage

| Store (file/feather name from code) | Kind | What is stored | Encrypted? | Citation |
|---|---|---|---|---|
| `evensteven_settings` | SharedPreferences (`MODE_PRIVATE`) | Theme/dynamic colour, dialpad/routing and audio-codec preferences, selected line, auto-start-on-boot, custom-ringback path/name, embedded-Tailscale enabled/hostname/control URL, push enabled/mode/distributor package/UnifiedPush endpoint/ntfy server URL + topic/RFC 8599 & Web Push flags, UnifiedPush token, local screening policy (enabled/reject-unknown/reject-withheld/foreign prefixes/explicit deny), recording-consent flag | No (plain preferences) | `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:81`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:303`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:211-257`; `app/src/main/java/org/evensteven/phone/data/SettingsRepository.kt:277-300` |
| `evensteven_settings` (same file, shell module) | SharedPreferences (shared with the full app) | Theme mode only (`theme_mode`) | No | `shell-settings/src/main/java/org/evensteven/shell/settings/ShellPreferences.kt:17-33` |
| `evensteven_sip_accounts` | SharedPreferences holding ciphertext | Encrypted SIP account records (`accounts_enc`); encrypted Tailscale auth key (`ts_auth_key_enc`); encrypted ntfy auth token (`ntfy_auth_token_enc`); encrypted Web Push keys (`webpush_keys_enc`) | Yes — AES-256-GCM, Android Keystore alias `evensteven_sip_key_v1` | `app/src/main/java/org/evensteven/phone/data/SipAccountRepository.kt:20-25`; `app/src/main/java/org/evensteven/phone/data/SipAccountRepository.kt:45-83`; `app/src/main/java/org/evensteven/phone/data/SipAccountRepository.kt:102-108`; `app/src/main/java/org/evensteven/phone/data/SipAccountRepository.kt:161-168` |
| `evensteven_sim_prefs` | SharedPreferences (`MODE_PRIVATE`) | User-set custom names for SIM lines only (`sim_name_<line>`) | No | `app/src/main/java/org/evensteven/phone/data/SimRepository.kt:33`; `app/src/main/java/org/evensteven/phone/data/SimRepository.kt:65-70` |
| `feature_state` | SharedPreferences (`commit()` write-ahead store) | Feature-manager records (installation state per optional feature), encoded by the pure `FeatureRecordCodec` | No (plain preferences) | `app/src/main/java/org/evensteven/phone/feature/AppFeatureWiring.kt:36-54`, `:53`, `:179` |
| `recordings/` under `filesDir` | Files (private app dir) | Consent-gated call recordings (`rec-<callId>-<ts>.wav`), created only on an explicit recording tap with consent + `RECORD_AUDIO` + engine support; deletable from the in-call UI | No (private files, not separately encrypted) | `app/src/main/java/org/evensteven/phone/data/RecordingConsent.kt:19`, `:27-36`; `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt:606-618`, `:645-678`, `:702-707` |
| `evensteven.db` | SQLite (`SQLiteOpenHelper`) | Tables `sip_call_logs` (remote number/name, account id/label, direction, timestamp, duration) and `favorites` (name, number, pinned line key) | No separate encryption shown in code | `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:41`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:69-91`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:547` |
| `evensteven_voip_messages.db` | SQLite (`SQLiteOpenHelper`) | Table `voip_messages` (thread key, account id, remote address/display name, body, direction/status/transport, timestamp, read flag, error detail) | No separate encryption shown in code | `app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt:282-302`; `app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt:309` |
| `tsnet-state/` under `filesDir` | Files (tsnet state directory) | Embedded Tailscale node state (`Dir` passed to `tsnet.Server`) | Managed by tsnet; contents **UNKNOWN** from Kotlin source | `app/src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt:82`; `tailscale-bridge/bridge.go:201-206` |
| `custom_ringback/` under `filesDir` | Files | User-selected ringback audio copied to `ringback.<ext>` | No | `app/src/main/java/org/evensteven/phone/service/CustomRingbackManager.kt:28-34` |
| `sip-lab-ca.pem` under `filesDir` | File (debug builds only) | Optional lab root CA pinned when the file is present in a debug build | No | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:163-171` |
| Android system stores (not app-owned files) | Contacts provider, call-log provider | Contacts (name/number/photo URI/id) read on-device; system call-log entries read, and selected entries deleted, on-device | System-managed | `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt:1871-1881`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:354-370`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:219-224` |
| Backup | — | `android:allowBackup="false"` in the main (and shell) manifest | — | `app/src/main/AndroidManifest.xml:60`; `shell/src/main/AndroidManifest.xml:12` |
| DataStore / Room | **None found** | Grep over `app/src/main/java` for DataStore/Room returned no matches | — | Method grep (see §9 note); storage actually used is listed above |

Retention/deletion behaviour evidenced in code and the existing policy:
the recents list shows at most 300 merged entries
(`app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:122`, `:128`),
there is no automatic expiry of the local databases, **Clear SIP** deletes
all local SIP call-log rows
(`app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:186`;
wired at `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt:914`),
individual messages/conversations and call records can be deleted
(`app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt:163-169`),
and removing a SIP account does not delete messages/history
(`app/src/main/res/values/strings.xml:186`; `PRIVACY.md:24`).

## 4. Telephony, SMS and contacts access points

| Access point | Data touched | Local or leaves? | Citation |
|---|---|---|---|
| SIM/phone-account discovery | Call-capable phone accounts, subscription id/slot/display label/tint, account label/component/id | Local (handles/labels); placing a cellular call sends the number to Android/carrier | `app/src/main/java/org/evensteven/phone/data/SimDiscovery.kt:44-64`; `app/src/main/java/org/evensteven/phone/data/SimDiscovery.kt:72-79` |
| Cellular call placement/answering | Phone-account handle, dialled URI, call state via Telecom/InCallService | Number/call to Android/carrier; media handled by the telephony stack | `app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt:298`, `:376`, `:397`; `app/src/main/AndroidManifest.xml:143-155` |
| System call log read | Number, cached name, type, date, duration, phone-account component/id for cellular entries | Local | `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:464` |
| System call log delete | Selected system entry ids | Local deletion from the shared system call log (affects other dialers reading it) | `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:219-224`; `app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt:186-188`; `PRIVACY.md:9` |
| Contacts read | Display name, number, photo URI, contact id; phone-lookup by number for caller ID | Local | `app/src/main/java/org/evensteven/phone/ui/MainActivity.kt:1871-1881`; `app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt:671`, `:737-748` |
| Contacts write (user-initiated intents only) | View/edit contact intents, insert-contact intent with number/name the user supplies | Handed to the system contacts app on user action | `app/src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt:187-196` |
| Carrier SMS in the main app | **None found** — no SMS permissions or Telephony.Sms/SmsManager use in `app/src/main` | — | Method grep (see §1 note); `app/build.gradle.kts:121-129`, `:172-175` (optional flavour only) |
| SIP/VoIP messages (distinct from carrier SMS) | SIP MESSAGE/chat body, remote address/name, account id, timestamps — sent via the SIP engine and stored in `evensteven_voip_messages.db` | Body leaves to the SIP service/peer; copy stays local | `app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt:18-19`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:298-304` |
| Optional SMS proof modules | Pure-Kotlin assembly/persistence/prover contracts exist under `sms-inbound`, `sms-persistence`, `sms-provider`; included only under the off-by-default `smsRoleProof` flavour | **UNKNOWN** for any shipped build that enables them — resolve against the exact build variant (U6) | `app/build.gradle.kts:20`; `app/build.gradle.kts:116-167`; `sms-inbound/src/main/kotlin/org/evensteven/smsinbound/InboundSmsAssembly.kt:12-24` |

## 5. Microphone, camera and Bluetooth usage points

| Sensor/radio | Usage point | Leaves device? | Citation |
|---|---|---|---|
| Microphone | `core.setMicEnabled(!muted)` on mute toggle; microphone foreground-service type declared for calls | Yes — transmitted call audio when unmuted/in a call | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1321`; `app/src/main/AndroidManifest.xml:33` |
| Microphone | Startup permission request includes `RECORD_AUDIO` | — | `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:7` |
| Camera | `call.isCameraEnabled` set on video toggle/accept; `core.videoDevice` switched; camera permission checked before video, requested on demand | Yes — video frames to the call peer when camera is enabled | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1004`; `:1019`; `:1031-1035`; `:1063`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:48-49` |
| Camera | Video capture/display enabled on the Linphone core; front camera pre-selected; automatic video initiation/acceptance policy disabled | Yes, as above, only when the user enables/accepts video | `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:174-185` |
| Bluetooth audio | Bluetooth listed as an audio-route/device type; sound devices reloaded and selection retried for Bluetooth routes; `BLUETOOTH_CONNECT` requested on Android 12+ | No (audio goes to the user's headset via Android) | `app/src/main/java/org/evensteven/phone/sip/SipAudioDevicePolicy.kt:28-39`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1446-1476`; `app/src/main/java/org/evensteven/phone/ui/MainPermissionDecisions.kt:15-17` |
| Bluetooth (scanner/peripheral) | **None found** — no Bluetooth scanning/pairing API use in the searched source; Bluetooth is used as an audio route only | — | Method grep over `app/src/main/java` (see §9 note) |

| Call recording (consent-gated, local only) | Recording can start only from the in-call toggle when the persisted recording-consent pref is on, `RECORD_AUDIO` is granted, and the engine reports support; audio is written by the engine into the private `recordings/` directory (see §3) and never leaves the device from this code path. The baresip adapter refuses recording. Playback/share/export beyond in-app deletion was not found in the searched source (**UNKNOWN**, U13) | No (private app files) | `app/src/main/java/org/evensteven/phone/data/RecordingConsent.kt:8-19`; `data/SettingsRepository.kt:261-266`; `data/SettingsSnapshotMapper.kt:112`; `service/UnifiedCallCoordinator.kt:606-618`, `:645-678`, `:702-707`; `sip/LinphoneEngine.kt:1344-1354`; `ui/incall/InCallActivity.kt:232-239`; `sip/baresip/BaresipSipEngine.kt:1032-1052` |

Maintainers must confirm the shipped variant actually wires this feature
before the privacy notice's recording bullet is treated as shipped
behaviour (U6/U13).

## 6. Analytics, crash reporting and telemetry — presence or absence

**Absent in the searched source.** Evidence:

| Check | Result | Citation |
|---|---|---|
| Dependency catalogue | Libraries are AndroidX/Compose, coroutines, JUnit, sqlite-jdbc (test), and `linphone-sdk-android` only — no analytics/crash SDK listed | `gradle/libs.versions.toml:13-27` |
| Firebase/GMS exclusion | `com.google.firebase` and `com.google.android.gms` groups are excluded from the Linphone dependency | `app/build.gradle.kts:186-189` |
| Manifest merger removal | Linphone's optional Firebase messaging service is removed via `tools:node="remove"` ("Zero GMS") | `app/src/main/AndroidManifest.xml:225-228` |
| Push code comments | Push stack described as zero Google Play Services/Firebase in the UnifiedPush/direct-ntfy code | `app/src/main/java/org/evensteven/phone/push/PushNotificationManager.kt:17`; `app/src/main/java/org/evensteven/phone/push/UnifiedPushReceiver.kt:11` |
| Telemetry claims in UI/comments | Settings screen text claims "100% Telemetry Free • Zero GMS"; engine comment claims zero push telemetry | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsAppearanceSections.kt:368`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:41` |
| SDK-level behaviour | **UNKNOWN** — the tree cannot prove what the prebuilt `linphone-sdk-android` (`gradle/libs.versions.toml:27`) or `tailscale-bridge.aar` (`app/build.gradle.kts:190`) do at runtime; resolve with an SDK inventory + merged-manifest + traffic capture (U1/U2) | `gradle/libs.versions.toml:27`; `app/build.gradle.kts:182` |

Diagnostics that *do* exist are local: SIP log lines are kept in memory/on
screen, gated to Logcat in debug builds, and only leave the device if the
user copies them to the clipboard (§7).

## 7. Local leak surfaces (logs, clipboard, notifications)

| Surface | What can appear | Citation |
|---|---|---|
| SIP/diagnostic log panel | Log lines (which may include addresses/account labels/numbers per `PRIVACY.md:16`); panel has clear and copy actions; engine `log()` writes to Logcat only in debug builds and otherwise forwards to the in-app listener in memory | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:524-597`; `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:1298`; `PRIVACY.md:16` |
| Clipboard (user-initiated copy) | SIP log payload ("EvenSteven SIP Log"), UnifiedPush/direct-ntfy endpoint ("Push Endpoint"), SIP message body, contact phone number | `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:401-403`; `app/src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt:571-572`; `app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt:206-207`; `app/src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt:253-254` |
| Notifications / lock screen | Incoming-call notifications are `VISIBILITY_PUBLIC` with caller name/number and line label; message notifications show sender and body via `BigTextStyle` | `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:230-261`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:341-344`; `app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt:487-489` |
| In-call screen on lock screen | In-call activity is `showWhenLocked`/`turnScreenOn` | `app/src/main/AndroidManifest.xml:139-141` |

## 8. Summary: leaves the device vs stays local

- **Leaves, only when the corresponding feature is used:** dialled numbers
  and call media to the carrier/Android telephony stack; SIP signalling,
  authentication, message bodies and media to the user-configured SIP
  server and call peer; device IP/port to `stun.zadarma.com` for
  non-local, non-tailnet accounts; topic/token/IP to the chosen ntfy
  server and endpoint material to the chosen UnifiedPush distributor (and
  to the SIP registrar if RFC 8599 push is enabled); device identity/auth
  to the chosen Tailscale control plane when embedded Tailscale is on;
  browser requests to the privacy-policy and Tailscale-login URLs only
  when the user taps them. Citations: §2 rows.
- **Stays local:** contacts and system call-log reads (except deletion of
  selected system entries); local SQLite history/favourites/messages;
  SIM custom names; plain settings preferences; Keystore-encrypted SIP
  accounts/secrets; call audio/video with the headset path; in-memory SIP
  logs unless the user copies them. Citations: §3–§7 rows.
- **No account with the app maker is required to open/use the dialer**
  per the existing policy, and no analytics/crash SDK was found in source
  (§6) — the app-maker-account statement is `PRIVACY.md:5`, to be
  reconfirmed for the shipped variant (U6).

## 9. UNKNOWNs for maintainers (explicit)

Nothing below is asserted; each item names what would resolve it.

| ID | Unknown | Why the tree cannot answer it | What would resolve it |
|---|---|---|---|
| U1 | Runtime behaviour of prebuilt SDKs (`linphone-sdk-android`, `tailscale-bridge.aar`, native `.so` plugins): extra endpoints, telemetry, or provisioning calls | Only their declared dependencies/integration points are in source | SDK inventory of the exact release artefacts + merged manifest + network capture on a test build |
| U2 | Whether Linphone contacts a provisioning/account-assistant service (e.g. for `sip.linphone.org` accounts) | No provisioning host in source text; engine created with null config at `app/src/main/java/org/evensteven/phone/sip/LinphoneEngine.kt:163` | Traffic capture with a preset account; SDK docs/config audit for the shipped SDK version |
| U3 | Update-check behaviour (in-app, F-Droid, or store) | No update-check code found in `app/src/main`; channel lives outside the app source | Release-channel record for the shipped variant; check the delivered build's update path |
| U4 | Library-merged permissions/SDKs in the shipped build (cf. `scripts/play-permissions.txt`) | This inventory covers the main manifest only | Merged-manifest diff for the exact release build (cf. `PLAY-READINESS.md:85-95`) |
| U5 | Purpose/contactability of `android.googlesource.com` strings inside `libmsamr.so` | Binary-only string; no source reference | Native-library strings audit + runtime capture with AMR enabled |
| U6 | Exact shipped variant: engine selection (Linphone vs the candidate baresip adapter), `smsRoleProof` flavour on/off, and whether the consent-gated recording toggle (§5) is wired/enabled in the shipped build | Baresip code states nothing selects it; flavour and recording wiring are build-time/product flags | Release record naming variant/flavour/commit; merged-manifest and APK inventory for that build |
| U7 | Server-side retention/logging by each SIP provider, ntfy/UnifiedPush distributor, STUN operator, and Tailscale/Headscale control plane (including IP-derived approximate location) | Retention is the operator's practice, not in this tree; existing policy already warns it varies (`PRIVACY.md:12-15`) | Each operator's own policy/terms; maintainer review before naming any operator in the notice |
| U8 | Default control-plane hostname used by tsnet when the control URL is blank, and contents of `tsnet-state/` | Default lives inside the Go `tailscale.com` library (`tailscale-bridge/go.mod:5`), not this source | tsnet library version audit + on-device inspection of `tsnet-state/` / capture |
| U9 | BareSIP engine network behaviour if it were ever selected | Adapter is a candidate only; native port is injected | Variant record (U6) plus capture of any build that wires a native port |
| U10 | Whether older call/message rows beyond the visible 300-entry recents list persist indefinitely in the shipped build, and any OEM backup behaviour despite `allowBackup=false` | Code shows `take(300)` for display; backup is manifest-disabled, but OEM/store behaviour is external | On-device test on the release candidate; full-backup/scoped-storage check |

| U11 | Whether a configured SOCKS5 signaling proxy is actually traversed, clamped, or dropped by the Linphone engine (§2 SOCKS5 row) | Route fields are logged as 'not applied by this engine' when `droppedOrClampedFields` is non-empty; the Linphone branch was not traced | Engine-branch trace + traffic capture with a SOCKS5 test account |
| U12 | Whether `screening-core` or the screening service makes any network call or stores anything beyond the `evensteven_settings` screening policy (§3) | Module bodies were not audited for network/storage beyond the settings persistence point | screening-core audit + merged-manifest/traffic check on a screening-enabled build |
| U13 | Whether recordings can be played back, shared, or exported from any UI surface, and their retention/deletion beyond the in-app delete path (§5) | Only creation (private `recordings/`) and deletion inside that directory were traced | UI audit of every recordings/ consumer + shipped-variant confirmation (U6) |
| U14 | Semantics/retention of `feature_state` records (which optional features write what, and when records are cleared) | Store location/codec traced (`AppFeatureWiring.kt:36-54`); per-feature record contents not inventoried | Feature-by-feature record audit against the shipped variant |

*End of draft inventory. Companion draft: `docs/PRIVACY-NOTICE-DRAFT.md`.
Guard test: `scripts/test_data_flow_inventory.py`.*
