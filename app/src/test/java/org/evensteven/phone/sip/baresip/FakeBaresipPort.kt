package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus

/** Recording baresip port used by the JVM tests. */
class FakeBaresipPort(
    var caps: BaresipNativePort.Capabilities = BaresipNativePort.Capabilities(
        tls = true, srtp = true, dtls = true, zrtp = true,
        video = true, messaging = true, callStats = true, zrtpSas = true,
        audio = true, hold = true, dtmf = true, audioRoute = true,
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
    /** Epoch-mismatched teardown requests: no-op on the port, recorded for assertions. */
    val staleHangups = mutableListOf<Pair<String, Long>>()
    val staleDeclines = mutableListOf<Triple<String, Long, Boolean>>()
    /** Every epoch-carrying teardown request in order, matched or not. */
    val hangupRequests = mutableListOf<Pair<String, Long>>()
    val declineRequests = mutableListOf<Triple<String, Long, Boolean>>()
    /**
     * Per-call override of [dialogState], applied only to the current
     * incarnation of [callId]: a stale epoch is never answered from it.
     */
    val dialogStates = mutableMapOf<String, BaresipNativePort.DialogState>()
    val dialogStateQueries = mutableListOf<Pair<String, Long>>()
    /** Queries whose epoch was not the current incarnation of the call id. */
    val staleDialogStateQueries = mutableListOf<Pair<String, Long>>()
    /** Queries that positively identified the current incarnation. */
    val matchedDialogStateQueries = mutableListOf<Pair<String, Long>>()
    /** Alive/Ended per minted incarnation; only [callEpochs]' current epoch is addressable. */
    private val incarnationStates = mutableMapOf<Pair<String, Long>, BaresipNativePort.DialogState>()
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
    var applyCodecPreferencesCount = 0
    var audioCodecsCount = 0
    var videoWindowsCount = 0
    var switchCameraCount = 0
    var canSwitchCameraCount = 0
    var currentRouteCount = 0
    var availableRoutesCount = 0
    var initCount = 0
    var shutdownCount = 0
    var shutdownException: RuntimeException? = null
    var nextCallId = "call-1"
    var makeCallResult: BaresipNativePort.Result? = null
    /** Epoch minted per native dialog incarnation; never reset. */
    val callEpochs = mutableMapOf<String, Long>()
    /** Threads that delivered events / entered port calls, for harness assertions. */
    val emitThreads = mutableListOf<Thread>()
    val portCallThreads = mutableListOf<Thread>()
    /** FIFO delivery helpers: queue now, flush on the current thread later. */
    val queuedEvents = mutableListOf<BaresipNativePort.Event>()
    var messageResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok("msg-1")
    var initResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var answerResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var switchCameraResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var videoWindowsResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var videoEnabledResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var videoUpgradeResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var zrtpResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var audioRouteResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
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
        return initResult
    }

    override fun shutdown() {
        shutdownCount++
        shutdownException?.let { throw it }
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

    /** invoked synchronously inside makeCall before it returns. */
    var makeCallHook: (() -> Unit)? = null

    override fun makeCall(accountId: String, target: String, video: Boolean): BaresipNativePort.Result {
        portCallThreads += Thread.currentThread()
        callsMade += Triple(accountId, target, video)
        // Mint at dialog creation, before any callback can be queued for it.
        val epoch = mintCallEpoch(nextCallId)
        makeCallHook?.invoke()
        return makeCallResult ?: BaresipNativePort.Result.Ok(nextCallId, epoch)
    }

    override fun answer(callId: String, video: Boolean): BaresipNativePort.Result {
        answered += callId to video
        return answerResult
    }

    var declineReentersEnd = false
    var declineResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    /** invoked synchronously inside decline before it returns. */
    var declineHook: (() -> Unit)? = null

    override fun decline(callId: String, epoch: Long, busy: Boolean): BaresipNativePort.Result {
        portCallThreads += Thread.currentThread()
        declineRequests += Triple(callId, epoch, busy)
        // Epoch-aware like the real port: a recycled native id is a no-op,
        // never a decline of the new incarnation.
        if (callEpochs[callId] != epoch) {
            staleDeclines += Triple(callId, epoch, busy)
            return BaresipNativePort.Result.Ok()
        }
        declined += callId to busy
        declineHook?.invoke()
        // Target the epoch this request entered with, never a recycled one.
        if (declineReentersEnd) emitCallEnded(callId, epoch, "normal")
        return declineResult
    }

    /** when true, hangup synchronously re-enters with CallEnded. */
    var hangupReentersEnd = false
    /** when true, hangup synchronously re-enters with CallConnected (peer answers as local hangup runs). */
    var hangupReentersConnected = false
    var hangupResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    /** invoked synchronously inside hangup before it returns. */
    var hangupHook: (() -> Unit)? = null
    private var reentered = false
    private var reenteredConnected = false

    override fun hangup(callId: String, epoch: Long): BaresipNativePort.Result {
        portCallThreads += Thread.currentThread()
        hangupRequests += callId to epoch
        // Epoch-aware like the real port: a recycled native id is a no-op,
        // never a hangup of the new incarnation.
        if (callEpochs[callId] != epoch) {
            staleHangups += callId to epoch
            return BaresipNativePort.Result.Ok()
        }
        hungUp += callId
        hangupHook?.invoke()
        // Target the epoch this request entered with, never a recycled one.
        if (hangupReentersConnected && !reenteredConnected) {
            reenteredConnected = true
            emitCallConnected(callId, epoch, "opus")
        }
        if (hangupReentersEnd && !reentered) {
            reentered = true
            emitCallEnded(callId, epoch, "normal")
        }
        // An acknowledged hangup ends exactly this incarnation; a refused one
        // leaves it as it was (the engine restores the entry).
        if (hangupResult is BaresipNativePort.Result.Ok) markCallEnded(callId, epoch)
        return hangupResult
    }

    override fun dialogState(callId: String, epoch: Long): BaresipNativePort.DialogState {
        portCallThreads += Thread.currentThread()
        dialogStateQueries += callId to epoch
        // Epoch-aware like the real port: only the current incarnation of the
        // call id can be positively identified. A recycled id with an old
        // epoch is Unknown, never the replacement dialog's state.
        if (callEpochs[callId] != epoch) {
            staleDialogStateQueries += callId to epoch
            return BaresipNativePort.DialogState.Unknown
        }
        matchedDialogStateQueries += callId to epoch
        return dialogStates[callId]
            ?: incarnationStates[callId to epoch]
            ?: BaresipNativePort.DialogState.Unknown
    }

    var holdResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()
    var onHoldHook: ((String, Boolean) -> Unit)? = null

    override fun hold(callId: String, hold: Boolean): BaresipNativePort.Result {
        portCallThreads += Thread.currentThread()
        held += callId to hold
        onHoldHook?.invoke(callId, hold)
        return holdResult
    }

    var muteResult: BaresipNativePort.Result = BaresipNativePort.Result.Ok()

    override fun setMute(muted: Boolean): BaresipNativePort.Result {
        this.muted += muted
        return muteResult
    }

    override fun sendDtmf(callId: String, digit: Char): BaresipNativePort.Result {
        dtmf += callId to digit
        return dtmfResult()
    }

    override fun setAudioRoute(route: AudioRoute): BaresipNativePort.Result {
        routesSet += route
        this.route = route
        return audioRouteResult
    }

    /** invoked synchronously inside availableRoutes() before returning. */
    var availableRoutesHook: (() -> Unit)? = null

    override fun availableRoutes(): Set<AudioRoute> {
        availableRoutesCount++
        availableRoutesHook?.invoke()
        return routes
    }

    override fun currentRoute(callId: String?): AudioRoute? {
        currentRouteCount++
        return route
    }

    override fun callStats(callId: String): BaresipNativePort.CallStats? = stats

    override fun setVideoEnabled(callId: String, enabled: Boolean): BaresipNativePort.Result {
        videoEnabled += callId to enabled
        return videoEnabledResult
    }

    override fun setVideoWindows(remoteView: Any?, previewView: Any?): BaresipNativePort.Result {
        videoWindowsCount++
        return videoWindowsResult
    }

    override fun respondToVideoUpgrade(callId: String, accept: Boolean): BaresipNativePort.Result {
        videoUpgrades += callId to accept
        return videoUpgradeResult
    }

    override fun switchCamera(): BaresipNativePort.Result {
        switchCameraCount++
        return switchCameraResult
    }

    override fun canSwitchCamera(): Boolean {
        canSwitchCameraCount++
        return canSwitch
    }

    override fun verifyZrtpSas(callId: String, verified: Boolean): BaresipNativePort.Result {
        zrtp += callId to verified
        return zrtpResult
    }

    override fun sendMessage(accountId: String, target: String, body: String): BaresipNativePort.Result {
        messages += Triple(accountId, target, body)
        return messageResult
    }

    override fun audioCodecs(): List<BaresipNativePort.Codec> {
        audioCodecsCount++
        return codecs
    }

    override fun applyCodecPreferences(preferences: List<AudioCodecPreference>) {
        applyCodecPreferencesCount++
        this.preferences = preferences
    }

    override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
        this.listener = listener
    }

    fun emit(event: BaresipNativePort.Event) {
        emitThreads += Thread.currentThread()
        listener?.invoke(event)
    }

    fun emitMessageState(messageId: String, status: VoipMessageStatus) {
        emit(BaresipNativePort.Event.MessageState(messageId, status))
    }

    // ---- #45 F3 epoch / queue harness ----

    /** Mint (and record) the next dialog epoch for [callId]. Never resets. */
    fun mintCallEpoch(callId: String): Long {
        // A fresh incarnation: any per-id dialogState override described the
        // previous one and must not leak into the replacement.
        dialogStates.remove(callId)
        return BaresipNativePort.mintCallEpoch().also {
            callEpochs[callId] = it
            incarnationStates[callId to it] = BaresipNativePort.DialogState.Alive
        }
    }

    /** Current epoch for [callId], minting one on first use. */
    fun epochOf(callId: String): Long = callEpochs[callId] ?: mintCallEpoch(callId)

    /** Simulate libbaresip recycling [callId] for a new incarnation. */
    fun recycleCallId(callId: String): Long = mintCallEpoch(callId)

    /** Record the exact [epoch] incarnation of [callId] as ended; never resurrects one. */
    fun markCallEnded(callId: String, epoch: Long) {
        incarnationStates[callId to epoch] = BaresipNativePort.DialogState.Ended
    }

    fun queue(event: BaresipNativePort.Event) {
        queuedEvents += event
    }

    /** Deliver queued events in FIFO order on the calling thread. */
    fun flushQueued() {
        while (queuedEvents.isNotEmpty()) {
            emit(queuedEvents.removeAt(0))
        }
    }

    fun emitIncomingCall(
        callId: String,
        epoch: Long,
        accountId: String = "acc-1",
        number: String = "101",
        name: String = "Bob",
        hasVideoOffer: Boolean = false,
    ) {
        // An incoming callback is a dialog incarnation too: record it as
        // alive when it is the current one (a stale epoch stays unaddressable).
        if (callEpochs[callId] == epoch && !incarnationStates.containsKey(callId to epoch)) {
            incarnationStates[callId to epoch] = BaresipNativePort.DialogState.Alive
        }
        emit(BaresipNativePort.Event.IncomingCall(callId, epoch, accountId, number, name, hasVideoOffer))
    }

    fun emitCallRinging(callId: String, epoch: Long, earlyMedia: Boolean = false) =
        emit(BaresipNativePort.Event.CallRinging(callId, epoch, earlyMedia))

    fun emitCallConnected(callId: String, epoch: Long, codecName: String = "opus") =
        emit(BaresipNativePort.Event.CallConnected(callId, epoch, codecName))

    fun emitCallEnded(callId: String, epoch: Long, reason: String = "normal") {
        // Terminal: only the exact incarnation ends, a stale epoch never
        // touches the replacement.
        markCallEnded(callId, epoch)
        emit(BaresipNativePort.Event.CallEnded(callId, epoch, reason))
    }

    fun emitRemoteHold(callId: String, epoch: Long, onHold: Boolean) =
        emit(BaresipNativePort.Event.RemoteHold(callId, epoch, onHold))

    fun emitEncryption(
        callId: String,
        epoch: Long,
        encryption: SipMediaEncryption,
        verified: Boolean = false,
        sasToken: String = "",
    ) = emit(BaresipNativePort.Event.Encryption(callId, epoch, encryption, verified, sasToken))

    fun emitVideoState(
        callId: String,
        epoch: Long,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
    ) = emit(
        BaresipNativePort.Event.VideoState(
            callId, epoch, localVideoEnabled, remoteVideoEnabled,
            incomingVideoOffer, canSwitchCamera,
        ),
    )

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
