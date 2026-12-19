package org.evensteven.phone.sip.baresip

import java.util.concurrent.atomic.AtomicLong
import org.evensteven.phone.model.sanitizeCallerIdName
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.sip.EncryptionGuard
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.SocksTurnRelayPolicy
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.droppedOrClampedFields
import org.evensteven.phone.sip.resolve
import org.evensteven.phone.sip.identityHostBracketedOrRaw
import org.evensteven.phone.sip.SipAudioDevicePolicy
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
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
 * Delivery confinement (#45 F2): the port listener is wrapped so every
 * event, registration included, is delivered through `eventPoster` with
 * the `engineEpoch` captured at capture time. A queued delivery whose
 * epoch no longer matches, or that arrives after close, is dropped
 * silently. The production factory MUST inject a main-looper poster
 * (for example `Handler(Looper.getMainLooper())::post`, as in
 * LinphoneEngine) when #43 wires this engine; the direct default runs
 * the delivery inline and is for JVM tests/staging only, where it keeps
 * existing single-threaded tests behaviour-identical. No locks are
 * added: poster-only confinement is deliberate, and a lock held across
 * `port.*` calls could deadlock against a native thread trying to
 * deliver while the engine thread waits inside the port. A callback
 * a port posts during `port.makeCall` therefore runs only after
 * makeCall returns and the call entry has been inserted.
 *
 * Recycled native ids (#45 F3): two distinct epochs exist and must not be
 * conflated. `engineEpoch` (F2) is engine-owned and bumped only by
 * [close] to invalidate queued deliveries. The dialog epoch is
 * port-owned, minted per native dialog incarnation, carried in every
 * call-scoped event payload, and frozen at capture. `nativeBindings`
 * maps a native id to `(logicalKey, epoch)`; `calls` is keyed by logical
 * key. A reused native id gets a new logical key (`nativeId#epoch`)
 * after its first bind, so stale app references and stale events cannot
 * touch the new incarnation. `endedNativeIds` keeps `(nativeId, epoch)`
 * tombstones for diagnostics and same-epoch late-incoming suppression;
 * it never resurrects a call.
 *
 * Off-thread attribution (#45 F1): an event (or a `makeCall` port
 * call) arriving off the constructing thread logs one category-only
 * line (event type plus `off-thread`, plus call present/absent, never
 * ids, names or numbers) through [VoipEngineListener.onSipLog]. The
 * emitting thread is sampled at the port listener, so a queueing
 * poster delivering later on the engine thread cannot erase it; the
 * present/absent call lookup still runs only at delivery, on the
 * engine thread, and is epoch-aware for recycled native ids.
 *
 * Fail-closed rules:
 * - an account that requests encryption the native build cannot provide is
 *   rejected (never registered without it);
 * - an account whose signaling route the shared descriptor refuses, or that
 *   requires the embedded relay this port does not implement, is rejected
 *   (never registered direct);
 * - an account that requires a network signaling proxy (issue #52) is
 *   rejected unless the build claims `Capabilities.socks5` (today none
 *   does); only then are the proxy spec and password carried to the port
 *   (never registered direct);
 * - an account whose media must use a relay (issue #53, RELAY_ONLY) is
 *   rejected while the build cannot restrict media to relay
 *   (`Capabilities.turnRelay` false, today always) (never registered
 *   direct); RELAY_PREFERRED is advisory only until a TURN surface
 *   exists and behaves exactly as OFF;
 * - mandatory encryption additionally requires TLS signalling and a non-NONE
 *   media encryption;
 * - an audio route that is not available is not applied;
 * - a call ends if the reported media encryption differs from its required mode.
 */
class BaresipSipEngine(
    private val port: BaresipNativePort,
    private val listener: VoipEngineListener,
    private val eventPoster: (Runnable) -> Unit = { it.run() },
    // Issue #52 Slice A: SOCKS5 signaling-only plugin loopback provider
    // (identical contract to LinphoneEngine). Returns the loopback port or
    // null when unavailable (fail-closed refusal, never direct).
    // NOTE: must not be the last parameter - existing trailing-lambda
    // callsites bind delayedScheduler below.
    private val socksRelayProvider: (SipAccount) -> Int? = { null },
    // Issue #52/#53: SOCKS5+TURN network-plugin loopback provider (identical
    // contract to LinphoneEngine). Used when signalingProxyType==SOCKS5 and
    // mediaRelayPolicy==RELAY_ONLY after SignalingRoute + MediaRelayGuard
    // validation above the port. Returns loopback port or null (fail-closed).
    private val socksTurnRelayProvider: (SipAccount) -> Int? = { null },
    // SIP TLS trust: supplies the native config at each init attempt. The app
    // passes dataDir = filesDir after SipTrustStore has written
    // <filesDir>/sip-trust/roots.pem, which the shim loads as sip.cafile with
    // server verification forced on. Default (no dataDir) keeps verification on
    // and fails TLS closed. Must not be the last parameter (see above).
    private val nativeConfig: () -> BaresipNativePort.Config = { BaresipNativePort.Config() },
    // Issue #50: delayed-task seam for the pending-connected encryption
    // timeout. Default is a shared daemon scheduler; JVM tests inject a
    // capturing fake. Stale firings are harmless (identity/epoch guards).
    private val delayedScheduler: (Runnable, Long) -> Unit = { runnable, delayMs ->
        sharedDelayedExecutor.schedule(runnable, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        Unit
    },
) : SipEngine {

    private class AccountEntry(
        val account: SipAccount,
        var attemptId: Long? = null,
        // Plugin loopback port bound at add time (#52/#53); a change forces
        // re-add/update even when the stored account is unchanged.
        val socksLoopbackPort: Int? = null,
        // Present only for accounts admitted via the SOCKS5+TURN plugin.
        val socksTurnRoute: SignalingRoute.Spec? = null,
        val socksTurnSpec: MediaRelayGuard.TurnRelaySpec? = null,
    ) {
        val isSocksTurnPlugin: Boolean get() = socksTurnRoute != null && socksTurnSpec != null
    }

    companion object { // public: tests pin ENCRYPTION_PENDING_TIMEOUT_MS (#50)
        // A native port can outlive an engine instance. Never reuse its old attempt IDs.
        val registrationIds = AtomicLong()

        /** #55 follow-up: cap on remembered ended incarnations, same shape as the coordinator's ended-key tombstone. */
        const val ENDED_NATIVE_ID_CAP = 64

        /** #55 follow-up: cap on remembered seen native ids (checker note on #581: same unbounded-growth class; ids are minted unique per call). */
        const val SEEN_NATIVE_ID_CAP = 256

        /** #50: a mandatory connect held pending encryption times out after this grace. */
        const val ENCRYPTION_PENDING_TIMEOUT_MS = 3_000L

        private val sharedDelayedExecutor =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "baresip-enc-timeout").apply { isDaemon = true }
            }
    }

    private class CallBinding(val logicalKey: String, val epoch: Long)

    private class CallEntry(
        val key: String,
        val nativeId: String,
        val epoch: Long,
        val accountId: String,
        incoming: Boolean,
        // Issue #49 residual: the mandatory-encryption mode is pinned from the
        // account snapshot at binding time (INVITE for incoming, makeCall for
        // outgoing). Account edits afterwards must never change it; a new call
        // binds a new snapshot. Null is a real pin meaning "no mode required".
        private val pinnedRequiredEncryption: SipMediaEncryption?,
        var held: Boolean = false,
        // Issue #49/#52/#53: pin SOCKS+TURN binding at call creation so mid-call
        // account edits cannot orphan re-INVITE or fail-closed TURN termination.
        val pinnedSocksTurnRoute: SignalingRoute.Spec? = null,
        val pinnedSocksTurnSpec: MediaRelayGuard.TurnRelaySpec? = null,
    ) {
        var awaitingAnswer = incoming
        var terminating = false
        // Bumped by every beginTeardown for this entry. A refused teardown
        // restores this same object (terminating back to false, identity
        // unchanged), so identity/terminating alone cannot distinguish a
        // call that entered teardown during a port lookup (#178 defect 3).
        var teardownGeneration = 0L
        // A mandatory call only connects once its pinned mode was negotiated.
        var encryptionConfirmed = false
        var pendingConnected = false
        var pendingConnectedCodec = ""
        // #595 parity: the last VideoState event said the remote peer is
        // offering a video upgrade (pending update). A local Video tap must
        // then ACCEPT that update instead of sending a fresh re-INVITE.
        var incomingVideoOffer = false

        /**
         * The binding-time pin read by every later negotiation check
         * ([handleEncryption]); answer/connected paths must never re-resolve
         * it from the live account. Every entry this engine creates is pinned,
         * so this never consults the live account. If an unpinned entry is
         * ever introduced, resolve the fallback at that call site - never
         * here - with `accounts[accountId]?.account?.requiredEncryption`
         * (commented on purpose: a live fallback here would re-open #49).
         */
        val requiredEncryptionAtBinding: SipMediaEncryption?
            get() = pinnedRequiredEncryption
    }

    private val SipAccount.requiredEncryption: SipMediaEncryption?
        get() = EncryptionGuard.requiredEncryption(mediaEncryption, mediaEncryptionMandatory)

    // Constructing thread, for #45 F1 off-thread attribution only.
    private val engineThread: Thread = Thread.currentThread()
    // Bumped only by close() so queued-but-undelivered events are dropped (#45 F2).
    private val engineEpoch = AtomicLong(0)
    // #45 F3: (nativeId, dialog epoch) tombstones, diagnostics and same-epoch
    // late-incoming suppression only. They never resurrect a call.
    private val endedNativeIds = EndedNativeTombstones<Pair<String, Long>>(ENDED_NATIVE_ID_CAP)
    // Native ids ever bound by this engine, so only the first bind uses the
    // plain native id as logical key; later incarnations get nativeId#epoch.
    private val seenNativeIds = EndedNativeTombstones<String>(SEEN_NATIVE_ID_CAP)

    private val accounts = LinkedHashMap<String, AccountEntry>()
    private val calls = LinkedHashMap<String, CallEntry>()
    private val nativeBindings = LinkedHashMap<String, CallBinding>()
    // Remove-first local teardown in flight (hangup/decline): incarnations
    // whose entry+binding were removed before the port call. A synchronous
    // CallEnded for one of these during the port call stashes its reason
    // here so the single end emitted after the port call keeps the native
    // reason; the event itself still translates to no live entry.
    private val teardownInProgress = mutableSetOf<Pair<String, Long>>()
    private val teardownEndReasons = mutableMapOf<Pair<String, Long>, String>()
    // A recycled incoming that arrived while a local teardown owned its
    // native id. finishTeardown delivers it as a fresh incarnation after the
    // port confirms, or drops it fail-closed when the teardown was refused
    // and the old entry restored. Keyed by native id; only the first
    // deferred incarnation is kept.
    private val deferredIncoming = mutableMapOf<String, BaresipNativePort.Event.IncomingCall>()

    // MessageState carries no accountId; only ids accepted from a known
    // account (received) or sent via a known account may forward state.
    private val messageAccounts = LinkedHashMap<String, String>()
    private var closed = false
    // Intentionally no cached init failure (issue #43): a failed native
    // initialization (e.g. library absent at first startup, staged later)
    // must be retried on the next syncAccounts instead of poisoning this
    // engine instance for its whole lifetime.
    // Mirrors [closed] for the poster wrapper; no second source of truth.
    private val closedFlag: Boolean
        get() = closed
    private var initialized = false
    private var muted = false

    init {
        port.setEventListener { e ->
            val g = engineEpoch.get()
            // F1 capture: sample the emitting thread now (thread identity
            // only; no map access off the engine thread). A queueing poster
            // delivers later on the engine thread, where a delivery-time
            // sample would miss that this event arrived off-thread.
            val emittedOffThread = Thread.currentThread() !== engineThread
            eventPoster {
                if (g == engineEpoch.get() && !closedFlag) onNativeEvent(e, emittedOffThread)
            }
        }
    }

    private fun markEnded(nativeId: String, epoch: Long) {
        endedNativeIds += (nativeId to epoch)
    }

    /** Remove [entry]'s binding only if it still names this incarnation. */
    private fun removeBinding(entry: CallEntry) {
        val binding = nativeBindings[entry.nativeId]
        if (binding != null && binding.logicalKey == entry.key && binding.epoch == entry.epoch) {
            nativeBindings.remove(entry.nativeId)
        }
    }

    /** True when the native id is still bound to exactly [entry]'s incarnation. */
    private fun bindingMatches(entry: CallEntry): Boolean {
        val binding = nativeBindings[entry.nativeId] ?: return false
        return binding.logicalKey == entry.key && binding.epoch == entry.epoch
    }

    private fun logicalKeyFor(nativeId: String, epoch: Long): String =
        if (nativeId in seenNativeIds) "$nativeId#$epoch" else nativeId

    private fun bind(nativeId: String, logicalKey: String, epoch: Long) {
        nativeBindings[nativeId] = CallBinding(logicalKey, epoch)
        seenNativeIds += nativeId
    }

    /**
     * Resolve a call-scoped event to the live entry of the incarnation it was
     * captured for, or null when the epoch is stale/recycled or the logical
     * key is already gone (duplicate/late delivery).
     */
    private fun translatedLiveEntry(nativeId: String, epoch: Long): CallEntry? {
        val binding = nativeBindings[nativeId] ?: return null
        if (binding.epoch != epoch) return null
        return calls[binding.logicalKey]
    }

    private class TeardownOutcome(
        val portOk: Boolean,
        val syncEndReason: String?,
        val restored: Boolean,
    )

    /** True while a local teardown owns [nativeId], whatever its epoch. */
    private fun teardownOwns(nativeId: String): Boolean =
        teardownInProgress.any { it.first == nativeId }

    /**
     * Remove-first local teardown shared by [hangup] and [decline]: the
     * entry, its binding and a tombstone are removed BEFORE the port call,
     * mirroring the mandatory-encryption terminate path, so every
     * synchronous re-entrant event during the port call translates to no
     * live entry (stale translations are dropped, never forwarded), and a
     * recycled native id's incoming is deferred until the teardown finishes
     * instead of binding underneath the port call. A synchronous CallEnded
     * during the port call is stashed by the event handler and surfaced
     * here as [TeardownOutcome.syncEndReason] so the single end the caller
     * emits keeps the native reason. When the port refuses and no
     * synchronous end (or rebind) intervened, the entry is restored
     * untouched: a failed hangup/decline keeps the call available for a
     * later native end, as before.
     */
    private fun beginTeardown(entry: CallEntry): Pair<String, Long> {
        val pair = entry.nativeId to entry.epoch
        entry.teardownGeneration++
        entry.terminating = true
        calls.remove(entry.key)
        removeBinding(entry)
        markEnded(entry.nativeId, entry.epoch)
        teardownInProgress += pair
        return pair
    }

    private fun finishTeardown(
        entry: CallEntry,
        pair: Pair<String, Long>,
        result: BaresipNativePort.Result,
    ): TeardownOutcome {
        teardownInProgress -= pair
        val syncEndReason = teardownEndReasons.remove(pair)
        val portOk = result is BaresipNativePort.Result.Ok
        if (!portOk && syncEndReason == null &&
            entry.key !in calls && entry.nativeId !in nativeBindings
        ) {
            endedNativeIds -= pair
            bind(entry.nativeId, entry.key, entry.epoch)
            calls[entry.key] = entry
            entry.terminating = false
            // The old incarnation is still alive: a recycled incoming seen
            // during the port call is contradictory, so it is dropped
            // rather than bound over the restored call.
            dropDeferredIncoming(entry.nativeId)
            return TeardownOutcome(portOk = false, syncEndReason = null, restored = true)
        }
        // The old incarnation is gone (port accepted, or ended synchronously
        // despite a refusal): deliver the deferred incoming as a fresh one.
        deliverDeferredIncoming(entry.nativeId)
        return TeardownOutcome(portOk = portOk, syncEndReason = syncEndReason, restored = false)
    }

    /** Bind a deferred incoming, or drop it fail-closed. Never called mid-teardown. */
    private fun deliverDeferredIncoming(nativeId: String) {
        val deferred = deferredIncoming.remove(nativeId) ?: return
        if (closed) {
            listener.onSipLog("evensteven: deferred incoming dropped after engine close")
            return
        }
        acceptIncoming(deferred)
    }

    /** Drop a deferred incoming because its teardown was refused and the old entry restored. */
    private fun dropDeferredIncoming(nativeId: String) {
        if (deferredIncoming.remove(nativeId) != null) {
            listener.onSipLog("evensteven: deferred incoming dropped after teardown refusal")
        }
    }

    // #45 F1: category-only attribution. Never ids, names or numbers.
    private fun logIfOffThread(category: String, callPresent: Boolean) {
        if (Thread.currentThread() !== engineThread) {
            val presence = if (callPresent) "present" else "absent"
            listener.onSipLog("evensteven: off-thread $category call=$presence")
        }
    }

    private fun logOffThreadEvent(event: BaresipNativePort.Event, emittedOffThread: Boolean) {
        // Off-thread if the port emitted it off the engine thread (captured
        // at the port listener, survives poster queueing) or if a poster
        // delivers it here off the engine thread.
        if (!emittedOffThread && Thread.currentThread() === engineThread) return
        val (callId, epoch) = when (event) {
            is BaresipNativePort.Event.IncomingCall -> event.callId to event.epoch
            is BaresipNativePort.Event.CallRinging -> event.callId to event.epoch
            is BaresipNativePort.Event.CallConnected -> event.callId to event.epoch
            is BaresipNativePort.Event.CallEnded -> event.callId to event.epoch
            is BaresipNativePort.Event.RemoteHold -> event.callId to event.epoch
            is BaresipNativePort.Event.LocalHold -> event.callId to event.epoch
            is BaresipNativePort.Event.Encryption -> event.callId to event.epoch
            is BaresipNativePort.Event.VideoState -> event.callId to event.epoch
            else -> null to null
        }
        val binding = callId?.let { nativeBindings[it] }
        val present = binding != null &&
            (epoch == null || binding.epoch == epoch) &&
            binding.logicalKey in calls
        val presence = if (present) "present" else "absent"
        listener.onSipLog("evensteven: off-thread ${event.javaClass.simpleName} call=$presence")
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
            val routeResult = SignalingRoute.resolve(account)
            val caps = port.capabilities()
            // Shared engine-neutral admission (#52/#53, identical to LinphoneEngine):
            // resolves SOCKS5 / SOCKS5+TURN plugin loopback port above the port.
            val admission: SocksTurnRelayPolicy.Admission? = (routeResult as? SignalingRoute.Spec)?.let { spec ->
                SocksTurnRelayPolicy.admit(
                    account = account,
                    route = spec,
                    nativeTurnRelayCapable = caps.turnRelay,
                    socksRelayProvider = socksRelayProvider,
                    socksTurnRelayProvider = socksTurnRelayProvider,
                )
            }
            val socksLoopbackPort = when (admission) {
                is SocksTurnRelayPolicy.Admission.SocksSignalingOnly -> admission.loopbackPort
                is SocksTurnRelayPolicy.Admission.SocksTurnPlugin -> admission.loopbackPort
                else -> null
            }
            // Overnight §2: plugin-relayed lines REQUIRE media encryption -
            // force mandatory semantics (mirrors LinphoneEngine). The
            // effective copy flows into validation, native account, and
            // the stored entry so change detection stays stable.
            val effectiveAccount = if (socksLoopbackPort != null && !account.mediaEncryptionMandatory) {
                account.copy(mediaEncryptionMandatory = true)
            } else {
                account
            }
            if (existing != null &&
                routeResult is SignalingRoute.Spec &&
                existing.account == effectiveAccount &&
                existing.socksLoopbackPort == socksLoopbackPort &&
                admission !is SocksTurnRelayPolicy.Admission.Refused
            ) {
                continue
            }
            val rejection = validateAccount(effectiveAccount, routeResult, admission, caps)
            if (rejection != null) {
                if (existing != null) {
                    removeAccount(id)
                }
                listener.onRegistrationChanged(
                    AccountStatus(id, RegistrationState.ERROR, rejection),
                )
                listener.onSipLog("evensteven: account rejected: $rejection")
                continue
            }
            if (!effectiveAccount.mediaEncryptionMandatory &&
                (effectiveAccount.transport != SipTransport.TLS ||
                    effectiveAccount.mediaEncryption == SipMediaEncryption.NONE)
            ) {
                listener.onSipLog(
                    "evensteven: WARNING account explicitly configured without encryption",
                )
            }
            // Invalidate old callbacks before entering native code, including on update failure.
            accounts.remove(id)
            // validateAccount above refused every non-Spec route and Refused admission.
            val routeSpec = (routeResult as SignalingRoute.Spec)
            val resolvedAdmission = admission ?: SocksTurnRelayPolicy.Admission.Standard
            val native = effectiveAccount.toNative(routeSpec, resolvedAdmission)
            val result = if (existing == null) port.addAccount(native) else port.updateAccount(native)
            if (result is BaresipNativePort.Result.Ok) {
                val socksTurnPlugin = resolvedAdmission as? SocksTurnRelayPolicy.Admission.SocksTurnPlugin
                accounts[id] = AccountEntry(
                    account = effectiveAccount,
                    socksLoopbackPort = socksLoopbackPort,
                    socksTurnRoute = socksTurnPlugin?.route,
                    socksTurnSpec = socksTurnPlugin?.turn,
                )
                val droppedOrClampedFields =
                    SignalingRoute.droppedOrClampedFields(effectiveAccount, SipEngineKind.BARESIP)
                if (droppedOrClampedFields.isNotEmpty()) {
                    val fieldNames = droppedOrClampedFields.sorted().joinToString(",")
                    listener.onSipLog("evensteven: account route fields not applied by this engine: $fieldNames")
                }
                register(id, refresh = false, announce = true)
            } else {
                if (existing != null) removeAccount(id)
                reportRegistrationFailure(id, result)
            }
        }
    }

    /**
     * Returns a rejection reason, or null when the account may be used.
     * Shared engine-neutral policy ([SocksTurnRelayPolicy]) mirrors
     * `LinphoneEngine`:
     * - SOCKS5 + RELAY_ONLY resolves TURN above the port and admits via
     *   [socksTurnRelayProvider] (not gated on `Capabilities.turnRelay`);
     *   invalid TURN fields or missing plugin refuse fail-closed, never direct.
     * - SOCKS5 without RELAY_ONLY admits via [socksRelayProvider] (TLS only).
     * - RELAY_ONLY without SOCKS5 continues refusing fail-closed unless
     *   `Capabilities.turnRelay` is claimed.
     * - Field names and enum tokens only in logs/details; never host/secret values.
     */
    private fun validateAccount(
        account: SipAccount,
        routeResult: SignalingRoute.Result,
        admission: SocksTurnRelayPolicy.Admission?,
        caps: BaresipNativePort.Capabilities,
    ): String? {
        when (routeResult) {
            is SignalingRoute.Refused -> {
                val proxyToken = if (account.signalingProxyType != SignalingProxyType.NONE) {
                    " " + account.signalingProxyType.name + " signalingProxyType"
                } else {
                    ""
                }
                return "invalid signaling route fields: " +
                    routeResult.fields.sorted().joinToString(",") + proxyToken
            }
            is SignalingRoute.Spec -> {
                val viaSocksLoopback = admission is SocksTurnRelayPolicy.Admission.SocksSignalingOnly ||
                    admission is SocksTurnRelayPolicy.Admission.SocksTurnPlugin
                // Per-account path binding mirrors LinphoneEngine: a SOCKS(+TURN)-
                // bound account with a valid plugin loopback port uses the plugin
                // leg; the embedded-relay requirement does not apply to it.
                if (routeResult.requiresRelay && !viaSocksLoopback) {
                    return "embedded relay required but unavailable in this engine: useEmbeddedTailscale"
                }
                if (admission is SocksTurnRelayPolicy.Admission.Refused) {
                    return when (admission.kind) {
                        SocksTurnRelayPolicy.RefusalKind.SOCKS_NON_TLS ->
                            "signaling proxy unavailable in this engine: " +
                                (routeResult.proxy?.type?.name ?: SignalingProxyType.SOCKS5.name) +
                                " signalingProxyType,transport"
                        SocksTurnRelayPolicy.RefusalKind.SOCKS_UNAVAILABLE ->
                            "signaling proxy unavailable in this engine: " +
                                (routeResult.proxy?.type?.name ?: SignalingProxyType.SOCKS5.name) +
                                " signalingProxyType"
                        SocksTurnRelayPolicy.RefusalKind.SOCKS_TURN_UNAVAILABLE ->
                            "socks+turn relay unavailable in this engine: " +
                                (routeResult.proxy?.type?.name ?: SignalingProxyType.SOCKS5.name) +
                                " signalingProxyType,mediaRelayPolicy"
                        SocksTurnRelayPolicy.RefusalKind.TURN_INVALID ->
                            "invalid TURN relay fields: " + admission.fields.sorted().joinToString(",")
                        SocksTurnRelayPolicy.RefusalKind.MEDIA_RELAY_UNAVAILABLE ->
                            "baresip build cannot restrict media to relay; refusing direct fallback: mediaRelayPolicy"
                        SocksTurnRelayPolicy.RefusalKind.MEDIA_ENCRYPTION_REQUIRED ->
                            "media encryption required for relayed calls in this engine: mediaEncryption"
                    }
                }
            }
        }
        val viaSocksLoopback = admission is SocksTurnRelayPolicy.Admission.SocksSignalingOnly ||
            admission is SocksTurnRelayPolicy.Admission.SocksTurnPlugin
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
        // On the plugin-loopback path the Go plugin owns verified TLS on the
        // remote leg and baresip talks plaintext TCP to 127.0.0.1:<port>, so
        // native TLS capability is only required for non-plugin TLS routes.
        if (!viaSocksLoopback && account.transport == SipTransport.TLS && !caps.tls) {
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
        if (closed) return // #46 residual: explicit guard (symmetry with syncAccounts).
        accounts.keys.toList().forEach { register(it, refresh = false) }
    }

    override fun onAppForeground() = reregisterAll()

    override fun onNetworkAvailable() = reregisterAll()

    override fun onPushWake() = reregisterAll()

    override fun reinviteActiveRelayCalls(relayKey: String) {
        if (closed) return
        val matchingCalls = calls.values.filter { entry ->
            !entry.terminating && !entry.awaitingAnswer && isMatchingSocksTurnCall(entry, relayKey)
        }.toList()
        matchingCalls.forEach { entry ->
            if (calls[entry.key] !== entry || entry.terminating) return@forEach
            val result = port.reinviteCall(entry.nativeId)
            reportPortResult(result, "reinviteCall")
            if (result is BaresipNativePort.Result.Ok) {
                listener.onSipLog("evensteven: SOCKS+TURN relay rebound; sent re-INVITE")
            } else {
                // Fail closed (#501 review): without a successful
                // re-INVITE the call's media still points at the dead
                // allocation. The shipped JNI shim has no re-INVITE
                // export yet, so Unsupported lands here on real builds:
                // terminate rather than silently stranding media.
                listener.onSipLog("evensteven: SOCKS+TURN relay rebound; re-INVITE unavailable, terminating call (no fallback)")
                terminateRelayCallsOnFailure(relayKey, "reinvite-unsupported")
                return@forEach
            }
        }
    }

    override fun terminateRelayCallsOnFailure(relayKey: String, reason: String) {
        if (closed) return
        val matchingCalls = calls.values.filter { entry ->
            !entry.terminating && isMatchingSocksTurnCall(entry, relayKey)
        }.toList()
        matchingCalls.forEach { entry ->
            if (calls[entry.key] !== entry || entry.terminating) return@forEach
            entry.terminating = true
            // Category-only log: never echo relayKey, accountId, callId, or raw reason.
            listener.onSipLog("evensteven: SOCKS+TURN media relay lost; terminating call (no fallback)")
            val removed = calls.remove(entry.key)
            if (removed != null) {
                removeBinding(removed)
                markEnded(removed.nativeId, removed.epoch)
            }
            val pair = entry.nativeId to entry.epoch
            teardownInProgress += pair
            port.hangup(entry.nativeId, entry.epoch)
            teardownInProgress -= pair
            teardownEndReasons.remove(pair)
            deliverDeferredIncoming(entry.nativeId)
            if (removed != null) {
                listener.onCallEnded(entry.key, "TURN media relay lost")
            }
        }
    }

    private fun isMatchingSocksTurnCall(entry: CallEntry, relayKey: String): Boolean {
        // Pin-only (#501 review): match against the route/spec captured
        // at call creation, never the live account - a mid-call account
        // edit must not orphan or newly capture this call.
        val route = entry.pinnedSocksTurnRoute ?: return false
        val turn = entry.pinnedSocksTurnSpec ?: return false
        return SocksTurnRelayPolicy.matchesRelayKey(
            relayKey = relayKey,
            accountId = entry.accountId,
            route = route,
            turn = turn,
        )
    }

    private fun reregisterAll() {
        if (closed) return // #46 residual: explicit guard (symmetry with syncAccounts).
        accounts.keys.toList().forEach { register(it, refresh = true) }
    }

    private fun removeAccount(id: String) {
        accounts.remove(id)
        messageAccounts.filterValues { it == id }.keys.toList()
            .forEach { messageAccounts.remove(it) }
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
            val entry = calls[key] ?: return@forEach
            // A synchronous CallEnded still needs the entry to notify the listener.
            release("hangup") { port.hangup(entry.nativeId, entry.epoch) is BaresipNativePort.Result.Ok }
            if (calls.remove(key) != null) {
                removeBinding(entry)
                markEnded(entry.nativeId, entry.epoch)
            }
        }
        accounts.keys.toList().forEach { id ->
            accounts.remove(id)
            release("removeAccount") { port.removeAccount(id) is BaresipNativePort.Result.Ok }
        }
        messageAccounts.clear()
        muted = false
    }

    /**
     * Full teardown of the injected native port. Kept working as
     * before for existing callers/tests; the interface terminal op
     * is [shutdown], which delegates here. Note the pre-existing
     * close() semantics are unchanged (issue #46): `closed` is set
     * before [removeAll], so synchronous CallEnded events raised by
     * the close-hangups are suppressed by the detach/`closed` guard
     * rather than forwarded as per-call ends.
     */
    fun close() {
        if (closed) return
        // Invalidate queued-but-undelivered events first (#45 F2).
        engineEpoch.incrementAndGet()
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

    /**
     * Issue #46: interface terminal close. Delegates to [close] and
     * returns true when this instance is now terminally closed. The
     * completing call returns false when teardown (for example
     * port.shutdown()) could not complete; any repeat call after the
     * instance is closed returns true (idempotent) and does not
     * re-run teardown. The success log is category-only (engine token
     * + category, no ids), and is emitted only by the call that
     * actually closes the instance.
     */
    override fun shutdown(): Boolean {
        if (closed) return true
        val wasClosed = closed
        try {
            close()
        } catch (_: Throwable) {
            return false
        }
        if (!wasClosed && closed) {
            listener.onSipLog("evensteven: engine shutdown engine=baresip category=terminal")
        }
        return closed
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

    override fun getAudioCodecs(): List<AudioCodecInfo> {
        if (closed) {
            listener.onSipLog("evensteven: getAudioCodecs refused: engine closed")
            return emptyList()
        }
        return port.audioCodecs().map {
            AudioCodecInfo(it.key, it.mimeType, it.clockRate, it.channels, it.enabled, it.description)
        }
    }

    override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        if (closed) {
            listener.onSipLog("evensteven: applyAudioCodecPreferences refused: engine closed")
            return
        }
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

    private fun targetUriOf(target: String, domain: String): String? =
        when (val resolved = SipTarget.resolve(target, domain)) {
            is SipTarget.Result.Resolved -> resolved.uri
            is SipTarget.Result.Invalid -> {
                listener.onSipLog("evensteven: invalid target")
                null
            }
        }

    // ----------------------------------------------------------- messaging

    override fun sendSipMessage(accountId: String, target: String, body: String): String? {
        if (closed) {
            listener.onSipLog("evensteven: sendSipMessage refused: engine closed")
            return null
        }
        val account = availableAccount(accountId)
        if (account == null) {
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
        val resolvedTarget = targetUriOf(target, account.identityHostBracketedOrRaw()) ?: return null
        return when (val result = port.sendMessage(accountId, resolvedTarget, body)) {
            is BaresipNativePort.Result.Ok -> {
                val messageId = result.value
                if (messageId != null) messageAccounts[messageId] = accountId
                messageId
            }
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: SIP messaging unsupported: ${result.feature}")
                null
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: SIP message failed: ${result.code}")
                null
            }
        }
    }

    // --------------------------------------------------------------- calls

    /**
     * The adapter owns target resolution: [target] is resolved with
     * [SipTarget.resolve] against the selected account's domain before the
     * port is called, mirroring LinphoneEngine. Invalid targets never
     * reach the port.
     *
     * Sync-during-dial (#45 F2): the call entry is inserted only after
     * `port.makeCall` returns. With a production poster, a callback the
     * port posts during the call is queued and runs after that return,
     * so the entry exists when it is delivered. With the direct
     * (test/staging) poster it runs inline before the entry exists,
     * as before.
     */
    override fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean,
        onCreated: (String) -> Unit
    ): String? {
        if (closed) {
            listener.onSipLog("evensteven: makeCall refused: engine closed")
            return null
        }
        val account = availableAccount(accountId)
        if (account == null) {
            listener.onSipLog("evensteven: makeCall unavailable account")
            return null
        }
        if (target.isBlank()) {
            listener.onSipLog("evensteven: makeCall needs a target")
            return null
        }
        if (!port.capabilities().audio) {
            listener.onSipLog("evensteven: audio call unsupported by this baresip build: AUDIO_CALL")
            return null
        }
        if (withVideo && !port.capabilities().video) {
            listener.onSipLog("evensteven: video call unsupported by this baresip build")
            return null
        }
        val resolvedTarget = targetUriOf(target, account.identityHostBracketedOrRaw()) ?: return null
        val result = port.makeCall(accountId, resolvedTarget, withVideo)
        // #45 F1: present/absent is sampled before insertion below.
        logIfOffThread(
            "makeCall",
            (result as? BaresipNativePort.Result.Ok)?.value
                ?.let { nativeBindings[it]?.logicalKey }
                ?.let { it in calls } ?: false,
        )
        val key = when (result) {
            is BaresipNativePort.Result.Ok -> {
                val created = result.value
                val epoch = result.epoch
                if (created == null) {
                    listener.onSipLog("evensteven: call failed: missing call id")
                    null
                } else if (epoch == null) {
                    // No capture-time identity: never bind a call we cannot tell
                    // apart from a recycled incarnation.
                    listener.onSipLog("evensteven: call failed: missing call epoch")
                    null
                } else {
                    val existing = nativeBindings[created]
                    if (existing != null && existing.logicalKey in calls) {
                        listener.onSipLog("evensteven: call id reused while live; refusing rebind")
                        null
                    } else {
                        val logicalKey = logicalKeyFor(created, epoch)
                        val accEntry = accounts[accountId]
                        bind(created, logicalKey, epoch)
                        calls[logicalKey] = CallEntry(
                            logicalKey, created, epoch, accountId, incoming = false,
                            pinnedRequiredEncryption = account.requiredEncryption,
                            pinnedSocksTurnRoute = accEntry?.socksTurnRoute,
                            pinnedSocksTurnSpec = accEntry?.socksTurnSpec,
                        )
                        logicalKey
                    }
                }
            }
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: call unsupported: ${result.feature}")
                null
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: call failed: ${result.code}")
                null
            }
        }
        return key?.also(onCreated)
    }

    override fun answer(key: String, withVideo: Boolean) {
        if (closed) {
            listener.onSipLog("evensteven: answer refused: engine closed")
            return
        }
        val call = calls[key] ?: run {
            // Issue #44: answering a call this engine no longer owns (never
            // created, already ended, or cancelled before answer) is an
            // explicit no-op, never a silent port call and never a resurrect.
            listener.onSipLog("evensteven: answer refused: unknown call")
            return
        }
        if (!call.awaitingAnswer) {
            listener.onSipLog("evensteven: answer refused: call not awaiting answer")
            return
        }
        if (!port.capabilities().audio) {
            listener.onSipLog("evensteven: audio answer unsupported by this baresip build: AUDIO_CALL")
            return
        }
        if (withVideo && !port.capabilities().video) {
            listener.onSipLog("evensteven: video answer unsupported by this baresip build")
            return
        }
        when (val result = port.answer(call.nativeId, withVideo)) {
            is BaresipNativePort.Result.Ok -> call.awaitingAnswer = false
            is BaresipNativePort.Result.Unsupported ->
                listener.onSipLog("evensteven: answer unsupported: ${result.feature}")
            is BaresipNativePort.Result.Error ->
                listener.onSipLog("evensteven: answer failed: ${result.code}")
        }
    }

    override fun setVideoWindows(remoteView: Any?, previewView: Any?) {
        if (closed) {
            listener.onSipLog("evensteven: setVideoWindows refused: engine closed")
            return
        }
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video windows unsupported by this baresip build")
            return
        }
        reportPortResult(port.setVideoWindows(remoteView, previewView), "setVideoWindows")
    }

    override fun setVideoEnabled(key: String, enabled: Boolean) {
        if (closed) {
            listener.onSipLog("evensteven: setVideoEnabled refused: engine closed")
            return
        }
        if (!knownCall(key)) return
        val nativeId = calls[key]?.nativeId ?: return
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video enable unsupported by this baresip build")
            return
        }
        // #595 parity: a pending remote video offer must be accepted, not
        // answered with a second re-INVITE. The native port tracks the pending
        // update; respondToVideoUpgrade() is its accept path.
        val result = if (enabled && calls[key]?.incomingVideoOffer == true) {
            port.respondToVideoUpgrade(nativeId, true)
        } else {
            port.setVideoEnabled(nativeId, enabled)
        }
        reportPortResult(result, "setVideoEnabled")
        // Issue #50: video renegotiation re-proves protection.
        if (result is BaresipNativePort.Result.Ok) calls[key]?.encryptionConfirmed = false
        // Issue #532: an immediately refused upgrade is surfaced instead of a
        // silent no-op. This is the port's native error code, NOT a SIP final
        // response: the shim exposes no SIP code to the host for a local
        // refusal, so the text says "native error" honestly. A remote
        // rejection of the sent re-INVITE is not observable here today.
        if (result is BaresipNativePort.Result.Error && enabled) {
            listener.onSipVideoUpgradeRejected(key, "video update failed (native error ${result.code})")
        }
    }

    override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) {
        if (closed) {
            listener.onSipLog("evensteven: respondToRemoteVideoUpgrade refused: engine closed")
            return
        }
        if (!knownCall(key)) return
        val nativeId = calls[key]?.nativeId ?: return
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video upgrade unsupported by this baresip build")
            return
        }
        val result = port.respondToVideoUpgrade(nativeId, accept)
        reportPortResult(result, "respondToRemoteVideoUpgrade")
        // Issue #50: video renegotiation re-proves protection.
        if (result is BaresipNativePort.Result.Ok) calls[key]?.encryptionConfirmed = false
        // Issue #532: same honest surfacing as setVideoEnabled above for an
        // accepted upgrade the port refused (native code, not SIP).
        if (result is BaresipNativePort.Result.Error && accept) {
            listener.onSipVideoUpgradeRejected(key, "video upgrade failed (native error ${result.code})")
        }
    }

    override fun switchCamera(): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: switchCamera refused: engine closed")
            return false
        }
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
                listener.onSipLog("evensteven: camera switch failed: ${result.code}")
                false
            }
        }
    }

    override fun canSwitchCamera(): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: canSwitchCamera refused: engine closed")
            return false
        }
        return port.capabilities().video && port.canSwitchCamera()
    }

    override fun verifyZrtpSas(key: String, verified: Boolean) {
        if (closed) {
            listener.onSipLog("evensteven: verifyZrtpSas refused: engine closed")
            return
        }
        if (!knownCall(key)) return
        val nativeId = calls[key]?.nativeId ?: return
        if (!port.capabilities().zrtpSas) {
            listener.onSipLog("evensteven: ZRTP SAS verification unsupported by this baresip build")
            return
        }
        reportPortResult(port.verifyZrtpSas(nativeId, verified), "verifyZrtpSas")
    }

    override fun decline(key: String, busy: Boolean): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: decline refused: engine closed")
            return false
        }
        if (!knownCall(key)) return false
        val entry = calls[key] ?: return false
        // Remove-first, like hangup below and the mandatory-encryption
        // terminate path: a synchronous event during the port decline must
        // not translate to this incarnation (or block a recycled rebind).
        // Decline emits no synthetic end of its own; a synchronous native
        // end stashed during the port call is forwarded exactly once.
        val pair = beginTeardown(entry)
        val outcome = finishTeardown(entry, pair, port.decline(entry.nativeId, entry.epoch, busy))
        if (outcome.restored) return false
        outcome.syncEndReason?.let { listener.onCallEnded(key, it) }
        return outcome.portOk
    }

    override fun hangup(key: String): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: hangup refused: engine closed")
            return false
        }
        if (!knownCall(key)) return false
        val entry = calls[key] ?: return false
        // Remove-first: capture nativeId/epoch from the entry, remove the
        // entry+binding and tombstone BEFORE the port hangup (mirroring the
        // mandatory-encryption terminate path), so a synchronous
        // CallConnected/CallEnded/ringing/hold/video event during the port
        // call is dropped as stale instead of translating to this call.
        // Exactly one end is emitted below: the stashed native reason when
        // the port ended the call synchronously, else "local hangup". A
        // refused port hangup with no synchronous end restores the call.
        val pair = beginTeardown(entry)
        val outcome = finishTeardown(entry, pair, port.hangup(entry.nativeId, entry.epoch))
        if (outcome.restored) return false
        listener.onCallEnded(key, outcome.syncEndReason ?: "local hangup")
        return outcome.portOk
    }

    override fun hasCall(key: String): Boolean = calls.containsKey(key)

    /**
     * Issue #55 live gate: the entry must exist, still be awaiting answer on
     * an incoming entry (outgoing entries start with awaitingAnswer=false),
     * and not be terminating. Default-off engines fail closed instead.
     */
    override fun isLiveIncomingCall(key: String): Boolean {
        if (closed) return false
        val entry = calls[key] ?: return false
        return entry.awaitingAnswer && !entry.terminating
    }

    override fun reconcileEnd(key: String): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: reconcileEnd refused: engine closed")
            return false
        }
        val entry = calls[key] ?: return false
        return when (port.dialogState(entry.nativeId, entry.epoch)) {
            BaresipNativePort.DialogState.Ended -> {
                // The port query may re-enter; only end the entry queried,
                // and only while its binding still names that incarnation.
                if (calls[key] !== entry || !bindingMatches(entry)) {
                    false
                } else {
                    if (calls.remove(key) != null) {
                        removeBinding(entry)
                        markEnded(entry.nativeId, entry.epoch)
                    }
                    listener.onCallEnded(key, "Call ended")
                    false
                }
            }
            BaresipNativePort.DialogState.Alive -> calls[key] === entry && bindingMatches(entry)
            BaresipNativePort.DialogState.Unknown -> false
        }
    }

    override fun getCallStats(key: String): SipCallStatsSnapshot? {
        if (closed) {
            listener.onSipLog("evensteven: getCallStats refused: engine closed")
            return null
        }
        val entry = calls[key] ?: return null
        if (!port.capabilities().callStats) {
            listener.onSipLog("evensteven: call stats unsupported by this baresip build")
            return null
        }
        return port.callStats(entry.nativeId)?.toSnapshot()
    }

    override fun setMute(muted: Boolean) {
        if (closed) {
            listener.onSipLog("evensteven: setMute refused: engine closed")
            return
        }
        val result = port.setMute(muted)
        reportPortResult(result, "setMute")
        if (result is BaresipNativePort.Result.Ok) this.muted = muted
    }

    override fun canHold(): Boolean = !closed && port.capabilities().hold // #57.

    override fun setHold(key: String, hold: Boolean): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: setHold refused: engine closed")
            return false
        }
        if (!knownCall(key)) return false
        val entry = calls[key] ?: return false
        if (!port.capabilities().hold) {
            listener.onSipLog("evensteven: hold unsupported by this baresip build: HOLD")
            return false
        }
        // Result.Ok below is acceptance, not confirmation: accepted holds
        // stay pending in the coordinator until the port emits
        // Event.LocalHold (the only path that emits onSipLocalHoldChanged
        // from this engine, #57), or expire to LocalHoldState.UNCERTAIN
        // if the build never reports it. entry.held remains the adapter-
        // local DTMF gate, set synchronously on acceptance.
        val result = port.hold(entry.nativeId, hold)
        reportPortResult(result, "setHold")
        return if (result is BaresipNativePort.Result.Ok && calls[key] === entry) {
            entry.held = hold
            // Issue #50: a resume is a fresh negotiation — drop the stale
            // confirmation so post-resume media must re-prove protection
            // (a repeat connect is gated again, a downgrade terminates).
            if (!hold) entry.encryptionConfirmed = false
            true
        } else {
            false
        }
    }

    // Issue #60 S2 staging: no recording port operation exists yet, so every
    // recording op fails closed pre-port, whether or not caps.recording is
    // set. The adapter never touches the port for recording.
    override fun canRecordCall(): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: canRecordCall refused: engine closed")
            return false
        }
        if (!port.capabilities().recording) {
            listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
            return false
        }
        listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
        return false
    }

    override fun startRecording(key: String, path: String): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: startRecording refused: engine closed")
            return false
        }
        if (!knownCall(key)) return false
        if (!port.capabilities().recording) {
            listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
            return false
        }
        listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
        return false
    }

    override fun stopRecording(key: String): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: stopRecording refused: engine closed")
            return false
        }
        if (!knownCall(key)) return false
        if (!port.capabilities().recording) {
            listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
            return false
        }
        listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
        return false
    }

    /**
     * Issue #59: never claim conference while the native port exposes no
     * conference operation, even when a build advertises
     * [BaresipNativePort.Capabilities.conf]. Stated explicitly so the answer
     * cannot drift with the port capability or the interface default.
     */
    override fun canConference(): Boolean = false

    // Issue #59 staging: gate on caps.conf like the video operations.
    // The port exposes no conference operation yet (#44), so even a
    // conf-capable build cannot delegate today; fail explicitly and
    // leave the port untouched either way.
    override fun mergeIntoConference(keys: List<String>): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: mergeIntoConference refused: engine closed")
            return false
        }
        if (!port.capabilities().conf) {
            listener.onSipLog("evensteven: mergeIntoConference unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
            return false
        }
        listener.onSipLog("evensteven: mergeIntoConference unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
        return false
    }

    override fun removeParticipant(key: String): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: removeParticipant refused: engine closed")
            return false
        }
        if (!port.capabilities().conf) {
            listener.onSipLog("evensteven: removeParticipant unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
            return false
        }
        listener.onSipLog("evensteven: removeParticipant unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
        return false
    }

    override fun sendDtmf(key: String, digit: Char): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: sendDtmf refused: engine closed")
            return false
        }
        val entry = calls[key] ?: run {
            listener.onSipLog("DTMF refused: unknown call")
            return false
        }
        if (!port.capabilities().dtmf) {
            listener.onSipLog("evensteven: DTMF unsupported by this baresip build: DTMF")
            return false
        }
        // Normalize/validate via shared policy before any native/port call.
        // Issue #58 step 3: this path shares sendDtmfOnce, so the same
        // held-call refusal (one digit-free log line, nothing to the port)
        // applies here via the adapter-local entry.held flag.
        return listener.sendDtmfOnce(digit, held = entry.held) {
            port.sendDtmf(entry.nativeId, it) is BaresipNativePort.Result.Ok
        }
    }

    // The port controls a global route. Only an explicit null key or a live call may use it.
    override fun setAudioRoute(key: String?, route: AudioRoute) {
        if (closed) {
            listener.onSipLog("evensteven: setAudioRoute refused: engine closed")
            return
        }
        val target = key?.let { calls[it] ?: return }
        val teardownGenerationAtStart = target?.teardownGeneration
        if (!port.capabilities().audioRoute) {
            listener.onSipLog("evensteven: audio route unsupported by this baresip build: AUDIO_ROUTE")
            return
        }
        if (route !in availableRoutes()) {
            listener.onSipLog(
                "evensteven: " + SipAudioDevicePolicy.describe(
                    route = route,
                    outputType = null,
                    inputType = null,
                    inputMatchesRoute = false,
                    outputPresent = false
                )
            )
            // #56: the same unavailable classification is published for the
            // live call. The port reports no confirmed device route here, so
            // both confirmed sides stay unknown (null) instead of echoing the
            // request. No capture route is exposed by this port at all.
            // Native route discovery can end a call and reuse its key before returning.
            if (key != null) {
                // #178 defect 3: recheck immediately before publishing. The
                // generation term also refuses a teardown that began and was
                // refused/restored during the lookup above, which identity
                // and terminating (reset on restore) cannot distinguish.
                if (closed || target == null || target.terminating ||
                    teardownOwns(target.nativeId) || calls[key] !== target ||
                    target.teardownGeneration != teardownGenerationAtStart
                ) return
                val classes = SipAudioDevicePolicy.unavailableRouteClasses(route)
                listener.onAudioRouteReported(key, classes.requested, classes.playback, classes.capture)
            }
            return
        }
        // Native route discovery can end a call and reuse its key before returning.
        if (key != null && calls[key] !== target) return
        // #56 parity deferred on this path: BaresipNativePort.Result.Ok carries
        // no route class, and Event.AudioDevicesChanged has no route payload.
        // currentRoute() would be a second query, not the applied-route event,
        // so nothing is published here rather than fabricating a confirmation.
        // A native per-call playback/capture route event is needed to close it.
        reportPortResult(port.setAudioRoute(route), "setAudioRoute")
    }

    // #178 F12: availableCaptureRoutes() intentionally not overridden — the
    // native port exposes no separate capture-device list, so the SipEngine
    // default (mirror availableRoutes()) applies.
    override fun availableRoutes(): Set<AudioRoute> {
        if (closed) {
            listener.onSipLog("evensteven: availableRoutes refused: engine closed")
            return emptySet()
        }
        return port.availableRoutes()
    }

    override fun currentRoute(key: String?): AudioRoute? {
        if (closed) {
            listener.onSipLog("evensteven: currentRoute refused: engine closed")
            return null
        }
        return if (key == null) port.currentRoute(null)
        else calls[key]?.let { port.currentRoute(it.nativeId) }
    }

    // ------------------------------------------------------ native mapping

    /**
     * Bind and announce one incoming call: the single normal path shared by
     * the [BaresipNativePort.Event.IncomingCall] event and the deferred
     * delivery after a teardown (see [deferredIncoming]). The account is
     * re-checked here, so a deferred incoming whose account vanished is hung
     * up on the port exactly like a live one.
     */
    private fun acceptIncoming(event: BaresipNativePort.Event.IncomingCall) {
        val accountEntry = accounts[event.accountId]
        val account = accountEntry?.account
        if (account == null) {
            // #49: visible refusal parity with the Linphone binder path.
            listener.onIncomingRejected(
                event.callId, event.number, event.name, tier = "unresolved", candidates = 0
            )
            port.hangup(event.callId, event.epoch)
            return
        }
        val logicalKey = logicalKeyFor(event.callId, event.epoch)
        bind(event.callId, logicalKey, event.epoch)
        calls[logicalKey] = CallEntry(
            logicalKey, event.callId, event.epoch, event.accountId,
            incoming = true, pinnedRequiredEncryption = account.requiredEncryption,
            pinnedSocksTurnRoute = accountEntry.socksTurnRoute,
            pinnedSocksTurnSpec = accountEntry.socksTurnSpec,
        )
        // Native event carries name and number separately; name == number is the folded username.
        // #49: pin displayed identity/policy from the captured account (the
        // same snapshot the per-call encryption pin was taken from).
        val snapshot = IncomingAccountSnapshot(
            lineLabel = account.effectiveLabel,
            transportLabel = account.transport.label,
            mediaEncryption = account.mediaEncryption,
            enabledAtPin = account.enabled,
        )
        listener.onIncomingCall(
            logicalKey, event.accountId, event.number, event.name, event.hasVideoOffer,
            hasDisplayName = event.name.isNotBlank() && event.name != event.number,
            accountSnapshot = snapshot,
        )
    }

    private fun onNativeEvent(event: BaresipNativePort.Event, emittedOffThread: Boolean = false) {
        logOffThreadEvent(event, emittedOffThread)
        if (closed) return
        when (event) {
            is BaresipNativePort.Event.Registration -> {
                if (accounts[event.accountId]?.attemptId != event.attemptId) return
                listener.onRegistrationChanged(
                    AccountStatus(event.accountId, event.state, event.detail),
                )
            }
            is BaresipNativePort.Event.IncomingCall -> {
                val binding = nativeBindings[event.callId]
                if (binding != null) {
                    val existing = calls[binding.logicalKey]
                    if (binding.epoch == event.epoch) {
                        listener.onSipLog(
                            if (existing != null) {
                                "evensteven: duplicate incoming for call suppressed"
                            } else {
                                "evensteven: incoming for ended call suppressed"
                            },
                        )
                        return
                    }
                    if (existing != null) {
                        // Fail closed: a recycled native id must not replace a
                        // call that is still live.
                        listener.onSipLog("evensteven: recycled incoming while call live suppressed")
                        return
                    }
                } else if ((event.callId to event.epoch) in endedNativeIds) {
                    // Same-epoch late delivery for an incarnation already ended.
                    listener.onSipLog("evensteven: incoming for ended call suppressed")
                    return
                }
                if (teardownOwns(event.callId)) {
                    // A local teardown owns this native id until its port call
                    // returns: never bind a new incarnation underneath it.
                    // finishTeardown delivers it after the port confirms, or
                    // drops it fail-closed when the old entry is restored.
                    if (deferredIncoming.containsKey(event.callId)) {
                        listener.onSipLog("evensteven: extra incoming during teardown suppressed")
                    } else {
                        deferredIncoming[event.callId] = event
                        listener.onSipLog("evensteven: incoming during teardown deferred")
                    }
                    return
                }
                acceptIncoming(event)
            }
            is BaresipNativePort.Event.CallRinging -> {
                val entry = translatedLiveEntry(event.callId, event.epoch)
                if (entry != null) {
                    listener.onCallRinging(entry.key, event.earlyMedia)
                } else {
                    listener.onSipLog("evensteven: late ringing for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.CallConnected -> {
                val call = translatedLiveEntry(event.callId, event.epoch)
                if (call != null && !call.terminating) {
                    call.awaitingAnswer = false
                    // Hold the connect until a mandatory call has negotiated its
                    // pinned mode; a matching Encryption event then connects it.
                    if (call.requiredEncryptionAtBinding != null && !call.encryptionConfirmed) {
                        val wasPending = call.pendingConnected
                        call.pendingConnected = true
                        call.pendingConnectedCodec = event.codecName
                        // #50: a held mandatory connect must not wait forever
                        // for an Encryption event that never comes.
                        if (!wasPending) scheduleEncryptionPendingTimeout(call)
                    } else {
                        listener.onCallConnected(call.key, event.codecName)
                    }
                } else {
                    listener.onSipLog("evensteven: late connect for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.CallEnded -> {
                // Terminate exactly once: a duplicate/late end for an already
                // terminated (or never-known) call is suppressed.
                val entry = translatedLiveEntry(event.callId, event.epoch)
                if (entry != null) {
                    calls.remove(entry.key)
                    removeBinding(entry)
                    markEnded(entry.nativeId, entry.epoch)
                    // #532: the shim's reason text is the only code source on
                    // this engine; never forward a blank reason as-is.
                    listener.onCallEnded(entry.key, event.reason.ifBlank { "Call ended" })
                } else {
                    // An incarnation deferred during teardown that already
                    // ended natively must never be delivered afterwards.
                    val deferred = deferredIncoming[event.callId]
                    if (deferred != null && deferred.epoch == event.epoch) {
                        deferredIncoming.remove(event.callId)
                        markEnded(event.callId, event.epoch)
                        listener.onSipLog("evensteven: deferred incoming ended before delivery suppressed")
                        return
                    }
                    // A synchronous end raised inside a hangup/decline port
                    // call for this incarnation: the translation is dropped
                    // (no live entry), but the reason is stashed so the
                    // single end emitted by that teardown keeps it.
                    val pair = event.callId to event.epoch
                    if (pair in teardownInProgress && pair !in teardownEndReasons) {
                        teardownEndReasons[pair] = event.reason
                    }
                    listener.onSipLog("evensteven: duplicate/late end for call suppressed")
                }
            }
            is BaresipNativePort.Event.RemoteHold -> {
                val entry = translatedLiveEntry(event.callId, event.epoch)
                if (entry != null) {
                    entry.held = event.onHold
                    // Issue #50: remote resume is also a renegotiation.
                    if (!event.onHold) entry.encryptionConfirmed = false
                    listener.onRemoteHoldChanged(entry.key, event.onHold)
                } else {
                    listener.onSipLog("evensteven: late remote-hold for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.LocalHold -> {
                // #57: native confirmation of OUR hold/resume. This is the
                // only path that emits onSipLocalHoldChanged; port.hold Ok
                // alone is acceptance, never confirmation.
                val entry = translatedLiveEntry(event.callId, event.epoch)
                if (entry != null) {
                    entry.held = event.onHold
                    listener.onSipLocalHoldChanged(entry.key, event.onHold)
                } else {
                    listener.onSipLog("evensteven: late local-hold for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.Encryption -> {
                val entry = translatedLiveEntry(event.callId, event.epoch)
                if (entry == null) {
                    // Late encryption callback for an already-terminated call:
                    // the mandatory-encryption hangup must not fire twice, and
                    // no encryption-change may be forwarded for a dead call.
                    listener.onSipLog("evensteven: late encryption for ended call suppressed")
                } else {
                    handleEncryption(event, entry)
                }
            }
            is BaresipNativePort.Event.VideoState -> {
                // Suppressed silently for unknown/stale calls: video-state
                // chatter must not resurrect UI, and must not pollute the
                // SIP log stream other tests/consumers observe verbatim.
                val entry = translatedLiveEntry(event.callId, event.epoch)
                if (entry != null) {
                    entry.incomingVideoOffer = event.incomingVideoOffer
                    listener.onCallVideoStateChanged(
                        entry.key, event.localVideoEnabled, event.remoteVideoEnabled,
                        event.incomingVideoOffer, event.canSwitchCamera,
                    )
                }
            }
            BaresipNativePort.Event.AudioDevicesChanged -> listener.onAudioDevicesChanged()
            is BaresipNativePort.Event.SipLog ->
                listener.onSipLog("evensteven: native diagnostic suppressed")
            is BaresipNativePort.Event.MessageReceived -> {
                if (event.accountId !in accounts) {
                    listener.onSipLog("evensteven: message for unknown account suppressed")
                } else {
                    if (event.messageId.isNotBlank()) {
                        messageAccounts[event.messageId] = event.accountId
                    }
                    listener.onSipMessageReceived(
                        event.accountId, event.fromAddress, event.fromName, event.body, event.messageId,
                    )
                }
            }
            is BaresipNativePort.Event.MessageState -> {
                if (event.messageId !in messageAccounts) {
                    listener.onSipLog("evensteven: message state for unknown message suppressed")
                } else {
                    listener.onSipMessageStateChanged(
                        event.messageId, event.status, event.errorDetail,
                    )
                }
            }
        }
    }

    /** Check every negotiation against the mode required when the call started. */
    private fun handleEncryption(event: BaresipNativePort.Event.Encryption, entry: CallEntry) {
        val required = entry.requiredEncryptionAtBinding
        val encName = event.encryption.name
        val reqName = required?.name ?: SipMediaEncryption.NONE.name
        if (EncryptionGuard.decide(required, event.encryption) == EncryptionGuard.Decision.Terminate) {
            val reason = if (event.encryption == SipMediaEncryption.NONE) {
                "unencrypted media rejected"
            } else {
                "unexpected media encryption"
            }
            terminateForEncryption(entry, reason, encName, reqName)
            return
        }
        entry.encryptionConfirmed = true
        listener.onSipLog("evensteven: encryption enc=" + encName + " required=" + reqName)
        if (entry.pendingConnected) {
            entry.pendingConnected = false
            // The log above may re-enter and end the call; only connect the
            // entry still current for this logical key.
            if (calls[entry.key] === entry) {
                listener.onCallConnected(entry.key, entry.pendingConnectedCodec)
            }
        }
        listener.onCallEncryptionChanged(
            entry.key, event.encryption, event.verified, event.sasToken,
        )
    }

    /**
     * Issue #50: the single mandatory-encryption termination path (explicit
     * mismatch, and the pending-connected timeout). Terminates exactly once
     * with no fallback route.
     */
    private fun terminateForEncryption(entry: CallEntry, reason: String, encName: String, reqName: String) {
        listener.onSipLog("evensteven: call " + reason + "; terminating (no fallback) enc=" + encName + " required=" + reqName)
        // Remove BEFORE the port hangup: the native side may re-enter
        // synchronously with CallEnded, which must then be recognised as
        // the duplicate it is (exactly one onCallEnded overall). The
        // synthetic end below is emitted only if the call is still ours
        // to end — i.e. remove() returned the entry. Removal also discards
        // any deferred connect: the listener never sees this call connected.
        val removed = calls.remove(entry.key)
        if (removed != null) {
            removeBinding(removed)
            markEnded(removed.nativeId, removed.epoch)
        }
        // Same teardown window as hangup/decline: a recycled incoming for
        // this native id is deferred, never bound underneath the port
        // call. The synthetic reason below is the security-relevant one;
        // a synchronous native end is stashed and discarded exactly once
        // so it can never leak into a later teardown.
        val pair = entry.nativeId to entry.epoch
        teardownInProgress += pair
        port.hangup(entry.nativeId, entry.epoch)
        teardownInProgress -= pair
        teardownEndReasons.remove(pair)
        deliverDeferredIncoming(entry.nativeId)
        if (removed != null) {
            listener.onCallEnded(entry.key, reason)
        }
    }

    /**
     * Issue #50: if a mandatory connect is still held pending its Encryption
     * event when the grace elapses, terminate once (no fallback) instead of
     * sitting in CONNECTING forever. Delivered through [eventPoster] with
     * the epoch captured now; identity + pending guards make stale firings
     * (confirmed, ended, or replaced meanwhile) no-ops.
     */
    private fun scheduleEncryptionPendingTimeout(entry: CallEntry) {
        val capturedEpoch = engineEpoch.get()
        val requiredName = entry.requiredEncryptionAtBinding?.name ?: SipMediaEncryption.NONE.name
        delayedScheduler({
            eventPoster {
                if (closed || capturedEpoch != engineEpoch.get()) return@eventPoster
                val current = calls[entry.key]
                if (current === entry && current.pendingConnected && !current.terminating) {
                    terminateForEncryption(entry, "unencrypted media rejected", SipMediaEncryption.NONE.name, requiredName)
                }
            }
        }, ENCRYPTION_PENDING_TIMEOUT_MS)
    }

    private fun knownCall(key: String): Boolean {
        if (key in calls) return true
        listener.onSipLog("evensteven: unknown call")
        return false
    }

    private fun reportPortResult(result: BaresipNativePort.Result, operation: String) {
        when (result) {
            is BaresipNativePort.Result.Ok -> Unit
            is BaresipNativePort.Result.Unsupported ->
                listener.onSipLog("evensteven: $operation unsupported: ${result.feature}")
            is BaresipNativePort.Result.Error ->
                listener.onSipLog("evensteven: $operation failed: ${result.code}")
        }
    }

    private fun ensureInitialized(): String? {
        if (initialized) return null
        // No failure caching (issue #43): repeated startup after a failed
        // initialization re-attempts port.initialize instead of replaying
        // the first failure forever.
        return when (val result = port.initialize(nativeConfig())) {
            is BaresipNativePort.Result.Ok -> {
                initialized = true
                null
            }
            is BaresipNativePort.Result.Unsupported -> "initialize unsupported: ${result.feature}"
            is BaresipNativePort.Result.Error -> "initialize failed: ${result.code}"
        }
    }

    private fun SipAccount.toNative(
        spec: SignalingRoute.Spec,
        admission: SocksTurnRelayPolicy.Admission = SocksTurnRelayPolicy.Admission.Standard,
    ): BaresipNativePort.Account {
        // Issue #52/#53: when the SOCKS(+TURN) network plugin supplied a
        // loopback leg, the native account routes plaintext TCP solely to
        // 127.0.0.1:<loopbackPort> (identical to LinphoneEngine) with proxy
        // AND TURN specs/passwords cleared at the port boundary — the plugin
        // owns SOCKS auth, verified remote TLS, and TURN media relaying.
        val loopbackPort = when (admission) {
            is SocksTurnRelayPolicy.Admission.SocksSignalingOnly -> admission.loopbackPort
            is SocksTurnRelayPolicy.Admission.SocksTurnPlugin -> admission.loopbackPort
            else -> null
        }
        val viaSocksLoopback = loopbackPort != null && loopbackPort > 0
        val viaSocksTurnPlugin = admission is SocksTurnRelayPolicy.Admission.SocksTurnPlugin
        val nativeTurn = (admission as? SocksTurnRelayPolicy.Admission.NativeTurnRelay)?.turn
        return BaresipNativePort.Account(
        id = id,
        // Identity URI from the descriptor (issue #51): bare identity host,
        // bracketed for IPv6, with any scheme prefix or embedded port in the
        // stored domain stripped. The raw SipAccount.sipUri would embed those.
        uri = "sip:$cleanUser@${spec.identityHostBracketed}",
        authUser = effectiveAuthUser,
        password = password,
        transport = if (viaSocksLoopback) SipTransport.TCP else spec.transport,
        mediaEncryption = mediaEncryption,
        mediaEncryptionMandatory = mediaEncryptionMandatory,
        outboundProxy = if (viaSocksLoopback) null else outboundProxy.trim().ifBlank { null },
        registerExpirySec = registerExpirySec,
        keepAliveIntervalSec = keepAliveIntervalSec,
        // Resolved route port from the descriptor; on the plugin loopback path
        // both carry the loopback relay port.
        port = if (viaSocksLoopback) loopbackPort!! else spec.routePort ?: spec.transport.defaultPort,
        routeHostBare = if (viaSocksLoopback) "127.0.0.1" else spec.routeHostBare,
        routePort = if (viaSocksLoopback) loopbackPort else spec.routePort,
        tlsServerName = spec.tlsServerName,
        requiresRelay = if (viaSocksLoopback) false else spec.requiresRelay,
        useEmbeddedTailscale = if (viaSocksLoopback) false else useEmbeddedTailscale,
        // Cleared on the plugin-loopback path (plugin owns proxy + credentials;
        // the engine must never re-dial or see proxy passwords).
        signalingProxyType = if (viaSocksLoopback) SignalingProxyType.NONE else spec.proxy?.type ?: SignalingProxyType.NONE,
        signalingProxyHost = if (viaSocksLoopback) "" else spec.proxy?.hostBare ?: "",
        signalingProxyPort = if (viaSocksLoopback) null else spec.proxy?.port,
        signalingProxyUsername = if (viaSocksLoopback) "" else spec.proxy?.username ?: "",
        signalingProxyAuthRequired = if (viaSocksLoopback) false else spec.proxy?.authRequired ?: false,
        signalingProxyPassword = if (viaSocksLoopback || spec.proxy == null) "" else signalingProxyPassword,
        // On the SOCKS+TURN plugin path, mediaRelayPolicy and TURN specs/passwords
        // are cleared at the port boundary (STUN/ICE/native TURN disabled: baresip
        // talks solely to 127.0.0.1:<loopbackPort>, plugin enforces TURN).
        // Non-SOCKS RELAY_ONLY reaches here only when Capabilities.turnRelay==true.
        mediaRelayPolicy = if (viaSocksTurnPlugin) MediaRelayPolicy.OFF else mediaRelayPolicy,
        turnRelayHost = if (viaSocksTurnPlugin) "" else nativeTurn?.hostBare ?: "",
        turnRelayPort = if (viaSocksTurnPlugin) null else nativeTurn?.port,
        turnRelayUsername = if (viaSocksTurnPlugin) "" else nativeTurn?.username ?: "",
        turnRelayPassword = if (viaSocksTurnPlugin || nativeTurn == null) "" else turnRelayPassword,
        turnRelayRealm = if (viaSocksTurnPlugin) "" else nativeTurn?.realm ?: "",
        displayName = sanitizeCallerIdName(callerIdName),
        )
    }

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
        iceState = iceState,
    )
}
