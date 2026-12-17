package org.evensteven.phone.service

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.RecordState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo

/** Pure SIP call-state transitions extracted from the coordinator's VoIP listener. */
object SipCallTransitions {

    data class RingingResult(val info: UnifiedCallInfo?, val stopRingback: Boolean)

    /**
     * Null/mismatched call returns the current info without stopping ringback
     * (the original returns early before stopping it); a match may move DIALING to RINGING.
     */
    fun ringing(current: UnifiedCallInfo?, callKey: String?, earlyMedia: Boolean): RingingResult {
        if (current == null || current.callId != callKey) return RingingResult(current, false)
        val info = if (current.phase == CallPhase.DIALING) current.copy(phase = CallPhase.RINGING) else current
        return RingingResult(info, earlyMedia)
    }

    data class EndedLog(val direction: CallDirection, val durationSec: Long, val isMissed: Boolean)

    fun classifyEnded(info: UnifiedCallInfo, nowMs: Long): EndedLog {
        val durationSec = if (info.connectedAtMs > 0L) {
            ((nowMs - info.connectedAtMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val direction = when {
            info.isIncoming && info.connectedAtMs == 0L -> CallDirection.MISSED
            info.isIncoming -> CallDirection.INCOMING
            else -> CallDirection.OUTGOING
        }
        return EndedLog(direction, durationSec, direction == CallDirection.MISSED)
    }

    fun connected(
        current: UnifiedCallInfo?,
        callKey: String?,
        codecName: String,
        nowMs: Long,
        audioRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callKey) return null
        return current.copy(
            // Pending keeps the confirmed phase; a connect event is not hold confirmation.
            phase = when {
                current.holdPending -> current.phase
                current.localHold == LocalHoldState.HELD || current.remoteHold -> CallPhase.ON_HOLD
                else -> CallPhase.ACTIVE
            },
            connectedAtMs = current.connectedAtMs.takeIf { it > 0L } ?: nowMs,
            detailBadge = codecName,
            audioRoute = audioRoute,
            availableRoutes = availableRoutes
        )
    }

    /**
     * Remote hold only writes the remote source ([UnifiedCallInfo.remoteHold]) and
     * derives the phase from both sources. It never confirms or clears a local hold
     * request: a remote unhold must not resume a locally held call.
     */
    fun remoteHold(current: UnifiedCallInfo?, callKey: String?, onHold: Boolean): UnifiedCallInfo? {
        if (current == null) return null
        if (current.callId != callKey) return current
        return when (current.phase) {
            CallPhase.ACTIVE, CallPhase.ON_HOLD -> current.copy(
                remoteHold = onHold,
                // A pending local request keeps its confirmed phase until it resolves.
                phase = when {
                    current.holdPending -> current.phase
                    // UNCERTAIN may hide an accepted pause: never show it ACTIVE.
                    current.localHold == LocalHoldState.HELD ||
                        current.localHold == LocalHoldState.UNCERTAIN ||
                        onHold -> CallPhase.ON_HOLD
                    else -> CallPhase.ACTIVE
                }
            )
            // Remember early remote state until connected() confirms the call.
            CallPhase.INCOMING, CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING ->
                current.copy(remoteHold = onHold)
            CallPhase.IDLE, CallPhase.DISCONNECTING, CallPhase.ENDED -> current
        }
    }

    fun encryption(
        current: UnifiedCallInfo?,
        callKey: String?,
        enc: SipMediaEncryption,
        verified: Boolean,
        sas: String
    ): UnifiedCallInfo? {
        if (current == null) return null
        if (current.callId != callKey) return current
        return current.copy(
            mediaEncryption = enc,
            encryptionVerified = verified,
            zrtpSasToken = sas
        )
    }

    fun answer(current: UnifiedCallInfo?, callId: String?, canVideo: Boolean): UnifiedCallInfo? {
        if (current == null || current.callId != callId || current.phase != CallPhase.INCOMING) return null
        return current.copy(
            phase = CallPhase.CONNECTING,
            isVideoCall = canVideo,
            localVideoEnabled = canVideo,
            incomingVideoOffer = false
        )
    }

    fun toggleMute(current: UnifiedCallInfo?): UnifiedCallInfo? {
        val info = current ?: return null
        return info.copy(isMuted = !info.isMuted)
    }

    /**
     * Authorizes a local hold/resume and writes the pending display state.
     * A non-null result authorizes the engine request; nothing is published as
     * held/resumed until [confirmedLocalHold] runs on a matching confirmation.
     */
    fun hold(current: UnifiedCallInfo?, callId: String?, hold: Boolean): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        if (current.phase != CallPhase.ACTIVE && current.phase != CallPhase.ON_HOLD) return null
        // isOnHold stays at the confirmed baseline for both directions: see UnifiedCallInfo.
        return when {
            hold && current.canHold -> current.copy(localHold = LocalHoldState.PENDING_HOLD)
            !hold && current.canResume -> current.copy(localHold = LocalHoldState.PENDING_RESUME)
            else -> null
        }
    }

    /** Publishes a confirmed local hold/resume. Remote hold is preserved. */
    fun confirmedLocalHold(
        current: UnifiedCallInfo?,
        callId: String?,
        hold: Boolean
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(
            localHold = if (hold) LocalHoldState.HELD else LocalHoldState.IDLE,
            phase = if (hold || current.remoteHold) CallPhase.ON_HOLD else CallPhase.ACTIVE
        )
    }

    /**
     * Restores the last-confirmed local snapshot after an unconfirmed request.
     * Remote hold keeps its current value: expiry rolls back local only.
     */
    fun restoreHoldBaseline(current: UnifiedCallInfo?, baseline: HoldBaseline): UnifiedCallInfo? {
        if (current == null) return null
        val local = if (baseline.localHold) LocalHoldState.HELD else LocalHoldState.IDLE
        return current.copy(
            localHold = local,
            phase = if (local == LocalHoldState.HELD || current.remoteHold) {
                CallPhase.ON_HOLD
            } else {
                CallPhase.ACTIVE
            }
        )
    }

    /**
     * An engine accepted a local hold/resume but never confirmed it before the
     * pending request expired. The engine may already be in the accepted
     * direction, so the pre-request baseline is no longer safe to claim: an
     * accepted pause stays displayed as held and an accepted resume keeps the
     * last confirmed display. Remote hold is preserved untouched. A later
     * matching signal resolves it through [confirmedLocalHold].
     */
    fun holdUncertain(
        current: UnifiedCallInfo?,
        callId: String?,
        lastIssued: Boolean
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(
            localHold = LocalHoldState.UNCERTAIN,
            phase = if (lastIssued) CallPhase.ON_HOLD else current.phase
        )
    }

    fun conferenceMerged(
        current: UnifiedCallInfo?,
        callId: String?,
        secondaryCallId: String
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        val legs = listOf(
            org.evensteven.phone.model.ConferenceLeg(callId = callId, ended = false),
            org.evensteven.phone.model.ConferenceLeg(callId = secondaryCallId, ended = false)
        )
        return current.copy(
            isConference = true,
            conferenceCount = legs.count { !it.ended },
            conferenceLegs = legs,
            canMerge = false
        )
    }

    fun conferenceLegEnded(
        current: UnifiedCallInfo?,
        callId: String?,
        endedCallId: String
    ): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        val legIndex = current.conferenceLegs.indexOfFirst { it.callId == endedCallId }
        if (legIndex < 0) return current
        val updatedLegs = current.conferenceLegs.toMutableList()
        val leg = updatedLegs[legIndex]
        if (leg.ended) return current
        updatedLegs[legIndex] = leg.copy(ended = true)
        val liveCount = updatedLegs.count { !it.ended }
        return if (liveCount == 0) {
            current.copy(
                isConference = false,
                conferenceCount = 0,
                conferenceLegs = updatedLegs,
                canMerge = false
            )
        } else {
            current.copy(
                isConference = true,
                conferenceCount = liveCount,
                conferenceLegs = updatedLegs,
                canMerge = false
            )
        }
    }

    /**
     * Issue #60 S1 eligibility gate, staged default-off: true only for the
     * identified ACTIVE, non-conference SIP call when per-call consent was
     * given, the engine reports recording support, and RECORD_AUDIO is
     * granted. No caller consumes this yet; it captures nothing. Stopping an
     * active recording on hold/end is the future caller's job.
     */
    fun canRecord(
        current: UnifiedCallInfo?,
        callId: String?,
        consentGiven: Boolean,
        engineSupports: Boolean,
        recordAudioGranted: Boolean
    ): Boolean {
        if (current == null || current.callId != callId) return false
        if (current.transportType != CallTransportType.SIP) return false
        if (current.phase != CallPhase.ACTIVE) return false
        if (current.isConference) return false
        return consentGiven && engineSupports && recordAudioGranted
    }

    fun recordingStarted(current: UnifiedCallInfo?, callId: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(recordState = RecordState.RECORDING)
    }

    fun recordingStopped(current: UnifiedCallInfo?, callId: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(recordState = RecordState.OFF)
    }

    fun recordingFailed(current: UnifiedCallInfo?, callId: String?): UnifiedCallInfo? {
        if (current == null || current.callId != callId) return null
        return current.copy(recordState = RecordState.FAILED)
    }

    fun audioDevicesUpdated(
        current: UnifiedCallInfo?,
        audioRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>
    ): UnifiedCallInfo? {
        if (current == null) return null
        val routeChanged = current.audioRoute != audioRoute
        return if (routeChanged) {
            current.copy(
                audioRoute = audioRoute,
                availableRoutes = availableRoutes,
                confirmedAudioRoute = null,
                confirmedCaptureAudioRoute = null
            )
        } else {
            current.copy(audioRoute = audioRoute, availableRoutes = availableRoutes)
        }
    }

    fun audioRouteUpdated(
        current: UnifiedCallInfo?,
        currentRoute: AudioRoute,
        availableRoutes: Set<AudioRoute>
    ): UnifiedCallInfo? = current?.copy(audioRoute = currentRoute, availableRoutes = availableRoutes)

    /**
     * Records a route request: the same optimistic [UnifiedCallInfo.audioRoute]
     * assignment as before, plus the requested/confirmed split. A new request
     * makes the old confirmation stale, so both confirmed sides return to
     * unknown until an engine event reports the new route.
     */
    fun audioRouteRequested(current: UnifiedCallInfo?, route: AudioRoute): UnifiedCallInfo? =
        current?.copy(
            audioRoute = route,
            requestedAudioRoute = route,
            confirmedAudioRoute = null,
            confirmedCaptureAudioRoute = null
        )

    /**
     * Applies an engine route report only to the call it identifies. Any other
     * key returns null so the coordinator drops the stale event, mirroring
     * [connected]/[hold]. Null playback/capture mean the engine could not
     * confirm that side; they never inherit an older value.
     */
    fun audioRouteReported(
        current: UnifiedCallInfo?,
        callKey: String?,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?
    ): UnifiedCallInfo? {
        if (current == null || callKey == null || current.callId != callKey) return null
        // #178 defect 1: a report for a superseded request is stale and must
        // not rewind requestedAudioRoute (e.g. a late BT report after the
        // user switched to SPEAKER). A null recorded request has nothing to
        // be stale against, so it accepts the report as before.
        if (current.requestedAudioRoute != null && requested != current.requestedAudioRoute) return null
        // A side confirmed on a route no longer available (e.g. BT after a
        // disconnect removed it from availableRoutes) is not confirmed.
        val confirmedPlayback = playback?.takeIf { it in current.availableRoutes }
        val confirmedCapture = capture?.takeIf { it in current.availableRoutes }
        return current.copy(
            requestedAudioRoute = requested,
            confirmedAudioRoute = confirmedPlayback,
            confirmedCaptureAudioRoute = confirmedCapture
        )
    }

    data class VideoStateResult(
        val info: UnifiedCallInfo?,
        val wasVideo: Boolean,
        val nowVideo: Boolean,
        val shouldUpgradeToSpeaker: Boolean,
        val shouldNotify: Boolean
    )

    fun videoState(
        current: UnifiedCallInfo?,
        callKey: String?,
        local: Boolean,
        remote: Boolean,
        incomingOffer: Boolean,
        canSwitch: Boolean
    ): VideoStateResult {
        if (current == null || current.callId != callKey) {
            return VideoStateResult(current, false, false, false, false)
        }
        val wasVideo = current.isVideoCall
        val nowVideo = local || remote
        val updated = current.copy(
            isVideoCall = nowVideo,
            localVideoEnabled = local,
            remoteVideoEnabled = remote,
            incomingVideoOffer = incomingOffer,
            canSwitchCamera = canSwitch
        )
        return VideoStateResult(
            info = updated,
            wasVideo = wasVideo,
            nowVideo = nowVideo,
            shouldUpgradeToSpeaker = nowVideo && !wasVideo && current.audioRoute == AudioRoute.EARPIECE,
            shouldNotify = nowVideo != wasVideo
        )
    }

    data class ToggleVideoResult(
        val info: UnifiedCallInfo,
        val nextEnabled: Boolean,
        val shouldUpgradeToSpeaker: Boolean
    )

    fun toggleVideo(current: UnifiedCallInfo?, hasCameraPermission: Boolean): ToggleVideoResult? {
        val info = current ?: return null
        val nextEnabled = !info.localVideoEnabled
        if (nextEnabled && !hasCameraPermission) return null
        val updated = info.copy(
            localVideoEnabled = nextEnabled,
            isVideoCall = nextEnabled || info.remoteVideoEnabled,
            incomingVideoOffer = false
        )
        return ToggleVideoResult(
            info = updated,
            nextEnabled = nextEnabled,
            shouldUpgradeToSpeaker = nextEnabled && info.audioRoute == AudioRoute.EARPIECE
        )
    }

    data class VideoUpgradeResult(
        val info: UnifiedCallInfo,
        val canAccept: Boolean,
        val shouldUpgradeToSpeaker: Boolean
    )

    fun respondToVideoUpgrade(
        current: UnifiedCallInfo?,
        accept: Boolean,
        hasCameraPermission: Boolean
    ): VideoUpgradeResult? {
        val info = current ?: return null
        val canAccept = accept && hasCameraPermission
        val updated = info.copy(
            incomingVideoOffer = false,
            localVideoEnabled = canAccept,
            isVideoCall = canAccept
        )
        return VideoUpgradeResult(
            info = updated,
            canAccept = canAccept,
            shouldUpgradeToSpeaker = canAccept && info.audioRoute == AudioRoute.EARPIECE
        )
    }

    fun shouldShowIncomingUi(
        current: UnifiedCallInfo?,
        callId: String?,
        alreadyShownForCallId: String?
    ): Boolean {
        if (callId.isNullOrBlank()) return false
        if (alreadyShownForCallId == callId) return false
        if (current == null) return false
        if (current.callId != callId) return false
        return current.phase == CallPhase.INCOMING
    }

    /** Mirrors the coordinator's incoming-attach validation; [alreadyBound] is a live binding to another connection. */
    fun canAttachIncoming(
        current: UnifiedCallInfo?,
        callId: String,
        connectionCallId: String?,
        connectionAccountId: String,
        connectionIsIncoming: Boolean,
        alreadyBound: Boolean
    ): Boolean {
        if (callId.isBlank() || alreadyBound || current == null) return false
        if (current.callId != callId || current.phase != CallPhase.INCOMING) return false
        if (connectionCallId != callId || !connectionIsIncoming) return false
        return current.lineId == CallLineId.Sip(connectionAccountId)
    }

    fun shouldResetIncomingUiShown(shownForCallId: String?, endingCallKey: String?): Boolean =
        shownForCallId != null && shownForCallId == endingCallKey

    /**
     * Issue #55: glyph alerting is shared state, so ending/answering one call
     * may stop it only when no *other* leg is still ringing. Stopping it
     * unconditionally killed a newer/second incoming call's alerting.
     */
    fun shouldStopGlyphAfterCallEnds(
        endingCallId: String,
        active: UnifiedCallInfo?,
        secondary: UnifiedCallInfo?
    ): Boolean =
        listOfNotNull(active, secondary).none {
            it.callId != endingCallId && it.phase == CallPhase.INCOMING
        }
}

// Top-level aliases for the nested result types (same underlying types).
typealias RingingResult = SipCallTransitions.RingingResult
typealias EndedLog = SipCallTransitions.EndedLog
typealias VideoStateResult = SipCallTransitions.VideoStateResult
typealias ToggleVideoResult = SipCallTransitions.ToggleVideoResult
typealias VideoUpgradeResult = SipCallTransitions.VideoUpgradeResult

/** Last-confirmed snapshot captured when a pending local hold request is minted. */
data class HoldBaseline(val localHold: Boolean, val remoteHold: Boolean, val phase: CallPhase)

/**
 * One coordinator-owned local hold/resume request. Engines stay token-free;
 * the coordinator correlates their callId-only callbacks by [token] and [attempt].
 */
data class PendingHold(
    val callId: String,
    val token: Long,
    var targetHold: Boolean,
    var attempt: Long,
    var lastIssued: Boolean?,
    var inFlight: Boolean,
    val baseline: HoldBaseline,
    val startedAtMs: Long
)

/** One engine operation issued for a [PendingHold]. */
data class HoldIssue(val callId: String, val token: Long, val attempt: Long, val hold: Boolean)

/** Result of a synchronous engine hold/resume call. */
sealed interface HoldOutcome {
    data object Accepted : HoldOutcome
    data class FollowUp(val issue: HoldIssue) : HoldOutcome
    data class Expired(val expiry: HoldExpiry) : HoldOutcome
    data object Dropped : HoldOutcome
}

/**
 * A pending request resolved without a confirmation. A null [lastIssued]
 * restores [baseline]; otherwise the last issued direction is kept as
 * UNCERTAIN for a possible late confirmation.
 */
data class HoldExpiry(
    val callId: String,
    val token: Long,
    val baseline: HoldBaseline,
    val lastIssued: Boolean?
)

/** A local-hold state signal matched against the live token or an expired tombstone. */
sealed interface HoldSignalResult {
    data class Confirmed(val callId: String, val hold: Boolean, val late: Boolean) : HoldSignalResult
    data object Dropped : HoldSignalResult
}

/**
 * Coordinator-owned pending hold/resume tokens (issue #57). At most one engine
 * operation is in flight per call; a toggle while pending only moves [PendingHold.targetHold]
 * and a follow-up is issued with attempt+1 after the current one resolves.
 *
 * [elapsedMs] is the coordinator's existing time-source seam (see PendingSipOutgoing);
 * timeout scheduling stays with the coordinator (see SipEndRequests).
 */
internal class PendingHoldRequests(private val elapsedMs: () -> Long) {

    companion object {
        /**
         * Maintainer decision from hold-resume-design.md: 5 s covers typical
         * PBX/mobile RTT with margin while bounding wrong-UI time. The native op
         * is synchronous but the SIP final response is not.
         */
        const val CONFIRM_TIMEOUT_MS = 5_000L
    }

    private data class ExpiredHold(val token: Long, val attempt: Long, val lastIssued: Boolean)

    // Never cleared: a reused callId must not resurrect an old token.
    private val sequences = HashMap<String, Long>()
    private val pending = HashMap<String, PendingHold>()
    // Only the most recently expired token may be late-accepted, once, until call end.
    private val tombstones = HashMap<String, ExpiredHold>()

    fun pendingFor(callId: String): PendingHold? = pending[callId]

    /**
     * Mints a monotonic token and the first attempt for a call. The caller must
     * first [join] any live request: this replaces the map entry.
     */
    fun begin(callId: String, hold: Boolean, baseline: HoldBaseline): HoldIssue {
        val token = (sequences[callId] ?: 0L) + 1L
        sequences[callId] = token
        val request = PendingHold(
            callId = callId,
            token = token,
            targetHold = hold,
            attempt = 1L,
            lastIssued = null,
            inFlight = true,
            baseline = baseline,
            startedAtMs = elapsedMs()
        )
        pending[callId] = request
        return HoldIssue(callId, token, request.attempt, hold)
    }

    /**
     * Joins a toggle to the pending request. Returns a follow-up operation when none is
     * in flight and the target differs from the last issued operation; otherwise the join
     * waits for the in-flight operation (no second engine op).
     */
    fun join(callId: String, hold: Boolean): HoldIssue? {
        val request = pending[callId] ?: return null
        request.targetHold = hold
        if (request.inFlight || request.lastIssued == hold) return null
        return nextIssue(request, hold)
    }

    /** Tags the synchronous engine result with the token/attempt it was issued for. */
    fun onEngineResult(issue: HoldIssue, accepted: Boolean): HoldOutcome {
        val request = pending[issue.callId]
        if (request == null || request.token != issue.token || request.attempt != issue.attempt) {
            return HoldOutcome.Dropped
        }
        request.inFlight = false
        if (!accepted) return HoldOutcome.Expired(expire(request))
        request.lastIssued = issue.hold
        if (request.targetHold != issue.hold) {
            return HoldOutcome.FollowUp(nextIssue(request, request.targetHold))
        }
        return HoldOutcome.Accepted
    }

    /**
     * A local-hold signal. Only a signal matching the live attempt's last issued value
     * confirms; a late signal matching the most recently expired token is accepted once.
     * Remote hold never reaches this path.
     */
    fun onLocalSignal(callId: String, hold: Boolean): HoldSignalResult {
        val request = pending[callId]
        if (request != null) {
            if (request.inFlight || request.lastIssued != hold) return HoldSignalResult.Dropped
            pending.remove(callId)
            return HoldSignalResult.Confirmed(callId, hold, late = false)
        }
        val latest = tombstones[callId] ?: return HoldSignalResult.Dropped
        if (latest.lastIssued != hold) return HoldSignalResult.Dropped
        tombstones.remove(callId)
        return HoldSignalResult.Confirmed(callId, hold, late = true)
    }

    /** Expires only the still-current token after the timeout has elapsed. */
    fun expireIfTimedOut(callId: String, token: Long, nowMs: Long): HoldExpiry? {
        val request = pending[callId] ?: return null
        if (request.token != token || nowMs - request.startedAtMs < CONFIRM_TIMEOUT_MS) return null
        return expire(request)
    }

    /** Call end/replacement: drop pending and tombstones without rollback. */
    fun drop(callId: String) {
        pending.remove(callId)
        tombstones.remove(callId)
    }

    private fun nextIssue(request: PendingHold, hold: Boolean): HoldIssue {
        request.attempt += 1L
        request.inFlight = true
        return HoldIssue(request.callId, request.token, request.attempt, hold)
    }

    private fun expire(request: PendingHold): HoldExpiry {
        pending.remove(request.callId)
        request.lastIssued?.let { issued ->
            tombstones[request.callId] = ExpiredHold(request.token, request.attempt, issued)
        }
        return HoldExpiry(request.callId, request.token, request.baseline, request.lastIssued)
    }
}
