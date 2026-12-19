package org.evensteven.phone.diagnostics

import org.evensteven.phone.model.UnifiedCallInfo

/**
 * Issue #489: pure diff between two consecutive [UnifiedCallInfo] snapshots of
 * one SIP leg, expressed as debug-event signals.
 *
 * Privacy contract: a signal carries only enum names, booleans and field
 * NAMES - never a remote number/name, SAS token, label or any other value.
 * The Android coordinator turns these into [org.evensteven.remotecontrol.EvenStevenEvent]
 * lines through the dispatcher.
 *
 * Field classification (exactly one bucket per change):
 *  - [EvenStevenCallSignal.Mic] for `isMuted`;
 *  - [EvenStevenCallSignal.Route] for the actual route facts
 *    (`audioRoute`, `requestedAudioRoute`, `confirmedAudioRoute`,
 *    `confirmedCaptureAudioRoute`);
 *  - [EvenStevenCallSignal.State] for a phase change and for every other
 *    field (including route AVAILABILITY sets, which are capabilities, not
 *    the route in use).
 */
sealed interface EvenStevenCallSignal {

    /** Which SIP leg this signal belongs to: [LEG_PRIMARY] or [LEG_SECONDARY]. */
    val leg: String

    data class State(
        override val leg: String,
        val phase: String,
        val previousPhase: String?,
        val changed: String?,
    ) : EvenStevenCallSignal

    data class Route(
        override val leg: String,
        val requested: String?,
        val playback: String?,
        val capture: String?,
    ) : EvenStevenCallSignal

    data class Mic(
        override val leg: String,
        val muted: Boolean,
        val available: Boolean?,
    ) : EvenStevenCallSignal

    companion object {
        const val LEG_PRIMARY: String = "primary"
        const val LEG_SECONDARY: String = "secondary"

        /** Terminal pseudo-phase: the model drops the call, the stream still records the end. */
        const val PHASE_ENDED: String = "ENDED"

        /** `changed` token for a newly observed call (first snapshot or replacement). */
        const val CHANGED_STARTED: String = "started"
    }
}

object EvenStevenCallDiff {

    /**
     * Signals observed moving from [previous] to [current] for [leg].
     * [micAvailable] is the engine's mute capability for the mic signal
     * (null = unknown, false = engine cannot apply mute).
     */
    fun diff(
        leg: String,
        previous: UnifiedCallInfo?,
        current: UnifiedCallInfo?,
        micAvailable: Boolean? = null,
    ): List<EvenStevenCallSignal> {
        if (previous == null && current == null) return emptyList()
        if (previous != null && current == null) {
            return listOf(
                EvenStevenCallSignal.State(
                    leg = leg,
                    phase = EvenStevenCallSignal.PHASE_ENDED,
                    previousPhase = previous.phase.name,
                    changed = null,
                )
            )
        }
        if (previous == null && current != null) {
            return listOf(started(leg, current))
        }
        val before = previous ?: return emptyList()
        val after = current ?: return emptyList()
        if (before.callId != after.callId) {
            // Replacement without an intermediate null: one ENDED, one started.
            return listOf(
                EvenStevenCallSignal.State(
                    leg = leg,
                    phase = EvenStevenCallSignal.PHASE_ENDED,
                    previousPhase = before.phase.name,
                    changed = null,
                ),
                started(leg, after),
            )
        }
        val out = ArrayList<EvenStevenCallSignal>(4)
        if (before.phase != after.phase) {
            out += EvenStevenCallSignal.State(
                leg = leg,
                phase = after.phase.name,
                previousPhase = before.phase.name,
                changed = null,
            )
        }
        if (routeChanged(before, after)) {
            out += EvenStevenCallSignal.Route(
                leg = leg,
                requested = after.requestedAudioRoute?.name,
                playback = after.audioRoute.name,
                capture = after.confirmedCaptureAudioRoute?.name,
            )
        }
        if (before.isMuted != after.isMuted) {
            out += EvenStevenCallSignal.Mic(leg = leg, muted = after.isMuted, available = micAvailable)
        }
        for (field in otherFieldChanges(before, after)) {
            out += EvenStevenCallSignal.State(
                leg = leg,
                phase = after.phase.name,
                previousPhase = null,
                changed = field,
            )
        }
        return out
    }

    private fun started(leg: String, call: UnifiedCallInfo): EvenStevenCallSignal.State =
        EvenStevenCallSignal.State(
            leg = leg,
            phase = call.phase.name,
            previousPhase = null,
            changed = EvenStevenCallSignal.CHANGED_STARTED,
        )

    private fun routeChanged(before: UnifiedCallInfo, after: UnifiedCallInfo): Boolean =
        before.audioRoute != after.audioRoute ||
            before.requestedAudioRoute != after.requestedAudioRoute ||
            before.confirmedAudioRoute != after.confirmedAudioRoute ||
            before.confirmedCaptureAudioRoute != after.confirmedCaptureAudioRoute

    /**
     * Every remaining model field, by NAME only. Route availability sets are
     * included here on purpose: they say which routes COULD be used, not which
     * one is.
     */
    private fun otherFieldChanges(before: UnifiedCallInfo, after: UnifiedCallInfo): List<String> =
        buildList {
            fun changed(name: String, differs: Boolean) {
                if (differs) add(name)
            }
            changed("transportType", before.transportType != after.transportType)
            changed("lineId", before.lineId != after.lineId)
            changed("lineLabel", before.lineLabel != after.lineLabel)
            changed("remoteNumber", before.remoteNumber != after.remoteNumber)
            changed("remoteName", before.remoteName != after.remoteName)
            changed("contactPhotoUri", before.contactPhotoUri != after.contactPhotoUri)
            changed("nameSource", before.nameSource != after.nameSource)
            changed("isIncoming", before.isIncoming != after.isIncoming)
            changed("connectedAtMs", before.connectedAtMs != after.connectedAtMs)
            changed("localHold", before.localHold != after.localHold)
            changed("remoteHold", before.remoteHold != after.remoteHold)
            changed("engineCanHold", before.engineCanHold != after.engineCanHold)
            changed("canMerge", before.canMerge != after.canMerge)
            changed("isConference", before.isConference != after.isConference)
            changed("conferenceCount", before.conferenceCount != after.conferenceCount)
            changed("conferenceLegs", before.conferenceLegs != after.conferenceLegs)
            changed("availableRoutes", before.availableRoutes != after.availableRoutes)
            changed("availableCaptureRoutes", before.availableCaptureRoutes != after.availableCaptureRoutes)
            changed("detailBadge", before.detailBadge != after.detailBadge)
            changed("mediaEncryption", before.mediaEncryption != after.mediaEncryption)
            changed("encryptionVerified", before.encryptionVerified != after.encryptionVerified)
            changed("zrtpSasToken", before.zrtpSasToken != after.zrtpSasToken)
            changed("isVideoCall", before.isVideoCall != after.isVideoCall)
            changed("localVideoEnabled", before.localVideoEnabled != after.localVideoEnabled)
            changed("remoteVideoEnabled", before.remoteVideoEnabled != after.remoteVideoEnabled)
            changed("incomingVideoOffer", before.incomingVideoOffer != after.incomingVideoOffer)
            changed("canSwitchCamera", before.canSwitchCamera != after.canSwitchCamera)
            changed("recordState", before.recordState != after.recordState)
            changed("canRecord", before.canRecord != after.canRecord)
            changed("callerNameAllowsName", before.callerNameAllowsName != after.callerNameAllowsName)
        }
}
