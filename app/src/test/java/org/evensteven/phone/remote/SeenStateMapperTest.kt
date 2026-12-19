package org.evensteven.phone.remote

import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #489 W2: repository state -> seen DTO meta mapping. JVM unit test over
 * core-model values (no Android runtime): lines + registration, call
 * state incl. audio route, accounts path fields, selected-line rules.
 */
class SeenStateMapperTest {

    private val simId = CallLineId.Sim(
        packageName = "com.android.phone",
        componentClassName = "TelephonyConnectionService",
        handleId = "3",
        userId = 0,
    )

    private fun sipAccount(id: String = "acc-1") = SipAccount(
        id = id,
        displayName = "Work",
        username = "600",
        password = "secret-must-not-leak",
        domain = "pbx.example",
        transport = SipTransport.TLS,
        signalingProxyType = SignalingProxyType.SOCKS5,
        mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
        useEmbeddedTailscale = true,
    )

    private fun linesSnapshot() = AvailableLinesSnapshot(
        sims = listOf(
            SimLineDescriptor(
                id = simId,
                slotIndex = 0,
                systemLabel = "SIM 1",
                phoneNumber = "+19025550100",
            ),
        ),
        sips = listOf(
            SipLineDescriptor(
                accountId = "acc-1",
                displayName = "Work",
                username = "600",
                domain = "pbx.example",
                enabled = true,
                registrationState = RegistrationState.REGISTERED,
                registrationDetail = "ok",
            ),
        ),
    )

    @Test
    fun accountsMapRegistrationPathAndNeverPassword() {
        val mapped = SeenStateMapper.accounts(
            accounts = listOf(sipAccount()),
            statuses = mapOf(
                "acc-1" to AccountStatus(
                    accountId = "acc-1",
                    state = RegistrationState.REGISTERED,
                    detail = "ok 200",
                ),
            ),
        )
        assertEquals(1, mapped.size)
        val account = mapped.single()
        assertEquals("Work", account.label)
        assertEquals("REGISTERED", account.registrationState)
        assertEquals("TLS", account.transport)
        assertEquals("ok 200", account.detail)
        assertEquals("SOCKS5", account.signalingProxyType)
        assertEquals("RELAY_ONLY", account.mediaRelayPolicy)
        assertTrue(account.useEmbeddedTailscale)
        assertTrue(account.enabled)
        // The mapper output is the whole seen surface: no password field
        // exists on the DTO, and the secret string appears nowhere.
        assertFalse(account.toString().contains("secret-must-not-leak"))
    }

    @Test
    fun accountsWithoutStatusDefaultUnregistered() {
        val mapped = SeenStateMapper.accounts(listOf(sipAccount()), emptyMap())
        assertEquals("UNREGISTERED", mapped.single().registrationState)
        assertNull(mapped.single().detail)
    }

    @Test
    fun linesMapSimAndSipWithSelectionByStorageKey() {
        val snapshot = linesSnapshot()
        val sipSelected = SeenStateMapper.lines(
            snapshot,
            CallLineId.Sip("acc-1"),
        )
        assertEquals(2, sipSelected.size)
        val sim = sipSelected.first { it.kind == "sim" }
        val sip = sipSelected.first { it.kind == "sip" }
        assertEquals(simId.storageKey, sim.id)
        assertFalse(sim.selected)
        assertTrue(sip.selected)
        assertEquals("REGISTERED", sip.registrationState)
        assertEquals("600", sip.phoneNumber)

        val simSelected = SeenStateMapper.lines(snapshot, simId)
        assertTrue(simSelected.first { it.kind == "sim" }.selected)
        assertFalse(simSelected.first { it.kind == "sip" }.selected)

        // Legacy selected key resolves unique-only to the full sim id.
        val legacy = CallLineId.LegacySim(simId.componentClassName, simId.handleId)
        val legacyLines = SeenStateMapper.lines(snapshot, legacy)
        assertTrue(legacyLines.first { it.kind == "sim" }.selected)

        val none = SeenStateMapper.lines(snapshot, null)
        assertTrue(none.none { it.selected })
    }

    @Test
    fun callStateMapsAudioRoutesPhasesAndPeerLabelPolicy() {
        val primary = UnifiedCallInfo(
            callId = "c1",
            transportType = CallTransportType.SIP,
            lineId = CallLineId.Sip("acc-1"),
            lineLabel = "Work",
            remoteNumber = "600",
            remoteName = "Front Desk",
            isIncoming = false,
            phase = CallPhase.ACTIVE,
            isMuted = true,
            audioRoute = AudioRoute.BLUETOOTH,
            availableRoutes = setOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH),
            confirmedAudioRoute = AudioRoute.BLUETOOTH,
            isVideoCall = true,
        )
        val state = UnifiedCallState(
            primaryCall = primary,
            secondaryCall = SecondaryCallInfo(
                callId = "c2",
                transportType = CallTransportType.CELLULAR,
                remoteName = "",
                remoteNumber = "9025550100",
                phase = CallPhase.RINGING,
                lineLabel = "SIM 1",
            ),
        )
        val mapped = SeenStateMapper.callState(state)
        checkNotNull(mapped)
        assertEquals(2, mapped.activeCallCount)
        assertEquals("ACTIVE", mapped.state)
        assertEquals("SIP", mapped.transport)
        assertEquals("Front Desk", mapped.peerLabel)
        assertTrue(mapped.muted)
        assertFalse(mapped.speaker)
        assertEquals("BLUETOOTH", mapped.audioRoute)
        assertEquals("BLUETOOTH", mapped.confirmedAudioRoute)
        assertEquals(listOf("BLUETOOTH", "SPEAKER"), mapped.availableRoutes)
        assertEquals("Work", mapped.lineLabel)
        assertTrue(mapped.isVideo)
        assertTrue(mapped.canSendDtmf)
        assertEquals("RINGING", mapped.secondaryState)
    }

    @Test
    fun callStatePeerLabelFallsBackToNumberWhenNameNotAllowed() {
        val primary = UnifiedCallInfo(
            callId = "c1",
            transportType = CallTransportType.CELLULAR,
            lineId = simId,
            lineLabel = "SIM 1",
            remoteNumber = "9025550100",
            remoteName = "Hidden Name",
            isIncoming = true,
            phase = CallPhase.INCOMING,
            callerNameAllowsName = false,
        )
        val mapped = SeenStateMapper.callState(UnifiedCallState(primaryCall = primary))
        checkNotNull(mapped)
        assertEquals("9025550100", mapped.peerLabel)
        assertEquals(1, mapped.activeCallCount)
        assertNull(mapped.secondaryState)
        assertFalse(mapped.canSendDtmf)
    }

    @Test
    fun callStateNullWhenNoPrimaryCall() {
        assertNull(SeenStateMapper.callState(UnifiedCallState()))
    }

    @Test
    fun pathProfileAndSelectedKeyMapFromSettings() {
        val settings = AppSettings(
            embeddedTailscaleEnabled = true,
            forceEmergencyViaSim = false,
            selectedLineId = CallLineId.Sip("acc-1"),
            sipEngineChoiceRaw = "baresip",
        )
        val profile = SeenStateMapper.pathProfile(settings, "RUNNING")
        assertTrue(profile.embeddedTailscaleEnabled)
        assertEquals("RUNNING", profile.embeddedTailscaleState)
        assertFalse(profile.forceEmergencyViaSim)
        assertEquals("sip:acc-1", SeenStateMapper.selectedLineKey(settings.selectedLineId))
        assertNull(SeenStateMapper.selectedLineKey(null))
    }
}
