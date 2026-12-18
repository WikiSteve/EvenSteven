package org.evensteven.phone.sip.baresip

import java.util.concurrent.atomic.AtomicLong
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.SignalingProxyType

/**
 * Testable seam between [BaresipSipEngine] and a baresip build.
 *
 * A native binding must mint a unique call ID for every call, even when
 * libbaresip recycles a pointer. Capture that ID when queuing each callback.
 * Deliver callbacks on the engine thread. Only registration may report
 * inline. Queue all other callbacks until the initiating method returns.
 * Never log account credentials or relay raw SIP traces to the UI.
 *
 * Call epochs (#45 F3): every call-scoped event also carries an `epoch`
 * minted once per native dialog incarnation by the port (see
 * [mintCallEpoch]). The value is captured when the callback is queued, never
 * looked up at delivery, and never reset: a port can outlive an engine
 * instance. A recycled native id always receives a strictly larger epoch
 * than its previous incarnation, so consumers can tell incarnations apart.
 * The port must drop an event whose dialog it cannot identify rather than
 * fabricate an epoch.
 *
 * The real implementation would bind libbaresip (JNI or a CLI/control socket);
 * JVM tests inject a fake. Only the EvenSteven model types are used - there are
 * no parallel engine/model types in this module.
 */
interface BaresipNativePort {

    companion object {
        // Shared never-reset source: a port can outlive an engine instance.
        private val callEpoch = AtomicLong()

        /** Mint the next monotonic dialog-incarnation epoch. Never reset. */
        fun mintCallEpoch(): Long = callEpoch.incrementAndGet()
    }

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
        val audio: Boolean = false,
        val hold: Boolean = false,
        val dtmf: Boolean = false,
        val audioRoute: Boolean = false,
        val recording: Boolean = false,
        val conf: Boolean = false,
        // True only when this build can restrict media to a TURN relay
        // (issue #53). Default false: RELAY_ONLY accounts are refused.
        val turnRelay: Boolean = false,
    )

    data class Config(
        val userAgent: String = "EvenSteven",
        val dataDir: String? = null,
    )

    /**
     * baresip account fields derived from a real [org.evensteven.phone.model.SipAccount].
     *
     * The route fields after [port] come from the shared signaling-route
     * descriptor (`SignalingRoute`): [routeHostBare] is the unbracketed
     * route host (outbound proxy when set, else the account domain),
     * [routePort] the effective port, [tlsServerName] the name a TLS
     * implementation must verify, and [requiresRelay] the embedded-relay
     * requirement. Carrying the requirement explicitly prevents it from
     * being silently dropped at this seam again; the engine currently
     * refuses relay-required accounts before anything reaches the port, so
     * [requiresRelay] is false at this boundary until a relay-aware port
     * implementation exists. [outboundProxy] keeps its raw stored form.
     *
     * [useEmbeddedTailscale] mirrors the account's own embedded-relay
     * requirement flag for observability/future relay-capable ports. The
     * engine still refuses relay-required accounts before registration
     * (see validateAccount) until a relay-aware port exists.
     *
     * The `signalingProxy*` fields carry the descriptor's required network
     * proxy spec (issue #52) when a future port can dial it; today the
     * engine refuses proxy-required accounts before the port, so they are
     * NONE/empty at this boundary, mirroring [requiresRelay]. The proxy
     * password is deliberately not carried into this contract in this PR.
     * [tlsServerName] comes from the route spec and is never the proxy host.
     *
     * The `mediaRelayPolicy` field (issue #53) is staged/unconsumed beyond
     * validation: the engine refuses RELAY_ONLY accounts before the port
     * while [Capabilities.turnRelay] is false, so a RELAY_ONLY value never
     * actually reaches a port today. It is carried explicitly so the
     * requirement cannot be silently dropped at this seam again.
     */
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
        val routeHostBare: String,
        val routePort: Int?,
        val tlsServerName: String,
        val requiresRelay: Boolean,
        val useEmbeddedTailscale: Boolean = false,
        val signalingProxyType: SignalingProxyType = SignalingProxyType.NONE,
        val signalingProxyHost: String = "",
        val signalingProxyPort: Int? = null,
        val signalingProxyUsername: String = "",
        val signalingProxyAuthRequired: Boolean = false,
        val mediaRelayPolicy: MediaRelayPolicy = MediaRelayPolicy.OFF,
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
        // Negotiated ICE state enum name only (issue #53 attribution),
        // "unknown" when the build cannot report it. Default preserves
        // existing constructions.
        val iceState: String = "unknown",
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
        AUDIO_CALL,
        HOLD,
        DTMF,
        AUDIO_ROUTE,
        RECORDING,
        CONFERENCE,
        TURN_RELAY,
    }

    /** Explicit native outcome. Call creation carries the minted dialog epoch. */
    sealed interface Result {
        data class Ok(val value: String? = null, val epoch: Long? = null) : Result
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
            val epoch: Long,
            val accountId: String,
            val number: String,
            val name: String,
            val hasVideoOffer: Boolean = false,
        ) : Event

        data class CallRinging(val callId: String, val epoch: Long, val earlyMedia: Boolean) : Event
        data class CallConnected(val callId: String, val epoch: Long, val codecName: String) : Event
        data class CallEnded(val callId: String, val epoch: Long, val reason: String) : Event
        data class RemoteHold(val callId: String, val epoch: Long, val onHold: Boolean) : Event

        data class Encryption(
            val callId: String,
            val epoch: Long,
            val encryption: SipMediaEncryption,
            val verified: Boolean = false,
            val sasToken: String = "",
        ) : Event

        data class VideoState(
            val callId: String,
            val epoch: Long,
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
    /**
     * Start an outgoing call.
     *
     * Mint exactly one epoch with [mintCallEpoch] when the native dialog is
     * created and return it as `Result.Ok(value = callId, epoch = E)`. Every
     * callback queued for that dialog must carry the same E, captured when it
     * was queued. Incoming calls mint their epoch in the native incoming
     * callback and carry it on [Event.IncomingCall] instead.
     */
    fun makeCall(accountId: String, target: String, video: Boolean): Result
    fun answer(callId: String, video: Boolean): Result
    /**
     * Decline the incoming call identified by [callId] and [epoch].
     *
     * [epoch] is the dialog incarnation the caller owns (see the call-epoch
     * contract above). An implementation must never act on a recycled native
     * id: when the native dialog is not positively [epoch], it must no-op and
     * may report [Result.Ok] (the caller already dropped the call locally).
     */
    fun decline(callId: String, epoch: Long, busy: Boolean): Result
    /** Hang up [callId] only while it is still the [epoch] incarnation; otherwise no-op. */
    fun hangup(callId: String, epoch: Long): Result

    /** Native dialog state reported by [dialogState]. */
    enum class DialogState { Alive, Ended, Unknown }

    /**
     * Query the native dialog behind [callId] for reconcile/end checks.
     *
     * [epoch] identifies the dialog incarnation the caller believes it owns;
     * an implementation must return [DialogState.Unknown] when the native
     * dialog cannot be positively identified as that incarnation. This is
     * safe against recycled native pointers: the port mints a unique call ID
     * and epoch for every call even when libbaresip recycles a pointer,
     * capturing both when queuing each callback (see the interface KDoc
     * above). Implementations must query the native dialog itself, never an
     * adapter-side call map. The conservative default keeps
     * [org.evensteven.phone.sip.SipEngine.reconcileEnd] fail-closed for
     * ports that do not implement the query.
     */
    fun dialogState(callId: String, epoch: Long): DialogState = DialogState.Unknown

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
