package org.evensteven.phone.ui.incall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import org.evensteven.phone.R
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.service.notificationTarget
import org.evensteven.phone.remote.RegisterRemoteControlHost
import org.evensteven.phone.ui.theme.EvenStevenTheme

/**
 * Unified Google Pixel Phone (Material You) In-Call UI for both GSM/CDMA and SIP calls.
 * Manages lock-screen wake and smart proximity-sensor screen blanking.
 *
 * This activity owns only Android lifecycle, intent handling, permission
 * requests, coordinator binding, and the proximity wake lock. Rendering
 * lives in [PixelInCallScreen] (InCallScreen.kt) and pure decisions live in
 * [InCallLogic] / [DtmfBuffer] (InCallLogic.kt).
 */
class InCallActivity : ComponentActivity() {

    private var proximityWakeLock: PowerManager.WakeLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configureLockScreenFlags()
        if (savedInstanceState == null) handleActionIntent(intent)

        setContent {
            val app = EvenStevenApp.instance
            val settings by app.settingsRepository.settings.collectAsState()
            val callState by app.callCoordinator.callState.collectAsState()
            val sipRecordingActive by app.callCoordinator.sipRecordingActive.collectAsState()
            val hostContext = androidx.compose.ui.platform.LocalContext.current
            val recordAudioGrantedNow =
                ContextCompat.checkSelfPermission(hostContext, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            val recordingEnabled = app.callCoordinator.recordingTileNow(recordAudioGrantedNow)
            // Issue #60: permission loss stops (and discards) any active
            // recording promptly instead of leaving it running unpermitted.
            LaunchedEffect(recordAudioGrantedNow, sipRecordingActive) {
                app.callCoordinator.reconcileRecordingPermission(recordAudioGrantedNow)
            }
            var showRecordingConsent by remember { mutableStateOf(false) }
            // #489 W2: base seen host (PixelInCallScreen registers the
            // dialog-rich top host while a call is shown).
            RegisterRemoteControlHost(
                activityName = "org.evensteven.phone.ui.incall.InCallActivity",
                activeTab = { null },
                openDialogs = {
                    if (showRecordingConsent) {
                        listOf("incall_recording_consent")
                    } else {
                        emptyList()
                    }
                },
            )
            var showKeypad by rememberSaveable { mutableStateOf(false) }

            val primary = callState.primaryCall
            val currentPrimary by rememberUpdatedState(primary)
            // Keyed by call id: replacing the primary call clears the buffer,
            // while activity recreation restores it via rememberSaveable.
            var dtmfText by rememberSaveable(primary?.callId) { mutableStateOf("") }

            var pendingVideoAction by remember {
                mutableStateOf<Pair<Pair<String, CallTransportType>, () -> Unit>?>(null)
            }
            val cameraPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { granted ->
                val pending = pendingVideoAction
                pendingVideoAction = null
                if (granted && pending != null) {
                    val current = currentPrimary
                    if (current != null && InCallLogic.isCurrentCall(
                            pending.first.first,
                            pending.first.second,
                            current.callId,
                            current.transportType
                        )
                    ) {
                        pending.second.invoke()
                    }
                } else if (!granted && pending != null) {
                    // Media item (b): a denied camera permission used to drop
                    // the video action silently.
                    Toast.makeText(
                        this@InCallActivity,
                        R.string.in_call_camera_permission_denied,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            fun runWithCameraPermission(call: UnifiedCallInfo, action: () -> Unit) {
                if (ContextCompat.checkSelfPermission(this@InCallActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    val current = currentPrimary
                    if (current != null && InCallLogic.isCurrentCall(
                            call.callId,
                            call.transportType,
                            current.callId,
                            current.transportType
                        )
                    ) {
                        action()
                    }
                } else {
                    pendingVideoAction = (call.callId to call.transportType) to action
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }

            LaunchedEffect(primary) {
                if (primary == null) {
                    if (org.evensteven.phone.BuildConfig.DEBUG) {
                        Log.i("EvenStevenCallUi", "finishing: primaryCall became null")
                    }
                    app.callCoordinator.setSipVideoWindows(null, null)
                    releaseProximityLock()
                    finish()
                }
            }

            // Smart proximity sensor lock: active only when on earpiece during live/dialing audio call and keypad closed
            LaunchedEffect(primary?.phase, primary?.audioRoute, primary?.isVideoCall, showKeypad) {
                val shouldLockProximity = primary != null &&
                    InCallLogic.shouldLockProximity(
                        phase = primary.phase,
                        audioRoute = primary.audioRoute,
                        isVideoCall = primary.isVideoCall,
                        showKeypad = showKeypad
                    )
                if (shouldLockProximity) acquireProximityLock() else releaseProximityLock()
            }

            // Issue #29/#30: a keypad left open across a phase exit (hold,
            // swap, disconnecting) would show dead keys; close it as soon
            // as the current call can no longer send DTMF.
            LaunchedEffect(primary?.phase) {
                if (primary != null && !InCallLogic.canSendDtmf(primary.phase)) {
                    showKeypad = false
                }
            }

            EvenStevenTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor
            ) {
                if (primary != null) {
                    PixelInCallScreen(
                        call = primary,
                        secondary = callState.secondaryCall,
                        isOled = settings.themeMode == ThemeMode.OLED_BLACK,
                        showKeypad = showKeypad,
                        onToggleKeypad = {
                            // Issue #29/#30: open only while DTMF can be sent.
                            if (InCallLogic.canSendDtmf(primary.phase)) showKeypad = !showKeypad
                        },
                        onAnswer = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.answerCurrentOrById(
                                    current.callId,
                                    current.transportType,
                                    withVideo = false
                                )
                            }
                        },
                        onAnswerVideo = {
                            runWithCameraPermission(primary) {
                                app.callCoordinator.answerCurrentOrById(
                                    primary.callId,
                                    primary.transportType,
                                    withVideo = true
                                )
                            }
                        },
                        onDecline = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.declineCurrentOrById(current.callId, current.transportType)
                            }
                        },
                        onHangup = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.hangupCurrentOrById(current.callId, current.transportType)
                            }
                        },
                        // Issue #29/#30: mute/hold are callId-scoped like
                        // answer/decline — a primary swap between render and
                        // tap must never retarget them onto the new call.
                        onToggleMute = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.toggleMute()
                            }
                        },
                        onToggleHold = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.toggleHold()
                            }
                        },
                        onToggleVideo = {
                            if (primary.localVideoEnabled) {
                                if (currentPrimary != null) app.callCoordinator.toggleSipVideo()
                            } else {
                                runWithCameraPermission(primary) { app.callCoordinator.toggleSipVideo() }
                            }
                        },
                        onRespondVideoUpgrade = { accept ->
                            if (accept) {
                                runWithCameraPermission(primary) {
                                    app.callCoordinator.respondToRemoteVideoUpgrade(true)
                                }
                            } else if (currentPrimary != null) {
                                app.callCoordinator.respondToRemoteVideoUpgrade(false)
                            }
                        },
                        onSwitchCamera = {
                            if (currentPrimary != null) app.callCoordinator.switchSipCamera()
                        },
                        onBindVideoWindows = { remote, preview ->
                            app.callCoordinator.setSipVideoWindows(remote, preview)
                        },
                        onVerifyZrtp = { verified ->
                            if (currentPrimary != null) app.callCoordinator.verifyZrtpSas(verified)
                        },
                        onLoadSipCallStats = { callId ->
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    callId, null, current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.getSipCallStats(callId)
                            } else {
                                null
                            }
                        },
                        onSwap = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.swapCalls()
                            }
                        },
                        onMerge = {
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.mergeConference()
                            }
                        },
                        onEndParticipant = { legId -> app.callCoordinator.endConferenceParticipant(legId) },
                        recordingEnabled = recordingEnabled,
                        recordingActive = sipRecordingActive,
                        onToggleRecording = {
                            if (sipRecordingActive) {
                                app.callCoordinator.stopSipRecording()
                            } else {
                                // Issue #60: explicit consent FLOW — a dialog the
                                // user can decline — before any recording starts.
                                // Declining only dismisses; nothing is captured.
                                showRecordingConsent = true
                            }
                        },
                        onSelectAudioRoute = { route ->
                            val current = currentPrimary
                            if (current != null && InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                app.callCoordinator.selectAudioRoute(route)
                            }
                        },
                        dtmfTyped = dtmfText,
                        onDtmfDigit = { ch ->
                            val current = currentPrimary
                            // Issue #29/#30: digits count only on the rendered
                            // call while it can send DTMF (ACTIVE); otherwise
                            // neither the buffer nor the tone moves.
                            if (current != null && InCallLogic.canSendDtmf(current.phase) &&
                                InCallLogic.isCurrentCall(
                                    primary.callId, primary.transportType,
                                    current.callId, current.transportType
                                )
                            ) {
                                val buffer = DtmfBuffer(current.callId, dtmfText).append(ch)
                                if (buffer.text != dtmfText) {
                                    dtmfText = buffer.text
                                    app.callCoordinator.sendDtmf(ch)
                                }
                            }
                        },
                        presentationAllowsName = primary.callerNameAllowsName
                    )
                }
            }

            // Issue #60 consent flow: explicit per-call agreement, declinable.
            // Confirming rechecks RECORD_AUDIO at tap time (never cached)
            // and still requires the persisted opt-in in the coordinator.
            if (showRecordingConsent) {
                AlertDialog(
                    onDismissRequest = { showRecordingConsent = false },
                    title = { Text(stringResource(R.string.recording_consent_title)) },
                    text = { Text(stringResource(R.string.recording_consent_body)) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                showRecordingConsent = false
                                val grantedNow = ContextCompat.checkSelfPermission(
                                    hostContext, Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                app.callCoordinator.toggleSipRecording(
                                    explicitTapConsent = true,
                                    recordAudioGranted = grantedNow
                                )
                            },
                            modifier = Modifier.testTag(
                                "incall_recording_consent_confirm",
                            ),
                        ) {
                            Text(stringResource(R.string.recording_consent_confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { showRecordingConsent = false },
                            modifier = Modifier.testTag(
                                "incall_recording_consent_cancel",
                            ),
                        ) {
                            Text(stringResource(R.string.recording_consent_cancel))
                        }
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleActionIntent(intent)
    }

    override fun onDestroy() {
        EvenStevenApp.instance.callCoordinator.setSipVideoWindows(null, null)
        releaseProximityLock()
        super.onDestroy()
    }

    private fun handleActionIntent(intent: Intent?) {
        if (intent?.action == CallActionReceiver.ACTION_ANSWER) {
            val (callId, transport) = intent.notificationTarget() ?: return
            EvenStevenApp.instance.callCoordinator.answerCurrentOrById(callId, transport)
        }
    }

    private fun configureLockScreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun acquireProximityLock() {
        runCatching {
            if (proximityWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximityWakeLock = pm.newWakeLock(
                        PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                        "EvenSteven:Proximity"
                    ).apply { setReferenceCounted(false) }
                }
            }
            if (proximityWakeLock?.isHeld == false) {
                proximityWakeLock?.acquire(60 * 60 * 1000L)
            }
        }
    }

    private fun releaseProximityLock() {
        runCatching {
            if (proximityWakeLock?.isHeld == true) {
                proximityWakeLock?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
            }
        }
    }
}
