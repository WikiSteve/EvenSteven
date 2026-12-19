package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import java.util.Locale

/**
 * Pure in-call UI predicates and helpers extracted from InCallActivity.
 *
 * No Android or Compose dependencies: Compose state (remember/LaunchedEffect) and
 * platform calls (WakeLock, coordinator) stay in the activity and wire these results.
 * Semantics mirror the original inline expressions exactly, including quirks noted
 * per-function. Primitive-argument overloads are the core API; UnifiedCallInfo
 * overloads are thin delegations for convenient wiring.
 *
 * [InCallLogic] at the end of this file is a facade over these top-level functions
 * matching the call-site shapes already used in InCallActivity/InCallScreen
 * (see its KDoc for the two deliberate differences).
 */

/** Phases during which the proximity lock may engage (original LaunchedEffect set). */
val PROXIMITY_LOCK_PHASES: Set<CallPhase> = setOf(
    CallPhase.DIALING,
    CallPhase.RINGING,
    CallPhase.INCOMING,
    CallPhase.CONNECTING,
    CallPhase.ACTIVE,
    CallPhase.ON_HOLD
)

/** Phases where the avatar pulsing ring animates (original inline set). */
val PULSING_PHASES: Set<CallPhase> = setOf(
    CallPhase.DIALING,
    CallPhase.RINGING,
    CallPhase.INCOMING,
    CallPhase.CONNECTING
)

// ---------------------------------------------------------------------------
// Proximity lock
// ---------------------------------------------------------------------------

/**
 * Smart proximity lock: earpiece route only, live phase only (see
 * [PROXIMITY_LOCK_PHASES]), and never while the video call flag is set or the
 * DTMF keypad is open. A null phase/route never locks.
 */
fun shouldLockProximity(
    phase: CallPhase?,
    audioRoute: AudioRoute?,
    isVideoCall: Boolean,
    showKeypad: Boolean
): Boolean =
    !showKeypad &&
        !isVideoCall &&
        audioRoute == AudioRoute.EARPIECE &&
        phase in PROXIMITY_LOCK_PHASES

/** Null call never locks; otherwise delegates to the primitive predicate. */
fun shouldLockProximity(call: UnifiedCallInfo?, showKeypad: Boolean): Boolean =
    call != null &&
        shouldLockProximity(call.phase, call.audioRoute, call.isVideoCall, showKeypad)

// ---------------------------------------------------------------------------
// Video stage
// ---------------------------------------------------------------------------

/**
 * Full-screen remote video stage: SIP only, never during the incoming phase, and
 * only when local or remote video is enabled. A null transport/phase never shows.
 */
fun shouldShowVideoStage(
    transportType: CallTransportType?,
    phase: CallPhase?,
    localVideoEnabled: Boolean,
    remoteVideoEnabled: Boolean
): Boolean =
    transportType == CallTransportType.SIP &&
        phase != null &&
        phase != CallPhase.INCOMING &&
        (localVideoEnabled || remoteVideoEnabled)

/** Null call never shows the stage; otherwise delegates to the primitive predicate. */
fun shouldShowVideoStage(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowVideoStage(
            call.transportType,
            call.phase,
            call.localVideoEnabled,
            call.remoteVideoEnabled
        )

/** Local PiP preview: shown only on a live video stage with local video on. */
fun shouldShowLocalVideoPip(showVideoStage: Boolean, localVideoEnabled: Boolean): Boolean =
    showVideoStage && localVideoEnabled

/**
 * #631: the full-screen REMOTE video surface may only render while remote
 * video is actually negotiated AND the call is not held. On hold the remote
 * side is sendonly/inactive, so no new frames arrive and the surface would
 * keep showing the frozen last frame - a privacy leak of the last picture.
 * The placeholder (avatar/name + video-off label) is shown instead; the
 * surface returns with the next decoded frames once video is back.
 * Derived from negotiated state (params video enabled + direction), never
 * from frame-arrival timeouts.
 */
fun shouldShowRemoteVideoStage(
    showVideoStage: Boolean,
    remoteVideoEnabled: Boolean,
    held: Boolean
): Boolean = showVideoStage && remoteVideoEnabled && !held

/** Null call never shows the PiP; otherwise stage predicate plus local video flag. */
fun shouldShowLocalVideoPip(call: UnifiedCallInfo?): Boolean =
    call != null && shouldShowVideoStage(call) && call.localVideoEnabled

// ---------------------------------------------------------------------------
// Avatar
// ---------------------------------------------------------------------------

/** True when the avatar pulsing ring animates for [phase]; null never pulses. */
fun isPulsing(phase: CallPhase?): Boolean = phase in PULSING_PHASES

/** Null call never pulses; otherwise delegates to the primitive predicate. */
fun isPulsing(call: UnifiedCallInfo?): Boolean =
    call != null && isPulsing(call.phase)

/**
 * Whether [remoteName] must not yield a letter initial: blank after trimming,
 * a SIP/SIPS URI, anything containing '@', or a label with no letter at all
 * (e.g. a bare number). Exact original avatar logic.
 */
fun looksLikeSipUriOrNumber(remoteName: String?): Boolean {
    val displayLabel = remoteName?.trim().orEmpty()
    return displayLabel.isBlank() ||
        displayLabel.startsWith("sip:", ignoreCase = true) ||
        displayLabel.startsWith("sips:", ignoreCase = true) ||
        displayLabel.contains('@') ||
        displayLabel.none { it.isLetter() }
}

/**
 * First letter of the trimmed [remoteName], uppercased, or null when
 * [looksLikeSipUriOrNumber] (caller then falls back to a person icon).
 * Note the original uses remoteName only, never the remote number.
 */
fun avatarInitial(remoteName: String?): String? =
    if (looksLikeSipUriOrNumber(remoteName)) {
        null
    } else {
        remoteName?.trim()?.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString()
    }

/** Avatar initial for a call (its remoteName); null call yields null. */
fun avatarInitialForCall(call: UnifiedCallInfo?): String? =
    call?.let { avatarInitial(it.remoteName) }

// ---------------------------------------------------------------------------
// Caller source label (issue #37 A3, staged)
// ---------------------------------------------------------------------------

/**
 * Whether a caller-name source label may be shown for a call (issue #37 A3).
 *
 * STAGED ONLY: no UI calls this yet, and it changes no behaviour. A later
 * wiring change consumes it (in-call first; see the A3 audit) by passing
 * [presentationAllowsName] as `showName` from
 * `presentationAllowsIdentity(...)` in model/CallerPresentation.kt (issue
 * #29) — the single policy place. Do not re-derive it from the resolved
 * name/number text and do not substitute `showNumber` or `allowLookup`: a
 * RESTRICTED/PAYPHONE *name* presentation hides the label even when the
 * number may show (and vice versa), so only `showName` matches the name
 * whose provenance the label describes.
 *
 * Visible only for sources with a meaningful, human-checkable provenance:
 * [CallerNameSource.CONTACT] (saved contact), [CallerNameSource.NETWORK]
 * (caller-supplied CNAP, explicitly not verified) and
 * [CallerNameSource.SIP_FROM] (SIP From display name). Every other source
 * is hidden even when the name may show:
 * [CallerNameSource.SYSTEM_CACHED] (recents cache; Android does not expose
 * its provenance), [CallerNameSource.NUMBER] (the label would merely repeat
 * the number), [CallerNameSource.CONFERENCE] (synthetic conference label)
 * and [CallerNameSource.UNKNOWN] (including the both-fields-gated collapse).
 * When [presentationAllowsName] is false the result is false for every
 * source — fail closed even if an upstream path populated a source without
 * gating it. Future [CallerNameSource] values are likewise hidden until
 * deliberately added here.
 *
 * Personal labels from A2 are not a [CallerNameSource] and are deliberately
 * not handled here; whether a personal label replaces or annotates the
 * source label is a maintainer decision for that work, not for this staging.
 */
fun callerSourceLabelVisible(source: CallerNameSource, presentationAllowsName: Boolean): Boolean =
    presentationAllowsName &&
        (source == CallerNameSource.CONTACT ||
            source == CallerNameSource.NETWORK ||
            source == CallerNameSource.SIP_FROM)

/** Null call never shows a source label; otherwise delegates to the primitive predicate. */
fun callerSourceLabelVisible(call: UnifiedCallInfo?, presentationAllowsName: Boolean): Boolean =
    call != null && callerSourceLabelVisible(call.nameSource, presentationAllowsName)

/**
 * Icon-only caller-source badge for the live in-call summary (issue #37 badge
 * slice). [NUMBER] stands for a dialed-number/hash identity, not a name.
 */
enum class CallerSourceBadge { CONTACT, NETWORK, NUMBER }

/**
 * Badge for the source of [call]'s displayed name, or null when none may show.
 *
 * Gated by [callerSourceLabelVisible] exactly: a null call, a disallowed name
 * presentation, or any source that predicate hides yields null. Mapping:
 * [CallerNameSource.CONTACT] -> [CallerSourceBadge.CONTACT],
 * [CallerNameSource.NETWORK] -> [CallerSourceBadge.NETWORK],
 * [CallerNameSource.NUMBER] -> [CallerSourceBadge.NUMBER]; UNKNOWN, CONFERENCE
 * and every other source map to null. Note [callerSourceLabelVisible]
 * currently hides NUMBER (a text label would merely repeat the number), so a
 * NUMBER source renders no badge today; keeping the mapping here makes the
 * badge follow the label policy automatically if that policy changes.
 * NETWORK is caller-supplied (CNAP) and must never be presented as a
 * verified contact: it gets its own badge and icon.
 */
fun callerSourceBadge(call: UnifiedCallInfo?, presentationAllowsName: Boolean): CallerSourceBadge? {
    if (call == null || !callerSourceLabelVisible(call, presentationAllowsName)) return null
    return when (call.nameSource) {
        CallerNameSource.CONTACT -> CallerSourceBadge.CONTACT
        CallerNameSource.NETWORK -> CallerSourceBadge.NETWORK
        CallerNameSource.NUMBER -> CallerSourceBadge.NUMBER
        CallerNameSource.UNKNOWN,
        CallerNameSource.CONFERENCE -> null
        // SIP_FROM, SYSTEM_CACHED and future values: fail closed until
        // deliberately classified here.
        else -> null
    }
}

/**
 * Whether [info]'s caller-name presentation allows the name to show
 * (issue #29/#30), carried on [UnifiedCallInfo.callerNameAllowsName] from
 * `presentationAllowsIdentity(...).showName`. Fail-closed: a null call
 * never allows the name. Callers pass this as `presentationAllowsName` to
 * the badge/label predicates and the photo decode, instead of deriving it
 * from the displayed name/number text.
 */
fun callerNameAllowsNameFor(info: UnifiedCallInfo?): Boolean =
    info?.callerNameAllowsName ?: false

// ---------------------------------------------------------------------------
// Audio route
// ---------------------------------------------------------------------------

/**
 * Two-route cycle from the original tile click: SPEAKER goes to EARPIECE and
 * every other current route (EARPIECE, BLUETOOTH, WIRED_HEADSET) goes to SPEAKER.
 */
fun nextAudioRoute(current: AudioRoute): AudioRoute =
    if (current == AudioRoute.SPEAKER) AudioRoute.EARPIECE else AudioRoute.SPEAKER

/** More than two available routes need the picker dialog instead of cycling. */
fun needsAudioRouteDialog(availableRoutes: Collection<AudioRoute>): Boolean =
    availableRoutes.size > 2

/** Count form of [needsAudioRouteDialog]. */
fun needsAudioRouteDialog(availableRouteCount: Int): Boolean =
    availableRouteCount > 2

/**
 * What the in-call UI may show for the audio route (issue #56 slice B).
 * [primary] is the playback route to display, [capture] the microphone route
 * only when it differs from [primary], and [mismatch] when a confirmed value
 * contradicts the request.
 */
data class ReportedRouteDisplay(
    val primary: AudioRoute,
    val capture: AudioRoute?,
    val mismatch: Boolean
)

/**
 * Pure display selection over an engine route report (issue #56).
 *
 * A confirmed playback route wins over the [requested] one; without one the
 * requested route is shown and, with neither, [legacyFallback] (the legacy
 * [UnifiedCallInfo.audioRoute] field). The capture route is surfaced only when
 * confirmed and different from [primary] (e.g. headset output with the handset
 * microphone). [mismatch] is true when any confirmed value is present and
 * differs from [requested] — a null request cannot match a confirmation. With
 * both confirmed values null nothing is confirmed, so the request/fallback is
 * shown without a mismatch.
 */
fun reportedRouteDisplay(
    requested: AudioRoute?,
    confirmedPlayback: AudioRoute?,
    confirmedCapture: AudioRoute?,
    legacyFallback: AudioRoute
): ReportedRouteDisplay {
    if (confirmedPlayback == null && confirmedCapture == null) {
        return ReportedRouteDisplay(
            primary = requested ?: legacyFallback,
            capture = null,
            mismatch = false
        )
    }
    val primary = confirmedPlayback ?: requested ?: legacyFallback
    return ReportedRouteDisplay(
        primary = primary,
        capture = confirmedCapture?.takeIf { it != primary },
        mismatch = (confirmedPlayback != null && confirmedPlayback != requested) ||
            (confirmedCapture != null && confirmedCapture != requested)
    )
}

// ---------------------------------------------------------------------------
// Call timer
// ---------------------------------------------------------------------------

/** Original timer refresh interval used by the LaunchedEffect delay. */
const val CALL_TIMER_TICK_MS: Long = 500L

/** The elapsed timer ticks only for ACTIVE/ON_HOLD with a positive connect time. */
fun shouldTickCallTimer(phase: CallPhase?, connectedAtMs: Long): Boolean =
    connectedAtMs > 0L && (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)

/**
 * Elapsed whole seconds since [connectedAtMs], coerced to be non-negative.
 * A non-positive connect time yields 0. Callers gate the phase themselves or
 * use the phase-aware overload.
 */
fun elapsedSeconds(connectedAtMs: Long, nowMs: Long): Long {
    if (connectedAtMs <= 0L) return 0L
    return ((nowMs - connectedAtMs) / 1000L).coerceAtLeast(0L)
}

/** Phase-aware elapsed seconds: 0 unless [shouldTickCallTimer] holds. */
fun elapsedSeconds(phase: CallPhase?, connectedAtMs: Long, nowMs: Long): Long =
    if (shouldTickCallTimer(phase, connectedAtMs)) {
        elapsedSeconds(connectedAtMs, nowMs)
    } else {
        0L
    }

/**
 * Original duration format: "%d:%02d:%02d" once hours are positive,
 * otherwise "%02d:%02d", always Locale.US. Arithmetic is preserved exactly
 * (e.g. negative input is not normalized; elapsedSeconds already coerces).
 */
fun formatDuration(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val rem = totalSeconds % 60
    return if (hrs > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hrs, mins, rem)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, rem)
    }
}

// ---------------------------------------------------------------------------
// Incoming-call controls / banners
// ---------------------------------------------------------------------------

/** Incoming phase swaps the control deck for the answer/decline controls. */
fun isIncomingControlsVisible(phase: CallPhase?): Boolean =
    phase == CallPhase.INCOMING

/** Secondary/held-call banner is shown exactly when a secondary call exists. */
fun showsSecondaryBanner(secondary: SecondaryCallInfo?): Boolean =
    secondary != null

/**
 * "Answer with video" button on the incoming screen: SIP, INCOMING phase and a
 * remote video offer. (The original evaluated this inside the INCOMING branch.)
 */
fun shouldShowAnswerWithVideo(
    transportType: CallTransportType?,
    phase: CallPhase?,
    incomingVideoOffer: Boolean
): Boolean =
    phase == CallPhase.INCOMING &&
        transportType == CallTransportType.SIP &&
        incomingVideoOffer

/** Null call never shows the button; otherwise delegates to the primitive predicate. */
fun shouldShowAnswerWithVideo(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowAnswerWithVideo(call.transportType, call.phase, call.incomingVideoOffer)

/** Video-upgrade banner during an active SIP audio call with a remote offer. */
fun shouldShowIncomingVideoUpgradeBanner(
    transportType: CallTransportType?,
    phase: CallPhase?,
    incomingVideoOffer: Boolean
): Boolean =
    transportType == CallTransportType.SIP &&
        phase == CallPhase.ACTIVE &&
        incomingVideoOffer

/** Null call never shows the banner; otherwise delegates to the primitive predicate. */
fun shouldShowIncomingVideoUpgradeBanner(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowIncomingVideoUpgradeBanner(
            call.transportType,
            call.phase,
            call.incomingVideoOffer
        )

/**
 * Issue #60 S1 recording-tile eligibility, staged default-off and unconsumed
 * by any UI in this change: SIP, ACTIVE, non-conference, per-call consent
 * given, engine supports recording, and RECORD_AUDIO granted. Mirrors the
 * SipCallTransitions predicate inputs without any UI state.
 */
fun recordingTileEnabled(
    transportType: CallTransportType?,
    phase: CallPhase?,
    isConference: Boolean,
    consentGiven: Boolean,
    engineSupports: Boolean,
    recordAudioGranted: Boolean
): Boolean =
    transportType == CallTransportType.SIP &&
        phase == CallPhase.ACTIVE &&
        !isConference &&
        consentGiven &&
        engineSupports &&
        recordAudioGranted

/** Null call never enables the tile; otherwise delegates to the primitive predicate. */
fun recordingTileEnabled(
    call: UnifiedCallInfo?,
    consentGiven: Boolean,
    engineSupports: Boolean,
    recordAudioGranted: Boolean
): Boolean =
    call != null &&
        recordingTileEnabled(
            call.transportType,
            call.phase,
            call.isConference,
            consentGiven,
            engineSupports,
            recordAudioGranted
        )

// ---------------------------------------------------------------------------
// DTMF keypad gating (issue #29/#30)
// ---------------------------------------------------------------------------

/**
 * DTMF entry gate: only an ACTIVE call can take digits. Mirrors the
 * transport-side enforcement exactly (cellular requires `STATE_ACTIVE`,
 * SIP requires an active snapshot), so the keypad is enabled only while
 * every visible key can actually send. A null phase never enables.
 */
fun canSendDtmf(phase: CallPhase?): Boolean = phase == CallPhase.ACTIVE

/** Null call never sends DTMF; otherwise delegates to the primitive predicate. */
fun canSendDtmf(call: UnifiedCallInfo?): Boolean =
    call != null && canSendDtmf(call.phase)

/**
 * Effective keypad visibility: the requested [showKeypad] honoured only
 * while the call can send DTMF. A keypad left open (or restored after
 * recreation) across a phase exit — hold, disconnecting, call swap —
 * hides instead of showing dead keys.
 */
fun keypadVisible(showKeypad: Boolean, phase: CallPhase?): Boolean =
    showKeypad && canSendDtmf(phase)

// ---------------------------------------------------------------------------
// Conference participant summary (issue #59)
// ---------------------------------------------------------------------------

/** Live-leg summary for the in-call conference badge. */
data class ConferenceParticipantSummary(val liveCount: Int)

/**
 * Pure conference badge decision: null unless the call is a conference with at
 * least one leg snapshot; otherwise counts legs that have not ended. An
 * all-ended leg list still yields a summary (with liveCount 0), while an empty
 * leg list yields null so non-conference calls and leg-less calls render nothing.
 */
fun conferenceParticipantSummary(call: UnifiedCallInfo?): ConferenceParticipantSummary? {
    if (call == null || !call.isConference || call.conferenceLegs.isEmpty()) return null
    return ConferenceParticipantSummary(liveCount = call.conferenceLegs.count { !it.ended })
}

/** One conference participant row: stable leg id, resolved label (null = unknown), end eligibility. */
data class ConferenceParticipantControl(val callId: String, val label: String?, val canEnd: Boolean)

/**
 * Pure participant-control rows for a conference snapshot (issue #59):
 * one per leg, in snapshot order. Labels prefer the leg's resolved display
 * name (primary snapshot for the primary leg, secondary snapshot for the
 * secondary leg), then its remote number, else null (UI shows the localized
 * unknown label). Ended legs render disabled so their end state stays visible.
 */
fun conferenceParticipantControls(
    call: UnifiedCallInfo?,
    secondary: SecondaryCallInfo?
): List<ConferenceParticipantControl> {
    if (call == null || !call.isConference || call.conferenceLegs.isEmpty()) return emptyList()
    return call.conferenceLegs.map { leg ->
        val label = when {
            leg.callId == call.callId -> call.remoteName.ifBlank { call.remoteNumber }
            secondary != null && leg.callId == secondary.callId ->
                secondary.remoteName.ifBlank { secondary.remoteNumber }
            else -> ""
        }.ifBlank { null }
        ConferenceParticipantControl(callId = leg.callId, label = label, canEnd = !leg.ended)
    }
}

// ---------------------------------------------------------------------------
// Stale-call guard
// ---------------------------------------------------------------------------

/**
 * Id-only identity check: a captured id matches only a current id that is
 * non-blank and exactly equal.
 */
fun callIdMatches(capturedCallId: String?, currentCallId: String?): Boolean =
    !capturedCallId.isNullOrBlank() && capturedCallId == currentCallId

/**
 * Strict captured-call identity: captured id non-blank and equal, and transports
 * exactly equal (null equals only null — use [callIdMatches] for an id-only
 * wildcard-transport check). Blank/stale captures never match.
 */
fun callIdentityMatches(
    capturedCallId: String?,
    capturedTransport: CallTransportType?,
    currentCallId: String?,
    currentTransport: CallTransportType?
): Boolean =
    callIdMatches(capturedCallId, currentCallId) && capturedTransport == currentTransport

/** Runs [action] and returns its result only when the captured call is still current. */
fun <T> runIfCallMatches(
    capturedCallId: String?,
    capturedTransport: CallTransportType?,
    currentCallId: String?,
    currentTransport: CallTransportType?,
    action: () -> T
): T? =
    if (callIdentityMatches(capturedCallId, capturedTransport, currentCallId, currentTransport)) {
        action()
    } else {
        null
    }

/**
 * Guard bound to the call captured when an action (e.g. a delayed camera-permission
 * continuation) was created. [guard]/[runIfMatches] fire only while that exact call
 * is still current, so a replaced call can never receive a stale action.
 */
class StaleCallGuard(
    val capturedCallId: String?,
    val capturedTransport: CallTransportType?
) {
    constructor(call: UnifiedCallInfo?) : this(call?.callId, call?.transportType)

    fun matches(currentCallId: String?, currentTransport: CallTransportType?): Boolean =
        callIdentityMatches(capturedCallId, capturedTransport, currentCallId, currentTransport)

    fun matches(current: UnifiedCallInfo?): Boolean =
        current != null && matches(current.callId, current.transportType)

    fun matchesCallId(currentCallId: String?): Boolean =
        callIdMatches(capturedCallId, currentCallId)

    /** Invokes [action] only on a match; returns whether it fired. */
    fun guard(currentCallId: String?, currentTransport: CallTransportType?, action: () -> Unit): Boolean {
        if (!matches(currentCallId, currentTransport)) return false
        action()
        return true
    }

    /** Invokes [action] only when [current] is the captured call; returns whether it fired. */
    fun guard(current: UnifiedCallInfo?, action: () -> Unit): Boolean =
        guard(current?.callId, current?.transportType, action)

    /** Returns [action]'s result on a match, otherwise null without invoking it. */
    fun <T> runIfMatches(
        currentCallId: String?,
        currentTransport: CallTransportType?,
        action: () -> T
    ): T? =
        if (matches(currentCallId, currentTransport)) action() else null

    /** Returns [action]'s result when [current] is the captured call, otherwise null. */
    fun <T> runIfMatches(current: UnifiedCallInfo?, action: () -> T): T? =
        if (matches(current)) action() else null
}

// ---------------------------------------------------------------------------
// InCallLogic facade (call-site shapes used by InCallActivity/InCallScreen)
// ---------------------------------------------------------------------------

/**
 * Facade matching the lead spec / InCallLogic.* call sites in the UI layer.
 * Members delegate to the canonical top-level functions above, with two
 * deliberate differences:
 * - [elapsedSeconds] here takes (nowMs, connectedAtMs); the top-level takes
 *   (connectedAtMs, nowMs). Both delegate to the same gated arithmetic.
 * - [isCurrentCall] treats a null transport on either side as a wildcard
 *   (id match suffices), unlike strict [callIdentityMatches] where null
 *   equals only null. Use [callIdMatches] for an explicit id-only check.
 */
object InCallLogic {

    /** Keypad rows, exactly as originally laid out (see InCallKeypadState). */
    val DTMF_ROWS: List<List<Char>> = DTMF_KEYPAD_ROWS

    /** All DTMF keys in row-major order: 1..9, *, 0, #. */
    val DTMF_KEYS: List<Char> = DTMF_KEYPAD_ROWS.flatten()

    /** True only for characters the in-call keypad can produce: 0-9, * and #. */
    fun isValidDtmf(ch: Char): Boolean = isValidDtmfDigit(ch)

    /** Delegates to the top-level [canSendDtmf] (issue #29/#30 keypad gate). */
    fun canSendDtmf(phase: CallPhase?): Boolean =
        org.evensteven.phone.ui.incall.canSendDtmf(phase)

    /** Null call never sends DTMF; delegates to the top-level overload. */
    fun canSendDtmf(call: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.canSendDtmf(call)

    /** Delegates to the top-level [keypadVisible]. */
    fun keypadVisible(showKeypad: Boolean, phase: CallPhase?): Boolean =
        org.evensteven.phone.ui.incall.keypadVisible(showKeypad, phase)

    /** Alias for [isValidDtmf] (test-peer proposed name). */
    fun isValidDtmfChar(ch: Char): Boolean = isValidDtmf(ch)

    /** Delegates to the top-level [shouldLockProximity]. */
    fun shouldLockProximity(
        phase: CallPhase?,
        audioRoute: AudioRoute?,
        isVideoCall: Boolean,
        showKeypad: Boolean
    ): Boolean =
        org.evensteven.phone.ui.incall.shouldLockProximity(
            phase = phase,
            audioRoute = audioRoute,
            isVideoCall = isVideoCall,
            showKeypad = showKeypad
        )

    /** Delegates to the top-level [shouldShowVideoStage]. */
    fun showVideoStage(
        transport: CallTransportType,
        phase: CallPhase,
        localVideo: Boolean,
        remoteVideo: Boolean
    ): Boolean =
        shouldShowVideoStage(
            transportType = transport,
            phase = phase,
            localVideoEnabled = localVideo,
            remoteVideoEnabled = remoteVideo
        )

    /** Null call never shows the stage; delegates to the top-level [shouldShowVideoStage]. */
    fun showVideoStage(call: UnifiedCallInfo?): Boolean =
        call != null && shouldShowVideoStage(call)

    /** Alias for [showVideoStage] with nullable inputs (test-peer proposed name). */
    fun showsVideoStage(
        transport: CallTransportType?,
        phase: CallPhase?,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean
    ): Boolean =
        shouldShowVideoStage(
            transportType = transport,
            phase = phase,
            localVideoEnabled = localVideoEnabled,
            remoteVideoEnabled = remoteVideoEnabled
        )

    /** Secondary/held-call banner is shown exactly when a secondary call exists. */
    fun showsSecondaryBanner(secondary: SecondaryCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.showsSecondaryBanner(secondary)

    /** Delegates to the top-level [isPulsing]. */
    fun isPulsingPhase(phase: CallPhase): Boolean = isPulsing(phase)

    /** Delegates to the top-level [avatarInitial]. */
    fun avatarInitial(remoteName: String?): String? =
        org.evensteven.phone.ui.incall.avatarInitial(remoteName)

    /** Delegates to the top-level [callerSourceBadge] (issue #37 icon-only badge). */
    fun callerSourceBadge(
        call: UnifiedCallInfo?,
        presentationAllowsName: Boolean
    ): CallerSourceBadge? =
        org.evensteven.phone.ui.incall.callerSourceBadge(call, presentationAllowsName)

    /** Delegates to the top-level [callerNameAllowsNameFor] (issue #29/#30). */
    fun callerNameAllowsNameFor(info: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.callerNameAllowsNameFor(info)

    /** Delegates to the top-level [nextAudioRoute]. */
    fun nextAudioRoute(current: AudioRoute): AudioRoute =
        org.evensteven.phone.ui.incall.nextAudioRoute(current)

    /** Delegates to the top-level [needsAudioRouteDialog] count form. */
    fun needsAudioRouteDialog(routeCount: Int): Boolean =
        org.evensteven.phone.ui.incall.needsAudioRouteDialog(routeCount)

    /** Delegates to the top-level [reportedRouteDisplay] (issue #56 slice B). */
    fun reportedRouteDisplay(
        requested: AudioRoute?,
        confirmedPlayback: AudioRoute?,
        confirmedCapture: AudioRoute?,
        legacyFallback: AudioRoute
    ): ReportedRouteDisplay =
        org.evensteven.phone.ui.incall.reportedRouteDisplay(
            requested = requested,
            confirmedPlayback = confirmedPlayback,
            confirmedCapture = confirmedCapture,
            legacyFallback = legacyFallback
        )

    /** Alias for [needsAudioRouteDialog] (test-peer proposed name): count form. */
    fun shouldShowAudioRouteDialog(availableRouteCount: Int): Boolean =
        needsAudioRouteDialog(availableRouteCount)

    /** Alias for [needsAudioRouteDialog]: collection form. */
    fun shouldShowAudioRouteDialog(availableRoutes: Collection<AudioRoute>): Boolean =
        availableRoutes.size > 2

    /**
     * Elapsed seconds with (nowMs, connectedAtMs) argument order; delegates to
     * the canonical gated top-level form (connectedAtMs <= 0 yields 0, the
     * difference is coerced >= 0). The timer composable additionally gates
     * ticking on ACTIVE/ON_HOLD via shouldTickCallTimer.
     */
    fun elapsedSeconds(nowMs: Long, connectedAtMs: Long): Long =
        org.evensteven.phone.ui.incall.elapsedSeconds(
            connectedAtMs = connectedAtMs,
            nowMs = nowMs
        )

    /**
     * Delegates to the canonical top-level [formatDuration], preserving the
     * original arithmetic exactly (negative input is not normalized; the
     * elapsedSeconds path already coerces, so the UI timer never reaches it).
     */
    fun formatDuration(sec: Long): String =
        org.evensteven.phone.ui.incall.formatDuration(sec)

    /**
     * Wildcard-transport stale-call check: expected id must be non-blank and
     * exactly equal to the actual id; transports must agree only when both
     * sides know them (null on either side matches on id alone).
     */
    fun isCurrentCall(
        expectedId: String?,
        expectedTransport: CallTransportType?,
        actualId: String?,
        actualTransport: CallTransportType?
    ): Boolean {
        if (expectedId.isNullOrBlank()) return false
        if (expectedId != actualId) return false
        return expectedTransport == null ||
            actualTransport == null ||
            expectedTransport == actualTransport
    }

    /**
     * Stale-guarded DTMF restore for recreation: the snapshot's typed digits
     * (sanitized) only when its call id exactly equals [currentCallId];
     * a replaced call, blank/missing current id, or null snapshot yields "".
     */
    fun restoreSnapshot(snapshot: InCallSnapshot?, currentCallId: String?): String {
        if (snapshot == null || snapshot.callId != currentCallId) return ""
        return sanitizeDtmfDigits(snapshot.dtmfTyped)
    }
}
