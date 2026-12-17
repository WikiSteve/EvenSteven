package org.evensteven.phone.sip

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.linphone.core.Account
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.ChatMessage
import org.linphone.core.ChatMessageListenerStub
import org.linphone.core.ChatRoom
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.MediaDirection
import org.linphone.core.MediaEncryption
import org.linphone.core.PayloadType
import org.linphone.core.Reason
import org.evensteven.feature.BundledFeatures
import org.evensteven.feature.OptionalFeature
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.routing.SipTarget
import java.io.File
import java.util.UUID
import org.linphone.core.RegistrationState as LinRegState

/**
 * SIP/RTP engine built on Linphone SDK (liblinphone, GPLv3).
 * Zero GMS, zero Firebase, zero push telemetry.
 * Must be created and used on the main thread.
 */
class LinphoneEngine(
    context: Context,
    private val listener: VoipEngineListener,
    private val embeddedTailscaleRelayProvider: (SipAccount) -> Int? = { null },
    private val onTransportRecovery: (SipAccount) -> Unit = {},
    private val pushContactParamsProvider: () -> String? = { null }
) : SipEngine {

    private val factory: Factory = Factory.instance()
    private val core: Core
    private val mainHandler = Handler(Looper.getMainLooper())

    private val accounts = HashMap<String, Account>()
    private val accountMeta = HashMap<String, SipAccount>()
    private val registrationFields = HashMap<String, List<Any>>()
    private val recoveryRunnables = HashMap<String, Runnable>()
    private val consecutive503Failures = HashMap<String, Int>()

    private val invite = OutgoingInvite<Call>()
    private val calls = HashMap<String, Call>()
    private val requiredByKey = HashMap<String, SipMediaEncryption>()
    private val incomingPins = HashMap<String, Pair<String, SipMediaEncryption>>()
    private val connectedKeys = HashSet<String>()
    private val remoteHeldKeys = HashSet<String>()
    // Calls the core reported locally paused; StreamsRunning only confirms a
    // resume when the call was actually paused first.
    private val locallyPausedKeys = HashSet<String>()
    private val endedKeys = HashSet<String>()

    private var lastBluetoothDeviceRefresh: Long? = null
    private var pendingBluetoothRetry: Pair<String, Runnable>? = null

    // Issue #46 terminal-close state. Set LAST in shutdown() (after the
    // listener is removed and the core stopped) so call-end callbacks
    // emitted synchronously by terminateAllCalls still flow through
    // finishCall/endedKeys exactly once. See shutdown().
    @Volatile
    private var closedFlag = false

    // Outcome of the (single) shutdown sequence's core.stop() step;
    // false until a sequence completes, and false if stop() threw.
    private var shutdownStopSucceeded = false

    // Re-entrancy guard: a listener callback fired synchronously by
    // terminateAllCalls during shutdown must not start a second sequence.
    private var shutdownInProgress = false

    private val coreListener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: LinRegState,
            message: String
        ) {
            if (closedFlag) return
            handleRegistration(account, state, message)
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State,
            message: String
        ) {
            if (closedFlag) return
            if (state == Call.State.IncomingReceived || state == Call.State.IncomingEarlyMedia) {
                handleCallState(call, state, message)
            } else {
                invite.dispatchState(call, state.isTerminal(), ::storedKeyOf) {
                    handleCallState(call, state, message)
                }
            }
        }

        override fun onCallEncryptionChanged(
            core: Core,
            call: Call,
            mediaEncryptionEnabled: Boolean,
            authenticationToken: String?
        ) {
            if (closedFlag) return
            val key = keyOf(call)
            if (key != null) {
                emitEncryptionState(key, call, authenticationToken)
            } else if (invite.active) {
                invite.defer(call) { keyOf(call)?.let { emitEncryptionState(it, call, authenticationToken) } }
            }
        }

        override fun onAudioDevicesListUpdated(core: Core) {
            if (closedFlag) return
            listener.onAudioDevicesChanged()
        }

        override fun onAudioDeviceChanged(core: Core, audioDevice: AudioDevice) {
            if (closedFlag) return
            listener.onAudioDevicesChanged()
        }

        override fun onMessageReceived(core: Core, chatRoom: ChatRoom, message: ChatMessage) {
            if (closedFlag) return
            handleIncomingSipMessage(chatRoom, message)
        }
    }

    init {
        factory.setDebugMode(false, "EvenSteven")
        val nativeLibDir = context.applicationContext.applicationInfo?.nativeLibraryDir
        if (!nativeLibDir.isNullOrBlank()) {
            runCatching { factory.mspluginsDir = nativeLibDir }
        }
        core = factory.createCore(null, null, context.applicationContext)
        if (BuildConfig.DEBUG) {
            val labCaFile = File(context.applicationContext.filesDir, "sip-lab-ca.pem")
            if (labCaFile.isFile) {
                core.setRootCa(labCaFile.absolutePath)
                core.verifyServerCertificates(true)
                core.verifyServerCn(true)
            }
        }
        core.setUserAgent("EvenSteven", "1.0")
        core.setIpv6Enabled(false)
        core.setVideoCaptureEnabled(true)
        core.setVideoDisplayEnabled(true)
        core.videoActivationPolicy?.let { policy ->
            policy.automaticallyInitiate = false
            policy.automaticallyAccept = false
            core.videoActivationPolicy = policy
        }
        selectPreferredFrontCamera()
        core.setKeepAliveEnabled(true)
        core.setNativeRingingEnabled(false)
        core.setPushNotificationEnabled(false)
        core.setRegisterOnlyWhenNetworkIsUp(false)
        core.setSipTransportTimeout(10000)
        core.isAdaptiveRateControlEnabled = true
        core.config.setBool("sip", "use_rport", true)
        core.config.setBool("sip", "guess_hostname", true)
        core.config.setBool("sip", "only_one_codec", false)
        core.config.setBool("sip", "reinvite_on_media_change", true)
        core.config.setBool("sip", "sdp_200_ack", false)
        core.config.setBool("rtp", "symmetric", true)
        core.config.setInt("sip", "keepalive_period", 15000)
        core.config.setInt("sip", "reg_retry_interval", 15000)
        core.config.setBool("audio", "android_disable_audio_focus_requests", false)

        core.transports?.let { transports ->
            transports.udpPort = -1
            transports.tcpPort = -1
            transports.tlsPort = -1
            core.transports = transports
        }

        core.addListener(coreListener)
        core.start()
        // Enable AMR-WB / AMR-NB when the msamr plugin is loaded so VoLTE/PBX gateways can
        // negotiate AMR out of the box (saved user preferences in applyAudioCodecPreferences still override).
        runCatching {
            core.audioPayloadTypes.forEach { pt ->
                val mime = pt.mimeType.uppercase()
                if (mime == "AMR" || mime == "AMR-WB") {
                    pt.enable(true)
                }
            }
        }
        val videoTypes = runCatching { core.videoPayloadTypes }.getOrDefault(emptyArray())
        // Enable standard interoperable video codecs (VP8, H264, H263/H263-1998) for Asterisk/PBX compatibility
        val preferredVideoMimes = setOf("VP8", "H264", "H263-1998", "H263")
        videoTypes.forEach { pt ->
            if (pt.mimeType.uppercase() in preferredVideoMimes) {
                runCatching { pt.enable(true) }
            }
        }
        if (videoTypes.isNotEmpty() && videoTypes.none { it.enabled() }) {
            videoTypes.first().enable(true)
        }
        val loadedCodecs = getAudioCodecs().filter { it.enabled }.joinToString(", ") { "${it.mimeType}/${it.clockRate}" }
        val loadedVideo = videoTypes.filter { it.enabled() }.joinToString(", ") { it.mimeType }
        log("Linphone core started (audio: $loadedCodecs | video: $loadedVideo)")
        val bundledFeatures = BundledFeatures.bundledFeatures(
            fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
            smsRoleProof = BuildConfig.SMS_ROLE_PROOF,
        )
        if (OptionalFeature.AMR_CODEC !in bundledFeatures) {
            log("AMR omitted (fdroidWithoutAmr): BuildConfig.FDROID_WITHOUT_AMR=${BuildConfig.FDROID_WITHOUT_AMR} bundledFeatures=$bundledFeatures")
        }
    }

    // ---------------------------------------------------------------- Audio Codecs

    /**
     * Returns all speech audio codecs exposed by liblinphone in their current SDP priority order
     * (excluding DTMF/comfort-noise utility payloads such as telephone-event and CN).
     */
    override fun getAudioCodecs(): List<AudioCodecInfo> {
        return core.audioPayloadTypes
            .filter { !isUtilityPayload(it) }
            .map { pt ->
                AudioCodecInfo(
                    key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels),
                    mimeType = pt.mimeType,
                    clockRate = pt.clockRate,
                    channels = pt.channels,
                    enabled = pt.enabled(),
                    description = pt.description.orEmpty()
                )
            }
    }

    /**
     * Applies user-configured codec priority order and enabled flags to liblinphone.
     * Utility payloads (telephone-event / CN) remain untouched so DTMF always works.
     */
    override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        if (preferences.isEmpty()) return
        val allTypes = core.audioPayloadTypes
        if (allTypes.isEmpty()) return

        val prefMap = preferences.associateBy { it.key.uppercase() }
        val orderMap = preferences.withIndex().associate { it.value.key.uppercase() to it.index }

        val speech = mutableListOf<PayloadType>()
        val utility = mutableListOf<PayloadType>()

        for (pt in allTypes) {
            if (isUtilityPayload(pt)) {
                utility.add(pt)
            } else {
                val isMandatory = pt.mimeType.equals("PCMU", ignoreCase = true) ||
                    pt.mimeType.equals("PCMA", ignoreCase = true)
                val key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels)
                if (isMandatory) {
                    pt.enable(true)
                } else {
                    prefMap[key]?.let { pref ->
                        pt.enable(pref.enabled)
                    }
                }
                speech.add(pt)
            }
        }

        val sortedSpeech = speech.sortedBy { pt ->
            val key = AudioCodecInfo.keyOf(pt.mimeType, pt.clockRate, pt.channels)
            orderMap[key] ?: Int.MAX_VALUE
        }
        // Keep at least one speech codec enabled as safety guard
        if (sortedSpeech.none { it.enabled() } && sortedSpeech.isNotEmpty()) {
            sortedSpeech.first().enable(true)
        }

        core.setAudioPayloadTypes((sortedSpeech + utility).toTypedArray())
        val activeNames = sortedSpeech.filter { it.enabled() }.joinToString(", ") {
            "${it.mimeType}/${it.clockRate}"
        }
        log("Audio codecs applied: $activeNames")
    }

    private fun isUtilityPayload(pt: PayloadType): Boolean {
        val m = pt.mimeType.lowercase()
        return m == "telephone-event" || m == "cn" || m == "red" || m == "t140"
    }

    // ---------------------------------------------------------------- SIP MESSAGE (Asterisk / VoIP SMS)

    /**
     * Sends an RFC 3428 SIP MESSAGE (SIP SIMPLE) via the requested SIP account.
     * Strictly fail-closed: requires the exact account to be loaded and registered.
     * Compatible with Asterisk res_pjsip_messaging / MessageSend() and SIP-based VoIP SMS gateways.
     * Returns the message ID if dispatched, or null on failure.
     */
    override fun sendSipMessage(accountId: String, target: String, body: String): String? {
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("SIP MESSAGE blocked: account not loaded")
            return null
        }
        if (linAccount.state != LinRegState.Ok) {
            log("SIP MESSAGE blocked: account not registered (${linAccount.state.name})")
            return null
        }
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) return null

        val peerUri = targetUriOf(target, meta.domain.trim()) ?: return null
        val peerAddr = factory.createAddress(peerUri) ?: return null
        val localAddr = linAccount.params.identityAddress ?: return null

        val params = core.createDefaultChatRoomParams().apply {
            backend = ChatRoom.Backend.Basic
            isGroupEnabled = false
            isEncryptionEnabled = false
        }
        val room = core.searchChatRoom(params, localAddr, peerAddr, emptyArray())
            ?: core.createChatRoom(params, localAddr, peerAddr)
            ?: return null

        val msg = room.createMessageFromUtf8(cleanBody)
        val trackedId = msg.messageId.orEmpty().ifBlank { UUID.randomUUID().toString() }
        val msgListener = object : ChatMessageListenerStub() {
            override fun onMsgStateChanged(message: ChatMessage, state: ChatMessage.State) {
                when (state) {
                    ChatMessage.State.InProgress,
                    ChatMessage.State.PendingDelivery -> {
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.SENDING, "")
                    }
                    ChatMessage.State.Delivered,
                    ChatMessage.State.DeliveredToUser,
                    ChatMessage.State.Displayed -> {
                        log("SIP MESSAGE delivered")
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.DELIVERED, "")
                        runCatching { message.removeListener(this) }
                    }
                    ChatMessage.State.NotDelivered -> {
                        val err = message.errorInfo
                        val code = err?.protocolCode ?: 0
                        val phrase = err?.phrase.orEmpty()
                        val detail = buildString {
                            if (code > 0) append("SIP $code ")
                            append(phrase.ifBlank { "Delivery failed" })
                        }.trim()
                        log("SIP MESSAGE failed: SIP $code")
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.FAILED, detail)
                        runCatching { message.removeListener(this) }
                    }
                    else -> Unit
                }
            }
        }
        msg.addListener(msgListener)
        msg.send()
        log("-> SIP MESSAGE sent")
        return trackedId
    }

    private fun handleIncomingSipMessage(chatRoom: ChatRoom, message: ChatMessage) {
        if (message.isOutgoing) return
        val text = runCatching { message.utf8Text }.getOrNull().orEmpty()
            .ifBlank { runCatching { message.textContent }.getOrNull().orEmpty() }
        if (text.isBlank()) return

        val from = message.fromAddress ?: chatRoom.peerAddress
        val fromUser = from?.username.orEmpty()
        val fromDomain = from?.domain.orEmpty()
        val fromAddr = when {
            fromUser.isNotBlank() && fromDomain.isNotBlank() -> "$fromUser@$fromDomain"
            fromUser.isNotBlank() -> fromUser
            else -> from?.asStringUriOnly().orEmpty()
        }
        val fromName = from?.displayName.orEmpty().ifBlank { fromUser.ifBlank { fromAddr } }

        val local = message.toAddress ?: chatRoom.localAddress
        val localUser = local?.username
        val localDomain = local?.domain
        val accountId = accountMeta.entries.firstOrNull {
            it.value.cleanUser == localUser && it.value.domain.trim().equals(localDomain, ignoreCase = true)
        }?.key
            ?: accountMeta.entries.firstOrNull { it.value.cleanUser == localUser }?.key
            ?: accountMeta.keys.firstOrNull()
            ?: ""

        val msgId = message.messageId.orEmpty().ifBlank { UUID.randomUUID().toString() }
        log("<- SIP MESSAGE received")
        listener.onSipMessageReceived(
            accountId = accountId,
            fromAddress = fromAddr,
            fromName = fromName,
            body = text,
            messageId = msgId
        )
    }

    // ---------------------------------------------------------------- Accounts

    override fun syncAccounts(list: List<SipAccount>) {
        val wanted = list.filter { it.enabled }.associateBy { it.id }

        (accounts.keys - wanted.keys).toList().forEach { removeAccount(it) }

        wanted.values.forEach { acc ->
            // Descriptor gate first: a refused or IPv6-literal route never
            // reaches the relay provider or liblinphone. Field names only in
            // logs; stored host values never logged.
            val routeSpec = when (val route = SignalingRoute.resolve(acc.toSignalingRouteInput())) {
                is SignalingRoute.Refused -> {
                    removeAccount(acc.id)
                    listener.onRegistrationChanged(
                        AccountStatus(acc.id, RegistrationState.ERROR, "Invalid SIP address")
                    )
                    val refusedFields = route.fields.sorted().joinToString(",")
                    log("account route refused: fields=$refusedFields")
                    return@forEach
                }
                is SignalingRoute.Spec -> {
                    if (route.routeIsIpv6Literal) {
                        removeAccount(acc.id)
                        listener.onRegistrationChanged(
                            AccountStatus(acc.id, RegistrationState.ERROR, "Invalid SIP address")
                        )
                        log("account route refused: IPv6 route literal unsupported by this engine")
                        return@forEach
                    }
                    route
                }
            }
            // Required signaling proxy with no dialer (issue #52): refuse,
            // never direct. Mirrors the tsnet gate below (removeAccount +
            // UNREGISTERED + return@forEach), but placed before the relay
            // provider so the provider is never called for this account.
            // Field names only in the log; no stored proxy values.
            if (routeSpec.proxy != null) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.UNREGISTERED, "Signaling proxy unavailable")
                )
                log("account signaling proxy refused: fields=signalingProxyType")
                return@forEach
            }
            // Required media relay with no TURN configured (issue #53):
            // refuse, never direct. Mirrors the signaling-proxy gate above
            // (removeAccount + status + return@forEach), placed before the
            // relay provider so the provider is never called for this
            // account and no NatPolicy/core account is ever created. No
            // TURN endpoint/credential field exists today, so RELAY_ONLY
            // can never be satisfied here yet; OFF and RELAY_PREFERRED
            // (advisory only today) are unaffected. Field/enum names only
            // in the log; no stored values.
            if (MediaRelayGuard.requiredRelay(acc.mediaRelayPolicy)) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.ERROR, "relay-only media unavailable")
                )
                val modeName = acc.mediaRelayPolicy.name
                log("account media relay refused: fields=mediaRelayPolicy mode=" + modeName)
                return@forEach
            }
            val relayPort = if (acc.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(acc.domain)) {
                embeddedTailscaleRelayProvider(acc)
            } else {
                null
            }
            if (acc.useEmbeddedTailscale && (relayPort == null || relayPort <= 0)) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.UNREGISTERED, "Built-in Tailscale offline")
                )
                return@forEach
            }
            val contactParams = pushContactParamsProvider().orEmpty()
            val fields = acc.linphoneRegistrationFields(relayPort, contactParams)
            if (registrationFields[acc.id] == fields && accounts.containsKey(acc.id)) return@forEach
            removeAccount(acc.id)
            addAccount(acc, fields, relayPort, contactParams, routeSpec)
        }

        // Purge any orphaned accounts in liblinphone Core (e.g. after editing username/domain)
        val liveSet = accounts.values.toList()
        core.accountList.forEach { coreAcc ->
            if (liveSet.none { it === coreAcc }) {
                runCatching {
                    val p = coreAcc.params.clone()
                    p.isRegisterEnabled = false
                    coreAcc.params = p
                }
                runCatching { core.removeAccount(coreAcc) }
            }
        }

        val firstAcc = wanted.values.firstOrNull()?.let { accounts[it.id] }
        runCatching { core.defaultAccount = firstAcc }
    }

    override fun refreshRegistrations() {
        log("Refreshing SIP registrations")
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        core.refreshRegisters()
    }

    /**
     * Called when the app returns to foreground. Wakes liblinphone out of background throttle
     * and recovers any accounts stuck in 503/Failed state without tearing down healthy ones.
     */
    override fun onAppForeground() {
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        val failedIds = accounts.entries
            .filter { (_, acc) -> acc.state == LinRegState.Failed || acc.state == LinRegState.Cleared }
            .map { it.key }
        if (failedIds.isNotEmpty()) {
            log("App resumed — recovering ${failedIds.size} failed SIP account(s)")
            failedIds.forEach { id ->
                consecutive503Failures.remove(id)
                cancelRecovery(id)
                accountMeta[id]?.let { meta ->
                    if (meta.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(meta.domain)) {
                        onTransportRecovery(meta)
                    }
                }
            }
            core.refreshRegisters()
        }
    }

    override fun onNetworkAvailable() {
        if (accounts.isEmpty()) return
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        runCatching { core.isNetworkReachable = true }
        val needRecovery = accounts.entries
            .filter { (_, acc) -> acc.state != LinRegState.Ok }
            .map { it.key }
        if (needRecovery.isNotEmpty()) {
            log("Network available — refreshing ${needRecovery.size} SIP account(s)")
            needRecovery.forEach { id ->
                consecutive503Failures.remove(id)
                cancelRecovery(id)
                accountMeta[id]?.let { meta ->
                    if (meta.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(meta.domain)) {
                        onTransportRecovery(meta)
                    }
                }
            }
            core.refreshRegisters()
        }
    }

    override fun onPushWake() {
        if (core.isInBackground) {
            runCatching { core.enterForeground() }
        }
        if (!core.isNetworkReachable) {
            runCatching { core.isNetworkReachable = true }
        }
        accounts.forEach { (id, _) ->
            consecutive503Failures.remove(id)
            cancelRecovery(id)
            accountMeta[id]?.let { meta ->
                if (meta.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(meta.domain)) {
                    onTransportRecovery(meta)
                }
            }
        }
        core.refreshRegisters()
    }

    override fun removeAll() {
        accounts.keys.toList().forEach { removeAccount(it) }
    }

    /**
     * Issue #46 terminal close. UNVERIFIED-ON-DEVICE: the SDK methods
     * used here (`Core.terminateAllCalls`, `Core.removeListener`,
     * `Core.stop`) are javap-verified against the cached
     * linphone-sdk-android 5.4.129 AAR, but stop sequencing, thread
     * exit and quiescence are not proven on a handset. Do not treat
     * this as device-verified shutdown.
     *
     * Chosen order (each step isolated, mirroring the Baresip
     * release() precedent, so one failure cannot skip the rest):
     * cancel recovery runnables + pending Bluetooth retry ->
     * terminateAllCalls() -> removeAll() -> removeListener() ->
     * stop() -> closedFlag = true LAST.
     *
     * The flag is last on purpose: terminateAllCalls may synchronously
     * fire End callbacks, and those must reach finishCall (whose
     * endedKeys tombstone gives exactly-once onCallEnded) before the
     * listener guard starts dropping coreListener callbacks. Callbacks
     * after the flag is set are dropped at the coreListener entry.
     *
     * Return value: true only when closedFlag is set AND stop() did
     * not throw (a repeat call returns that same recorded outcome
     * without re-running the sequence). If stop() threw, the instance
     * is still marked closed (listener detached, accounts removed)
     * but this returns false so the coordinator aborts disposal
     * instead of replacing a possibly still-running core. If a
     * shutdown is already in progress (re-entrant call from a
     * callback during termination), returns false.
     *
     * One-shot: same-instance restart after stop() (calling
     * core.start() again) is unverified and not promised; a fresh
     * start means a new LinphoneEngine instance.
     */
    override fun shutdown(): Boolean {
        if (closedFlag) return shutdownStopSucceeded
        if (shutdownInProgress) return false
        shutdownInProgress = true
        try {
            runCatching {
                recoveryRunnables.keys.toList().forEach { cancelRecovery(it) }
            }
            runCatching { cancelBluetoothRetry() }
            runCatching { core.terminateAllCalls() }
            runCatching { removeAll() }
            runCatching { core.removeListener(coreListener) }
            val stopSucceeded = runCatching { core.stop() }.isSuccess
            shutdownStopSucceeded = stopSucceeded
            // Set LAST: drops every coreListener callback after this point.
            closedFlag = true
            if (stopSucceeded) {
                // Single category-only success line (issue #46 fix E,
                // folded into B): engine token + category only, no
                // account/call identifiers.
                log("engine shutdown engine=linphone category=terminal")
            }
            return stopSucceeded
        } finally {
            shutdownInProgress = false
        }
    }

    private fun addAccount(
        acc: SipAccount,
        fields: List<Any>,
        embeddedRelayPort: Int? = null,
        contactUriParams: String = "",
        routeSpec: SignalingRoute.Spec
    ) {
        val domain = acc.domain.trim()
        val user = acc.cleanUser
        // Relay branch keeps the loopback server address; routeSpec was still
        // computed (and gated above) for validation and tlsServerName. No
        // per-account server-name override exists in these params yet (#52).
        val serverUri = if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            val relayTransport = when (routeSpec.transport) {
                SipTransport.TCP -> "tcp"
                SipTransport.TLS -> "tls"
                SipTransport.UDP -> "udp"
            }
            "sip:127.0.0.1:$embeddedRelayPort;transport=$relayTransport"
        } else {
            serverUriOf(routeSpec)
        }
        val identity = factory.createAddress("sip:$user@$domain")
        val server = factory.createAddress(serverUri)
        if (identity == null || server == null) {
            listener.onRegistrationChanged(
                AccountStatus(acc.id, RegistrationState.ERROR, "Invalid SIP address")
            )
            log("invalid identity/server address")
            return
        }
        if (acc.displayName.isNotBlank()) {
            identity.setDisplayName(acc.displayName)
        }

        core.findAuthInfo(null, user, domain)?.let { core.removeAuthInfo(it) }
        val authUser = acc.authUsername.trim().ifBlank { null }
        val authInfo = factory.createAuthInfo(user, authUser, acc.password, null, null, domain)
        core.addAuthInfo(authInfo)

        val params = core.createAccountParams()
        params.identityAddress = identity
        params.serverAddress = server
        params.isRegisterEnabled = true
        params.expires = acc.registerExpirySec.coerceIn(60, 120)
        val droppedOrClampedFields = SignalingRoute.droppedOrClampedFields(acc, SipEngineKind.LINPHONE)
        if (droppedOrClampedFields.isNotEmpty()) {
            val fieldNames = droppedOrClampedFields.sorted().joinToString(",")
            log("account route fields not applied by this engine: $fieldNames")
        }
        params.setPushNotificationAllowed(false)
        params.isOutboundProxyEnabled = true
        if (contactUriParams.isNotBlank()) {
            params.contactUriParameters = contactUriParams
        }

        val isTailnet = acc.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(domain)
        if (!isLocalAddress(domain) && !isTailnet) {
            val natPolicy = core.createNatPolicy()
            natPolicy.stunServer = "stun.zadarma.com"
            natPolicy.setStunEnabled(true)
            natPolicy.setIceEnabled(false)
            params.natPolicy = natPolicy
        } else if (isTailnet) {
            log("Tailscale mesh active — direct RTP (STUN disabled)")
        }

        val linAccount = core.createAccount(params)
        core.addAccount(linAccount)

        accounts[acc.id] = linAccount
        accountMeta[acc.id] = acc
        registrationFields[acc.id] = fields
        if (accounts.size == 1) {
            applyCoreEncryption(acc)
        }

        // Staging attribution only (issue #52): syncAccounts refuses proxy
        // accounts before addAccount today, so this suffix is inert until a
        // dialer exists. Type + host class only, never the host value.
        val proxyAttribution = routeSpec.proxy?.let {
            " proxy=" + it.type.name + "/" + SignalingRoute.hostClass(it.hostBare)
        } ?: ""
        if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            log("REGISTER via tsnet (relay)" + proxyAttribution)
        } else {
            log("REGISTER queued" + proxyAttribution)
        }
        listener.onRegistrationChanged(AccountStatus(acc.id, RegistrationState.REGISTERING))
    }

    private fun removeAccount(id: String) {
        cancelRecovery(id)
        consecutive503Failures.remove(id)
        val linAccount = accounts.remove(id) ?: return
        val prevMeta = accountMeta.remove(id)
        registrationFields.remove(id)
        runCatching {
            val params = linAccount.params.clone()
            if (params.isRegisterEnabled) {
                params.isRegisterEnabled = false
                linAccount.params = params
            }
        }
        runCatching { core.removeAccount(linAccount) }
        // Remove stale AuthInfo for the old username/authUser so editing a SIP number
        // can never leave previous credentials active in liblinphone Core.
        val oldDomain = prevMeta?.domain?.trim()
            ?: runCatching { linAccount.params.identityAddress?.domain }.getOrNull().orEmpty()
        val oldUsers = buildSet {
            prevMeta?.cleanUser?.takeIf { it.isNotBlank() }?.let { add(it) }
            prevMeta?.authUsername?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            runCatching { linAccount.params.identityAddress?.username }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        if (oldUsers.isNotEmpty() && oldDomain.isNotBlank()) {
            val activeKeys = accountMeta.values.flatMap { m ->
                val d = m.domain.trim().lowercase()
                listOfNotNull(
                    m.cleanUser.takeIf { it.isNotBlank() }?.let { "$it@$d" },
                    m.authUsername.trim().takeIf { it.isNotBlank() }?.let { "$it@$d" }
                )
            }.toSet()
            core.authInfoList.forEach { info ->
                val infoDomain = info.domain.orEmpty().trim()
                if (!infoDomain.equals(oldDomain, ignoreCase = true)) return@forEach
                val u = info.username.orEmpty()
                val uid = info.userid.orEmpty()
                val matchesOld = u in oldUsers || uid in oldUsers
                val stillUsed = "$u@${infoDomain.lowercase()}" in activeKeys ||
                    (uid.isNotBlank() && "$uid@${infoDomain.lowercase()}" in activeKeys)
                if (matchesOld && !stillUsed) {
                    runCatching { core.removeAuthInfo(info) }
                }
            }
        }
        listener.onRegistrationChanged(AccountStatus(id, RegistrationState.UNREGISTERED))
    }

    private fun cancelRecovery(id: String) {
        recoveryRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun scheduleTransientRecovery(id: String, code: Int) {
        if (accountMeta[id] == null) return
        // Never double-schedule or burn through attempts when liblinphone emits multiple Failed callbacks in one burst
        if (recoveryRunnables.containsKey(id)) return

        val attempt = (consecutive503Failures[id] ?: 0) + 1
        consecutive503Failures[id] = attempt
        if (attempt > MAX_AUTO_RECOVERY_ATTEMPTS) return

        val delayMs = RECOVERY_BACKOFF_MS[(attempt - 1).coerceAtMost(RECOVERY_BACKOFF_MS.lastIndex)]
        log("auto-recovering from SIP $code in ${delayMs / 1000}s (attempt $attempt/$MAX_AUTO_RECOVERY_ATTEMPTS)")

        val task = Runnable {
            recoveryRunnables.remove(id)
            val currentMeta = accountMeta[id] ?: return@Runnable
            val currentAcc = accounts[id] ?: return@Runnable
            if (currentAcc.state == LinRegState.Ok) return@Runnable

            if (core.isInBackground) runCatching { core.enterForeground() }
            if (!core.isNetworkReachable) runCatching { core.isNetworkReachable = true }
            onTransportRecovery(currentMeta)
            runCatching { currentAcc.refreshRegister() }
        }
        recoveryRunnables[id] = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun handleRegistration(account: Account, state: LinRegState, message: String) {
        val id = accountIdOf(account) ?: return
        val errInfo = account.errorInfo
        val code = errInfo?.protocolCode ?: 0
        val phrase = errInfo?.phrase.orEmpty()

        val mapped: RegistrationState
        var detail = ""
        when {
            state == LinRegState.Ok -> {
                cancelRecovery(id)
                consecutive503Failures.remove(id)
                mapped = RegistrationState.REGISTERED
                detail = "OK"
            }
            state == LinRegState.Progress -> mapped = RegistrationState.REGISTERING
            state.name == "Refreshing" -> mapped = RegistrationState.REGISTERED
            state == LinRegState.Failed -> {
                mapped = RegistrationState.ERROR
                detail = buildString {
                    if (code > 0) append("SIP $code ")
                    append(phrase.ifBlank { message }.ifBlank { "Registration failed" })
                }.trim()
                val text = "$phrase $message".lowercase()
                val isRecoverable = code == 503 || code == 408 || code == 0 ||
                    text.contains("io error") || text.contains("unavailable") || text.contains("timeout")
                if (isRecoverable) {
                    scheduleTransientRecovery(id, code)
                }
            }
            else -> mapped = RegistrationState.UNREGISTERED
        }

        log("Registration ${state.name} ${if (code > 0) "$code " else ""}".trim())
        listener.onRegistrationChanged(AccountStatus(id, mapped, detail))
    }

    // ---------------------------------------------------------------- Calls

    /** Strictly requires the exact requested accountId to exist in Linphone Core. Never falls back. */
    override fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean,
        onCreated: (String) -> Unit
    ): String? {
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("Call blocked: SIP account not registered/loaded in engine")
            return null
        }
        val uri = targetUriOf(target, meta.domain.trim()) ?: return null
        val address = factory.createAddress(uri)
        if (address == null) {
            log("Call failed: invalid address")
            return null
        }
        applyCoreEncryption(meta)
        val params = core.createCallParams(null)
        if (params == null) {
            log("Call failed: cannot create call params")
            return null
        }
        runCatching { core.defaultAccount = linAccount }
        params.setAccount(linAccount)
        params.mediaEncryption = toLinphoneEncryption(meta.mediaEncryption)
        params.isVideoEnabled = withVideo
        params.videoDirection = if (withVideo) MediaDirection.SendRecv else MediaDirection.Inactive

        val key = UUID.randomUUID().toString()
        val call = invite.start(
            create = { core.inviteAddressWithParams(address, params) },
            bind = {
                calls[key] = it
                EncryptionGuard.requiredEncryption(
                    meta.mediaEncryption, meta.mediaEncryptionMandatory,
                )?.let { required -> requiredByKey[key] = required }
            },
            matches = { keyOf(it) == key },
            terminal = { it.state.isTerminal() },
            publish = { onCreated(key) }
        )
        if (call == null) {
            calls.remove(key)
            requiredByKey.remove(key)
            log("Call failed: INVITE did not create a live call")
            return null
        }
        val modeTag = if (withVideo) "VIDEO " else ""
        val encTag = if (meta.mediaEncryption != SipMediaEncryption.NONE) " [${meta.mediaEncryption.shortLabel}]" else ""
        log("${modeTag}INVITE queued$encTag")

        return key
    }

    private fun Call.State.isTerminal() =
        this == Call.State.Error || this == Call.State.End || this == Call.State.Released

    override fun answer(key: String, withVideo: Boolean) {
        val call = calls[key] ?: run {
            log("Answer failed: call not found")
            return
        }
        val st = call.state
        if (st != Call.State.IncomingReceived && st != Call.State.IncomingEarlyMedia) {
            log("Answer skipped: call state is ${st.name}")
            return
        }
        val (_, pinnedEncryption) = incomingPins[key] ?: run {
            log("Answer failed: incoming identity not pinned")
            return
        }
        runCatching {
            // Issue #49 residual: mode and mandatory bit both come from the
            // INVITE-time pin, never from current account meta. requiredByKey
            // holds exactly the modes pinned as mandatory when this call was
            // bound, so edits while ringing cannot change this call.
            runCatching {
                core.mediaEncryption = toLinphoneEncryption(pinnedEncryption)
                core.isMediaEncryptionMandatory = requiredByKey[key] != null
                // Only an unpinned entry could fall back to current meta, and
                // none exists: every incoming call pins at INVITE. If one is
                // ever introduced, use there (and only there):
                //   pinnedEncryption != SipMediaEncryption.NONE &&
                //       accountMeta[incomingPins[key]?.first]?.mediaEncryptionMandatory == true
            }
            val params = core.createCallParams(call)
            if (params != null) {
                params.isAudioEnabled = true
                params.isVideoEnabled = withVideo
                params.videoDirection = if (withVideo) MediaDirection.SendRecv else MediaDirection.Inactive
                if (pinnedEncryption != SipMediaEncryption.NONE) {
                    params.mediaEncryption = toLinphoneEncryption(pinnedEncryption)
                }
                log("Accepting SIP call (state=${st.name}, video=$withVideo)")
                call.acceptWithParams(params)
            } else {
                call.accept()
            }
        }.onFailure { err ->
            log("Answer error: ${err.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------- Video & Encryption Controls

    override fun setVideoWindows(remoteView: Any?, previewView: Any?) {
        runCatching {
            core.nativeVideoWindowId = remoteView
            core.nativePreviewWindowId = previewView
        }
    }

    override fun setVideoEnabled(key: String, enabled: Boolean) {
        val call = calls[key] ?: return
        runCatching {
            val params = core.createCallParams(call) ?: return
            val remoteHasVideo = call.remoteParams?.isVideoEnabled == true
            params.isVideoEnabled = enabled || remoteHasVideo
            params.videoDirection = when {
                enabled -> MediaDirection.SendRecv
                remoteHasVideo -> MediaDirection.RecvOnly
                else -> MediaDirection.Inactive
            }
            call.isCameraEnabled = enabled
            call.update(params)
            log("Video ${if (enabled) "enabled" else "disabled"} (re-INVITE)")
            emitVideoState(key, call, incomingVideoOffer = false)
        }.onFailure { err ->
            log("Video toggle error: ${err.javaClass.simpleName}")
        }
    }

    override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) {
        val call = calls[key] ?: return
        runCatching {
            val params = core.createCallParams(call) ?: return
            params.isVideoEnabled = accept
            params.videoDirection = if (accept) MediaDirection.SendRecv else MediaDirection.Inactive
            call.isCameraEnabled = accept
            call.acceptUpdate(params)
            log("Remote video upgrade ${if (accept) "accepted" else "declined"}")
            emitVideoState(key, call, incomingVideoOffer = false)
        }.onFailure { err ->
            log("Video upgrade response error: ${err.javaClass.simpleName}")
        }
    }

    override fun switchCamera(): Boolean {
        val cameras = realCameraDevices()
        if (cameras.size < 2) return false
        val current = core.videoDevice
        val idx = cameras.indexOf(current)
        val next = cameras[(idx + 1) % cameras.size]
        return runCatching {
            core.videoDevice = next
            log("Camera switched")
            true
        }.getOrDefault(false)
    }

    override fun canSwitchCamera(): Boolean = realCameraDevices().size >= 2

    override fun verifyZrtpSas(key: String, verified: Boolean) {
        val call = calls[key] ?: return
        runCatching {
            call.authenticationTokenVerified = verified
            log("ZRTP SAS ${if (verified) "verified" else "rejected"}")
            emitEncryptionState(key, call, call.authenticationToken)
        }
    }

    private fun realCameraDevices(): List<String> =
        runCatching { core.videoDevicesList.toList() }
            .getOrDefault(emptyList())
            .filter { !it.contains("StaticImage", ignoreCase = true) }

    private fun selectPreferredFrontCamera() {
        val cameras = realCameraDevices()
        val front = cameras.firstOrNull {
            it.contains("front", ignoreCase = true) || it.contains("facing=1", ignoreCase = true)
        } ?: cameras.firstOrNull()
        if (front != null) {
            runCatching { core.videoDevice = front }
        }
    }

    private fun applyCoreEncryption(acc: SipAccount) {
        runCatching {
            core.mediaEncryption = toLinphoneEncryption(acc.mediaEncryption)
            core.isMediaEncryptionMandatory =
                acc.mediaEncryption != SipMediaEncryption.NONE && acc.mediaEncryptionMandatory
        }
    }

    private fun toLinphoneEncryption(enc: SipMediaEncryption): MediaEncryption = when (enc) {
        SipMediaEncryption.NONE -> MediaEncryption.None
        SipMediaEncryption.SRTP -> MediaEncryption.SRTP
        SipMediaEncryption.DTLS -> MediaEncryption.DTLS
        SipMediaEncryption.ZRTP -> MediaEncryption.ZRTP
    }

    private fun fromLinphoneEncryption(enc: MediaEncryption?): SipMediaEncryption = when (enc) {
        MediaEncryption.SRTP -> SipMediaEncryption.SRTP
        MediaEncryption.DTLS -> SipMediaEncryption.DTLS
        MediaEncryption.ZRTP -> SipMediaEncryption.ZRTP
        else -> SipMediaEncryption.NONE
    }

    private fun emitEncryptionState(key: String, call: Call, tokenOverride: String? = null) {
        if (key in endedKeys) return
        val enc = fromLinphoneEncryption(call.currentParams?.mediaEncryption)
        val required = requiredByKey[key]
        val encName = enc.name
        val reqName = required?.name ?: SipMediaEncryption.NONE.name
        log("Media encryption enc=" + encName + " required=" + reqName)
        if (EncryptionGuard.decide(required, enc) == EncryptionGuard.Decision.Terminate) {
            val endText = if (enc == SipMediaEncryption.NONE) {
                "unencrypted media rejected"
            } else {
                "unexpected media encryption"
            }
            finishCall(key, endText)
            hangup(key)
            return
        }
        val sas = (tokenOverride ?: call.authenticationToken).orEmpty()
        val verified = when (enc) {
            SipMediaEncryption.ZRTP -> runCatching { call.authenticationTokenVerified }.getOrDefault(false)
            SipMediaEncryption.SRTP, SipMediaEncryption.DTLS -> true
            SipMediaEncryption.NONE -> false
        }
        listener.onCallEncryptionChanged(key, enc, verified, sas)
    }

    private fun emitVideoState(key: String, call: Call, incomingVideoOffer: Boolean) {
        val currentParams = call.currentParams
        val videoEnabled = currentParams?.isVideoEnabled == true
        val dir = currentParams?.videoDirection
        val localActive = videoEnabled &&
            (dir == MediaDirection.SendRecv || dir == MediaDirection.SendOnly) &&
            runCatching { call.isCameraEnabled }.getOrDefault(true)
        val remoteActive = videoEnabled &&
            (dir == MediaDirection.SendRecv || dir == MediaDirection.RecvOnly)
        listener.onCallVideoStateChanged(
            callKey = key,
            localVideoEnabled = localActive,
            remoteVideoEnabled = remoteActive,
            incomingVideoOffer = incomingVideoOffer,
            canSwitchCamera = canSwitchCamera()
        )
    }

    override fun decline(key: String, busy: Boolean): Boolean {
        val call = calls[key] ?: return false
        return runCatching { call.decline(if (busy) Reason.Busy else Reason.Declined) == 0 }.getOrDefault(false)
    }

    override fun hangup(key: String): Boolean {
        val call = calls[key] ?: return false
        val accepted = runCatching { call.terminate() == 0 }.getOrDefault(false)
        if (accepted) cancelBluetoothRetry(key)
        return accepted
    }

    override fun reconcileEnd(key: String): Boolean {
        val call = calls[key] ?: return false
        if (key in endedKeys) return false
        val state = runCatching { call.state }.getOrNull() ?: return false
        if (calls[key] !== call || key in endedKeys) return false
        return when (state) {
            Call.State.Error, Call.State.End, Call.State.Released -> {
                finishCall(key, "Call ended")
                if (state == Call.State.Released && calls.remove(key, call)) endedKeys.remove(key)
                false
            }
            Call.State.IncomingReceived, Call.State.IncomingEarlyMedia,
            Call.State.Connected, Call.State.StreamsRunning, Call.State.Paused, Call.State.PausedByRemote,
            Call.State.OutgoingRinging, Call.State.OutgoingEarlyMedia, Call.State.OutgoingProgress ->
                runCatching { core.calls.any { it === call } }.getOrDefault(false) &&
                    calls[key] === call && key !in endedKeys
            else -> false
        }
    }

    override fun hasCall(key: String): Boolean = calls.containsKey(key)

    override fun getCallStats(key: String): SipCallStatsSnapshot? {
        val call = calls[key] ?: return null
        return runCatching {
            val audio = call.audioStats
            val params = call.currentParams
            val audioPt = params?.usedAudioPayloadType
            val videoPt = if (params?.isVideoEnabled == true) params.usedVideoPayloadType else null
            val enc = fromLinphoneEncryption(params?.mediaEncryption)
            val srtpSuite = audio?.srtpSuite?.name.orEmpty()
            val encText = when {
                enc == SipMediaEncryption.NONE -> "None"
                srtpSuite.isNotBlank() && !srtpSuite.equals("Invalid", ignoreCase = true) ->
                    "${enc.shortLabel} ($srtpSuite)"
                else -> enc.shortLabel
            }
            val jitterMs = audio?.let {
                if (it.jitterBufferSizeMs > 0f) it.jitterBufferSizeMs
                else it.receiverInterarrivalJitter * 1000f
            } ?: 0f
            val rttMs = ((audio?.roundTripDelay ?: 0f) * 1000f).coerceAtLeast(0f)
            SipCallStatsSnapshot(
                remotePeer = runCatching { call.remoteAddress?.asStringUriOnly() }.getOrNull().orEmpty(),
                sipCallId = runCatching { call.callLog?.callId }.getOrNull().orEmpty(),
                audioCodec = audioPt?.mimeType.orEmpty().ifBlank { "—" },
                audioSampleRateHz = audioPt?.clockRate ?: 0,
                videoCodec = videoPt?.mimeType.orEmpty(),
                encryption = encText,
                downloadKbps = (audio?.downloadBandwidth ?: 0f).coerceAtLeast(0f),
                uploadKbps = (audio?.uploadBandwidth ?: 0f).coerceAtLeast(0f),
                packetsRecv = (audio?.rtpPacketRecv ?: 0).coerceAtLeast(0),
                packetsSent = (audio?.rtpPacketSent ?: 0).coerceAtLeast(0),
                bytesRecv = (audio?.rtpRecv ?: 0).coerceAtLeast(0),
                bytesSent = (audio?.rtpSent ?: 0).coerceAtLeast(0),
                lossRateRxPercent = (audio?.localLossRate ?: 0f).coerceAtLeast(0f),
                lossRateTxPercent = (audio?.senderLossRate ?: 0f).coerceAtLeast(0f),
                discardedPackets = (audio?.rtpDiscarded ?: 0).coerceAtLeast(0),
                jitterMs = jitterMs.coerceAtLeast(0f),
                roundTripMs = rttMs,
                iceState = audio?.iceState?.name ?: "unknown"
            )
        }.getOrNull()
    }

    override fun setMute(muted: Boolean) {
        core.setMicEnabled(!muted)
    }

    override fun setHold(key: String, hold: Boolean): Boolean {
        val call = calls[key] ?: return false
        val result = runCatching { if (hold) call.pause() == 0 else call.resume() == 0 }
        val accepted = result.getOrDefault(false)
        if (!accepted) {
            val err = result.exceptionOrNull()
            log(if (err != null) "Hold failed: ${err.javaClass.simpleName}" else "Hold failed")
        }
        return accepted && calls[key] === call
    }

    /**
     * Issue #60 S2 staging: the pinned SDK exposes recording (javap-verified
     * signatures), so this engine reports support, but on-device recording
     * is UNVERIFIED and no caller consumes these ops yet. True from
     * [startRecording] means the engine confirmed [Call.isRecording] after
     * the start call; a future indicator must key off that, never a tap.
     */
    override fun canRecordCall(): Boolean = true

    override fun startRecording(key: String, path: String): Boolean {
        val call = calls[key] ?: return false
        val result = runCatching {
            val params = core.createCallParams(call)
            if (params == null) {
                false
            } else {
                params.recordFile = path
                call.params = params
                call.startRecording()
                call.isRecording && calls[key] === call
            }
        }
        val accepted = result.getOrDefault(false)
        if (!accepted) {
            val err = result.exceptionOrNull()
            log(if (err != null) "Recording start failed: ${err.javaClass.simpleName}" else "Recording start failed")
        }
        return accepted
    }

    override fun stopRecording(key: String): Boolean {
        val call = calls[key] ?: return false
        val result = runCatching {
            if (call.isRecording) call.stopRecording()
            !call.isRecording
        }
        val stopped = result.getOrDefault(false)
        if (!stopped) {
            val err = result.exceptionOrNull()
            log(if (err != null) "Recording stop failed: ${err.javaClass.simpleName}" else "Recording stop failed")
        }
        return stopped
    }

    /**
     * Issue #59 staging, unverified on device: delegate to the SDK
     * conference surface (`Core.addToConference(Call): Int`, verified
     * by javap against linphone-sdk-android 5.4.129; that SDK has no
     * `Call.mergeIntoConference`). No caller consumes this yet. SDK
     * conference semantics may require conference-server/chatroom
     * setup; a device spike gates enablement. All keys are resolved
     * before any SDK call, so an unknown key fails closed with
     * nothing merged by this request.
     */
    override fun mergeIntoConference(keys: List<String>): Boolean {
        if (keys.isEmpty()) {
            log("mergeIntoConference refused: no calls")
            return false
        }
        val resolved = ArrayList<Call>(keys.size)
        for (key in keys) {
            val call = calls[key]
            if (call == null) {
                log("mergeIntoConference refused: unknown call")
                return false
            }
            resolved += call
        }
        for (call in resolved) {
            val result = runCatching { core.addToConference(call) == 0 }
            if (!result.getOrDefault(false)) {
                val err = result.exceptionOrNull()
                log(if (err != null) "mergeIntoConference failed: ${err.javaClass.simpleName}" else "mergeIntoConference failed")
                return false
            }
        }
        return true
    }

    /** Issue #59 staging, unverified on device — see [mergeIntoConference]. */
    override fun removeParticipant(key: String): Boolean {
        val call = calls[key]
        if (call == null) {
            log("removeParticipant refused: unknown call")
            return false
        }
        val result = runCatching { core.removeFromConference(call) == 0 }
        val accepted = result.getOrDefault(false)
        if (!accepted) {
            val err = result.exceptionOrNull()
            log(if (err != null) "removeParticipant failed: ${err.javaClass.simpleName}" else "removeParticipant failed")
        }
        return accepted && calls[key] === call
    }

    override fun sendDtmf(key: String, digit: Char) {
        val call = calls[key] ?: return listener.onSipLog("DTMF refused: unknown call")
        listener.sendDtmfOnce(digit) { call.sendDtmf(it) == 0 }
    }

    /**
     * Routes BOTH playback and capture for the SIP media session.
     *
     * liblinphone lists Bluetooth/headset playback and record as separate devices; selecting only
     * the output moves Android's communication output (bt_sco) while the VOIP_TX AudioRecord stays
     * on the built-in microphone. Output is applied first (this is what starts SCO / switches the
     * communication device on Android), then the paired capture device.
     */
    override fun setAudioRoute(key: String?, route: AudioRoute) {
        cancelBluetoothRetry()
        applyAudioRoute(key, route, mayRetry = true)
    }

    private fun cancelBluetoothRetry(callKey: String? = null) {
        val pending = pendingBluetoothRetry ?: return
        if (callKey != null && pending.first != callKey) return
        mainHandler.removeCallbacks(pending.second)
        pendingBluetoothRetry = null
    }

    private fun applyAudioRoute(key: String?, route: AudioRoute, mayRetry: Boolean) {
        val call = if (key == null) core.currentCall else calls[key] ?: return
        val currentOutput = if (call != null) call.outputAudioDevice else core.outputAudioDevice
        var selection = selectAudioDevices(route, currentOutput?.id)
        if (route == AudioRoute.BLUETOOTH && selection.output == null) {
            val now = android.os.SystemClock.elapsedRealtime()
            val previousRefresh = lastBluetoothDeviceRefresh
            if (previousRefresh == null || now - previousRefresh >= 1500L) {
                lastBluetoothDeviceRefresh = now
                core.reloadSoundDevices()
                selection = selectAudioDevices(route, currentOutput?.id)
                if (BuildConfig.DEBUG) {
                    val types = core.extendedAudioDevices.map { it.type.name }.distinct().sorted()
                    log("Bluetooth audio device refresh: playback available=${selection.output != null}; types=$types")
                }
            }
        }
        val output = selection.output
        if (output == null) {
            if (mayRetry && route == AudioRoute.BLUETOOTH && key != null && call != null
                && key !in endedKeys && core.currentCall?.let(::keyOf) == key
            ) {
                val elapsed = android.os.SystemClock.elapsedRealtime() -
                    (lastBluetoothDeviceRefresh ?: 0L)
                val task = Runnable {
                    pendingBluetoothRetry = null
                    if (key !in endedKeys && calls[key] === call && core.currentCall?.let(::keyOf) == key) {
                        applyAudioRoute(key, AudioRoute.BLUETOOTH, mayRetry = false)
                    }
                }
                pendingBluetoothRetry = key to task
                mainHandler.postDelayed(task, (1500L - elapsed).coerceAtLeast(0L))
            }
            // No playback device for the requested route: fall back to the core default
            // output instead of leaving the previous (possibly stale) route selected.
            // Capture is deliberately left unchanged. The pinned 5.4.129 SDK is not in
            // this seat's Gradle caches, so defaultOutputAudioDevice is not javap-verified
            // here (VM132); core.outputAudioDevice is the in-tree precedent for Core
            // playback access (currentOutput above and the apply branch below).
            val fallback = SipAudioDevicePolicy.withFallbackOutput(
                selection,
                core.defaultOutputAudioDevice ?: core.outputAudioDevice
            ).output
            log(SipAudioDevicePolicy.describe(route = route, outputType = fallback?.type, inputType = selection.input?.type, inputMatchesRoute = selection.inputMatchesRoute, outputPresent = selection.output != null))
            if (fallback != null) {
                if (call != null) {
                    call.outputAudioDevice = fallback
                } else {
                    core.outputAudioDevice = fallback
                }
            }
            publishAudioRouteReport(key ?: call?.let(::keyOf), route, selection)
            return
        }
        if (call != null) {
            call.outputAudioDevice = output
        } else {
            core.outputAudioDevice = output
        }
        val input = selection.input
        if (input != null) {
            if (call != null) {
                call.inputAudioDevice = input
            } else {
                core.inputAudioDevice = input
            }
        }
        log(SipAudioDevicePolicy.describe(route = route, outputType = output.type, inputType = input?.type, inputMatchesRoute = selection.inputMatchesRoute, outputPresent = selection.output != null))
        publishAudioRouteReport(key ?: call?.let(::keyOf), route, selection)
    }

    /**
     * Additive #56 publishing: the same [SipAudioDevicePolicy.classify] result
     * that [SipAudioDevicePolicy.describe] already reasons about is mirrored
     * into call state. Only route classes cross the listener boundary - no
     * device names, products or ids. A null [callKey] (global route with no
     * current call) publishes nothing.
     */
    private fun publishAudioRouteReport(
        callKey: String?,
        route: AudioRoute,
        selection: SipAudioDevicePolicy.Selection<AudioDevice>
    ) {
        if (callKey == null) return
        val classes = SipAudioDevicePolicy.routeClasses(route, selection) { it.type }
        listener.onAudioRouteReported(callKey, classes.requested, classes.playback, classes.capture)
    }

    private fun selectAudioDevices(route: AudioRoute, currentOutputId: String?) = SipAudioDevicePolicy.select(
        route = route,
        // The short list can omit the record-only half of a headset.
        devices = core.extendedAudioDevices.toList(),
        typeOf = { it.type },
        canPlay = { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) },
        canRecord = { it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) },
        idOf = { it.id },
        headsetKey = { it.driverName to it.deviceName },
        currentOutputId = currentOutputId
    )

    override fun availableRoutes(): Set<AudioRoute> {
        val types = core.extendedAudioDevices
            .filter { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) }
            .map { it.type }.toSet()
        return AudioRoute.entries.filter { route -> typesOf(route).any { it in types } }
            .toSet()
            .ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
    }

    override fun currentRoute(key: String?): AudioRoute? {
        val call = key?.let { calls[it] } ?: core.currentCall ?: return null
        val type = call.outputAudioDevice?.type ?: return null
        return AudioRoute.entries.firstOrNull { type in typesOf(it) }
    }

    private fun handleCallState(call: Call, state: Call.State, message: String) {
        val detail = runCatching {
            if (call.dir == Call.Dir.Incoming) "in" else "out"
        }.getOrDefault("-")
        log("SIP state: ${state.name} [$detail]")
        when (state) {
            Call.State.IncomingReceived, Call.State.IncomingEarlyMedia -> {
                if (storedKeyOf(call) != null) return
                val key = UUID.randomUUID().toString()
                calls[key] = call
                val remote = call.remoteAddress
                val number = remote?.username.orEmpty()
                val displayName = remote?.displayName.orEmpty()
                val name = displayName.ifBlank { number }
                val exactAccount = runCatching { call.params?.account }.getOrNull()
                val exactId = exactAccount?.let { accountIdOf(it) }
                val to = call.toAddress
                val entries = accountMeta.entries.map { (id, meta) ->
                    IncomingAccountBinder.Entry(
                        accountId = id,
                        username = meta.cleanUser,
                        domain = meta.domain.trim()
                    )
                }
                val resolved = IncomingAccountBinder.resolve(
                    exactId = exactId,
                    toUser = to?.username,
                    toDomain = to?.domain,
                    accounts = entries
                )
                if (resolved !is IncomingAccountBinder.Result.Exact) {
                    val tier = if (resolved is IncomingAccountBinder.Result.Ambiguous) {
                        "ambiguous"
                    } else {
                        "unresolved"
                    }
                    log("Incoming SIP rejected: $tier local account (candidates=${entries.size})")
                    runCatching { call.decline(Reason.Declined) }
                    return
                }
                val accountId = resolved.accountId
                val pinnedEncryption =
                    accountMeta[accountId]?.mediaEncryption ?: SipMediaEncryption.NONE
                incomingPins[key] = accountId to pinnedEncryption
                accountMeta[accountId]?.let { meta ->
                    EncryptionGuard.requiredEncryption(
                        meta.mediaEncryption, meta.mediaEncryptionMandatory,
                    )?.let { required -> requiredByKey[key] = required }
                }
                val hasVideo = call.remoteParams?.isVideoEnabled == true
                log("<- ${if (hasVideo) "VIDEO " else ""}INVITE received")
                listener.onIncomingCall(
                    key, accountId, number, name,
                    hasVideoOffer = hasVideo,
                    hasDisplayName = displayName.isNotBlank()
                )
            }

            Call.State.OutgoingRinging -> {
                keyOf(call)?.let { listener.onCallRinging(it, earlyMedia = false) }
            }

            Call.State.OutgoingEarlyMedia -> {
                keyOf(call)?.let { listener.onCallRinging(it, earlyMedia = true) }
            }

            Call.State.Connected, Call.State.StreamsRunning -> {
                val key = keyOf(call) ?: return
                if (connectedKeys.add(key)) {
                    val audioCodec = call.currentParams?.usedAudioPayloadType?.mimeType ?: "SIP"
                    val videoCodec = call.currentParams?.usedVideoPayloadType?.mimeType
                    val badge = if (call.currentParams?.isVideoEnabled == true && !videoCodec.isNullOrBlank()) {
                        "$audioCodec / $videoCodec"
                    } else {
                        audioCodec
                    }
                    log("SIP connected ($badge)")
                    listener.onCallConnected(key, badge)
                } else {
                    if (remoteHeldKeys.remove(key)) listener.onRemoteHoldChanged(key, false)
                    if (locallyPausedKeys.remove(key)) listener.onSipLocalHoldChanged(key, false)
                }
                emitEncryptionState(key, call)
                emitVideoState(key, call, incomingVideoOffer = false)
            }

            Call.State.UpdatedByRemote -> {
                val key = keyOf(call) ?: return
                val remoteWantsVideo = call.remoteParams?.isVideoEnabled == true
                val localHasVideo = call.currentParams?.isVideoEnabled == true
                if (remoteWantsVideo && !localHasVideo) {
                    runCatching { call.deferUpdate() }
                    log("Remote peer requested video upgrade")
                    emitVideoState(key, call, incomingVideoOffer = true)
                } else {
                    // Accept Asterisk/PBX mid-call codec renegotiation (e.g. G722 -> PCMA) or media updates
                    runCatching { call.acceptUpdate(null) }
                    emitVideoState(key, call, incomingVideoOffer = false)
                }
            }

            Call.State.Paused -> {
                // Local pause confirmed by the core. Remote pause is a
                // different state (PausedByRemote) and stays remote-only.
                val key = keyOf(call) ?: return
                locallyPausedKeys.add(key)
                listener.onSipLocalHoldChanged(key, true)
            }

            Call.State.PausedByRemote -> {
                val key = keyOf(call) ?: return
                remoteHeldKeys.add(key)
                listener.onRemoteHoldChanged(key, true)
            }

            Call.State.End, Call.State.Error -> {
                val key = keyOf(call) ?: return
                val info = call.errorInfo
                val code = info?.protocolCode ?: 0
                val reason = buildString {
                    if (code > 0) append("SIP $code ")
                    append(info?.phrase.orEmpty().ifBlank { message })
                }.trim()
                finishCall(key, reason)
            }

            Call.State.Released -> {
                storedKeyOf(call)?.let { key ->
                    if (!endedKeys.contains(key)) finishCall(key, message)
                    calls.remove(key)
                    endedKeys.remove(key)
                }
            }

            else -> Unit
        }
    }

    private fun finishCall(key: String, reason: String) {
        cancelBluetoothRetry(key)
        if (!endedKeys.add(key)) return
        requiredByKey.remove(key)
        connectedKeys.remove(key)
        remoteHeldKeys.remove(key)
        locallyPausedKeys.remove(key)
        incomingPins.remove(key)
        // Best-effort: never let a live recording outlive its call (issue #60 S2 staging).
        val endingCall = calls[key]
        if (endingCall != null && runCatching { endingCall.isRecording }.getOrDefault(false)) {
            runCatching { endingCall.stopRecording() }
                .exceptionOrNull()
                ?.let { log("Recording stop failed: ${it.javaClass.simpleName}") }
        }
        log("SIP ended")
        listener.onCallEnded(key, reason)
    }

    private fun keyOf(call: Call): String? = storedKeyOf(call)?.takeUnless { it in endedKeys }

    private fun storedKeyOf(call: Call): String? = runCatching {
        calls.resolveCall(
            event = call,
            pointer = { it.nativePointer },
            dialog = { it.callLog?.callId },
            sameEndpoint = { stored, event ->
                val remote = event.remoteAddressAsString
                !remote.isNullOrBlank() && stored.dir == event.dir && stored.remoteAddressAsString == remote
            }
        )
    }.getOrNull()

    private fun accountIdOf(account: Account): String? {
        // Strict reference equality so removed/stale Account objects finishing unregister
        // never overwrite registration state or trigger recovery loops on the active Account.
        return accounts.entries.firstOrNull { it.value === account }?.key
    }

    private fun typesOf(route: AudioRoute): Set<AudioDevice.Type> = SipAudioDevicePolicy.outputTypes(route)

    // Descriptor rendering. Emission rules preserved from the old heuristic:
    // the port is omitted when it equals the transport default, and the
    // transport parameter is always emitted exactly once (the descriptor
    // rejects stored ';' parameters, so no duplicate can be produced).
    private fun serverUriOf(spec: SignalingRoute.Spec): String {
        val transport = when (spec.transport) {
            SipTransport.UDP -> "udp"
            SipTransport.TCP -> "tcp"
            SipTransport.TLS -> "tls"
        }
        val portSuffix = spec.routePort
            ?.takeIf { it != spec.transport.defaultPort }
            ?.let { ":$it" }
            .orEmpty()
        return "sip:${spec.routeHostBracketed}$portSuffix;transport=$transport"
    }

    private fun targetUriOf(target: String, domain: String): String? =
        when (val resolved = SipTarget.resolve(target, domain)) {
            is SipTarget.Result.Resolved -> resolved.uri
            is SipTarget.Result.Invalid -> {
                log("Invalid SIP target")
                null
            }
        }

    private fun isLocalAddress(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "localhost" ||
            h.endsWith(".local") ||
            h.endsWith(".lan") ||
            h.startsWith("10.") ||
            h.startsWith("192.168.") ||
            h.startsWith("127.") ||
            Regex("""^172\.(1[6-9]|2\d|3[01])\.""").containsMatchIn(h)
    }

    private fun log(line: String) {
        if (BuildConfig.DEBUG) Log.i(TAG, line)
        listener.onSipLog(line)
    }

    companion object {
        private const val TAG = "EvenStevenSip"
        private const val MAX_AUTO_RECOVERY_ATTEMPTS = 5
        private val RECOVERY_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L)
    }
}

// Compare fields separately because a delimiter can occur in account values.
internal fun SipAccount.linphoneRegistrationFields(
    embeddedRelayPort: Int?,
    contactUriParams: String
): List<Any> = listOf(
    cleanUser, authUsername.trim(), password, domain.trim(), port,
    outboundProxy.trim(), signalingProxyType, signalingProxyHost.trim(),
    signalingProxyPort ?: 0, signalingProxyUsername.trim(), signalingProxyPassword,
    signalingProxyAuthRequired, transport, displayName, registerExpirySec,
    useEmbeddedTailscale, mediaEncryption, mediaEncryptionMandatory, mediaRelayPolicy,
    embeddedRelayPort ?: 0, contactUriParams
)
