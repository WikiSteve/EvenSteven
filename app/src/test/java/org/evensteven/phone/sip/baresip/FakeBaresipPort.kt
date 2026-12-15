package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.VoipMessageStatus

/** Recording baresip port used by the JVM tests. */
class FakeBaresipPort(
    var caps: BaresipNativePort.Capabilities = BaresipNativePort.Capabilities(
        tls = true, srtp = true, dtls = true, zrtp = true,
        video = true, messaging = true, callStats = true, zrtpSas = true,
    ),
) : BaresipNativePort {

    private var listener: ((BaresipNativePort.Event) -> Unit)? = null

    val added = mutableListOf<BaresipNativePort.Account>()
    val updated = mutableListOf<BaresipNativePort.Account>()
    val removed = mutableListOf<String>()
    val attempts = mutableMapOf<String, Long>()
    var onRegister: ((String, Long) -> Unit)? = null
    var addResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var updateResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var registerResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    val registered = mutableListOf<Pair<String, Boolean>>()
    val callsMade = mutableListOf<Triple<String, String, Boolean>>()
    val answered = mutableListOf<Pair<String, Boolean>>()
    val declined = mutableListOf<Pair<String, Boolean>>()
    val hungUp = mutableListOf<String>()
    val held = mutableListOf<Pair<String, Boolean>>()
    val muted = mutableListOf<Boolean>()
    var dtmfResult: () -> BaresipNativePort.Result = { BaresipNativePort.Result.Ok() }
    val dtmf = mutableListOf<Pair<String, Char>>()
    val routesSet = mutableListOf<AudioRoute>()
    val messages = mutableListOf<Triple<String, String, String>>()
    val videoEnabled = mutableListOf<Pair<String, Boolean>>()
    val videoUpgrades = mutableListOf<Pair<String, Boolean>>()
    val zrtp = mutableListOf<Pair<String, Boolean>>()
    var preferences: List<AudioCodecPreference>? = null
    var initCount = 0
    var shutdownCount = 0
    var nextCallId = "call-1"
    var makeCallResult: BaresipNativePort.Result? = null
    var messageResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok("msg-1")
    var stats: BaresipNativePort.CallStats? = defaultStats()
    var routes: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
    var route: AudioRoute = AudioRoute.EARPIECE
    var canSwitch = true
    var codecs: List<BaresipNativePort.Codec> = listOf(
        BaresipNativePort.Codec("OPUS/48000/2", "opus", 48000, 2, true),
        BaresipNativePort.Codec("PCMU/8000/1", "PCMU", 8000, 1, true),
    )

    override fun capabilities() = caps

    override fun initialize(config: BaresipNativePort.Config): BaresipNativePort.Result {
        initCount++
        return BaresipNativePort.Result.Ok()
    }

    override fun shutdown() {
        shutdownCount++
    }

    override fun addAccount(account: BaresipNativePort.Account): BaresipNativePort.Result {
        added += account
        return addResult
    }

    override fun updateAccount(account: BaresipNativePort.Account): BaresipNativePort.Result {
        updated += account
        return updateResult
    }

    override fun removeAccount(accountId: String): BaresipNativePort.Result {
        removed += accountId
        return BaresipNativePort.Result.Ok()
    }

    override fun register(accountId: String, refresh: Boolean, attemptId: Long): BaresipNativePort.Result {
        registered += accountId to refresh
        attempts[accountId] = attemptId
        onRegister?.invoke(accountId, attemptId)
        return registerResult
    }

    override fun makeCall(accountId: String, target: String, video: Boolean): BaresipNativePort.Result {
        callsMade += Triple(accountId, target, video)
        return makeCallResult ?: BaresipNativePort.Result.Ok(nextCallId)
    }

    override fun answer(callId: String, video: Boolean): BaresipNativePort.Result {
        answered += callId to video
        return BaresipNativePort.Result.Ok()
    }

    var declineReentersEnd = false
    var declineResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()

    override fun decline(callId: String, busy: Boolean): BaresipNativePort.Result {
        declined += callId to busy
        if (declineReentersEnd) emit(BaresipNativePort.Event.CallEnded(callId, "normal"))
        return declineResult
    }

    /** when true, hangup synchronously re-enters with CallEnded. */
    var hangupReentersEnd = false
    var hangupResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    private var reentered = false

    override fun hangup(callId: String): BaresipNativePort.Result {
        hungUp += callId
        if (hangupReentersEnd && !reentered) {
            reentered = true
            listener?.invoke(BaresipNativePort.Event.CallEnded(callId, "normal"))
        }
        return hangupResult
    }

    override fun hold(callId: String, hold: Boolean): BaresipNativePort.Result {
        held += callId to hold
        return BaresipNativePort.Result.Ok()
    }

    override fun setMute(muted: Boolean): BaresipNativePort.Result {
        this.muted += muted
        return BaresipNativePort.Result.Ok()
    }

    override fun sendDtmf(callId: String, digit: Char): BaresipNativePort.Result {
        dtmf += callId to digit
        return dtmfResult()
    }

    override fun setAudioRoute(route: AudioRoute): BaresipNativePort.Result {
        routesSet += route
        this.route = route
        return BaresipNativePort.Result.Ok()
    }

    override fun availableRoutes(): Set<AudioRoute> = routes

    override fun currentRoute(callId: String?): AudioRoute? = route

    override fun callStats(callId: String): BaresipNativePort.CallStats? = stats

    override fun setVideoEnabled(callId: String, enabled: Boolean): BaresipNativePort.Result {
        videoEnabled += callId to enabled
        return BaresipNativePort.Result.Ok()
    }

    override fun setVideoWindows(remoteView: Any?, previewView: Any?): BaresipNativePort.Result =
        BaresipNativePort.Result.Ok()

    override fun respondToVideoUpgrade(callId: String, accept: Boolean): BaresipNativePort.Result {
        videoUpgrades += callId to accept
        return BaresipNativePort.Result.Ok()
    }

    override fun switchCamera(): BaresipNativePort.Result = BaresipNativePort.Result.Ok()

    override fun canSwitchCamera(): Boolean = canSwitch

    override fun verifyZrtpSas(callId: String, verified: Boolean): BaresipNativePort.Result {
        zrtp += callId to verified
        return BaresipNativePort.Result.Ok()
    }

    override fun sendMessage(accountId: String, target: String, body: String): BaresipNativePort.Result {
        messages += Triple(accountId, target, body)
        return messageResult
    }

    override fun audioCodecs(): List<BaresipNativePort.Codec> = codecs

    override fun applyCodecPreferences(preferences: List<AudioCodecPreference>) {
        this.preferences = preferences
    }

    override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
        this.listener = listener
    }

    fun emit(event: BaresipNativePort.Event) {
        listener?.invoke(event)
    }

    fun emitMessageState(messageId: String, status: VoipMessageStatus) {
        emit(BaresipNativePort.Event.MessageState(messageId, status))
    }

    companion object {
        fun defaultStats() = BaresipNativePort.CallStats(
            remotePeer = "sip:bob@example.com",
            sipCallId = "sip-call-1",
            audioCodec = "opus",
            audioSampleRateHz = 48000,
            videoCodec = "",
            encryption = "SRTP",
            downloadKbps = 12.5f,
            uploadKbps = 11.0f,
            packetsRecv = 100,
            packetsSent = 90,
            bytesRecv = 16000,
            bytesSent = 14000,
            lossRateRxPercent = 0.1f,
            lossRateTxPercent = 0.2f,
            discardedPackets = 3,
            jitterMs = 4.5f,
            roundTripMs = 25.0f,
        )
    }
}
