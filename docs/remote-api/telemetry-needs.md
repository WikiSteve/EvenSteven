# EvenSteven telemetry needs (#489 slice A)

What our tests and lanes **currently read** to judge the app, and which
`seen` field / API query (see `api-schema.json`, `ui-catalog.json`) should
replace each read. Mined from lane scripts under
`merge-helper/leads/*/work/**`, `~/development/android-worker-lab/**`, and
repo `scripts/**`: **166 distinct read patterns** across
**515 source files**, grouped per pattern with every source
file recorded in the machine-readable companion
`telemetry-patterns.json` (same directory). Evidence strings use
placeholders (`<EXT>`, `<PBX_HOST>`, `<PKG>`); no device numbers, contact
names or message contents are included. Personal data from daily-driver
phones stays in lab evidence only (owner decision, 2026-12-18).

| mechanism | patterns |
|---|---|
| logcat | 49 |
| uiautomator | 44 |
| dumpsys | 28 |
| telecom | 13 |
| file | 10 |
| other | 7 |
| settings | 7 |
| getprop | 5 |
| screenshot | 2 |
| pcap | 1 |

UI-visible today: 92 patterns map
directly to catalog nodes / `seen` screen tree. **61 patterns are gaps**:
facts tests read that the UI does not show; each becomes an explicit
`telemetry.*` extension field in `api-schema.json` (`seen.get` with
`scope:"full"`).

## How lanes migrate

1. `uiautomator` text/resource-id assertions → `seen.get` node `text` /
   `ref` (catalog id == testTag) on the named screen; taps by label →
   `action.tap(ref)`.
2. `logcat` greps for call/registration/media facts → `seen.call.*`,
   `seen.accounts[].registration`, `telemetry.media.*`. Logcat remains
   only for crash/native detail until `telemetry.app.*` lands (slice B).
3. `dumpsys`/`telecom` queries → `seen.notifications[]`, `telemetry.telecom.*`,
   `telemetry.service.*`, `telemetry.roles.*`.
4. Host prerequisites (boot completed, ABI, CE storage) stay host-side
   `adb` checks — they are not app behaviour (see last section).

## Pattern-by-pattern mapping

| id | mechanism | current read | proves | UI today | proposed seen field / query | gap |
|---|---|---|---|---|---|---|
| act-fgs-foreground | dumpsys | dumpsys activity services \| grep -E "isForeground\|types=" | Reads the foreground-service flag and type bitmask of the app's call service. | no | service.foregroundServiceType | GAP |
| act-service-record | dumpsys | grep -E "ServiceRecord\|types=0x\|isForeground" | Service record details backing the FGS type assertion. | no | service.serviceRecord | GAP |
| act-top-resumed | dumpsys | dumpsys activity activities \| grep -E "topResumedActivity\|ResumedActivity" | Proves which activity is on top (incoming call screen vs dialer vs settings). | yes | ui.topActivity |  |
| au-mode-speaker-bt | dumpsys | dumpsys audio \| grep -E "mMode\|isSpeakerOn\|Bluetooth\|SCO\|muted" | Reads audio mode, speakerphone and SCO state; the platform truth for call routing. | no | audio.modeAndRoute | GAP |
| au-ringer-mode | dumpsys | dumpsys audio \| grep "Ringer mode:" | Confirms the device ringer mode allows the ringtone to play. | no | audio.ringerMode | GAP |
| au-stream-ring-voice | dumpsys | dumpsys audio \| grep -E "STREAM_RING:\|STREAM_VOICE_CALL:" | Reads ring and voice-call stream volumes/activity during an incoming call. | no | audio.streamState | GAP |
| cn-network-agent | dumpsys | dumpsys connectivity \| grep "NetworkAgentInfo" | Lists active network agents (cellular, Wi-Fi, VPN) during a call. | no | network.agentInfo | GAP |
| cn-vpn-transport | dumpsys | dumpsys connectivity \| grep -E "VPN\|TRANSPORT_VPN\|OwnerUid\|tun" | Proves the Tailscale VPN transport is up and owns the tunnel interface. | no | tailnet.vpnTransport | GAP |
| ds-accessibility | dumpsys | dumpsys accessibility \| grep -i "talkback" / focused section | Reads the focused accessibility node and active services for utterance proofs. | no | a11y.focusedNode | GAP |
| ds-bluetooth | dumpsys | dumpsys bluetooth_manager \| grep -iE "Connected\|Bonded\|state" | Reads Bluetooth headset connection/bond state before BT call tests. | no | audio.bluetoothHeadset | GAP |
| ds-isub | dumpsys | dumpsys isub \| grep -iE "subInfo\|simSlot\|displayName\|carrier\|subscriptionId" | Reads subscription info (slot, carrier, number presence) for SIM lines. | yes | lines.simSubscriptionInfo |  |
| ds-package | dumpsys | dumpsys package <pkg> \| grep -E "versionName\|versionCode\|lastUpdateTime\|signatures\|permission" | Reads installed app version, signature, permissions and role-relevant grants. | no | app.packagePermissions | GAP |
| ds-role | dumpsys | dumpsys role \| grep -A5 <role> \| grep "holders=" | Alternative role-holder read used when cmd role output is ambiguous. | no | role.holders | GAP |
| ds-telephony-registry | dumpsys | dumpsys telephony.registry \| grep -oE "mLine1Number=[^,]*\|mCallState=[0-9]" | Reads line number presence and call state from the telephony registry. | no | device.telephonyRegistry | GAP |
| ds-vibrator | dumpsys | dumpsys vibrator (captured as artifact) | Confirms ring vibration was requested during an incoming call. | no | device.vibration |  |
| ms-bt-headset | dumpsys | dumpsys media_session \| grep -iE "bluetooth\|headset" | Shows which media session/device is active for Bluetooth headset routing. | no | audio.mediaSessionBt | GAP |
| nt-call-notif-1002 | dumpsys | grep "id=1002" / dumpsys notification \| grep "<PKG>\|<UID>" | Proves the incoming/missed-call notification with the app's fixed id is posted. | yes | notification.callNotificationPosted |  |
| nt-evensteven-record | dumpsys | dumpsys notification \| grep "evensteven" | Confirms the app owns notification records in NotificationManager. | no | notification.appRecords | GAP |
| nt-noredact | dumpsys | dumpsys notification --noredact | Full unredacted notification dump for diagnosing why a call notification did or did not post. | no | notification.fullDump | GAP |
| nt-smsroleproof | dumpsys | grep "smsroleproof" (notification dump) | Test-only notification used to prove SMS role behavior. | no | notification.smsRoleProof |  |
| win-battery-power | dumpsys | dumpsys battery \| grep -E "AC powered\|USB powered\|status:" | Reads external power state before simulating unplug/Doze scenarios. | no | device.powered | GAP |
| win-deviceidle-deep | dumpsys | dumpsys deviceidle force-idle deep (then read state) | Forces and verifies deep Doze to test call delivery while idle. | no | device.dozeState | GAP |
| win-deviceidle-screen | dumpsys | cmd deviceidle get screen | Authoritative screen on/off state from DeviceIdleController. | yes | device.screenOn |  |
| win-focus | dumpsys | dumpsys window windows \| grep -E "mCurrentFocus\|mFocusedApp" | Reads the focused window at assertion time. | no | ui.focusedWindow | GAP |
| win-lockscreen | dumpsys | dumpsys window windows \| grep -E "mShowingLockscreen\|isStatusBarKeyguard" | Proves whether the lock screen is showing when the call arrives. | yes | ui.keyguardShown |  |
| win-occluded | dumpsys | grep -E "mShowingLockscreen\|mOccluded\|keyguard" | Distinguishes lock screen shown from call activity occluded behind it. | no | ui.keyguardOccluded | GAP |
| win-policy-keyguard | dumpsys | dumpsys window policy \| grep "^showing=(true\|false)" | Authoritative keyguard showing flag used before any unlock attempt. | yes | device.keyguardShowing |  |
| win-power-wakefulness | dumpsys | dumpsys power \| grep -E "mWakefulness\|Display Power" | Reads wakefulness (Awake/Asleep/Dozing) and display power state. | yes | device.wakefulness |  |
| f-dev-fixture | file | run-as <PKG> ls -l files/dev_sip_fixture.json; cat | Confirms the dev SIP fixture is staged where the engine reads it. | no | dev.sipFixturePresent |  |
| f-embedded-ts | file | run-as <PKG> grep -o 'embedded_ts_enabled[^<]*' shared_prefs/evensteven_settings.xml | Reads whether embedded Tailscale transport is enabled. | yes | tailnet.embeddedEnabled |  |
| f-evensteven-db | file | run-as <PKG> cat/sqlite3 databases/evensteven.db | Reads the app database directly (call log, messages) to verify persisted rows independent of the UI. | no | storage.dbRows | GAP |
| f-lab-ca | file | run-as <PKG> ls -l files/sip-lab-ca.pem | Confirms the lab CA certificate is present for TLS to the test PBX. | no | sip.labCaPresent |  |
| f-linphone-prefs | file | run-as org.linphone ls shared_prefs files | Inspects the legacy Linphone engine's private prefs for account state during migration tests. | no | sip.legacyEnginePrefs | GAP |
| f-master-enabled | file | name="master_enabled" value="false" | Reads the screening master switch. | yes | screening.masterEnabled |  |
| f-prefs-listing | file | run-as <PKG> ls shared_prefs/ databases/ files/ | Inventories the app-private storage layout (which prefs/db files exist). | no | storage.prefsFiles | GAP |
| f-screening-prefs | file | grep -E "screening_enabled\|screening_explicit_deny\|screening_explicit_allow\|screening_foreign_prefixes" | Reads screening configuration from the app's shared preferences. | yes | screening.enabledFlags |  |
| f-selected-line-key | file | run-as <PKG> grep -h selected_line_key shared_prefs/evensteven_settings.xml | Reads which line (SIM or SIP account) is selected as the default outgoing line. | yes | lines.selectedLineKey |  |
| f-settings-restore-staging | file | cp /data/local/tmp/settings-{restore,sip,sim}.xml shared_prefs/evensteven_settings.xml | Stages a saved settings file to restore SIP/SIM configurations between legs. | no | test.settingsRestoreStaging |  |
| gp-abi | getprop | getprop ro.product.cpu.abilist / abi / abilist32 | Records ABI for 16 KB page-size and native-library audits. | no | — (host-side / seen.get generic) |  |
| gp-boot-completed | getprop | getprop sys.boot_completed | Waits for boot completion before testing cold-start call delivery. | no | — (host-side / seen.get generic) |  |
| gp-build | getprop | getprop ro.product.model / ro.build.version.{release,sdk,id} | Records device model and Android build for reproducibility; not app behavior. | no | — (host-side / seen.get generic) |  |
| gp-ce-available | getprop | getprop sys.user.0.ce_available | Waits until credential-encrypted storage is available (post-unlock) before reading app data. | no | — (host-side / seen.get generic) |  |
| gp-native-bridge | getprop | getprop ro.dalvik.vm.native.bridge | Reads the native bridge property (emulator/translation) used when interpreting ABI results. | no | — (host-side / seen.get generic) |  |
| lc-16k-page | logcat | grep -E "16 KB\|16KB\|page size\|RELRO\|mprotect.*fail\|UnsatisfiedLinkError\|dlopen failed" | Detects 16 KB page-size compatibility problems in native loading. | no | app.pageSize16k | GAP |
| lc-audiopolicy | logcat | grep -E "AudioPolicy\\|APM_" | Audio policy manager errors (route/SCO failures). | no | audio.policy | GAP |
| lc-bye-stats | logcat | grep -E "bye_stats\|peer_exit\|dtmf_end" | Reads teardown statistics (bye reason, peer exit, DTMF end) after the call. | no | call.teardownStats | GAP |
| lc-call-intent | logcat | grep -iE "CallIntent\|CellularCall\|FATAL\|AndroidRuntime" | Traces intent handling for dial/answer actions on the cellular path. | no | call.intentHandled | GAP |
| lc-cellular-call | logcat | grep -iE "CellularCall\|UnifiedCall\|FATAL" | Traces the cellular/unified-call path when a real SIM call is involved. | yes | call.cellularUnified |  |
| lc-connected-in | logcat | grep -E "Connected \[in\]" <logcat> | Proves the inbound leg reached connected state. | yes | call.connected |  |
| lc-dtmf | logcat | grep "DTMF" <logcat> | Confirms DTMF digits were generated and sent in-band/RFC2833. | yes | call.dtmfSent |  |
| lc-dtmf-hold-refusal | logcat | grep "DTMF refused: call on hold" | Proves DTMF was refused while the call was on hold. | no | call.dtmfRefusedOnHold | GAP |
| lc-dup-suppressed | logcat | grep -E "duplicate incoming for call suppressed\|incoming for ended call suppressed\|recycled incoming while call live suppressed" | Proves duplicate INVITEs were suppressed instead of creating a second call. | no | call.duplicateSuppressed | GAP |
| lc-encryption | logcat | grep -E "encryption" <logcat> | Looks for media-encryption lines (SRTP/ZRTP) negotiated for the call. | no | call.mediaEncryption | GAP |
| lc-error-in | logcat | grep -E "Error \[in\]" <logcat> | Surfaces inbound media/leg errors that the UI does not show. | no | call.error | GAP |
| lc-fatal-exception | logcat | grep -E "FATAL EXCEPTION\|Process: org.evensteven" | Detects an app process crash with its stack trace. | no | app.crash | GAP |
| lc-fgs-failed | logcat | grep -E "fgs_start_failed\|fgs_start_denied" | Detects a rejected foreground-service start (background-start or type restriction). | no | service.fgsStartError | GAP |
| lc-fgs-type | logcat | grep -E "fgs_type\|fgs_start_failed\|fgs_start_denied" | Reads the foreground-service type chosen at start; proves the call service claims the right FGS type. | no | service.foregroundServiceType | GAP |
| lc-fixture-tag | logcat | grep -i "EvenStevenDevFixture" <logcat> | Reads the dev-fixture import tag to confirm the SIP test account was seeded. | no | dev.fixtureImport |  |
| lc-hold-resume | logcat | grep "hold/resume" <logcat> | Traces hold/resume transitions performed from the in-call UI. | yes | call.holdState |  |
| lc-incoming-declined | logcat | grep -E "Incoming SIP declined: (blank call key\|ended-key tombstone hit\|engine no longer holds call live\|busy)" | Decline reasons for an INVITE that never reached the UI. | no | call.declineReason | GAP |
| lc-incoming-received | logcat | grep -q "IncomingReceived" <logcat> | Proves the SIP engine received an INVITE and started the incoming-call path. | yes | call.incomingState |  |
| lc-incoming-sip | logcat | grep -i "Incoming SIP" <logcat> | Shows the SIP-layer parsing of an incoming request (invite/rejected/duplicate). | yes | call.incomingSip |  |
| lc-incoming-sip-rejected | logcat | grep "Incoming SIP rejected" <logcat> | Proves a duplicate or invalid incoming INVITE was rejected rather than shown. | no | call.rejectedDuplicate | GAP |
| lc-incoming-ui-activity | logcat | grep -Eiq "IncomingCallActivity\|onIncomingCall.*show\|isIncomingUi" | Proves the incoming-call activity/UI path executed, not only the engine. | yes | call.incomingUiShown |  |
| lc-invite-answered | logcat | grep "invite_answered" | Proves the INVITE was answered (200 OK sent) at engine level. | yes | call.inviteAnswered |  |
| lc-invite-ring | logcat | grep -E "IncomingReceived\|INVITE\|ring" | Follows the ringing phase of an inbound call. | yes | call.ringing |  |
| lc-keyguard | logcat | grep -E "fullscreen\|full_screen\|evensteven\|InCall\|keyguard" | Shows whether keyguard or a full-screen call intent is in play. | yes | ui.keyguardShown |  |
| lc-media-encryption | logcat | grep "Media encryption" <logcat> | Same as above for the explicit 'Media encryption' engine line. | no | call.mediaEncryption | GAP |
| lc-missed-notification | logcat | grep -Eiq "Missed call\|showMissedCallNotification" | Proves the missed-call notification path ran. | yes | notification.missedCall |  |
| lc-native-lib-load | logcat | grep -E "Load .*lib(gojni\|msamr\|linphone\|bctoolbox)" | Proves native SIP/media libraries loaded (linker failures surface here). | no | app.nativeLibsLoaded | GAP |
| lc-occluded | logcat | grep -E "Occlud\|occlud" | Shows the call activity being occluded by another window (notification shade, lock screen). | no | ui.occluded | GAP |
| lc-password-leak | logcat | grep "password" <logcat> (redaction check) | Negative check: no SIP password may appear in logcat. | no | security.credentialsInLogs | GAP |
| lc-reg-failed | logcat | grep -E "Registration FAILED" <logcat> | Proves SIP registration failed (account offline/error). | yes | sip.registrationState |  |
| lc-reg-ok | logcat | grep -c "Registration Ok" <logcat> | Proves SIP REGISTER succeeded for the account. | yes | sip.registrationState |  |
| lc-reg-progress | logcat | grep -E "Registration (Ok\|Progress)" | Registration progress state before Ok. | yes | sip.registrationState |  |
| lc-reg-provision | logcat | grep -E "register(ed\|ing)\|Linphone.*core.*ready\|provision" | Proves engine init/provisioning completed before registration assertions are trusted. | no | sip.engineReady | GAP |
| lc-reg-refreshing | logcat | grep -E "Registration Refreshing" <logcat> | Shows the registration refresh cycle, useful for keepalive/expiry checks. | yes | sip.registrationState |  |
| lc-released-in | logcat | grep -q "Released \[in\]" <logcat> | Proves the inbound call leg was released (hangup/teardown observed by the engine). | yes | call.ended |  |
| lc-show-incoming-notification | logcat | grep -E "showIncomingCallNotification" | Proves the incoming-call notification was posted (full-screen intent path). | yes | notification.incomingCall |  |
| lc-sip-protocol | logcat | grep -E "linphone\|<EXT>\|register\|REGISTER\|200 OK\|401\|403\|TLS\|certificate" | Follows the REGISTER transaction and TLS/certificate outcome at SIP level. | no | sip.protocolExchange | GAP |
| lc-sip-state-connected | logcat | grep "SIP state: Connected" | Proves the SIP control connection reached Connected. | yes | sip.state |  |
| lc-sip-tag | logcat | grep "EvenStevenSip" <logcat> | Filters the app's SIP engine tag; the base for all SIP state evidence. | no | sip.engineLogLine | GAP |
| lc-sms-deliver | logcat | grep -iE "SmsDeliver\|InboundSms\|sms.*deliver\|Telephony.*Sms" | Proves an inbound SMS broadcast reached the app's SMS receiver. | yes | sms.delivered |  |
| lc-sms-role | logcat | grep -iE "role.*sms\|SmsRole\|eligib" | Shows SMS role eligibility/holder decisions. | no | role.smsHolder | GAP |
| lc-start-proc | logcat | grep -m1 "Start proc.*evensteven" | Proves the app process actually started (not just an intent fired) before waiting on UI. | no | app.processStart | GAP |
| lc-streams-in | logcat | grep -q "StreamsRunning \[in\]" <logcat> | Proves inbound media is running (answered call with audio path established). | yes | call.mediaActiveInbound |  |
| lc-streams-out | logcat | grep -q "StreamsRunning \[out\]" <logcat> | Proves outbound media is running after the callee answered. | yes | call.mediaActiveOutbound |  |
| lc-tailscale-login | logcat | grep -E "ACTION_VIEW\|controlplane\|tailscale.*login\|login.*url" | Detects a Tailscale login URL being generated/handled. | yes | tailnet.loginUrl |  |
| lc-talkback | logcat | grep -iE "talkback\|utterance\|speak\|tts" | Confirms TalkBack is speaking the expected utterance for an accessibility check. | no | a11y.talkbackActive | GAP |
| lc-tsnet | logcat | grep -E "\[tsnet\]\|EvenStevenSip\|embedded" | Reads embedded-Tailscale engine lines to confirm the built-in tailnet started. | yes | tailnet.embeddedState |  |
| lc-tts-synthesis | logcat | grep -c "Synthesis request" | Counts TTS synthesis requests (caller-name announcement path). | no | tts.synthesis | GAP |
| lc-window-focus | logcat | grep -E "mCurrentFocus\|mFocusedApp" <logcat> | Reads which window has focus at the moment of an assertion. | no | ui.focusedWindow | GAP |
| cmd-phone-get | other | cmd phone get-{sim-count,sim-state,...} | Reads subscription/SIM state at platform level for the lines inventory. | yes | lines.subscriptions |  |
| cp-calllog | other | content query --uri content://call_log/calls --projection number:type:date:duration:_id | Reads the platform call log to prove a call was recorded with the right type and duration. | yes | calllog.entries |  |
| cp-mms | other | content query --uri content://mms --projection _id | Reads MMS rows to prove inbound/outbound MMS persisted. | yes | sms.mmsEntries |  |
| cp-settings-screening | other | content query --uri content://settings/... name="screening_enabled" | Reads screening settings rows (enabled, explicit deny/allow, foreign prefixes). | yes | screening.settingsValues |  |
| cp-sms-body-by-id | other | content query --uri content://sms/<ID> --projection body:address | Reads one message body/address to verify delivery content in the SMS DB. | yes | sms.bodyById |  |
| cp-sms-inbox | other | content query --uri content://sms/inbox --projection _id | Counts/reads inbox rows to prove inbound SMS was persisted by the app as default SMS app. | yes | sms.inboxEntries |  |
| cp-sms-sent | other | content query --uri content://sms/sent --projection _id | Reads sent rows to prove outbound SMS persisted. | yes | sms.sentEntries |  |
| pc-btmon-sco | pcap | btmon SCO/HCI trace parsed into per-direction packet counts | Attributes SCO audio setup/teardown to the headset from the Bluetooth HCI trace. | no | bt.scoTrace |  |
| sc-capture-file | screenshot | screencap -p /sdcard/<name>.png; pull | Captures a visual artifact of the UI state for human review of layout/labels. | yes | ui.screenshotCaptured |  |
| sc-png-stream | screenshot | adb exec-out screencap -p  (validated: PNG magic + IHDR) | Streams a PNG and validates magic/IHDR/dimensions, proving the capture succeeded and the display did not change. | no | ui.screenshotPngValid |  |
| cmd-role-holders | settings | cmd role get-role-holders android.app.role.{DIALER,SMS,CALL_SCREENING} | Reads which app holds the dialer/SMS/call-screening roles. | no | role.dialerSmsScreeningHolders | GAP |
| st-a11y-services | settings | settings get secure enabled_accessibility_services | Reads which accessibility services (TalkBack etc.) are enabled before utterance checks. | no | a11y.enabledServices | GAP |
| st-font-scale | settings | settings get system font_scale | Reads font scale when testing layout at large text sizes. | yes | display.fontScale |  |
| st-screen-timeout | settings | settings get system screen_off_timeout | Reads screen-off timeout before long call/ring tests. | no | display.screenOffTimeout | GAP |
| st-vpn-app | settings | settings get global always_on_vpn_app | Checks whether Always-on VPN is bound to the Tailscale app. | no | tailnet.vpnApp | GAP |
| st-vpn-lockdown | settings | settings get global always_on_vpn_lockdown | Reads VPN lockdown mode which can block SIP traffic when the tunnel drops. | no | tailnet.vpnLockdown | GAP |
| st-vpn-secure | settings | settings get secure always_on_vpn_app | Secure-namespace variant of the Always-on VPN app read. | no | tailnet.vpnApp | GAP |
| tc-call-audio-state | telecom | dumpsys telecom \| grep "CallAudioState" | Reads the platform CallAudioState (route, muted, supported routes) for the call. | no | call.audioState | GAP |
| tc-disconnect-cause | telecom | grep -E "DisconnectCause\|mDisconnect" | Reads the disconnect cause code for a failed or ended call. | no | telecom.disconnectCause | GAP |
| tc-disconnected | telecom | grep -E "SET_DISCONNECTED\|LOG_DISCONNECTED" | Confirms the call was disconnected in Telecom and shows the disconnect log. | no | telecom.disconnectCause | GAP |
| tc-handle-presentation | telecom | grep -E "handle=\|presentation\|tpac=" | Dumps the call handle, presentation restriction and target PhoneAccount handle. | no | telecom.callHandle | GAP |
| tc-isringing-false | telecom | grep -E "isRinging=false\|RINGING=false" | Negative ringing assertion after answer/teardown. | yes | telecom.isRinging |  |
| tc-isringing-true | telecom | grep -E "isRinging=true\|Call state: *RINGING\|mCallState=2" | Positive ringing assertion on the Telecom call object. | yes | telecom.isRinging |  |
| tc-mcallstate | telecom | grep -E "mCallState\|STATE_\|isRinging\|mCalls" | Reads the aggregate call state of the Telecom call list. | yes | telecom.callState |  |
| tc-phone-account | telecom | grep "PhoneAccount: ComponentInfo" | Confirms the app's PhoneAccount is registered with Telecom for the SIP line. | no | telecom.phoneAccount | GAP |
| tc-phone-account-dump | telecom | dumpsys telecom phone_account | Dumps registered PhoneAccounts to check the app's SIP account is present and enabled. | no | telecom.phoneAccount | GAP |
| tc-ringing-calls | telecom | grep "Ringing calls" | Confirms Telecom lists the call as ringing. | yes | telecom.ringingCalls |  |
| tc-route-bt | telecom | grep -E "Current route\|TYPE_BLUETOOTH" | Proves the call audio route is Bluetooth (SCO) rather than earpiece/speaker. | no | call.audioRoute | GAP |
| tc-set-states | telecom | grep -E "SET_CONNECTING\|SET_DIALING\|SET_ACTIVE" | Reads Telecom call-state transitions issued by the app's connection service. | no | telecom.callStateTransitions | GAP |
| tc-state-ringing | telecom | dumpsys telecom \| grep "state=RINGING" | Proves Telecom sees a ringing call, i.e. the app's call reached the platform call registry. | yes | telecom.callState |  |
| ui-dump-dev-tty-keyguard | uiautomator | uiautomator dump /dev/tty  ->  "keyguard_pin_view" in output | Detects that the keyguard PIN view is showing, i.e. the device is locked and needs an enrolled unlock. | yes | device.keyguardLocked |  |
| ui-dump-es-ui | uiautomator | uiautomator dump /sdcard/es-ui.xml >/dev/null; cat /sdcard/es-ui.xml | Provisioning tool captures the hierarchy to navigate the app during SIP account setup. | yes | — (host-side / seen.get generic) |  |
| ui-dump-recap | uiautomator | uiautomator dump /sdcard/recap-{ui,stats}.xml | Captures the in-call recap and call-statistics screens for later text assertions. | yes | — (host-side / seen.get generic) |  |
| ui-dump-ui-xml | uiautomator | uiautomator dump /sdcard/ui.xml | Captures the full accessibility hierarchy of the current screen before any selector is applied. | yes | — (host-side / seen.get generic) |  |
| ui-dump-w-xml | uiautomator | uiautomator dump /sdcard/w.xml | Re-captures the hierarchy after a UI transition (window variant used for second/third screens). | yes | — (host-side / seen.get generic) |  |
| ui-dump-win-xml | uiautomator | uiautomator dump /sdcard/win.xml | Window-scoped hierarchy capture used when the interesting node is a dialog or sheet. | yes | — (host-side / seen.get generic) |  |
| ui-dump-window-dump | uiautomator | uiautomator dump /sdcard/window_dump.xml | Single-purpose hierarchy capture for window/dialog assertions. | yes | — (host-side / seen.get generic) |  |
| ui-node-edittext | uiautomator | iter("node") if n.get("class","").endswith("EditText") | Locates editable fields in the SIP account editor. | yes | sipEditor.fieldsPresent |  |
| ui-node-lab-account | uiautomator | iter("node") if n.get("text") and ("Lab" in ... or "<EXT>@" in ...) | Matches the account label plus AOR shown in the account list. | yes | lines.accountStatus |  |
| ui-node-present | uiautomator | grep -q "<node" <dump>.xml | Only asserts the dump is non-empty; weakest possible UI evidence. | yes | ui.hierarchyNonEmpty |  |
| ui-node-sip-uri | uiautomator | iter("node") if n.get("text") and "sip:<EXT>" in n.get("text") | Confirms the dialed/previewed SIP URI belongs to the expected account. | yes | dialer.willCallUri |  |
| ui-node-text-account | uiautomator | iter("node") if n.get("text") and "<EXT>" in n.get("text") | Finds the SIP account row for a lab extension by its visible text. | yes | lines.accountRowVisible |  |
| ui-py-status-after-title | uiautomator | python3 ui.py status-after-title <dump>.xml "<setting title>" | Reads the status line that follows a settings title (e.g. Connected / Sign in / Userspace). | yes | tailnet.status |  |
| ui-py-switch-near | uiautomator | python3 ui.py switch-near <dump>.xml "<setting title>" | Reads the toggle state of a switch adjacent to a known setting title. | yes | settings.toggleState |  |
| ui-py-tap | uiautomator | python3 ui.py {tap-text\|tap-exact} <dump>.xml <label> | Resolves a label or exact text to node bounds and taps it; proves the UI is driveable by semantics, not coordinates. | yes | — (host-side / seen.get generic) |  |
| ui-py-texts | uiautomator | python3 ui.py texts <dump>.xml | Extracts every node text from a dump as the primary assertion feed for lane pass/fail. | yes | — (host-side / seen.get generic) |  |
| ui-text-answer | uiautomator | grep "Answer" on in-call hierarchy | Confirms the incoming-call Answer affordance is present. | yes | call.incomingAnswerVisible |  |
| ui-text-bt-connect | uiautomator | grep "Connect" on Bluetooth picker | Confirms the Bluetooth device picker offers Connect for the headset. | yes | audio.btDeviceSelected |  |
| ui-text-bt-connected | uiautomator | grep "Connected" on Bluetooth picker | Confirms the Bluetooth picker shows the headset as connected. | yes | audio.btConnected |  |
| ui-text-bt-device-name | uiautomator | ui.py tap-text <dump>.xml "<BT_DEVICE_NAME>" | Selects the lab headset by name in the Bluetooth picker. | yes | audio.btDeviceSelected |  |
| ui-text-call-stats | uiautomator | grep -E "Call statistics\|Peer\|RX\|TX\|Packets\|Loss\|Jitter\|RTT\|PCMU\|Media" | Reads the in-call statistics screen (codec, packets, loss, jitter, RTT). | yes | call.statsVisible |  |
| ui-text-call-via | uiautomator | ui.py tap-text <dump>.xml "Call via" | Opens the Call-via line chooser and proves which line the dialer will use. | yes | dialer.callViaLabel |  |
| ui-text-close-sheet | uiautomator | "Close sheet" content-desc | Uses the sheet's close affordance to return to the previous screen. | yes | — (host-side / seen.get generic) |  |
| ui-text-conversation-list | uiautomator | "Conversation list" text | Confirms the SMS conversation list is rendered. | yes | sms.conversationListVisible |  |
| ui-text-dialed-uri | uiautomator | grep -q "sip:<EXT>@<PBX_HOST>" on texts of dialed dump | Asserts the exact SIP URI the dialer will call, including the selected line's domain. | yes | dialer.willCallUri |  |
| ui-text-done | uiautomator | grep ">Done<" | Confirms a modal was dismissed via its Done affordance. | yes | ui.doneVisible |  |
| ui-text-embedded-status | uiautomator | grep -E "Built-in\|Connected\|Userspace" on texts | Reads embedded-Tailscale status on the Lines screen (connected vs userspace vs not signed in). | yes | tailnet.status |  |
| ui-text-embedded-status-2 | uiautomator | grep -E "Built-in\|Connected\|Sign in\|Userspace" on texts | Same status read including the Sign in state when the tailnet is logged out. | yes | tailnet.status |  |
| ui-text-incall-screen | uiautomator | grep -E "<EXT>\|SRTP\|Mute\|sip:\|<DIGITS>" on in-call dump | Snapshots the in-call screen fields: peer identity, SRTP label, mute and codec digits. | yes | call.incallControls |  |
| ui-text-keypad-one | uiautomator | grep -q "'1'" on dialpad dump | Confirms the dialpad key is present before tapping digits. | yes | dialer.keypadVisible |  |
| ui-text-lab-account-line | uiautomator | grep -E "Lab<EXT>\|<EXT>@\|Online\|tsnet\|Tailnet\|Built-in\|Connected\|Sign in\|Error" | Reads one account row across registration, transport and error states in a single assertion. | yes | lines.accountStatus |  |
| ui-text-lines-settings | uiautomator | "Lines & Settings" text in hierarchy | Confirms the app's own settings destination is on screen (used for navigation and as a stable anchor). | yes | navigation.linesSettingsVisible |  |
| ui-text-magic-compose | uiautomator | "Magic Compose" text | Detects the compose-assist entry point in the message composer. | yes | sms.composeAssistVisible |  |
| ui-text-mms-caption | uiautomator | grep "ESDEVMMS\\|Caption check" | Checks the MMS caption fixture text appears in the thread. | yes | sms.mmsCaptionVisible |  |
| ui-text-mute | uiautomator | grep "Mute" on in-call hierarchy | Confirms the in-call Mute control is present. | yes | call.muteVisible |  |
| ui-text-route-via | uiautomator | grep -E "Route via\|Tailnet\|Recommended\|built-in" on texts | Verifies the routing sheet offers the Tailnet/built-in route before selecting it. | yes | tailnet.routeSelected |  |
| ui-text-save | uiautomator | grep "Save" on account editor hierarchy | Confirms the editor's Save action exists after fields are filled. | yes | sipEditor.saveVisible |  |
| ui-text-screen-calls | uiautomator | grep -E "Screen calls\\|screening\\|Screen incoming" | Checks the call-screening prompt/enrollment copy is rendered. | yes | screening.promptVisible |  |
| ui-text-screening-role | uiautomator | "Call screening role is active" copy | Confirms the app reports it holds the call-screening role. | yes | screening.roleActiveCopy |  |
| ui-text-sign-in | uiautomator | grep "Sign in" on Lines screen | Detects the Tailscale sign-in affordance when the tailnet is logged out. | yes | tailnet.signInVisible |  |
| ui-text-sim-label | uiautomator | grep "SIM" on Lines screen | Confirms SIM line entries are rendered alongside SIP lines. | yes | lines.simLinesVisible |  |
| ui-text-sip-accounts-online | uiautomator | grep -E "SIP Accounts\|Lab\|<EXT>\|<EXT>\|VoIP\|Online" on texts | Confirms both lab SIP accounts are listed and online on the Lines screen. | yes | lines.accountsOnline |  |
| ui-text-speeddial-outgoing | uiautomator | grep -E "Speed dial\|Outgoing call" | Confirms speed-dial/outgoing-call entries are offered in the dialer UI. | yes | dialer.speedDialVisible |  |
| ui-text-will-call | uiautomator | "Will call" text in dialed-call preview | Confirms the dialer previewed a SIP call (not a cellular call) before placing it. | yes | dialer.willCallShown |  |

## Gaps — `seen` fields for the API

Grouped by proposed field. These fields are declared in
`api-schema.json` under `telemetryExtension`; absence in a response
means the build/engine does not expose the fact yet — never fabricated.

- `a11y.enabledServices` — patterns: `st-a11y-services`
- `a11y.focusedNode` — patterns: `ds-accessibility`
- `a11y.talkbackActive` — patterns: `lc-talkback`
- `app.crash` — patterns: `lc-fatal-exception`
- `app.nativeLibsLoaded` — patterns: `lc-native-lib-load`
- `app.packagePermissions` — patterns: `ds-package`
- `app.pageSize16k` — patterns: `lc-16k-page`
- `app.processStart` — patterns: `lc-start-proc`
- `audio.bluetoothHeadset` — patterns: `ds-bluetooth`
- `audio.mediaSessionBt` — patterns: `ms-bt-headset`
- `audio.modeAndRoute` — patterns: `au-mode-speaker-bt`
- `audio.policy` — patterns: `lc-audiopolicy`
- `audio.ringerMode` — patterns: `au-ringer-mode`
- `audio.streamState` — patterns: `au-stream-ring-voice`
- `call.audioRoute` — patterns: `tc-route-bt`
- `call.audioState` — patterns: `tc-call-audio-state`
- `call.declineReason` — patterns: `lc-incoming-declined`
- `call.dtmfRefusedOnHold` — patterns: `lc-dtmf-hold-refusal`
- `call.duplicateSuppressed` — patterns: `lc-dup-suppressed`
- `call.error` — patterns: `lc-error-in`
- `call.intentHandled` — patterns: `lc-call-intent`
- `call.mediaEncryption` — patterns: `lc-encryption`, `lc-media-encryption`
- `call.rejectedDuplicate` — patterns: `lc-incoming-sip-rejected`
- `call.teardownStats` — patterns: `lc-bye-stats`
- `device.dozeState` — patterns: `win-deviceidle-deep`
- `device.powered` — patterns: `win-battery-power`
- `device.telephonyRegistry` — patterns: `ds-telephony-registry`
- `display.screenOffTimeout` — patterns: `st-screen-timeout`
- `network.agentInfo` — patterns: `cn-network-agent`
- `notification.appRecords` — patterns: `nt-evensteven-record`
- `notification.fullDump` — patterns: `nt-noredact`
- `role.dialerSmsScreeningHolders` — patterns: `cmd-role-holders`
- `role.holders` — patterns: `ds-role`
- `role.smsHolder` — patterns: `lc-sms-role`
- `security.credentialsInLogs` — patterns: `lc-password-leak`
- `service.fgsStartError` — patterns: `lc-fgs-failed`
- `service.foregroundServiceType` — patterns: `act-fgs-foreground`, `lc-fgs-type`
- `service.serviceRecord` — patterns: `act-service-record`
- `sip.engineLogLine` — patterns: `lc-sip-tag`
- `sip.engineReady` — patterns: `lc-reg-provision`
- `sip.legacyEnginePrefs` — patterns: `f-linphone-prefs`
- `sip.protocolExchange` — patterns: `lc-sip-protocol`
- `storage.dbRows` — patterns: `f-evensteven-db`
- `storage.prefsFiles` — patterns: `f-prefs-listing`
- `tailnet.vpnApp` — patterns: `st-vpn-app`, `st-vpn-secure`
- `tailnet.vpnLockdown` — patterns: `st-vpn-lockdown`
- `tailnet.vpnTransport` — patterns: `cn-vpn-transport`
- `telecom.callHandle` — patterns: `tc-handle-presentation`
- `telecom.callStateTransitions` — patterns: `tc-set-states`
- `telecom.disconnectCause` — patterns: `tc-disconnect-cause`, `tc-disconnected`
- `telecom.phoneAccount` — patterns: `tc-phone-account`, `tc-phone-account-dump`
- `tts.synthesis` — patterns: `lc-tts-synthesis`
- `ui.focusedWindow` — patterns: `lc-window-focus`, `win-focus`
- `ui.keyguardOccluded` — patterns: `win-occluded`
- `ui.occluded` — patterns: `lc-occluded`

Biggest structural gaps: media encryption / SRTP state, audio route +
Bluetooth SCO state, foreground-service type and start errors, telecom
disconnect causes, role holders, and native/engine log detail. No
`tcpdump`/pcap reads exist in the leads lanes; the only packet-level
read is the worker-lab `btmon` SCO trace parser (`pcap` mechanism).

## No seen field proposed (host-side prerequisites / generic capture)

- `gp-abi` (getprop): Records ABI for 16 KB page-size and native-library audits.
- `gp-boot-completed` (getprop): Waits for boot completion before testing cold-start call delivery.
- `gp-build` (getprop): Records device model and Android build for reproducibility; not app behavior.
- `gp-ce-available` (getprop): Waits until credential-encrypted storage is available (post-unlock) before reading app data.
- `gp-native-bridge` (getprop): Reads the native bridge property (emulator/translation) used when interpreting ABI results.
- `ui-dump-es-ui` (uiautomator): Provisioning tool captures the hierarchy to navigate the app during SIP account setup.
- `ui-dump-recap` (uiautomator): Captures the in-call recap and call-statistics screens for later text assertions.
- `ui-dump-ui-xml` (uiautomator): Captures the full accessibility hierarchy of the current screen before any selector is applied.
- `ui-dump-w-xml` (uiautomator): Re-captures the hierarchy after a UI transition (window variant used for second/third screens).
- `ui-dump-win-xml` (uiautomator): Window-scoped hierarchy capture used when the interesting node is a dialog or sheet.
- `ui-dump-window-dump` (uiautomator): Single-purpose hierarchy capture for window/dialog assertions.
- `ui-py-tap` (uiautomator): Resolves a label or exact text to node bounds and taps it; proves the UI is driveable by semantics, not coordinates.
- `ui-py-texts` (uiautomator): Extracts every node text from a dump as the primary assertion feed for lane pass/fail.
- `ui-text-close-sheet` (uiautomator): Uses the sheet's close affordance to return to the previous screen.

Generic `uiautomator dump` captures are replaced wholesale by
`seen.get`; specific text assertions extracted from those dumps are
catalogued as their own patterns above.

