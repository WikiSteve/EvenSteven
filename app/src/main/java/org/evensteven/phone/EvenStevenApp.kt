package org.evensteven.phone

import android.app.Application
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineFactoryContext
import org.evensteven.phone.sip.SipEngineFactoryProvider
import org.evensteven.phone.sip.resolve
import org.evensteven.phone.sip.resolveTurn
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.SipTrustStore
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningCoordinator
import org.evensteven.phone.telecom.ScreeningRoleSnapshotSource
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.RelayMessagePort
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.push.AppPushWakeCallbacks
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushHostRegistry
import org.evensteven.phone.push.PushLifecycle
import org.evensteven.phone.push.PushManagerLifecycle
import org.evensteven.phone.push.PushNotificationHost
import org.evensteven.phone.push.PushNotificationManager
import org.evensteven.phone.push.PushSettingsProvider
import org.evensteven.phone.push.PushWakeCallbacks
import org.evensteven.phone.push.SettingsPushSettingsProvider
import org.evensteven.phone.push.SipAccountWebPushKeyProvider
import org.evensteven.phone.push.WebPushKeyProvider
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.telecom.CellularCallManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.ServiceLoader
import org.evensteven.feature.FeatureManager
import org.evensteven.feature.FeatureReadModel
import org.evensteven.feature.MapFeatureStateStore
import org.evensteven.phone.feature.createAppFeatureManager
import java.io.File

class EvenStevenApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var simRepository: SimRepository
        private set
    lateinit var sipAccountRepository: SipAccountRepository
        private set
    lateinit var callLogRepository: UnifiedCallLogRepository
        private set
    lateinit var voipMessageRepository: VoipMessageRepository
        private set
    lateinit var providerMessages: ProviderMessageService
        private set
    lateinit var glyphManager: NothingGlyphManager
        private set
    lateinit var tailscaleMonitor: TailscaleMonitor
        private set
    lateinit var embeddedTailscaleManager: EmbeddedTailscaleManager
        private set
    lateinit var pushNotificationManager: PushNotificationManager
        private set
    lateinit var pushSettingsProvider: PushSettingsProvider
        private set
    lateinit var webPushKeyProvider: WebPushKeyProvider
        private set
    lateinit var pushWakeCallbacks: PushWakeCallbacks
        private set
    lateinit var pushLifecycle: PushLifecycle
        private set
    lateinit var callCoordinator: UnifiedCallCoordinator
        private set
    lateinit var screeningCoordinator: ScreeningCoordinator
        private set
    lateinit var featureManager: FeatureManager
        private set

    /** #489 W4: remote-control session lifecycle (indicator/idle/kill). */
    lateinit var remoteControlSessionManager: org.evensteven.phone.remote.RemoteControlSessionManager
        private set

    /** #489 W4: paired Ed25519 controller keys (adb-provisioned in debug). */
    lateinit var remoteControlKeyStore: org.evensteven.phone.remote.RemoteControlKeyStore
        private set

    /** Latest committed feature read model (issue #13 activation wiring). */
    val featureReadModel = MutableStateFlow(FeatureReadModel(emptyList()))

    val cellularCallManager: CellularCallManager
        get() = callCoordinator.cellularCallManager

    /**
     * Issue #52 Slice A: shared SOCKS5 signaling-only loopback provider
     * injected into BOTH engine adapters (engines interchangeable; plugin
     * lives below the port). Proxy password goes only to the bridge and is
     * never logged.
     */
    private fun socksPluginRelayPort(account: SipAccount): Int? {
        val route = SignalingRoute.resolve(account) as? SignalingRoute.Spec ?: return null
        val proxy = route.proxy ?: return null
        return embeddedTailscaleManager.ensureSocksSipRelay(
            proxyHost = proxy.hostBare,
            proxyPort = proxy.port,
            proxyUser = proxy.username,
            proxyPass = account.signalingProxyPassword,
            proxyTls = proxy.tls,
            remoteHost = route.routeHostBare,
            remotePort = route.routePort ?: account.transport.defaultPort,
        )
    }

    /**
     * Issue #25: app-side injections for a discovered SIP engine provider.
     * Built per engine creation so [listener] is the binding-wrapped owner
     * for exactly that instance. Every field is explicit; an engine that
     * does not need one ignores it rather than receiving a permissive
     * default from the contract module.
     */
    private fun sipEngineContext(listener: VoipEngineListener) = SipEngineFactoryContext(
        listener = listener,
        // Main-looper delivery confinement (issue #45 F2): native events
        // must land on the main thread, never inline on a port thread.
        postToMain = { runnable -> Handler(Looper.getMainLooper()).post(runnable) },
        socksRelayProvider = ::socksPluginRelayPort,
        embeddedTailscaleRelayProvider = { account ->
            // Fail-closed: a refused route yields no relay (null), never a
            // best-effort host split. Explicit-relay accounts then stay
            // unregistered; the adapter's descriptor gate normally refuses
            // first.
            when (val route = SignalingRoute.resolve(account)) {
                is SignalingRoute.Spec -> embeddedTailscaleManager.ensureSipRelay(
                    route.routeHostBare,
                    route.routePort ?: account.transport.defaultPort,
                    account.transport.name,
                )
                is SignalingRoute.Refused -> null
            }
        },
        socksTurnRelayProvider = ::socksTurnPluginRelayPort,
        relayTokenProvider = ::relayTokenForAccount,
        onTransportRecovery = { account ->
            if (account.signalingProxyType == SignalingProxyType.SOCKS5 &&
                MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)
            ) {
                embeddedTailscaleManager.rebindSocksTurnRelays()
            } else if (account.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(account.domain)) {
                embeddedTailscaleManager.rebindRelays()
            }
        },
        pushContactParamsProvider = {
            pushNotificationManager.currentRfc8599Endpoint()?.let { ep ->
                PushConfigHelper.buildRfc8599ContactUriParams(ep)
            }
        },
        embeddedTailscaleRunningProvider = {
            embeddedTailscaleManager.status.value.isRunning
        },
        dataDir = filesDir,
        // Same root list for every engine (system + bundled Mozilla +
        // supplement, + lab CA in debug); native code reads
        // <filesDir>/sip-trust/roots.pem.
        prepareTrustStore = { SipTrustStore.ensure(this, includeLabCa = BuildConfig.DEBUG) },
        // Opaque host handle: the contract module has no Android import.
        applicationContext = this,
    )

    /**
     * Issue #25: discover engine adapters through ServiceLoader instead of
     * naming them here, so the same application source compiles with or
     * without engine modules.
     *
     * Fail-closed: discovery never substitutes an engine. A provider that
     * throws during construction is handled by the registry (sanitized
     * failure, localized unavailable message); a broken service registration
     * yields an empty map, which surfaces the same unavailable path instead
     * of crashing startup or half-registering engines.
     */
    private fun discoverSipEngineFactories(): Map<SipEngineKind, (VoipEngineListener) -> SipEngine> {
        val providers = try {
            // Explicit app classloader: the thread-context classloader is not
            // guaranteed on every thread that reaches Application.onCreate.
            ServiceLoader.load(
                SipEngineFactoryProvider::class.java,
                javaClass.classLoader,
            ).toList()
        } catch (t: Throwable) {
            Log.e(TAG, "SIP engine provider discovery failed: ${t.javaClass.simpleName}")
            emptyList()
        }
        // Fail closed on duplicate providers for one kind: an ambiguous
        // registration must surface as unavailable, never a silent pick.
        val byKind = providers.groupBy { it.kind }
        for ((kind, dupes) in byKind) {
            if (dupes.size > 1) {
                Log.e(TAG, "duplicate SIP engine providers for kind=$kind: refusing discovery")
            }
        }
        val factories = mutableMapOf<SipEngineKind, (VoipEngineListener) -> SipEngine>()
        for ((kind, discovered) in byKind) {
            if (discovered.size != 1) continue
            val provider = discovered.single()
            factories[kind] = { listener: VoipEngineListener ->
                provider.create(sipEngineContext(listener))
            }
        }
        return factories
    }

    /**
     * Issue #52/#53: shared SOCKS5+TURN network-plugin loopback provider
     * injected identically into BOTH `LinphoneEngine` and `BaresipSipEngine`.
     * Resolves both [SignalingRoute.resolve] and [MediaRelayGuard.resolveTurn]
     * above the bridge; any refusal or absent plugin yields null (fail-closed,
     * never direct). Passwords go only to the bridge and are never logged.
     */
    private fun socksTurnPluginRelayPort(account: SipAccount): Int? {
        val route = SignalingRoute.resolve(account) as? SignalingRoute.Spec ?: return null
        val proxy = route.proxy ?: return null
        if (!MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)) return null
        val turn = (MediaRelayGuard.resolveTurn(account) as? MediaRelayGuard.TurnResult.Spec)?.turn
            ?: return null
        return embeddedTailscaleManager.ensureSocksTurnSipRelay(
            proxyHost = proxy.hostBare,
            proxyPort = proxy.port,
            proxyUser = proxy.username,
            proxyPass = account.signalingProxyPassword,
            proxyTls = proxy.tls,
            remoteHost = route.routeHostBare,
            remotePort = route.routePort ?: account.transport.defaultPort,
            turnHost = turn.hostBare,
            turnPort = turn.port,
            turnUser = turn.username,
            turnPass = account.turnRelayPassword,
            turnRealm = turn.realm,
            turnTransport = turn.transport.name,
        )
    }

    /**
     * Issue #491: relay auth token for LinphoneEngine's Contact params.
     * Mirrors the relay selection in LinphoneEngine.syncAccounts:
     * SOCKS+TURN-pool accounts use the SOCKS+TURN relay token,
     * SOCKS-bound accounts the SOCKS relay token, tailnet-relay
     * accounts the tailnet relay token, everything else null (no gate).
     * Fetching the token arms the bridge gate. Never logged.
     */
    private fun relayTokenForAccount(account: SipAccount): String? {
        val route = SignalingRoute.resolve(account) as? SignalingRoute.Spec ?: return null
        val remotePort = route.routePort ?: account.transport.defaultPort
        if (MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)) {
            val turn = (MediaRelayGuard.resolveTurn(account) as? MediaRelayGuard.TurnResult.Spec)?.turn
            val proxy = route.proxy
            if (turn != null && proxy != null) {
                return embeddedTailscaleManager.socksTurnRelayToken(
                    proxyHost = proxy.hostBare,
                    proxyPort = proxy.port,
                    proxyUser = proxy.username,
                    proxyTls = proxy.tls,
                    remoteHost = route.routeHostBare,
                    remotePort = remotePort,
                    turnHost = turn.hostBare,
                    turnPort = turn.port,
                    turnTransport = turn.transport.name,
                )
            }
        }
        route.proxy?.let { proxy ->
            return embeddedTailscaleManager.socksRelayToken(
                proxyHost = proxy.hostBare,
                proxyPort = proxy.port,
                proxyUser = proxy.username,
                proxyTls = proxy.tls,
                remoteHost = route.routeHostBare,
                remotePort = remotePort,
            )
        }
        val relayWanted = route.requiresRelay ||
            TailscaleMonitor.isTailscaleAddress(route.routeHostBare) ||
            TailscaleMonitor.isTailscaleAddress(route.identityHost)
        if (!relayWanted) return null
        return embeddedTailscaleManager.sipRelayToken(
            remoteHost = route.routeHostBare,
            remotePort = remotePort,
            transport = account.transport.name,
        )
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
        // #489 W4: session manager + pairing store. Transport (W1/W5) sets
        // remoteControlSessionManager.onStopRequested and drives
        // onSessionOpened/onRequestObserved; nothing listens until then.
        remoteControlSessionManager =
            org.evensteven.phone.remote.RemoteControlSessionManager()
        // #489 W6: banner tap / kill switch / idle timeout close the W1
        // listener (contract: tapping the indicator ends the session).
        remoteControlSessionManager.onStopRequested = {
            org.evensteven.phone.remote.RemoteControlIntegration.stopServer()
        }
        // #489 W6 (emulator finding): SipForegroundService normally only
        // starts when SIP accounts exist, but the remote-control server
        // lives in it. With the settings marker present (remote enabled),
        // start the service explicitly so the listener comes up. The
        // service's own keep-alive predicate honors the same marker.
        runCatching {
            if (org.evensteven.phone.remote.RemoteControlKeyLoader.isEnabled(filesDir)) {
                org.evensteven.phone.service.SipForegroundService.start(this)
            }
        }
        // #489 W2/W4 seam: seen snapshots stamp remoteControlActive from
        // RemoteControlRegistry.sessionActive; keep it synced to the
        // session manager (banner-visible == session active).
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            remoteControlSessionManager.state.collect { rc ->
                org.evensteven.phone.remote.RemoteControlRegistry.sessionActive =
                    rc.indicatorRequired && rc.activeSessionCount > 0
            }
        }
        remoteControlKeyStore = org.evensteven.phone.remote.RemoteControlKeyStore(
            java.io.File(
                java.io.File(filesDir, org.evensteven.phone.remote.RemoteControlKeyStore.DIR_NAME),
                org.evensteven.phone.remote.RemoteControlKeyStore.JSON_FILE_NAME
            ),
            java.io.File(
                java.io.File(filesDir, org.evensteven.phone.remote.RemoteControlKeyStore.DIR_NAME),
                org.evensteven.phone.remote.RemoteControlKeyStore.TXT_FILE_NAME
            )
        )
        screeningCoordinator = ScreeningCoordinator(
            snapshots = ScreeningRoleSnapshotSource(this),
            configProvider = { settingsRepository.current.screeningConfig },
            clockMs = { SystemClock.elapsedRealtime() },
        )
        simRepository = SimRepository(this)
        sipAccountRepository = SipAccountRepository(this)
        callLogRepository = UnifiedCallLogRepository(this, simRepository, sipAccountRepository)
        voipMessageRepository = VoipMessageRepository(this)
        sipAccountRepository.getAccounts().forEach { acc ->
            voipMessageRepository.migrateThreadsForAccountDomain(acc.id, acc.domain)
        }
        providerMessages = ProviderMessageService(
            repository = voipMessageRepository,
            media = ProviderMediaStore(File(filesDir, "provider_media")),
            accounts = { sipAccountRepository.getMessageRelays().keys },
            portOf = { id ->
                sipAccountRepository.getMessageRelays()[id]
                    ?.takeIf { it.isUsable && sipAccountRepository.getAccount(id)?.enabled == true }
                    ?.let(::RelayMessagePort)
            },
            // Only UnifiedPush has an address that others can call; direct ntfy has the same shape.
            wakeEndpoint = { if (settingsRepository.current.pushEnabled) pushNotificationManager.currentDisplayEndpoint() else "" },
            domainOf = { id -> sipAccountRepository.getAccount(id)?.domain.orEmpty() },
            onIncoming = { message -> Handler(Looper.getMainLooper()).post { callCoordinator.announceIncomingMessage(message) } },
            log = { line -> Log.i(TAG, line) },
        )
        glyphManager = NothingGlyphManager(this)
        embeddedTailscaleManager = EmbeddedTailscaleManager(
            context = this,
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
            onRunningChanged = { running ->
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSipLog(
                        if (running) "Embedded Tailscale ready — syncing SIP accounts"
                        else "Embedded Tailscale stopped — updating SIP accounts"
                    )
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            onNetworkRecovered = {
                if (::callCoordinator.isInitialized && sipAccountRepository.getAccounts().any {
                        it.enabled && (it.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(it.domain))
                    }
                ) {
                    callCoordinator.onSipLog("Network switched while Tailscale active — refreshing SIP registrations")
                    callCoordinator.refreshSipRegistrations()
                }
            },
            onSocksTurnRebound = { relayKey ->
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSocksTurnRelayRebound(relayKey)
                }
            },
            onSocksTurnMediaFailed = { relayKey, reason ->
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSocksTurnRelayMediaFailed(relayKey, reason)
                }
            }
        )
        pushSettingsProvider = SettingsPushSettingsProvider(settingsRepository)
        webPushKeyProvider = SipAccountWebPushKeyProvider(sipAccountRepository)
        pushWakeCallbacks = AppPushWakeCallbacks(
            wakeSip = {
                if (settingsRepository.current.embeddedTailscaleEnabled) {
                    embeddedTailscaleManager.startIfEnabled()
                    embeddedTailscaleManager.rebindRelays()
                }
                embeddedTailscaleManager.rebindSocksTurnRelays()
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onPushWakeReceived()
                }
            },
            endpointChanged = {
                if (::callCoordinator.isInitialized && settingsRepository.current.pushRfc8599Enabled) {
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            startService = { SipForegroundService.start(this) },
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
        )
        pushNotificationManager = PushNotificationManager(
            context = this,
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line -> pushWakeCallbacks.log(line) },
            onEndpointChanged = {
                pushWakeCallbacks.onEndpointChanged(settingsRepository.current.pushUnifiedEndpoint)
            },
            onWakeSip = { pushWakeCallbacks.onWakeSip() }
        )
        pushLifecycle = PushManagerLifecycle(pushNotificationManager, pushSettingsProvider)
        // Process-lifetime host for the UnifiedPush receiver. Registered once
        // in onCreate and never unregistered: it lives as long as the process.
        PushHostRegistry.register(PushNotificationHost(pushNotificationManager))
        // The UnifiedPush receiver lives in :feature-push-android and cannot
        // reach app settings; it reads the stable token through this supplier.
        PushHostRegistry.registerTokenSupplier { settingsRepository.getOrCreatePushToken() }
        callCoordinator = UnifiedCallCoordinator(
            context = this,
            simRepository = simRepository,
            sipAccountRepository = sipAccountRepository,
            settingsRepository = settingsRepository,
            callLogRepository = callLogRepository,
            glyphManager = glyphManager,
            voipMessageRepository = voipMessageRepository,
            providerMessages = providerMessages,
            /**
             * SIP engine factory map (issues #47/#44, #25): discovered from
             * SipEngineFactoryProvider service registrations instead of
             * naming adapter classes here, so an engine-free build compiles
             * this class unchanged. Discovery stays fail-closed: only engines
             * the build actually bundles join the map, a selected-but-absent
             * engine surfaces the localized unavailable error (no fallback,
             * no cellular reroute), and an absent persisted choice keeps the
             * historical default kind, so existing installations are
             * unchanged. Native initialization stays lazy inside each
             * adapter: a missing native library is an unavailable error, never
             * a startup crash and never a silent reroute to another engine.
             */
            sipEngineFactories = discoverSipEngineFactories(),
        )

        val mainHandler = Handler(Looper.getMainLooper())
        tailscaleMonitor = TailscaleMonitor(this) { connected ->
            mainHandler.post {
                callCoordinator.onSipLog(
                    if (connected) "Tailscale VPN connected — refreshing SIP registrations"
                    else "Tailscale VPN disconnected"
                )
                if (sipAccountRepository.getAccounts().any { it.enabled }) {
                    callCoordinator.refreshSipRegistrations()
                }
            }
        }
        // Issue #13: construct the feature manager (restart reconciliation
        // runs on its serial executor) and publish its read model to settings.
        // Durable-store construction must never block app launch: fall back
        // to the in-memory store (state re-derives from the probe on restart).
        featureManager = try {
            createAppFeatureManager(
                context = this,
                fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
                smsRoleProof = BuildConfig.SMS_ROLE_PROOF,
                embeddedTailscaleBundled = !BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                listener = { model -> featureReadModel.value = model },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "feature manager durable init failed; in-memory store fallback", t)
            createAppFeatureManager(
                context = this,
                fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
                smsRoleProof = BuildConfig.SMS_ROLE_PROOF,
                embeddedTailscaleBundled = !BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                listener = { model -> featureReadModel.value = model },
                store = MapFeatureStateStore(mutableMapOf()),
            )
        }
        featureReadModel.value = featureManager.snapshot()
        callCoordinator.sipTelecomHelper.registerPhoneAccount()
        providerMessages.start()
    }

    /** A deleted conversation takes its pictures with it. */
    fun deleteMessageThread(threadKey: String) {
        val gone = voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).map { it.id }
        voipMessageRepository.deleteThread(threadKey)
        providerMessages.forget(gone)
    }

    companion object {
        private const val TAG = "EvenStevenApp"

        lateinit var instance: EvenStevenApp
            private set
    }
}
