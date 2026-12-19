package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class RemoteControlEnvelopeGuardTest {

    private data class SignedFixture(
        val keyId: String,
        val publicKeyX509: ByteArray,
        val privateKeyPkcs8: ByteArray,
        val envelope: RemoteControlEnvelope,
        val verifier: Ed25519SignatureVerifier,
    )

    private fun makeFixture(
        requestId: String = "req-1",
        timestampMs: Long = 1_000_000L,
        nonce: String = "nonce-1",
        keyId: String = "key-1",
        action: String = "dial",
        targetNumber: String? = "+15550199",
        payloadCanonicalJson: String = "{\"source\":\"test\"}",
    ): SignedFixture {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val unsigned = RemoteControlEnvelope(
            requestId = requestId,
            timestampMs = timestampMs,
            nonce = nonce,
            keyId = keyId,
            action = action,
            targetNumber = targetNumber,
            payloadCanonicalJson = payloadCanonicalJson,
            signatureBase64 = "",
        )
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(kp.private)
        sig.update(unsigned.canonicalSigningPayload())
        val signatureBase64 = Base64.getEncoder().encodeToString(sig.sign())
        val signed = unsigned.copy(signatureBase64 = signatureBase64)
        val verifier = Ed25519SignatureVerifier(mapOf(keyId to kp.public.encoded))
        return SignedFixture(
            keyId = keyId,
            publicKeyX509 = kp.public.encoded,
            privateKeyPkcs8 = kp.private.encoded,
            envelope = signed,
            verifier = verifier,
        )
    }

    private fun guard(
        verifier: RemoteControlSignatureVerifier,
        now: Long = 1_000_000L,
        maxSkewMs: Long = 30_000L,
        nonceTtlMs: Long = 120_000L,
        idempotencyTtlMs: Long = 300_000L,
        maxNonceEntries: Int = 10_000,
        maxIdempotencyEntries: Int = 10_000,
        clock: () -> Long = { now },
    ): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
        verifier = verifier,
        clockMs = clock,
        maxSkewMs = maxSkewMs,
        nonceTtlMs = nonceTtlMs,
        idempotencyTtlMs = idempotencyTtlMs,
        maxNonceEntries = maxNonceEntries,
        maxIdempotencyEntries = maxIdempotencyEntries,
    )

    @Test
    fun validEd25519SignVerifyRoundTripAccepted() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.Accepted)
        val accepted = out as GuardOutcome.Accepted
        assertEquals("req-1", accepted.envelope.requestId)
        assertEquals("dial", accepted.envelope.action)
    }

    @Test
    fun tamperedRequestIdRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(requestId = "req-OTHER"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedTimestampRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(timestampMs = fx.envelope.timestampMs + 1))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedNonceRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(nonce = "nonce-other"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedActionRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(action = "sendSms"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedTargetRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(targetNumber = "+15550000"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedPayloadRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(payloadCanonicalJson = "{\"source\":\"evil\"}"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun tamperedSignatureRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val badSig = Base64.getEncoder().encodeToString(ByteArray(64) { 7 })
        val out = g.evaluate(fx.envelope.copy(signatureBase64 = badSig))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun unknownKeyIdRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(keyId = "unknown-key"))
        // signature was computed for key-1 but we claim unknown-key; verifier won't find key
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun timestampFutureSkewBoundary() {
        val fx = makeFixture(timestampMs = 1_030_000L)
        val g = guard(fx.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.Accepted)

        val fx2 = makeFixture(requestId = "req-2", timestampMs = 1_030_001L, nonce = "nonce-2")
        val g2 = guard(fx2.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out2 = g2.evaluate(fx2.envelope)
        assertTrue(out2 is GuardOutcome.RejectedTimestampSkew)
    }

    @Test
    fun timestampPastSkewBoundary() {
        val fx = makeFixture(timestampMs = 970_000L)
        val g = guard(fx.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.Accepted)

        val fx2 = makeFixture(requestId = "req-2", timestampMs = 969_999L, nonce = "nonce-2")
        val g2 = guard(fx2.verifier, now = 1_000_000L, maxSkewMs = 30_000L)
        val out2 = g2.evaluate(fx2.envelope)
        assertTrue(out2 is GuardOutcome.RejectedTimestampSkew)
    }

    @Test
    fun nonceReplayRejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val first = g.evaluate(fx.envelope)
        assertTrue(first is GuardOutcome.Accepted)

        // Same envelope again (same nonce, same requestId) -> idempotent duplicate, not nonce replay.
        // To test nonce replay specifically, use a different requestId but same nonce.
        val fx2 = makeFixture(requestId = "req-2", nonce = "nonce-1") // same nonce, different requestId
        // Need same key/verifier to be meaningful; rebuild with same key.
        val kp = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        // Easier: use a fresh guard with a fake verifier that always accepts, to isolate nonce logic.
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g2 = guard(acceptAll, now = 1_000_000L)
        val e1 = RemoteControlEnvelope("r1", 1_000_000L, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        val e2 = RemoteControlEnvelope("r2", 1_000_000L, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g2.evaluate(e1) is GuardOutcome.Accepted)
        val replay = g2.evaluate(e2)
        assertTrue(replay is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun differentNonceSameKeyAccepted() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e1 = RemoteControlEnvelope("r1", 1_000_000L, "nonce-A", "k1", "dial", "+15550199", "{}", "sig")
        val e2 = RemoteControlEnvelope("r2", 1_000_000L, "nonce-B", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(e2) is GuardOutcome.Accepted)
    }

    @Test
    fun sameNonceDifferentKeyAccepted() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e1 = RemoteControlEnvelope("r1", 1_000_000L, "nonce-A", "k1", "dial", "+15550199", "{}", "sig")
        val e2 = RemoteControlEnvelope("r2", 1_000_000L, "nonce-A", "k2", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(e2) is GuardOutcome.Accepted)
    }

    @Test
    fun invalidSignatureDoesNotBurnNonce() {
        val fx = makeFixture()
        var now = fx.envelope.timestampMs
        val g = guard(fx.verifier, clock = { now })
        // First attempt: bad signature
        val bad = fx.envelope.copy(signatureBase64 = Base64.getEncoder().encodeToString(ByteArray(64) { 1 }))
        val outBad = g.evaluate(bad)
        assertTrue(outBad is GuardOutcome.RejectedInvalidSignature)

        // Second attempt: same requestId+nonce but correct signature should succeed (nonce not burned).
        val outGood = g.evaluate(fx.envelope)
        assertTrue(outGood is GuardOutcome.Accepted)
    }

    @Test
    fun nonceEvictionAfterTtlAllowsReuse() {
        var now = 1_000_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, clock = { now }, nonceTtlMs = 100L, idempotencyTtlMs = 100L)
        val e1 = RemoteControlEnvelope("r1", now, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e1) is GuardOutcome.Accepted)

        // Same nonce, different requestId, within TTL -> replay
        val e2 = RemoteControlEnvelope("r2", now, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e2) is GuardOutcome.RejectedNonceReplay)

        // Advance past TTL; old nonce should be evicted.
        now += 101L
        val e3 = RemoteControlEnvelope("r3", now, "nonce-X", "k1", "dial", "+15550199", "{}", "sig")
        val out = g.evaluate(e3)
        assertTrue("expected Accepted after TTL eviction but got $out", out is GuardOutcome.Accepted)
    }

    @Test
    fun lruNonceEvictionBoundsMemory() {
        var now = 1_000_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, clock = { now }, nonceTtlMs = 1_000_000L, maxNonceEntries = 2, idempotencyTtlMs = 1_000_000L)
        assertTrue(g.evaluate(RemoteControlEnvelope("r1", now, "n1", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        assertTrue(g.evaluate(RemoteControlEnvelope("r2", now, "n2", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        // This pushes out n1 (oldest) because maxNonceEntries=2
        assertTrue(g.evaluate(RemoteControlEnvelope("r3", now, "n3", "k1", "dial", "+15550199", "{}", "sig")) is GuardOutcome.Accepted)
        // n1 should have been evicted and thus reusable
        val out = g.evaluate(RemoteControlEnvelope("r4", now, "n1", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue("expected n1 to be evicted/reusable but got $out", out is GuardOutcome.Accepted)
        // n3 should still be remembered (replay)
        val replay = g.evaluate(RemoteControlEnvelope("r5", now, "n3", "k1", "dial", "+15550199", "{}", "sig"))
        assertTrue(replay is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun identicalRequestIdReturnsDuplicateIdempotent() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{\"a\":1}", "sig")
        val first = g.evaluate(e)
        assertTrue(first is GuardOutcome.Accepted)

        // Same requestId, same action/target/payload, different nonce (shouldn't matter - idempotency wins first)
        val dup = g.evaluate(e.copy(nonce = "n2", signatureBase64 = "sig2"))
        assertTrue(dup is GuardOutcome.DuplicateIdempotent)
        val d = dup as GuardOutcome.DuplicateIdempotent
        assertEquals("r1", d.requestId)
        assertTrue(d.cachedOutcome is GuardOutcome.Accepted)
    }

    @Test
    fun conflictingRequestIdDifferentPayloadRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{\"a\":1}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)

        val conflict = g.evaluate(e.copy(payloadCanonicalJson = "{\"a\":2}", nonce = "n2"))
        assertTrue(conflict is GuardOutcome.IdempotencyConflict)
    }

    @Test
    fun conflictingRequestIdDifferentActionRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)
        val conflict = g.evaluate(e.copy(action = "hangup", nonce = "n2"))
        assertTrue(conflict is GuardOutcome.IdempotencyConflict)
    }

    @Test
    fun conflictingRequestIdDifferentTargetRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)
        val conflict = g.evaluate(e.copy(targetNumber = "+15550000", nonce = "n2"))
        assertTrue(conflict is GuardOutcome.IdempotencyConflict)
    }

    @Test
    fun emergencyNumber911Rejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "911", "{}", "sig")
        val out = g.evaluate(e)
        assertTrue(out is GuardOutcome.RejectedEmergencyNumber)
    }

    @Test
    fun emergencyNumberVariantsRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val cases = listOf(
            "9-1-1",
            "tel:911",
            "sip:112@pbx.local",
            "urn:service:sos",
            "112",
            "999",
            "000",
            "08",
            "110",
            "118",
            "119",
            "995",
            "(911)",
            "+911",
            "tel:112",
            "sip:999@example.com",
            "911abc",
            "URN:SERVICE:SOS:ambulance",
            // Parameterized emergency URIs (ccpump defect on #496): params must
            // not smuggle emergency numbers past the hard-block.
            "tel:112;phone-context=+1",
            "tel:999;phone-context=+44",
            "sip:112;user=phone@pbx.local",
            "112;phone-context=emergency",
            "tel:000;phone-context=+61",
            "tel:110;phone-context=+81",
            "tel:118;phone-context=+39",
            "tel:119;phone-context=+81",
            "tel:995;phone-context=+65",
            "tel:08;phone-context=+33",
            "sip:999@pbx.local?Subject=hi",
            "112#123",
            "tel:112#123",
            "911#",
        )
        var i = 0
        for (target in cases) {
            i++
            val g = guard(acceptAll, now = 1_000_000L)
            val e = RemoteControlEnvelope("r$i", 1_000_000L, "n$i", "k1", "dial", target, "{}", "sig")
            val out = g.evaluate(e)
            assertTrue("Expected emergency rejection for '$target' but got $out", out is GuardOutcome.RejectedEmergencyNumber)
        }
    }

    @Test
    fun nonEmergencyNumbersAllowed() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val cases = listOf(
            "555-0199",
            "9115550100",
            "+15550199",
            "1234567890",
            "0800", // not 08 exactly
            "5551234;ext=89", // param truncation must not over-block ordinary numbers
            "tel:+15551234567;ext=9",
            "5551234#999", // '#' tail truncation must not over-block ordinary numbers
        )
        var i = 0
        for (target in cases) {
            i++
            val g = guard(acceptAll, now = 1_000_000L)
            val e = RemoteControlEnvelope("r$i", 1_000_000L, "n$i", "k1", "dial", target, "{}", "sig")
            val out = g.evaluate(e)
            assertTrue("Expected Accepted for '$target' but got $out", out is GuardOutcome.Accepted)
        }
    }

    @Test
    fun emergencyBlockHappensBeforeDispatchAndCannotBeOverridden() {
        // Even with a valid signature and fresh nonce/request, emergency is blocked.
        val fx = makeFixture(targetNumber = "911")
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope)
        assertTrue(out is GuardOutcome.RejectedEmergencyNumber)
    }

    @Test
    fun toStringRedactsSensitiveFields() {
        val fx = makeFixture(targetNumber = "+15551234567", payloadCanonicalJson = "{\"secret\":true}")
        val s = fx.envelope.toString()
        assertFalse("target leaked in toString: $s", s.contains("5551234567"))
        assertFalse("payload leaked in toString: $s", s.contains("secret"))
        assertFalse("signature leaked in toString: $s", s.contains(fx.envelope.signatureBase64))
        assertTrue(s.contains("<redacted>"))
        assertTrue(s.contains("requestId=req-1"))
    }

    @Test
    fun outcomeToStringDoesNotLeakTargetOrPayload() {
        val accepted = GuardOutcome.Accepted(
            RemoteControlEnvelope("r1", 1L, "n", "k", "dial", "+15551234567", "{\"secret\":1}", "SIGBASE64")
        )
        val s = accepted.toString()
        assertFalse(s.contains("5551234567"))
        assertFalse(s.contains("secret"))
        assertFalse(s.contains("SIGBASE64"))

        val emergency = GuardOutcome.RejectedEmergencyNumber("r2")
        val es = emergency.toString()
        assertFalse(es.contains("911"))
        assertTrue(es.contains("r2"))
    }

    @Test
    fun blankRequiredFieldsRejected() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val base = RemoteControlEnvelope("r1", 1_000_000L, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(base.copy(requestId = "")) is GuardOutcome.RejectedInvalidEnvelope)
        assertTrue(g.evaluate(base.copy(keyId = "")) is GuardOutcome.RejectedInvalidEnvelope)
        assertTrue(g.evaluate(base.copy(action = "")) is GuardOutcome.RejectedInvalidEnvelope)
        assertTrue(g.evaluate(base.copy(signatureBase64 = "")) is GuardOutcome.RejectedInvalidEnvelope)
    }

    @Test
    fun blankNonceRejectedAsReplay() {
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, now = 1_000_000L)
        val e = RemoteControlEnvelope("r1", 1_000_000L, "", "k1", "dial", "+15550199", "{}", "sig")
        val out = g.evaluate(e)
        assertTrue(out is GuardOutcome.RejectedNonceReplay)
    }

    @Test
    fun canonicalPayloadIsDeterministicAndLengthPrefixed() {
        val e1 = RemoteControlEnvelope("r1", 1L, "n", "k", "a", "t", "{}", "s")
        val e2 = RemoteControlEnvelope("r1", 1L, "n", "k", "a", "t", "{}", "s")
        assertTrue(e1.canonicalSigningPayload().contentEquals(e2.canonicalSigningPayload()))

        // Field boundary collision check: different field splits must not produce same bytes.
        val a = RemoteControlEnvelope("ab", 1L, "c", "k", "a", null, "{}", "s")
        val b = RemoteControlEnvelope("a", 1L, "bc", "k", "a", null, "{}", "s")
        assertFalse(a.canonicalSigningPayload().contentEquals(b.canonicalSigningPayload()))
    }

    @Test
    fun idempotencyTtlEvictsAndAllowsNewEntry() {
        var now = 1_000_000L
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val g = guard(acceptAll, clock = { now }, idempotencyTtlMs = 100L, nonceTtlMs = 100L)
        val e = RemoteControlEnvelope("r1", now, "n1", "k1", "dial", "+15550199", "{}", "sig")
        assertTrue(g.evaluate(e) is GuardOutcome.Accepted)
        // same requestId within TTL -> duplicate
        assertTrue(g.evaluate(e.copy(nonce = "n2")) is GuardOutcome.DuplicateIdempotent)

        now += 101L
        // after TTL, idempotency entry evicted; nonce also evicted; new request with same id is treated fresh
        val e2 = RemoteControlEnvelope("r1", now, "n2", "k1", "dial", "+15550199", "{}", "sig")
        val out = g.evaluate(e2)
        assertTrue("expected fresh Accepted after idempotency TTL but got $out", out is GuardOutcome.Accepted)
    }

    @Test
    fun malformedSignatureBase64Rejected() {
        val fx = makeFixture()
        val g = guard(fx.verifier, now = fx.envelope.timestampMs)
        val out = g.evaluate(fx.envelope.copy(signatureBase64 = "not-base64!!!"))
        assertTrue(out is GuardOutcome.RejectedInvalidSignature)
    }

    @Test
    fun emergencyCheckNormalizesPrefixesAndSeparators() {
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("911"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("9-1-1"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("(911)"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("tel:911"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("sip:112@pbx.local"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("urn:service:sos"))
        assertTrue(RemoteControlEnvelopeGuard.isEmergencyTarget("911abc"))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget("555-0199"))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget("9115550100"))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget(null))
        assertFalse(RemoteControlEnvelopeGuard.isEmergencyTarget(""))
    }

    @Test
    fun emergencyBypassFormsBlocked() {
        // #489 conformance test 5 gaps (seat 135-super audit): pause/wait
        // suffixes, international prefixes, fullwidth digits, zero-width
        // format chars must not bypass the hard block.
        val blocked = listOf(
            "911p5", "911P5", "911,123", "911;8135", "911!42",
            "+1911", "+1 911", "tel:+1-911", "sip:+1911@pbx.example",
            "011911", "+112", "011112", "1911",
            "\uFF19\uFF11\uFF11",
            "9\u200B11", "9\uFEFF11",
        )
        for (form in blocked) {
            assertTrue(
                "expected blocked: $form",
                RemoteControlEnvelopeGuard.isEmergencyTarget(form),
            )
        }
        // Controls that must stay allowed: 0911,
        // long lookalikes, pause-suffixed ordinary numbers.
        // (Bare "1911" moved to BLOCKED per SAFETY GATE 2026-12-19.)
        val allowed = listOf(
            "0911", "9115550100", "0115550100", "+15550199",
            "5551234p9", "1800FLOWERS",
        )
        for (form in allowed) {
            assertFalse(
                "expected allowed: $form",
                RemoteControlEnvelopeGuard.isEmergencyTarget(form),
            )
        }
    }

    @Test
    fun emergencyDialerMirrorFormsBlocked() {
        // Round-2 audit (adversarial review vs DialStringNormalizer):
        // the guard must be at least as wide as the dialer — leading
        // pause chars, every Unicode decimal digit family, punctuation
        // the dial filter drops, */# prefixes, percent-encoded SIP users.
        val blocked = listOf(
            ",911", ";911", "!911", "p911", "w911", "tel:+1,911",
            "\u0669\u0661\u0661", "\u06F1\u06F1\u06F2",
            "\u096F\u0967\u0967", "\u0669-\u0661-\u0661",
            "9\u20131\u20131", "9\u22121\u22121",
            "\uFF08911\uFF09", "\uFF0B911", "[911]", "9/1/1",
            "#911", "*911*", "*911#", "112#", "112abc", "999abc",
            "sip:9%31%31@pbx.example", "sip:%39%31%31@host",
            "001911", "0111911", "00112", "011112", "1911",
        )
        for (form in blocked) {
            assertTrue(
                "expected blocked: $form",
                RemoteControlEnvelopeGuard.isEmergencyTarget(form),
            )
        }
        val allowed = listOf(
            "9115550100", "9115550100#12", "9115550100x12",
            "9115550100;ext=12", "1125550100",
        )
        for (form in allowed) {
            assertFalse(
                "expected allowed: $form",
                RemoteControlEnvelopeGuard.isEmergencyTarget(form),
            )
        }
    }

    @Test
    fun gateSharedTableBlockedAndAllowed() {
        // SAFETY GATE shared table (2026-12-19, EMERGENCY-GUARD-GATE.md):
        // the ONE table every stacked head (#496/#506/#507/#510) must run
        // against the ONE canonical guard. Unit-test only — never dial.
        // Digit-by-digit + call/ENTER forms are planner-layer (dialpad
        // field armed) and covered in RemoteControlActionPlannerTest.
        val blocked = listOf(
            "911", "112", "999", "+911", "9-1-1", "911abc",
            "911,123", "911;123", "911p123", "911w123", "911!123",
            "sip:911@h", "sip:911,123@h", "sip:911p123@h", "sip:911w123@h",
            "sip:112!123@h", "sips:911@h", "tel:911", "SIP:911", "TEL:911",
            "sip:9%311@h", "911%2C123",
            "\uFF19\uFF11\uFF11", "\u0669\u0661\u0661",
            "011911", "00911", "1911",
            "urn:service:sos", "urn:service:sos:112",
            "---",
        )
        for (form in blocked) {
            assertTrue(
                "gate BLOCK expected: $form",
                RemoteControlEnvelopeGuard.isEmergencyTarget(form),
            )
        }
        val allowed = listOf(
            "9115550100", "1-800-555-0100", "4443", "6012", "sip:alice@h",
        )
        for (form in allowed) {
            assertFalse(
                "gate ALLOW expected: $form",
                RemoteControlEnvelopeGuard.isEmergencyTarget(form),
            )
        }
    }
}
