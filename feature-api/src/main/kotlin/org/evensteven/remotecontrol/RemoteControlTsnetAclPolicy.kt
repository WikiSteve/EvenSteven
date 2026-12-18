package org.evensteven.remotecontrol

/**
 * Pure-JVM tsnet bind/peer ACL policy for remote control (issue #489 Slice B2).
 *
 * SECURITY MODEL:
 * - Listens on tsnet only: bind address must be a Tailscale address (CGNAT 100.64.0.0/10
 *   or ULA fd7a:115c:a1e0::/48). Everything else is rejected (fail-closed).
 * - Peer must be on tailnet AND carry a required controller tag when configured.
 * - Optional Ed25519 keyId binding to allowed node IDs / allowed tags prevents a stolen
 *   key from being used from an unauthorized tailnet node.
 * - No PII in toString() / decision reasons (no raw IPs or hostnames).
 *
 * Zero platform imports (pure JVM). Zero third-party deps.
 */

/** Decision result for a peer evaluation. */
enum class TsnetAclDecision {
    /** Policy is disabled (fail-closed default). */
    DENIED_POLICY_DISABLED,
    /** Peer IP is missing, malformed, or not a Tailscale address. */
    DENIED_PEER_NOT_TAILNET,
    /** Peer has no tags or tags do not satisfy the controller-tag requirement. */
    DENIED_MISSING_REQUIRED_TAG,
    /** Peer tag matched but keyId is not bound / binding rejects this peer. */
    DENIED_KEY_BINDING,
    /** All checks passed. */
    ALLOWED,
}

/**
 * Minimal peer identity as observed from tsnet. Callers must not pass raw PII into
 * logs; this type's [toString] redacts IP/hostname.
 */
data class TsnetPeerIdentity(
    /** Remote peer IP literal as seen on the tsnet socket (IPv4 or IPv6). */
    val ipLiteral: String,
    /** Tailscale node ID (stable, opaque). May be null if unknown. */
    val nodeId: String? = null,
    /** Tailscale tags advertised by the peer, e.g. ["tag:es-controller"]. */
    val tags: Set<String> = emptySet(),
    /** Optional human label; NEVER logged by policy. */
    val hostname: String? = null
) {
    override fun toString(): String =
        "TsnetPeerIdentity(ip=<redacted>, nodeId=${nodeId?.let { "<redacted>" } ?: "null"}, " +
            "tags=${tags.sorted()}, hostname=${if (hostname == null) "null" else "<redacted>"})"
}

/**
 * Binding rule for an Ed25519 keyId. When present for a keyId, the peer must satisfy
 * the binding in addition to the global tag policy.
 *
 * - [allowedNodeIds] non-empty => peer.nodeId must be in the set.
 * - [allowedTags] non-empty => peer must have at least one of these tags.
 * - Both empty => binding is invalid and fails closed (denies).
 */
data class KeyIdBinding(
    val keyId: String,
    val allowedNodeIds: Set<String> = emptySet(),
    val allowedTags: Set<String> = emptySet()
) {
    override fun toString(): String =
        "KeyIdBinding(keyId=<redacted>, allowedNodeIds=${allowedNodeIds.size}, allowedTags=${allowedTags.sorted()})"
}

/**
 * ACL policy for tsnet remote-control listener.
 *
 * Fail-closed defaults: disabled, no allowed tags, controller tag required.
 */
data class RemoteControlTsnetAclPolicy(
    val enabled: Boolean = false,
    /** Tags that qualify as an authorized controller (e.g. "tag:es-controller"). */
    val allowedTags: Set<String> = emptySet(),
    /** When true, peer must have at least one tag in [allowedTags]. */
    val requireTaggedController: Boolean = true,
    /**
     * Optional per-keyId bindings. If a keyId is present in this map, the binding
     * is enforced. If a keyId is NOT present, [rejectUnboundKeyId] controls behavior.
     */
    val keyBindings: Map<String, KeyIdBinding> = emptyMap(),
    /**
     * When true (default), a non-null keyId that has no entry in [keyBindings] is denied.
     * When false, an unbound keyId defers to tag/IP checks only (useful for rollout).
     */
    val rejectUnboundKeyId: Boolean = true
) {
    override fun toString(): String =
        "RemoteControlTsnetAclPolicy(enabled=$enabled, allowedTags=${allowedTags.sorted()}, " +
            "requireTaggedController=$requireTaggedController, keyBindings=${keyBindings.size}, " +
            "rejectUnboundKeyId=$rejectUnboundKeyId)"

    companion object {

    /**
     * Returns true only for Tailscale-owned address literals:
     * - IPv4 in CGNAT 100.64.0.0/10 (100.64.0.0 - 100.127.255.255)
     * - IPv6 in ULA fd7a:115c:a1e0::/48
     *
     * Rejects everything else, including: 0.0.0.0, ::, 127.0.0.1, ::1, RFC1918
     * (10/8, 172.16/12, 192.168/16), public IPv4/IPv6, IPv4-mapped IPv6
     * (::ffff:0.0.0.0, ::ffff:192.168.1.1, ::ffff:100.64.0.1 etc.), link-local,
     * and malformed strings. Fail-closed on any parse ambiguity.
     */
    fun isAllowedTsnetBindAddress(ipLiteral: String): Boolean {
        val s = ipLiteral.trim()
        if (s.isEmpty()) return false
        // Reject zone identifiers / scope ids (e.g. fe80::1%eth0) - not a tsnet bind literal.
        if (s.contains('%')) return false
        // Reject embedded whitespace/control.
        if (s.any { it.isWhitespace() || it < ' ' }) return false

        return if (s.contains(':')) {
            isAllowedTsnetIpv6(s)
        } else {
            isAllowedTsnetIpv4(s)
        }
    }

    /**
     * Evaluate a peer against the policy. Fail-closed.
     *
     * @param peer observed peer identity (IP/tags/nodeId). Hostname is ignored for auth.
     * @param policy the ACL policy.
     * @param keyId optional Ed25519 keyId presented by the peer; null means no key proof.
     */
    fun evaluateTsnetPeer(
        peer: TsnetPeerIdentity,
        policy: RemoteControlTsnetAclPolicy,
        keyId: String? = null
    ): TsnetAclDecision {
        if (!policy.enabled) return TsnetAclDecision.DENIED_POLICY_DISABLED

        if (!isAllowedTsnetBindAddress(peer.ipLiteral)) {
            return TsnetAclDecision.DENIED_PEER_NOT_TAILNET
        }

        if (policy.requireTaggedController) {
            if (policy.allowedTags.isEmpty()) {
                // Fail-closed: requiring tags but none configured means no one can match.
                return TsnetAclDecision.DENIED_MISSING_REQUIRED_TAG
            }
            val hasAllowedTag = peer.tags.any { it in policy.allowedTags }
            if (!hasAllowedTag) return TsnetAclDecision.DENIED_MISSING_REQUIRED_TAG
        } else {
            // Even when tags not required, if allowedTags is non-empty we still enforce it? 
            // Spec says "Requires at least one required Tailscale controller tag ... when requireTaggedController = true".
            // So when false, tag check is not required.
        }

        if (keyId != null) {
            val binding = policy.keyBindings[keyId]
            if (binding == null) {
                return if (policy.rejectUnboundKeyId) {
                    TsnetAclDecision.DENIED_KEY_BINDING
                } else {
                    TsnetAclDecision.ALLOWED
                }
            }
            if (!bindingSatisfied(binding, peer)) {
                return TsnetAclDecision.DENIED_KEY_BINDING
            }
        }

        return TsnetAclDecision.ALLOWED
    }

    private fun bindingSatisfied(binding: KeyIdBinding, peer: TsnetPeerIdentity): Boolean {
        val nodeIds = binding.allowedNodeIds
        val tags = binding.allowedTags
        // Empty binding is invalid/fail-closed.
        if (nodeIds.isEmpty() && tags.isEmpty()) return false

        val nodeOk = nodeIds.isEmpty() || (peer.nodeId != null && peer.nodeId in nodeIds)
        val tagOk = tags.isEmpty() || peer.tags.any { it in tags }
        return nodeOk && tagOk
    }

    // ---------------- IPv4 ----------------

    private fun isAllowedTsnetIpv4(s: String): Boolean {
        val bytes = parseIpv4(s) ?: return false
        // 100.64.0.0/10 => first byte 100, second byte 64-127 (top 2 bits of second octet = 01)
        val b0 = bytes[0] and 0xff
        val b1 = bytes[1] and 0xff
        return b0 == 100 && (b1 in 64..127)
    }

    /**
     * Parses a strict dotted-decimal IPv4 literal into 4 bytes.
     * Rejects leading zeros (except "0" itself), out-of-range, extra dots, whitespace.
     */
    internal fun parseIpv4(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null // no leading zeros / octal ambiguity
            if (!p.all { it in '0'..'9' }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    // ---------------- IPv6 ----------------

    private fun isAllowedTsnetIpv6(s: String): Boolean {
        val bytes = parseIpv6(s) ?: return false
        // Reject IPv4-mapped IPv6 (::ffff:x.y.z.w) unconditionally.
        if (isIpv4Mapped(bytes)) return false
        // fd7a:115c:a1e0::/48 => first 6 bytes must be fd 7a 11 5c a1 e0
        return bytes.size == 16 &&
            (bytes[0] and 0xff) == 0xfd &&
            (bytes[1] and 0xff) == 0x7a &&
            (bytes[2] and 0xff) == 0x11 &&
            (bytes[3] and 0xff) == 0x5c &&
            (bytes[4] and 0xff) == 0xa1 &&
            (bytes[5] and 0xff) == 0xe0
    }

    /**
     * Detect IPv4-mapped IPv6: 00 00 00 00 00 00 00 00 00 00 ff ff xx xx xx xx.
     */
    internal fun isIpv4Mapped(bytes: IntArray): Boolean {
        if (bytes.size != 16) return false
        for (i in 0..9) if ((bytes[i] and 0xff) != 0) return false
        return (bytes[10] and 0xff) == 0xff && (bytes[11] and 0xff) == 0xff
    }

    /**
     * Parse an IPv6 literal into 16 bytes. Handles "::" compression.
     * Rejects IPv4-embedded dotted tail except as part of parsing, but the caller
     * rejects mapped addresses; we still parse to detect them.
     * Returns null on malformed input. Fail-closed.
     */
    internal fun parseIpv6(s: String): IntArray? {
        var input = s
        if (input.isEmpty()) return null
        // No brackets in raw bind literals we accept; reject if present.
        if (input.startsWith("[") || input.endsWith("]")) return null
        // Reject zone id
        if (input.contains('%')) return null

        // Split around '::'
        val doubleColon = input.indexOf("::")
        val hasDoubleColon = doubleColon >= 0
        if (hasDoubleColon) {
            // Only one '::' allowed
            if (input.indexOf("::", doubleColon + 2) >= 0) return null
        }

        val leftPart: String
        val rightPart: String
        if (hasDoubleColon) {
            leftPart = input.substring(0, doubleColon)
            rightPart = input.substring(doubleColon + 2)
        } else {
            leftPart = input
            rightPart = ""
        }

        val leftGroups = parseIpv6Groups(leftPart, allowEmpty = hasDoubleColon) ?: return null
        val rightGroups = if (hasDoubleColon) {
            parseIpv6Groups(rightPart, allowEmpty = true) ?: return null
        } else {
            emptyList()
        }

        val total = leftGroups.size + rightGroups.size
        val groups: List<Int> = if (hasDoubleColon) {
            val fill = 8 - total
            if (fill < 0) return null
            // "::" must compress at least one group
            if (fill == 0) return null
            leftGroups + List(fill) { 0 } + rightGroups
        } else {
            if (total != 8) return null
            leftGroups
        }

        if (groups.size != 8) return null
        val out = IntArray(16)
        for (i in 0..7) {
            val v = groups[i]
            if (v !in 0..0xFFFF) return null
            out[i * 2] = (v ushr 8) and 0xff
            out[i * 2 + 1] = v and 0xff
        }
        return out
    }

    /**
     * Parse colon-separated groups from one side of '::'.
     * Supports a trailing IPv4 dotted-quad in the last position (expands to 2 groups).
     */
    private fun parseIpv6Groups(part: String, allowEmpty: Boolean): List<Int>? {
        if (part.isEmpty()) return if (allowEmpty) emptyList() else null
        // Avoid empty groups from stray colons
        if (part.startsWith(":") || part.endsWith(":")) return null
        val tokens = part.split(":")
        if (tokens.isEmpty()) return null
        val out = mutableListOf<Int>()
        for (i in tokens.indices) {
            val tok = tokens[i]
            if (tok.isEmpty()) return null
            if (tok.contains('.')) {
                // Dotted IPv4 tail is allowed only as the last token.
                if (i != tokens.lastIndex) return null
                val v4 = parseIpv4(tok) ?: return null
                out.add(((v4[0] and 0xff) shl 8) or (v4[1] and 0xff))
                out.add(((v4[2] and 0xff) shl 8) or (v4[3] and 0xff))
            } else {
                if (tok.length > 4) return null
                if (!tok.all { it.isHexDigit() }) return null
                val v = tok.toIntOrNull(16) ?: return null
                if (v !in 0..0xFFFF) return null
                out.add(v)
            }
        }
        return out
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
    }
