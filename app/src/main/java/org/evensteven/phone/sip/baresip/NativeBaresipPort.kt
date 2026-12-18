package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType

/**
 * Bridge between [NativeBaresipPort] and a concrete libbaresip build.
 *
 * The production implementation is [JniBaresipBridge]; its `external`
 * functions are the JNI entry points a pinned libbaresip build must export
 * (symbols are named after this file's class, per the JNI mangling rules).
 * JVM tests inject a fake bridge instead, so no native library is needed to
 * prove this adapter's lifecycle, capability and error behaviour.
 *
 * Return contract: `0` means success; any other value is a native error
 * code that the port surfaces verbatim (code only, never native message
 * text) as [BaresipNativePort.Result.Error]. Implementations must never
 * log account credentials.
 */
internal interface BaresipNativeBridge {

    /** Exact revision string of the loaded build, or null when it cannot say. */
    fun nativeRevision(): String?

    /** Capability bitmask of the loaded build; see [NativeBaresipPort] CAP_* bits. */
    fun nativeCapabilitiesMask(): Int

    fun nativeInitialize(userAgent: String, dataDir: String?): Int

    fun nativeAddAccount(account: BaresipNativePort.Account): Int

    fun nativeUpdateAccount(account: BaresipNativePort.Account): Int

    /** Must deregister the account natively before removing it. */
    fun nativeRemoveAccount(accountId: String): Int

    fun nativeRegister(accountId: String, refresh: Boolean, attemptId: Long): Int

    fun nativeShutdown()

    /**
     * Receive native events (registration state changes carry the
     * [attemptId] captured at register time). Default: no event source,
     * which is the case until a pinned build's callback shim is wired.
     */
    fun attachEventListener(listener: (BaresipNativePort.Event) -> Unit) {}
}

/**
 * JNI bridge to a pinned libbaresip build (issue #43).
 *
 * No pinned build is vendored in this tree yet, and none is added to the
 * base payload here: the library named [LIBRARY_NAME] is loaded lazily and
 * only when this port initializes, and every operation fails closed with an
 * explicit error while the library (or its JNI entry points) is absent.
 * The `external` functions below declare the exact symbols a future
 * VM132-built, attributed libbaresip shim must export; until such a build
 * is staged behind this adapter, calling them raises
 * [UnsatisfiedLinkError], which this class converts to the same explicit
 * errors instead of crashing.
 */
internal class JniBaresipBridge : BaresipNativeBridge {

    override fun nativeRevision(): String? = try {
        nativeRevisionString()?.trim()?.ifBlank { null }
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    override fun nativeCapabilitiesMask(): Int = try {
        nativeCapabilities()
    } catch (_: UnsatisfiedLinkError) {
        0
    }

    override fun nativeInitialize(userAgent: String, dataDir: String?): Int =
        nativeInit(userAgent, dataDir)

    override fun nativeAddAccount(account: BaresipNativePort.Account): Int =
        nativeAddAccount(
            account.id, account.uri, account.authUser, account.password,
            account.transport.name, account.mediaEncryption.name,
            account.outboundProxy, account.registerExpirySec,
            account.keepAliveIntervalSec, account.port,
        )

    override fun nativeUpdateAccount(account: BaresipNativePort.Account): Int =
        nativeUpdateAccount(
            account.id, account.uri, account.authUser, account.password,
            account.transport.name, account.mediaEncryption.name,
            account.outboundProxy, account.registerExpirySec,
            account.keepAliveIntervalSec, account.port,
        )

    override fun nativeRemoveAccount(accountId: String): Int = nativeRemoveAccountOp(accountId)

    override fun nativeRegister(accountId: String, refresh: Boolean, attemptId: Long): Int =
        nativeRegisterOp(accountId, refresh, attemptId)

    override fun nativeShutdown() {
        try {
            nativeShutdownOp()
        } catch (_: UnsatisfiedLinkError) {
            // Nothing native was ever initialized through this bridge.
        }
    }

    private external fun nativeRevisionString(): String?
    private external fun nativeCapabilities(): Int
    private external fun nativeInit(userAgent: String, dataDir: String?): Int
    private external fun nativeAddAccount(
        id: String, uri: String, authUser: String, password: String,
        transport: String, mediaEncryption: String, outboundProxy: String?,
        registerExpirySec: Int, keepAliveIntervalSec: Int, port: Int,
    ): Int
    private external fun nativeUpdateAccount(
        id: String, uri: String, authUser: String, password: String,
        transport: String, mediaEncryption: String, outboundProxy: String?,
        registerExpirySec: Int, keepAliveIntervalSec: Int, port: Int,
    ): Int
    private external fun nativeRemoveAccountOp(accountId: String): Int
    private external fun nativeRegisterOp(accountId: String, refresh: Boolean, attemptId: Long): Int
    private external fun nativeShutdownOp()
}

/**
 * Concrete [BaresipNativePort] over a lazily loaded libbaresip build.
 *
 * Honest scope (issue #43): initialization and the account
 * create/update/register/remove lifecycle are implemented against
 * [BaresipNativeBridge]; capabilities and the native revision are reported
 * from the loaded implementation only; unsupported account settings are
 * rejected before any bridge (network) call; and every operation this
 * adapter does not yet implement returns an explicit
 * [BaresipNativePort.Result.Unsupported] or [BaresipNativePort.Result.Error]
 * — never a silent no-op success. Call/media operations remain
 * unimplemented until a pinned build is staged (see FINDINGS.md).
 *
 * Loading is guarded: a missing library yields
 * [Result.Error] with [ERROR_LIBRARY_UNAVAILABLE] from [initialize] and
 * from every account operation, with all-false capabilities and a null
 * revision, and never crashes the caller. A failed [initialize] may be
 * retried (repeated startup): each call re-attempts the load.
 */
class NativeBaresipPort internal constructor(
    private val libraryLoader: (String) -> Unit,
    private val bridgeFactory: () -> BaresipNativeBridge,
) : BaresipNativePort {

    /** Production constructor: lazily loads `libbaresip` behind the JNI bridge. */
    constructor() : this({ System.loadLibrary(it) }, { JniBaresipBridge() })

    companion object {
        /** Native library name, loaded lazily behind this adapter only. */
        const val LIBRARY_NAME = "baresip"

        /** Upstream source a pinned build must be attributed to. */
        const val SOURCE_REPOSITORY = "https://github.com/baresip/baresip"

        /**
         * Exact pinned upstream revision of the vendored build. Null today:
         * no pinned build is staged in this tree yet, so nothing may claim
         * a revision until a VM132 build pins one here.
         */
        val PINNED_REVISION: String? = null

        const val ERROR_LIBRARY_UNAVAILABLE = -4301
        const val ERROR_NOT_INITIALIZED = -4302
        const val ERROR_UNSUPPORTED_SETTING = -4303
        const val ERROR_UNKNOWN_ACCOUNT = -4304
        const val ERROR_NATIVE_LINK_MISSING = -4305

        // Capability bits returned by BaresipNativeBridge.nativeCapabilitiesMask().
        const val CAP_TLS = 1 shl 0
        const val CAP_SRTP = 1 shl 1
        const val CAP_DTLS = 1 shl 2
        const val CAP_ZRTP = 1 shl 3
        const val CAP_VIDEO = 1 shl 4
        const val CAP_MESSAGING = 1 shl 5
        const val CAP_CALL_STATS = 1 shl 6
        const val CAP_ZRTP_SAS = 1 shl 7
        const val CAP_AUDIO = 1 shl 8
        const val CAP_HOLD = 1 shl 9
        const val CAP_DTMF = 1 shl 10
        const val CAP_AUDIO_ROUTE = 1 shl 11
        const val CAP_RECORDING = 1 shl 12
        const val CAP_CONF = 1 shl 13
        const val CAP_TURN_RELAY = 1 shl 14
    }

    private var bridge: BaresipNativeBridge? = null
    private var libraryLoaded = false
    private var initialized = false
    private val accountIds = mutableSetOf<String>()
    private var eventListener: ((BaresipNativePort.Event) -> Unit)? = null

    /** Exact native revision reported by the loaded build, else null. */
    fun loadedNativeRevision(): String? =
        if (libraryLoaded) bridge?.nativeRevision() else null

    override fun capabilities(): BaresipNativePort.Capabilities {
        if (!libraryLoaded) return BaresipNativePort.Capabilities()
        val mask = bridge?.nativeCapabilitiesMask() ?: return BaresipNativePort.Capabilities()
        return BaresipNativePort.Capabilities(
            tls = mask and CAP_TLS != 0,
            srtp = mask and CAP_SRTP != 0,
            dtls = mask and CAP_DTLS != 0,
            zrtp = mask and CAP_ZRTP != 0,
            video = mask and CAP_VIDEO != 0,
            messaging = mask and CAP_MESSAGING != 0,
            callStats = mask and CAP_CALL_STATS != 0,
            zrtpSas = mask and CAP_ZRTP_SAS != 0,
            audio = mask and CAP_AUDIO != 0,
            hold = mask and CAP_HOLD != 0,
            dtmf = mask and CAP_DTMF != 0,
            audioRoute = mask and CAP_AUDIO_ROUTE != 0,
            recording = mask and CAP_RECORDING != 0,
            conf = mask and CAP_CONF != 0,
            turnRelay = mask and CAP_TURN_RELAY != 0,
        )
    }

    override fun initialize(config: BaresipNativePort.Config): BaresipNativePort.Result {
        if (initialized) return BaresipNativePort.Result.Ok()
        if (!libraryLoaded) {
            val candidate = bridgeFactory()
            try {
                libraryLoader(LIBRARY_NAME)
            } catch (_: UnsatisfiedLinkError) {
                return BaresipNativePort.Result.Error(
                    ERROR_LIBRARY_UNAVAILABLE, "baresip native library unavailable",
                )
            } catch (_: SecurityException) {
                return BaresipNativePort.Result.Error(
                    ERROR_LIBRARY_UNAVAILABLE, "baresip native library unavailable",
                )
            }
            bridge = candidate
            libraryLoaded = true
            eventListener?.let { candidate.attachEventListener(it) }
        }
        val active = bridge ?: return BaresipNativePort.Result.Error(
            ERROR_LIBRARY_UNAVAILABLE, "baresip native library unavailable",
        )
        val code = try {
            active.nativeInitialize(config.userAgent, config.dataDir)
        } catch (_: UnsatisfiedLinkError) {
            return BaresipNativePort.Result.Error(
                ERROR_NATIVE_LINK_MISSING, "baresip native entry points unavailable",
            )
        }
        if (code != 0) {
            return BaresipNativePort.Result.Error(code, "baresip initialization failed")
        }
        initialized = true
        return BaresipNativePort.Result.Ok()
    }

    override fun shutdown() {
        if (initialized) {
            try {
                bridge?.nativeShutdown()
            } catch (_: UnsatisfiedLinkError) {
                // Fail closed: local state is cleared either way.
            }
        }
        initialized = false
        accountIds.clear()
        // The library stays loaded (a process cannot unload it); a later
        // initialize() re-runs native initialization on the same bridge.
    }

    override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
        eventListener = listener
        if (libraryLoaded) bridge?.attachEventListener(listener)
    }

    // ---- account lifecycle ----

    override fun addAccount(account: BaresipNativePort.Account): BaresipNativePort.Result {
        preflightAccount(account)?.let { return it }
        val active = bridge ?: return notInitialized()
        val code = callNative { active.nativeAddAccount(account) } ?: return linkMissing()
        if (code != 0) return BaresipNativePort.Result.Error(code, "addAccount failed")
        accountIds += account.id
        return BaresipNativePort.Result.Ok()
    }

    override fun updateAccount(account: BaresipNativePort.Account): BaresipNativePort.Result {
        preflightAccount(account)?.let { return it }
        if (account.id !in accountIds) return unknownAccount()
        val active = bridge ?: return notInitialized()
        val code = callNative { active.nativeUpdateAccount(account) } ?: return linkMissing()
        if (code != 0) return BaresipNativePort.Result.Error(code, "updateAccount failed")
        return BaresipNativePort.Result.Ok()
    }

    override fun removeAccount(accountId: String): BaresipNativePort.Result {
        if (!initialized) return notInitialized()
        if (accountId !in accountIds) return unknownAccount()
        val active = bridge ?: return notInitialized()
        val code = callNative { active.nativeRemoveAccount(accountId) } ?: return linkMissing()
        if (code != 0) return BaresipNativePort.Result.Error(code, "removeAccount failed")
        accountIds -= accountId
        return BaresipNativePort.Result.Ok()
    }

    override fun register(
        accountId: String, refresh: Boolean, attemptId: Long,
    ): BaresipNativePort.Result {
        if (!initialized) return notInitialized()
        if (accountId !in accountIds) return unknownAccount()
        val active = bridge ?: return notInitialized()
        val code = callNative { active.nativeRegister(accountId, refresh, attemptId) }
            ?: return linkMissing()
        if (code != 0) return BaresipNativePort.Result.Error(code, "register failed")
        return BaresipNativePort.Result.Ok()
    }

    private fun preflightAccount(
        account: BaresipNativePort.Account,
    ): BaresipNativePort.Result.Error? {
        if (!initialized) return notInitialized()
        val caps = capabilities()
        fun unsupported(message: String) =
            BaresipNativePort.Result.Error(ERROR_UNSUPPORTED_SETTING, message)
        if (account.mediaEncryptionMandatory &&
            account.mediaEncryption == SipMediaEncryption.NONE
        ) return unsupported("mandatory encryption requires a media encryption mode")
        if (account.mediaEncryptionMandatory && account.transport != SipTransport.TLS) {
            return unsupported("mandatory encryption requires TLS signalling")
        }
        val encryptionSupported = when (account.mediaEncryption) {
            SipMediaEncryption.NONE -> true
            SipMediaEncryption.SRTP -> caps.srtp
            SipMediaEncryption.DTLS -> caps.dtls
            SipMediaEncryption.ZRTP -> caps.zrtp
        }
        if (!encryptionSupported) {
            return unsupported("baresip build does not support the requested media encryption")
        }
        if (account.transport == SipTransport.TLS && !caps.tls) {
            return unsupported("baresip build has no TLS; refusing plaintext fallback")
        }
        if (account.requiresRelay || account.useEmbeddedTailscale) {
            return unsupported("embedded relay is unavailable in this baresip build")
        }
        if (account.signalingProxyType != SignalingProxyType.NONE) {
            return unsupported("signaling proxy is unavailable in this baresip build")
        }
        if (account.mediaRelayPolicy == MediaRelayPolicy.RELAY_ONLY && !caps.turnRelay) {
            return unsupported("baresip build cannot restrict media to a relay")
        }
        return null
    }

    private fun callNative(op: () -> Int): Int? = try {
        op()
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    private fun notInitialized() = BaresipNativePort.Result.Error(
        ERROR_NOT_INITIALIZED, "baresip port not initialized",
    )

    private fun linkMissing() = BaresipNativePort.Result.Error(
        ERROR_NATIVE_LINK_MISSING, "baresip native entry points unavailable",
    )

    private fun unknownAccount() = BaresipNativePort.Result.Error(
        ERROR_UNKNOWN_ACCOUNT, "unknown baresip account",
    )

    // ---- call / media operations: not yet implemented by this adapter ----

    override fun makeCall(accountId: String, target: String, video: Boolean) =
        BaresipNativePort.Result.Unsupported(
            if (video) BaresipNativePort.Feature.VIDEO_CALL else BaresipNativePort.Feature.AUDIO_CALL,
        )

    override fun answer(callId: String, video: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)

    override fun decline(callId: String, epoch: Long, busy: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)

    override fun hangup(callId: String, epoch: Long) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)

    override fun dialogState(callId: String, epoch: Long): BaresipNativePort.DialogState =
        BaresipNativePort.DialogState.Unknown

    override fun hold(callId: String, hold: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.HOLD)

    override fun setMute(muted: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)

    override fun sendDtmf(callId: String, digit: Char) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.DTMF)

    override fun setAudioRoute(route: AudioRoute) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_ROUTE)

    override fun availableRoutes(): Set<AudioRoute> = emptySet()

    override fun currentRoute(callId: String?): AudioRoute? = null

    override fun callStats(callId: String): BaresipNativePort.CallStats? = null

    override fun setVideoEnabled(callId: String, enabled: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_ENABLE)

    override fun setVideoWindows(remoteView: Any?, previewView: Any?) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_WINDOWS)

    override fun respondToVideoUpgrade(callId: String, accept: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_UPGRADE)

    override fun switchCamera() =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.CAMERA_SWITCH)

    override fun canSwitchCamera(): Boolean = false

    override fun verifyZrtpSas(callId: String, verified: Boolean) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.ZRTP_SAS)

    override fun sendMessage(accountId: String, target: String, body: String) =
        BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.SIP_MESSAGE)

    override fun audioCodecs(): List<BaresipNativePort.Codec> = emptyList()

    override fun applyCodecPreferences(preferences: List<AudioCodecPreference>) {
        // No codec operation exists in the bridge yet; preferences are not
        // applied anywhere and no success is reported through this Unit API.
    }
}
