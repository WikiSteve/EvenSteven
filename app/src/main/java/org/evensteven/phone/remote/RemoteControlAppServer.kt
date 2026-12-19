package org.evensteven.phone.remote

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow combine
import kotlinx.coroutines.launch
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.remotecontrol.Ed25519SignatureVerifier
import org.evensteven.remotecontrol.RemoteControlAuditRingBuffer
import org.evensteven.remotecontrol.RemoteControlEnvelopeGuard
import org.evensteven.remotecontrol.RemoteControlLoopbackServer
import org.evensteven.remotecontrol.RemoteControlPipeline
import org.evensteven.remotecontrol.RemoteControlRequestHandler
import org.evensteven.remotecontrol.RemoteControlSignatureVerifier
import org.evensteven.remotecontrol.RemoteControlTransport
import java.io.File

/**
 * App-side owner of the #489 remote-control loopback transport (W1).
 *
 * Lifecycle: started from `SipForegroundService.onCreate`, stopped FIRST
 * in `onDestroy` (before the embedded tailnet stops, per arch-core B2
 * amendment). The socket binds 127.0.0.1 only, while the foreground
 * service lives; the per-request gate is [Hooks.isEnabled] — disabled
 * means generic refusals with no guard evaluation (nonces not burned),
 * so the adb-provisioned `enabled` marker (or W4's session manager,
 * which can supply its own [Hooks]) takes effect without a restart.
 * Authorization is always Ed25519 ([Hooks.enrolledKeysX509] re-read per
 * verification, so pairing/revocation apply immediately); loopback
 * locality is never treated as trust.
 *
 * The audit ring singleton is exposed for W4's indicator/session
 * reducer; indicator rendering itself is W4 (this file only feeds it
 * via [Hooks.onAuthenticatedRequest] once wired by the integrator).
 *
 * Threading contract [Hooks]: invoked on transport connection threads;
 * implementations must be thread-safe and must not touch UI directly -
 * hop to main/own scope.
 */
object RemoteControlAppServer {

    private const val TAG = "RemoteControlServer"

    /** Device-side loopback port (also the tsnet listener port in W5). */
    const val DEVICE_PORT: Int = 8477

    interface Hooks {
        fun isEnabled(): Boolean

        /** keyId -> X.509 DER Ed25519 public key bytes. Re-read per verify. */
        fun enrolledKeysX509(): Map<String, ByteArray>

        /** Called after the guard accepts a request (session activity). */
        fun onAuthenticatedRequest(transport: RemoteControlTransport, peerLabel: String) {}

        /**
         * Returns true if remote control is currently enabled, checking
         * the running hooks first (if the app server was started), otherwise
         * falling back to the [RemoteControlKeyLoader] marker file.
         * Implementors should delegate to the app server's [isEnabledNow]
         * when the app server is active.
         */
        fun isEnabledNow(): Boolean
    }

    val auditRing = RemoteControlAuditRingBuffer()

    @Volatile
    private var runningServer: RemoteControlLoopbackServer? = null

    @Volatile
    private var runningHooks: Hooks? = null

    /** Cached tailnet manager reference, set when start() is called. */
    @Volatile
    private var tailnetManager: EmbeddedTailscaleManager? = null

    private var tailnetScope: CoroutineScope? = null
    private var tailnetJob: Job? = null

    /** Relay-active state is now a captured local var inside the watch,
     *  not an object-shared mutable field raced by old/new watches. */
    @Volatile
    private var tailnetRelayActive: Boolean = false

    val isRunning: Boolean get() = runningServer?.isRunning == true

    /**
     * F5: Returns true if remote control is currently enabled, checking
     * the running hooks first (if the app server was started), otherwise
     * falling back to the [RemoteControlKeyLoader] marker file.
     * Thread-safe; does not block for I/O.
     */
    fun isEnabledNow(): Boolean {
        return runningHooks?.isEnabled()
            .let { if (it) true else RemoteControlKeyLoader.isEnabled(filesDir) }
            ?: RemoteControlKeyLoader.isEnabled(filesDir)
    }

    /** Internal: set the hooks reference when the app server is started. */
    internal fun setRunningHooks(hooks: Hooks) {
        runningHooks = hooks
    }

    /** Internal: clear the hooks reference on stop. */
    internal fun clearRunningHooks() {
        runningHooks = null
    }

    @Synchronized
    fun start(
        filesDir: File,
        handler: RemoteControlRequestHandler,
        hooks: Hooks = RemoteControlFileHooks(filesDir),
        tailnetManager: EmbeddedTailscaleManager? = null,
        tailnetRequiredTag: () -> String = { "" },
    ): Boolean {
        if (runningServer?.isRunning == true) return true

        // Dynamic verifier: enrolled keys are re-read on every request so
        // adb provisioning / revocation take effect without a restart.
        // Unknown keyId and bad signature stay indistinguishable (#496).
        val verifier = RemoteControlSignatureVerifier { keyId, payload, signatureBase64 ->
            val keys = runCatching { hooks.enrolledKeysX509() }.getOrDefault(emptyMap())
            Ed25519SignatureVerifier(keys).verify(keyId, payload, signatureBase64)
        }
        val guard = RemoteControlEnvelopeGuard(
            verifier = verifier,
            // ±60s skew per arch-core B2 amendment (guard code default is 30s).
            maxSkewMs = 60_000L,
        )
        // The loopback server serves ADB_LOOPBACK; W5 builds an equivalent
        // TSNET pipeline over the same guard/audit/handler (see W5 PR).
        // The pipeline only invokes the handler after the guard accepts,
        // so this wrapper is exactly the authenticated-activity signal.
        val notifyingHandler = RemoteControlRequestHandler { context ->
            runCatching { hooks.onAuthenticatedRequest(context.transport, context.peerLabel) }
            handler.handle(context)
        }
        val loopbackPipeline = RemoteControlPipeline(
            guard = guard,
            audit = auditRing,
            handler = notifyingHandler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "ADB (loopback)",
            enabled = { runCatching { hooks.isEnabled() }.getOrDefault(false) },
        )
        val server = RemoteControlLoopbackServer(
            pipeline = loopbackPipeline,
            port = DEVICE_PORT,
        )
        // Mark the files dir at start() entry, before the bind attempt, so the
        // isEnabledNow() marker fallback is reachable even when bind fails
        // (e.g. port in use). Cleared in stop().
        runningFilesDir = filesDir
        val started = server.start()
        if (started) {
            runningServer = server
            runningHooks = hooks
            this.tailnetManager = tailnetManager
            Log.i(TAG, "remote_server_start result=ok port=${server.boundPort}")
            // W1+W5: re-install the tailnet relay watch even if a previous
            // start had no manager (early-return path at running check).
            startTailnetRelayWatch(tailnetManager ?: EmbeddedTailscaleManager.Noop, tailnetRequiredTag)
            // F5: register hooks so isEnabledNow() can use them.
            setRunningHooks(hooks)
        } else {
            Log.w(TAG, "remote_server_start result=bind_failed")
        }
        return started
    }

    /**
     * W5: while the embedded tailnet is RUNNING and remote control is
     * enabled, keep the tsnet-only listener relaying DEVICE_PORT ->
     * DEVICE_PORT. The Go bridge enforces the optional controller tag
     * (WhoIs) and the Kotlin pipeline still enforces Ed25519 on every
     * proxied request; peer audit attribution stays ADB_LOOPBACK in
     * this proxy shape (documented MVP limitation).
     *
     * Key changes vs original:
     * - relayActive is a captured local var, not an object-shared field.
     * - After ensureRemoteControlRelay returns, we check isActive (scope/job)
     *   before updating the flag, preventing races from a stale coroutine.
     * - start() re-installs the watch if previous start had no manager.
     */
    private fun startTailnetRelayWatch(
        manager: EmbeddedTailscaleManager,
        requiredTag: () -> String,
    ) {
        // Capture the job/scope so we can check isActive after ensureRemoteControlRelay.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        tailnetScope = scope
        // F2: combine manager.status with a 5s ticker flow so that a marker
        // toggled without a status change still starts/stops the relay.
        val tickerFlow = kotlinx.coroutines.flow.flow {
            while (scope.isActive && scope.isOpen) {
                delay(5_000L)
                emit(Unit)
            }
        }
        val watchJob = scope.launch {
            combine(manager.status, tickerFlow) { status, _ ->
                // F2: re-evaluate enabled while RUNNING; a marker toggled without
                // status change must start/stop relay. Keep behavior:
                // RUNNING+enabled -> ensure; !RUNNING or !enabled -> stop (if active).
                // Preserve collectLatest semantics.
                val hooksEnabled = runningHooks?.isEnabled() ?: false
                val shouldRun = status.state == EmbeddedTailscaleState.RUNNING && hooksEnabled
                if (shouldRun) {
                    if (!tailnetRelayActive) {
                        val tag = runCatching { requiredTag() }.getOrDefault("")
                        val port = manager.ensureRemoteControlRelay(
                            localPort = DEVICE_PORT,
                            tailnetPort = DEVICE_PORT,
                            requiredTag = tag,
                        )
                        // F1: only update the flag if the coroutine is still active.
                        if (scope.isActive && scope.isOpen) {
                            tailnetRelayActive = port != null
                            if (port != null) Log.i(TAG, "remote_tailnet_relay result=ok port=$port")
                        }
                    }
                } else if (tailnetRelayActive && status.state != EmbeddedTailscaleState.RUNNING) {
                    manager.stopRemoteControlRelay()
                    // Only clear the flag if the job is still active (not replaced by a new start).
                    if (scope.isActive && scope.isOpen) {
                        tailnetRelayActive = false
                        Log.i(TAG, "remote_tailnet_relay result=stopped")
                    }
                }
            }
        }
        tailnetJob = watchJob
    }

    /**
     * F1: stop the tailnet relay, then the loopback server.
     * Order per B2 amendment: remote-control server stops BEFORE the
     * embedded tailnet, so no tsnet-proxied connection can reach a live
     * listener after the node goes down.
     */
    @Synchronized
    fun stop() {
        // F1: cancel the tailnet watch job/scope first.
        tailnetJob?.cancel()
        tailnetJob = null
        // Only clear tailnetRelayActive if the watch scope is still alive;
        // if a new start() already replaced it, don't wipe the new state.
        if (tailnetScope?.isActive == true || tailnetScope == null) {
            tailnetRelayActive = false
        }
        tailnetScope?.cancel()
        tailnetScope = null

        // Stop the tailnet relay before stopping the loopback server.
        tailnetManager?.let { manager ->
            manager.stopRemoteControlRelay()
        }

        val server = runningServer ?: return
        runningServer = null
        runningHooks = null
        this.tailnetManager = null
        runCatching { server.stop() }
        Log.i(TAG, "remote_server_stop result=done")
    }

    /** F5: isEnabledNow implementation delegate. */
    internal fun registerHooks(hooks: Hooks) {
        runningHooks = hooks
    }
}

/**
 * MVP hooks backed by the debug provisioning files documented in
 * [RemoteControlKeyLoader]. W4 replaces this with session-manager-backed
 * hooks (kill switch / idle timeout) at integration.
 *
 * F5: isEnabledNow falls back to the key-loader marker when the app
 * server hooks are not yet active.
 */
class RemoteControlFileHooks(private val filesDir: File) : RemoteControlAppServer.Hooks {
    override fun isEnabled(): Boolean = RemoteControlKeyLoader.isEnabled(filesDir)

    override fun enrolledKeysX509(): Map<String, ByteArray> =
        RemoteControlKeyLoader.loadEnrolledKeysX509(filesDir)

    /** F5: delegate to the app server's is-enabled-now fallback. */
    override fun isEnabledNow(): Boolean = runningHooks?.isEnabled()
        .let { if (it) true else RemoteControlKeyLoader.isEnabled(filesDir) }
        ?: RemoteControlKeyLoader.isEnabled(filesDir)
}