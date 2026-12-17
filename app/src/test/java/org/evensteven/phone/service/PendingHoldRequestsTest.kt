package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coordinator-owned pending hold/resume tokens for issue #57: mint, attempt
 * tagging, expiry rollback, late confirm via tombstone, double-toggle join and
 * stale drops. Remote hold is covered by SipCallTransitionsTest (it never enters
 * this tracker).
 */
class PendingHoldRequestsTest {

    private var now = 1_000L
    private val requests = PendingHoldRequests { now }
    private val baseline = HoldBaseline(
        localHold = false,
        remoteHold = false,
        phase = CallPhase.ACTIVE
    )

    private fun beginHold(
        callId: String = "call-1",
        hold: Boolean = true,
        baseline: HoldBaseline = this.baseline
    ): HoldIssue = requests.begin(callId, hold, baseline)

    @Test
    fun tokensAreMonotonicPerCallIdEvenAfterReuse() {
        val first = beginHold()
        assertEquals(1L, first.token)
        assertEquals(1L, first.attempt)
        assertTrue(first.hold)
        assertEquals(first.token, requests.pendingFor("call-1")?.token)

        requests.drop("call-1")
        val second = beginHold()
        assertEquals(2L, second.token)
        // A different call id starts its own sequence.
        assertEquals(1L, beginHold(callId = "call-2").token)
    }

    @Test
    fun acceptedEngineResultWaitsForConfirmation() {
        val issue = beginHold()

        assertEquals(HoldOutcome.Accepted, requests.onEngineResult(issue, true))

        val pending = requests.pendingFor("call-1")!!
        assertEquals(false, pending.inFlight)
        assertEquals(true, pending.lastIssued)
        assertEquals(
            HoldSignalResult.Confirmed("call-1", true, late = false),
            requests.onLocalSignal("call-1", true)
        )
        assertNull(requests.pendingFor("call-1"))
    }

    @Test
    fun rejectedEngineResultExpiresImmediatelyAndPublishesNothing() {
        val issue = beginHold()

        val outcome = requests.onEngineResult(issue, false)

        val expiry = (outcome as HoldOutcome.Expired).expiry
        assertEquals(baseline, expiry.baseline)
        assertNull(expiry.lastIssued)
        assertNull(requests.pendingFor("call-1"))
        // No tombstone: nothing was ever issued as a confirmed candidate.
        assertEquals(HoldSignalResult.Dropped, requests.onLocalSignal("call-1", true))
    }

    @Test
    fun timeoutRollsBackTheMintedBaseline() {
        val issue = beginHold()
        requests.onEngineResult(issue, true)

        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS - 1
        assertNull(requests.expireIfTimedOut("call-1", issue.token, now))
        now += 1

        val expiry = requests.expireIfTimedOut("call-1", issue.token, now)!!
        assertEquals(baseline, expiry.baseline)
        assertEquals(true, expiry.lastIssued)
        assertNull(requests.pendingFor("call-1"))
    }

    @Test
    fun wrongTokenNeverExpiresTheLiveRequest() {
        val issue = beginHold()
        requests.onEngineResult(issue, true)
        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS

        assertNull(requests.expireIfTimedOut("call-1", issue.token + 1, now))
        assertEquals(issue.token, requests.pendingFor("call-1")?.token)
    }

    @Test
    fun resumeTimeoutRestoresTheConfirmedHeldBaseline() {
        val heldBaseline = baseline.copy(localHold = true, phase = CallPhase.ON_HOLD)
        val issue = beginHold(hold = false, baseline = heldBaseline)
        requests.onEngineResult(issue, true)
        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS

        val expiry = requests.expireIfTimedOut("call-1", issue.token, now)!!

        assertEquals(true, expiry.baseline.localHold)
        assertEquals(CallPhase.ON_HOLD, expiry.baseline.phase)
    }

    @Test
    fun lateMatchingConfirmationIsAcceptedOnceViaTombstone() {
        val issue = beginHold()
        requests.onEngineResult(issue, true)
        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS
        requests.expireIfTimedOut("call-1", issue.token, now)

        // Non-matching signals are dropped; the matching one is accepted once.
        assertEquals(HoldSignalResult.Dropped, requests.onLocalSignal("call-1", false))
        assertEquals(
            HoldSignalResult.Confirmed("call-1", true, late = true),
            requests.onLocalSignal("call-1", true)
        )
        assertEquals(HoldSignalResult.Dropped, requests.onLocalSignal("call-1", true))
    }

    @Test
    fun onlyTheMostRecentlyExpiredTokenCanBeLateAccepted() {
        val hold = beginHold()
        requests.onEngineResult(hold, true)
        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS
        requests.expireIfTimedOut("call-1", hold.token, now)

        val heldBaseline = baseline.copy(localHold = true, phase = CallPhase.ON_HOLD)
        val resume = beginHold(hold = false, baseline = heldBaseline)
        requests.onEngineResult(resume, true)
        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS
        requests.expireIfTimedOut("call-1", resume.token, now)

        // The old hold tombstone was superseded by the resume tombstone.
        assertEquals(HoldSignalResult.Dropped, requests.onLocalSignal("call-1", true))
        assertEquals(
            HoldSignalResult.Confirmed("call-1", false, late = true),
            requests.onLocalSignal("call-1", false)
        )
    }

    @Test
    fun doubleToggleJoinsThenIssuesExactlyOneFollowUp() {
        val hold = beginHold()

        // While the hold op is in flight, toggles only move the join target.
        assertNull(requests.join("call-1", false))
        assertNull(requests.join("call-1", true))
        assertNull(requests.join("call-1", false))
        assertEquals(false, requests.pendingFor("call-1")?.targetHold)

        // The in-flight op resolves accepted; the final target issues one follow-up.
        val followUp = (requests.onEngineResult(hold, true) as HoldOutcome.FollowUp).issue
        assertEquals(hold.token, followUp.token)
        assertEquals(2L, followUp.attempt)
        assertEquals(false, followUp.hold)

        // Confirmations for the older attempt are stale and dropped.
        assertEquals(HoldSignalResult.Dropped, requests.onLocalSignal("call-1", true))

        assertEquals(HoldOutcome.Accepted, requests.onEngineResult(followUp, true))
        assertEquals(
            HoldSignalResult.Confirmed("call-1", false, late = false),
            requests.onLocalSignal("call-1", false)
        )
    }

    @Test
    fun toggleAfterResolutionIssuesFollowUpImmediately() {
        val hold = beginHold()
        requests.onEngineResult(hold, true)

        val followUp = requests.join("call-1", false)!!

        assertEquals(2L, followUp.attempt)
        assertEquals(false, followUp.hold)
        assertEquals(true, requests.pendingFor("call-1")?.inFlight)
    }

    @Test
    fun staleTokenAndStaleAttemptAreDropped() {
        val first = beginHold()
        requests.drop("call-1")
        val second = beginHold()
        assertEquals(HoldOutcome.Dropped, requests.onEngineResult(first, true))

        // Attempt tagging: after a follow-up, the old attempt can no longer resolve.
        assertNull(requests.join("call-1", false))
        requests.onEngineResult(second, true)
        assertEquals(HoldOutcome.Dropped, requests.onEngineResult(second, true))
    }

    @Test
    fun rejectedFollowUpRestoresTheOriginalBaseline() {
        val heldBaseline = baseline.copy(localHold = true, phase = CallPhase.ON_HOLD)
        val resume = beginHold(hold = false, baseline = heldBaseline)
        requests.onEngineResult(resume, true)

        val followUp = requests.join("call-1", true)!!
        val expiry = (requests.onEngineResult(followUp, false) as HoldOutcome.Expired).expiry

        assertEquals(heldBaseline, expiry.baseline)
        // The refused follow-up still carries the prior accepted direction.
        assertEquals(false, expiry.lastIssued)
        assertNull(requests.pendingFor("call-1"))
    }

    @Test
    fun callEndDropsPendingAndTombstonesWithoutRollback() {
        val issue = beginHold()
        requests.onEngineResult(issue, true)
        now += PendingHoldRequests.CONFIRM_TIMEOUT_MS
        requests.expireIfTimedOut("call-1", issue.token, now)

        requests.drop("call-1")

        assertNull(requests.pendingFor("call-1"))
        assertEquals(HoldSignalResult.Dropped, requests.onLocalSignal("call-1", true))
    }
}
