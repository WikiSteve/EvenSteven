package org.evensteven.phone.network

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.sip.SipTrustStore
import org.evensteven.feature.TailnetBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

enum class EmbeddedTailscaleState {
    STOPPED,
    STARTING,
    NEEDS_LOGIN,
    RUNNING,
    ERROR
}

@Immutable
data class EmbeddedTailscaleStatus(
    val state: EmbeddedTailscaleState = EmbeddedTailscaleState.STOPPED,
    val tailscaleIp: String = "",
    val loginUrl: String = "",
    val detail: String = ""
) {
    val isRunning: Boolean
        get() = state == EmbeddedTailscaleState.RUNNING
}

/**
 * Manages the embedded userspace Tailscale node (tsnet via gomobile) inside EvenSteven.
 * Does NOT use Android's VpnService slot, allowing users to run another VPN app simultaneously.
 */
class EmbeddedTailscaleManager(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val logSink: (String) -> Unit,
    private val onRunningChanged: (Boolean) -> Unit,
    private val onNetworkRecovered: () -> Unit = {},
    private val onSocksTurnRebound: (String) -> Unit = {},
    private val onSocksTurnMediaFailed: (String, String) -> Unit = { _, _ -> },
    // Null factory or bridgePresent == false means the feature split was not
    // delivered; only TailscaleDeliveryGate.Decision.START (or explicit
    // SOCKS/SOCKS+TURN plugin relays) may invoke it.
    bridgeFactory: (() -> TailnetBridge)? = { BundledTailnetBridge() },
    bridgePresent: Boolean = bridgeFactory != null
) {
    private val appContext = context.applicationContext
    // Single-threaded dispatcher serializes start/stop/logout/restart calls cleanly with zero races
    private val lifecycleDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EvenSteven-tsnet").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + lifecycleDispatcher)
    private val bridgeFactory: (() -> TailnetBridge)? = bridgeFactory
    private val bridgeDelivered: Boolean = bridgePresent && bridgeFactory != null
    private val nativeBridge: TailnetBridge by lazy {
        // Defense in depth: the gate guarantees START before this lazy runs.
        val factory = bridgeFactory
        check(bridgeDelivered && factory != null) { UNAVAILABLE_DETAIL }
        factory!!()
    }
    private val bridge = EmbeddedBridgeLifecycle { settingsRepository.current.embeddedTailscaleEnabled }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateDir: File = File(appContext.filesDir, "tsnet-state")
    private val relayPorts = ConcurrentHashMap<String, Int>()
    private val socksTurnController = SocksTurnRelayController(
        bridgeDelivered = bridgeDelivered,
        bridgeProvider = { nativeBridge },
        caCertPathProvider = {
            // Same root list as the tailnet relay (#499): system store +
            // bundled Mozilla roots + supplement, + lab CA in debug.
            SipTrustStore.ensure(appContext, includeLabCa = BuildConfig.DEBUG)
        },
        ensureNetworkMonitor = ::ensureNetworkMonitor,
        mainPoster = { runnable -> mainHandler.post(runnable) },
        onSocksTurnRebound = onSocksTurnRebound,
        onSocksTurnMediaFailed = onSocksTurnMediaFailed,
        rebindExecutor = { action -> scope.launch { action() } },
    )

    private val _status = MutableStateFlow(EmbeddedTailscaleStatus())
    val status: StateFlow<EmbeddedTailscaleStatus> = _status.asStateFlow()

    @Volatile
    private var lastRunning = false

    @Volatile
    private var netCallbackRegistered = false

    @Volatile
    private var reconnectAttempt = 0

    private var reconnectJob: Job? = null
    private var transientDropJob: Job? = null
    private var networkRefreshJob: Job? = null

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            pushInterfacesSnapshot()
            // SOCKS+TURN rebind runs independently of embeddedTailscaleEnabled so
            // Wi-Fi <-> LTE transitions rebind TURN and trigger re-INVITE even when
            // embedded Tailscale is OFF.
            socksTurnController.onNetworkAvailable(network)
            scope.launch {
                val enabled = settingsRepository.current.embeddedTailscaleEnabled
                if (!enabled) return@launch
                val cur = _status.value.state
                if (cur == EmbeddedTailscaleState.ERROR || cur == EmbeddedTailscaleState.STOPPED) {
                    reconnectAttempt = 0
                    reconnectJob?.cancel()
                    mainHandler.post { logSink("[tsnet] network available — triggering reconnect") }
                    startInternal()
                } else if (cur == EmbeddedTailscaleState.RUNNING) {
                    // Let tsnet rebind DERP/WireGuard after NetMon.InjectEvent(), then refresh SIP REGISTER
                    networkRefreshJob?.cancel()
                    networkRefreshJob = scope.launch {
                        delay(1500L)
                        if (_status.value.state == EmbeddedTailscaleState.RUNNING) {
                            mainHandler.post { onNetworkRecovered() }
                        }
                    }
                }
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            pushInterfacesSnapshot()
            val addrs = linkProperties.linkAddresses
                .mapNotNull { it.address?.hostAddress?.substringBefore('%') }
                .toSet()
            socksTurnController.onLinkPropertiesChanged(network, addrs)
        }

        override fun onLost(network: Network) {
            pushInterfacesSnapshot()
            socksTurnController.onNetworkLost(network)
        }
    }

    private val bridgeCallback = object : TailnetBridge.Listener {
        override fun onStateChanged(state: String?, ip: String?, loginURL: String?, detail: String?) {
            val mapped = when (state.orEmpty().uppercase()) {
                "STARTING" -> EmbeddedTailscaleState.STARTING
                "NEEDS_LOGIN" -> EmbeddedTailscaleState.NEEDS_LOGIN
                "RUNNING" -> EmbeddedTailscaleState.RUNNING
                "ERROR" -> EmbeddedTailscaleState.ERROR
                else -> EmbeddedTailscaleState.STOPPED
            }
            val next = EmbeddedTailscaleStatus(
                state = mapped,
                tailscaleIp = ip.orEmpty(),
                loginUrl = loginURL.orEmpty(),
                detail = detail.orEmpty()
            )
            _status.value = next

            when (mapped) {
                EmbeddedTailscaleState.RUNNING -> {
                    reconnectAttempt = 0
                    reconnectJob?.cancel()
                    transientDropJob?.cancel()
                    if (!lastRunning) {
                        lastRunning = true
                        mainHandler.post { onRunningChanged(true) }
                    }
                }

                EmbeddedTailscaleState.STARTING -> {
                    // Debounce brief RUNNING -> STARTING re-handshakes (e.g. Wi-Fi/LTE roam or Doze wake)
                    // so we don't tear down SIP accounts and flap during transient reconnects.
                    if (lastRunning) {
                        transientDropJob?.cancel()
                        transientDropJob = scope.launch {
                            delay(TRANSIENT_GRACE_MS)
                            if (_status.value.state != EmbeddedTailscaleState.RUNNING && lastRunning) {
                                relayPorts.clear()
                                lastRunning = false
                                mainHandler.post { onRunningChanged(false) }
                            }
                        }
                    }
                }

                EmbeddedTailscaleState.ERROR -> {
                    transientDropJob?.cancel()
                    relayPorts.clear()
                    if (lastRunning) {
                        lastRunning = false
                        mainHandler.post { onRunningChanged(false) }
                    }
                    scheduleReconnectIfEnabled()
                }

                EmbeddedTailscaleState.STOPPED,
                EmbeddedTailscaleState.NEEDS_LOGIN -> {
                    transientDropJob?.cancel()
                    relayPorts.clear()
                    if (lastRunning) {
                        lastRunning = false
                        mainHandler.post { onRunningChanged(false) }
                    }
                }
            }
        }

        override fun onLog(line: String?) {
            if (!line.isNullOrBlank()) {
                // Mirror to logcat as well as the UI panel: the coordinator
                // sip-log sink is memory-only (last 60, UI), so bridge
                // diagnostics (relay ready/failed, SDP rewrite skips,
                // #377) were invisible in device logcat captures. DEBUG-
                // gated like the rest of SIP diagnostics (stamped device
                // builds are debug; release logcat stays clean per
                // PRIVACY/DATA-FLOW diagnostics policy).
                if (BuildConfig.DEBUG) {
                    Log.i("EvenStevenSip", "[tsnet] $line")
                }
                mainHandler.post { logSink("[tsnet] $line") }
            }
        }
    }

    private fun scheduleReconnectIfEnabled() {
        if (!settingsRepository.current.embeddedTailscaleEnabled) return
        reconnectJob?.cancel()
        val attempt = reconnectAttempt++
        val delayMs = RECONNECT_BACKOFF_MS[attempt.coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)]
        mainHandler.post {
            logSink("[tsnet] scheduling auto-reconnect in ${delayMs / 1000}s (attempt ${attempt + 1})")
        }
        reconnectJob = scope.launch {
            delay(delayMs)
            if (settingsRepository.current.embeddedTailscaleEnabled &&
                _status.value.state != EmbeddedTailscaleState.RUNNING &&
                _status.value.state != EmbeddedTailscaleState.NEEDS_LOGIN
            ) {
                startInternal()
            }
        }
    }

    private fun startInternal() {
        val cfg = settingsRepository.current
        if (!cfg.embeddedTailscaleEnabled) return
        val authKey = sipAccountRepository.getTailscaleAuthKey()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "evensteven" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()
        startBlocking(hostname, authKey, controlUrl)
    }

    @Synchronized
    private fun ensureNetworkMonitor() {
        if (netCallbackRegistered) return
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            cm.registerDefaultNetworkCallback(defaultNetworkCallback)
            netCallbackRegistered = true
        }
    }

    private fun stopBridge(logout: Boolean = false) {
        synchronized(this) {
            if (netCallbackRegistered && !socksTurnController.shouldKeepNetworkMonitor(embeddedTailscaleEnabled = false)) {
                runCatching {
                    val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    cm.unregisterNetworkCallback(defaultNetworkCallback)
                    netCallbackRegistered = false
                }
            }
        }
        // Absent bridge: nothing was ever started, so there is nothing to
        // shut down — return gracefully instead of touching the lazy bridge
        // (whose check() would throw and surface as a spurious shutdown failure).
        if (!bridgeDelivered) return
        runCatching {
            bridge.shutdown {
                if (logout) nativeBridge.logout() else nativeBridge.stop()
            }
        }.onFailure { mainHandler.post { logSink("[tsnet] shutdown failed") } }
    }

    private fun pushInterfacesSnapshot() {
        if (!bridge.isActive) return
        val json = collectAndroidInterfacesJson()
        runCatching { nativeBridge.updateInterfaces(json) }
    }

    private fun collectAndroidInterfacesJson(): String {
        val arr = JSONArray()
        val seenNames = HashSet<String>()
        var nextIndex = 1
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching
            val activeNet = cm.activeNetwork
            val networks = buildList {
                if (activeNet != null) add(activeNet)
                @Suppress("DEPRECATION")
                cm.allNetworks.forEach { n -> if (n != activeNet) add(n) }
            }
            for (network in networks) {
                val lp = cm.getLinkProperties(network) ?: continue
                val ifName = lp.interfaceName?.trim().orEmpty()
                if (ifName.isEmpty() || !seenNames.add(ifName)) continue
                val addrsArr = JSONArray()
                lp.linkAddresses.forEach { la ->
                    val hostAddr = la.address?.hostAddress?.substringBefore('%') ?: return@forEach
                    addrsArr.put("$hostAddr/${la.prefixLength}")
                }
                val mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && lp.mtu > 0) lp.mtu else 1500
                arr.put(
                    JSONObject().apply {
                        put("name", ifName)
                        put("index", nextIndex++)
                        put("mtu", mtu)
                        put("up", true)
                        put("loopback", ifName == "lo")
                        put("isDefault", network == activeNet)
                        put("addrs", addrsArr)
                    }
                )
            }
        }
        return arr.toString()
    }

    /**
     * Single control path for the embedded tailnet (#13 consolidation):
     * persist the enabled preference first (every start gate re-reads it),
     * then start. Callers must not set the preference separately.
     */
    fun enable() {
        settingsRepository.setEmbeddedTailscaleEnabled(true)
        start()
    }

    /** Persist disabled, then stop. Mirrors the former toggle-off path. */
    fun disable() {
        settingsRepository.setEmbeddedTailscaleEnabled(false)
        stop()
    }

    /** Persist disabled, then log out (former logout call-site order). */
    fun disableAndLogout() {
        settingsRepository.setEmbeddedTailscaleEnabled(false)
        logout()
    }

    fun startIfEnabled() {
        when (TailscaleDeliveryGate.decide(
            bridgePresent = bridgeDelivered,
            enabled = settingsRepository.current.embeddedTailscaleEnabled,
            alreadyRunning = bridge.isActive
        )) {
            TailscaleDeliveryGate.Decision.START -> start()
            TailscaleDeliveryGate.Decision.SKIP_DISABLED -> Unit
            TailscaleDeliveryGate.Decision.SKIP_RUNNING -> Unit
            TailscaleDeliveryGate.Decision.UNAVAILABLE -> reportBridgeUnavailable()
        }
    }

    fun start() {
        when (TailscaleDeliveryGate.decide(
            bridgePresent = bridgeDelivered,
            enabled = settingsRepository.current.embeddedTailscaleEnabled,
            alreadyRunning = bridge.isActive
        )) {
            TailscaleDeliveryGate.Decision.START -> Unit
            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            TailscaleDeliveryGate.Decision.SKIP_RUNNING -> return
            TailscaleDeliveryGate.Decision.UNAVAILABLE -> {
                reportBridgeUnavailable()
                return
            }
        }
        val cfg = settingsRepository.current
        val authKey = sipAccountRepository.getTailscaleAuthKey()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "evensteven" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()

        scope.launch {
            startBlocking(hostname, authKey, controlUrl)
        }
    }

    private fun reportBridgeUnavailable() {
        _status.value = _status.value.copy(detail = UNAVAILABLE_DETAIL)
        mainHandler.post { logSink("[tsnet] $UNAVAILABLE_DETAIL") }
    }

    private fun startBlocking(hostname: String, authKey: String, controlUrl: String) {
        // startBlocking is only entered by start/restart/reconnect after election
        // to start; revalidate delivery and enablement before touching the bridge.
        when (TailscaleDeliveryGate.decide(
            bridgePresent = bridgeDelivered,
            enabled = settingsRepository.current.embeddedTailscaleEnabled,
            alreadyRunning = false
        )) {
            TailscaleDeliveryGate.Decision.START -> Unit
            TailscaleDeliveryGate.Decision.UNAVAILABLE -> {
                reportBridgeUnavailable()
                return
            }
            TailscaleDeliveryGate.Decision.SKIP_DISABLED,
            TailscaleDeliveryGate.Decision.SKIP_RUNNING -> return
        }
        runCatching {
            bridge.start {
                if (!stateDir.exists()) stateDir.mkdirs()
                ensureNetworkMonitor()
                pushInterfacesSnapshot()
                nativeBridge.start(
                    stateDir.absolutePath,
                    hostname,
                    authKey,
                    controlUrl,
                    bridgeCallback
                )
            }
        }.onFailure { err ->
            val msg = err.message ?: err.javaClass.simpleName
            _status.value = EmbeddedTailscaleStatus(
                state = EmbeddedTailscaleState.ERROR,
                detail = msg
            )
            mainHandler.post { logSink("[tsnet] failed to start: $msg") }
        }
    }

    fun stop() {
        reconnectJob?.cancel()
        transientDropJob?.cancel()
        networkRefreshJob?.cancel()
        reconnectAttempt = 0
        relayPorts.clear()
        scope.launch {
            stopBridge()
        }
    }

    fun logout() {
        reconnectJob?.cancel()
        transientDropJob?.cancel()
        networkRefreshJob?.cancel()
        reconnectAttempt = 0
        relayPorts.clear()
        scope.launch {
            stopBridge(logout = true)
            runCatching { stateDir.deleteRecursively() }
        }
    }

    fun restartIfEnabled() {
        val cfg = settingsRepository.current
        val enabled = cfg.embeddedTailscaleEnabled
        val authKey = sipAccountRepository.getTailscaleAuthKey()
        val hostname = cfg.embeddedTailscaleHostname.trim().ifBlank { "evensteven" }
        val controlUrl = cfg.embeddedTailscaleControlUrl.trim()

        reconnectJob?.cancel()
        transientDropJob?.cancel()
        networkRefreshJob?.cancel()
        reconnectAttempt = 0
        relayPorts.clear()
        scope.launch {
            stopBridge()
            if (enabled) {
                startBlocking(hostname, authKey, controlUrl)
            }
        }
    }

    /**
     * Ensures a local loopback SIP+RTP relay on 127.0.0.1:<port> forwarding to remoteHost:remotePort
     * over the embedded Tailnet. Returns null if tsnet is not currently RUNNING.
     */
    fun ensureSipRelay(remoteHost: String, remotePort: Int, transport: String): Int? {
        if (!bridge.isActive) return null
        val st = _status.value.state
        if (st != EmbeddedTailscaleState.RUNNING && st != EmbeddedTailscaleState.STARTING) return null
        val host = remoteHost.trim()
        if (host.isEmpty()) return null
        val normalizedTransport = when {
            transport.equals("TCP", ignoreCase = true) -> "TCP"
            transport.equals("TLS", ignoreCase = true) -> "TLS"
            else -> "UDP"
        }
        val key = "${host.lowercase()}:$remotePort:$normalizedTransport"
        relayPorts[key]?.let { if (it > 0) return it }
        if (st != EmbeddedTailscaleState.RUNNING) return null

        // Same root list LinphoneEngine trusts (#499): system store + bundled
        // Mozilla roots + supplement, plus the lab CA in debug builds. The
        // bridge verifies the remote TLS leg against it (#377). Never insecure.
        val caCertPath = SipTrustStore.ensure(appContext, includeLabCa = BuildConfig.DEBUG)
        val port = runCatching {
            nativeBridge.ensureSipRelay(host, remotePort.toLong(), normalizedTransport, caCertPath).toInt()
        }.getOrDefault(-1)

        if (port > 0) {
            relayPorts[key] = port
            return port
        }
        return null
    }

    /**
     * Ensures a loopback SIP relay via the SOCKS5 plugin leg (#52 Slice A):
     * independent of tsnet state. Returns null when the bridge feature is
     * absent or invalid — callers must refuse fail-closed, never direct.
     * The proxy password is never logged.
     */
    fun ensureSocksSipRelay(
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPass: String,
        proxyTls: Boolean = false,
        remoteHost: String,
        remotePort: Int,
    ): Int? = socksTurnController.ensureSocksSipRelay(
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUser = proxyUser,
        proxyPass = proxyPass,
        proxyTls = proxyTls,
        remoteHost = remoteHost,
        remotePort = remotePort,
    )

    /**
     * Ensures a loopback SIP+TURN relay via the SOCKS5+TURN network plugin
     * (#52/#53), independent of embedded Tailscale (`tsnet`) state. Registers
     * the default network callback and relay event listener so Wi-Fi <-> LTE
     * transitions rebind TURN and fire [onSocksTurnRebound]/[onSocksTurnMediaFailed]
     * even when Tailnet is OFF. Returns null if the bridge feature is absent or
     * params are invalid (fail-closed). Passwords are never logged.
     */
    fun ensureSocksTurnSipRelay(
        proxyHost: String,
        proxyPort: Int,
        proxyUser: String,
        proxyPass: String,
        proxyTls: Boolean,
        remoteHost: String,
        remotePort: Int,
        turnHost: String,
        turnPort: Int,
        turnUser: String,
        turnPass: String,
        turnRealm: String,
        turnTransport: String = "TLS",
    ): Int? = socksTurnController.ensureSocksTurnSipRelay(
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUser = proxyUser,
        proxyPass = proxyPass,
        proxyTls = proxyTls,
        remoteHost = remoteHost,
        remotePort = remotePort,
        turnHost = turnHost,
        turnPort = turnPort,
        turnUser = turnUser,
        turnPass = turnPass,
        turnRealm = turnRealm,
        turnTransport = turnTransport,
    )

    fun rebindSocksTurnRelays() {
        socksTurnController.rebindSocksTurnRelays()
    }

    fun turnRelayStats(): String = socksTurnController.turnRelayStats()

    /**
     * Issue #491: relay auth token for a tailnet SIP relay; fetching it
     * arms the bridge first-frame gate. Null when the bridge feature is
     * absent or no such relay exists (gate then stays off — callers
     * proceed without a token param). Never log the returned value.
     */
    fun sipRelayToken(remoteHost: String, remotePort: Int, transport: String): String? {
        if (!bridgeDelivered) return null
        val host = remoteHost.trim()
        if (host.isEmpty() || remotePort !in 1..65535) return null
        val normalized = when {
            transport.equals("TCP", ignoreCase = true) -> "TCP"
            transport.equals("TLS", ignoreCase = true) -> "TLS"
            else -> "UDP"
        }
        return runCatching {
            nativeBridge.sipRelayToken(host, remotePort.toLong(), normalized)
        }.getOrDefault("").takeIf { it.isNotBlank() }
    }

    /** Issue #491: relay auth token for a SOCKS SIP relay. See [sipRelayToken]. */
    fun socksRelayToken(
        proxyHost: String, proxyPort: Int, proxyUser: String, proxyTls: Boolean,
        remoteHost: String, remotePort: Int,
    ): String? {
        if (!bridgeDelivered) return null
        val proxy = proxyHost.trim()
        val host = remoteHost.trim()
        if (proxy.isEmpty() || host.isEmpty()) return null
        if (proxyPort !in 1..65535 || remotePort !in 1..65535) return null
        return runCatching {
            nativeBridge.socksRelayToken(
                proxy, proxyPort.toLong(), proxyUser, proxyTls, host, remotePort.toLong(),
            )
        }.getOrDefault("").takeIf { it.isNotBlank() }
    }

    /** Issue #491: relay auth token for a SOCKS+TURN relay. See [sipRelayToken]. */
    fun socksTurnRelayToken(
        proxyHost: String, proxyPort: Int, proxyUser: String, proxyTls: Boolean,
        remoteHost: String, remotePort: Int,
        turnHost: String, turnPort: Int, turnTransport: String,
    ): String? {
        if (!bridgeDelivered) return null
        val proxy = proxyHost.trim()
        val host = remoteHost.trim()
        val turn = turnHost.trim()
        if (proxy.isEmpty() || host.isEmpty() || turn.isEmpty()) return null
        if (proxyPort !in 1..65535 || remotePort !in 1..65535 || turnPort !in 1..65535) return null
        return runCatching {
            nativeBridge.socksTurnRelayToken(
                proxy, proxyPort.toLong(), proxyUser, proxyTls, host, remotePort.toLong(),
                turn, turnPort.toLong(), turnTransport,
            )
        }.getOrDefault("").takeIf { it.isNotBlank() }
    }

    /**
     * #489 W5: ensures the tsnet-only remote-control listener relaying
     * tailnetPort -> 127.0.0.1:[localPort]. Returns the bound tailnet
     * port, or null when the bridge is unavailable or the node is not
     * RUNNING. The Kotlin loopback transport behind it still enforces
     * Ed25519 on every request.
     */
    fun ensureRemoteControlRelay(localPort: Int, tailnetPort: Int, requiredTag: String): Int? {
        if (!bridgeDelivered) return null
        if (_status.value.state != EmbeddedTailscaleState.RUNNING) return null
        if (localPort !in 1..65535 || tailnetPort !in 1024..65535) return null
        val port = runCatching {
            nativeBridge.ensureRemoteControlRelay(
                localPort.toLong(), tailnetPort.toLong(), requiredTag
            ).toInt()
        }.getOrDefault(-1)
        return port.takeIf { it > 0 }
    }

    /** Stops the #489 remote-control tailnet listener (idempotent). */
    fun stopRemoteControlRelay() {
        if (!bridgeDelivered) return
        runCatching { nativeBridge.stopRemoteControlRelay() }
    }

    fun rebindRelays() {
        if (!settingsRepository.current.embeddedTailscaleEnabled) return
        scope.launch {
            if (!bridge.isActive) return@launch
            pushInterfacesSnapshot()
            runCatching { nativeBridge.rebindRelays() }
        }
    }

    fun openLoginUrl(context: Context): Boolean {
        val url = _status.value.loginUrl.trim()
        if (url.isEmpty()) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val TRANSIENT_GRACE_MS = 8_000L
        /** Static, category-only detail; never includes exception or user data. */
        internal const val UNAVAILABLE_DETAIL = "embedded-tailscale-unavailable"
        private val RECONNECT_BACKOFF_MS = longArrayOf(3_000L, 6_000L, 12_000L, 24_000L, 45_000L, 60_000L)
    }
}
