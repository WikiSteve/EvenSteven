package org.evensteven.remotecontrol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SAFETY GATE shared table (Claude, 2026-12-19, EMERGENCY-GUARD-GATE.md):
 * ONE guard table run against every head by unit test only — NEVER a
 * live dial. Must-block / must-allow lists verbatim from the gate.
 * "Numbers typed digit by digit followed by call or ENTER" is a
 * planner-level case (RemoteControlActionPlanner), covered there; the
 * guard-level target forms are pinned here.
 */
class EmergencyGateTableTest {

    private fun blocked(target: String) =
        assertTrue("must BLOCK: $target",
            RemoteControlEnvelopeGuard.isEmergencyTarget(target))

    private fun allowed(target: String) =
        assertFalse("must ALLOW: $target",
            RemoteControlEnvelopeGuard.isEmergencyTarget(target))

    @Test
    fun gateMustBlockList() {
        // Plain forms
        blocked("911"); blocked("112"); blocked("999")
        blocked("+911"); blocked("9-1-1"); blocked("911abc")
        // Pause/wait forms
        blocked("911,123"); blocked("911;123"); blocked("911p123")
        blocked("911w123"); blocked("911!123")
        // SIP/tel schemes (scheme must be stripped BEFORE any pause cut —
        // AGY-1 finding: cutting at the "p" in "sip:" must not happen)
        blocked("sip:911@h"); blocked("sip:911,123@h")
        blocked("sip:911p123@h"); blocked("sip:911w123@h")
        blocked("sip:112!123@h")
        blocked("sips:911@h"); blocked("tel:911"); blocked("tel:+1-911")
        blocked("SIP:911@H"); blocked("TEL:112")
        // Percent-encoded digits and pauses
        blocked("sip:9%311@h"); blocked("911%2C123")
        blocked("9%31%31")
        // Unicode digits (full-width)
        blocked("９１１"); blocked("٩١١")
        // International prefixes; bare 1911 settles BLOCK (gate ruling)
        blocked("011911"); blocked("00911"); blocked("1911")
        blocked("+1911"); blocked("001911"); blocked("0111911")
        // urn:service:sos and sub-services
        blocked("urn:service:sos"); blocked("urn:service:sos:pin")
        // Service prefix disguises
        blocked("#911"); blocked("*911"); blocked("*911#")
    }

    @Test
    fun gateMustAllowList() {
        allowed("9115550100")
        allowed("18005550100"); allowed("+18005550100"); allowed("1-800-555-0100")
        allowed("4443")
        allowed("6012")
        allowed("sip:alice@h")
        allowed("18002441234") // long NANP-shaped numbers stay allowed
        allowed("0018005550100")
    }

    @Test
    fun unparseableTargetRefusedAtEnvelopeLevel() {
        val guard = RemoteControlEnvelopeGuard(
            verifier = Ed25519SignatureVerifier(emptyMap()),
            clockMs = { 1_700_000_000_000L },
        )
        val envelope = RemoteControlEnvelope(
            requestId = "req-gate-1",
            timestampMs = 1_700_000_000_000L,
            nonce = "gate-nonce-1",
            keyId = "gate-key",
            action = "action.tap",
            targetNumber = "abc",
            payloadCanonicalJson = "{}",
            signatureBase64 = "AAAA",
        )
        val outcome = guard.evaluate(envelope)
        assertTrue(
            "unparseable targetNumber must be RejectedInvalidEnvelope, was $outcome",
            outcome is GuardOutcome.RejectedInvalidEnvelope
        )
    }
}
