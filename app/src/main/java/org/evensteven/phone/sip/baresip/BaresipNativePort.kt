package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus

/**
 * Testable seam between [BaresipSipEngine] and a baresip build.
 *
 * A native binding must mint a unique call ID for every call, even when
 * libbaresip recycles a pointer. Capture that ID when queuing each callback.
 * Deliver callbacks on the engine thread. Only registration may report
 * inline. Queue all other callbacks until the initiating method returns.
 * Never log account credentials or relay raw SIP traces to the UI.
 *
 * The real implementation would bind libbaresip (JNI or a CLI/control socket);
 * JVM tests inject a fake. Only the EvenSteven model types are used - there are
 * no parallel engine/model types in this module.
 */
interface BaresipNativePort {

    /** What this baresip build actually provides. A missing capability must fail, never degrade. */
    data class Capabilities(
        val tls: Boolean = false,
        val srtp: Boolean = false,
        val dtls: Boolean = false,
        val zrtp: Boolean = false,
        val video: Boolean = false,
        val messaging: Boolean = false,
        val callStats: Boolean = false,
        val zrtpSas: Boolean = false,
    )

    data class Config(
        val userAgent: String = "EvenSteven",
        val dataDir: String? = null,
    )

    /** baresip account fields derived from a real [org.evensteven.phone.model.SipAccount]. */
    data class Account(
        val id: String,
        val uri: String,
        val authUser: String,
        val password: String,
        val transport: SipTransport,
        val mediaEncryption: SipMediaEncryption,
        val mediaEncryptionMandatory: Boolean,
        val outboundProxy: String?,
        val registerExpirySec: Int,
        val keepAliveIntervalSec: Int,
        val port: Int,
    ) {
        override fun toString() = "Account(redacted)"
    }

    data class Codec(
        val key: String,
        val mimeType: String,
        val clockRate: Int,
        val channels: Int,
        val enabled: Boolean,
        val description: String = "",
    )

    data class CallStats(
        val remotePeer: String,
        val sipCallId: String,
        val audioCodec: String,
        val audioSampleRateHz: Int,
        val videoCodec: String,
        val encryption: String,
        val downloadKbps: Float,
        val uploadKbps: Float,
        val packetsRecv: Int,
        val packetsSent: Int,
        val bytesRecv: Int,
        val bytesSent: Int,
        val lossRateRxPercent: Float,
        val lossRateTxPercent: Float,
        val discardedPackets: Int,
        val jitterMs: Float,
        val roundTripMs: Float,
    )

    /** Features a particular baresip build may not provide. */
    enum class Feature {
        VIDEO_CALL,
        VIDEO_WINDOWS,
        VIDEO_ENABLE,
        VIDEO_UPGRADE,
        CAMERA_SWITCH,
        ZRTP_SAS,
        SIP_MESSAGE,
        CALL_STATS,
    }

    /** Explicit native outcome. */
    sealed interface Result {
        data class Ok(val value: String? = null) : Result
        data class Unsupported(val feature: Feature) : Result
        data class Error(val code: Int, val message: String) : Result
    }

    /** Events pushed from baresip event handlers into the adapter. */
    sealed interface Event {
        data class Registration(
            val accountId: String,
            val attemptId: Long,
            val state: RegistrationState,
            val detail: String = "",
        ) : Event

        data class IncomingCall(
            val callId: String,
            val accountId: String,
            val number: String,
            val name: String,
            val hasVideoOffer: Boolean = false,
        ) : Event

        data class CallRinging(val callId: String, val earlyMedia: Boolean) : Event
        data class CallConnected(val callId: String, val codecName: String) : Event
        data class CallEnded(val callId: String, val reason: String) : Event
        data class RemoteHold(val callId: String, val onHold: Boolean) : Event

        data class Encryption(
            val callId: String,
            val encryption: SipMediaEncryption,
            val verified: Boolean = false,
            val sasToken: String = "",
        ) : Event

        data class VideoState(
            val callId: String,
            val localVideoEnabled: Boolean,
            val remoteVideoEnabled: Boolean,
            val incomingVideoOffer: Boolean,
            val canSwitchCamera: Boolean,
        ) : Event

        data object AudioDevicesChanged : Event
        data class SipLog(val line: String) : Event

        data class MessageReceived(
            val accountId: String,
            val fromAddress: String,
            val fromName: String,
            val body: String,
            val messageId: String,
        ) : Event

        data class MessageState(
            val messageId: String,
            val status: VoipMessageStatus,
            val errorDetail: String = "",
        ) : Event
    }

    fun capabilities(): Capabilities
    fun initialize(config: Config): Result
    fun shutdown()

    // ---- account lifecycle ----
    fun addAccount(account: Account): Result
    fun updateAccount(account: Account): Result
    fun removeAccount(accountId: String): Result
    /**
     * Capture [attemptId] with the native request and echo it on every Registration
     * callback, including inline callbacks. Never look it up by account at delivery.
     */
    fun register(accountId: String, refresh: Boolean, attemptId: Long): Result

    // ---- call lifecycle ----
    fun makeCall(accountId: String, target: String, video: Boolean): Result
    fun answer(callId: String, video: Boolean): Result
    fun decline(callId: String, busy: Boolean): Result
    fun hangup(callId: String): Result
    fun hold(callId: String, hold: Boolean): Result
    fun setMute(muted: Boolean): Result
    fun sendDtmf(callId: String, digit: Char): Result

    // ---- audio / video ----
    fun setAudioRoute(route: AudioRoute): Result
    fun availableRoutes(): Set<AudioRoute>
    fun currentRoute(callId: String?): AudioRoute?
    fun callStats(callId: String): CallStats?
    fun setVideoEnabled(callId: String, enabled: Boolean): Result
    fun setVideoWindows(remoteView: Any?, previewView: Any?): Result
    fun respondToVideoUpgrade(callId: String, accept: Boolean): Result
    fun switchCamera(): Result
    fun canSwitchCamera(): Boolean
    fun verifyZrtpSas(callId: String, verified: Boolean): Result

    // ---- messaging / codecs / events ----
    fun sendMessage(accountId: String, target: String, body: String): Result
    fun audioCodecs(): List<Codec>
    fun applyCodecPreferences(preferences: List<AudioCodecPreference>)
    fun setEventListener(listener: (Event) -> Unit)
}
