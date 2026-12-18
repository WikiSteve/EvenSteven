package org.evensteven.phone.sip

import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalingRouteTest {

    private fun spec(input: SignalingRouteInput): SignalingRoute.Spec =
        (SignalingRoute.resolve(input) as SignalingRoute.Spec)

    private fun refused(input: SignalingRouteInput): Set<String> =
        (SignalingRoute.resolve(input) as SignalingRoute.Refused).fields

    @Test fun ipv4HostWithFieldPort() {
        val spec = spec(
            SignalingRouteInput(domain = "192.168.1.10", port = 5060, transport = SipTransport.UDP)
        )
        assertEquals("192.168.1.10", spec.identityHost)
        assertEquals("192.168.1.10", spec.routeHostBare)
        assertEquals("192.168.1.10", spec.routeHostBracketed)
        assertEquals(5060, spec.routePort)
        assertEquals("192.168.1.10", spec.tlsServerName)
        assertFalse(spec.requiresRelay)
        assertFalse(spec.routeIsIpv6Literal)
    }

    @Test fun hostnameWithFieldPort() {
        val spec = spec(
            SignalingRouteInput(domain = "example.com", port = 5070, transport = SipTransport.UDP)
        )
        assertEquals("example.com", spec.routeHostBare)
        assertEquals("example.com", spec.routeHostBracketed)
        assertEquals(5070, spec.routePort)
        assertEquals("example.com", spec.tlsServerName)
    }

    @Test fun bracketedIpv6WithEmbeddedPort() {
        val spec = spec(
            SignalingRouteInput(domain = "[2001:db8::1]:5061", port = 5061, transport = SipTransport.TLS)
        )
        assertEquals("2001:db8::1", spec.identityHost)
        assertEquals("2001:db8::1", spec.routeHostBare)
        assertEquals("[2001:db8::1]", spec.routeHostBracketed)
        assertEquals(5061, spec.routePort)
        assertEquals("2001:db8::1", spec.tlsServerName)
        assertTrue(spec.routeIsIpv6Literal)
    }

    @Test fun bracketedIpv6WithPortFieldOnly() {
        val spec = spec(
            SignalingRouteInput(domain = "[2001:db8::1]", port = 5061, transport = SipTransport.TLS)
        )
        assertEquals("2001:db8::1", spec.routeHostBare)
        assertEquals("[2001:db8::1]", spec.routeHostBracketed)
        assertEquals(5061, spec.routePort)
    }

    @Test fun sipAndSipsPrefixesAreStrippedCaseInsensitively() {
        val sip = spec(
            SignalingRouteInput(domain = "sip:example.com:5060", port = 5060, transport = SipTransport.UDP)
        )
        assertEquals("example.com", sip.identityHost)
        assertEquals(5060, sip.routePort)

        val sips = spec(
            SignalingRouteInput(domain = "SIPS:example.com", port = 5061, transport = SipTransport.TLS)
        )
        assertEquals("example.com", sips.routeHostBare)
        assertEquals(5061, sips.routePort)
    }

    @Test fun outboundProxyOverridesRouteButNotIdentity() {
        val spec = spec(
            SignalingRouteInput(
                domain = "identity.example",
                port = 5090,
                outboundProxy = "proxy.example:5090",
                transport = SipTransport.TLS,
            )
        )
        assertEquals("identity.example", spec.identityHost)
        assertEquals("proxy.example", spec.routeHostBare)
        assertEquals(5090, spec.routePort)
        assertEquals("proxy.example", spec.tlsServerName)
    }

    @Test fun outboundProxyBracketedIpv6() {
        val spec = spec(
            SignalingRouteInput(
                domain = "identity.example",
                port = 5060,
                outboundProxy = "[2001:db8::2]:5060",
                transport = SipTransport.UDP,
            )
        )
        assertEquals("identity.example", spec.identityHost)
        assertEquals("2001:db8::2", spec.routeHostBare)
        assertEquals("[2001:db8::2]", spec.routeHostBracketed)
        assertTrue(spec.routeIsIpv6Literal)
    }

    @Test fun embeddedPortOnlyWhenNoFieldPort() {
        val spec = spec(
            SignalingRouteInput(domain = "example.com:5070", port = null, transport = SipTransport.UDP)
        )
        assertEquals(5070, spec.routePort)
    }

    @Test fun noPortAnywhereYieldsNullRoutePort() {
        val spec = spec(
            SignalingRouteInput(domain = "example.com", port = null, transport = SipTransport.UDP)
        )
        assertNull(spec.routePort)
    }

    @Test fun conflictingEmbeddedAndFieldPortsRefuseNamingBothFields() {
        assertEquals(
            setOf("port", "domain"),
            refused(
                SignalingRouteInput(domain = "example.com:5070", port = 5080, transport = SipTransport.UDP)
            )
        )
        assertEquals(
            setOf("port", "outboundProxy"),
            refused(
                SignalingRouteInput(
                    domain = "identity.example",
                    port = 5080,
                    outboundProxy = "proxy.example:5070",
                    transport = SipTransport.UDP,
                )
            )
        )
    }

    @Test fun storedTransportParameterIsRejectedNotParsed() {
        assertEquals(
            setOf("domain"),
            refused(
                SignalingRouteInput(
                    domain = "example.com;transport=tcp", port = 5060, transport = SipTransport.UDP
                )
            )
        )
        assertEquals(
            setOf("outboundProxy"),
            refused(
                SignalingRouteInput(
                    domain = "identity.example",
                    port = 5060,
                    outboundProxy = "proxy.example;transport=tcp",
                    transport = SipTransport.UDP,
                )
            )
        )
    }

    @Test fun userinfoIsRejected() {
        assertEquals(
            setOf("domain"),
            refused(
                SignalingRouteInput(domain = "alice@example.com", port = 5060, transport = SipTransport.UDP)
            )
        )
        assertEquals(
            setOf("outboundProxy"),
            refused(
                SignalingRouteInput(
                    domain = "identity.example",
                    port = 5060,
                    outboundProxy = "sip:bob@proxy.example",
                    transport = SipTransport.UDP,
                )
            )
        )
    }

    @Test fun unbracketedIpv6IsRejected() {
        assertEquals(
            setOf("domain"),
            refused(
                SignalingRouteInput(domain = "2001:db8::1", port = 5060, transport = SipTransport.UDP)
            )
        )
    }

    @Test fun invalidPortsAreRejected() {
        assertEquals(
            setOf("domain"),
            refused(
                SignalingRouteInput(domain = "example.com:99999", port = null, transport = SipTransport.UDP)
            )
        )
        assertEquals(
            setOf("port"),
            refused(
                SignalingRouteInput(domain = "example.com", port = 0, transport = SipTransport.UDP)
            )
        )
    }

    @Test fun blankDomainIsRejected() {
        assertEquals(
            setOf("domain"),
            refused(SignalingRouteInput(domain = " ", port = 5060, transport = SipTransport.UDP))
        )
    }

    @Test fun requiresRelayComesOnlyFromTheFlag() {
        val publicHostFlagged = spec(
            SignalingRouteInput(
                domain = "example.com", port = 5060, transport = SipTransport.UDP,
                useEmbeddedTailscale = true,
            )
        )
        assertTrue(publicHostFlagged.requiresRelay)

        val tailnetLookingDomainUnflagged = spec(
            SignalingRouteInput(domain = "pbx.example.ts.net", port = 5060, transport = SipTransport.UDP)
        )
        assertFalse(tailnetLookingDomainUnflagged.requiresRelay)

        val tailnetLookingProxyUnflagged = spec(
            SignalingRouteInput(
                domain = "example.com", port = 5060, outboundProxy = "pbx.example.ts.net",
                transport = SipTransport.UDP,
            )
        )
        assertFalse(tailnetLookingProxyUnflagged.requiresRelay)
    }

    @Test fun sipAccountAdapterCarriesStoredFields() {
        val account = SipAccount(
            displayName = "Alice", username = "alice", password = "secret",
            domain = "proxy.example", port = 5090, outboundProxy = "",
            transport = SipTransport.TLS, useEmbeddedTailscale = true,
            registerExpirySec = 180, keepAliveIntervalSec = 25,
        )
        val spec = spec(account.toSignalingRouteInput())
        assertEquals("proxy.example", spec.routeHostBare)
        assertEquals(5090, spec.routePort)
        assertTrue(spec.requiresRelay)
        // The SipAccount resolve overload agrees with the input form.
        assertEquals(
            SignalingRoute.resolve(account.toSignalingRouteInput()),
            SignalingRoute.resolve(account),
        )
    }

    // ------------------------------------------------ signaling proxy (issue #52)

    @Test fun absentSignalingProxyYieldsNullProxy() {
        val spec = spec(
            SignalingRouteInput(domain = "example.com", port = 5060, transport = SipTransport.TLS)
        )
        assertNull(spec.proxy)
    }

    @Test fun noneProxyIgnoresOtherProxyFields() {
        val spec = spec(
            SignalingRouteInput(
                domain = "example.com", port = 5060, transport = SipTransport.TLS,
                signalingProxyType = SignalingProxyType.NONE,
                signalingProxyHost = "not a host!",
                signalingProxyPort = 0,
                signalingProxyUsername = "",
                signalingProxyAuthRequired = true,
            )
        )
        assertNull(spec.proxy)
    }

    @Test fun socks5HostOnlyDefaultsToPort1080() {
        val spec = spec(
            SignalingRouteInput(
                domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                signalingProxyType = SignalingProxyType.SOCKS5,
                signalingProxyHost = "socks.example",
                signalingProxyUsername = "socks-user",
                signalingProxyAuthRequired = true,
            )
        )
        assertEquals(
            SignalingProxySpec(
                type = SignalingProxyType.SOCKS5,
                hostBare = "socks.example",
                port = 1080,
                username = "socks-user",
                authRequired = true,
            ),
            spec.proxy,
        )
        val explicitPort = spec(
            SignalingRouteInput(
                domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                signalingProxyType = SignalingProxyType.SOCKS5,
                signalingProxyHost = "socks.example",
                signalingProxyPort = 1082,
            )
        )
        assertEquals(1082, explicitPort.proxy?.port)
    }

    @Test fun socks5EmbeddedPortWinsWhenNoFieldPortAndEqualPortsAgree() {
        val embeddedOnly = spec(
            SignalingRouteInput(
                domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                signalingProxyType = SignalingProxyType.SOCKS5,
                signalingProxyHost = "socks.example:1081",
            )
        )
        assertEquals("socks.example", embeddedOnly.proxy?.hostBare)
        assertEquals(1081, embeddedOnly.proxy?.port)

        val equal = spec(
            SignalingRouteInput(
                domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                signalingProxyType = SignalingProxyType.SOCKS5,
                signalingProxyHost = "socks.example:1081",
                signalingProxyPort = 1081,
            )
        )
        assertEquals(1081, equal.proxy?.port)
    }

    @Test fun socks5ConflictingEmbeddedAndFieldPortsRefuseNamingBothFields() {
        assertEquals(
            setOf("signalingProxyPort", "signalingProxyHost"),
            refused(
                SignalingRouteInput(
                    domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                    signalingProxyType = SignalingProxyType.SOCKS5,
                    signalingProxyHost = "socks.example:1081",
                    signalingProxyPort = 1082,
                )
            ),
        )
    }

    @Test fun socks5BadHostOrPortRefusesNamingField() {
        assertEquals(
            setOf("signalingProxyPort"),
            refused(
                SignalingRouteInput(
                    domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                    signalingProxyType = SignalingProxyType.SOCKS5,
                    signalingProxyHost = "socks.example",
                    signalingProxyPort = 0,
                )
            ),
        )
        assertEquals(
            setOf("signalingProxyPort"),
            refused(
                SignalingRouteInput(
                    domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                    signalingProxyType = SignalingProxyType.SOCKS5,
                    signalingProxyHost = "socks.example",
                    signalingProxyPort = 99999,
                )
            ),
        )
        for (badHost in listOf("", "not a host!", "user@socks.example", "socks.example:99999", "socks.example;transport=tcp")) {
            assertEquals(
                badHost,
                setOf("signalingProxyHost"),
                refused(
                    SignalingRouteInput(
                        domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                        signalingProxyType = SignalingProxyType.SOCKS5,
                        signalingProxyHost = badHost,
                    )
                ),
            )
        }
    }

    @Test fun socks5AuthRequiredWithBlankUsernameRefusesNamingUsername() {
        assertEquals(
            setOf("signalingProxyUsername"),
            refused(
                SignalingRouteInput(
                    domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                    signalingProxyType = SignalingProxyType.SOCKS5,
                    signalingProxyHost = "socks.example",
                    signalingProxyUsername = " ",
                    signalingProxyAuthRequired = true,
                )
            ),
        )
    }

    @Test fun tlsServerNameStaysRouteHostWhenProxyPresent() {
        val spec = spec(
            SignalingRouteInput(
                domain = "registrar.example", port = 5061, transport = SipTransport.TLS,
                signalingProxyType = SignalingProxyType.SOCKS5,
                signalingProxyHost = "socks.example",
            )
        )
        assertEquals("registrar.example", spec.routeHostBare)
        assertEquals("registrar.example", spec.tlsServerName)
        assertEquals("socks.example", spec.proxy?.hostBare)
    }

    @Test fun outboundProxyIsNeverReinterpretedAsSignalingProxy() {
        val spec = spec(
            SignalingRouteInput(
                domain = "identity.example",
                port = 5090,
                outboundProxy = "sip-proxy.example:5090",
                transport = SipTransport.TLS,
            )
        )
        assertEquals("sip-proxy.example", spec.routeHostBare)
        assertEquals("sip-proxy.example", spec.tlsServerName)
        assertNull(spec.proxy)
    }

    @Test fun sipAccountAdapterCarriesSignalingProxyWithoutPassword() {
        val account = SipAccount(
            displayName = "Alice", username = "alice", password = "secret",
            domain = "registrar.example", port = 5061, outboundProxy = "",
            signalingProxyType = SignalingProxyType.SOCKS5,
            signalingProxyHost = "socks.example:1081",
            signalingProxyPort = null,
            signalingProxyUsername = "socks-user",
            signalingProxyPassword = "PROXY_PASS_SENTINEL",
            signalingProxyAuthRequired = true,
            transport = SipTransport.TLS,
        )
        val spec = spec(account.toSignalingRouteInput())
        assertEquals(
            SignalingProxySpec(
                type = SignalingProxyType.SOCKS5,
                hostBare = "socks.example",
                port = 1081,
                username = "socks-user",
                authRequired = true,
            ),
            spec.proxy,
        )
        assertFalse(spec.proxy.toString().contains("PROXY_PASS_SENTINEL"))
        assertEquals("registrar.example", spec.tlsServerName)
    }

    @Test fun hostClassClassifiesWithoutReturningTheHost() {
        assertEquals("loopback", SignalingRoute.hostClass("localhost"))
        assertEquals("loopback", SignalingRoute.hostClass("127.0.0.1"))
        assertEquals("loopback", SignalingRoute.hostClass("127.1.2.3"))
        assertEquals("loopback", SignalingRoute.hostClass("::1"))
        assertEquals("ipv4", SignalingRoute.hostClass("192.168.1.10"))
        assertEquals("ipv6", SignalingRoute.hostClass("2001:db8::1"))
        assertEquals("ipv6", SignalingRoute.hostClass("[2001:db8::1]"))
        assertEquals("fqdn", SignalingRoute.hostClass("socks-proxy.example"))
        assertEquals("unknown", SignalingRoute.hostClass(""))
        assertEquals("unknown", SignalingRoute.hostClass("not a host!"))
        assertEquals("unknown", SignalingRoute.hostClass("999.999.999.999"))
    }

    // ------------------------------------------------ dropped/clamped attribution

    @Test fun linphoneAlwaysDropsKeepAliveAndClampsOutOfRangeExpiry() {
        val defaults = SignalingRouteInput(
            domain = "example.com", registerExpirySec = 180, keepAliveIntervalSec = 25,
            displayName = "Alice",
        )
        assertEquals(
            setOf("keepAliveIntervalSec", "registerExpirySec"),
            SignalingRoute.droppedOrClampedFields(defaults, SipEngineKind.LINPHONE),
        )
        assertEquals(
            setOf("keepAliveIntervalSec"),
            SignalingRoute.droppedOrClampedFields(
                defaults.copy(registerExpirySec = 120), SipEngineKind.LINPHONE
            ),
        )
        assertEquals(
            setOf("keepAliveIntervalSec"),
            SignalingRoute.droppedOrClampedFields(
                defaults.copy(registerExpirySec = 60), SipEngineKind.LINPHONE
            ),
        )
        assertEquals(
            setOf("keepAliveIntervalSec", "registerExpirySec"),
            SignalingRoute.droppedOrClampedFields(
                defaults.copy(registerExpirySec = 59), SipEngineKind.LINPHONE
            ),
        )
    }

    @Test fun baresipDropsDisplayNameOnlyUntilCarried() {
        val named = SignalingRouteInput(
            domain = "example.com", registerExpirySec = 180, keepAliveIntervalSec = 25,
            displayName = "Alice",
        )
        assertEquals(
            setOf("displayName"),
            SignalingRoute.droppedOrClampedFields(named, SipEngineKind.BARESIP),
        )
        assertEquals(
            emptySet<String>(),
            SignalingRoute.droppedOrClampedFields(named.copy(displayName = " "), SipEngineKind.BARESIP),
        )
        // Relay requirement is a refusal handled by the engine, not attribution.
        assertEquals(
            emptySet<String>(),
            SignalingRoute.droppedOrClampedFields(
                named.copy(displayName = "", useEmbeddedTailscale = true), SipEngineKind.BARESIP
            ),
        )
    }
}
