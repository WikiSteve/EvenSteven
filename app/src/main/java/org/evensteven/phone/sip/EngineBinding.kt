package org.evensteven.phone.sip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus

/**
 * Listener invalidation wrapper (issue #46, fix C).
 *
 * Forwards every [VoipEngineListener] callback to [delegate] only
 * while [isCurrent] is true; once the owning engine instance is no
 * longer current, every callback is dropped silently (no log: a
 * dropped callback must never mutate replacement state or spam the
 * replacement's log stream). [isCurrent] is evaluated per callback,
 * never cached at construction.
 *
 * Wiring point (NOT wired by this change; coordinator disposal is
 * fix D, deferred): `UnifiedCallCoordinator.ensureEngine` captures
 * the constructed engine instance per construction and passes
 * `EngineBinding(this) { engine === owner }` to the factory instead
 * of the coordinator itself, following the identity precedent in
 * `requestSipEnd`.
 *
 * Shutdown ordering requirement: a binding must be invalidated only
 * AFTER the old engine's [SipEngine.shutdown] has returned true, so
 * the legitimate final onCallEnded emitted while shutdown terminates
 * calls still flows to the delegate. Invalidating first would
 * swallow those final ends.
 */
class EngineBinding(
    private val delegate: VoipEngineListener,
    private val isCurrent: () -> Boolean,
) : VoipEngineListener {

    override fun onRegistrationChanged(status: AccountStatus) {
        if (isCurrent()) delegate.onRegistrationChanged(status)
    }

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
    ) {
        if (isCurrent()) {
            delegate.onIncomingCall(callKey, accountId, number, name, hasVideoOffer, hasDisplayName)
        }
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        if (isCurrent()) delegate.onCallRinging(callKey, earlyMedia)
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        if (isCurrent()) delegate.onCallConnected(callKey, codecName)
    }

    override fun onCallEnded(callKey: String, reason: String) {
        if (isCurrent()) delegate.onCallEnded(callKey, reason)
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        if (isCurrent()) delegate.onRemoteHoldChanged(callKey, onHold)
    }

    override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
        if (isCurrent()) delegate.onSipLocalHoldChanged(callKey, onHold)
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String,
    ) {
        if (isCurrent()) delegate.onCallEncryptionChanged(callKey, encryption, verified, sasToken)
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
    ) {
        if (isCurrent()) {
            delegate.onCallVideoStateChanged(
                callKey, localVideoEnabled, remoteVideoEnabled, incomingVideoOffer, canSwitchCamera,
            )
        }
    }

    override fun onAudioDevicesChanged() {
        if (isCurrent()) delegate.onAudioDevicesChanged()
    }

    override fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?,
    ) {
        if (isCurrent()) delegate.onAudioRouteReported(callKey, requested, playback, capture)
    }

    override fun onSipLog(line: String) {
        if (isCurrent()) delegate.onSipLog(line)
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String,
    ) {
        if (isCurrent()) delegate.onSipMessageReceived(accountId, fromAddress, fromName, body, messageId)
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String,
    ) {
        if (isCurrent()) delegate.onSipMessageStateChanged(messageId, status, errorDetail)
    }
}
