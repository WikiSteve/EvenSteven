package org.evensteven.phone.sip

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.linphone.core.Account
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.CallListener
import org.linphone.core.CallListenerStub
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
import org.evensteven.phone.model.sanitizeCallerIdName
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
    // Issue #52 Slice A: SOCKS5 signaling-only plugin loopback provider
    // (shared engine-neutral contract with BaresipSipEngine).
    private val socksRelayProvider: (SipAccount) -> Int? = { null },
    // Issue #52/#53: SOCKS5+TURN network-plugin loopback provider (shared
    // engine-neutral contract with BaresipSipEngine). Used when
    // signalingProxyType==SOCKS5 and mediaRelayPolicy==RELAY_ONLY.
    private val socksTurnRelayProvider: (SipAccount) -> Int? = { null },
    // Issue #491: relay auth token provider. When the account uses a
    // loopback relay (tailnet or SOCKS), the token rides in Contact URI
    // params; the bridge refuses first frames without it and strips it
    // before egress. Null/blank = no token param (gate stays off).
    // Null = token gate not wired (IP-only gate, legacy/test engines).
    // Wired + relay account + blank token = fail-closed refusal (#509 HOLD).
    private val relayTokenProvider: ((SipAccount) -> String?)? = null,
    private val onTransportRecovery: (SipAccount) -> Unit = {},
    private val pushContactParamsProvider: () -> String? = { null },
    // Issue #365: whether the embedded Tailscale node is RUNNING right now.
    // Default false keeps the remedy hint silent until the coordinator wires
    // it to EmbeddedTailscaleManager.status.value.isRunning.
    private val embeddedTailscaleRunningProvider: () -> Boolean = { false }
) : SipEngine {

    // Retained for AudioManager communication-device release (BT-SCO
    // silent-call guard in applyAudioRoute); application context only.
    private val appContext: Context = context.applicationContext

    private val factory: Factory = Factory.instance()
    private val core: Core
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class SocksTurnBinding(
        val route: SignalingRoute.Spec,
        val turn: MediaRelayGuard.TurnRelaySpec,
        val loopbackPort: Int,
    )

    private val accounts = HashMap<String, Account>()
    private val accountMeta = HashMap<String, SipAccount>()
    // Issue #492: per-account evidence. `registered` survives a later failure
    // so a healthy background refresh can stay online, while `lastErrorCode`
    // blocks Refreshing until a real success clears it.
    private val registrationEvidence = HashMap<String, RegistrationEvidence>()
    private val registrationFields = HashMap<String, List<Any>>()
    private val recoveryRunnables = HashMap<String, Runnable>()
    private val consecutive503Failures = HashMap<String, Int>()
    private val socksTurnBindings = HashMap<String, SocksTurnBinding>()

    private val invite = OutgoingInvite<Call>()
    private val calls = HashMap<String, Call>()
    // Media item (b): per-call listeners for camera/display failures. The
    // core listener does not receive these; they are Call-scoped. Attached
    // when a call enters [calls] and detached at termination.
    private val callListeners = HashMap<String, CallListener>()
    // Per-call SOCKS+TURN binding pinned at call creation/incoming INVITE (#49/#52/#53)
    // so mid-call account edits cannot orphan re-INVITE or fail-closed TURN teardown.
    private val callSocksTurnBindingByKey = HashMap<String, Pair<String, SocksTurnBinding>>()
    private val requiredByKey = HashMap<String, SipMediaEncryption>()
    private val relayRequiredByKey = HashSet<String>()
    // Issue #365: accounts whose liblinphone route went through the embedded
    // tsnet relay (127.0.0.1:<port>), so a later I/O failure can tell a direct
    // account (remedy: enable the relay) from a relayed one (no remedy hint).
    private val relayedAccountIds = HashSet<String>()
    private val relayFirstNonRelayAtMsByKey = HashMap<String, Long>()
    // Issue #46/#50 settle hold: first unsettled NONE observation per key
    // (elapsedRealtime) plus its bounded re-check runnable. Cleared when
    // the pin confirms, on termination, on finishCall, and at shutdown.
    private val encryptionMismatchSinceByKey = HashMap<String, Long>()
    private val encryptionSettleRunnables = HashMap<String, Runnable>()
    // Posted deferred terminations (#46 race, PR #284 HOLD): tracked so a
    // later Forward settle cancels them via cancelEncryptionHold exactly
    // like the settle re-checks above; the holder token additionally
    // suppresses a runnable the handler already dequeued.
    private val encryptionTerminateRunnables = HashMap<String, DeferredEncryptionTermination>()
    private val incomingPins = HashMap<String, Pair<String, SipMediaEncryption>>()
    private val connectedKeys = HashSet<String>()
    // Issue #532: keys with a sent-but-unsettled mid-call video upgrade
    // re-INVITE. The next settled StreamsRunning (or an Error) resolves it:
    // video params enabled = accepted; otherwise the upgrade was rejected
    // and the listener is told (audio call stays up per RFC 3261).
    private val pendingVideoUpgradeKeys = HashSet<String>()
    private val remoteHeldKeys = HashSet<String>()
    // Calls the core reported locally paused; StreamsRunning only confirms a
    // resume when the call was actually paused first.
    // Issue #57/#58: asymmetric local-pause marker (see LinphoneLocalPauseMarker).
    private val localPauseMarker = LinphoneLocalPauseMarker()
    private val endedKeys = HashSet<String>()

    private var lastBluetoothDeviceRefresh: Long? = null
    private var pendingBluetoothRetry: Pair<String, Runnable>? = null

    // Issue #46 terminal-close state. Set LAST in shutdown() (after the
    // listener is removed and the core stopped) so call-end callbacks
    // emitted synchronously by terminateAllCalls still flow through
    // finishCall/endedKeys exactly once. See shutdown().
    @Volatile
    private var closedFlag = false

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
        // System store + bundled Mozilla roots + supplement (+ lab CA in debug), never
        // the lab CA alone: replacing the list broke every public TLS provider.
        core.setRootCa(SipTrustStore.ensure(context, includeLabCa = BuildConfig.DEBUG))
        core.verifyServerCertificates(true)
        core.verifyServerCn(true)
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
        // Adaptive-rate audio-stop defect: ARC switches G.711 to 40 ms packets
        // that far ends drop (audio dies 35-130 s in, call looks healthy).
        // Fixed 20 ms packetization instead; video keeps jitter compensation.
        // See LinphoneMediaRatePolicy.
        core.isAdaptiveRateControlEnabled = LinphoneMediaRatePolicy.ENABLE_ADAPTIVE_RATE_CONTROL
        core.isVideoAdaptiveJittcompEnabled = LinphoneMediaRatePolicy.ENABLE_VIDEO_ADAPTIVE_JITTCOMP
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
    private val outgoingMessages =
        java.util.concurrent.ConcurrentHashMap<String, Pair<ChatMessage, ChatMessageListenerStub>>()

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

        val peerUri = targetUriOf(target, meta.identityHostBracketedOrRaw()) ?: return null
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
                    // Linphone "Delivered" = SIP 200 OK for MESSAGE. For SMS
                    // gateways (voip.ms) that only proves the provider
                    // accepted the message, not endpoint delivery — show
                    // SENT honestly (overnight §1-B.6), never DELIVERED.
                    ChatMessage.State.Delivered,
                    ChatMessage.State.DeliveredToUser,
                    ChatMessage.State.Displayed -> {
                        log("SIP MESSAGE accepted by provider (SENT)")
                        listener.onSipMessageStateChanged(trackedId, VoipMessageStatus.SENT, "")
                        runCatching { message.removeListener(this) }
                        outgoingMessages.remove(trackedId)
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
                        outgoingMessages.remove(trackedId)
                    }
                    else -> Unit
                }
            }
        }
        // The SDK keeps no strong reference to our listener: without this the
        // message can be collected and its bubble shows "sending" for ever.
        outgoingMessages[trackedId] = msg to msgListener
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
        // #46 residual: a terminally closed instance refuses work (the
        // coordinator may retain this zombie as current when shutdown's
        // stop() failed; ops must not act on the stopped core).
        if (closedFlag) return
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
            // Shared engine-neutral SOCKS5 / SOCKS5+TURN admission (#52/#53,
            // identical contract to BaresipSipEngine):
            // - SOCKS5 + RELAY_ONLY resolves TURN above the port and admits via
            //   socksTurnRelayProvider (never Core-global forced ICE relay);
            // - SOCKS5 without RELAY_ONLY admits via socksRelayProvider (TLS only);
            // - RELAY_ONLY without SOCKS5 continues refusing fail-closed;
            // - Every refusal removes any prior account and never falls back to direct.
            // Field/enum names only in logs; never stored host or secret values.
            val admission = SocksTurnRelayPolicy.admit(
                account = acc,
                route = routeSpec,
                nativeTurnRelayCapable = false,
                socksRelayProvider = socksRelayProvider,
                socksTurnRelayProvider = socksTurnRelayProvider,
            )
            val socksLoopbackPort: Int?
            val socksTurnBinding: SocksTurnBinding?
            when (admission) {
                is SocksTurnRelayPolicy.Admission.Refused -> {
                    removeAccount(acc.id)
                    when (admission.kind) {
                        SocksTurnRelayPolicy.RefusalKind.SOCKS_NON_TLS -> {
                            listener.onRegistrationChanged(
                                AccountStatus(acc.id, RegistrationState.UNREGISTERED, "Signaling proxy unavailable")
                            )
                            log("account signaling proxy refused: fields=signalingProxyType,transport")
                        }
                        SocksTurnRelayPolicy.RefusalKind.SOCKS_UNAVAILABLE -> {
                            listener.onRegistrationChanged(
                                AccountStatus(acc.id, RegistrationState.UNREGISTERED, "Signaling proxy unavailable")
                            )
                            log("account signaling proxy refused: fields=signalingProxyType")
                        }
                        SocksTurnRelayPolicy.RefusalKind.SOCKS_TURN_UNAVAILABLE -> {
                            listener.onRegistrationChanged(
                                AccountStatus(acc.id, RegistrationState.UNREGISTERED, "SOCKS+TURN relay unavailable")
                            )
                            log("account socks+turn relay refused: fields=signalingProxyType,mediaRelayPolicy")
                        }
                        SocksTurnRelayPolicy.RefusalKind.TURN_INVALID -> {
                            listener.onRegistrationChanged(
                                AccountStatus(acc.id, RegistrationState.ERROR, "relay-only media unavailable")
                            )
                            log("account media relay refused: fields=" + admission.fields.sorted().joinToString(","))
                        }
                        SocksTurnRelayPolicy.RefusalKind.MEDIA_RELAY_UNAVAILABLE -> {
                            listener.onRegistrationChanged(
                                AccountStatus(acc.id, RegistrationState.ERROR, "relay-only media unavailable")
                            )
                            log("account media relay refused: fields=mediaRelayPolicy mode=" + acc.mediaRelayPolicy.name)
                        }
                        SocksTurnRelayPolicy.RefusalKind.MEDIA_ENCRYPTION_REQUIRED -> {
                            listener.onRegistrationChanged(
                                AccountStatus(acc.id, RegistrationState.ERROR, "media encryption required for relayed calls")
                            )
                            log("account media relay refused: fields=mediaEncryption")
                        }
                    }
                    return@forEach
                }
                is SocksTurnRelayPolicy.Admission.SocksTurnPlugin -> {
                    socksLoopbackPort = admission.loopbackPort
                    socksTurnBinding = SocksTurnBinding(
                        route = admission.route,
                        turn = admission.turn,
                        loopbackPort = admission.loopbackPort,
                    )
                }
                is SocksTurnRelayPolicy.Admission.SocksSignalingOnly -> {
                    socksLoopbackPort = admission.loopbackPort
                    socksTurnBinding = null
                }
                SocksTurnRelayPolicy.Admission.Standard,
                is SocksTurnRelayPolicy.Admission.NativeTurnRelay -> {
                    socksLoopbackPort = null
                    socksTurnBinding = null
                }
            }
            // Overnight §2: plugin-relayed lines REQUIRE media encryption -
            // force mandatory semantics for this registration (policy
            // already refuses NONE; this bars unencrypted fallback for
            // SRTP-capable accounts that left mandatory off).
            val effectiveAcc = if (socksLoopbackPort != null && !acc.mediaEncryptionMandatory) {
                acc.copy(mediaEncryptionMandatory = true)
            } else {
                acc
            }
            // Issue #50: mandatory media encryption is a setup refusal, not a
            // per-call hope. Mirrors BaresipSipEngine.validateAccount:
            // mandatory+NONE or mandatory over non-TLS signalling is refused
            // here (removeAccount + ERROR + field-name log) so such an
            // account can never be registered and never pin a null
            // requirement that would let clear media flow.
            if (effectiveAcc.mediaEncryptionMandatory && effectiveAcc.mediaEncryption == SipMediaEncryption.NONE) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.ERROR, "mandatory encryption unavailable")
                )
                log("account mandatory encryption refused: fields=mediaEncryptionMandatory,mediaEncryption")
                return@forEach
            }
            if (effectiveAcc.mediaEncryptionMandatory && effectiveAcc.transport != SipTransport.TLS) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.ERROR, "mandatory encryption unavailable")
                )
                log("account mandatory encryption refused: fields=mediaEncryptionMandatory,transport")
                return@forEach
            }
            // Per-account path binding (#52/#53): a SOCKS(+TURN)-bound account
            // uses the plugin loopback port; tailnet relay applies only to
            // non-proxy accounts (unchanged).
            val relayWanted = routeSpec.proxy == null && (routeSpec.requiresRelay ||
                TailscaleMonitor.isTailscaleAddress(routeSpec.routeHostBare) ||
                TailscaleMonitor.isTailscaleAddress(routeSpec.identityHost))
            val relayPort = socksLoopbackPort ?: if (relayWanted) {
                embeddedTailscaleRelayProvider(acc)
            } else {
                null
            }
            if (routeSpec.proxy == null && routeSpec.requiresRelay && (relayPort == null || relayPort <= 0)) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(acc.id, RegistrationState.UNREGISTERED, "Built-in Tailscale offline")
                )
                return@forEach
            }
            // Fail-closed token gate (#509 HOLD): a wired token provider
            // that cannot supply a token for a relay account refuses the
            // account (same statuses as relay-unavailable) instead of
            // silently registering tokenless with the gate unarmed.
            val relayToken = if (relayPort != null && relayPort > 0) {
                relayTokenProvider?.invoke(acc)
            } else {
                null
            }
            if (relayTokenGate(relayPort, relayToken, relayTokenProvider != null) ==
                RelayTokenGate.MissingToken
            ) {
                removeAccount(acc.id)
                listener.onRegistrationChanged(
                    AccountStatus(
                        acc.id, RegistrationState.UNREGISTERED,
                        if (routeSpec.proxy != null) "Signaling proxy unavailable" else "Built-in Tailscale offline",
                    )
                )
                log("account relay token unavailable: fields=relayToken")
                return@forEach
            }
            val contactParams = relayContactUriParams(
                pushContactParamsProvider().orEmpty(),
                relayToken,
            )
            val fields = effectiveAcc.linphoneRegistrationFields(relayPort, contactParams)
            if (registrationFields[acc.id] == fields && accounts.containsKey(acc.id)) return@forEach
            removeAccount(acc.id)
            addAccount(
                acc = effectiveAcc,
                fields = fields,
                embeddedRelayPort = relayPort,
                contactUriParams = contactParams,
                routeSpec = routeSpec,
                viaSocks = routeSpec.proxy != null,
                socksTurnBinding = socksTurnBinding,
            )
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
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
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
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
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
                    if (meta.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(meta.domain) || id in socksTurnBindings) {
                        onTransportRecovery(meta)
                    }
                }
            }
            core.refreshRegisters()
        }
    }

    override fun onNetworkAvailable() {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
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
                    if (meta.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(meta.domain) || id in socksTurnBindings) {
                        onTransportRecovery(meta)
                    }
                }
            }
            core.refreshRegisters()
        }
    }

    override fun onPushWake() {
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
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
                if (meta.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(meta.domain) || id in socksTurnBindings) {
                    onTransportRecovery(meta)
                }
            }
        }
        core.refreshRegisters()
    }

    override fun removeAll() {
        accounts.keys.toList().forEach { removeAccount(it) }
    }

    override fun reinviteActiveRelayCalls(relayKey: String) {
        if (closedFlag) return
        val matching = calls.entries.filter { (key, _) ->
            key !in endedKeys && isMatchingSocksTurnCall(key, relayKey)
        }.toList()
        matching.forEach { (key, call) ->
            val state = runCatching { call.state }.getOrNull()
            val canReinvite = state == Call.State.Connected ||
                state == Call.State.StreamsRunning ||
                state == Call.State.Paused ||
                state == Call.State.PausedByRemote
            if (!canReinvite) return@forEach
            runCatching {
                val params = core.createCallParams(call) ?: call.currentParams
                // Issue #50: never drop mandatory encryption on re-INVITE.
                requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
                call.update(params)
                log("SOCKS+TURN relay rebound — sent re-INVITE")
            }.onFailure { err ->
                log("SOCKS+TURN re-INVITE error: ${err.javaClass.simpleName}")
            }
        }
    }

    override fun terminateRelayCallsOnFailure(relayKey: String, reason: String) {
        if (closedFlag) return
        val matchingKeys = calls.keys.filter { key ->
            key !in endedKeys && isMatchingSocksTurnCall(key, relayKey)
        }.toList()
        matchingKeys.forEach { key ->
            // Category-only log: never echo relayKey or raw reason.
            log("SOCKS+TURN media relay lost — terminating call (fail-closed)")
            finishCall(key, "TURN media relay lost")
            hangup(key)
        }
    }

    private fun isMatchingSocksTurnCall(callKey: String, relayKey: String): Boolean {
        val (accountId, binding) = callSocksTurnBindingByKey[callKey] ?: return false
        return SocksTurnRelayPolicy.matchesRelayKey(
            relayKey = relayKey,
            accountId = accountId,
            route = binding.route,
            turn = binding.turn,
        )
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
     * Return value: true only when this instance is now terminally
     * closed. The completing call returns false when stop() failed
     * (coordinator aborts disposal, unchanged); any repeat call once
     * closedFlag is set returns true (idempotent). If stop() threw,
     * the instance is still marked closed (listener detached, accounts
     * removed) so it remains terminal, but the completing call returns
     * false instead of replacing a possibly still-running core. If a
     * shutdown is already in progress (re-entrant call from a
     * callback during termination), returns false.
     *
     * One-shot: same-instance restart after stop() (calling
     * core.start() again) is unverified and not promised; a fresh
     * start means a new LinphoneEngine instance.
     */
    override fun shutdown(): Boolean {
        if (closedFlag) return true
        if (shutdownInProgress) return false
        shutdownInProgress = true
        try {
            runCatching {
                recoveryRunnables.keys.toList().forEach { cancelRecovery(it) }
            }
            runCatching { cancelBluetoothRetry() }
            runCatching { encryptionSettleRunnables.keys.toList().forEach { cancelEncryptionHold(it) } }
            runCatching { encryptionTerminateRunnables.keys.toList().forEach { cancelEncryptionHold(it) } }
            runCatching { core.terminateAllCalls() }
            runCatching { removeAll() }
            runCatching { core.removeListener(coreListener) }
            val stopSucceeded = runCatching { core.stop() }.isSuccess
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
        routeSpec: SignalingRoute.Spec,
        viaSocks: Boolean = false,
        socksTurnBinding: SocksTurnBinding? = null,
    ) {
        val user = acc.cleanUser
        // Relay branch keeps the loopback server address; routeSpec was still
        // computed (and gated above) for validation and tlsServerName. No
        // per-account server-name override exists in these params yet (#52).
        val serverUri = if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            // Loopback leg is plaintext even for TLS accounts (issue #377):
            // the bridge terminates TLS there, re-encrypts with verified
            // TLS to the remote, and runs SDP/RTP media relaying on the
            // decrypted stream (blind TLS tunneling left c=127.0.0.1 and
            // RX=0). Plaintext never leaves the device process.
            val relayTransport = when (routeSpec.transport) {
                SipTransport.TCP -> "tcp"
                SipTransport.TLS -> "tcp"
                SipTransport.UDP -> "udp"
            }
            "sip:127.0.0.1:$embeddedRelayPort;transport=$relayTransport"
        } else {
            serverUriOf(routeSpec)
        }
        // Identity and auth realm from the descriptor (issue #51), never the
        // raw stored domain: a scheme prefix, embedded port or bracketed
        // IPv6 domain must not leak into the identity URI or auth domain.
        val identity = factory.createAddress(linphoneIdentityUri(user, routeSpec))
        val server = factory.createAddress(serverUri)
        if (identity == null || server == null) {
            listener.onRegistrationChanged(
                AccountStatus(acc.id, RegistrationState.ERROR, "Invalid SIP address")
            )
            log("invalid identity/server address")
            return
        }
        // Issue #516: From display name is the per-account Caller ID name,
        // NOT the line label. Empty = no display name (carrier/CNAM decides).
        val callerIdName = sanitizeCallerIdName(acc.callerIdName)
        if (callerIdName.isNotBlank()) {
            identity.setDisplayName(callerIdName)
        }

        core.findAuthInfo(null, user, routeSpec.identityHost)?.let { core.removeAuthInfo(it) }
        val authUser = acc.authUsername.trim().ifBlank { null }
        val authInfo = factory.createAuthInfo(user, authUser, acc.password, null, null, routeSpec.identityHost)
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

        val viaSocksTurn = socksTurnBinding != null
        // SOCKS(+TURN)-bound accounts are not tailnet accounts even if a host
        // looks tailnet-shaped: per-account path binding.
        val isTailnet = !viaSocks && (routeSpec.requiresRelay ||
            TailscaleMonitor.isTailscaleAddress(routeSpec.routeHostBare) ||
            TailscaleMonitor.isTailscaleAddress(routeSpec.identityHost))
        when (SocksTurnRelayPolicy.natMode(viaSocksTurn, isTailnet, isLocalAddress(routeSpec.identityHost))) {
            SocksTurnRelayPolicy.MediaNatMode.PLUGIN_RELAY_NO_STUN_ICE -> {
                // Plugin-relayed SOCKS+TURN account: explicitly disable STUN and
                // ICE (no stun.zadarma.com); the Go plugin owns TURN relaying on
                // 127.0.0.1:<loopbackPort>. Never touches Core-global forced ICE.
                val natPolicy = core.createNatPolicy()
                natPolicy.stunServer = null
                natPolicy.setStunEnabled(false)
                natPolicy.setIceEnabled(false)
                params.natPolicy = natPolicy
                log("SOCKS+TURN plugin active — STUN/ICE disabled")
            }
            SocksTurnRelayPolicy.MediaNatMode.DIRECT_WITH_STUN -> {
                val natPolicy = core.createNatPolicy()
                natPolicy.stunServer = "stun.zadarma.com"
                natPolicy.setStunEnabled(true)
                natPolicy.setIceEnabled(false)
                params.natPolicy = natPolicy
            }
            SocksTurnRelayPolicy.MediaNatMode.LOCAL_OR_TAILNET_DIRECT -> {
                if (isTailnet) {
                    log("Tailscale mesh active — direct RTP (STUN disabled)")
                }
            }
        }

        val linAccount = core.createAccount(params)
        core.addAccount(linAccount)

        accounts[acc.id] = linAccount
        accountMeta[acc.id] = acc
        registrationFields[acc.id] = fields
        registrationEvidence.remove(acc.id)
        if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            relayedAccountIds.add(acc.id)
        } else {
            relayedAccountIds.remove(acc.id)
        }
        if (socksTurnBinding != null) {
            socksTurnBindings[acc.id] = socksTurnBinding
        } else {
            socksTurnBindings.remove(acc.id)
        }

        // Attribution (issue #52/#53): type + host class only, never the host
        // or password values. Loopback leg is plaintext inside the process;
        // the network plugin owns verified TLS + TURN on the remote leg.
        val proxyAttribution = routeSpec.proxy?.let {
            " proxy=" + it.type.name + "/" + SignalingRoute.hostClass(it.hostBare)
        } ?: ""
        if (embeddedRelayPort != null && embeddedRelayPort > 0) {
            val via = when {
                viaSocksTurn -> "REGISTER via SOCKS+TURN plugin (loopback)"
                viaSocks -> "REGISTER via SOCKS plugin (loopback)"
                else -> "REGISTER via tsnet (relay)"
            }
            log(via + proxyAttribution)
        } else {
            log("REGISTER queued" + proxyAttribution)
        }
        listener.onRegistrationChanged(AccountStatus(acc.id, RegistrationState.REGISTERING))
    }

    private fun removeAccount(id: String) {
        cancelRecovery(id)
        consecutive503Failures.remove(id)
        relayedAccountIds.remove(id)
        registrationEvidence.remove(id)
        socksTurnBindings.remove(id)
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
        // Descriptor identity host (issue #51): liblinphone AuthInfo domains
        // are bare hosts, so a stored domain with scheme/port/brackets must
        // be normalized or stale-auth cleanup silently misses (and old
        // credentials survive an account edit). Raw fallback when refused.
        val oldDomain = (prevMeta?.let { SignalingRoute.resolve(it) } as? SignalingRoute.Spec)
            ?.identityHost
            ?: prevMeta?.domain?.trim()
            ?: runCatching { linAccount.params.identityAddress?.domain }.getOrNull().orEmpty()
        val oldUsers = buildSet {
            prevMeta?.cleanUser?.takeIf { it.isNotBlank() }?.let { add(it) }
            prevMeta?.authUsername?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            runCatching { linAccount.params.identityAddress?.username }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        if (oldUsers.isNotEmpty() && oldDomain.isNotBlank()) {
            val activeKeys = accountMeta.values.flatMap { m ->
                val d = ((SignalingRoute.resolve(m) as? SignalingRoute.Spec)?.identityHost
                    ?: m.domain.trim()).lowercase()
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
            if (closedFlag) return@Runnable // #46 residual: no work after close.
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

        fun failureDetail(): String = registrationFailureDetail(
            code = code,
            phrase = phrase,
            message = message,
            relayActive = id in relayedAccountIds,
            relayRequested = accountMeta[id]?.useEmbeddedTailscale == true,
            embeddedTailscaleRunning = embeddedTailscaleRunningProvider(),
        )

        val evidence = (registrationEvidence[id] ?: RegistrationEvidence())
            .after(state.name, code)
        registrationEvidence[id] = evidence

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
            state.name == "Refreshing" -> {
                // Issue #492: Refreshing is a re-registration attempt, not
                // proof of registration. Only an account that has been Ok
                // and now refreshes without an error stays REGISTERED;
                // a failed (code >= 400) or never-registered refresh must
                // never flip the UI online (false "SIP Online" under a
                // captive portal / dead uplink). The last error and any
                // Failed callback are sticky so a refresh that no longer
                // carries errorInfo cannot re-affirm a failed registration
                // before a real success.
                mapped = refreshingRegistrationState(
                    code = code,
                    previouslyRegistered = evidence.registered,
                    lastErrorCode = evidence.lastErrorCode,
                    failedSinceOk = evidence.failedSinceOk,
                )
                if (mapped == RegistrationState.ERROR) {
                    detail = registrationFailureDetail(
                        code = code,
                        phrase = phrase,
                        message = message,
                        relayActive = id in relayedAccountIds,
                        relayRequested = accountMeta[id]?.useEmbeddedTailscale == true,
                        embeddedTailscaleRunning = embeddedTailscaleRunningProvider(),
                        stickyCode = evidence.lastErrorCode,
                    )
                }
            }
            state == LinRegState.Failed -> {
                mapped = RegistrationState.ERROR
                // Issue #365: a direct account failing with io/503 while the
                // embedded node is RUNNING gets the remedy in the detail. This is
                // a hint only, never a route change: the relay-required refusal
                // in syncAccounts stays fail-closed and untouched.
                detail = failureDetail()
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
        if (closedFlag) return null // #46 residual: closed-guard, see syncAccounts.
        val meta = accountMeta[accountId]
        val linAccount = accounts[accountId]
        if (meta == null || linAccount == null) {
            log("Call blocked: SIP account not registered/loaded in engine")
            return null
        }
        // Issue #50 defense in depth (syncAccounts already refuses these):
        // never place a mandatory call the engine cannot protect.
        if (meta.mediaEncryptionMandatory &&
            (meta.mediaEncryption == SipMediaEncryption.NONE || meta.transport != SipTransport.TLS)
        ) {
            log("Call blocked: mandatory encryption cannot be enforced for this account")
            return null
        }
        val uri = targetUriOf(target, meta.identityHostBracketedOrRaw()) ?: return null
        val address = factory.createAddress(uri)
        if (address == null) {
            log("Call failed: invalid address")
            return null
        }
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
                attachCallListener(key, it)
                EncryptionGuard.requiredEncryption(
                    meta.mediaEncryption, meta.mediaEncryptionMandatory,
                )?.let { required -> requiredByKey[key] = required }
                socksTurnBindings[accountId]?.let { binding ->
                    callSocksTurnBindingByKey[key] = accountId to binding
                }
                if (MediaRelayGuard.requiredRelay(meta.mediaRelayPolicy) && accountId !in socksTurnBindings) {
                    relayRequiredByKey.add(key)
                }
            },
            matches = { keyOf(it) == key },
            terminal = { it.state.isTerminal() },
            publish = { onCreated(key) }
        )
        if (call == null) {
            detachCallListener(key)
            calls.remove(key)
            callSocksTurnBindingByKey.remove(key)
            requiredByKey.remove(key)
            relayRequiredByKey.remove(key)
            relayFirstNonRelayAtMsByKey.remove(key)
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
        if (closedFlag) return // #46 residual: closed-guard, see syncAccounts.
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
        // Issue #50 defense in depth (checker note: with today's INVITE-time
        // pinning both maps come from the same meta read, so this only
        // trips if a future change lets them diverge — the load-bearing
        // refusal is the syncAccounts gate; this keeps answer fail-closed
        // even so): a mandatory pin must match the pinned mode.
        val requiredPin = requiredByKey[key]
        if (requiredPin != null && pinnedEncryption != requiredPin) {
            log("Answer failed: mandatory encryption pin mismatch")
            return
        }
        runCatching {
            // Issue #49 residual: mode and mandatory bit both come from the
            // INVITE-time pin, never from current account meta. requiredByKey
            // holds exactly the modes pinned as mandatory when this call was
            // bound, so edits while ringing cannot change this call.
            // Issue #50: never mutate core-global encryption defaults; policy
            // is enforced per call and we fail closed if params are unavailable.
            val params = core.createCallParams(call)
            if (params == null) {
                log("Answer failed: cannot create call params")
                return@runCatching
            }
            params.isAudioEnabled = true
            params.isVideoEnabled = withVideo
            params.videoDirection = if (withVideo) MediaDirection.SendRecv else MediaDirection.Inactive
            if (pinnedEncryption != SipMediaEncryption.NONE) {
                params.mediaEncryption = toLinphoneEncryption(pinnedEncryption)
            }
            log("Accepting SIP call (state=${st.name}, video=$withVideo)")
            call.acceptWithParams(params)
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
            // Issue #50: re-pin the mandatory mode on every renegotiation;
            // createCallParams must never silently drop protection.
            requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
            val remoteHasVideo = call.remoteParams?.isVideoEnabled == true
            params.isVideoEnabled = enabled || remoteHasVideo
            params.videoDirection = when {
                enabled -> MediaDirection.SendRecv
                remoteHasVideo -> MediaDirection.RecvOnly
                else -> MediaDirection.Inactive
            }
            call.isCameraEnabled = enabled
            val updateRc = call.update(params)
            if (!enabled) pendingVideoUpgradeKeys.remove(key) // #532: user cancelled the pending upgrade; no verdict owed
            if (enabled && key in connectedKeys) {
                if (updateRc == 0) {
                    pendingVideoUpgradeKeys += key
                } else {
                    log("Video upgrade send failed rc=$updateRc")
                    listener.onSipVideoUpgradeRejected(key, "video upgrade could not be sent")
                }
            }
            emitEncryptionState(key, call, settled = true) // #50: verify no downgrade.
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
            // Issue #50: re-pin the mandatory mode on renegotiation.
            requiredByKey[key]?.let { params.mediaEncryption = toLinphoneEncryption(it) }
            params.isVideoEnabled = accept
            params.videoDirection = if (accept) MediaDirection.SendRecv else MediaDirection.Inactive
            call.isCameraEnabled = accept
            call.acceptUpdate(params)
            emitEncryptionState(key, call, settled = true) // #50: verify no downgrade.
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
            emitEncryptionState(key, call, call.authenticationToken, settled = true)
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

    /**
     * Returns true only when the encryption state was Forwarded to the
     * listener as confirmed (#50): callers must not publish Connected (or
     * confirm a resume) on a Hold/Terminate observation.
     */
    private fun emitEncryptionState(
        key: String,
        call: Call,
        tokenOverride: String? = null,
        settled: Boolean = false,
    ): Boolean {
        if (key in endedKeys) return false
        val enc = fromLinphoneEncryption(call.currentParams?.mediaEncryption)
        val required = requiredByKey[key]
        val encName = enc.name
        val reqName = required?.name ?: SipMediaEncryption.NONE.name
        log("Media encryption enc=" + encName + " required=" + reqName)
        // Issue #46: at Connected the params can still report NONE before
        // negotiation settles (the callback can even arrive reentrantly
        // inside acceptWithParams), so an unsettled NONE holds instead of
        // terminating inline; EncryptionGuard semantics for settled
        // observations are unchanged (see EncryptionConfirmationPolicy).
        val nowMs = android.os.SystemClock.elapsedRealtime()
        when (
            EncryptionConfirmationPolicy.decide(
                required = required,
                negotiated = enc,
                settled = settled,
                firstMismatchAtMs = encryptionMismatchSinceByKey[key],
                nowMs = nowMs,
                graceMs = ENCRYPTION_SETTLE_GRACE_MS,
            )
        ) {
            EncryptionConfirmationPolicy.Decision.Hold -> {
                if (key !in encryptionMismatchSinceByKey) {
                    encryptionMismatchSinceByKey[key] = nowMs
                }
                // Connected-distinct-from-confirmed (#50): no protected
                // forward and no encryption-confirmed event while held.
                log("Media encryption unconfirmed enc=$encName required=$reqName (awaiting settled negotiation)")
                scheduleEncryptionSettle(key, call)
                return false
            }
            EncryptionConfirmationPolicy.Decision.Terminate -> {
                val endText = if (enc == SipMediaEncryption.NONE) {
                    "unencrypted media rejected"
                } else {
                    "unexpected media encryption"
                }
                cancelEncryptionHold(key)
                // Never terminate inline inside a core callback: on
                // VM136 the Connected callback ran reentrantly inside
                // acceptWithParams (Call/Core locks held) and the inline
                // terminate() aborted liblinphone (SIGABRT, deterministic
                // x2). Defer off the callback via the main handler (the
                // recovery/Bluetooth-retry defer pattern in this file) so
                // accept returns to the looper first; endedKeys in
                // finishCall keeps this strictly once.
                //
                // PR #284 HOLD race: the posted runnable is tracked per
                // key so a Forward that settles before it runs cancels
                // it (removeCallbacks + holder token in
                // cancelEncryptionHold, also reached from finishCall and
                // shutdown), and it re-decides with fresh params at
                // execution: a now-matching / not-required negotiation
                // suppresses the hangup instead of ending a protected
                // call. The endedKeys/identity guard stays in the action.
                val termination = DeferredEncryptionTermination(
                    requiredNow = { requiredByKey[key] },
                    negotiatedNow = { fromLinphoneEncryption(call.currentParams?.mediaEncryption) },
                    action = {
                        if (!closedFlag && key !in endedKeys && calls[key] === call) {
                            finishCall(key, endText)
                            hangup(key)
                        }
                    },
                )
                encryptionTerminateRunnables[key] = termination
                mainHandler.post(termination)
                return false
            }
            EncryptionConfirmationPolicy.Decision.Forward -> cancelEncryptionHold(key)
        }
        if (relayRequiredByKey.contains(key)) {
            val iceStateName = runCatching { call.audioStats?.iceState?.name }.getOrNull()
            val nowMs = android.os.SystemClock.elapsedRealtime()
            when (
                RelayTerminationPolicy.decide(
                    relayRequired = true,
                    iceStateName = iceStateName,
                    firstNonRelayAtMs = relayFirstNonRelayAtMsByKey[key],
                    nowMs = nowMs
                )
            ) {
                RelayTerminationPolicy.Decision.Forward -> {
                    relayFirstNonRelayAtMsByKey.remove(key)
                }
                RelayTerminationPolicy.Decision.StartGrace -> {
                    if (!relayFirstNonRelayAtMsByKey.containsKey(key)) {
                        relayFirstNonRelayAtMsByKey[key] = nowMs
                    }
                }
                RelayTerminationPolicy.Decision.Terminate -> {
                    relayFirstNonRelayAtMsByKey.remove(key)
                    log("Media relay not established")
                    finishCall(key, "Media relay not established")
                    hangup(key)
                    return false
                }
            }
        }
        val sas = (tokenOverride ?: call.authenticationToken).orEmpty()
        val verified = when (enc) {
            SipMediaEncryption.ZRTP -> runCatching { call.authenticationTokenVerified }.getOrDefault(false)
            SipMediaEncryption.SRTP, SipMediaEncryption.DTLS -> true
            SipMediaEncryption.NONE -> false
        }
        listener.onCallEncryptionChanged(key, enc, verified, sas)
        return true
    }

    /** Codec badge for the first-connect event (#50; shared by Connected and settle paths). */
    private fun connectedBadge(call: Call): String {
        val audioCodec = call.currentParams?.usedAudioPayloadType?.mimeType ?: "SIP"
        val videoCodec = call.currentParams?.usedVideoPayloadType?.mimeType
        return if (call.currentParams?.isVideoEnabled == true && !videoCodec.isNullOrBlank()) {
            "$audioCodec / $videoCodec"
        } else {
            audioCodec
        }
    }

    // Bounded settle re-check (RelayTerminationPolicy discipline): if no
    // StreamsRunning/onCallEncryptionChanged observation settles the hold
    // first, re-read the params once the grace window has elapsed and let
    // the settled decision terminate (once, deferred) on a sustained NONE.
    private fun scheduleEncryptionSettle(key: String, call: Call) {
        if (encryptionSettleRunnables.containsKey(key)) return
        val firstMismatchAtMs = encryptionMismatchSinceByKey[key] ?: return
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - firstMismatchAtMs
        val task = Runnable {
            encryptionSettleRunnables.remove(key)
            if (closedFlag || key in endedKeys || calls[key] !== call) return@Runnable
            // Issue #50 (checker): a Forward that arrives ONLY via this
            // settle timer must still fire first-connect — the Connected
            // observation was held, so no StreamsRunning may ever follow.
            val forwarded = emitEncryptionState(key, call, settled = true)
            if (forwarded && connectedKeys.add(key)) {
                val badge = connectedBadge(call)
                log("SIP connected ($badge)")
                listener.onCallConnected(key, badge)
            }
        }
        encryptionSettleRunnables[key] = task
        mainHandler.postDelayed(task, (ENCRYPTION_SETTLE_GRACE_MS - elapsedMs).coerceAtLeast(0L))
    }

    private fun cancelEncryptionHold(key: String) {
        encryptionMismatchSinceByKey.remove(key)
        encryptionSettleRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
        // PR #284 HOLD: also cancel any posted deferred termination, so
        // a Forward settle after posting cannot be hung up by it. The
        // holder token covers a runnable already dequeued by the handler.
        encryptionTerminateRunnables.remove(key)?.let {
            it.cancel()
            mainHandler.removeCallbacks(it)
        }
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

    /**
     * Media item (b): camera/display failures are CallListener callbacks,
     * not CoreListener ones. One stub per tracked call; all other callbacks
     * keep their interface defaults. Events are identity- and tombstone-
     * guarded exactly like the core listener, then forwarded on the same
     * (main) thread as every other engine callback.
     */
    private fun attachCallListener(key: String, call: Call) {
        if (callListeners.containsKey(key)) return
        val callListener = object : CallListenerStub() {
            override fun onCameraNotWorking(call: Call, cameraName: String) {
                if (closedFlag || key in endedKeys || calls[key] !== call) return
                log("Video camera not working")
                listener.onSipCameraNotWorking(key)
            }

            override fun onVideoDisplayErrorOccurred(call: Call, errorCode: Int) {
                if (closedFlag || key in endedKeys || calls[key] !== call) return
                log("Video display error")
                listener.onSipVideoDisplayError(key)
            }
        }
        // Tracked before registering so a synchronous callback is never left
        // with an untracked listener; a failed registration drops it again.
        callListeners[key] = callListener
        if (runCatching { call.addListener(callListener) }.isFailure) {
            callListeners.remove(key)
        }
    }

    private fun detachCallListener(key: String) {
        val callListener = callListeners.remove(key) ?: return
        calls[key]?.let { call -> runCatching { call.removeListener(callListener) } }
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

    /**
     * Issue #55 live gate: the call must still exist in the engine, still be
     * a pinned incoming call, not be in the ended tombstone, and still be in
     * an incoming state. `calls.containsKey` alone is true for a declined
     * call until `Released`, which is exactly the stale window #55 closes.
     */
    override fun isLiveIncomingCall(key: String): Boolean {
        if (closedFlag || key in endedKeys || key !in incomingPins) return false
        val call = calls[key] ?: return false
        val st = runCatching { call.state }.getOrNull() ?: return false
        return st == Call.State.IncomingReceived || st == Call.State.IncomingEarlyMedia
    }

    override fun getCallStats(key: String): SipCallStatsSnapshot? {
        val call = calls[key] ?: return null
        return runCatching {
            val audio = call.audioStats
            val params = call.currentParams
            val videoEnabled = params?.isVideoEnabled == true
            val audioPt = params?.usedAudioPayloadType
            val videoPt = if (videoEnabled) params.usedVideoPayloadType else null
            // Issue #489: the pinned SDK exposes per-stream stats; video is read
            // only while video is negotiated so a stale/empty stream never adds noise.
            val video = if (videoEnabled) runCatching { call.videoStats }.getOrNull() else null
            // Camera facts are Core-level, not part of CallStats (javap 5.4.129:
            // Core.getVideoDevice / Core.getCurrentPreviewVideoDefinition).
            // Each read is isolated: an SDK throw must not discard the whole snapshot.
            val cameraDevice = if (videoEnabled) runCatching { core.videoDevice }.getOrNull() else null
            val previewSize = if (videoEnabled) {
                runCatching { core.currentPreviewVideoDefinition }.getOrNull()
                    ?.let { LinphoneStatsMapping.previewSize(it.width, it.height) }
            } else {
                null
            }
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
                iceState = audio?.iceState?.name ?: "unknown",
                // Issue #489 extensions. Only javap-verified 5.4.129 sources are
                // read; everything the pinned SDK does not expose stays null.
                videoDirection = LinphoneStatsMapping.directionToken(params?.videoDirection?.name),
                bitrateKbps = LinphoneStatsMapping.aggregateBitrateKbps(
                    audioDownloadKbps = audio?.downloadBandwidth,
                    audioUploadKbps = audio?.uploadBandwidth,
                    videoDownloadKbps = video?.downloadBandwidth,
                    videoUploadKbps = video?.uploadBandwidth,
                ),
                packetLoss = LinphoneStatsMapping.cumulativePacketLoss(
                    audio = audio?.rtpCumPacketLoss,
                    video = video?.rtpCumPacketLoss,
                ),
                cameraFacing = LinphoneStatsMapping.cameraFacing(cameraDevice),
                cameraWidth = previewSize?.first,
                cameraHeight = previewSize?.second
            )
        }.getOrNull()
    }

    override fun setMute(muted: Boolean) {
        core.setMicEnabled(!muted)
    }

    override fun canHold(): Boolean = !closedFlag // #57 capability pre-gate.

    override fun setHold(key: String, hold: Boolean): Boolean {
        val call = calls[key] ?: return false
        val result = runCatching { if (hold) call.pause() == 0 else call.resume() == 0 }
        val accepted = result.getOrDefault(false)
        if (!accepted) {
            val err = result.exceptionOrNull()
            log(if (err != null) "Hold failed: ${err.javaClass.simpleName}" else "Hold failed")
        }
        val confirmed = accepted && calls[key] === call
        if (confirmed) {
            // Synchronous local-pause marker on engine acceptance (#58 residual):
            // between pause() == 0 and the core's Paused callback the SDK would
            // still return 0 from sendDtmf while transmitting nothing, so the
            // DTMF guard must see the hold immediately (mirrors Baresip).
            // Resume acceptance deliberately does NOT clear the marker: it
            // clears only at StreamsRunning, which emits the confirmation
            // callback (issue #57 step6 defect — see LinphoneLocalPauseMarker).
            if (hold) localPauseMarker.onHoldAccepted(key) else localPauseMarker.onResumeAccepted(key)
        }
        return confirmed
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
        val added = ArrayList<Call>(resolved.size)
        for (call in resolved) {
            val result = runCatching { core.addToConference(call) == 0 }
            if (!result.getOrDefault(false)) {
                val err = result.exceptionOrNull()
                log(if (err != null) "mergeIntoConference failed: ${err.javaClass.simpleName}" else "mergeIntoConference failed")
                // Issue #59: roll back a partial native merge — calls already
                // added are removed again so the coordinator's "preserved
                // separate" belief matches the engine state.
                for (addedCall in added) {
                    runCatching { core.removeFromConference(addedCall) }
                }
                return false
            }
            added += call
        }
        return true
    }

    /**
     * Issue #59: conference mixing via [mergeIntoConference] is unverified
     * on device (local mixing vs conference-server semantics, who hears
     * whom). Until a three-endpoint device spike proves it, this engine
     * reports no conference capability and the merge UI stays unavailable
     * rather than offering a merge that may silently not mix audio.
     */
    override fun canConference(): Boolean = false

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

    override fun sendDtmf(key: String, digit: Char): Boolean {
        val call = calls[key] ?: run {
            listener.onSipLog("DTMF refused: unknown call")
            return false
        }
        // Normalize/validate via shared policy before any SDK call. Do not discard
        // send failures: a non-zero/exceptional SDK result is reported as false.
        // Issue #58 step 3: while Paused, the SDK returns 0 yet transmits
        // nothing, so a locally held call is refused (one digit-free log
        // line, not sent) before the SDK call via sendDtmfOnce's guard.
        // Remote hold is refused too (#58 residual, parity with Baresip
        // which conflates remote hold into its held flag).
        return listener.sendDtmfOnce(
            digit,
            held = localPauseMarker.isLocallyPaused(key) || key in remoteHeldKeys
        ) { call.sendDtmf(it) == 0 }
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
                    if (!closedFlag && key !in endedKeys && calls[key] === call && core.currentCall?.let(::keyOf) == key) {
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
            log(SipAudioDevicePolicy.describe(route = route, outputType = fallback?.type?.let(::toAudioDeviceKind), inputType = selection.input?.type?.let(::toAudioDeviceKind), inputMatchesRoute = selection.inputMatchesRoute, outputPresent = selection.output != null))
            // BT-SCO silent-call guard: release a stuck Bluetooth comm
            // device BEFORE applying the fallback, then tell the SDK the
            // Android route changed so mic/player restart on the fallback.
            // Keyed on the APPLIED fallback device, not the requested
            // route: a Bluetooth request that fell back to a non-Bluetooth
            // default output must release too (checker note on #576).
            val appliedRoute =
                if (fallback != null && toAudioDeviceKind(fallback.type) == AudioDeviceKind.BLUETOOTH) {
                    AudioRoute.BLUETOOTH
                } else {
                    AudioRoute.EARPIECE
                }
            val btRelease = releaseBluetoothCommDeviceIfNeeded(appliedRoute)
            if (fallback != null) {
                if (call != null) {
                    call.outputAudioDevice = fallback
                } else {
                    core.outputAudioDevice = fallback
                }
            }
            if (btRelease == BtCommRelease.RELEASED) runCatching { core.audioRouteChanged() }
            publishAudioRouteReport(
                key ?: call?.let(::keyOf), route, selection,
                commDeviceStillBluetooth = btRelease == BtCommRelease.STUCK
            )
            return
        }
        // BT-SCO silent-call guard (see fallback branch): a non-Bluetooth
        // route must not leave Android's comm device on a dead BT SCO.
        val btRelease = releaseBluetoothCommDeviceIfNeeded(route)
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
        log(SipAudioDevicePolicy.describe(route = route, outputType = toAudioDeviceKind(output.type), inputType = input?.type?.let(::toAudioDeviceKind), inputMatchesRoute = selection.inputMatchesRoute, outputPresent = selection.output != null))
        if (btRelease == BtCommRelease.RELEASED) runCatching { core.audioRouteChanged() }
        publishAudioRouteReport(
            key ?: call?.let(::keyOf), route, selection,
            commDeviceStillBluetooth = btRelease == BtCommRelease.STUCK
        )
    }

    /** True when Android's communication device is a Bluetooth SCO/BLE headset. */
    private fun bluetoothCommDeviceActive(): Boolean = runCatching {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else {
            @Suppress("DEPRECATION") am.isBluetoothScoOn
        }
    }.getOrDefault(false)

    private enum class BtCommRelease { NOT_NEEDED, RELEASED, STUCK }

    /**
     * BT-SCO silent-call guard: when the requested route is not Bluetooth
     * but Android's communication device still is (a paired device refused
     * SCO, so the SDK fell back while comm routing stayed on the dead
     * link), release it so capture/playback restart on the real device.
     * NOT_NEEDED: comm device was not Bluetooth (no SDK notification
     * owed). RELEASED: released and verified non-Bluetooth. STUCK: still
     * Bluetooth afterwards (caller reports the route unavailable).
     */
    private fun releaseBluetoothCommDeviceIfNeeded(route: AudioRoute): BtCommRelease {
        if (!SipAudioDevicePolicy.shouldReleaseBluetoothCommDevice(
                route, bluetoothCommDeviceActive()
            )
        ) return BtCommRelease.NOT_NEEDED
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return BtCommRelease.STUCK
        val released = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // android.jar (API 36) annotates the parameter @NonNull even
                // though the runtime contract is "null resets to default" —
                // invoke reflectively so this compiles across stub versions.
                val m = AudioManager::class.java.getMethod(
                    "setCommunicationDevice", AudioDeviceInfo::class.java
                )
                (m.invoke(am, null) as? Boolean) ?: false
            } else {
                @Suppress("DEPRECATION") am.stopBluetoothSco()
                true
            }
        }.getOrDefault(false)
        log("bluetooth comm device release requested: released=$released")
        return if (bluetoothCommDeviceActive()) BtCommRelease.STUCK else BtCommRelease.RELEASED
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
        selection: SipAudioDevicePolicy.Selection<AudioDevice>,
        commDeviceStillBluetooth: Boolean = false
    ) {
        if (callKey == null) return
        // #56/#178 residual: never publish for a call that ended or was
        // replaced during device selection (mirrors the Baresip publish
        // guards); a stale confirmed route must not resurrect.
        if (callKey in endedKeys || calls[callKey] == null) return
        val classes = SipAudioDevicePolicy.effectiveRouteClasses(
            SipAudioDevicePolicy.routeClasses(route, selection) { toAudioDeviceKind(it.type) },
            commDeviceStillBluetooth
        )
        if (commDeviceStillBluetooth) {
            log("audio route reported unavailable: bluetooth comm device still active")
        }
        listener.onAudioRouteReported(callKey, classes.requested, classes.playback, classes.capture)
    }

    private fun selectAudioDevices(route: AudioRoute, currentOutputId: String?) = SipAudioDevicePolicy.select(
        route = route,
        // The short list can omit the record-only half of a headset.
        devices = core.extendedAudioDevices.toList(),
        typeOf = { toAudioDeviceKind(it.type) },
        canPlay = { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) },
        canRecord = { it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) },
        idOf = { it.id },
        headsetKey = { it.driverName to it.deviceName },
        currentOutputId = currentOutputId
    )

    override fun availableRoutes(): Set<AudioRoute> {
        val types = core.extendedAudioDevices
            .filter { it.hasCapability(AudioDevice.Capabilities.CapabilityPlay) }
            .map { toAudioDeviceKind(it.type) }.toSet()
        return AudioRoute.entries.filter { route -> typesOf(route).any { it in types } }
            .toSet()
            .ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
    }

    // #178 F12: capture availability is record-capability based, mirroring
    // availableRoutes() on the capture domain via SipAudioDevicePolicy.inputTypes.
    override fun availableCaptureRoutes(): Set<AudioRoute> {
        val types = core.extendedAudioDevices
            .filter { it.hasCapability(AudioDevice.Capabilities.CapabilityRecord) }
            .map { toAudioDeviceKind(it.type) }.toSet()
        return AudioRoute.entries
            .filter { route -> SipAudioDevicePolicy.inputTypes(route).any { it in types } }
            .toSet()
            .ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
    }

    override fun currentRoute(key: String?): AudioRoute? {
        // #178 residual F7: an explicit unknown key must not fall back to the
        // global current call (mirrors Baresip unknown-call refusal); only a
        // null key means "the current call".
        if (key != null && calls[key] == null) return null
        val call = key?.let { calls[it] } ?: core.currentCall ?: return null
        val type = toAudioDeviceKind(call.outputAudioDevice?.type ?: return null)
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
                attachCallListener(key, call)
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
                    val candidates = if (resolved is IncomingAccountBinder.Result.Ambiguous) {
                        resolved.candidates
                    } else {
                        0
                    }
                    log("Incoming SIP rejected: $tier local account (candidates=$candidates)")
                    // #49: make the refusal visible (coordinator logs + history);
                    // no account was chosen and no default substituted.
                    listener.onIncomingRejected(key, number, name, tier, candidates)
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
                    socksTurnBindings[accountId]?.let { binding ->
                        callSocksTurnBindingByKey[key] = accountId to binding
                    }
                    if (MediaRelayGuard.requiredRelay(meta.mediaRelayPolicy) && accountId !in socksTurnBindings) {
                        relayRequiredByKey.add(key)
                    }
                }
                val hasVideo = call.remoteParams?.isVideoEnabled == true
                log("<- ${if (hasVideo) "VIDEO " else ""}INVITE received")
                // #49: pin the displayed identity/policy from the same meta
                // read as the enforcement pins above. accountMeta only holds
                // enabled, synced accounts, so enabledAtPin is true here.
                val snapshot = accountMeta[accountId]?.let { meta ->
                    IncomingAccountSnapshot(
                        lineLabel = meta.effectiveLabel,
                        transportLabel = meta.transport.label,
                        mediaEncryption = pinnedEncryption,
                        enabledAtPin = true,
                    )
                }
                listener.onIncomingCall(
                    key, accountId, number, name,
                    hasVideoOffer = hasVideo,
                    hasDisplayName = displayName.isNotBlank(),
                    accountSnapshot = snapshot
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
                // Issue #50: connected state is distinct from confirmed
                // protection. The encryption verdict runs FIRST; only a
                // Forward may publish first-connect or confirm a resume.
                // On Hold the once-token (connectedKeys) is not burned — a
                // later settled Forward fires the connect. On Terminate a
                // deferred hangup is already posted; nothing is published.
                // Connected is pre-settlement (params may lag);
                // StreamsRunning is the settled observation.
                val forwarded = emitEncryptionState(
                    key, call, settled = state == Call.State.StreamsRunning
                )
                if (forwarded) {
                    if (connectedKeys.add(key)) {
                        val badge = connectedBadge(call)
                        log("SIP connected ($badge)")
                        listener.onCallConnected(key, badge)
                    } else {
                        if (remoteHeldKeys.remove(key)) listener.onRemoteHoldChanged(key, false)
                        if (localPauseMarker.onStreamsRunning(key)) listener.onSipLocalHoldChanged(key, false)
                    }
                }
                emitVideoState(key, call, incomingVideoOffer = false)
                // Issue #532: settled StreamsRunning is the verdict on a
                // pending video-upgrade re-INVITE. Video params on = the
                // upgrade landed; off = rejected (488 class) — surface it
                // instead of the old silent no-op. Audio call unaffected.
                if (state == Call.State.StreamsRunning && pendingVideoUpgradeKeys.remove(key)) {
                    val videoOn = call.currentParams?.isVideoEnabled == true
                    if (!videoOn) {
                        val reason = endReasonText(call, "video upgrade rejected")
                        log("Video upgrade rejected")
                        listener.onSipVideoUpgradeRejected(key, reason)
                    }
                }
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
                    // Issue #50: a renegotiation is a fresh encryption
                    // observation; a downgrade here terminates (deferred)
                    // instead of waiting for a later StreamsRunning.
                    emitEncryptionState(key, call, settled = true)
                    emitVideoState(key, call, incomingVideoOffer = false)
                }
            }

            Call.State.Paused -> {
                // Local pause confirmed by the core. Remote pause is a
                // different state (PausedByRemote) and stays remote-only.
                val key = keyOf(call) ?: return
                localPauseMarker.onPausedConfirmed(key)
                listener.onSipLocalHoldChanged(key, true)
            }

            Call.State.PausedByRemote -> {
                val key = keyOf(call) ?: return
                remoteHeldKeys.add(key)
                listener.onRemoteHoldChanged(key, true)
            }

            Call.State.End, Call.State.Error -> {
                val key = keyOf(call) ?: return
                val reason = endReasonText(call, message)
                // Issue #532: an Error resolving a pending video upgrade is
                // reported as an upgrade rejection too (reason surfacing);
                // the pre-existing end handling below is unchanged.
                if (pendingVideoUpgradeKeys.remove(key) && key in connectedKeys) {
                    listener.onSipVideoUpgradeRejected(key, reason)
                }
                finishCall(key, reason)
            }

            Call.State.Released -> {
                storedKeyOf(call)?.let { key ->
                    // #532: a bare Released used to collapse to the generic
                    // message and lose the final response. errorInfo is
                    // still on the call here, so keep the code+phrase.
                    if (!endedKeys.contains(key)) finishCall(key, endReasonText(call, message))
                    calls.remove(key)
                    endedKeys.remove(key)
                }
            }

            else -> Unit
        }
    }

    /**
     * Issue #532: terminal reason text for [call]. liblinphone's
     * `Call.errorInfo` carries the SIP final response (protocol code +
     * phrase) on End/Error and is still populated on a bare Released, so
     * both paths keep the code instead of collapsing to [fallback].
     * Availability is honest: ErrorInfo exposes no SIP `Server` header, so
     * the server stays absent app-side.
     */
    private fun endReasonText(call: Call, fallback: String): String {
        val info = runCatching { call.errorInfo }.getOrNull()
        return callEndReasonText(info?.protocolCode ?: 0, info?.phrase.orEmpty(), fallback)
    }

    private fun finishCall(key: String, reason: String) {
        cancelEncryptionHold(key)
        cancelBluetoothRetry(key)
        if (!endedKeys.add(key)) return
        detachCallListener(key)
        callSocksTurnBindingByKey.remove(key)
        requiredByKey.remove(key)
        relayRequiredByKey.remove(key)
        relayFirstNonRelayAtMsByKey.remove(key)
        connectedKeys.remove(key)
        pendingVideoUpgradeKeys.remove(key) // #532
        remoteHeldKeys.remove(key)
        localPauseMarker.onCallEnded(key)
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

    private fun typesOf(route: AudioRoute): Set<AudioDeviceKind> = SipAudioDevicePolicy.outputTypes(route)

    /**
     * Maps Linphone SDK device types to policy kinds. Total over [AudioDevice.Type] via
     * the final else -> UNKNOWN so unknown/future SDK types are refused (same as today).
     * Only types referenced by existing policy behavior are mapped explicitly.
     */
    private fun toAudioDeviceKind(type: AudioDevice.Type): AudioDeviceKind = when (type) {
        AudioDevice.Type.Earpiece -> AudioDeviceKind.EARPIECE
        AudioDevice.Type.Speaker -> AudioDeviceKind.SPEAKER
        AudioDevice.Type.Bluetooth -> AudioDeviceKind.BLUETOOTH
        AudioDevice.Type.Headset -> AudioDeviceKind.WIRED_HEADSET
        AudioDevice.Type.Headphones -> AudioDeviceKind.WIRED_HEADPHONES
        AudioDevice.Type.Microphone -> AudioDeviceKind.MICROPHONE
        else -> AudioDeviceKind.UNKNOWN
    }

    /**
     * Maps policy kinds to Linphone SDK device types. Total over [AudioDeviceKind];
     * UNKNOWN (and kinds with no dedicated SDK type in this codebase) return null,
     * which matches no device and preserves the existing refusal behavior.
     */
    private fun toAudioDeviceType(kind: AudioDeviceKind): AudioDevice.Type? = when (kind) {
        AudioDeviceKind.EARPIECE -> AudioDevice.Type.Earpiece
        AudioDeviceKind.SPEAKER -> AudioDevice.Type.Speaker
        AudioDeviceKind.BLUETOOTH -> AudioDevice.Type.Bluetooth
        AudioDeviceKind.WIRED_HEADSET -> AudioDevice.Type.Headset
        AudioDeviceKind.WIRED_HEADPHONES -> AudioDevice.Type.Headphones
        AudioDeviceKind.MICROPHONE -> AudioDevice.Type.Microphone
        AudioDeviceKind.BLUETOOTH_A2DP -> null
        AudioDeviceKind.BLUETOOTH_SCO -> null
        AudioDeviceKind.USB -> null
        AudioDeviceKind.UNKNOWN -> null
    }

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
        private const val ENCRYPTION_SETTLE_GRACE_MS = 3_000L
        private const val MAX_AUTO_RECOVERY_ATTEMPTS = 5
        private val RECOVERY_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L)
    }
}

/**
 * Linphone identity URI from the descriptor (issue #51): the logical
 * identity host only — scheme prefix and embedded port from the stored
 * domain are dropped, IPv6 literals are bracketed. Pure so the rendering
 * is table-testable without a liblinphone Core.
 */
internal fun linphoneIdentityUri(user: String, spec: SignalingRoute.Spec): String =
    "sip:$user@${spec.identityHostBracketed}"

/**
 * Issue #532: terminal reason text from liblinphone's final response pieces.
 * Keeps the existing "SIP <code> <phrase>" rendering and falls back to the
 * core's plain message when no code/phrase is available (e.g. a normal
 * remote hangup). Pure so the mapping is table-testable without a Core.
 * The SIP `Server` header is not part of ErrorInfo and cannot be added here.
 */
internal fun callEndReasonText(code: Int, phrase: String, message: String): String =
    buildString {
        if (code > 0) append("SIP $code ")
        append(phrase.ifBlank { message })
    }.trim()

/**
 * Issue #365: registration-failure detail published in AccountStatus. Keeps
 * the existing "SIP <code> <phrase>" rendering and appends the remedy only
 * when a direct account (no relay active, none requested) fails with io/503
 * while the embedded Tailscale node is RUNNING. Pure so the mapping is
 * table-testable without a liblinphone Core.
 */
internal fun registrationFailureDetail(
    code: Int,
    phrase: String,
    message: String,
    relayActive: Boolean,
    relayRequested: Boolean,
    embeddedTailscaleRunning: Boolean,
    stickyCode: Int = 0
): String {
    // Issue #492 follow-up: a refresh that carries no SIP code still shows the
    // sticky failure instead of the generic text. stickyCode = 0 keeps every
    // other caller's rendering unchanged.
    val sticky = code == 0 && stickyCode >= 400
    val effectiveCode = if (sticky) stickyCode else code
    val base = buildString {
        if (effectiveCode > 0) append("SIP $effectiveCode ")
        append(
            (if (sticky) "" else phrase)
                .ifBlank { message }
                .ifBlank { if (sticky) "" else "Registration failed" }
        )
    }.trim()
    val ioLike = effectiveCode == 503 || "$phrase $message".lowercase().contains("io error")
    return if (ioLike && !relayActive && !relayRequested && embeddedTailscaleRunning) {
        "$base (Enable Route via built-in Tailscale for this account)"
    } else {
        base
    }
}

/**
 * Issue #492: per-account registration evidence. [registered] is historical
 * (set by a successful Ok and kept through later failures so a healthy
 * background refresh can stay online); [lastErrorCode] is the last SIP
 * failure since that success and gates `Refreshing` until a real success
 * resets it. [failedSinceOk] is sticky for ANY Failed callback since the last
 * Ok - a transport failure or captive portal can report Failed with no SIP
 * code (code 0), which must still block `Refreshing` from re-affirming
 * REGISTERED. Pure, table-testable.
 */
internal data class RegistrationEvidence(
    val registered: Boolean = false,
    val lastErrorCode: Int = 0,
    val failedSinceOk: Boolean = false,
) {
    /** Evidence after one liblinphone callback; never clears a failure without an Ok. */
    fun after(stateName: String, code: Int): RegistrationEvidence = when (stateName) {
        "Ok" -> RegistrationEvidence(registered = true)
        "Failed" -> copy(
            failedSinceOk = true,
            lastErrorCode = if (code >= 400) code else lastErrorCode,
        )
        // A failed refresh carries the same error as a Failed callback.
        "Refreshing" -> copy(lastErrorCode = if (code >= 400) code else lastErrorCode)
        // Explicit teardown: the next Refreshing must not reuse old success.
        "Cleared", "None" -> RegistrationEvidence()
        else -> this
    }
}

/**
 * Issue #492: registration state for a Linphone `Refreshing` callback.
 * Refreshing only proves a re-registration attempt is running. An
 * account stays REGISTERED through a background refresh only when it
 * has previously reached Ok AND neither this callback nor the last
 * failure carries an error (code < 400) AND no Failed callback happened
 * since that Ok; a failed refresh is ERROR, a first-ever refresh is still
 * REGISTERING - never a false REGISTERED. Pure, table-testable.
 */
internal fun refreshingRegistrationState(
    code: Int,
    previouslyRegistered: Boolean,
    lastErrorCode: Int = 0,
    failedSinceOk: Boolean = false,
): RegistrationState = when {
    code >= 400 || lastErrorCode >= 400 || failedSinceOk -> RegistrationState.ERROR
    previouslyRegistered -> RegistrationState.REGISTERED
    else -> RegistrationState.REGISTERING
}

/** Fail-closed token gate decision (#509 HOLD). Pure, table-testable. */
internal enum class RelayTokenGate { NotRelay, TokenPresent, MissingToken }

internal fun relayTokenGate(
    relayPort: Int?,
    token: String?,
    providerWired: Boolean,
): RelayTokenGate = when {
    relayPort == null || relayPort <= 0 -> RelayTokenGate.NotRelay
    !providerWired -> RelayTokenGate.NotRelay
    token.isNullOrBlank() -> RelayTokenGate.MissingToken
    else -> RelayTokenGate.TokenPresent
}

/**
 * Issue #491: Contact URI params for an account registration. Relay
 * accounts append the bridge auth token as `xev=<token>` (the bridge
 * checks the first frame on the loopback connection and strips the
 * param before egress). Pure so the join is table-testable.
 */
internal fun relayContactUriParams(pushParams: String, relayToken: String?): String {
    val token = relayToken?.trim().orEmpty()
    if (token.isEmpty()) return pushParams
    return if (pushParams.isEmpty()) "xev=$token" else "$pushParams;xev=$token"
}

// Compare fields separately because a delimiter can occur in account values.
// Host/port elements come from the resolved descriptor (issue #51) so
// equivalent spellings (scheme prefix, embedded vs field port) compare
// equal and only real route changes force re-registration. The raw
// fallback keeps unparseable stored values (never reachable here in
// production: syncAccounts gates on the descriptor first) comparable.
internal fun SipAccount.linphoneRegistrationFields(
    embeddedRelayPort: Int?,
    contactUriParams: String
): List<Any> {
    val spec = SignalingRoute.resolve(this) as? SignalingRoute.Spec
    return listOf(
    cleanUser, authUsername.trim(), password,
    spec?.identityHost ?: domain.trim(),
    spec?.routePort ?: port,
    spec?.routeHostBare ?: outboundProxy.trim(),
    signalingProxyType, signalingProxyHost.trim(),
    signalingProxyPort ?: 0, signalingProxyUsername.trim(), signalingProxyPassword,
    signalingProxyAuthRequired, signalingProxyTls, transport, displayName, registerExpirySec,
    useEmbeddedTailscale, mediaEncryption, mediaEncryptionMandatory, mediaRelayPolicy,
    turnRelayHost.trim(), turnRelayPort ?: 0, turnRelayUsername.trim(), turnRelayPassword,
    turnRelayRealm.trim(), turnRelayTransport,
    embeddedRelayPort ?: 0, contactUriParams,
    // Caller ID name feeds the From display name (issue #516); a name-only edit
    // must rebuild the account identity. Compare the sanitized value so whitespace/
    // non-ASCII-only edits that normalize to the same result don't churn registration.
    sanitizeCallerIdName(callerIdName)
    )
}
