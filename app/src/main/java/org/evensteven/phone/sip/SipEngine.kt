package org.evensteven.phone.sip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus

interface VoipEngineListener {
    fun onRegistrationChanged(status: AccountStatus)
    fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean = false,
        hasDisplayName: Boolean = false
    )
    fun onCallRinging(callKey: String, earlyMedia: Boolean)
    fun onCallConnected(callKey: String, codecName: String)
    fun onCallEnded(callKey: String, reason: String)
    fun onRemoteHoldChanged(callKey: String, onHold: Boolean)
    /**
     * Engine-reported LOCAL hold/resume for [callKey]. Remote hold stays on
     * [onRemoteHoldChanged]; implementations must never route one into the other.
     */
    fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) = Unit
    fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String
    ) = Unit
    fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean
    ) = Unit
    fun onAudioDevicesChanged()
    /**
     * Engine-classified audio route for [callKey] after applying [requested].
     * [playback] and [capture] are route classes only (never device names or
     * addresses); null means that side could not be confirmed. Implementations
     * must ignore reports for a call they no longer own.
     */
    fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?
    ) = Unit
    fun onSipLog(line: String)
    fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String
    ) = Unit
    fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String
    ) = Unit
}

/** Main-thread SIP contract. Call keys remain scoped to one engine instance. */
interface SipEngine {
    fun getAudioCodecs(): List<AudioCodecInfo>
    fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>)
    fun sendSipMessage(accountId: String, target: String, body: String): String?
    fun syncAccounts(list: List<SipAccount>)
    fun refreshRegistrations()
    fun onAppForeground()
    fun onNetworkAvailable()
    fun onPushWake()
    fun removeAll()
    /**
     * Issue #46: terminally close this engine instance, as distinct
     * from [removeAll] (the account reset, which stays RUNNING; see
     * [EngineLifecycle]). One-shot contract: a closed instance is
     * never restarted — CLOSED is terminal in [EngineLifecycle], and
     * starting fresh means constructing a new instance.
     *
     * Returns true only when this instance is now terminally closed;
     * a repeat call on an engine that implements this also returns
     * true (idempotent). Returns false when shutdown is not
     * implemented or could not complete: the coordinator must then
     * abort disposal and keep the old engine rather than replacing
     * a still-live native engine. Default off (issue #46 staging):
     * engines without a verified implementation return false.
     */
    fun shutdown(): Boolean = false
    fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean = false,
        onCreated: (String) -> Unit = {}
    ): String?
    fun answer(key: String, withVideo: Boolean = false)
    fun setVideoWindows(remoteView: Any?, previewView: Any?)
    fun setVideoEnabled(key: String, enabled: Boolean)
    fun respondToRemoteVideoUpgrade(key: String, accept: Boolean)
    fun switchCamera(): Boolean
    fun canSwitchCamera(): Boolean
    fun verifyZrtpSas(key: String, verified: Boolean)
    /** True means the request was accepted. Call termination can be asynchronous. */
    fun decline(key: String, busy: Boolean = false): Boolean
    fun hangup(key: String): Boolean
    fun hasCall(key: String): Boolean
    /** Deliver a missed end if known. Return true only for a positively identified live call. */
    fun reconcileEnd(key: String): Boolean = false
    fun getCallStats(key: String): SipCallStatsSnapshot?
    fun setMute(muted: Boolean)
    /** Returns true only when the native hold command was accepted for the live call. */
    fun setHold(key: String, hold: Boolean): Boolean

    /**
     * Issue #60 S2 recording staging, default-off and unconsumed by the UI
     * or coordinator in this change: the defaults fail closed. Implementations
     * must return true only for engine-confirmed recording state (never on a
     * merely requested start), and any future persistent indicator must
     * follow that confirmed state. On-device behaviour is unverified.
     */
    fun canRecordCall(): Boolean = false

    /** Staged default-off; see [canRecordCall]. [path] is the store-chosen file. */
    fun startRecording(key: String, path: String): Boolean = false

    /** Staged default-off; see [canRecordCall]. */
    fun stopRecording(key: String): Boolean = false
    /**
     * Issue #59 staging, unconsumed: merge the given live calls into a
     * conference. True only when the engine accepted the request.
     * Default off — an engine without a verified conference
     * implementation returns false. The Linphone implementation is
     * unverified on device.
     */
    fun mergeIntoConference(keys: List<String>): Boolean = false
    /**
     * Issue #59 staging, unconsumed: remove one live call from a
     * conference. True only when the engine accepted the request.
     * Default off; the Linphone implementation is unverified on device.
     */
    fun removeParticipant(key: String): Boolean = false
    fun sendDtmf(key: String, digit: Char)
    fun setAudioRoute(key: String?, route: AudioRoute)
    fun availableRoutes(): Set<AudioRoute>
    fun currentRoute(key: String?): AudioRoute?
}
