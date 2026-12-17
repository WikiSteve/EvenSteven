package org.evensteven.phone.telecom

/**
 * Pure decision policy for the one-shot cellular audio assert-repair (#166/#177).
 *
 * Android-free: the manager derives [RouteClass] from the raw Telecom route int so
 * unspecified/unknown values stay distinguishable, and passes plain values in.
 *
 * The one-shot assert is consumed only when a repair is actually performed. A clean
 * callback that needs no repair leaves the assert available so a later transient
 * framework mute on the same call can still be repaired exactly once. At most one
 * repair sequence per call.
 */
internal object CellularAudioAssertPolicy {

    /** Route class derived from the raw Telecom CallAudioState route int. */
    enum class RouteClass {
        EARPIECE,
        SPEAKER,
        WIRED_HEADSET,
        BLUETOOTH,
        /** Unspecified/unknown route value; the only class eligible for route repair. */
        UNKNOWN
    }

    /** Actions the manager should take for an ACTIVE-call audio callback. */
    data class Decision(
        val clearMute: Boolean,
        val resetRouteToEarpiece: Boolean,
        val consumeAssert: Boolean
    ) {
        val needsRepair: Boolean get() = clearMute || resetRouteToEarpiece
    }

    /**
     * Decide the assert-repair actions for a call.
     *
     * @param route derived route class (UNKNOWN for any unspecified raw value).
     * @param isMuted current framework mute state.
     * @param bluetoothSupported whether Bluetooth is in the supported route mask.
     * @param userMuteToggled whether the user toggled mute on this call.
     * @param alreadyRepaired whether the one-shot assert was already consumed for this call.
     */
    fun decide(
        route: RouteClass,
        isMuted: Boolean,
        bluetoothSupported: Boolean,
        userMuteToggled: Boolean,
        alreadyRepaired: Boolean
    ): Decision {
        if (alreadyRepaired) {
            return Decision(clearMute = false, resetRouteToEarpiece = false, consumeAssert = false)
        }

        val clearMute = isMuted && !userMuteToggled
        // Only UNKNOWN/unspecified routes are repaired to earpiece. Explicit user/device
        // routes (SPEAKER, WIRED_HEADSET, BLUETOOTH) are never clobbered. The Bluetooth
        // supported-mask exemption is preserved: when BT is supported, do not force earpiece
        // even for an unknown route (a paired headset may be intentional).
        val resetRouteToEarpiece = route == RouteClass.UNKNOWN && !bluetoothSupported

        val needsRepair = clearMute || resetRouteToEarpiece
        return Decision(
            clearMute = clearMute,
            resetRouteToEarpiece = resetRouteToEarpiece,
            consumeAssert = needsRepair
        )
    }
}
