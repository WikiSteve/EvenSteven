package org.evensteven.phone.network

import org.evensteven.feature.TailnetBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [SocksTurnRelayController] (the SOCKS5+TURN network-plugin
 * controller inside [EmbeddedTailscaleManager]).
 *
 * Proves:
 * - works independently of embedded Tailscale (`tsnet`) state;
 * - registers the default network monitor & relay event listener whenever
 *   SOCKS5+TURN relays are active, and keeps the monitor alive even when
 *   embedded Tailscale is OFF;
 * - Wi-Fi <-> LTE / link-address / loss-recovery transitions call
 *   `rebindSocksTurnRelays()` even when Tailnet is OFF, while ignoring the
 *   initial `onAvailable` fired at callback registration time;
 * - `onRelayRebound` and `onRelayMediaFailed` dispatch cleanly through the
 *   main-thread poster;
 * - fails closed on absent bridge or invalid parameters without touching the
 *   native bridge or leaking credentials.
 */
class SocksTurnRelayControllerTest {

    private class FakeTailnetBridge : TailnetBridge {
        data class SocksTurnCall(
            val proxyHost: String,
            val proxyPort: Long,
            val proxyUser: String,
            val proxyPass: String,
            val proxyTls: Boolean,
            val host: String,
            val port: Long,
            val turnHost: String,
            val turnPort: Long,
            val turnUser: String,
            val turnPass: String,
            val turnRealm: String,
            val turnTransport: String,
            val caCertPath: String,
        )

        var nextSocksPort: Long = 5099L
        var nextSocksTurnPort: Long = 5123L
        var statsJson: String = """{"allocationsTotal":2,"allocationsActive":1,"withdrawalsTotal":1,"failuresTotal":0}"""
        val socksTurnCalls = mutableListOf<SocksTurnCall>()
        var rebindSocksTurnCount = 0
        var listenerSetCount = 0
        var relayListener: TailnetBridge.RelayEventListener? = null

        override fun start(
            stateDirectory: String,
            hostname: String,
            authKey: String,
            controlUrl: String,
            listener: TailnetBridge.Listener,
        ) = Unit

        override fun updateInterfaces(json: String) = Unit
        override fun ensureSipRelay(host: String, port: Long, transport: String, caCertPath: String): Long = -1L
        override fun ensureSocksSipRelay(
            proxyHost: String,
            proxyPort: Long,
            proxyUser: String,
            proxyPass: String,
            proxyTls: Boolean,
            host: String,
            port: Long,
            caCertPath: String,
        ): Long = nextSocksPort

        override fun ensureSocksTurnSipRelay(
            proxyHost: String,
            proxyPort: Long,
            proxyUser: String,
            proxyPass: String,
            proxyTls: Boolean,
            host: String,
            port: Long,
            turnHost: String,
            turnPort: Long,
            turnUser: String,
            turnPass: String,
            turnRealm: String,
            turnTransport: String,
            caCertPath: String,
        ): Long {
            socksTurnCalls += SocksTurnCall(
                proxyHost, proxyPort, proxyUser, proxyPass, proxyTls,
                host, port, turnHost, turnPort, turnUser, turnPass,
                turnRealm, turnTransport, caCertPath,
            )
            return nextSocksTurnPort
        }

        override fun rebindSocksTurnRelays() {
            rebindSocksTurnCount++
        }

        override fun setRelayEventListener(listener: TailnetBridge.RelayEventListener?) {
            listenerSetCount++
            relayListener = listener
        }

        override fun turnRelayStats(): String = statsJson
        override fun rebindRelays() = Unit
        override fun stop() = Unit
        override fun logout() = Unit

        // #489 W5 relay surface (not exercised by SOCKS tests).
        override fun ensureRemoteControlRelay(
            localPort: Long,
            tailnetPort: Long,
            requiredTag: String,
        ): Long = -1L

        override fun stopRemoteControlRelay() = Unit
    }

    @Test
    fun absentBridgeFailsClosedWithoutInstantiatingBridge() {
        var providerCalls = 0
        var monitorCalls = 0
        val controller = SocksTurnRelayController(
            bridgeDelivered = false,
            bridgeProvider = { providerCalls++; error("must not instantiate bridge") },
            caCertPathProvider = { "" },
            ensureNetworkMonitor = { monitorCalls++ },
            mainPoster = { it.run() },
        )

        assertNull(
            controller.ensureSocksTurnSipRelay(
                proxyHost = "socks.example", proxyPort = 443, proxyUser = "u", proxyPass = "SECRET_P",
                proxyTls = true, remoteHost = "sip.example", remotePort = 5061,
                turnHost = "turn.example", turnPort = 443, turnUser = "tu", turnPass = "SECRET_T",
                turnRealm = "turn.example", turnTransport = "TLS",
            )
        )
        assertEquals(0, providerCalls)
        assertEquals(0, monitorCalls)
        assertFalse(controller.hasActiveRelays)
        assertEquals("{}", controller.turnRelayStats())
    }

    @Test
    fun invalidParametersFailClosedWithoutCallingBridge() {
        val bridge = FakeTailnetBridge()
        var monitorCalls = 0
        val controller = SocksTurnRelayController(
            bridgeDelivered = true,
            bridgeProvider = { bridge },
            caCertPathProvider = { "" },
            ensureNetworkMonitor = { monitorCalls++ },
            mainPoster = { it.run() },
        )

        assertNull(
            controller.ensureSocksTurnSipRelay(
                "", 443, "u", "p", true, "sip.example", 5061,
                "turn.example", 443, "tu", "tp", "", "TLS",
            )
        )
        assertNull(
            controller.ensureSocksTurnSipRelay(
                "socks.example", 443, "u", "p", true, "sip.example", 5061,
                "", 443, "tu", "tp", "", "TLS",
            )
        )
        assertNull(
            controller.ensureSocksTurnSipRelay(
                "socks.example", 443, "u", "p", true, "sip.example", 5061,
                "turn.example", 0, "tu", "tp", "", "TLS",
            )
        )
        assertNull(
            controller.ensureSocksTurnSipRelay(
                "socks.example", 443, "u", "p", true, "sip.example", 5061,
                "turn.example", 443, "tu", "tp", "", "QUIC",
            )
        )
        assertTrue(bridge.socksTurnCalls.isEmpty())
        assertEquals(0, monitorCalls)
        assertFalse(controller.hasActiveRelays)
    }

    @Test
    fun activeSocksTurnMonitorsNetworkAndRebindsOnTransitionsEvenWithTailnetOff() {
        val bridge = FakeTailnetBridge()
        var monitorCalls = 0
        val posted = mutableListOf<Runnable>()
        val rebounds = mutableListOf<String>()
        val failures = mutableListOf<Pair<String, String>>()

        val controller = SocksTurnRelayController(
            bridgeDelivered = true,
            bridgeProvider = { bridge },
            caCertPathProvider = { "/tmp/sip-lab-ca.pem" },
            ensureNetworkMonitor = { monitorCalls++ },
            mainPoster = { posted += it },
            onSocksTurnRebound = { rebounds += it },
            onSocksTurnMediaFailed = { k, r -> failures += k to r },
        )

        val port = controller.ensureSocksTurnSipRelay(
            proxyHost = "socks-tls.example", proxyPort = 443, proxyUser = "u", proxyPass = "PROXY_PASS",
            proxyTls = true, remoteHost = "sip.example", remotePort = 5061,
            turnHost = "turn.example", turnPort = 443, turnUser = "tu", turnPass = "TURN_PASS",
            turnRealm = "turn.example", turnTransport = "tls",
        )
        assertEquals(5123, port)
        assertEquals(1, monitorCalls)
        assertEquals(1, bridge.listenerSetCount)
        assertTrue(controller.hasActiveRelays)
        // Monitor MUST stay registered even when embeddedTailscaleEnabled == false.
        assertTrue(controller.shouldKeepNetworkMonitor(embeddedTailscaleEnabled = false))

        val call = bridge.socksTurnCalls.single()
        assertTrue(call.proxyTls)
        assertEquals("TLS", call.turnTransport)
        assertEquals("/tmp/sip-lab-ca.pem", call.caCertPath)

        // Initial onAvailable + onLinkPropertiesChanged on Wi-Fi must NOT spuriously rebind.
        controller.onNetworkAvailable("wifi-net")
        controller.onLinkPropertiesChanged("wifi-net", setOf("10.0.0.5"))
        assertEquals(0, bridge.rebindSocksTurnCount)

        // Transition Wi-Fi -> LTE triggers rebindSocksTurnRelays() (even with Tailnet OFF).
        controller.onNetworkAvailable("lte-net")
        assertEquals(1, bridge.rebindSocksTurnCount)
        // First link properties on new network does not double-rebind.
        controller.onLinkPropertiesChanged("lte-net", setOf("100.64.1.2"))
        assertEquals(1, bridge.rebindSocksTurnCount)

        // IP address change on the same network triggers rebind.
        controller.onLinkPropertiesChanged("lte-net", setOf("100.64.2.9"))
        assertEquals(2, bridge.rebindSocksTurnCount)

        // Loss followed by reconnect triggers rebind.
        controller.onNetworkLost("lte-net")
        controller.onNetworkAvailable("lte-net")
        assertEquals(3, bridge.rebindSocksTurnCount)

        // Bridge relay events dispatch through mainPoster.
        bridge.relayListener?.onRelayRebound("socksturn:key-1")
        bridge.relayListener?.onRelayMediaFailed("socksturn:key-1", "refresh-failed")
        assertTrue(rebounds.isEmpty())
        assertTrue(failures.isEmpty())
        posted.forEach { it.run() }
        assertEquals(listOf("socksturn:key-1"), rebounds)
        assertEquals(listOf("socksturn:key-1" to "refresh-failed"), failures)

        assertEquals(bridge.statsJson, controller.turnRelayStats())
    }
}
