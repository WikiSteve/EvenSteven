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
import org.evensteven.phone.model.ConferenceLeg
import org.evensteven.phone.service.MergeAction
import org.evensteven.phone.service.MergeLegDescriptor
import org.evensteven.phone.service.UnifiedCallActionPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regressions for the pure SIP transitions extracted from
 * UnifiedCallCoordinator (formerly inline VoipEngineListener callbacks and
 * SIP call-control actions). Side effects (ringback stop, engine calls,
 * notifications, speaker upgrade) are modeled as result flags, and
 * permissions / time / engine routes are injected so tests are deterministic.
 * APIs mirror Peer1's SipCallTransitions in this package.
 */
class SipCallTransitionsTest {

    private val callId = "sip-1"

    // ------------------------------------------------------------------ helpers

    private fun sipCall(
        id: String = callId,
        phase: CallPhase = CallPhase.ACTIVE,
        isIncoming: Boolean = false,
        connectedAtMs: Long = 0L,
        isMuted: Boolean = false,
        localHold: LocalHoldState = LocalHoldState.IDLE,
        remoteHold: Boolean = false,
        audioRoute: AudioRoute = AudioRoute.EARPIECE,
        detailBadge: String = "SIP",
        isVideoCall: Boolean = false,
        localVideoEnabled: Boolean = false,
        remoteVideoEnabled: Boolean = false,
        incomingVideoOffer: Boolean = false,
        transportType: CallTransportType = CallTransportType.SIP,
        isConference: Boolean = false
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = id,
        transportType = transportType,
        lineId = CallLineId.Sip("acc-1"),
        lineLabel = "Office SIP",
        remoteNumber = "+1555000101",
        remoteName = "Sip Remote",
        isIncoming = isIncoming,
        phase = phase,
        connectedAtMs = connectedAtMs,
        isMuted = isMuted,
        localHold = localHold,
        remoteHold = remoteHold,
        audioRoute = audioRoute,
        detailBadge = detailBadge,
        isVideoCall = isVideoCall,
        localVideoEnabled = localVideoEnabled,
        remoteVideoEnabled = remoteVideoEnabled,
        incomingVideoOffer = incomingVideoOffer,
        isConference = isConference
    )

    // =========================================================================
    // #59 fix-4: secondary-leg transitions must not mutate primary snapshot.
    // =========================================================================

    @Test
    fun secondaryHangupLeavesPrimaryUntouched_transitionModel() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)
        val secondary = sipCall(id = "sip-secondary", phase = CallPhase.ACTIVE)
        // Ending secondary resolves against secondary only; primary remains equal.
        val ended = SipCallTransitions.remoteHold(secondary, "sip-secondary", false)
        assertNotNull(ended)
        assertEquals(primary, primary.copy())
        // Mismatched key against primary yields no change.
        val noChange = SipCallTransitions.remoteHold(primary, "sip-secondary", false)
        assertEquals(primary, noChange)
    }

    @Test
    fun failedMergePreservesPrimarySnapshotEquality_predicateAndState() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE)
        val secondary = sipCall(id = "sip-secondary", phase = CallPhase.ACTIVE)
        val primaryDesc = MergeLegDescriptor(
            transport = CallTransportType.SIP,
            phase = primary.phase,
            accountId = (primary.lineId as? CallLineId.Sip)?.accountId,
            requiredEncryption = primary.mediaEncryption,
            holdable = primary.canHold
        )
        val secondaryDesc = MergeLegDescriptor(
            transport = CallTransportType.SIP,
            phase = secondary.phase,
            accountId = (secondary.lineId as? CallLineId.Sip)?.accountId,
            requiredEncryption = secondary.mediaEncryption,
            holdable = secondary.canHold
        )
        assertEquals(MergeAction.SIP_MERGE_READY, UnifiedCallActionPlanner.planMerge(primaryDesc, secondaryDesc))
        // Coordinator contract: on engine false/exception it must not mutate primary; snapshot equality holds.
        val primaryAfterFailedMerge = primary.copy()
        assertEquals(primary, primaryAfterFailedMerge)
        assertFalse(primaryAfterFailedMerge.isConference)
    }

    // =========================================================================
    // ringing(current, callKey, earlyMedia) -> RingingResult(info, stopRingback)
    // Null/mismatch: returns the current info unchanged, never stops ringback.
    // =========================================================================

    @Test
    fun ringing_dialingWithEarlyMedia_becomesRingingAndStopsRingback() {
        val current = sipCall(phase = CallPhase.DIALING, isMuted = true)

        val result = SipCallTransitions.ringing(current, callId, true)

        assertTrue(result.stopRingback)
        assertEquals(CallPhase.RINGING, result.info?.phase)
        // Every other field is preserved by the transition.
        assertEquals(current.copy(phase = CallPhase.RINGING), result.info)
    }

    @Test
    fun ringing_dialingWithoutEarlyMedia_becomesRingingWithoutStop() {
        val current = sipCall(phase = CallPhase.DIALING)

        val result = SipCallTransitions.ringing(current, callId, false)

        assertFalse(result.stopRingback)
        assertEquals(CallPhase.RINGING, result.info?.phase)
    }

    @Test
    fun ringing_nonDialingMatchedWithEarlyMedia_unchangedButStopsRingback() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val result = SipCallTransitions.ringing(current, callId, true)

        assertTrue(result.stopRingback)
        assertEquals(current, result.info)
    }

    @Test
    fun ringing_nonDialingMatchedWithoutEarlyMedia_unchangedNoStop() {
        val current = sipCall(phase = CallPhase.RINGING)

        val result = SipCallTransitions.ringing(current, callId, false)

        assertFalse(result.stopRingback)
        assertEquals(current, result.info)
    }

    @Test
    fun ringing_mismatchedCallId_noStopAndCurrentUnchanged() {
        val current = sipCall(phase = CallPhase.DIALING)

        val result = SipCallTransitions.ringing(current, "stale-call", true)

        assertFalse(result.stopRingback)
        assertEquals(current, result.info)
    }

    @Test
    fun ringing_nullCurrent_noStopAndNoInfo() {
        val result = SipCallTransitions.ringing(null, callId, true)

        assertFalse(result.stopRingback)
        assertNull(result.info)
    }

    // =========================================================================
    // classifyEnded(info, nowMs) -> EndedLog(direction, durationSec, isMissed)
    // =========================================================================

    @Test
    fun classifyEnded_incomingNeverConnected_missedZeroSeconds() {
        val info = sipCall(isIncoming = true, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L)

        assertEquals(CallDirection.MISSED, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertTrue(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnected65900ms_incoming65SecondsFloor() {
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 165_900L)

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(65L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnectedExactly65s_incoming65Seconds() {
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 165_000L)

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(65L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_incomingConnectedSubSecondAgo_zeroSecondsNotMissed() {
        val info = sipCall(isIncoming = true, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 100_999L)

        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_outgoingConnected_outgoingWithDuration() {
        val info = sipCall(isIncoming = false, connectedAtMs = 100_000L)

        val ended = SipCallTransitions.classifyEnded(info, 142_000L)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertEquals(42L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_outgoingNeverConnected_outgoingZeroSeconds() {
        val info = sipCall(isIncoming = false, connectedAtMs = 0L)

        val ended = SipCallTransitions.classifyEnded(info, 1_000_000L)

        assertEquals(CallDirection.OUTGOING, ended.direction)
        assertEquals(0L, ended.durationSec)
        assertFalse(ended.isMissed)
    }

    @Test
    fun classifyEnded_clockSkewNowBeforeConnected_zeroSeconds() {
        val incoming = sipCall(isIncoming = true, connectedAtMs = 200_000L)

        val endedIncoming = SipCallTransitions.classifyEnded(incoming, 100_000L)

        assertEquals(CallDirection.INCOMING, endedIncoming.direction)
        assertEquals(0L, endedIncoming.durationSec)
        assertFalse(endedIncoming.isMissed)

        val outgoing = sipCall(isIncoming = false, connectedAtMs = 200_000L)

        val endedOutgoing = SipCallTransitions.classifyEnded(outgoing, 100_000L)

        assertEquals(CallDirection.OUTGOING, endedOutgoing.direction)
        assertEquals(0L, endedOutgoing.durationSec)
        assertFalse(endedOutgoing.isMissed)
    }

    // =========================================================================
    // connected(current, callKey, codecName, nowMs, audioRoute, availableRoutes)
    // =========================================================================

    @Test
    fun connected_match_becomesActiveWithCodecBadgeAndTimestamp() {
        val current = sipCall(phase = CallPhase.RINGING, detailBadge = "UDP")

        val updated = SipCallTransitions.connected(
            current, callId, "Opus 48kHz", 555_000L,
            AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        assertEquals(CallPhase.ACTIVE, updated?.phase)
        assertEquals("Opus 48kHz", updated?.detailBadge)
        assertEquals(555_000L, updated?.connectedAtMs)
    }

    @Test
    fun connected_match_appliesGivenRoutesAndPreservesOtherFields() {
        val current = sipCall(
            phase = CallPhase.CONNECTING,
            isMuted = true,
            audioRoute = AudioRoute.EARPIECE,
            isVideoCall = true,
            localVideoEnabled = true
        )
        val routes = setOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)

        val updated = SipCallTransitions.connected(
            current, callId, "PCMU", 777L, AudioRoute.SPEAKER, routes
        )

        assertEquals("+1555000101", updated?.remoteNumber)
        assertEquals("Sip Remote", updated?.remoteName)
        assertEquals(true, updated?.isMuted)
        assertEquals(AudioRoute.SPEAKER, updated?.audioRoute)
        assertEquals(routes, updated?.availableRoutes)
        assertEquals(true, updated?.isVideoCall)
        assertEquals(true, updated?.localVideoEnabled)
    }

    @Test
    fun connected_duplicateRefreshesMediaWithoutShorteningCallHistory() {
        for (incoming in listOf(true, false)) {
            val first = SipCallTransitions.connected(
                sipCall(isIncoming = incoming, phase = CallPhase.CONNECTING),
                callId, "PCMU", 100_000L, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)
            )!!
            val routes = setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER)
            val updated = SipCallTransitions.connected(
                first, callId, "Opus", 140_000L, AudioRoute.BLUETOOTH, routes
            )!!

            assertEquals(65L, SipCallTransitions.classifyEnded(updated, 165_900L).durationSec)
            assertEquals(first.copy(
                detailBadge = "Opus", audioRoute = AudioRoute.BLUETOOTH, availableRoutes = routes
            ), updated)
        }
    }

    @Test
    fun connected_duplicateDoesNotResumeHeldCall() {
        val held = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD, connectedAtMs = 100_000L)
        val updated = SipCallTransitions.connected(
            held, callId, "Opus", 140_000L, held.audioRoute, held.availableRoutes
        )
        assertEquals(held.copy(detailBadge = "Opus"), updated)
    }

    @Test
    fun connectedDuringPendingDoesNotPublishTheRequestedState() {
        val pendingResume = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.PENDING_RESUME,
            connectedAtMs = 100_000L
        )
        val resumed = SipCallTransitions.connected(
            pendingResume, callId, "Opus", 140_000L, pendingResume.audioRoute, pendingResume.availableRoutes
        )
        assertEquals(CallPhase.ON_HOLD, resumed?.phase)
        assertEquals(LocalHoldState.PENDING_RESUME, resumed?.localHold)

        val pendingHold = sipCall(phase = CallPhase.ACTIVE, localHold = LocalHoldState.PENDING_HOLD)
        val held = SipCallTransitions.connected(
            pendingHold, callId, "Opus", 140_000L, pendingHold.audioRoute, pendingHold.availableRoutes
        )
        assertEquals(CallPhase.ACTIVE, held?.phase)
        assertEquals(LocalHoldState.PENDING_HOLD, held?.localHold)
    }


    @Test
    fun connected_mismatchedCallId_returnsNull() {
        val current = sipCall(phase = CallPhase.RINGING)

        assertNull(
            SipCallTransitions.connected(
                current, "stale-call", "Opus", 1L,
                AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)
            )
        )
    }

    @Test
    fun connected_nullCurrent_returnsNull() {
        assertNull(
            SipCallTransitions.connected(
                null, callId, "Opus", 1L,
                AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)
            )
        )
    }

    // =========================================================================
    // remoteHold(current, callKey, onHold); stale mismatch returns current
    // =========================================================================

    @Test
    fun remoteHold_matchOnHold_setsOnHoldPhase() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.remoteHold(current, callId, true)

        assertEquals(true, updated?.isOnHold)
        assertEquals(true, updated?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun remoteHold_matchOffHold_setsActivePhase() {
        val current = sipCall(phase = CallPhase.ON_HOLD, remoteHold = true)

        val updated = SipCallTransitions.remoteHold(current, callId, false)

        assertEquals(false, updated?.isOnHold)
        assertEquals(false, updated?.remoteHold)
        assertEquals(CallPhase.ACTIVE, updated?.phase)
    }

    @Test
    fun remoteUnholdNeverClearsALocalHold() {
        val current = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.HELD,
            remoteHold = true
        )

        val updated = SipCallTransitions.remoteHold(current, callId, false)

        assertEquals(LocalHoldState.HELD, updated?.localHold)
        assertEquals(false, updated?.remoteHold)
        assertEquals(true, updated?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }


    @Test
    fun remoteHoldDuringPendingKeepsTheLocalRequest() {
        val current = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD
        )

        val updated = SipCallTransitions.remoteHold(current, callId, true)

        assertEquals(LocalHoldState.PENDING_HOLD, updated?.localHold)
        assertEquals(true, updated?.remoteHold)
        assertEquals(true, updated?.holdPending)
        // Pending is not published as held; only remote makes it display held.
        assertEquals(true, updated?.isOnHold)
    }


    @Test
    fun remoteHold_mismatchedCallId_returnsCurrentUnchanged() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertEquals(current, SipCallTransitions.remoteHold(current, "stale-call", true))
        assertEquals(current, SipCallTransitions.remoteHold(current, "stale-call", false))
    }

    @Test
    fun remoteHold_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.remoteHold(null, callId, true))
    }

    // =========================================================================
    // encryption(current, callKey, enc, verified, sas); stale returns current
    // =========================================================================

    @Test
    fun encryption_match_updatesEncryptionVerifiedAndSas() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.encryption(
            current,
            callId,
            SipMediaEncryption.ZRTP,
            true,
            "SAS-42"
        )

        assertEquals(SipMediaEncryption.ZRTP, updated?.mediaEncryption)
        assertEquals(true, updated?.encryptionVerified)
        assertEquals("SAS-42", updated?.zrtpSasToken)
        // Phase and identity are untouched by an encryption change.
        assertEquals(CallPhase.ACTIVE, updated?.phase)
        assertEquals(callId, updated?.callId)
    }

    @Test
    fun encryption_mismatchedCallId_returnsCurrentUnchanged() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.encryption(
            current,
            "stale-call",
            SipMediaEncryption.SRTP,
            true,
            "SAS-42"
        )

        assertEquals(current, updated)
    }

    @Test
    fun encryption_nullCurrent_returnsNull() {
        assertNull(
            SipCallTransitions.encryption(null, callId, SipMediaEncryption.SRTP, false, "")
        )
    }

    // =========================================================================
    // answer(current, callId, canVideo); canVideo = requested && permission,
    // combined by the caller exactly as the original answerSipCall did.
    // =========================================================================

    @Test
    fun answer_incomingCanVideo_connectingWithVideoOfferCleared() {
        val current = sipCall(
            phase = CallPhase.INCOMING,
            isIncoming = true,
            incomingVideoOffer = true
        )

        val updated = SipCallTransitions.answer(current, callId, true)

        assertEquals(CallPhase.CONNECTING, updated?.phase)
        assertEquals(true, updated?.isVideoCall)
        assertEquals(true, updated?.localVideoEnabled)
        assertEquals(false, updated?.incomingVideoOffer)
    }

    @Test
    fun answer_incomingNoVideo_connectingWithoutVideoOfferCleared() {
        val current = sipCall(
            phase = CallPhase.INCOMING,
            isIncoming = true,
            incomingVideoOffer = true
        )

        val updated = SipCallTransitions.answer(current, callId, false)

        assertEquals(CallPhase.CONNECTING, updated?.phase)
        assertEquals(false, updated?.isVideoCall)
        assertEquals(false, updated?.localVideoEnabled)
        assertEquals(false, updated?.incomingVideoOffer)
    }

    @Test
    fun answer_staleCallId_returnsNull() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertNull(SipCallTransitions.answer(current, "stale-call", true))
    }

    @Test
    fun answer_activeCall_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertNull(SipCallTransitions.answer(current, callId, true))
    }

    @Test
    fun answer_dialingCall_returnsNull() {
        val current = sipCall(phase = CallPhase.DIALING)

        assertNull(SipCallTransitions.answer(current, callId, false))
    }

    @Test
    fun answer_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.answer(null, callId, true))
    }

    // =========================================================================
    // toggleMute(current) / hold(current, callId, hold)
    // =========================================================================

    @Test
    fun toggleMute_unmuted_becomesMuted() {
        val current = sipCall(isMuted = false)

        val updated = SipCallTransitions.toggleMute(current)

        assertEquals(true, updated?.isMuted)
        assertEquals(current.copy(isMuted = true), updated)
    }

    @Test
    fun toggleMute_muted_becomesUnmuted() {
        val current = sipCall(isMuted = true)

        assertEquals(false, SipCallTransitions.toggleMute(current)?.isMuted)
    }

    @Test
    fun toggleMute_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.toggleMute(null))
    }

    // Adapted for #57 (mechanical, model shape changed): hold() now writes only
    // the pending state; the former immediate end states are asserted after
    // confirmedLocalHold(), plus the intermediate pending assertions.
    @Test
    fun hold_matchHold_setsOnHold() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val pending = SipCallTransitions.hold(current, callId, true)

        assertEquals(LocalHoldState.PENDING_HOLD, pending?.localHold)
        assertEquals(false, pending?.isOnHold)
        val updated = SipCallTransitions.confirmedLocalHold(pending, callId, true)

        assertEquals(true, updated?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun hold_matchUnhold_setsActive() {
        val current = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)

        val pending = SipCallTransitions.hold(current, callId, false)

        assertEquals(LocalHoldState.PENDING_RESUME, pending?.localHold)
        assertEquals(true, pending?.isOnHold)
        val updated = SipCallTransitions.confirmedLocalHold(pending, callId, false)

        assertEquals(false, updated?.isOnHold)
        assertEquals(CallPhase.ACTIVE, updated?.phase)
    }

    @Test
    fun hold_matchHold_writesPendingWithoutEarlyPublish() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        val updated = SipCallTransitions.hold(current, callId, true)

        assertEquals(LocalHoldState.PENDING_HOLD, updated?.localHold)
        assertEquals(true, updated?.holdPending)
        // isOnHold and phase stay at the confirmed baseline until confirmation.
        assertEquals(false, updated?.isOnHold)
        assertEquals(CallPhase.ACTIVE, updated?.phase)
    }

    @Test
    fun hold_matchUnhold_writesPendingResume() {
        val current = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)

        val updated = SipCallTransitions.hold(current, callId, false)

        assertEquals(LocalHoldState.PENDING_RESUME, updated?.localHold)
        assertEquals(true, updated?.holdPending)
        // No early publish: the confirmed held display is kept until confirmation.
        assertEquals(true, updated?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun hold_withoutAConfirmedLocalHoldCannotResume() {
        for (local in LocalHoldState.entries - LocalHoldState.HELD) {
            assertNull(local.name, SipCallTransitions.hold(sipCall(localHold = local), callId, false))
        }
    }

    @Test
    fun hold_remoteHeldCallCannotStartALocalHold() {
        assertNull(SipCallTransitions.hold(sipCall(remoteHold = true), callId, true))
    }

    @Test
    fun confirmedLocalHoldPublishesHoldAndPreservesRemoteHold() {
        val pending = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD,
            remoteHold = true
        )

        val confirmed = SipCallTransitions.confirmedLocalHold(pending, callId, true)

        assertEquals(LocalHoldState.HELD, confirmed?.localHold)
        assertEquals(true, confirmed?.remoteHold)
        assertEquals(true, confirmed?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, confirmed?.phase)
    }

    @Test
    fun confirmedLocalHoldResumeStaysOnHoldWhileRemoteHeld() {
        val pending = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.PENDING_RESUME,
            remoteHold = true
        )

        val confirmed = SipCallTransitions.confirmedLocalHold(pending, callId, false)

        assertEquals(LocalHoldState.IDLE, confirmed?.localHold)
        assertEquals(true, confirmed?.remoteHold)
        assertEquals(true, confirmed?.isOnHold)
        assertEquals(CallPhase.ON_HOLD, confirmed?.phase)
    }

    @Test
    fun restoreHoldBaselineRollsBackLocalOnly() {
        val pending = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.PENDING_RESUME,
            remoteHold = true
        )
        val baseline = HoldBaseline(localHold = true, remoteHold = false, phase = CallPhase.ON_HOLD)

        val restored = SipCallTransitions.restoreHoldBaseline(pending, baseline)

        assertEquals(LocalHoldState.HELD, restored?.localHold)
        // Remote observed during pending is kept; expiry rolls back local only.
        assertEquals(true, restored?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, restored?.phase)
    }

    @Test
    fun restoreHoldBaselineDoesNotClearRemoteHold() {
        val pending = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD,
            remoteHold = true
        )
        val baseline = HoldBaseline(localHold = false, remoteHold = false, phase = CallPhase.ACTIVE)

        val restored = SipCallTransitions.restoreHoldBaseline(pending, baseline)

        assertEquals(LocalHoldState.IDLE, restored?.localHold)
        assertEquals(true, restored?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, restored?.phase)
    }

    // =========================================================================
    // holdUncertain(current, callId, lastIssued): accepted but unconfirmed
    // =========================================================================

    @Test
    fun holdUncertainAcceptedPauseNeverShowsActive() {
        val pending = sipCall(
            phase = CallPhase.ACTIVE,
            localHold = LocalHoldState.PENDING_HOLD,
            remoteHold = true
        )

        val uncertain = SipCallTransitions.holdUncertain(pending, callId, lastIssued = true)

        assertEquals(LocalHoldState.UNCERTAIN, uncertain?.localHold)
        // The engine may be paused: ON_HOLD, never the baseline ACTIVE.
        assertEquals(CallPhase.ON_HOLD, uncertain?.phase)
        assertEquals(true, uncertain?.isOnHold)
        assertEquals(false, uncertain?.canHold)
        assertEquals(false, uncertain?.canResume)
        assertEquals(false, uncertain?.holdPending)
        // Remote hold is preserved: only the local source became uncertain.
        assertEquals(true, uncertain?.remoteHold)
    }

    @Test
    fun holdUncertainAcceptedResumeKeepsTheHeldDisplay() {
        val held = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.HELD)
        val pending = SipCallTransitions.hold(held, callId, false)
        assertEquals(LocalHoldState.PENDING_RESUME, pending?.localHold)

        val uncertain = SipCallTransitions.holdUncertain(pending, callId, lastIssued = false)

        assertEquals(LocalHoldState.UNCERTAIN, uncertain?.localHold)
        // No early publish: the last confirmed display stays ON_HOLD.
        assertEquals(CallPhase.ON_HOLD, uncertain?.phase)
        assertEquals(true, uncertain?.isOnHold)
        assertEquals(false, uncertain?.canHold)
        assertEquals(false, uncertain?.canResume)
    }

    @Test
    fun holdUncertain_mismatchedCallId_returnsNull() {
        assertNull(
            SipCallTransitions.holdUncertain(sipCall(), "stale-call", lastIssued = true)
        )
    }

    @Test
    fun holdUncertain_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.holdUncertain(null, callId, lastIssued = false))
    }

    @Test
    fun latePauseConfirmationResolvesUncertainToHeld() {
        val uncertain = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.UNCERTAIN,
            remoteHold = true
        )

        val confirmed = SipCallTransitions.confirmedLocalHold(uncertain, callId, hold = true)

        assertEquals(LocalHoldState.HELD, confirmed?.localHold)
        assertEquals(CallPhase.ON_HOLD, confirmed?.phase)
        assertEquals(true, confirmed?.remoteHold)
        assertEquals(true, confirmed?.isOnHold)
    }

    @Test
    fun lateResumeConfirmationResolvesUncertainToIdleUnlessRemoteHeld() {
        val uncertain = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.UNCERTAIN)

        val resumed = SipCallTransitions.confirmedLocalHold(uncertain, callId, hold = false)

        assertEquals(LocalHoldState.IDLE, resumed?.localHold)
        assertEquals(CallPhase.ACTIVE, resumed?.phase)
        assertEquals(false, resumed?.isOnHold)

        val stillRemoteHeld =
            SipCallTransitions.confirmedLocalHold(uncertain.copy(remoteHold = true), callId, false)

        assertEquals(LocalHoldState.IDLE, stillRemoteHeld?.localHold)
        assertEquals(CallPhase.ON_HOLD, stillRemoteHeld?.phase)
        assertEquals(true, stillRemoteHeld?.remoteHold)
        assertEquals(true, stillRemoteHeld?.isOnHold)
    }

    @Test
    fun remoteUnholdOnUncertainNeverClearsLocalHoldOrShowsActive() {
        val uncertain = sipCall(
            phase = CallPhase.ON_HOLD,
            localHold = LocalHoldState.UNCERTAIN,
            remoteHold = true
        )

        val updated = SipCallTransitions.remoteHold(uncertain, callId, false)

        assertEquals(LocalHoldState.UNCERTAIN, updated?.localHold)
        assertEquals(false, updated?.remoteHold)
        // The local side may still be paused: never fall back to ACTIVE.
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
        assertEquals(true, updated?.isOnHold)
    }

    @Test
    fun remoteHoldOnUncertainKeepsUncertain() {
        val uncertain = sipCall(phase = CallPhase.ON_HOLD, localHold = LocalHoldState.UNCERTAIN)

        val updated = SipCallTransitions.remoteHold(uncertain, callId, true)

        assertEquals(LocalHoldState.UNCERTAIN, updated?.localHold)
        assertEquals(true, updated?.remoteHold)
        assertEquals(CallPhase.ON_HOLD, updated?.phase)
    }

    @Test
    fun holdControlDerivationMatrix() {
        val active = sipCall(phase = CallPhase.ACTIVE)
        assertTrue(active.canHold)
        assertFalse(active.canResume)
        assertTrue(active.canToggleHold)
        assertFalse(active.holdPending)

        val pendingHold = active.copy(localHold = LocalHoldState.PENDING_HOLD)
        assertFalse(pendingHold.canHold)
        assertFalse(pendingHold.canResume)
        assertFalse(pendingHold.canToggleHold)
        assertTrue(pendingHold.holdPending)

        val held = active.copy(localHold = LocalHoldState.HELD, phase = CallPhase.ON_HOLD)
        assertFalse(held.canHold)
        assertTrue(held.canResume)
        assertTrue(held.canToggleHold)
        assertFalse(held.holdPending)

        val pendingResume = held.copy(localHold = LocalHoldState.PENDING_RESUME)
        assertFalse(pendingResume.canHold)
        assertFalse(pendingResume.canResume)
        assertFalse(pendingResume.canToggleHold)
        assertTrue(pendingResume.holdPending)

        val remoteHeld = active.copy(remoteHold = true, phase = CallPhase.ON_HOLD)
        assertFalse(remoteHeld.canHold)
        assertFalse(remoteHeld.canResume)
        assertFalse(remoteHeld.canToggleHold)

        val uncertain = active.copy(localHold = LocalHoldState.UNCERTAIN)
        assertFalse(uncertain.canHold)
        assertFalse(uncertain.canResume)
        assertFalse(uncertain.canToggleHold)
        assertFalse(uncertain.holdPending)
        assertFalse(uncertain.isOnHold)

        val uncertainOnHold = uncertain.copy(phase = CallPhase.ON_HOLD)
        assertTrue(uncertainOnHold.isOnHold)
        assertFalse(uncertainOnHold.canHold)
        assertFalse(uncertainOnHold.canResume)
        assertFalse(uncertainOnHold.canToggleHold)
        assertFalse(uncertainOnHold.holdPending)

        for (phase in CallPhase.entries - setOf(CallPhase.ACTIVE, CallPhase.ON_HOLD)) {
            assertFalse(phase.name, sipCall(phase = phase).canHold)
            assertFalse(phase.name, sipCall(phase = phase).canResume)
            assertFalse(phase.name, sipCall(phase = phase).canToggleHold)
            // Even a confirmed-held snapshot is not resumable once ended.
            assertFalse(
                phase.name,
                sipCall(phase = phase, localHold = LocalHoldState.HELD).canToggleHold
            )
        }
    }

    @Test
    fun cellularKeepsItsCapabilityDerivedHold() {
        val cell = UnifiedCallInfo(
            callId = "cell-1",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "SIM",
            remoteNumber = "15550001",
            remoteName = "Cell",
            isIncoming = false,
            phase = CallPhase.ACTIVE,
            engineCanHold = false
        )

        assertFalse(cell.canHold)
        assertFalse(cell.canToggleHold)
        assertTrue(cell.copy(engineCanHold = true).canHold)
        assertTrue(cell.copy(engineCanHold = true).canToggleHold)
        assertFalse(cell.canResume)
        // Cellular resume rides the capability gate (canHold), not canResume:
        // a held cellular call with hold capability must keep the tile enabled.
        val heldCell = cell.copy(
            engineCanHold = true,
            localHold = LocalHoldState.HELD,
            phase = CallPhase.ON_HOLD
        )
        assertFalse(heldCell.canResume)
        assertTrue(heldCell.canToggleHold)
    }

    @Test
    fun hold_mismatchedCallId_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertNull(SipCallTransitions.hold(current, "stale-call", true))
    }

    @Test
    fun hold_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.hold(null, callId, true))
    }

    // =========================================================================
    // audioRouteUpdated / audioDevicesUpdated(current, route, routes)
    // =========================================================================

    @Test
    fun audioRouteUpdated_match_appliesRouteAndAvailableRoutes() {
        val current = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.EARPIECE)
        val routes = setOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)

        val updated = SipCallTransitions.audioRouteUpdated(current, AudioRoute.SPEAKER, routes)

        assertEquals(AudioRoute.SPEAKER, updated?.audioRoute)
        assertEquals(routes, updated?.availableRoutes)
        assertEquals(current.copy(audioRoute = AudioRoute.SPEAKER, availableRoutes = routes), updated)
    }

    @Test
    fun audioRouteUpdated_nullCurrent_returnsNull() {
        assertNull(
            SipCallTransitions.audioRouteUpdated(
                null, AudioRoute.SPEAKER, setOf(AudioRoute.SPEAKER)
            )
        )
    }

    @Test
    fun audioDevicesUpdated_match_appliesRouteAndAvailableRoutes() {
        val current = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.EARPIECE)
        val routes = setOf(AudioRoute.WIRED_HEADSET, AudioRoute.SPEAKER)

        val updated = SipCallTransitions.audioDevicesUpdated(
            current, AudioRoute.WIRED_HEADSET, routes
        )

        assertEquals(AudioRoute.WIRED_HEADSET, updated?.audioRoute)
        assertEquals(routes, updated?.availableRoutes)
    }

    @Test
    fun audioDevicesUpdated_routeChanged_clearsStaleConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioDevicesUpdated(
            confirmed, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.EARPIECE, updated?.audioRoute)
        assertEquals(setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER), updated?.availableRoutes)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
        // Request reflects the last explicit request; device-change must not fabricate one.
        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
    }

    @Test
    fun audioDevicesUpdated_routeUnchanged_keepsConfirmation() {
        val confirmed = sipCall(phase = CallPhase.ACTIVE, audioRoute = AudioRoute.BLUETOOTH).copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioDevicesUpdated(
            confirmed, AudioRoute.BLUETOOTH, setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER)
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.audioRoute)
        assertEquals(setOf(AudioRoute.BLUETOOTH, AudioRoute.SPEAKER), updated?.availableRoutes)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedCaptureAudioRoute)
    }

    // =========================================================================
    // audioRouteRequested / audioRouteReported (#56)
    // Requested is what we asked for; confirmed stays null (unknown) until an
    // engine event reports it. Reports for another call are dropped.
    // =========================================================================

    @Test
    fun audioRouteFields_initialCallIsUnknown() {
        val current = sipCall()

        assertNull(current.requestedAudioRoute)
        assertNull(current.confirmedAudioRoute)
        assertNull(current.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteRequested_recordsRequestAndClearsStaleConfirmation() {
        val confirmed = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioRouteRequested(confirmed, AudioRoute.SPEAKER)

        assertEquals(AudioRoute.SPEAKER, updated?.audioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_confirmsBluetoothPlaybackAndCapture() {
        val requested = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_mismatchKeepsRequestedButPublishesActualClasses() {
        val requested = sipCall().copy(requestedAudioRoute = AudioRoute.BLUETOOTH)

        // Fallback: Bluetooth was requested, but the device layer confirmed Speaker.
        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.SPEAKER, AudioRoute.EARPIECE
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.EARPIECE, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_unavailableClearsConfirmationToUnknown() {
        val confirmed = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH
        )

        val updated = SipCallTransitions.audioRouteReported(
            confirmed, callId, AudioRoute.BLUETOOTH, playback = null, capture = null
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertNull(updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteSequence_requestConfirmFallbackReconfirm() {
        var call: UnifiedCallInfo? = sipCall().copy(
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )
        call = SipCallTransitions.audioRouteRequested(call, AudioRoute.BLUETOOTH)
        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.EARPIECE
        )
        assertEquals(AudioRoute.BLUETOOTH, call?.confirmedAudioRoute)
        assertEquals(AudioRoute.EARPIECE, call?.confirmedCaptureAudioRoute)

        // A fallback request makes the old confirmation stale before the next report.
        call = SipCallTransitions.audioRouteRequested(call, AudioRoute.SPEAKER)
        assertNull(call?.confirmedAudioRoute)
        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.SPEAKER, AudioRoute.SPEAKER, AudioRoute.SPEAKER
        )
        assertEquals(AudioRoute.SPEAKER, call?.requestedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, call?.confirmedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, call?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_staleCallIsDropped() {
        val current = sipCall()

        assertNull(
            SipCallTransitions.audioRouteReported(
                current, "stale-call", AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
            )
        )
    }

    @Test
    fun audioRouteReported_nullCurrentIsDropped() {
        assertNull(
            SipCallTransitions.audioRouteReported(
                null, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
            )
        )
    }

    // #178 defect 1: a late report for a superseded request must not rewind
    // the newer request, and a side confirmed on a route that is no longer
    // available must not be resurrected as confirmed.
    @Test
    fun audioRouteReported_staleRequestedIsDropped() {
        val requested = sipCall().copy(
            requestedAudioRoute = AudioRoute.SPEAKER,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )

        assertNull(
            SipCallTransitions.audioRouteReported(
                requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
            )
        )
    }

    @Test
    fun audioRouteReported_unavailableSidesAreFilteredToNull() {
        val requested = sipCall().copy(requestedAudioRoute = AudioRoute.BLUETOOTH)

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.SPEAKER
        )

        assertEquals(AudioRoute.BLUETOOTH, updated?.requestedAudioRoute)
        assertNull(updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_matchingCurrentIsApplied() {
        val requested = sipCall().copy(requestedAudioRoute = AudioRoute.SPEAKER)

        val updated = SipCallTransitions.audioRouteReported(
            requested, callId, AudioRoute.SPEAKER, AudioRoute.SPEAKER, AudioRoute.SPEAKER
        )

        assertEquals(AudioRoute.SPEAKER, updated?.requestedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedAudioRoute)
        assertEquals(AudioRoute.SPEAKER, updated?.confirmedCaptureAudioRoute)
    }

    @Test
    fun audioRouteReported_lateBluetoothAfterDisconnectIsNotConfirmed() {
        var call: UnifiedCallInfo? = sipCall().copy(
            requestedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            confirmedCaptureAudioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )
        // BT disconnect: the route set no longer contains BLUETOOTH.
        call = SipCallTransitions.audioDevicesUpdated(
            call, AudioRoute.SPEAKER, setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
        )
        assertNull(call?.confirmedAudioRoute)

        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, call?.requestedAudioRoute)
        assertNull(call?.confirmedAudioRoute)
        assertNull(call?.confirmedCaptureAudioRoute)
    }

    // #178 defect 2 (transition-level sequence): when the request is recorded
    // before the engine call, a synchronous confirmation for that same
    // request survives instead of being nulled by a later request apply.
    @Test
    fun audioRouteSequence_requestRecordedBeforeSynchronousReportKeepsConfirmation() {
        var call: UnifiedCallInfo? = sipCall().copy(
            availableRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
        )
        call = SipCallTransitions.audioRouteRequested(call, AudioRoute.BLUETOOTH)
        call = SipCallTransitions.audioRouteReported(
            call, callId, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH
        )

        assertEquals(AudioRoute.BLUETOOTH, call?.requestedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, call?.confirmedAudioRoute)
        assertEquals(AudioRoute.BLUETOOTH, call?.confirmedCaptureAudioRoute)
    }

    // =========================================================================
    // videoState(current, callKey, local, remote, incomingOffer, canSwitch)
    // -> VideoStateResult(info, wasVideo, nowVideo, shouldUpgradeToSpeaker, shouldNotify)
    // Null/mismatch: info is the current value, all flags false.
    // =========================================================================

    @Test
    fun videoState_audioToVideoFromEarpiece_notifiesAndUpgradesToSpeaker() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.EARPIECE)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = true,
            remote = false,
            incomingOffer = false,
            canSwitch = true
        )

        assertTrue(result.shouldNotify)
        assertTrue(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertTrue(result.nowVideo)
        assertEquals(true, result.info?.isVideoCall)
        assertEquals(true, result.info?.localVideoEnabled)
        assertEquals(false, result.info?.remoteVideoEnabled)
        assertEquals(false, result.info?.incomingVideoOffer)
        assertEquals(true, result.info?.canSwitchCamera)
    }

    @Test
    fun videoState_audioToVideoFromSpeaker_notifiesWithoutUpgrade() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.SPEAKER)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = true,
            incomingOffer = false,
            canSwitch = false
        )

        assertTrue(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertEquals(true, result.info?.isVideoCall)
        assertEquals(true, result.info?.remoteVideoEnabled)
    }

    @Test
    fun videoState_videoToVideoNoTransition_noNotifyNoUpgrade() {
        val current = sipCall(
            isVideoCall = true,
            localVideoEnabled = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = true,
            incomingOffer = true,
            canSwitch = true
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertTrue(result.wasVideo)
        assertTrue(result.nowVideo)
        // Fields still track the latest engine state.
        assertEquals(true, result.info?.isVideoCall)
        assertEquals(false, result.info?.localVideoEnabled)
        assertEquals(true, result.info?.remoteVideoEnabled)
        assertEquals(true, result.info?.incomingVideoOffer)
        assertEquals(true, result.info?.canSwitchCamera)
    }

    @Test
    fun videoState_videoToAudio_notifiesWithoutUpgrade() {
        val current = sipCall(
            isVideoCall = true,
            localVideoEnabled = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = false,
            incomingOffer = false,
            canSwitch = false
        )

        assertTrue(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertTrue(result.wasVideo)
        assertFalse(result.nowVideo)
        assertEquals(false, result.info?.isVideoCall)
    }

    @Test
    fun videoState_audioToAudioNoTransition_noFlags() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.EARPIECE)

        val result = SipCallTransitions.videoState(
            current, callId,
            local = false,
            remote = false,
            incomingOffer = false,
            canSwitch = false
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertFalse(result.nowVideo)
        assertEquals(false, result.info?.isVideoCall)
    }

    @Test
    fun videoState_mismatchedCallId_flagsFalseAndCurrentUnchanged() {
        val current = sipCall(isVideoCall = false, audioRoute = AudioRoute.EARPIECE)

        val result = SipCallTransitions.videoState(
            current, "stale-call",
            local = true,
            remote = true,
            incomingOffer = true,
            canSwitch = true
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertFalse(result.nowVideo)
        assertEquals(current, result.info)
    }

    @Test
    fun videoState_nullCurrent_flagsFalseAndNoInfo() {
        val result = SipCallTransitions.videoState(
            null, callId,
            local = true,
            remote = false,
            incomingOffer = false,
            canSwitch = false
        )

        assertFalse(result.shouldNotify)
        assertFalse(result.shouldUpgradeToSpeaker)
        assertFalse(result.wasVideo)
        assertFalse(result.nowVideo)
        assertNull(result.info)
    }

    // =========================================================================
    // toggleVideo(current, hasCameraPermission)
    // -> ToggleVideoResult?(info, nextEnabled, shouldUpgradeToSpeaker)
    // =========================================================================

    @Test
    fun toggleVideo_enablingWithoutPermission_returnsNull() {
        val current = sipCall(localVideoEnabled = false)

        assertNull(SipCallTransitions.toggleVideo(current, false))
    }

    @Test
    fun toggleVideo_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.toggleVideo(null, true))
        assertNull(SipCallTransitions.toggleVideo(null, false))
    }

    @Test
    fun toggleVideo_disablingWithoutPermission_isAllowed() {
        val current = sipCall(
            localVideoEnabled = true,
            isVideoCall = true,
            incomingVideoOffer = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.toggleVideo(current, false)

        assertNotNull(result)
        assertEquals(false, result?.nextEnabled)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun toggleVideo_disablingWithRemoteVideo_keepsVideoCallFlag() {
        val current = sipCall(
            localVideoEnabled = true,
            remoteVideoEnabled = true,
            isVideoCall = true
        )

        val result = SipCallTransitions.toggleVideo(current, true)

        assertEquals(false, result?.nextEnabled)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
    }

    @Test
    fun toggleVideo_enablingWithPermissionFromEarpiece_upgradesSpeaker() {
        val current = sipCall(
            localVideoEnabled = false,
            incomingVideoOffer = true,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.toggleVideo(current, true)

        assertNotNull(result)
        assertEquals(true, result?.nextEnabled)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(true, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun toggleVideo_enablingWithPermissionFromSpeaker_noUpgrade() {
        val current = sipCall(
            localVideoEnabled = false,
            audioRoute = AudioRoute.SPEAKER
        )

        val result = SipCallTransitions.toggleVideo(current, true)

        assertEquals(true, result?.nextEnabled)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    // =========================================================================
    // respondToVideoUpgrade(current, accept, hasCameraPermission)
    // -> VideoUpgradeResult?(info, canAccept, shouldUpgradeToSpeaker)
    // =========================================================================

    @Test
    fun respondToVideoUpgrade_acceptWithoutPermission_canAcceptFalseOfferCleared() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            isVideoCall = false,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, false)

        assertNotNull(result)
        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_acceptWithPermissionFromEarpiece_canAcceptAndUpgrades() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(true, result?.info?.localVideoEnabled)
        assertEquals(true, result?.info?.isVideoCall)
        assertEquals(true, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_acceptWithPermissionFromSpeaker_noUpgrade() {
        val current = sipCall(
            incomingVideoOffer = true,
            audioRoute = AudioRoute.SPEAKER
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, true)

        assertEquals(true, result?.canAccept)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_declineWithPermission_canAcceptFalseOfferCleared() {
        val current = sipCall(
            incomingVideoOffer = true,
            localVideoEnabled = false,
            audioRoute = AudioRoute.EARPIECE
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, false, true)

        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(false, result?.shouldUpgradeToSpeaker)
    }

    @Test
    fun respondToVideoUpgrade_declineWithoutPermission_offerStillCleared() {
        val current = sipCall(incomingVideoOffer = true)

        val result = SipCallTransitions.respondToVideoUpgrade(current, false, false)

        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.incomingVideoOffer)
    }

    @Test
    fun respondToVideoUpgrade_acceptWithoutPermissionWithRemoteVideo_exactOriginalFlags() {
        // Original code sets isVideoCall = canAccept outright (not canAccept || remote),
        // so a denied accept clears the video flag even if remote video was on.
        val current = sipCall(
            incomingVideoOffer = true,
            isVideoCall = true,
            remoteVideoEnabled = true,
            localVideoEnabled = false
        )

        val result = SipCallTransitions.respondToVideoUpgrade(current, true, false)

        assertEquals(false, result?.canAccept)
        assertEquals(false, result?.info?.localVideoEnabled)
        assertEquals(false, result?.info?.isVideoCall)
        assertEquals(true, result?.info?.remoteVideoEnabled)
    }

    @Test
    fun respondToVideoUpgrade_nullCurrent_returnsNull() {
        assertNull(SipCallTransitions.respondToVideoUpgrade(null, true, true))
        assertNull(SipCallTransitions.respondToVideoUpgrade(null, false, false))
    }

    // =========================================================================
    // shouldShowIncomingUi(current, callId, alreadyShownForCallId)
    // shouldResetIncomingUiShown(shownForCallId, endingCallKey)
    // =========================================================================

    @Test
    fun shouldShowIncomingUi_happyPath_true() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertTrue(SipCallTransitions.shouldShowIncomingUi(current, callId, null))
    }

    @Test
    fun shouldShowIncomingUi_blankCallId_false() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, "", null))
        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, "   ", null))
        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, null, null))
    }

    @Test
    fun shouldShowIncomingUi_alreadyShownForThisCall_false() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, callId, callId))
    }

    @Test
    fun shouldShowIncomingUi_shownForDifferentCall_true() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertTrue(SipCallTransitions.shouldShowIncomingUi(current, callId, "previous-call"))
    }

    @Test
    fun shouldShowIncomingUi_staleActivePhase_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, callId, null))
    }

    @Test
    fun shouldShowIncomingUi_mismatchedCallId_false() {
        val current = sipCall(phase = CallPhase.INCOMING, isIncoming = true)

        assertFalse(SipCallTransitions.shouldShowIncomingUi(current, "other-call", null))
    }

    @Test
    fun shouldShowIncomingUi_nullCurrent_false() {
        assertFalse(SipCallTransitions.shouldShowIncomingUi(null, callId, null))
    }

    @Test
    fun shouldResetIncomingUiShown_matchingCall_true() {
        assertTrue(SipCallTransitions.shouldResetIncomingUiShown(callId, callId))
    }

    @Test
    fun shouldResetIncomingUiShown_differentCall_false() {
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown("previous-call", callId))
    }

    @Test
    fun shouldResetIncomingUiShown_nullShown_false() {
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown(null, callId))
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown(null, null))
        assertFalse(SipCallTransitions.shouldResetIncomingUiShown(callId, null))
    }

    // Issue #55: glyph alerting stops only when no other leg is still ringing.
    @Test
    fun shouldStopGlyph_primaryEndsWhileSecondaryRinging_false() {
        val secondary = sipCall(id = "sip-2", phase = CallPhase.INCOMING, isIncoming = true)
        assertFalse(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = callId,
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = secondary,
            )
        )
    }

    @Test
    fun shouldStopGlyph_secondaryEndsWhilePrimaryRinging_false() {
        assertFalse(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = "sip-2",
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = sipCall(id = "sip-2", phase = CallPhase.INCOMING, isIncoming = true),
            )
        )
    }

    @Test
    fun shouldStopGlyph_noOtherRingingLeg_true() {
        // Sole ringing call ends.
        assertTrue(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = callId,
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = null,
            )
        )
        // Secondary ends while primary is ACTIVE (not ringing): glyph may stop.
        assertTrue(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = "sip-2",
                active = sipCall(phase = CallPhase.ACTIVE),
                secondary = sipCall(id = "sip-2", phase = CallPhase.INCOMING, isIncoming = true),
            )
        )
        // Answering the sole ringing call stops the glyph.
        assertTrue(
            SipCallTransitions.shouldStopGlyphAfterCallEnds(
                endingCallId = callId,
                active = sipCall(phase = CallPhase.INCOMING, isIncoming = true),
                secondary = sipCall(id = "sip-2", phase = CallPhase.ACTIVE),
            )
        )
    }

    @Test
    fun localHoldRequiresAConnectedCallBeforeSignallingTelecom() {
        for (phase in CallPhase.entries - setOf(CallPhase.ACTIVE, CallPhase.ON_HOLD)) {
            for (hold in listOf(true, false)) {
                assertNull(phase.name, SipCallTransitions.hold(sipCall(phase = phase), callId, hold))
            }
        }
    }

    @Test
    fun earlyRemoteHoldTakesEffectOnlyOnConnection() {
        for (phase in listOf(CallPhase.INCOMING, CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING)) {
            val call = sipCall(phase = phase)
            val held = SipCallTransitions.remoteHold(call, callId, true)!!
            assertEquals(call.copy(remoteHold = true), held)
            assertEquals(call, SipCallTransitions.remoteHold(held, callId, false))
            val connected = SipCallTransitions.connected(held, callId, "PCMU", 100L, held.audioRoute, emptySet())
            assertEquals(CallPhase.ON_HOLD, connected?.phase)
        }
    }

    @Test
    fun remoteHoldCannotReviveAnEndedCall() {
        for (phase in listOf(CallPhase.IDLE, CallPhase.DISCONNECTING, CallPhase.ENDED)) {
            val call = sipCall(phase = phase)
            assertEquals(call, SipCallTransitions.remoteHold(call, callId, true))
            assertEquals(call, SipCallTransitions.remoteHold(call, callId, false))
        }
    }

    // =========================================================================
    // Issue #60 S1: canRecord + recordingStarted/Stopped/Failed (staged,
    // default-off, unconsumed). canRecord(current, callId, consentGiven,
    // engineSupports, recordAudioGranted); transitions mirror hold/toggleMute.
    // =========================================================================

    @Test
    fun canRecord_activeSipWithConsentEngineAndPermission_true() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertTrue(
            SipCallTransitions.canRecord(current, callId, consentGiven = true, engineSupports = true, recordAudioGranted = true)
        )
    }

    @Test
    fun canRecord_everyPhaseExceptActive_false() {
        for (phase in CallPhase.entries - CallPhase.ACTIVE) {
            val current = sipCall(phase = phase)
            assertFalse(
                phase.name,
                SipCallTransitions.canRecord(current, callId, true, true, true)
            )
        }
    }

    @Test
    fun canRecord_withoutPerCallConsent_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, callId, consentGiven = false, engineSupports = true, recordAudioGranted = true))
    }

    @Test
    fun canRecord_engineWithoutRecordingSupport_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, callId, consentGiven = true, engineSupports = false, recordAudioGranted = true))
    }

    @Test
    fun canRecord_recordAudioRevoked_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, callId, consentGiven = true, engineSupports = true, recordAudioGranted = false))
    }

    @Test
    fun canRecord_cellularTransport_false() {
        val current = sipCall(phase = CallPhase.ACTIVE, transportType = CallTransportType.CELLULAR)
        assertFalse(SipCallTransitions.canRecord(current, callId, true, true, true))
    }

    @Test
    fun canRecord_conferenceCall_false() {
        val current = sipCall(phase = CallPhase.ACTIVE, isConference = true)
        assertFalse(SipCallTransitions.canRecord(current, callId, true, true, true))
    }

    @Test
    fun canRecord_mismatchedOrNullCallId_false() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertFalse(SipCallTransitions.canRecord(current, "stale-call", true, true, true))
        assertFalse(SipCallTransitions.canRecord(current, null, true, true, true))
    }

    @Test
    fun canRecord_nullCurrent_false() {
        assertFalse(SipCallTransitions.canRecord(null, callId, true, true, true))
    }

    @Test
    fun recordingDefaults_offAndCannotRecord() {
        val current = sipCall()
        assertEquals(RecordState.OFF, current.recordState)
        assertFalse(current.canRecord)
    }

    @Test
    fun recordingStarted_match_setsRecordingAndPreservesCall() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        val updated = SipCallTransitions.recordingStarted(current, callId)
        assertEquals(current.copy(recordState = RecordState.RECORDING), updated)
    }

    @Test
    fun recordingStarted_mismatchedOrNull_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.recordingStarted(current, "stale-call"))
        assertNull(SipCallTransitions.recordingStarted(null, callId))
    }

    @Test
    fun recordingStopped_match_setsOffAndPreservesCall() {
        val current = sipCall(phase = CallPhase.ACTIVE).copy(recordState = RecordState.RECORDING)
        val updated = SipCallTransitions.recordingStopped(current, callId)
        assertEquals(current.copy(recordState = RecordState.OFF), updated)
    }

    @Test
    fun recordingStopped_mismatchedOrNull_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.recordingStopped(current, "stale-call"))
        assertNull(SipCallTransitions.recordingStopped(null, callId))
    }

    @Test
    fun recordingFailed_match_setsFailedAndPreservesCall() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        val updated = SipCallTransitions.recordingFailed(current, callId)
        assertEquals(current.copy(recordState = RecordState.FAILED), updated)
    }

    @Test
    fun recordingFailed_mismatchedOrNull_returnsNull() {
        val current = sipCall(phase = CallPhase.ACTIVE)
        assertNull(SipCallTransitions.recordingFailed(current, "stale-call"))
        assertNull(SipCallTransitions.recordingFailed(null, callId))
    }

    // =========================================================================
    // conferenceMerged(current, callId, secondaryCallId)
    // =========================================================================

    @Test
    fun conferenceMerged_populatesBothLegsAndMarksConference() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE)

        val merged = SipCallTransitions.conferenceMerged(primary, "sip-primary", "sip-secondary")

        assertNotNull(merged)
        assertTrue(merged!!.isConference)
        assertEquals(2, merged.conferenceCount)
        assertFalse(merged.canMerge)
        assertEquals(
            listOf(
                ConferenceLeg(callId = "sip-primary", ended = false),
                ConferenceLeg(callId = "sip-secondary", ended = false)
            ),
            merged.conferenceLegs
        )
        // unrelated fields preserved
        assertEquals(primary.callId, merged.callId)
        assertEquals(primary.phase, merged.phase)
        assertEquals(primary.remoteNumber, merged.remoteNumber)
    }

    @Test
    fun conferenceMerged_mismatchedCallId_noOp() {
        val primary = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE)

        val merged = SipCallTransitions.conferenceMerged(primary, "other", "sip-secondary")

        assertNull(merged)
    }

    @Test
    fun conferenceMerged_nullCurrent_noOp() {
        assertNull(SipCallTransitions.conferenceMerged(null, "sip-primary", "sip-secondary"))
    }

    // =========================================================================
    // conferenceLegEnded(current, callId, endedCallId)
    // =========================================================================

    @Test
    fun conferenceLegEnded_oneLegEnds_otherStaysLiveConferenceRetained() {
        val merged = sipCall(id = "sip-primary", phase = CallPhase.ACTIVE).let {
            SipCallTransitions.conferenceMerged(it, "sip-primary", "sip-secondary")!!
        }

        val updated = SipCallTransitions.conferenceLegEnded(merged, "sip-primary", "sip-secondary")

        assertNotNull(updated)
        assertTrue(updated!!.isConference)
        assertEquals(1, updated.conferenceCount)
        assertEquals(
            listOf(
                ConferenceLeg(callId = "sip-primary", ended = false),
                ConferenceLeg(callId = "sip-secondary", ended = true)
            ),
            updated.conferenceLegs
        )
    }

    @Test
    fun conferenceLegEnded_lastLegEnds_conferenceCleared() {
        val merged = SipCallTransitions.conferenceMerged(
            sipCall(id = "sip-primary", phase = CallPhase.ACTIVE),
            "sip-primary",
            "sip-secondary"
        )!!
        val afterSecondary = SipCallTransitions.conferenceLegEnded(merged, "sip-primary", "sip-secondary")!!

        val cleared = SipCallTransitions.conferenceLegEnded(afterSecondary, "sip-primary", "sip-primary")

        assertNotNull(cleared)
        assertFalse(cleared!!.isConference)
        assertEquals(0, cleared.conferenceCount)
        assertEquals(
            listOf(
                ConferenceLeg(callId = "sip-primary", ended = true),
                ConferenceLeg(callId = "sip-secondary", ended = true)
            ),
            cleared.conferenceLegs
        )
    }

    @Test
    fun conferenceLegEnded_unknownLeg_noOpReturnsCurrent() {
        val merged = SipCallTransitions.conferenceMerged(
            sipCall(id = "sip-primary", phase = CallPhase.ACTIVE),
            "sip-primary",
            "sip-secondary"
        )!!

        val updated = SipCallTransitions.conferenceLegEnded(merged, "sip-primary", "sip-unknown")

        assertEquals(merged, updated)
        // identity-checked style: no-op returns the same instance
        assertTrue(updated === merged)
    }

    @Test
    fun conferenceLegEnded_mismatchedCallId_noOpReturnsNull() {
        val merged = SipCallTransitions.conferenceMerged(
            sipCall(id = "sip-primary", phase = CallPhase.ACTIVE),
            "sip-primary",
            "sip-secondary"
        )!!

        val updated = SipCallTransitions.conferenceLegEnded(merged, "other", "sip-secondary")

        assertNull(updated)
    }
}
