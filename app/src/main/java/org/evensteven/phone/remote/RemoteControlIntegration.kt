package org.evensteven.phone.remote

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.remotecontrol.RemoteControlActionKind
import org.evensteven.remotecontrol.RemoteControlActionPayload
import org.evensteven.remotecontrol.RemoteControlActionRequest
import org.evensteven.remotecontrol.RemoteControlHandlerResult
import org.evensteven.remotecontrol.RemoteControlRequestContext
import org.evensteven.remotecontrol.RemoteControlRequestHandler
import org.evensteven.remotecontrol.RemoteControlTransport

/**
 * #489 W6 integration glue: real handler + W4-backed hooks for the W1
 * loopback server. Replaces RemoteControlStubHandler at the single
 * SipForegroundService start site; the stub stays for tests/callers that
 * want transport-only behaviour.
 *
 * Action names follow the PR #502 schema (`seen.get`, `action.*`,
 * `session.status|stop`); the signed payload is the W3 canonical
 * RemoteControlActionRequest JSON. Results/rejections map onto the
 * schema error-code enum the W1 pipeline sanitizes against.
 */
object RemoteControlIntegration {

    fun startServer(context: Context): Boolean {
        val app = EvenStevenApp.instance
        return RemoteControlAppServer.start(
            filesDir = context.applicationContext.filesDir,
            handler = RegistryRequestHandler(app),
            hooks = ManagerHooks(app),
            // W5: tsnet-only relay watch follows embedded tailnet state;
            // Ed25519 pipeline + hooks gate every proxied request too.
            tailnetManager = app.embeddedTailscaleManager,
            tailnetRequiredTag = {
                RemoteControlKeyLoader.readTailnetTag(context.applicationContext.filesDir)
            },
        )
    }

    fun stopServer() = RemoteControlAppServer.stop()

    /** Marker written by the settings kill-switch so SFS keep-alive sees it. */
    fun enabledMarker(context: Context) =
        java.io.File(
            RemoteControlKeyLoader.remoteControlDir(context.applicationContext.filesDir),
            RemoteControlKeyLoader.ENABLED_MARKER_NAME
        )

    /** Writes the enabled marker (content is opaque; presence is the signal). */
    fun writeEnabledMarker(context: Context) {
        val marker = enabledMarker(context)
        marker.parentFile?.mkdirs()
        marker.writeBytes(ENABLED_MARKER_CONTENT)
    }

    private val ENABLED_MARKER_CONTENT = byteArrayOf(101, 110, 97, 98, 108, 101, 100, 10)
}

/**
 * W4-backed hooks: enablement = session manager OR the settings marker
 * file; keys = RemoteControlKeyStore (fail-closed); first authenticated
 * request per transport opens a session (banner + idle timer), later
 * ones refresh the idle timer.
 */
private class ManagerHooks(private val app: EvenStevenApp) : RemoteControlAppServer.Hooks {

    private val manager get() = app.remoteControlSessionManager

    override fun isEnabled(): Boolean =
        runCatching { manager.state.value.isEnabled }.getOrDefault(false) ||
            RemoteControlKeyLoader.isEnabled(app.applicationContext.filesDir)

    override fun enrolledKeysX509(): Map<String, ByteArray> =
        runCatching { app.remoteControlKeyStore.loadVerifierKeys() }
            .getOrDefault(emptyMap())

    override fun onAuthenticatedRequest(transport: RemoteControlTransport, peerLabel: String) {
        val state = manager.state.value
        if (transport in state.activeTransports) {
            manager.onRequestObserved()
        } else {
            manager.onSessionOpened(transport)
        }
    }
}

/** W2/W3 registry dispatcher behind the W1 pipeline handler interface. */
private class RegistryRequestHandler(
    private val app: EvenStevenApp,
) : RemoteControlRequestHandler {

    override fun handle(context: RemoteControlRequestContext): RemoteControlHandlerResult =
        when (context.envelope.action) {
            "session.status", "ping" -> sessionStatus(context)
            "session.stop" -> {
                // Respond first, stop shortly after (listener close must
                // not eat this response).
                Thread {
                    Thread.sleep(100)
                    app.remoteControlSessionManager.stopAll()
                }.start()
                RemoteControlHandlerResult.Result("{\"stopped\":true}")
            }
            "seen.get", "seen" -> seen(context)
            "action.tap", "action.text", "action.key", "act" -> act(context)
            else -> RemoteControlHandlerResult.Error(
                code = "UNSUPPORTED_ACTION",
                message = "unknown action: ${context.envelope.action}"
            )
        }

    private fun sessionStatus(context: RemoteControlRequestContext): RemoteControlHandlerResult {
        val state = app.remoteControlSessionManager.state.value
        val transportName = when (context.transport) {
            RemoteControlTransport.TSNET -> "tsnet"
            RemoteControlTransport.ADB_LOOPBACK -> "loopback"
        }
        return RemoteControlHandlerResult.Result(
            "{\"active\":${state.activeSessionCount > 0}," +
                "\"controllerLabel\":\"${escapeJson(context.peerLabel)}\"," +
                "\"transport\":\"$transportName\"," +
                "\"idleTimeoutSec\":${RemoteControlSessionManager.DEFAULT_IDLE_TIMEOUT_MS / 1000}}"
        )
    }

    private fun seen(context: RemoteControlRequestContext): RemoteControlHandlerResult {
        val snapshot = RemoteControlRegistry.captureSeenOnMain()
            ?: return RemoteControlHandlerResult.Error(
                code = "INTERNAL",
                message = "no host registered or semantics root unavailable"
            )
        return RemoteControlHandlerResult.Result(seenWireJson(snapshot, context.transport))
    }

    /**
     * W6 wire adapter: translates the W2 SeenScreenSnapshot DTO into the
     * PR #502 api-schema `seenTree` shape (Steve 22:15Z: every response
     * validates against docs/remote-api/api-schema.json). Extra DTO
     * fields ride along under additionalProperties:true positions and
     * the telemetry extension so no W2 data is lost at the boundary.
     */
    private fun seenWireJson(
        snapshot: org.evensteven.remotecontrol.SeenScreenSnapshot,
        transport: RemoteControlTransport,
    ): String {
        fun q(v: String?): String = if (v == null) "null" else "\"${escapeJson(v)}\""
        fun nodeJson(node: org.evensteven.remotecontrol.SeenNode): String {
            val sb = StringBuilder()
            sb.append('{')
            sb.append("\"ref\":").append(q(node.testTag ?: node.nodeId))
            sb.append(",\"role\":").append(q(node.role ?: "unknown"))
            sb.append(",\"kind\":").append(q(node.testTag ?: node.nodeId))
            sb.append(",\"text\":").append(q(node.text))
            sb.append(",\"value\":").append(q(node.value))
            sb.append(",\"contentDescription\":").append(q(node.contentDescription))
            sb.append(",\"enabled\":").append(node.enabled)
            sb.append(",\"checked\":").append(node.checked?.toString() ?: "null")
            sb.append(",\"selected\":").append(node.selected?.toString() ?: "null")
            sb.append(",\"focused\":").append(node.focused)
            sb.append(",\"nodeId\":").append(q(node.nodeId))
            sb.append(",\"testTag\":").append(q(node.testTag))
            sb.append(",\"clickable\":").append(node.clickable)
            sb.append(",\"editable\":").append(node.editable)
            sb.append(",\"stateDescription\":").append(q(node.stateDescription))
            val actions = ArrayList<String>()
            if (node.clickable) actions.add("\"tap\"")
            if (node.editable) actions.add("\"text_input\"")
            sb.append(",\"availableActions\":[")
                .append(actions.joinToString(",")).append(']')
            node.bounds?.let { b ->
                sb.append(",\"bounds\":{\"left\":").append(b.left)
                    .append(",\"top\":").append(b.top)
                    .append(",\"right\":").append(b.right)
                    .append(",\"bottom\":").append(b.bottom).append('}')
            }
            sb.append(",\"children\":[")
                .append(node.children.joinToString(",") { nodeJson(it) })
                .append("]}")
            return sb.toString()
        }

        val call = snapshot.callState
        val callJson = if (call == null) {
            "{\"state\":\"idle\",\"direction\":null,\"remoteNumber\":null," +
                "\"remoteName\":null,\"lineLabel\":null,\"engine\":null," +
                "\"isVideo\":false,\"muted\":false,\"speaker\":false," +
                "\"held\":false,\"dtmfBuffer\":\"\",\"durationSec\":null}"
        } else {
            "{\"state\":${q(mapCallState(call.state))}," +
                "\"direction\":${q(mapDirection(call.state))}," +
                "\"remoteNumber\":${q(call.peerLabel)}," +
                "\"remoteName\":${q(call.peerLabel)}," +
                "\"lineLabel\":${q(call.lineLabel)}," +
                "\"engine\":${q(call.transport)}," +
                "\"isVideo\":${call.isVideo},\"muted\":${call.muted}," +
                "\"speaker\":${call.speaker},\"held\":${call.held}," +
                "\"dtmfBuffer\":\"\",\"durationSec\":null," +
                "\"activeCallCount\":${call.activeCallCount}," +
                "\"audioRoute\":${q(call.audioRoute)}," +
                "\"confirmedAudioRoute\":${q(call.confirmedAudioRoute)}}"
        }
        val accountsJson = snapshot.accounts.joinToString(",", "[", "]") { a ->
            "{\"id\":${q(a.id)},\"label\":${q(a.label)}," +
                "\"engine\":${q(a.signalingProxyType)}," +
                "\"registration\":${q(mapRegistration(a))}," +
                "\"lastRegisterError\":${q(a.detail)}," +
                "\"enabled\":${a.enabled},\"transport\":${q(a.transport)}," +
                "\"useEmbeddedTailscale\":${a.useEmbeddedTailscale}}"
        }
        val transportName = when (transport) {
            RemoteControlTransport.TSNET -> "tsnet"
            RemoteControlTransport.ADB_LOOPBACK -> "loopback"
        }
        return "{\"v\":1,\"revision\":\"${snapshot.capturedAtMs}\"," +
            "\"screen\":${q(snapshot.activityName)}," +
            "\"tab\":${q(snapshot.activeTab)}," +
            "\"dialogStack\":[" +
            snapshot.openDialogs.joinToString(",") { q(it) } + "]," +
            "\"nodes\":[" + nodeJson(snapshot.root) + "]," +
            "\"call\":" + callJson + "," +
            "\"accounts\":" + accountsJson + "," +
            "\"session\":{\"active\":${snapshot.remoteControlActive}," +
            "\"transport\":\"$transportName\"}," +
            "\"telemetry\":{\"capturedAtMs\":${snapshot.capturedAtMs}," +
            "\"selectedLineId\":${q(snapshot.selectedLineId)}," +
            "\"pathProfile\":{\"embeddedTailscaleEnabled\":" +
            "${snapshot.pathProfile?.embeddedTailscaleEnabled ?: false}," +
            "\"embeddedTailscaleState\":${q(snapshot.pathProfile?.embeddedTailscaleState)}," +
            "\"forceEmergencyViaSim\":${snapshot.pathProfile?.forceEmergencyViaSim ?: true}}," +
            "\"sipEngineChoice\":${q(snapshot.sipEngineChoice)}," +
            "\"linesCount\":${snapshot.lines.size}}}"
    }

    private fun mapCallState(raw: String): String = when (raw.uppercase()) {
        "INCOMING" -> "incoming"
        "RINGING" -> "ringing"
        "DIALING", "CONNECTING", "OUTGOING", "CALLING" -> "outgoing"
        "ACTIVE", "CONNECTED" -> "active"
        "HELD", "HOLDING" -> "held"
        "ENDED", "DISCONNECTED", "DISCONNECTING", "COMPLETED" -> "ended"
        "ERROR", "FAILED" -> "error"
        "IDLE" -> "idle"
        else -> "error"
    }

    private fun mapDirection(raw: String): String? = when (raw.uppercase()) {
        "INCOMING", "RINGING" -> "incoming"
        "DIALING", "CONNECTING", "OUTGOING", "CALLING" -> "outgoing"
        else -> null
    }

    private fun mapRegistration(a: org.evensteven.remotecontrol.SeenAccountSummary): String =
        when (a.registrationState.uppercase()) {
            "REGISTERED", "ONLINE", "OK" -> "registered"
            "REGISTERING", "REFRESHING" -> "registering"
            "ERROR", "FAILED", "FAILURE" -> "failed"
            "DISABLED" -> "disabled"
            else -> if (a.enabled) "unregistered" else "disabled"
        }

    private fun actionResultJson(performed: String, extra: String): String {
        val revision = RemoteControlRegistry.captureSeenOnMain()?.capturedAtMs ?: 0L
        return "{\"ok\":true,\"revision\":\"$revision\",\"emergencyBlocked\":false," +
            "\"performed\":\"$performed\"$extra}"
    }

    private fun act(context: RemoteControlRequestContext): RemoteControlHandlerResult {
        // W3 canonical payload first; fall back to the PR #502 schema
        // actionPayload shape ({op,ref,value,keyCode,dtmf}) sent by the
        // rc-transport es-remote CLI. Both normalize to one request type.
        val parsed = RemoteControlActionPayload.parse(context.envelope.payloadCanonicalJson)
            ?: parseSchemaPayload(context.envelope.payloadCanonicalJson)
            ?: return RemoteControlHandlerResult.Error(
                code = "INVALID_PAYLOAD",
                message = "payload is not a canonical action request"
            )
        // Envelope target wins (guard already emergency-checked it);
        // planner re-checks as defense in depth.
        val request = parsed.copy(
            kind = kindFor(context.envelope.action, parsed.kind),
            targetNumber = context.envelope.targetNumber ?: parsed.targetNumber,
        )
        return when (val exec = RemoteControlRegistry.executeOnMain(request)) {
            is RemoteControlExecution.SeenCaptured ->
                RemoteControlHandlerResult.Result(
                    seenWireJson(exec.snapshot, context.transport)
                )
            is RemoteControlExecution.TapPerformed ->
                RemoteControlHandlerResult.Result(
                    actionResultJson("tap", ",\"nodeId\":\"${escapeJson(exec.nodeId)}\"")
                )
            is RemoteControlExecution.TextPerformed ->
                RemoteControlHandlerResult.Result(
                    actionResultJson("text", ",\"nodeId\":\"${escapeJson(exec.nodeId)}\"")
                )
            is RemoteControlExecution.KeyPerformed ->
                RemoteControlHandlerResult.Result(
                    actionResultJson("key", ",\"key\":\"${escapeJson(exec.key)}\"")
                )
            is RemoteControlExecution.DtmfPerformed ->
                RemoteControlHandlerResult.Result(
                    actionResultJson("dtmf", ",\"nodeId\":\"${escapeJson(exec.nodeId)}\"")
                )
            is RemoteControlExecution.Rejected -> RemoteControlHandlerResult.Error(
                code = errorCodeFor(exec.reason),
                message = "action rejected: ${exec.reason}"
            )
            RemoteControlExecution.Unavailable -> RemoteControlHandlerResult.Error(
                code = "INTERNAL",
                message = "no host registered, semantics root unavailable, or main-thread timeout"
            )
        }
    }

    /** PR #502 schema actionPayload ({op,ref,value,keyCode,dtmf}) → W3 request. */
    private fun parseSchemaPayload(json: String): RemoteControlActionRequest? {
        val obj = try {
            org.json.JSONObject(json)
        } catch (_: Exception) {
            return null
        }
        val op = obj.optString("op")
        return when (op) {
            "tap" -> RemoteControlActionRequest(
                kind = RemoteControlActionKind.TAP,
                targetId = obj.optString("ref").ifBlank { null },
            )
            "text_input", "text" -> RemoteControlActionRequest(
                kind = RemoteControlActionKind.TEXT,
                targetId = obj.optString("ref").ifBlank { null },
                text = if (obj.has("value")) obj.optString("value") else null,
            )
            "key" -> RemoteControlActionRequest(
                kind = RemoteControlActionKind.KEY,
                key = obj.optString("keyCode").ifBlank { null },
            )
            "dtmf" -> RemoteControlActionRequest(
                kind = RemoteControlActionKind.DTMF,
                targetId = obj.optString("ref").ifBlank { null },
                digit = obj.optString("dtmf").firstOrNull(),
            )
            else -> null // long_press/swipe/unknown: no W3 executor yet
        }
    }

    private fun kindFor(envelopeAction: String, payloadKind: RemoteControlActionKind) =
        when (envelopeAction) {
            "action.tap" -> RemoteControlActionKind.TAP
            "action.text" -> RemoteControlActionKind.TEXT
            "action.key" -> RemoteControlActionKind.KEY
            else -> payloadKind
        }

    private fun errorCodeFor(reason: String): String = when (reason) {
        "EMERGENCY_NUMBER" -> "EMERGENCY_NUMBER_BLOCKED"
        "TARGET_NOT_FOUND" -> "REF_NOT_FOUND"
        "TARGET_NOT_CLICKABLE", "TARGET_NOT_EDITABLE" -> "NOT_ENABLED"
        "INVALID_REQUEST" -> "INVALID_PAYLOAD"
        else -> "INVALID_PAYLOAD"
    }

    private fun escapeJson(value: String): String = buildString {
        for (c in value) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\b' -> append("\\b")
                c == '' -> append("\\f")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
    }
}
