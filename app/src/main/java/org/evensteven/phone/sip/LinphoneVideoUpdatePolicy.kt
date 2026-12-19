package org.evensteven.phone.sip

/**
 * #595: pure decisions for the Linphone video toggle.
 *
 * Device evidence (Steve/Shri call 2026-12-19): after the callee answered a
 * video-offered call audio-only, the caller's Video tap logged
 * `Video upgrade send failed rc=-1` (belle-sip: cannot create INVITE while a
 * pending INVITE transaction is PROCEEDING) and still logged
 * `Video enabled (re-INVITE)` with the UI claiming Video ON.
 *
 * Mechanism: the incoming video re-INVITE puts the call in
 * `Call.State.UpdatedByRemote`; the engine defers it (`deferUpdate()`), so the
 * remote INVITE transaction stays pending. `Call.update()` then cannot create
 * a second INVITE in the same dialog and returns -1. The correct action in
 * that state is `Call.acceptUpdate(params)`: it answers the pending update
 * with the requested params, which is exactly the audio->video upgrade.
 *
 * Pure (no Android/SDK types) so the decision and the negotiated-state
 * derivation are unit-testable; [LinphoneEngine] maps liblinphone values in.
 */
internal object LinphoneVideoUpdatePolicy {

    /** What the video toggle must do with the call's INVITE transaction. */
    enum class Action {
        /** A remote update is deferred: accept it with the requested params. */
        ACCEPT_PENDING_UPDATE,

        /** Nothing pending: send a fresh re-INVITE. */
        SEND_UPDATE
    }

    /** A negotiated video state as reported to the UI. */
    data class Negotiated(
        val local: Boolean,
        val remote: Boolean
    )

    fun action(deferredRemoteUpdate: Boolean): Action =
        if (deferredRemoteUpdate) Action.ACCEPT_PENDING_UPDATE else Action.SEND_UPDATE

    /**
     * Derive the negotiated state from the call params: local video needs an
     * enabled video stream we send on plus the camera; remote video needs an
     * enabled stream we receive on.
     */
    fun negotiated(
        videoEnabled: Boolean,
        sendDirection: Boolean,
        recvDirection: Boolean,
        cameraEnabled: Boolean
    ): Negotiated = Negotiated(
        local = videoEnabled && sendDirection && cameraEnabled,
        remote = videoEnabled && recvDirection
    )

    /**
     * State after a failed toggle: local video is OFF whatever the (possibly
     * locally mutated) call params now claim; the remote side keeps only what
     * was negotiated before the attempt.
     */
    fun failed(before: Negotiated): Negotiated =
        Negotiated(local = false, remote = before.remote)
}
