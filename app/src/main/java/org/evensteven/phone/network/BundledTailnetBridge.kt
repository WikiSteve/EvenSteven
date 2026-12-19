package org.evensteven.phone.network

import org.evensteven.feature.TailnetBridge
import org.evensteven.tsbridge.RelayEventCallback
import org.evensteven.tsbridge.StatusCallback
import org.evensteven.tsbridge.Tsbridge

/** Adapter for the current bundled AAR. Only this file references gomobile types. */
internal class BundledTailnetBridge : TailnetBridge {
    override fun start(
        stateDirectory: String,
        hostname: String,
        authKey: String,
        controlUrl: String,
        listener: TailnetBridge.Listener
    ) {
        Tsbridge.start(stateDirectory, hostname, authKey, controlUrl, object : StatusCallback {
            override fun onStateChanged(state: String?, ip: String?, loginURL: String?, detail: String?) {
                listener.onStateChanged(state, ip, loginURL, detail)
            }

            override fun onLog(line: String?) = listener.onLog(line)
        })
    }

    override fun updateInterfaces(json: String) { Tsbridge.updateInterfaces(json) }
    override fun ensureSipRelay(host: String, port: Long, transport: String, caCertPath: String): Long =
        Tsbridge.ensureSipRelay(host, port, transport, caCertPath)
    override fun ensureRemoteControlRelay(localPort: Long, tailnetPort: Long, requiredTag: String): Long =
        Tsbridge.ensureRemoteControlRelay(localPort, tailnetPort, requiredTag)
    override fun stopRemoteControlRelay() { Tsbridge.stopRemoteControlRelay() }
    override fun ensureSocksSipRelay(
        proxyHost: String, proxyPort: Long, proxyUser: String, proxyPass: String, proxyTls: Boolean,
        host: String, port: Long, caCertPath: String
    ): Long = Tsbridge.ensureSocksRelay(proxyHost, proxyPort, proxyUser, proxyPass, proxyTls, host, port, caCertPath)
    override fun sipRelayToken(host: String, port: Long, transport: String): String =
        Tsbridge.sipRelayToken(host, port, transport) ?: ""
    override fun socksRelayToken(
        proxyHost: String, proxyPort: Long, proxyUser: String, proxyTls: Boolean, host: String, port: Long
    ): String = Tsbridge.socksRelayToken(proxyHost, proxyPort, proxyUser, proxyTls, host, port) ?: ""
    override fun socksTurnRelayToken(
        proxyHost: String, proxyPort: Long, proxyUser: String, proxyTls: Boolean,
        host: String, port: Long,
        turnHost: String, turnPort: Long, turnTransport: String
    ): String = Tsbridge.socksTurnRelayToken(
        proxyHost, proxyPort, proxyUser, proxyTls, host, port, turnHost, turnPort, turnTransport
    ) ?: ""
    override fun ensureSocksTurnSipRelay(
        proxyHost: String, proxyPort: Long, proxyUser: String, proxyPass: String, proxyTls: Boolean,
        host: String, port: Long,
        turnHost: String, turnPort: Long, turnUser: String, turnPass: String, turnRealm: String,
        turnTransport: String, caCertPath: String
    ): Long = Tsbridge.ensureSocksTurnRelay(
        proxyHost, proxyPort, proxyUser, proxyPass, proxyTls,
        host, port,
        turnHost, turnPort, turnUser, turnPass, turnRealm, turnTransport, caCertPath
    )
    override fun rebindSocksTurnRelays() { Tsbridge.rebindSocksTurnRelays() }
    override fun setRelayEventListener(listener: TailnetBridge.RelayEventListener?) {
        if (listener == null) {
            Tsbridge.setRelayEventCallback(null)
            return
        }
        Tsbridge.setRelayEventCallback(object : RelayEventCallback {
            override fun onRelayRebound(key: String?) {
                listener.onRelayRebound(key.orEmpty())
            }

            override fun onRelayMediaFailed(key: String?, reason: String?) {
                listener.onRelayMediaFailed(key.orEmpty(), reason.orEmpty())
            }
        })
    }
    override fun turnRelayStats(): String = Tsbridge.turnRelayStats().orEmpty().ifBlank { "{}" }
    override fun rebindRelays() { Tsbridge.rebindRelays() }
    override fun stop() { Tsbridge.stop() }
    override fun logout() { Tsbridge.logout() }
}
