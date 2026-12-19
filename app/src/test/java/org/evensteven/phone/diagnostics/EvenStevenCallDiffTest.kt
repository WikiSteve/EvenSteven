package org.evensteven.phone.diagnostics

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #489 T2: the call-state diff mapper is the only place that decides
 * which model field becomes which event, so it is pinned here - including the
 * privacy rule that a changed VALUE never leaves the model, only its name.
 */
class EvenStevenCallDiffTest {

    private fun call(
        callId: String = "sip-1",
        phase: CallPhase = CallPhase.DIALING,
        remoteNumber: String = "+15551234567",
        remoteName: String = "Alice Example",
        isMuted: Boolean = false,
    ) = UnifiedCallInfo(
        callId = callId,
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Lab Line",
        remoteNumber = remoteNumber,
        remoteName = remoteName,
        isIncoming = false,
        phase = phase,
        isMuted = isMuted,
    )

    @Test
    fun firstSnapshotEmitsStartedOnly() {
        val signals = EvenStevenCallDiff.diff(EvenStevenCallSignal.LEG_PRIMARY, null, call())
        assertEquals(1, signals.size)
        val state = signals.single() as EvenStevenCallSignal.State
        assertEquals(CallPhase.DIALING.name, state.phase)
        assertEquals(null, state.previousPhase)
        assertEquals(EvenStevenCallSignal.CHANGED_STARTED, state.changed)
    }

    @Test
    fun callLeavingModelEmitsEnded() {
        val signals = EvenStevenCallDiff.diff(EvenStevenCallSignal.LEG_PRIMARY, call(phase = CallPhase.ACTIVE), null)
        val state = signals.single() as EvenStevenCallSignal.State
        assertEquals(EvenStevenCallSignal.PHASE_ENDED, state.phase)
        assertEquals(CallPhase.ACTIVE.name, state.previousPhase)
    }

    @Test
    fun unchangedSnapshotEmitsNothing() {
        val current = call(phase = CallPhase.ACTIVE)
        assertTrue(EvenStevenCallDiff.diff(EvenStevenCallSignal.LEG_PRIMARY, current, current).isEmpty())
    }

    @Test
    fun phaseChangeCarriesBothPhaseNames() {
        val signals = EvenStevenCallDiff.diff(
            EvenStevenCallSignal.LEG_PRIMARY,
            call(phase = CallPhase.DIALING),
            call(phase = CallPhase.RINGING)
        )
        val state = signals.single() as EvenStevenCallSignal.State
        assertEquals(CallPhase.RINGING.name, state.phase)
        assertEquals(CallPhase.DIALING.name, state.previousPhase)
    }

    @Test
    fun replacementWithoutNullEmitsEndedThenStarted() {
        val signals = EvenStevenCallDiff.diff(
            EvenStevenCallSignal.LEG_PRIMARY,
            call(callId = "sip-1", phase = CallPhase.ACTIVE),
            call(callId = "sip-2", phase = CallPhase.INCOMING)
        )
        assertEquals(2, signals.size)
        assertEquals(EvenStevenCallSignal.PHASE_ENDED, (signals[0] as EvenStevenCallSignal.State).phase)
        assertEquals(EvenStevenCallSignal.CHANGED_STARTED, (signals[1] as EvenStevenCallSignal.State).changed)
    }

    @Test
    fun muteChangeBecomesMicSignalWithCapability() {
        val signals = EvenStevenCallDiff.diff(
            EvenStevenCallSignal.LEG_PRIMARY,
            call(isMuted = false),
            call(isMuted = true),
            micAvailable = false
        )
        val mic = signals.single() as EvenStevenCallSignal.Mic
        assertTrue(mic.muted)
        assertEquals(false, mic.available)
    }

    @Test
    fun realRouteChangeBecomesRouteSignal() {
        val before = call().copy(audioRoute = org.evensteven.phone.model.AudioRoute.EARPIECE)
        val after = before.copy(
            audioRoute = org.evensteven.phone.model.AudioRoute.SPEAKER,
            requestedAudioRoute = org.evensteven.phone.model.AudioRoute.SPEAKER,
            confirmedCaptureAudioRoute = org.evensteven.phone.model.AudioRoute.SPEAKER
        )
        val route = EvenStevenCallDiff.diff(EvenStevenCallSignal.LEG_PRIMARY, before, after)
            .single() as EvenStevenCallSignal.Route
        assertEquals("SPEAKER", route.playback)
        assertEquals("SPEAKER", route.requested)
        assertEquals("SPEAKER", route.capture)
    }

    @Test
    fun routeAvailabilityIsAStateChangeNotARouteChange() {
        val before = call()
        val after = before.copy(availableRoutes = before.availableRoutes + org.evensteven.phone.model.AudioRoute.BLUETOOTH)
        val state = EvenStevenCallDiff.diff(EvenStevenCallSignal.LEG_PRIMARY, before, after)
            .single() as EvenStevenCallSignal.State
        assertEquals("availableRoutes", state.changed)
    }

    @Test
    fun changedValuesNeverLeaveTheModelOnlyNames() {
        val before = call(remoteNumber = "+15551234567", remoteName = "Alice Example")
        val after = before.copy(
            remoteNumber = "+15559876543",
            remoteName = "Bob Other",
            zrtpSasToken = "1234"
        )
        val changed = EvenStevenCallDiff.diff(EvenStevenCallSignal.LEG_PRIMARY, before, after)
            .filterIsInstance<EvenStevenCallSignal.State>()
            .mapNotNull { it.changed }
        assertEquals(listOf("remoteNumber", "remoteName", "zrtpSasToken"), changed)
        assertFalse(changed.any { it.contains("555") || it.contains("Alice") })
    }

    @Test
    fun secondaryLegKeepsItsLegIdentity() {
        val signals = EvenStevenCallDiff.diff(
            EvenStevenCallSignal.LEG_SECONDARY,
            call(isMuted = false),
            call(isMuted = true)
        )
        assertEquals(EvenStevenCallSignal.LEG_SECONDARY, signals.single().leg)
    }
}
