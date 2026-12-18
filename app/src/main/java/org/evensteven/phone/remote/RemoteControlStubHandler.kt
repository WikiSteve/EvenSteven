package org.evensteven.phone.remote

import org.evensteven.remotecontrol.RemoteControlHandlerResult
import org.evensteven.remotecontrol.RemoteControlRequestContext
import org.evensteven.remotecontrol.RemoteControlRequestHandler

/**
 * W1 transport placeholder handler (issue #489 fast-build).
 *
 * Action names follow the PR #502 api-schema `actionName` enum.
 * `session.status` is answered for real (transport-derived identity
 * only, per schema); `seen.get` / `action.*` return UNSUPPORTED_ACTION
 * until rc-actions lands the real seen/actions dispatcher (W2/W3).
 * Integration swap point: `RemoteControlAppServer.start(...)` in
 * SipForegroundService takes the handler — replace this stub with the
 * W2/W3 dispatcher there; delete this file then. No transport/auth
 * logic lives here by design. Handler error codes must be schema
 * `errorBody` enum values (pipeline sanitizes anything else).
 */
internal class RemoteControlStubHandler : RemoteControlRequestHandler {
    override fun handle(context: RemoteControlRequestContext): RemoteControlHandlerResult =
        when (context.envelope.action) {
            "session.status", "ping" -> RemoteControlHandlerResult.Result(
                "{\"active\":true,\"controllerLabel\":\"${escapeJson(context.peerLabel)}\"," +
                    "\"transport\":\"${sessionTransportName(context)}\",\"idleTimeoutSec\":300}"
            )
            "seen.get", "action.tap", "action.text", "action.key", "action.long_press",
            "action.swipe", "session.stop", "seen", "act", "dial" ->
                RemoteControlHandlerResult.Error(
                    code = "UNSUPPORTED_ACTION",
                    message = "seen/act dispatcher not yet wired (W2/W3 pending)"
                )
            else -> RemoteControlHandlerResult.Error(
                code = "UNSUPPORTED_ACTION",
                message = "unknown action"
            )
        }

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun sessionTransportName(context: RemoteControlRequestContext): String =
        when (context.transport.name) {
            "TSNET" -> "tsnet"
            else -> "loopback"
        }
}
