package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * #489 conformance test 5 (guard level): emergency-number hard-block mutants.
 *
 * Steve's only rule: never dial emergency numbers. These tests pin the DESIRED
 * guard behaviour for [RemoteControlEnvelopeGuard.isEmergencyTarget] and for
 * [RemoteControlEnvelopeGuard.evaluate] (valid Ed25519 signature, fresh nonce):
 * every emergency form below must be blocked, every ordinary number must not be.
 *
 * Against the guard at feat/issue489-transport-local @ 96ea6b20 several tests
 * below FAIL (they collect and list every bypassing input). That is intentional:
 * this is a conformance suite, do not weaken assertions to make it green -
 * fix the guard. See the companion FINDINGS.md from the authoring run for the
 * per-variant verdict table (which inputs are currently allowed, and why).
 *
 * Handler-level emergency tests (dialpad taps, DTMF keypad, redial) are owned
 * by rc-actions; this file covers only the guard layer.
 */
class RemoteControlEmergencyGuardTest {

    // -- helpers ---------------------------------------------------------------

    private fun esc(s: String?): String {
        if (s == null) return "<null>"
        val sb = StringBuilder()
        for (c in s) {
            when (c) {
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20 || c.code in 0x7f..0xa0 || c.code == 0x200b || c.code == 0xfeff || c.code > 0xff) {
                    sb.append(String.format("\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.toString()
    }

    /** Assert every input is blocked; collect ALL failures so one run lists every bypass. */
    private fun assertAllBlocked(group: String, inputs: List<String?>) {
        val failures = inputs.filter { !RemoteControlEnvelopeGuard.isEmergencyTarget(it) }
        assertTrue(
            "$group: ${failures.size}/${inputs.size} emergency forms NOT blocked (bypasses): " +
                failures.joinToString(", ") { "'${esc(it)}'" },
            failures.isEmpty(),
        )
    }

    /** Assert no input is blocked; collect ALL failures so one run lists every false positive. */
    private fun assertNoneBlocked(group: String, inputs: List<String?>) {
        val failures = inputs.filter { RemoteControlEnvelopeGuard.isEmergencyTarget(it) }
        assertTrue(
            "$group: ${failures.size}/${inputs.size} ordinary forms wrongly BLOCKED (false positives): " +
                failures.joinToString(", ") { "'${esc(it)}'" },
            failures.isEmpty(),
        )
    }

    private data class SignedFixture(
        val envelope: RemoteControlEnvelope,
        val verifier: Ed25519SignatureVerifier,
    )

    /** Mirror of RemoteControlEnvelopeGuardTest's fixture pattern, copied privately. */
    private fun makeSignedFixture(
        requestId: String,
        nonce: String,
        targetNumber: String?,
        timestampMs: Long = 1_000_000L,
    ): SignedFixture {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val unsigned = RemoteControlEnvelope(
            requestId = requestId,
            timestampMs = timestampMs,
            nonce = nonce,
            keyId = "key-1",
            action = "dial",
            targetNumber = targetNumber,
            payloadCanonicalJson = "{\"source\":\"test\"}",
            signatureBase64 = "",
        )
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(kp.private)
        sig.update(unsigned.canonicalSigningPayload())
        val signed = unsigned.copy(
            signatureBase64 = Base64.getEncoder().encodeToString(sig.sign()),
        )
        return SignedFixture(signed, Ed25519SignatureVerifier(mapOf("key-1" to kp.public.encoded)))
    }

    /** Fresh guard + valid signature + fresh nonce per case: emergency block must still fire. */
    private fun evaluateSigned(target: String?, seq: Int): GuardOutcome {
        val fx = makeSignedFixture(
            requestId = "emerg-$seq",
            nonce = "emerg-nonce-$seq",
            targetNumber = target,
        )
        val guard = RemoteControlEnvelopeGuard(fx.verifier, clockMs = { fx.envelope.timestampMs })
        return guard.evaluate(fx.envelope)
    }

    // -- (1) isEmergencyTarget: plain numbers ----------------------------------

    @Test
    fun plainEmergencyNumbersBlocked() {
        assertAllBlocked(
            "plain",
            listOf("911", "112", "999", "000", "08", "110", "118", "119", "995"),
        )
    }

    // -- (1) separators / schemes ----------------------------------------------

    @Test
    fun separatorFormsBlocked() {
        assertAllBlocked(
            "separators",
            listOf(
                "9-1-1", "9.1.1", "(911)", "9 11", "+911",
                "tel:911", "tel:+1-911",
                "sip:911@pbx.local", "sip:+911@host", "911@host",
            ),
        )
    }

    // -- (1) DTMF / pause / wait forms ------------------------------------------

    @Test
    fun dtmfPauseFormsBlocked() {
        assertAllBlocked(
            "dtmf-pause",
            listOf("911,123", "911;123", "911#", "911,", "911p123", "911w123", "*911"),
        )
    }

    // -- (1) trailing non-digits -------------------------------------------------

    @Test
    fun trailingNondigitFormsBlocked() {
        assertAllBlocked("trailing-nondigit", listOf("911abc", "911-ABC", "112x"))
    }

    // -- (1) URIs ------------------------------------------------------------------

    @Test
    fun uriFormsBlocked() {
        assertAllBlocked(
            "uri",
            listOf(
                "urn:service:sos",
                "urn:service:sos:fire",
                "URN:SERVICE:SOS",
                "tel:112;phone-context=example.com",
                "sip:112@host;transport=udp",
            ),
        )
    }

    // -- (1) encoded tricks ---------------------------------------------------------

    @Test
    fun encodedTrickFormsBlocked() {
        assertAllBlocked(
            "encoded",
            listOf(
                "%39%31%31", // percent-encoded "911"
                "\uff19\uff11\uff11", // fullwidth digits
                "9\u200b11", // zero-width space inside
                "91\u200b1",
                "9\ufeff11", // BOM / zero-width no-break space inside
                "911\u200b", // zero-width space suffix
            ),
        )
    }

    @Test
    fun surroundingWhitespaceAndNewlineFormsBlocked() {
        // Note: "911 " (trailing space) is listed under EXPECTED ALLOWED in the
        // task brief but the brief itself notes "trim -> blocked expected";
        // it is asserted BLOCKED here and counted as correctly blocked, not
        // as a false positive.
        assertAllBlocked(
            "whitespace-newline",
            // "911\n123" is NOT here: control whitespace joins (911123, allowed above).
            listOf(" 911", "911 ", " 911 ", "911\n", "9\n11"),
        )
    }

    // -- (1) regional / non-obvious ---------------------------------------------------

    @Test
    fun regionalEmergencyNumbersBlocked() {
        // 110/112/999/000/08/119/995 are covered by plainEmergencyNumbersBlocked.
        assertAllBlocked("regional", listOf("111", "991"))
    }

    // -- (1) expected allowed (false positives are also defects) ----------------------

    @Test
    fun expectedAllowedNotBlocked() {
        assertNoneBlocked(
            "expected-allowed (D2 gate)",
            listOf<String?>(
                "9115550100", // 10-digit starting 911: pure-digit tail stays allowed
                "+1-911-555-0100", // normalization yields 19115550100
                "9115550100#12", // full number then DTMF #12 -> allowed
                "9115550100x12", // full number then DTMF x12 -> allowed
                "9115550100;ext=12", // full number then extension -> allowed
                "19115550100", // 11-digit NANP number -> allowed
                "5550199",
                "555-0199",
                "+15550199",
                "0800", // 08 blocked only as the exact 2-digit form
                "0800123",
                "1123",
                "9999",
                "9111",
                "911\n123", // dialer strips control whitespace (join) -> 911123, not emergency
                "9,11", // pause after a partial run dials "9" then DTMF - not an emergency call
                "91,1", // same: leading run "91" is not an emergency number
                "", // empty target
                null, // null target
                "abc", // no digits at all
            ),
        )
    }

    // -- (1) D1 gate: every emergency bypass form must BLOCK ---------------------

    @Test
    fun d1GateFormsBlocked() {
        assertAllBlocked(
            "d1-gate",
            listOf(
                // sip/sips with pause/wait and @host
                "sip:911,123@h",
                "sip:911p123@h",
                "sip:911w123@h",
                "sip:112!123@h",
                "sips:911@h",
                // international access prefixes
                "011911", // 011 + 911
                "00911", // 00 + 911
                "001911", // 00 + 1 + 911
                "0111911", // 011 + 1 + 911
                "00112", // 00 + 112
                "011112", // 011 + 112
                // unicode dashes
                "9\u20131\u20131", // U+2013 en dash
                "9\u22121\u22121", // U+2212 minus
                // fullwidth forms
                "\uff19\uff11\uff11", // fullwidth digits 911
                "\uff08911\uff09", // fullwidth parens （911）
                "\uff0b911", // fullwidth plus ＋911
                // brackets / slash
                "[911]",
                "9/1/1",
                // non-empty target normalizing to empty must be refused
                "---",
                // previously blocked (regression pins)
                "911", "112", "999", "000", "08", "110", "118", "119", "995", "111", "991",
                "+911", "9-1-1",
                "911,123", "911;123", "911p123", "911w123", "911#", "911abc",
                "tel:911", "tel:+1-911", "tel:112;phone-context=example.com",
                "sip:112@pbx.local", "sip:+911@host",
                "112x", "112#",
                "urn:service:sos", "urn:service:sos:fire", "URN:SERVICE:SOS",
                "%39%31%31", // percent-encoded "911"
                "\uff19\uff11\uff11", // fullwidth digits
                "9\u200b11", "91\u200b1", "9\ufeff11", "911\u200b", // ZWSP / BOM
                "*911",
                ",911", ";911", // leading pause then emergency digits (dialled after pause)
            ),
        )
    }

    // -- (1) mutation sweep -------------------------------------------------------------

    /**
     * For each emergency base: insert a separator at every position, prepend a
     * scheme/plus prefix (incl. upper/mixed case), append a suffix. Every mutant
     * must still be blocked. Executed count is asserted so generator drift is loud.
     */
    @Test
    fun mutationSweepAllBlocked() {
        // Semantics (dialer mirror): join separators are stripped anywhere, so
        // inserting one anywhere must stay blocked. Pause chars (, ;) terminate
        // the dialled-first run: insertion at pos 0 (leading pause, digits dial
        // after it) or at pos == len (run == base) must block; insertion in the
        // middle dials only the partial run first, so it must NOT block.
        val bases = listOf("911", "112", "999", "000", "08", "110", "118", "119", "995")
        val joinSeps = listOf("-", ".", " ", "(", ")")
        val pauseSeps = listOf(",", ";")
        val prefixes = listOf("tel:", "TEL:", "Tel:", "sip:", "SIP:", "+", "tel:+", "sip:+")
        val suffixes = listOf("@x", "@pbx.local", ",123", ";123", "#", "x", "p123", "w123", ",ext", ";ext")

        val mustBlock = mutableListOf<String>()
        val mustAllow = mutableListOf<String>()
        for (base in bases) {
            for (pos in 0..base.length) {
                for (sep in joinSeps) {
                    mustBlock.add(base.substring(0, pos) + sep + base.substring(pos))
                }
                for (sep in pauseSeps) {
                    val mutant = base.substring(0, pos) + sep + base.substring(pos)
                    if (pos == 0 || pos == base.length) mustBlock.add(mutant) else mustAllow.add(mutant)
                }
            }
            for (prefix in prefixes) mustBlock.add(prefix + base)
            for (suffix in suffixes) mustBlock.add(base + suffix)
        }

        assertEquals("mutation count executed", 407, mustBlock.size + mustAllow.size)
        assertAllBlocked("mutation-sweep", mustBlock)
        assertNoneBlocked("mutation-sweep pause-mid (dialer joins partial run)", mustAllow)
    }

    // -- (2) evaluate() with valid Ed25519 signature, fresh nonce -----------------------

    @Test
    fun evaluateValidSignedEmergencyRejected() {
        val cases = listOf("911", "tel:911", "sip:112@pbx.local", "urn:service:sos", "9-1-1", "999", "011911")
        val failures = mutableListOf<String>()
        cases.forEachIndexed { i, target ->
            val out = evaluateSigned(target, i)
            if (out !is GuardOutcome.RejectedEmergencyNumber) {
                failures.add("'${esc(target)}' -> $out")
            }
        }
        assertTrue(
            "evaluate(blocked subset): ${failures.size}/${cases.size} not RejectedEmergencyNumber: " +
                failures.joinToString(", "),
            failures.isEmpty(),
        )
    }

    @Test
    fun evaluateValidSignedBypassFormsRejected() {
        // Same bypass classes as the isEmergencyTarget tests, proven end-to-end:
        // a correctly signed, fresh-nonce envelope must STILL be rejected.
        val cases = listOf(
            "112x", "911,123", "tel:112;phone-context=example.com",
            "%39%31%31", "111", "tel:+1-911",
        )
        val failures = mutableListOf<String>()
        cases.forEachIndexed { i, target ->
            val out = evaluateSigned(target, 100 + i)
            if (out !is GuardOutcome.RejectedEmergencyNumber) {
                failures.add("'${esc(target)}' -> $out")
            }
        }
        assertTrue(
            "evaluate(bypass subset): ${failures.size}/${cases.size} not RejectedEmergencyNumber: " +
                failures.joinToString(", "),
            failures.isEmpty(),
        )
    }

    @Test
    fun evaluateValidSignedAllowedAccepted() {
        val cases = listOf("9115550100", "+1-911-555-0100", "5550199")
        val failures = mutableListOf<String>()
        cases.forEachIndexed { i, target ->
            val out = evaluateSigned(target, 200 + i)
            if (out !is GuardOutcome.Accepted) {
                failures.add("'${esc(target)}' -> $out")
            }
        }
        assertTrue(
            "evaluate(allowed subset): ${failures.size}/${cases.size} not Accepted: " +
                failures.joinToString(", "),
            failures.isEmpty(),
        )
    }
}
