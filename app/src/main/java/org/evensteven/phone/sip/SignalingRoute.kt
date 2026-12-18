package org.evensteven.phone.sip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipTransport

/**
 * Resolved required signaling-proxy endpoint (issue #52, staging only).
 *
 * [SignalingProxySpec] carries no password: credentials beyond the username
 * are a dialer-layer concern, resolved at the engine edge from the stored
 * account when (and if) a dialer exists. [port] is always resolved: the
 * explicit field port, else an embedded host-string port, else the SOCKS5
 * default port 1080.
 *
 * NOT YET DIALED: no engine consumes this spec to open a connection today.
 * Naming it must never be mistaken for enforcement; engines refuse
 * proxy-required accounts until a dialer is implemented.
 */
data class SignalingProxySpec(
    val type: SignalingProxyType,
    val hostBare: String,
    val port: Int,
    val username: String,
    val authRequired: Boolean,
)

/**
 * Account fields that describe a signaling route, as plain inputs.
 *
 * Mirrors the [SipAccount] fields of the same names. [port] is nullable here
 * (unlike `SipAccount.port`, which always carries a value) so a pure caller
 * can express "no field port set"; the [SipAccount] adapter below always
 * passes the stored value. The remaining fields exist only for
 * dropped/clamped attribution (see [SignalingRoute.droppedOrClampedFields]).
 *
 * The `signalingProxy*` fields describe the required network SOCKS5 hop
 * (issue #52), separate from the SIP [outboundProxy]. There is deliberately
 * no proxy password input: passwords stay out of the pure descriptor.
 */
data class SignalingRouteInput(
    val domain: String,
    val port: Int? = null,
    val outboundProxy: String = "",
    val signalingProxyType: SignalingProxyType = SignalingProxyType.NONE,
    val signalingProxyHost: String = "",
    val signalingProxyPort: Int? = null,
    val signalingProxyUsername: String = "",
    val signalingProxyAuthRequired: Boolean = false,
    val transport: SipTransport = SipTransport.UDP,
    val useEmbeddedTailscale: Boolean = false,
    val registerExpirySec: Int = 180,
    val keepAliveIntervalSec: Int = 25,
    val displayName: String = "",
)

/**
 * Pure signaling-route descriptor (issue #51, fixes A+B+C-lite).
 *
 * One parser for the route implied by a stored account, consumed by
 * LinphoneEngine, the EvenStevenApp relay lambda and BaresipSipEngine, so
 * the three call sites cannot disagree about host/port/transport again.
 * Pure JVM like SipTarget/EngineSelection: no Android imports.
 *
 * Decisions encoded here:
 * - Port precedence: an embedded string port and the `port` field both set
 *   and different refuses the account ([Refused] naming `port` plus
 *   the route-source field, `domain` or `outboundProxy`). Equal values are
 *   fine; embedded-only or field-only yields that port; neither yields a
 *   null [Spec.routePort], which rendering sites render as the transport
 *   default. Refusal (not silent choice) mirrors the SipAccountRecords
 *   unknown-value precedent.
 * - `requiresRelay` is exactly `useEmbeddedTailscale`. No domain/tailnet
 *   heuristic lives here; Linphone's pre-existing implicit-tailnet relay
 *   probe keeps its current behavior outside this descriptor.
 * - [Spec.identityHost] is the parsed bare host of `domain`. A non-blank
 *   `outboundProxy` overrides only the route host (and its embedded port);
 *   it never changes identity, and it never overrides transport: a
 *   `;transport=...` parameter in either string is rejected, not parsed
 *   (this kills the old duplicate-transport-parameter rendering).
 * - [Spec.tlsServerName] is [Spec.routeHostBare]: carried so the SOCKS/TLS
 *   work (#52) can bind verification to it. It is never derived from the
 *   required network-proxy host (see the `signalingProxy*` bullet below).
 * - A required signaling proxy (`signalingProxyType == SOCKS5`, issue #52)
 *   resolves into [Spec.proxy] and nothing else: it never overrides the SIP
 *   route host/port, [Spec.identityHost] or [Spec.tlsServerName], and the
 *   TLS server name stays the route host. `NONE` yields a null proxy and
 *   ignores every other proxy field. Parsing mirrors the route parser: an
 *   embedded port in the proxy host string and the `signalingProxyPort`
 *   field both set and different refuses the account, naming both fields;
 *   the resolved port is the field port, else the embedded port, else 1080.
 *   Bad proxy host/port refuse naming `signalingProxyHost` /
 *   `signalingProxyPort`; `signalingProxyAuthRequired` with a blank username
 *   refuses naming `signalingProxyUsername` (no silent no-auth fallback for
 *   the future dialer). The proxy password is not carried here. The spec is
 *   NOT YET DIALED staging: engines must refuse proxy-required accounts
 *   until a dialer exists, never fall back to a direct connection.
 * - Bracketed IPv6 parses into bare + bracketed spec forms. Whether an
 *   engine can use an IPv6 literal is an engine-site decision (Linphone
 *   disables IPv6 core-wide and refuses there; Baresip carries it).
 * - Refusals name fields only. Engines must log field names, never the
 *   stored host/port values behind them.
 */
object SignalingRoute {

    data class Spec(
        val identityHost: String,
        val routeHostBare: String,
        val routeHostBracketed: String,
        val routePort: Int?,
        val transport: SipTransport,
        val tlsServerName: String,
        val requiresRelay: Boolean,
        val proxy: SignalingProxySpec? = null,
    ) : Result {
        /** True when the route host is an IPv6 literal (bare form holds ':'). */
        val routeIsIpv6Literal: Boolean get() = routeHostBare.contains(':')
    }

    /**
     * [fields] are SipAccount field names only (`domain`, `outboundProxy`,
     * `port`, `signalingProxyHost`, `signalingProxyPort`,
     * `signalingProxyUsername`).
     */
    data class Refused(val fields: Set<String>) : Result

    sealed interface Result

    fun resolve(input: SignalingRouteInput): Result {
        if (input.port != null && input.port !in 1..65535) {
            return Refused(setOf("port"))
        }
        val domainParsed = parseHostPort(input.domain) ?: return Refused(setOf("domain"))
        val useProxy = input.outboundProxy.isNotBlank()
        val routeField = if (useProxy) "outboundProxy" else "domain"
        val routeParsed = if (useProxy) {
            parseHostPort(input.outboundProxy) ?: return Refused(setOf("outboundProxy"))
        } else {
            domainParsed
        }
        val embeddedPort = routeParsed.embeddedPort
        val fieldPort = input.port
        if (embeddedPort != null && fieldPort != null && embeddedPort != fieldPort) {
            return Refused(setOf("port", routeField))
        }
        val routeHostBare = routeParsed.hostBare
        val proxy: SignalingProxySpec? = when (input.signalingProxyType) {
            SignalingProxyType.NONE -> null
            SignalingProxyType.SOCKS5 -> {
                val proxyFieldPort = input.signalingProxyPort
                if (proxyFieldPort != null && proxyFieldPort !in 1..65535) {
                    return Refused(setOf("signalingProxyPort"))
                }
                val proxyParsed = parseHostPort(input.signalingProxyHost)
                    ?: return Refused(setOf("signalingProxyHost"))
                if (
                    proxyParsed.embeddedPort != null && proxyFieldPort != null &&
                    proxyParsed.embeddedPort != proxyFieldPort
                ) {
                    return Refused(setOf("signalingProxyPort", "signalingProxyHost"))
                }
                if (input.signalingProxyAuthRequired && input.signalingProxyUsername.isBlank()) {
                    return Refused(setOf("signalingProxyUsername"))
                }
                SignalingProxySpec(
                    type = SignalingProxyType.SOCKS5,
                    hostBare = proxyParsed.hostBare,
                    // Resolved: explicit field port, else embedded, else 1080.
                    port = proxyFieldPort ?: proxyParsed.embeddedPort ?: 1080,
                    username = input.signalingProxyUsername,
                    authRequired = input.signalingProxyAuthRequired,
                )
            }
        }
        return Spec(
            identityHost = domainParsed.hostBare,
            routeHostBare = routeHostBare,
            routeHostBracketed = if (routeParsed.bracketed || routeHostBare.contains(':')) {
                "[$routeHostBare]"
            } else {
                routeHostBare
            },
            routePort = embeddedPort ?: fieldPort,
            transport = input.transport,
            tlsServerName = routeHostBare,
            requiresRelay = input.useEmbeddedTailscale,
            proxy = proxy,
        )
    }

    fun resolve(account: SipAccount): Result = resolve(account.toSignalingRouteInput())

    /**
     * Best-effort attribution (fix C-lite, logging only): names of account
     * fields this engine does not apply as stored. Never causes a refusal.
     *
     * - Linphone: `keepAliveIntervalSec` always (per-account value is ignored
     *   for the global keepalive period), plus `registerExpirySec` when the
     *   stored value is outside the 60..120 clamp Linphone applies.
     * - Baresip: `displayName` when non-blank, because `toNative` carries no
     *   display-name field today. `registerExpirySec`/`keepAliveIntervalSec`
     *   are carried raw, and `useEmbeddedTailscale` is handled by refusal in
     *   the engine, not by attribution.
     */
    fun droppedOrClampedFields(input: SignalingRouteInput, engineKind: SipEngineKind): Set<String> =
        when (engineKind) {
            SipEngineKind.LINPHONE -> buildSet {
                add("keepAliveIntervalSec")
                if (input.registerExpirySec !in 60..120) add("registerExpirySec")
            }
            SipEngineKind.BARESIP -> buildSet {
                if (input.displayName.isNotBlank()) add("displayName")
            }
        }

    fun droppedOrClampedFields(account: SipAccount, engineKind: SipEngineKind): Set<String> =
        droppedOrClampedFields(account.toSignalingRouteInput(), engineKind)

    /**
     * Logging-only host classification (issue #52, fix F3): returns one of
     * `loopback`, `ipv4`, `ipv6`, `fqdn` or `unknown` for a bare host, and
     * never returns the host itself, so callers may log the class without
     * leaking the stored host value. Bracketed IPv6 input is unbracketed
     * for classification; anything malformed is `unknown`.
     */
    fun hostClass(host: String): String {
        val bare = host.trim().removeSurrounding("[", "]")
        if (bare.isEmpty()) return "unknown"
        if (bare.equals("localhost", ignoreCase = true) || bare == "::1") return "loopback"
        if (':' in bare) {
            return if (bare.all { it.isDigit() || it in "abcdefABCDEF:." }) "ipv6" else "unknown"
        }
        val parts = bare.split(".")
        if (parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } }) {
            val octets = parts.mapNotNull { it.toIntOrNull() }
            if (octets.size == 4 && octets.all { it in 0..255 }) {
                return if (octets[0] == 127) "loopback" else "ipv4"
            }
            return "unknown"
        }
        val validHostname = bare.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
        return if (validHostname && bare.any { it.isLetter() }) "fqdn" else "unknown"
    }

    private data class ParsedHost(
        val hostBare: String,
        val bracketed: Boolean,
        val embeddedPort: Int?,
    )

    /**
     * Mirror of the SipTarget host parser, tightened for stored route
     * strings: strips a case-insensitive `sip:`/`sips:` scheme, accepts
     * bracketed IPv6 with optional `:port` and hostname/IPv4 with optional
     * `:port`, and rejects `;params`, userinfo (`@`), unbracketed IPv6
     * (more than one colon), bad ports and illegal host characters.
     * Returns null on any rejection; the caller names the field.
     */
    private fun parseHostPort(raw: String): ParsedHost? {
        var text = raw.trim()
        when {
            text.startsWith("sips:", ignoreCase = true) -> text = text.substring(5)
            text.startsWith("sip:", ignoreCase = true) -> text = text.substring(4)
        }
        if (text.isEmpty()) return null
        if (';' in text) return null
        if ('@' in text) return null
        if (text.any { it.isWhitespace() || it.isISOControl() }) return null

        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0) return null
            val inside = text.substring(1, close)
            if (inside.isEmpty()) return null
            if (!inside.all { it.isDigit() || it in "abcdefABCDEF:." }) return null
            // Brackets denote an IP literal; for this route parser that means
            // IPv6, which must contain a colon.
            if (':' !in inside) return null
            val rest = text.substring(close + 1)
            val embeddedPort = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> parsePort(rest.substring(1)) ?: return null
                else -> return null
            }
            return ParsedHost(hostBare = inside, bracketed = true, embeddedPort = embeddedPort)
        }

        if (text.count { it == ':' } > 1) return null
        val host = text.substringBefore(':')
        if (host.isEmpty()) return null
        if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return null
        val embeddedPort = if (':' in text) {
            parsePort(text.substringAfter(':')) ?: return null
        } else {
            null
        }
        return ParsedHost(hostBare = host, bracketed = false, embeddedPort = embeddedPort)
    }

    private fun parsePort(text: String): Int? {
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
        val value = text.toIntOrNull() ?: return null
        return value.takeIf { it in 1..65535 }
    }
}

/**
 * Stored-account adapter: always carries the stored `port` field value.
 * The stored signaling-proxy password is deliberately not passed: passwords
 * stay out of the pure descriptor (issue #52).
 */
internal fun SipAccount.toSignalingRouteInput() = SignalingRouteInput(
    domain = domain,
    port = port,
    outboundProxy = outboundProxy,
    signalingProxyType = signalingProxyType,
    signalingProxyHost = signalingProxyHost,
    signalingProxyPort = signalingProxyPort,
    signalingProxyUsername = signalingProxyUsername,
    signalingProxyAuthRequired = signalingProxyAuthRequired,
    transport = transport,
    useEmbeddedTailscale = useEmbeddedTailscale,
    registerExpirySec = registerExpirySec,
    keepAliveIntervalSec = keepAliveIntervalSec,
    displayName = displayName,
)
