package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.sip.VoipEngineListener

/** Recording implementation of the real VoipEngineListener. */
class RecordingVoipListener : VoipEngineListener {
    val registrations = mutableListOf<AccountStatus>()
    val incoming = mutableListOf<String>()
    val ringing = mutableListOf<String>()
    val connected = mutableListOf<String>()
    val ended = mutableListOf<String>()
    val remoteHold = mutableListOf<Pair<String, Boolean>>()
    val localHold = mutableListOf<Pair<String, Boolean>>()
    val encryptions = mutableListOf<Triple<String, SipMediaEncryption, Boolean>>()
    val videoStates = mutableListOf<String>()
    val audioDevices = mutableListOf<Unit>()
    val audioRouteReports = mutableListOf<String>()
    val logs = mutableListOf<String>()
    val messages = mutableListOf<String>()
    val messageStates = mutableListOf<String>()

    override fun onRegistrationChanged(status: AccountStatus) {
        registrations += status
    }

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
    ) {
        incoming += "$callKey:$accountId:$number:$name:$hasVideoOffer"
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        ringing += "$callKey:$earlyMedia"
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        connected += "$callKey:$codecName"
    }

    override fun onCallEnded(callKey: String, reason: String) {
        ended += "$callKey:$reason"
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        remoteHold += callKey to onHold
    }

    override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
        localHold += callKey to onHold
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String,
    ) {
        encryptions += Triple(callKey, encryption, verified)
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
    ) {
        videoStates += "$callKey:$localVideoEnabled:$remoteVideoEnabled:$incomingVideoOffer:$canSwitchCamera"
    }

    override fun onAudioDevicesChanged() {
        audioDevices += Unit
    }

    override fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?,
    ) {
        audioRouteReports += "$callKey:$requested:$playback:$capture"
    }

    override fun onSipLog(line: String) {
        logs += line
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String,
    ) {
        messages += "$accountId:$fromAddress:$fromName:$body:$messageId"
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String,
    ) {
        messageStates += "$messageId:$status:$errorDetail"
    }
}
