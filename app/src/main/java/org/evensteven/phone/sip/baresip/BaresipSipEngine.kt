package org.evensteven.phone.sip.baresip

import java.util.concurrent.atomic.AtomicLong
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.sip.sendDtmfOnce

/**
 * baresip-backed [SipEngine] for EvenSteven.
 *
 * This is an engine candidate only: nothing here selects it, registers it or
 * falls back to/from another engine. The actual baresip binding is injected as
 * [BaresipNativePort], so the adapter is fully unit-testable on the JVM.
 *
 * Main-thread confined, like the upstream LinphoneEngine contract: callbacks
 * from the native port must be delivered on the same thread as the engine
 * calls. A native implementation must post them there.
 *
 * Fail-closed rules:
 * - an account that requests encryption the native build cannot provide is
 *   rejected (never registered without it);
 * - mandatory encryption additionally requires TLS signalling and a non-NONE
 *   media encryption;
 * - an audio route that is not available is not applied;
 * - a call ends if the reported media encryption differs from its required mode.
 */
class BaresipSipEngine(
    private val port: BaresipNativePort,
    private val listener: VoipEngineListener,
) : SipEngine {

    private class AccountEntry(val account: SipAccount, var attemptId: Long? = null)

    private companion object {
        // A native port can outlive an engine instance. Never reuse its old attempt IDs.
        val registrationIds = AtomicLong()
    }

    private class CallEntry(
        val key: String,
        val accountId: String,
        incoming: Boolean,
        // Account settings can change while media is still flowing.
        val requiredEncryption: SipMediaEncryption?,
        var held: Boolean = false,
    ) {
        var awaitingAnswer = incoming
    }

    private val SipAccount.requiredEncryption: SipMediaEncryption?
        get() = mediaEncryption.takeIf { mediaEncryptionMandatory }

    private val accounts = LinkedHashMap<String, AccountEntry>()
    private val calls = LinkedHashMap<String, CallEntry>()
    private var closed = false
    private var initialized = false
    private var initFailure: String? = null
    private var muted = false

    init {
        port.setEventListener(::onNativeEvent)
    }

    // ------------------------------------------------------------ accounts

    override fun syncAccounts(list: List<SipAccount>) {
        if (closed) return
        val desired = list.filter { it.enabled }.associateBy { it.id }

        accounts.keys.toList().forEach { id ->
            if (id !in desired) {
                removeAccount(id)
                listener.onRegistrationChanged(
                    AccountStatus(id, RegistrationState.UNREGISTERED, "removed"),
                )
            }
        }

        val failure = ensureInitialized()
        if (failure != null) {
            desired.keys.forEach {
                listener.onRegistrationChanged(AccountStatus(it, RegistrationState.ERROR, failure))
            }
            return
        }

        for ((id, account) in desired) {
            val existing = accounts[id]
            if (existing != null && existing.account == account) continue
            val rejection = validateAccount(account)
            if (rejection != null) {
                if (existing != null) {
                    removeAccount(id)
                }
                listener.onRegistrationChanged(
                    AccountStatus(id, RegistrationState.ERROR, rejection),
                )
                listener.onSipLog("evensteven: account $id rejected: $rejection")
                continue
            }
            if (!account.mediaEncryptionMandatory &&
                (account.transport != SipTransport.TLS ||
                    account.mediaEncryption == SipMediaEncryption.NONE)
            ) {
                listener.onSipLog(
                    "evensteven: WARNING account $id explicitly configured without encryption",
                )
            }
            // Invalidate old callbacks before entering native code, including on update failure.
            accounts.remove(id)
            val native = account.toNative()
            val result = if (existing == null) port.addAccount(native) else port.updateAccount(native)
            if (result is BaresipNativePort.Result.Ok) {
                accounts[id] = AccountEntry(account)
                register(id, refresh = false, announce = true)
            } else {
                if (existing != null) removeAccount(id)
                reportRegistrationFailure(id, result)
            }
        }
    }

    /**
     * Returns a rejection reason, or null when the account may be used.
     * A requested encryption capability that is missing is always a failure -
     * never a silent downgrade to plaintext.
     */
    private fun validateAccount(account: SipAccount): String? {
        val caps = port.capabilities()
        if (account.mediaEncryptionMandatory) {
            if (account.mediaEncryption == SipMediaEncryption.NONE) {
                return "mandatory encryption requested but media encryption is NONE"
            }
            if (account.transport != SipTransport.TLS) {
                return "mandatory encryption requires TLS signalling, got ${account.transport}"
            }
        }
        if (!supportsMediaEncryption(caps, account.mediaEncryption)) {
            return "baresip does not support ${account.mediaEncryption}; refusing unencrypted fallback"
        }
        if (account.transport == SipTransport.TLS && !caps.tls) {
            return "baresip has no TLS; refusing plaintext signalling fallback"
        }
        return null
    }

    private fun supportsMediaEncryption(
        caps: BaresipNativePort.Capabilities,
        encryption: SipMediaEncryption,
    ): Boolean = when (encryption) {
        SipMediaEncryption.NONE -> true
        SipMediaEncryption.SRTP -> caps.srtp
        SipMediaEncryption.DTLS -> caps.dtls
        SipMediaEncryption.ZRTP -> caps.zrtp
    }

    private fun register(id: String, refresh: Boolean, announce: Boolean = false) {
        val entry = accounts[id] ?: return
        val attempt = registrationIds.incrementAndGet()
        entry.attemptId = attempt
        if (announce) {
            listener.onRegistrationChanged(AccountStatus(id, RegistrationState.REGISTERING))
            // The listener can synchronously remove the account or start a newer attempt.
            if (accounts[id]?.attemptId != attempt) return
        }
        val result = port.register(id, refresh, attempt)
        if (accounts[id]?.attemptId != attempt) return
        if (result !is BaresipNativePort.Result.Ok) {
            entry.attemptId = null
            reportRegistrationFailure(id, result)
        }
    }

    private fun reportRegistrationFailure(id: String, result: BaresipNativePort.Result) {
        val detail = when (result) {
            is BaresipNativePort.Result.Ok -> return
            is BaresipNativePort.Result.Error -> "registration failed (${result.code})"
            is BaresipNativePort.Result.Unsupported -> "unsupported ${result.feature}"
        }
        listener.onRegistrationChanged(AccountStatus(id, RegistrationState.ERROR, detail))
    }

    override fun refreshRegistrations() {
        accounts.keys.toList().forEach { register(it, refresh = false) }
    }

    override fun onAppForeground() = reregisterAll()

    override fun onNetworkAvailable() = reregisterAll()

    override fun onPushWake() = reregisterAll()

    private fun reregisterAll() {
        accounts.keys.toList().forEach { register(it, refresh = true) }
    }

    private fun removeAccount(id: String) {
        accounts.remove(id)
        // Revoke all pending answers before native calls can re-enter the listener.
        // Established calls retain their original media policy.
        val pending = calls.values.filter { it.accountId == id && it.awaitingAnswer }
        pending.forEach { it.awaitingAnswer = false }
        pending.forEach { call ->
            if (calls[call.key] === call && !hangup(call.key)) {
                listener.onSipLog("evensteven: pending call hangup failed on account removal")
            }
        }
        reportPortResult(port.removeAccount(id), "removeAccount")
    }

    override fun removeAll() {
        calls.keys.toList().forEach { key ->
            // A synchronous CallEnded still needs the entry to notify the listener.
            release("hangup") { port.hangup(key) is BaresipNativePort.Result.Ok }
            calls.remove(key)
        }
        accounts.keys.toList().forEach { id ->
            accounts.remove(id)
            release("removeAccount") { port.removeAccount(id) is BaresipNativePort.Result.Ok }
        }
        muted = false
    }

    /** Full teardown of the injected native port (not part of the upstream interface). */
    fun close() {
        if (closed) return
        closed = true
        try {
            release("detach listener") {
                port.setEventListener { }
                true
            }
            removeAll()
        } finally {
            if (initialized) {
                initialized = false
                port.shutdown()
            }
        }
    }

    // A failed native release must not prevent the remaining releases.
    private inline fun release(operation: String, action: () -> Boolean) {
        val success = try {
            action()
        } catch (_: Exception) {
            false
        }
        if (!success) listener.onSipLog("evensteven: $operation failed during teardown")
    }

    // -------------------------------------------------------------- codecs

    override fun getAudioCodecs(): List<AudioCodecInfo> =
        port.audioCodecs().map {
            AudioCodecInfo(it.key, it.mimeType, it.clockRate, it.channels, it.enabled, it.description)
        }

    override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        val effective = preferences.map { preference ->
            val mime = preference.key.substringBefore('/').trim()
            if (!preference.enabled && AudioCodecInfo.isMandatoryFallback(mime)) {
                preference.copy(enabled = true)
            } else {
                preference
            }
        }
        port.applyCodecPreferences(effective)
    }

    private fun availableAccount(id: String): SipAccount? =
        accounts[id]?.takeIf { it.attemptId != null }?.account

    // ----------------------------------------------------------- messaging

    override fun sendSipMessage(accountId: String, target: String, body: String): String? {
        if (availableAccount(accountId) == null) {
            listener.onSipLog("evensteven: sendSipMessage unavailable account")
            return null
        }
        if (!port.capabilities().messaging) {
            listener.onSipLog("evensteven: SIP messaging unsupported by this baresip build")
            return null
        }
        if (target.isBlank() || body.isBlank()) {
            listener.onSipLog("evensteven: sendSipMessage needs a target and a body")
            return null
        }
        return when (val result = port.sendMessage(accountId, target, body)) {
            is BaresipNativePort.Result.Ok -> result.value
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: SIP messaging unsupported: ${result.feature}")
                null
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: SIP message failed: ${result.code} ${result.message}")
                null
            }
        }
    }

    // --------------------------------------------------------------- calls

    override fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean,
        onCreated: (String) -> Unit
    ): String? {
        val account = availableAccount(accountId)
        if (account == null) {
            listener.onSipLog("evensteven: makeCall unavailable account $accountId")
            return null
        }
        if (target.isBlank()) {
            listener.onSipLog("evensteven: makeCall needs a target")
            return null
        }
        if (withVideo && !port.capabilities().video) {
            listener.onSipLog("evensteven: video call unsupported by this baresip build")
            return null
        }
        val key = when (val result = port.makeCall(accountId, target, withVideo)) {
            is BaresipNativePort.Result.Ok -> result.value?.also {
                calls[it] = CallEntry(
                    it, accountId, incoming = false, requiredEncryption = account.requiredEncryption,
                )
            }
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: call unsupported: ${result.feature}")
                null
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: call failed: ${result.code} ${result.message}")
                null
            }
        }
        return key?.also(onCreated)
    }

    override fun answer(key: String, withVideo: Boolean) {
        val call = calls[key] ?: return
        if (!call.awaitingAnswer) return
        if (withVideo && !port.capabilities().video) {
            listener.onSipLog("evensteven: video answer unsupported by this baresip build")
            return
        }
        when (val result = port.answer(key, withVideo)) {
            is BaresipNativePort.Result.Ok -> call.awaitingAnswer = false
            is BaresipNativePort.Result.Unsupported ->
                listener.onSipLog("evensteven: answer unsupported: ${result.feature}")
            is BaresipNativePort.Result.Error ->
                listener.onSipLog("evensteven: answer failed: ${result.code} ${result.message}")
        }
    }

    override fun setVideoWindows(remoteView: Any?, previewView: Any?) {
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video windows unsupported by this baresip build")
            return
        }
        reportPortResult(port.setVideoWindows(remoteView, previewView), "setVideoWindows")
    }

    override fun setVideoEnabled(key: String, enabled: Boolean) {
        if (!knownCall(key)) return
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video enable unsupported by this baresip build")
            return
        }
        reportPortResult(port.setVideoEnabled(key, enabled), "setVideoEnabled")
    }

    override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) {
        if (!knownCall(key)) return
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video upgrade unsupported by this baresip build")
            return
        }
        reportPortResult(port.respondToVideoUpgrade(key, accept), "respondToRemoteVideoUpgrade")
    }

    override fun switchCamera(): Boolean {
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: camera switch unsupported by this baresip build")
            return false
        }
        return when (val result = port.switchCamera()) {
            is BaresipNativePort.Result.Ok -> true
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: camera switch unsupported: ${result.feature}")
                false
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: camera switch failed: ${result.code} ${result.message}")
                false
            }
        }
    }

    override fun canSwitchCamera(): Boolean =
        port.capabilities().video && port.canSwitchCamera()

    override fun verifyZrtpSas(key: String, verified: Boolean) {
        if (!knownCall(key)) return
        if (!port.capabilities().zrtpSas) {
            listener.onSipLog("evensteven: ZRTP SAS verification unsupported by this baresip build")
            return
        }
        reportPortResult(port.verifyZrtpSas(key, verified), "verifyZrtpSas")
    }

    override fun decline(key: String, busy: Boolean): Boolean {
        if (!knownCall(key) || port.decline(key, busy) !is BaresipNativePort.Result.Ok) return false
        calls.remove(key)
        return true
    }

    override fun hangup(key: String): Boolean {
        if (!knownCall(key)) return false
        return if (port.hangup(key) is BaresipNativePort.Result.Ok) {
            // A synchronous native end may already have consumed this call.
            if (calls.remove(key) != null) listener.onCallEnded(key, "local hangup")
            true
        } else {
            false
        }
    }

    override fun hasCall(key: String): Boolean = calls.containsKey(key)

    override fun getCallStats(key: String): SipCallStatsSnapshot? {
        if (key !in calls) return null
        if (!port.capabilities().callStats) {
            listener.onSipLog("evensteven: call stats unsupported by this baresip build")
            return null
        }
        return port.callStats(key)?.toSnapshot()
    }

    override fun setMute(muted: Boolean) {
        if (port.setMute(muted) is BaresipNativePort.Result.Ok) this.muted = muted
    }

    override fun setHold(key: String, hold: Boolean) {
        if (!knownCall(key)) return
        if (port.hold(key, hold) is BaresipNativePort.Result.Ok) {
            calls[key]?.held = hold
        }
    }

    override fun sendDtmf(key: String, digit: Char) {
        if (key !in calls) return listener.onSipLog("DTMF refused: unknown call")
        listener.sendDtmfOnce(digit) { port.sendDtmf(key, it) is BaresipNativePort.Result.Ok }
    }

    // The port controls a global route. Only an explicit null key or a live call may use it.
    override fun setAudioRoute(key: String?, route: AudioRoute) {
        val target = key?.let { calls[it] ?: return }
        if (route !in availableRoutes()) {
            listener.onSipLog("evensteven: audio route $route is not available; keeping current route")
            return
        }
        // Native route discovery can end a call and reuse its key before returning.
        if (key != null && calls[key] !== target) return
        reportPortResult(port.setAudioRoute(route), "setAudioRoute")
    }

    override fun availableRoutes(): Set<AudioRoute> = port.availableRoutes()

    override fun currentRoute(key: String?): AudioRoute? =
        if (key == null || key in calls) port.currentRoute(key) else null

    // ------------------------------------------------------ native mapping

    private fun onNativeEvent(event: BaresipNativePort.Event) {
        if (closed) return
        when (event) {
            is BaresipNativePort.Event.Registration -> {
                if (accounts[event.accountId]?.attemptId != event.attemptId) return
                listener.onRegistrationChanged(
                    AccountStatus(event.accountId, event.state, event.detail),
                )
            }
            is BaresipNativePort.Event.IncomingCall -> {
                if (event.callId in calls) return
                val account = accounts[event.accountId]?.account
                if (account == null) {
                    port.hangup(event.callId)
                    return
                }
                calls[event.callId] = CallEntry(
                    event.callId, event.accountId, incoming = true, requiredEncryption = account.requiredEncryption,
                )
                listener.onIncomingCall(
                    event.callId, event.accountId, event.number, event.name, event.hasVideoOffer,
                )
            }
            is BaresipNativePort.Event.CallRinging -> {
                if (event.callId in calls) {
                    listener.onCallRinging(event.callId, event.earlyMedia)
                } else {
                    listener.onSipLog("evensteven: late ringing for ended call ${event.callId} suppressed")
                }
            }
            is BaresipNativePort.Event.CallConnected -> {
                val call = calls[event.callId]
                if (call != null) {
                    call.awaitingAnswer = false
                    listener.onCallConnected(event.callId, event.codecName)
                } else {
                    listener.onSipLog("evensteven: late connect for ended call ${event.callId} suppressed")
                }
            }
            is BaresipNativePort.Event.CallEnded -> {
                // Terminate exactly once: a duplicate/late end for an already
                // terminated (or never-known) call is suppressed.
                if (calls.remove(event.callId) != null) {
                    listener.onCallEnded(event.callId, event.reason)
                } else {
                    listener.onSipLog("evensteven: duplicate/late end for call ${event.callId} suppressed")
                }
            }
            is BaresipNativePort.Event.RemoteHold -> {
                val entry = calls[event.callId]
                if (entry != null) {
                    entry.held = event.onHold
                    listener.onRemoteHoldChanged(event.callId, event.onHold)
                } else {
                    listener.onSipLog("evensteven: late remote-hold for ended call ${event.callId} suppressed")
                }
            }
            is BaresipNativePort.Event.Encryption -> handleEncryption(event)
            is BaresipNativePort.Event.VideoState -> {
                // Suppressed silently for unknown/ended calls: video-state
                // chatter must not resurrect UI, and must not pollute the
                // SIP log stream other tests/consumers observe verbatim.
                if (event.callId in calls) {
                    listener.onCallVideoStateChanged(
                        event.callId, event.localVideoEnabled, event.remoteVideoEnabled,
                        event.incomingVideoOffer, event.canSwitchCamera,
                    )
                }
            }
            BaresipNativePort.Event.AudioDevicesChanged -> listener.onAudioDevicesChanged()
            is BaresipNativePort.Event.SipLog -> listener.onSipLog(event.line)
            is BaresipNativePort.Event.MessageReceived -> listener.onSipMessageReceived(
                event.accountId, event.fromAddress, event.fromName, event.body, event.messageId,
            )
            is BaresipNativePort.Event.MessageState -> listener.onSipMessageStateChanged(
                event.messageId, event.status, event.errorDetail,
            )
        }
    }

    /** Check every negotiation against the mode required when the call started. */
    private fun handleEncryption(event: BaresipNativePort.Event.Encryption) {
        val entry = calls[event.callId]
        if (entry == null) {
            // Late encryption callback for an already-terminated call: the
            // mandatory-encryption hangup must not fire twice, and no
            // encryption-change may be forwarded for a dead call.
            listener.onSipLog("evensteven: late encryption for ended call ${event.callId} suppressed")
            return
        }
        if (entry.requiredEncryption != null && event.encryption != entry.requiredEncryption) {
            val reason = if (event.encryption == SipMediaEncryption.NONE) {
                "unencrypted media rejected"
            } else {
                "unexpected media encryption"
            }
            listener.onSipLog("evensteven: call ${event.callId} $reason; terminating (no fallback)")
            // Remove BEFORE the port hangup: the native side may re-enter
            // synchronously with CallEnded, which must then be recognised as
            // the duplicate it is (exactly one onCallEnded overall). The
            // synthetic end below is emitted only if the call is still ours
            // to end — i.e. remove() returned the entry.
            val removed = calls.remove(event.callId)
            port.hangup(event.callId)
            if (removed != null) {
                listener.onCallEnded(event.callId, reason)
            }
            return
        }
        listener.onCallEncryptionChanged(
            event.callId, event.encryption, event.verified, event.sasToken,
        )
    }

    private fun knownCall(key: String): Boolean {
        if (key in calls) return true
        listener.onSipLog("evensteven: unknown call $key")
        return false
    }

    private fun reportPortResult(result: BaresipNativePort.Result, operation: String) {
        when (result) {
            is BaresipNativePort.Result.Ok -> Unit
            is BaresipNativePort.Result.Unsupported ->
                listener.onSipLog("evensteven: $operation unsupported: ${result.feature}")
            is BaresipNativePort.Result.Error ->
                listener.onSipLog("evensteven: $operation failed: ${result.code} ${result.message}")
        }
    }

    private fun ensureInitialized(): String? {
        if (initialized) return null
        initFailure?.let { return it }
        val failure = when (val result = port.initialize(BaresipNativePort.Config())) {
            is BaresipNativePort.Result.Ok -> null
            is BaresipNativePort.Result.Unsupported -> "initialize unsupported: ${result.feature}"
            is BaresipNativePort.Result.Error -> "initialize failed: ${result.code} ${result.message}"
        }
        if (failure == null) initialized = true else initFailure = failure
        return failure
    }

    private fun SipAccount.toNative() = BaresipNativePort.Account(
        id = id,
        uri = sipUri,
        authUser = effectiveAuthUser,
        password = password,
        transport = transport,
        mediaEncryption = mediaEncryption,
        mediaEncryptionMandatory = mediaEncryptionMandatory,
        outboundProxy = outboundProxy.trim().ifBlank { null },
        registerExpirySec = registerExpirySec,
        keepAliveIntervalSec = keepAliveIntervalSec,
        port = port,
    )

    private fun BaresipNativePort.CallStats.toSnapshot() = SipCallStatsSnapshot(
        remotePeer = remotePeer,
        sipCallId = sipCallId,
        audioCodec = audioCodec,
        audioSampleRateHz = audioSampleRateHz,
        videoCodec = videoCodec,
        encryption = encryption,
        downloadKbps = downloadKbps,
        uploadKbps = uploadKbps,
        packetsRecv = packetsRecv,
        packetsSent = packetsSent,
        bytesRecv = bytesRecv,
        bytesSent = bytesSent,
        lossRateRxPercent = lossRateRxPercent,
        lossRateTxPercent = lossRateTxPercent,
        discardedPackets = discardedPackets,
        jitterMs = jitterMs,
        roundTripMs = roundTripMs,
    )
}
