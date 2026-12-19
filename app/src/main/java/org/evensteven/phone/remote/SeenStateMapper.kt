package org.evensteven.phone.remote

import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.remotecontrol.SeenAccountSummary
import org.evensteven.remotecontrol.SeenCallState
import org.evensteven.remotecontrol.SeenLineSummary
import org.evensteven.remotecontrol.SeenPathProfile

/**
 * Repository/ViewModel state -> canonical seen DTO meta fields (#489 W2).
 *
 * Pure mapping over core-model values (no Android, no Compose): the
 * registry capture path reads the `StateFlow.value`s on
 * [org.evensteven.phone.EvenStevenApp] repositories and calls these
 * functions, so every `seen` payload carries lines + registration,
 * call state (incl. audio route), and the path profile next to the
 * semantics tree. Password-shaped account fields are never mapped.
 */
internal object SeenStateMapper {

    fun accounts(
        accounts: List<SipAccount>,
        statuses: Map<String, AccountStatus>,
    ): List<SeenAccountSummary> = accounts.map { account ->
        val status = statuses[account.id]
        SeenAccountSummary(
            id = account.id,
            label = account.effectiveLabel,
            registrationState = (status?.state ?: RegistrationState.UNREGISTERED).name,
            transport = account.transport.name,
            enabled = account.enabled,
            detail = status?.detail?.takeIf { it.isNotBlank() },
            signalingProxyType = account.signalingProxyType.name,
            mediaRelayPolicy = account.mediaRelayPolicy.name,
            useEmbeddedTailscale = account.useEmbeddedTailscale,
        )
    }

    fun lines(
        snapshot: AvailableLinesSnapshot,
        selectedLineId: CallLineId?,
    ): List<SeenLineSummary> {
        val resolvedSelected: CallLineId.Sim? = when (selectedLineId) {
            is CallLineId.LegacySim ->
                resolveLegacy(selectedLineId, snapshot.sims.map { it.id })
            else -> null
        }

        fun isSelected(lineId: CallLineId): Boolean = when (selectedLineId) {
            null -> false
            is CallLineId.LegacySim -> lineId == resolvedSelected
            else -> lineId == selectedLineId
        }

        val simLines = snapshot.sims.map { sim ->
            SeenLineSummary(
                kind = "sim",
                id = sim.id.storageKey,
                label = sim.effectiveLabel,
                selected = isSelected(sim.id),
                registrationState = null,
                phoneNumber = sim.phoneNumber.takeIf { it.isNotBlank() },
            )
        }
        val sipLines = snapshot.sips.map { sip ->
            SeenLineSummary(
                kind = "sip",
                id = sip.id.storageKey,
                label = sip.effectiveLabel,
                selected = isSelected(sip.id),
                registrationState = sip.registrationState.name,
                phoneNumber = sip.username.takeIf { it.isNotBlank() },
            )
        }
        return simLines + sipLines
    }

    fun callState(state: UnifiedCallState): SeenCallState? {
        val primary = state.primaryCall ?: return null
        val activeCount = 1 + if (state.secondaryCall != null) 1 else 0
        // Caller-name presentation policy: when the name may not show,
        // the seen peer label is the number only (same rule the UI uses).
        val peerLabel = if (
            primary.callerNameAllowsName && primary.remoteName.isNotBlank()
        ) {
            primary.remoteName
        } else {
            primary.remoteNumber
        }
        return SeenCallState(
            activeCallCount = activeCount,
            state = primary.phase.name,
            transport = primary.transportType.name,
            peerLabel = peerLabel.takeIf { it.isNotBlank() },
            muted = primary.isMuted,
            speaker = primary.audioRoute == AudioRoute.SPEAKER,
            held = primary.isOnHold,
            audioRoute = primary.audioRoute.name,
            confirmedAudioRoute = primary.confirmedAudioRoute?.name,
            // Sorted: the source is a Set, and the seen JSON must be stable.
            availableRoutes = primary.availableRoutes.map { it.name }.sorted(),
            lineLabel = primary.lineLabel.takeIf { it.isNotBlank() },
            isVideo = primary.isVideoCall,
            canSendDtmf = primary.canSendDtmf,
            secondaryState = state.secondaryCall?.phase?.name,
        )
    }

    fun pathProfile(
        settings: AppSettings,
        embeddedTailscaleState: String?,
    ): SeenPathProfile = SeenPathProfile(
        embeddedTailscaleEnabled = settings.embeddedTailscaleEnabled,
        embeddedTailscaleState = embeddedTailscaleState,
        forceEmergencyViaSim = settings.forceEmergencyViaSim,
    )

    fun selectedLineKey(selectedLineId: CallLineId?): String? =
        selectedLineId?.storageKey
}
