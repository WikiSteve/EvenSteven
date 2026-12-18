package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlTsnetAclPolicyTest {

    private val controllerTag = "tag:es-controller"
    private val defaultPolicy = RemoteControlTsnetAclPolicy() // fail-closed

    private fun enabledPolicy(
        allowedTags: Set<String> = setOf(controllerTag),
        requireTaggedController: Boolean = true,
        keyBindings: Map<String, KeyIdBinding> = emptyMap(),
        rejectUnboundKeyId: Boolean = true
    ): RemoteControlTsnetAclPolicy = RemoteControlTsnetAclPolicy(
        enabled = true,
        allowedTags = allowedTags,
        requireTaggedController = requireTaggedController,
        keyBindings = keyBindings,
        rejectUnboundKeyId = rejectUnboundKeyId
    )

    private fun peer(
        ip: String,
        tags: Set<String> = emptySet(),
        nodeId: String? = null,
        hostname: String? = null
    ): TsnetPeerIdentity = TsnetPeerIdentity(
        ipLiteral = ip,
        nodeId = nodeId,
        tags = tags,
        hostname = hostname
    )

    // --- Bind address /10 boundary (IPv4 CGNAT) ---

    @Test
    fun bindRejects_100_63_255_255_justBelowCgnat() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.63.255.255"))
    }

    @Test
    fun bindAccepts_100_64_0_0_lowerBoundary() {
        assertTrue(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.64.0.0"))
    }

    @Test
    fun bindAccepts_100_127_255_255_upperBoundary() {
        assertTrue(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.127.255.255"))
    }

    @Test
    fun bindRejects_100_128_0_0_justAboveCgnat() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.128.0.0"))
    }

    @Test
    fun bindAccepts_midRangeCgnat() {
        assertTrue(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.100.50.25"))
    }

    // --- IPv6 Tailscale ULA ---

    @Test
    fun bindAccepts_tailscaleUla() {
        assertTrue(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("fd7a:115c:a1e0::1"))
    }

    @Test
    fun bindAccepts_tailscaleUlaFullForm() {
        assertTrue(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("fd7a:115c:a1e0:abcd::1234"))
    }

    @Test
    fun bindRejects_differentUlaPrefix() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("fd7a:115c:a1e1::1"))
    }

    // --- Must-reject non-tailnet / dangerous literals ---

    @Test
    fun bindRejects_unspecifiedAndLoopback() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("0.0.0.0"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("::"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("127.0.0.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("::1"))
    }

    @Test
    fun bindRejects_rfc1918() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("192.168.1.10"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("10.0.0.5"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("172.16.0.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("172.31.255.255"))
    }

    @Test
    fun bindRejects_publicAddresses() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("8.8.8.8"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("1.1.1.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("2001:4860:4860::8888"))
    }

    @Test
    fun bindRejects_ipv4MappedIpv6() {
        // Even mapped Tailscale CGNAT must be rejected (not a literal tsnet bind form).
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("::ffff:100.64.0.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("::ffff:192.168.1.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("::ffff:0.0.0.0"))
    }

    @Test
    fun bindRejects_malformedAndJunk() {
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress(""))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("   "))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("not-an-ip"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.64.0"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.64.0.0.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.064.0.1")) // leading zero
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("256.64.0.1"))
        assertFalse(RemoteControlTsnetAclPolicy.isAllowedTsnetBindAddress("100.64.0.1%eth0"))
    }

    // --- Peer evaluation: fail-closed / disabled ---

    @Test
    fun evaluate_deniesWhenPolicyDisabled() {
        val p = peer("100.64.0.2", tags = setOf(controllerTag), nodeId = "n1")
        assertEquals(
            TsnetAclDecision.DENIED_POLICY_DISABLED,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, defaultPolicy, keyId = "k1")
        )
    }

    @Test
    fun evaluate_deniesPeerNotOnTailnet() {
        val policy = enabledPolicy()
        val p = peer("192.168.1.5", tags = setOf(controllerTag))
        assertEquals(
            TsnetAclDecision.DENIED_PEER_NOT_TAILNET,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy)
        )
    }

    // --- Tag-based controller ACL ---

    @Test
    fun evaluate_allowsTaggedController() {
        val policy = enabledPolicy()
        val p = peer("100.64.10.20", tags = setOf(controllerTag), nodeId = "node-1")
        // keyId null means no key-binding check
        assertEquals(
            TsnetAclDecision.ALLOWED,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy, keyId = null)
        )
    }

    @Test
    fun evaluate_deniesUntaggedPeer() {
        val policy = enabledPolicy()
        val p = peer("100.100.1.2", tags = emptySet(), nodeId = "node-2")
        assertEquals(
            TsnetAclDecision.DENIED_MISSING_REQUIRED_TAG,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy)
        )
    }

    @Test
    fun evaluate_deniesWrongTag() {
        val policy = enabledPolicy()
        val p = peer("100.64.99.1", tags = setOf("tag:other-device"), nodeId = "node-3")
        assertEquals(
            TsnetAclDecision.DENIED_MISSING_REQUIRED_TAG,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy)
        )
    }

    @Test
    fun evaluate_deniesWhenRequireTaggedButAllowedTagsEmpty() {
        val policy = enabledPolicy(allowedTags = emptySet(), requireTaggedController = true)
        val p = peer("100.64.0.1", tags = setOf(controllerTag))
        assertEquals(
            TsnetAclDecision.DENIED_MISSING_REQUIRED_TAG,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy)
        )
    }

    @Test
    fun evaluate_allowsWhenTagsNotRequired() {
        val policy = enabledPolicy(allowedTags = emptySet(), requireTaggedController = false)
        val p = peer("100.64.0.1", tags = emptySet())
        assertEquals(
            TsnetAclDecision.ALLOWED,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy)
        )
    }

    // --- KeyId-to-node binding ---

    @Test
    fun evaluate_allowsWhenKeyBoundToNodeAndTag() {
        val policy = enabledPolicy(
            keyBindings = mapOf(
                "key-1" to KeyIdBinding(
                    keyId = "key-1",
                    allowedNodeIds = setOf("node-1"),
                    allowedTags = setOf(controllerTag)
                )
            )
        )
        val p = peer("100.64.0.9", tags = setOf(controllerTag), nodeId = "node-1")
        assertEquals(
            TsnetAclDecision.ALLOWED,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy, keyId = "key-1")
        )
    }

    @Test
    fun evaluate_deniesWhenKeyBoundToDifferentNode() {
        val policy = enabledPolicy(
            keyBindings = mapOf(
                "key-1" to KeyIdBinding(
                    keyId = "key-1",
                    allowedNodeIds = setOf("node-1")
                )
            )
        )
        val p = peer("100.64.0.9", tags = setOf(controllerTag), nodeId = "node-evil")
        assertEquals(
            TsnetAclDecision.DENIED_KEY_BINDING,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy, keyId = "key-1")
        )
    }

    @Test
    fun evaluate_deniesUnboundKeyIdByDefault() {
        val policy = enabledPolicy(
            keyBindings = mapOf(
                "key-1" to KeyIdBinding(keyId = "key-1", allowedNodeIds = setOf("node-1"))
            )
        )
        val p = peer("100.64.0.9", tags = setOf(controllerTag), nodeId = "node-1")
        // key-2 is not in bindings, rejectUnboundKeyId defaults to true
        assertEquals(
            TsnetAclDecision.DENIED_KEY_BINDING,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy, keyId = "key-2")
        )
    }

    @Test
    fun evaluate_allowsUnboundKeyIdWhenRolloutAllows() {
        val policy = enabledPolicy(
            keyBindings = emptyMap(),
            rejectUnboundKeyId = false
        )
        val p = peer("100.64.0.9", tags = setOf(controllerTag), nodeId = "node-1")
        assertEquals(
            TsnetAclDecision.ALLOWED,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy, keyId = "key-unknown")
        )
    }

    @Test
    fun evaluate_deniesEmptyBindingFailClosed() {
        val policy = enabledPolicy(
            keyBindings = mapOf(
                "key-empty" to KeyIdBinding(keyId = "key-empty")
            )
        )
        val p = peer("100.64.0.9", tags = setOf(controllerTag), nodeId = "node-1")
        assertEquals(
            TsnetAclDecision.DENIED_KEY_BINDING,
            RemoteControlTsnetAclPolicy.evaluateTsnetPeer(p, policy, keyId = "key-empty")
        )
    }

    // --- PII redaction / toString ---

    @Test
    fun toStringDoesNotLeakPii() {
        val peer = TsnetPeerIdentity(
            ipLiteral = "100.64.22.33",
            nodeId = "node-secret",
            tags = setOf("tag:es-controller"),
            hostname = "my-laptop.tailnet.ts.net"
        )
        val s = peer.toString()
        assertFalse("ip leaked", s.contains("100.64.22.33"))
        assertFalse("nodeId leaked", s.contains("node-secret"))
        assertFalse("hostname leaked", s.contains("my-laptop"))
        assertTrue("tags should be present (not PII)", s.contains("tag:es-controller"))
        assertTrue(s.contains("<redacted>"))

        val binding = KeyIdBinding("secret-key-id", setOf("node-secret"), setOf("tag:es-controller"))
        val bs = binding.toString()
        assertFalse("keyId leaked", bs.contains("secret-key-id"))
        assertFalse("nodeId leaked", bs.contains("node-secret"))
        assertTrue(bs.contains("tag:es-controller"))

        val policy = RemoteControlTsnetAclPolicy(enabled = true, allowedTags = setOf("tag:es-controller"))
        val ps = policy.toString()
        assertTrue(ps.contains("tag:es-controller"))
        assertTrue(ps.contains("enabled=true"))
    }
}
