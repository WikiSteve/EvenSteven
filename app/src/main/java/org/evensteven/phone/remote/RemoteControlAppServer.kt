package org.evensteven.phone.remote

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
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
 * App-side owner of the #489 remote-control loopback transport (W1) and
 * its tsnet relay watch (W5).
 *
 * Lifecycle: started from `SipForegroundService.onCreate`, stopped FIRST
 * in `onDestroy` (before the embedded tailnet stops, per arch-core B2
 * amendment). The socket binds 127.0.0.1 only, while the foreground
 * service lives; the per-request gate is [Hooks.isEnabled] — disabled
 * means generic refusals with no guard evaluation (nonces not burned),
 * so the adb-provisioned `enabled` marker (or W4's session manager,
 * which can supply its own [Hooks]) takes effect without a restart.
 * Authorization is always Ed25519 ([Hooks.enrolledKeysX509]); loopback
 * locality is never treated as trust.
 *
 * Threading contract for [Hooks]: invoked on transport connection
 * threads (and, for `isEnabled`, potentially the service keep-alive
 * path); implementations must be thread-safe and must not touch UI
 * directly — hop to the main thread or an owned scope.
 *
 * The audit ring singleton is exposed for W4's indicator/session
 * reducer; indicator rendering itself is W4.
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
    }

    val auditRing = RemoteControlAuditRingBuffer()

    @Volatile
    private var runningServer: RemoteControlLoopbackServer? = null

    @Volatile
    private var runningHooks: Hooks? = null

    @Volatile
    private var runningFilesDir: File? = null

    @Volatile
    private var tailnetManager: EmbeddedTailscaleManager? = null

    private var tailnetScope: CoroutineScope? = null
    private var tailnetJob: Job? = null

    val isRunning: Boolean get() = runningServer?.isRunning == true

    /**
     * Enabled state for service keep-alive predicates (F5): the running
     * hooks when the server is up, else the provisioning marker file.
     * W4's session manager, supplied as hooks, is therefore the single
     * source of truth once started.
     */
    fun isEnabledNow(): Boolean {
        val hooks = runningHooks
        if (hooks != null) return runCatching { hooks.isEnabled() }.getOrDefault(false)
        val dir = runningFilesDir ?: return false
        return RemoteControlKeyLoader.isEnabled(dir)
    }

    @Synchronized
    fun start(
        filesDir: File,
        handler: RemoteControlRequestHandler,
        hooks: Hooks = RemoteControlFileHooks(filesDir),
        tailnetManager: EmbeddedTailscaleManager? = null,
        tailnetRequiredTag: () -> String = { "" },
    ): Boolean {
        if (runningServer?.isRunning == true) {
            // Re-install the tailnet watch if a previous start had none.
            if (tailnetManager != null && tailnetJob == null) {
                this.tailnetManager = tailnetManager
                startTailnetRelayWatch(tailnetManager, tailnetRequiredTag)
            }
            return true
        }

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
            runningFilesDir = filesDir
            this.tailnetManager = tailnetManager
            Log.i(TAG, "remote_server_start result=ok port=${server.boundPort}")
            if (tailnetManager != null) startTailnetRelayWatch(tailnetManager, tailnetRequiredTag)
        } else {
            Log.w(TAG, "remote_server_start result=bind_failed")
        }
        return started
    }

    /**
     * W5: while the embedded tailnet is RUNNING and remote control is
     * enabled, keep the tsnet-only listener relaying DEVICE_PORT ->
     * DEVICE_PORT. Status is combined with a 5s ticker so toggling the
     * enabled marker without a tailnet status change also takes
     * effect. The Go bridge enforces the optional controller tag
     * (WhoIs) and the Kotlin pipeline still enforces Ed25519 on every
     * proxied request; peer audit attribution stays ADB_LOOPBACK in
     * this proxy shape (documented MVP limitation).
     */
    private fun startTailnetRelayWatch(
        manager: EmbeddedTailscaleManager,
        requiredTag: () -> String,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        tailnetScope = scope
        val ticker: Flow<Unit> = flow {
            while (true) {
                delay(5_000L)
                emit(Unit)
            }
        }
        tailnetJob = scope.launch {
            var relayActive = false
            manager.status.combine(ticker) { status, _ -> status }.collect { status ->
                val enabled = runCatching { runningHooks?.isEnabled() }.getOrNull() ?: false
                val shouldRun = status.state == EmbeddedTailscaleState.RUNNING && enabled
                if (shouldRun) {
                    if (!relayActive) {
                        val tag = runCatching { requiredTag() }.getOrDefault("")
                        val port = manager.ensureRemoteControlRelay(
                            localPort = DEVICE_PORT,
                            tailnetPort = DEVICE_PORT,
                            requiredTag = tag,
                        )
                        // ensure is a blocking native call; a stop() may
                        // have raced it. Only mark active if still alive,
                        // otherwise stop what we just started.
                        if (currentCoroutineContext().isActive) {
                            relayActive = port != null
                            if (port != null) Log.i(TAG, "remote_tailnet_relay result=ok port=$port")
                        } else if (port != null) {
                            manager.stopRemoteControlRelay()
                        }
                    }
                } else if (relayActive) {
                    manager.stopRemoteControlRelay()
                    relayActive = false
                    Log.i(TAG, "remote_tailnet_relay result=stopped")
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        tailnetJob?.cancel()
        tailnetJob = null
        tailnetScope?.cancel()
        tailnetScope = null
        // Relay stops before the loopback server (B2 ordering), even if
        // the server itself is already gone.
        runCatching { tailnetManager?.stopRemoteControlRelay() }
        tailnetManager = null
        val server = runningServer
        runningServer = null
        runningHooks = null
        runningFilesDir = null
        if (server != null) {
            runCatching { server.stop() }
            Log.i(TAG, "remote_server_stop result=done")
        }
    }
}

/**
 * MVP hooks backed by the debug provisioning files documented in
 * [RemoteControlKeyLoader]. W4 replaces this with session-manager-backed
 * hooks (kill switch / idle timeout) at integration.
 */
class RemoteControlFileHooks(private val filesDir: File) : RemoteControlAppServer.Hooks {
    override fun isEnabled(): Boolean = RemoteControlKeyLoader.isEnabled(filesDir)

    override fun enrolledKeysX509(): Map<String, ByteArray> =
        RemoteControlKeyLoader.loadEnrolledKeysX509(filesDir)
}
