package org.evensteven.phone.ui.incall

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMerge
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.SwapCalls
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.evensteven.phone.R
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.labelRes

@Composable
internal fun PixelInCallScreen(
    call: UnifiedCallInfo,
    secondary: SecondaryCallInfo?,
    isOled: Boolean,
    showKeypad: Boolean,
    onToggleKeypad: () -> Unit,
    onAnswer: () -> Unit,
    onAnswerVideo: () -> Unit,
    onDecline: () -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleHold: () -> Unit,
    onToggleVideo: () -> Unit,
    onRespondVideoUpgrade: (Boolean) -> Unit,
    onSwitchCamera: () -> Unit,
    onBindVideoWindows: (remote: Any?, preview: Any?) -> Unit,
    onVerifyZrtp: (Boolean) -> Unit,
    onLoadSipCallStats: (String) -> SipCallStatsSnapshot?,
    onSwap: () -> Unit,
    onMerge: () -> Unit,
    onEndParticipant: (String) -> Unit = {},
    recordingEnabled: Boolean = false,
    recordingActive: Boolean = false,
    onToggleRecording: () -> Unit = {},
    onSelectAudioRoute: (AudioRoute) -> Unit,
    /**
     * Actual Android playback route while the device sampler has data
     * (#56), else null: the engine-confirmed route stays in charge.
     */
    actualPlayback: AudioRoute? = null,
    /** Actual Android capture route while sampled, else null. */
    actualCapture: AudioRoute? = null,
    dtmfTyped: String,
    onDtmfDigit: (Char) -> Unit,
    /**
     * Whether the caller-name presentation policy allows the name to show
     * (issue #29 `presentationAllowsIdentity(...).showName`, carried on
     * `call.callerNameAllowsName`). Gates the caller-source badge exactly
     * like the staged caller-source label, and the contact-photo decode.
     * Required (fail-closed): the sole caller passes the carried decision.
     */
    presentationAllowsName: Boolean
) {
    val context = LocalContext.current
    val view = LocalView.current
    var showAudioDialog by remember { mutableStateOf(false) }
    var showZrtpDialog by remember { mutableStateOf(false) }
    var showStatsDialog by remember { mutableStateOf(false) }
    var liveStats by remember(call.callId) { mutableStateOf<SipCallStatsSnapshot?>(null) }
    // #56: show the confirmed playback route when the engine has reported
    // one (requested ?: legacy fallback otherwise), and surface a confirmed
    // capture route that differs from playback (e.g. headset output with
    // the handset microphone) in the route dialog below. Actual Android
    // device state wins over the engine-confirmed value per side.
    val routeDisplay = InCallLogic.reportedRouteDisplay(
        requested = call.requestedAudioRoute,
        confirmedPlayback = call.confirmedAudioRoute,
        confirmedCapture = call.confirmedCaptureAudioRoute,
        legacyFallback = call.audioRoute,
        actualPlayback = actualPlayback,
        actualCapture = actualCapture
    )
    // Issue #29/#30: the keypad (and its compact layout) is effective only
    // while this call can send DTMF (ACTIVE). A keypad requested during
    // RINGING/CONNECTING, or left open across hold/swap, renders nothing.
    val keypadVisible = showKeypad && call.canSendDtmf

    LaunchedEffect(showStatsDialog, call.callId) {
        if (showStatsDialog && call.transportType == CallTransportType.SIP) {
            while (true) {
                liveStats = onLoadSipCallStats(call.callId)
                delay(1000L)
            }
        }
    }
    var remoteTextureView by remember { mutableStateOf<TextureView?>(null) }
    var previewTextureView by remember { mutableStateOf<TextureView?>(null) }

    val showVideoStage = InCallLogic.showVideoStage(
        transport = call.transportType,
        phase = call.phase,
        localVideo = call.localVideoEnabled,
        remoteVideo = call.remoteVideoEnabled
    )
    // Issue #631: never keep the remote surface alive for a held or
    // video-off peer; the last frame would freeze on screen (privacy).
    val remoteVideoLive = InCallLogic.remoteVideoActive(call)
    val showRemoteVideoSurface = showVideoStage && remoteVideoLive

    LaunchedEffect(showVideoStage, showRemoteVideoSurface, remoteTextureView, previewTextureView) {
        onBindVideoWindows(
            // Unbind (null) the remote window in the same state emission that
            // hides the surface, so the engine cannot paint another stale frame.
            if (showRemoteVideoSurface) remoteTextureView else null,
            if (showVideoStage) previewTextureView else null
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            onBindVideoWindows(null, null)
        }
    }

    // Media overlay slice: on the video stage the identity header sits on a
    // dark contrast scrim, and the control grid (except mute and hangup)
    // auto-hides after a few idle seconds. Any accessibility aid disables
    // auto-hide: a deck that vanishes for a screen-reader user is a trap.
    val onVideoScrim = InCallLogic.headerOnVideoScrim(showVideoStage)
    val accessibilityManager = remember(context) {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    val a11yEnabled = InCallLogic.accessibilityEnabledForAutoHide(
        touchExplorationEnabled = accessibilityManager?.isTouchExplorationEnabled == true,
        accessibilityServiceEnabled = accessibilityManager?.isEnabled == true
    )
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsInteraction by remember { mutableLongStateOf(0L) }
    val noteControlsInteraction = {
        controlsVisible = true
        controlsInteraction += 1L
    }
    val controlsShown = InCallLogic.controlsPanelVisible(showVideoStage, a11yEnabled, controlsVisible)
    LaunchedEffect(showVideoStage, a11yEnabled, controlsInteraction) {
        if (InCallLogic.autoHideEligible(showVideoStage, a11yEnabled)) {
            controlsVisible = true
            delay(CONTROLS_AUTO_HIDE_MS)
            controlsVisible = false
        } else {
            controlsVisible = true
        }
    }

    // Issue #29/#30: the photo decode follows the name presentation; a
    // disallowed name presentation never opens the photo URI.
    val photoBitmap = remember(call.contactPhotoUri, presentationAllowsName) {
        if (presentationAllowsName) {
            call.contactPhotoUri?.let { uriStr ->
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.asImageBitmap()
                    }
                }.getOrNull()
            }
        } else {
            null
        }
    }

    val backgroundModifier = if (isOled) {
        Modifier.background(Color.Black)
    } else {
        Modifier.background(
            Brush.verticalGradient(
                colors = listOf(
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                    MaterialTheme.colorScheme.surface,
                    MaterialTheme.colorScheme.surfaceContainerLowest
                )
            )
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(backgroundModifier)
    ) {
        if (showVideoStage) {
            if (showRemoteVideoSurface) {
                // Full-screen remote video surface
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { remoteTextureView = it }
                    },
                    onRelease = { remoteTextureView = null },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // Issue #631: the remote picture is off or the call is held.
                // Compose no video surface at all and cover the stage with an
                // opaque background, so no frozen last frame can remain
                // visible; the avatar + "video is off" placeholder is drawn
                // by the content column below.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(backgroundModifier)
                )
            }
            // Subtle top/bottom scrim so overlays remain readable over bright video
            val videoStageLabel = stringResource(R.string.video)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.55f),
                                Color.Transparent,
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.65f)
                            )
                        )
                    )
                    // The stage has no other click action today: a tap only
                    // shows the controls or restarts their auto-hide timer.
                    // TalkBack users get them via the panel, which never hides.
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { noteControlsInteraction() }
                    .semantics { contentDescription = videoStageLabel }
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top Line & Quality Badge (SIM vs SIP clearly distinguished)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (call.transportType == CallTransportType.CELLULAR) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (call.transportType == CallTransportType.CELLULAR) {
                                Icons.Rounded.SimCard
                            } else {
                                Icons.Rounded.AlternateEmail
                            },
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = if (call.transportType == CallTransportType.CELLULAR) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            }
                        )
                        Spacer(Modifier.width(6.dp))
                        val prefix = if (call.transportType == CallTransportType.CELLULAR) "SIM" else "SIP"
                        Text(
                            text = "$prefix • ${call.lineLabel}",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (call.transportType == CallTransportType.CELLULAR) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (call.detailBadge.isNotBlank()) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Text(
                            text = call.detailBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }

                if (call.transportType == CallTransportType.SIP && call.mediaEncryption != SipMediaEncryption.NONE) {
                    val isVerified = call.encryptionVerified
                    val encBg = if (isVerified) Color(0xFF1E8E3E) else Color(0xFFE37400)
                    Surface(
                        shape = CircleShape,
                        color = encBg.copy(alpha = 0.22f),
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(enabled = call.mediaEncryption == SipMediaEncryption.ZRTP && call.zrtpSasToken.isNotBlank()) {
                                showZrtpDialog = true
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (isVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                                contentDescription = null,
                                tint = encBg,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = call.mediaEncryption.shortLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = encBg
                            )
                        }
                    }
                }

                if (call.transportType == CallTransportType.SIP && call.phase != CallPhase.INCOMING) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { showStatsDialog = true }
                    ) {
                        Box(
                            modifier = Modifier.padding(6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = stringResource(R.string.call_stats_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // ZRTP SAS verification prompt banner
            if (call.transportType == CallTransportType.SIP &&
                call.mediaEncryption == SipMediaEncryption.ZRTP &&
                call.zrtpSasToken.isNotBlank() &&
                !call.encryptionVerified &&
                call.phase == CallPhase.ACTIVE
            ) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFFE37400).copy(alpha = 0.20f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { showZrtpDialog = true }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.LockOpen,
                            contentDescription = null,
                            tint = Color(0xFFE37400),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.zrtp_sas_banner, call.zrtpSasToken),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showZrtpDialog = true }) {
                            Text(stringResource(R.string.zrtp_verify_action))
                        }
                    }
                }
            }

            // Incoming remote video upgrade banner during active audio call
            if (call.transportType == CallTransportType.SIP &&
                call.phase == CallPhase.ACTIVE &&
                call.incomingVideoOffer
            ) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.Videocam,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.video_upgrade_request),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onRespondVideoUpgrade(false) }) {
                            Text(stringResource(R.string.decline))
                        }
                        TextButton(onClick = { onRespondVideoUpgrade(true) }) {
                            Text(stringResource(R.string.answer))
                        }
                    }
                }
            }

            // Media item (b): camera/display failure or rejected video upgrade.
            if (InCallLogic.shouldShowVideoFailureBanner(call)) {
                Spacer(Modifier.height(10.dp))
                VideoFailureBanner(call.videoFailure)
            }

            // Secondary / Held Call Banner (Swap / Merge)
            val secondaryCall = secondary
            if (InCallLogic.showsSecondaryBanner(secondaryCall)) {
                val secondaryInfo = secondaryCall!!
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { onSwap() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = secondaryInfo.remoteName.ifBlank { secondaryInfo.remoteNumber },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${stringResource(secondaryInfo.phase.labelRes)} • ${secondaryInfo.lineLabel}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = onSwap) {
                            Icon(Icons.Rounded.SwapCalls, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.swap))
                        }
                    }
                }
            }

            Spacer(Modifier.height(if (keypadVisible) 8.dp else 28.dp))

            // Caller Identity (compacts cleanly when DTMF keypad is open on small screens)
            val callerBadge = InCallLogic.callerSourceBadge(call, presentationAllowsName)
            IdentityScrim(onVideo = onVideoScrim) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = call.remoteName.ifBlank { call.remoteNumber },
                        style = if (keypadVisible) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Normal,
                        textAlign = TextAlign.Center,
                        maxLines = if (keypadVisible) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                        color = if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (callerBadge != null) {
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = callerSourceBadgeIcon(callerBadge),
                            // Spoken provenance (issue #37): a saved contact is not
                            // the same claim as a caller/network-supplied name.
                            // NUMBER is gated off by callerSourceBadge today; its
                            // description reuses the dialpad string if that changes.
                            contentDescription = stringResource(
                                when (callerBadge) {
                                    CallerSourceBadge.CONTACT -> R.string.caller_source_contact
                                    CallerSourceBadge.NETWORK -> R.string.caller_source_network
                                    CallerSourceBadge.NUMBER -> R.string.dialpad_desc
                                }
                            ),
                            tint = if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(if (keypadVisible) 20.dp else 24.dp)
                        )
                    }
                }
            }

            val conferenceSummary = conferenceParticipantSummary(call)
            if (conferenceSummary != null) {
                Spacer(Modifier.height(6.dp))
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Person,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = pluralStringResource(R.plurals.conference_call, conferenceSummary.liveCount, conferenceSummary.liveCount),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            conferenceParticipantControls(call, secondary).forEach { control ->
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = control.label ?: stringResource(R.string.history_unknown),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = { onEndParticipant(control.callId) },
                        enabled = control.canEnd
                    ) {
                        Text(stringResource(R.string.hangup))
                    }
                }
            }
            // Issue #60 recording tile: visible only while recording is
            // active or currently startable; starting goes through an explicit
            // consent dialog in InCallActivity (#60); stopping is immediate.
            if (recordingActive || recordingEnabled) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (recordingActive) {
                        val recordingStateDesc = stringResource(R.string.recording_active)
                        Text(
                            text = recordingStateDesc,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                            // Issue #60 slice C: convey recording state to
                            // TalkBack (stateDescription announced after the
                            // visible text), mirroring PixelControlTile.
                            modifier = Modifier.semantics(mergeDescendants = true) {
                                stateDescription = recordingStateDesc
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    val recordingToggleStateDesc = stringResource(
                        if (recordingActive) R.string.access_state_on else R.string.access_state_off
                    )
                    TextButton(
                        onClick = onToggleRecording,
                        enabled = recordingActive || recordingEnabled
                    ) {
                        Text(
                            stringResource(
                                if (recordingActive) R.string.recording_stop
                                else R.string.recording_start
                            ),
                            // Issue #60 slice C: TalkBack on/off state for the
                            // Stop/Start button so recording state is conveyed.
                            modifier = Modifier.semantics(mergeDescendants = true) {
                                stateDescription = recordingToggleStateDesc
                            }
                        )
                    }
                }
            }

            if (!keypadVisible && call.remoteNumber.isNotBlank() && call.remoteNumber != call.remoteName) {
                Spacer(Modifier.height(4.dp))
                IdentityScrim(onVideo = onVideoScrim) {
                    Text(
                        text = call.remoteNumber,
                        style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                        color = if (onVideoScrim) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(if (keypadVisible) 4.dp else 8.dp))

            // Isolated timer composable so 500ms ticks don't recompose avatar/controls
            IdentityScrim(onVideo = onVideoScrim) {
                CallStatusTimerText(
                    callId = call.callId,
                    phase = call.phase,
                    connectedAtMs = call.connectedAtMs,
                    connectedElapsedMs = call.connectedElapsedMs,
                    textColor = if (onVideoScrim) Color.White else null
                )
            }

            if (!keypadVisible) {
                if (showVideoStage && remoteVideoLive) {
                    Spacer(Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))

                    // Centered Pixel Avatar with subtle pulsing ring while connecting/ringing
                    val isPulsing = InCallLogic.isPulsingPhase(call.phase)
                    val pulseTransition = rememberInfiniteTransition(label = "ringPulse")
                    val pulseScale by pulseTransition.animateFloat(
                        initialValue = 1f,
                        targetValue = if (isPulsing) 1.14f else 1f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 1000),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "pulseScale"
                    )

                    Box(contentAlignment = Alignment.Center) {
                        if (isPulsing) {
                            Box(
                                modifier = Modifier
                                    .size(156.dp)
                                    .scale(pulseScale)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(136.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (photoBitmap != null) {
                                    Image(
                                        bitmap = photoBitmap,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    val letterInitial = InCallLogic.avatarInitial(call.remoteName)
                                    if (letterInitial != null) {
                                        Text(
                                            text = letterInitial,
                                            fontSize = 54.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Person,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(64.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Issue #631: remote video is off or the call is held -
                    // say so under the avatar instead of leaving a frozen frame.
                    if (showVideoStage) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.in_call_remote_video_off),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("incall_remote_video_off")
                        )
                    }

                    Spacer(Modifier.weight(1f))
                }
            } else {
                Spacer(Modifier.height(12.dp))
                // In-call DTMF Keypad Overlay
                if (dtmfTyped.isNotEmpty()) {
                    Text(
                        text = dtmfTyped,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                InCallDtmfKeypad(
                    onDigit = { ch ->
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onDtmfDigit(ch)
                    }
                )
                Spacer(Modifier.weight(1f))
            }

            // ================= BOTTOM CONTROLS (PIXEL MATERIAL YOU) =================
            if (call.phase == CallPhase.INCOMING) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (call.transportType == CallTransportType.SIP && call.incomingVideoOffer) {
                        Button(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onAnswerVideo()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(58.dp)
                        ) {
                            Icon(Icons.Rounded.Videocam, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.answer_with_video),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Button(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onDecline()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFD93025),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                        ) {
                            Icon(Icons.Rounded.CallEnd, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.decline),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Button(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onAnswer()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF1E8E3E),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                        ) {
                            Icon(Icons.Rounded.Call, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.answer),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                // Pixel-style rounded control deck
                Surface(
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        // Hidden-state marker (only while the auto-hide grid is
                        // gone; mute and hangup stay on screen).
                        .then(
                            if (!controlsShown) Modifier.testTag("incall_controls_hidden")
                            else Modifier
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            if (controlsShown) {
                                PixelControlTile(
                                    icon = Icons.Rounded.Dialpad,
                                    label = stringResource(R.string.keypad),
                                    active = keypadVisible,
                                    // Issue #29/#30: no dead keys — the keypad opens
                                    // only while the call can send DTMF (ACTIVE).
                                    enabled = call.canSendDtmf,
                                    stateDescription = stringResource(
                                        if (keypadVisible) R.string.access_state_on else R.string.access_state_off
                                    ),
                                    testTag = "incall_keypad",
                                    onClick = {
                                        noteControlsInteraction()
                                        onToggleKeypad()
                                    }
                                )
                            }
                            // Mute is always visible, even when the rest of the grid
                            // auto-hides: a video call must stay silenceable.
                            PixelControlTile(
                                icon = if (call.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                label = stringResource(R.string.mute),
                                active = call.isMuted,
                                stateDescription = stringResource(
                                    if (call.isMuted) R.string.access_state_on else R.string.access_state_off
                                ),
                                testTag = "incall_mute",
                                onClick = {
                                    noteControlsInteraction()
                                    onToggleMute()
                                }
                            )
                            if (controlsShown) {
                                PixelControlTile(
                                    icon = audioRouteIcon(routeDisplay.primary),
                                    label = stringResource(routeDisplay.primary.labelRes),
                                    active = routeDisplay.primary != AudioRoute.EARPIECE,
                                    testTag = "incall_audio_route",
                                    onClick = {
                                        noteControlsInteraction()
                                        if (InCallLogic.needsAudioRouteDialog(call.availableRoutes.size)) {
                                            showAudioDialog = true
                                        } else {
                                            onSelectAudioRoute(InCallLogic.nextAudioRoute(routeDisplay.primary))
                                        }
                                    }
                                )
                                // Issue #29/#30: hold/resume and merge are independent
                                // controls. Mergeable calls must still offer hold
                                // (previously the merge tile replaced it); tiles
                                // share the row by weight, so both fit.
                                if (call.canMerge) {
                                    PixelControlTile(
                                        icon = Icons.AutoMirrored.Rounded.CallMerge,
                                        label = stringResource(R.string.merge),
                                        active = false,
                                        testTag = "incall_merge",
                                        onClick = {
                                            noteControlsInteraction()
                                            onMerge()
                                        }
                                    )
                                }
                                PixelControlTile(
                                    icon = if (call.isOnHold) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                    label = stringResource(if (call.isOnHold) R.string.resume else R.string.hold),
                                    active = call.isOnHold,
                                    enabled = call.canToggleHold,
                                    testTag = "incall_hold",
                                    onClick = {
                                        noteControlsInteraction()
                                        onToggleHold()
                                    }
                                )
                            }
                        }

                        if (controlsShown && call.transportType == CallTransportType.SIP) {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                PixelControlTile(
                                    icon = if (call.localVideoEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                                    label = stringResource(R.string.video),
                                    active = call.localVideoEnabled,
                                    enabled = call.phase == CallPhase.ACTIVE || call.phase == CallPhase.CONNECTING,
                                    stateDescription = stringResource(
                                        if (call.localVideoEnabled) R.string.access_state_on else R.string.access_state_off
                                    ),
                                    testTag = "incall_video",
                                    onClick = {
                                        noteControlsInteraction()
                                        onToggleVideo()
                                    }
                                )
                                if (call.localVideoEnabled && call.canSwitchCamera) {
                                    PixelControlTile(
                                        icon = Icons.Rounded.Cameraswitch,
                                        label = stringResource(R.string.switch_camera),
                                        active = false,
                                        testTag = "incall_switch_camera",
                                        onClick = {
                                            noteControlsInteraction()
                                            onSwitchCamera()
                                        }
                                    )
                                } else {
                                    Spacer(Modifier.weight(1f))
                                }
                                Spacer(Modifier.weight(2f))
                            }
                        }

                        Spacer(Modifier.height(if (controlsShown) 18.dp else 10.dp))

                        // Iconic Pixel Red Pill Hang-Up Button (always visible)
                        Button(
                            onClick = {
                                noteControlsInteraction()
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                onHangup()
                            },
                            shape = RoundedCornerShape(32.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFD93025),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .fillMaxWidth(0.56f)
                                .height(60.dp)
                        ) {
                            Icon(
                                Icons.Rounded.CallEnd,
                                contentDescription = stringResource(R.string.hangup),
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }
            }
        }

        // Local camera PiP preview overlay (top-end) when local video is active
        if (showVideoStage && call.localVideoEnabled) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.Black,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 64.dp, end = 16.dp)
                    .size(width = 104.dp, height = 148.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(enabled = call.canSwitchCamera) { onSwitchCamera() }
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).also { previewTextureView = it }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    if (showZrtpDialog && call.zrtpSasToken.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { showZrtpDialog = false },
            icon = {
                Icon(
                    imageVector = if (call.encryptionVerified) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = null
                )
            },
            title = { Text(stringResource(R.string.zrtp_dialog_title)) },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.zrtp_dialog_body),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = call.zrtpSasToken,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onVerifyZrtp(true)
                        showZrtpDialog = false
                    }
                ) {
                    Text(stringResource(R.string.zrtp_verify_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        onVerifyZrtp(false)
                        showZrtpDialog = false
                    }
                ) {
                    Text(stringResource(R.string.zrtp_verify_reject))
                }
            }
        )
    }

    if (showStatsDialog && call.transportType == CallTransportType.SIP) {
        val st = liveStats
        AlertDialog(
            onDismissRequest = { showStatsDialog = false },
            icon = { Icon(Icons.Rounded.Info, contentDescription = null) },
            title = { Text(stringResource(R.string.call_stats_title)) },
            text = {
                if (st == null) {
                    Text(
                        text = stringResource(R.string.call_stats_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (st.remotePeer.isNotBlank()) {
                            CallStatRow(stringResource(R.string.call_stats_peer), st.remotePeer)
                        }
                        if (st.sipCallId.isNotBlank()) {
                            CallStatRow("Call-ID", st.sipCallId)
                        }
                        val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
                        val decimal = java.text.NumberFormat.getNumberInstance(locale).apply {
                            minimumFractionDigits = 1
                            maximumFractionDigits = 1
                        }
                        val integer = java.text.NumberFormat.getIntegerInstance(locale)
                        val percent = java.text.NumberFormat.getPercentInstance(locale).apply {
                            minimumFractionDigits = 1
                            maximumFractionDigits = 1
                        }
                        val codecText = if (st.audioSampleRateHz > 0) {
                            "${st.audioCodec} (${st.audioSampleRateHz} Hz)"
                        } else st.audioCodec
                        CallStatRow(stringResource(R.string.call_stats_audio), codecText)
                        if (st.videoCodec.isNotBlank()) {
                            CallStatRow(stringResource(R.string.call_stats_video), st.videoCodec)
                        }
                        CallStatRow(stringResource(R.string.media_encryption_label), st.encryption)
                        CallStatRow(
                            "RX",
                            stringResource(
                                R.string.call_stats_traffic,
                                decimal.format(st.downloadKbps),
                                integer.format(st.packetsRecv),
                                percent.format(st.lossRateRxPercent / 100.0)
                            )
                        )
                        CallStatRow(
                            "TX",
                            stringResource(
                                R.string.call_stats_traffic,
                                decimal.format(st.uploadKbps),
                                integer.format(st.packetsSent),
                                percent.format(st.lossRateTxPercent / 100.0)
                            )
                        )
                        if (st.discardedPackets > 0) {
                            CallStatRow(stringResource(R.string.call_stats_discarded), integer.format(st.discardedPackets))
                        }
                        CallStatRow(stringResource(R.string.call_stats_jitter), String.format(locale, "%.1f ms", st.jitterMs))
                        CallStatRow("RTT", String.format(locale, "%.1f ms", st.roundTripMs))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showStatsDialog = false }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }

    if (showAudioDialog) {
        AlertDialog(
            onDismissRequest = { showAudioDialog = false },
            title = { Text(stringResource(R.string.audio_route_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    call.availableRoutes.forEach { route ->
                        val selected = route == routeDisplay.primary
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    onSelectAudioRoute(route)
                                    showAudioDialog = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(audioRouteIcon(route), contentDescription = null)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = stringResource(route.labelRes),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                    // #56: a confirmed capture route different from playback
                    // (mixed route, e.g. headset "Bluetooth" output with the
                    // handset microphone) is reported, not hidden.
                    routeDisplay.capture?.let { captureRoute ->
                        Text(
                            text = stringResource(
                                R.string.audio_route_microphone,
                                stringResource(captureRoute.labelRes)
                            ),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showAudioDialog = false }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
}

@Composable
private fun VideoFailureBanner(failure: VideoFailure?) {
    val textRes = when (failure) {
        VideoFailure.CAMERA_NOT_WORKING -> R.string.in_call_camera_failed
        VideoFailure.VIDEO_DISPLAY_ERROR -> R.string.in_call_video_display_failed
        VideoFailure.UPGRADE_REJECTED -> R.string.sip_video_not_available
        null -> return
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("in_call_video_failure_banner")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Rounded.VideocamOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(textRes),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun CallStatusTimerText(
    callId: String,
    phase: CallPhase,
    connectedAtMs: Long,
    connectedElapsedMs: Long,
    textColor: Color? = null
) {
    var elapsedSec by remember(callId, connectedAtMs, connectedElapsedMs) { mutableLongStateOf(0L) }

    LaunchedEffect(phase, connectedAtMs, connectedElapsedMs) {
        if (connectedAtMs > 0L && (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)) {
            while (true) {
                elapsedSec = InCallLogic.elapsedSeconds(
                    System.currentTimeMillis(),
                    connectedAtMs,
                    connectedElapsedMs,
                    SystemClock.elapsedRealtime()
                )
                delay(500L)
            }
        } else {
            elapsedSec = 0L
        }
    }

    val statusLine = when {
        phase == CallPhase.ACTIVE && connectedAtMs > 0L -> InCallLogic.formatDuration(elapsedSec)
        phase == CallPhase.ON_HOLD && connectedAtMs > 0L ->
            "${stringResource(R.string.phase_on_hold)} • ${InCallLogic.formatDuration(elapsedSec)}"
        else -> stringResource(phase.labelRes)
    }
    Text(
        text = statusLine,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Medium,
        // Over video the caller forces white; otherwise hold stays an error
        // color and the live timer uses the theme primary.
        color = textColor ?: if (phase == CallPhase.ON_HOLD) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        }
    )
}

/**
 * Contrast scrim for the caller identity while the full-screen video stage is
 * shown: a rounded translucent black panel so white text stays readable over
 * any video frame. Audio calls render the content untouched, keeping the
 * theme's onSurface colors and the original layout.
 */
@Composable
private fun IdentityScrim(onVideo: Boolean, content: @Composable () -> Unit) {
    if (!onVideo) {
        content()
        return
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = VIDEO_HEADER_SCRIM_ALPHA))
            .padding(horizontal = 16.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun InCallDtmfKeypad(onDigit: (Char) -> Unit) {
    val rows = InCallLogic.DTMF_ROWS
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    row.forEach { ch ->
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .clickable { onDigit(ch) }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = ch.toString(),
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallStatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                textDirection = TextDirection.Ltr
            ),
            textAlign = TextAlign.End,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun audioRouteIcon(route: AudioRoute): ImageVector = when (route) {
    AudioRoute.EARPIECE -> Icons.Rounded.PhoneInTalk
    AudioRoute.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    AudioRoute.BLUETOOTH -> Icons.Rounded.BluetoothAudio
    AudioRoute.WIRED_HEADSET -> Icons.Rounded.HeadsetMic
}

/**
 * Icon-only caller-source badge (issue #37): person for a saved contact, the
 * SIM/signal mark for a caller-supplied network name, dialpad for a number.
 * No visible text label; the call site carries a localized contentDescription
 * so TalkBack announces the provenance distinction.
 */
private fun callerSourceBadgeIcon(badge: CallerSourceBadge): ImageVector = when (badge) {
    CallerSourceBadge.CONTACT -> Icons.Rounded.Person
    CallerSourceBadge.NETWORK -> Icons.Rounded.SimCard
    CallerSourceBadge.NUMBER -> Icons.Rounded.Dialpad
}
