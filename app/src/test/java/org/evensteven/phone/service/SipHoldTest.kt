package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SipHoldTest {
    private val active = UnifiedCallInfo(
        callId = "a", transportType = CallTransportType.SIP, lineId = null,
        lineLabel = "Test", remoteNumber = "", remoteName = "", isIncoming = false,
        phase = CallPhase.ACTIVE,
    )

    @Test
    fun staleOrMissingCallNeverReachesEngine() {
        assertFalse(acceptedSipHold("a", { null }) { error("unexpected command") })
        assertFalse(acceptedSipHold("b", { active }) { error("unexpected command") })
    }

    @Test
    fun rejectedRequestIsNotAccepted() {
        assertFalse(acceptedSipHold("a", { active }) { false })
    }

    @Test
    fun acceptedRequestRequiresTheCallToStillExist() {
        var current: UnifiedCallInfo? = active
        assertTrue(acceptedSipHold("a", { current }) {
            current = active.copy(phase = CallPhase.ON_HOLD)
            true
        })
        assertFalse(acceptedSipHold("a", { current }) {
            current = null
            true
        })
    }

    @Test
    fun callbacksCannotBeOverwrittenEvenWhenTheKeyIsReused() {
        // A state refresh under the same key keeps the token authoritative; a
        // vanished call or a different key is rejected.
        var refreshed = active.copy(detailBadge = "Opus")
        assertTrue(acceptedSipHold("a", { refreshed }) {
            refreshed = refreshed.copy(phase = CallPhase.ON_HOLD)
            true
        })
        for (after in listOf(null, active.copy(callId = "b"))) {
            var current: UnifiedCallInfo? = active
            val accepted = acceptedSipHold("a", { current }) {
                current = after
                true
            }
            assertFalse(accepted)
        }
    }

    @Test
    fun requestIsInvokedExactlyOnceForALiveCall() {
        var requests = 0
        assertTrue(acceptedSipHold("a", { active }) { requests++; true })
        assertTrue(acceptedSipHold("a", { active }) { requests++; true })
        assertTrue(requests == 2)
    }
}
