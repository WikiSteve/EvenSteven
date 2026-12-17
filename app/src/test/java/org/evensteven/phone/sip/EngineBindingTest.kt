package org.evensteven.phone.sip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins issue #46 fix C: EngineBinding forwards all 14 listener
 * callbacks only while its engine instance is current, and drops
 * every callback silently after invalidation.
 */
class EngineBindingTest {

    private class RecordingListener : VoipEngineListener {
        val calls = mutableListOf<String>()

        override fun onRegistrationChanged(status: AccountStatus) {
            calls += "onRegistrationChanged:${status.accountId}:${status.state}"
        }

        override fun onIncomingCall(
            callKey: String,
            accountId: String,
            number: String,
            name: String,
            hasVideoOffer: Boolean,
            hasDisplayName: Boolean,
        ) {
            calls += "onIncomingCall:$callKey:$accountId:$number:$name:$hasVideoOffer:$hasDisplayName"
        }

        override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
            calls += "onCallRinging:$callKey:$earlyMedia"
        }

        override fun onCallConnected(callKey: String, codecName: String) {
            calls += "onCallConnected:$callKey:$codecName"
        }

        override fun onCallEnded(callKey: String, reason: String) {
            calls += "onCallEnded:$callKey:$reason"
        }

        override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
            calls += "onRemoteHoldChanged:$callKey:$onHold"
        }

        override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
            calls += "onSipLocalHoldChanged:$callKey:$onHold"
        }

        override fun onCallEncryptionChanged(
            callKey: String,
            encryption: SipMediaEncryption,
            verified: Boolean,
            sasToken: String,
        ) {
            calls += "onCallEncryptionChanged:$callKey:$encryption:$verified:$sasToken"
        }

        override fun onCallVideoStateChanged(
            callKey: String,
            localVideoEnabled: Boolean,
            remoteVideoEnabled: Boolean,
            incomingVideoOffer: Boolean,
            canSwitchCamera: Boolean,
        ) {
            calls += "onCallVideoStateChanged:$callKey:$localVideoEnabled:$remoteVideoEnabled:" +
                "$incomingVideoOffer:$canSwitchCamera"
        }

        override fun onAudioDevicesChanged() {
            calls += "onAudioDevicesChanged"
        }

        override fun onAudioRouteReported(
            callKey: String,
            requested: AudioRoute,
            playback: AudioRoute?,
            capture: AudioRoute?,
        ) {
            calls += "onAudioRouteReported:$callKey:$requested:$playback:$capture"
        }

        override fun onSipLog(line: String) {
            calls += "onSipLog:$line"
        }

        override fun onSipMessageReceived(
            accountId: String,
            fromAddress: String,
            fromName: String,
            body: String,
            messageId: String,
        ) {
            calls += "onSipMessageReceived:$accountId:$fromAddress:$fromName:$body:$messageId"
        }

        override fun onSipMessageStateChanged(
            messageId: String,
            status: VoipMessageStatus,
            errorDetail: String,
        ) {
            calls += "onSipMessageStateChanged:$messageId:$status:$errorDetail"
        }
    }

    private fun fireAll(binding: VoipEngineListener) {
        binding.onRegistrationChanged(AccountStatus("acc-1", RegistrationState.REGISTERED, "OK"))
        binding.onIncomingCall("key-1", "acc-1", "+15551234", "Bob", hasVideoOffer = true, hasDisplayName = true)
        binding.onCallRinging("key-1", earlyMedia = true)
        binding.onCallConnected("key-1", "opus")
        binding.onCallEnded("key-1", "normal")
        binding.onRemoteHoldChanged("key-1", onHold = true)
        binding.onSipLocalHoldChanged("key-1", onHold = true)
        binding.onCallEncryptionChanged("key-1", SipMediaEncryption.SRTP, verified = true, sasToken = "sas")
        binding.onCallVideoStateChanged("key-1", localVideoEnabled = true, remoteVideoEnabled = false, incomingVideoOffer = true, canSwitchCamera = true)
        binding.onAudioDevicesChanged()
        binding.onAudioRouteReported("key-1", AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, null)
        binding.onSipLog("a log line")
        binding.onSipMessageReceived("acc-1", "sip:bob@example.com", "Bob", "hello", "msg-1")
        binding.onSipMessageStateChanged("msg-1", VoipMessageStatus.DELIVERED, "")
    }

    private val expectedForwarded = listOf(
        "onRegistrationChanged:acc-1:REGISTERED",
        "onIncomingCall:key-1:acc-1:+15551234:Bob:true:true",
        "onCallRinging:key-1:true",
        "onCallConnected:key-1:opus",
        "onCallEnded:key-1:normal",
        "onRemoteHoldChanged:key-1:true",
        "onSipLocalHoldChanged:key-1:true",
        "onCallEncryptionChanged:key-1:SRTP:true:sas",
        "onCallVideoStateChanged:key-1:true:false:true:true",
        "onAudioDevicesChanged",
        "onAudioRouteReported:key-1:BLUETOOTH:BLUETOOTH:null",
        "onSipLog:a log line",
        "onSipMessageReceived:acc-1:sip:bob@example.com:Bob:hello:msg-1",
        "onSipMessageStateChanged:msg-1:DELIVERED:",
    )

    @Test
    fun forwardsAllFourteenCallbacksWhenCurrent() {
        val delegate = RecordingListener()
        val binding = EngineBinding(delegate) { true }
        fireAll(binding)
        assertEquals(expectedForwarded, delegate.calls)
    }

    @Test
    fun dropsEveryCallbackAfterInvalidationIncludingRegistrationIncomingMessageAndLog() {
        val delegate = RecordingListener()
        var current = true
        val binding = EngineBinding(delegate) { current }
        fireAll(binding)
        assertEquals(expectedForwarded, delegate.calls)

        current = false
        fireAll(binding)
        assertEquals(
            "no callback (registration/incoming/message/log included) may reach the delegate after invalidation",
            expectedForwarded,
            delegate.calls,
        )
    }

    @Test
    fun isCurrentIsEvaluatedPerCallbackNotCachedAtConstruction() {
        val delegate = RecordingListener()
        var current = false
        val binding = EngineBinding(delegate) { current }
        fireAll(binding)
        assertEquals(emptyList<String>(), delegate.calls)

        current = true
        fireAll(binding)
        assertEquals(expectedForwarded, delegate.calls)
    }
}
