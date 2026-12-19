package org.evensteven.remotecontrol

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-JVM remote-control envelope verification + replay/idempotency guard.
 *
 * No Android framework imports. No third-party crypto dependencies.
 *
 * Security properties:
 * - Signature is verified over deterministic length-prefixed canonical bytes.
 * - Timestamp skew is enforced relative to an injectable clock.
 * - Nonces are replay-protected per (keyId, nonce) with bounded expiry/eviction.
 * - requestId is idempotent for identical payloads and conflicts on different payloads.
 * - Emergency-number targets are unconditionally hard-blocked before dispatch.
 * - toString() redacts PII/sensitive material (target, payload, signature).
 */
data class RemoteControlEnvelope(
    val requestId: String,
    val timestampMs: Long,
    val nonce: String,
    val keyId: String,
    val action: String,
    val targetNumber: String? = null,
    val payloadCanonicalJson: String,
    val signatureBase64: String,
) {
    /**
     * Deterministic UTF-8 length-prefixed framing. Each field is encoded as
     * [4-byte big-endian byte length][UTF-8 bytes]. The field count is prefixed
     * so structural changes cannot collide with field content.
     */
    fun canonicalSigningPayload(): ByteArray {
        val fields = listOf(
            requestId,
            timestampMs.toString(),
            nonce,
            keyId,
            action,
            targetNumber ?: "",
            payloadCanonicalJson,
        )
        var total = 4 // field count
        val encoded = ArrayList<ByteArray>(fields.size)
        for (f in fields) {
            val bytes = f.toByteArray(StandardCharsets.UTF_8)
            encoded += bytes
            total += 4 + bytes.size
        }
        val buf = ByteBuffer.allocate(total)
        buf.putInt(fields.size)
        for (bytes in encoded) {
            buf.putInt(bytes.size)
            buf.put(bytes)
        }
        return buf.array()
    }

    override fun toString(): String =
        "RemoteControlEnvelope(requestId=$requestId, timestampMs=$timestampMs, " +
            "nonce=$nonce, keyId=$keyId, action=$action, " +
            "targetNumber=${redact(targetNumber)}, payloadCanonicalJson=<redacted>, " +
            "signatureBase64=<redacted>)"
}

fun interface RemoteControlSignatureVerifier {
    /** Returns true only when [signatureBase64] is a valid signature for [payload] under [keyId]. */
    fun verify(keyId: String, payload: ByteArray, signatureBase64: String): Boolean
}

/**
 * JDK Ed25519 verifier helper (JDK 15+). Accepts an X.509-encoded public key per keyId.
 * Pure JDK - no third-party crypto dependencies.
 */
class Ed25519SignatureVerifier(
    private val publicKeysById: Map<String, ByteArray>,
) : RemoteControlSignatureVerifier {
    override fun verify(keyId: String, payload: ByteArray, signatureBase64: String): Boolean {
        val encodedKey = publicKeysById[keyId] ?: return false
        return try {
            val keySpec = X509EncodedKeySpec(encodedKey)
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(keySpec)
            val sigBytes = try {
                Base64.getDecoder().decode(signatureBase64)
            } catch (_: IllegalArgumentException) {
                return false
            }
            val sig = Signature.getInstance("Ed25519")
            sig.initVerify(publicKey)
            sig.update(payload)
            sig.verify(sigBytes)
        } catch (_: Exception) {
            // Any malformed key/signature/unsupported-provider case is a verification failure.
            false
        }
    }
}

/** Outcome of envelope verification/guard evaluation. */
sealed class GuardOutcome {
    /** Envelope accepted; caller may dispatch exactly once for this request. */
    data class Accepted(val envelope: RemoteControlEnvelope) : GuardOutcome() {
        override fun toString(): String = "Accepted(requestId=${envelope.requestId}, action=${envelope.action})"
    }

    /**
     * Duplicate requestId with identical action/target/payload within TTL.
     * Caller MUST NOT dispatch again; return/use the cached outcome.
     */
    data class DuplicateIdempotent(
        val requestId: String,
        val cachedOutcome: GuardOutcome,
    ) : GuardOutcome() {
        override fun toString(): String =
            "DuplicateIdempotent(requestId=$requestId, cachedOutcome=${cachedOutcome::class.simpleName})"
    }

    /** Duplicate requestId but the action/target/payload differ - reject to prevent confusion. */
    data class IdempotencyConflict(val requestId: String) : GuardOutcome() {
        override fun toString(): String = "IdempotencyConflict(requestId=$requestId)"
    }

    /** Signature invalid or key unknown. */
    data class RejectedInvalidSignature(val requestId: String, val keyId: String) : GuardOutcome() {
        override fun toString(): String = "RejectedInvalidSignature(requestId=$requestId, keyId=$keyId)"
    }

    /** Timestamp outside allowed skew window. */
    data class RejectedTimestampSkew(
        val requestId: String,
        val timestampMs: Long,
        val nowMs: Long,
        val maxSkewMs: Long,
    ) : GuardOutcome() {
        override fun toString(): String =
            "RejectedTimestampSkew(requestId=$requestId, timestampMs=$timestampMs, nowMs=$nowMs, maxSkewMs=$maxSkewMs)"
    }

    /** Nonce blank or already seen for this key within the replay window. */
    data class RejectedNonceReplay(val requestId: String, val keyId: String) : GuardOutcome() {
        override fun toString(): String = "RejectedNonceReplay(requestId=$requestId, keyId=$keyId)"
    }

    /** Target is an emergency number - unconditionally blocked, no override. */
    data class RejectedEmergencyNumber(val requestId: String) : GuardOutcome() {
        // Never include the number.
        override fun toString(): String = "RejectedEmergencyNumber(requestId=$requestId)"
    }

    /** Structural/request field invalid (blank required field etc.). */
    data class RejectedInvalidEnvelope(val requestId: String, val reason: String) : GuardOutcome() {
        override fun toString(): String = "RejectedInvalidEnvelope(requestId=$requestId, reason=$reason)"
    }
}

private fun redact(value: String?): String = if (value == null) "null" else "<redacted>"

class RemoteControlEnvelopeGuard(
    private val verifier: RemoteControlSignatureVerifier,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxSkewMs: Long = 30_000L,
    private val nonceTtlMs: Long = 120_000L,
    private val idempotencyTtlMs: Long = 300_000L,
    private val maxNonceEntries: Int = 10_000,
    private val maxIdempotencyEntries: Int = 10_000,
) {
    init {
        require(maxSkewMs >= 0) { "maxSkewMs must not be negative" }
        require(nonceTtlMs >= 0) { "nonceTtlMs must not be negative" }
        require(idempotencyTtlMs >= 0) { "idempotencyTtlMs must not be negative" }
        require(maxNonceEntries > 0) { "maxNonceEntries must be positive" }
        require(maxIdempotencyEntries > 0) { "maxIdempotencyEntries must be positive" }
    }

    private data class NonceEntry(val keyId: String, val nonce: String, val expiresAtMs: Long)
    private data class IdempotencyEntry(
        val requestId: String,
        val fingerprint: String,
        val outcome: GuardOutcome,
        val expiresAtMs: Long,
    )

    // Access synchronized on this guard instance for deterministic eviction.
    private val nonceOrder = ArrayDeque<NonceEntry>()
    private val nonceSet = HashSet<String>()
    private val idempotencyOrder = ArrayDeque<IdempotencyEntry>()
    private val idempotencyMap = LinkedHashMap<String, IdempotencyEntry>()

    /**
     * Validate and reserve an envelope for dispatch.
     *
     * Order is intentional: structural checks -> skew -> emergency hard-block ->
     * signature -> idempotency lookup -> nonce replay reservation. Emergency block
     * happens before any dispatch decision and cannot be overridden. Cached
     * responses are only served after signature verification, so unauthenticated
     * duplicates cannot be served from the cache.
     */
    @Synchronized
    fun evaluate(envelope: RemoteControlEnvelope): GuardOutcome {
        val now = clockMs()

        val structural = validateStructure(envelope)
        if (structural != null) return structural

        val skew = envelope.timestampMs - now
        if (skew < -maxSkewMs || skew > maxSkewMs) {
            return GuardOutcome.RejectedTimestampSkew(envelope.requestId, envelope.timestampMs, now, maxSkewMs)
        }

        // Unbypassable emergency hard-block BEFORE any dispatch / idempotent success reuse.
        if (isEmergencyTarget(envelope.targetNumber)) {
            return GuardOutcome.RejectedEmergencyNumber(envelope.requestId)
        }

        // --- NEW: signature verification BEFORE idempotency lookup ---
        // Invalidate cached responses must not be served unauthenticated.
        val verified = try {
            verifier.verify(envelope.keyId, envelope.canonicalSigningPayload(), envelope.signatureBase64)
        } catch (_: Exception) {
            false
        }
        if (!verified) {
            return GuardOutcome.RejectedInvalidSignature(envelope.requestId, envelope.keyId)
        }
        // invalid sig does NOT burn nonce; duplicate identical (valid sig)
        // will still DuplicateIdempotent without nonce burn.

        evictExpired(now)

        val fingerprint = idempotencyFingerprint(envelope)
        val existing = idempotencyMap[envelope.requestId]
        if (existing != null) {
            return if (existing.fingerprint == fingerprint) {
                GuardOutcome.DuplicateIdempotent(envelope.requestId, existing.outcome)
            } else {
                GuardOutcome.IdempotencyConflict(envelope.requestId)
            }
        }

        val nonceKey = nonceKey(envelope.keyId, envelope.nonce)
        if (envelope.nonce.isBlank() || nonceSet.contains(nonceKey)) {
            return GuardOutcome.RejectedNonceReplay(envelope.requestId, envelope.keyId)
        }

        // Reserve nonce only after successful verification (invalid signatures don't burn nonces).
        val nonceEntry = NonceEntry(envelope.keyId, envelope.nonce, now + nonceTtlMs)
        nonceOrder.addLast(nonceEntry)
        nonceSet.add(nonceKey)
        evictNonceOverflow()

        val accepted = GuardOutcome.Accepted(envelope)
        val idemEntry = IdempotencyEntry(envelope.requestId, fingerprint, accepted, now + idempotencyTtlMs)
        idempotencyOrder.addLast(idemEntry)
        idempotencyMap[envelope.requestId] = idemEntry
        evictIdempotencyOverflow()

        return accepted
    }

    private fun validateStructure(envelope: RemoteControlEnvelope): GuardOutcome? {
        if (envelope.requestId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "requestId blank")
        if (envelope.keyId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "keyId blank")
        if (envelope.action.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "action blank")
        if (envelope.signatureBase64.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "signatureBase64 blank")
        return null
    }

    private fun idempotencyFingerprint(envelope: RemoteControlEnvelope): String =
        // Length-prefixed to avoid ambiguity.
        listOf(envelope.action, envelope.targetNumber ?: "", envelope.payloadCanonicalJson)
            .joinToString("|") { it.length.toString() + ":" + it }

    private fun nonceKey(keyId: String, nonce: String): String = keyId.length.toString() + ":" + keyId + "|" + nonce

    private fun evictExpired(now: Long) {
        while (true) {
            val head = nonceOrder.peekFirst() ?: break
            if (head.expiresAtMs > now) break
            nonceOrder.removeFirst()
            nonceSet.remove(nonceKey(head.keyId, head.nonce))
        }
        while (true) {
            val head = idempotencyOrder.peekFirst() ?: break
            if (head.expiresAtMs > now) break
            idempotencyOrder.removeFirst()
            // Only remove if it's the same entry (not replaced, though replacement shouldn't happen).
            val cur = idempotencyMap[head.requestId]
            if (cur === head) {
                idempotencyMap.remove(head.requestId)
            }
        }
    }

    private fun evictNonceOverflow() {
        while (nonceSet.size > maxNonceEntries) {
            val head = nonceOrder.pollFirst() ?: break
            nonceSet.remove(nonceKey(head.keyId, head.nonce))
        }
    }

    private fun evictIdempotencyOverflow() {
        while (idempotencyMap.size > maxIdempotencyEntries) {
            val head = idempotencyOrder.pollFirst() ?: break
            val cur = idempotencyMap[head.requestId]
            if (cur === head) {
                idempotencyMap.remove(head.requestId)
            }
        }
    }

    companion object {
        private val EMERGENCY_NUMBERS = setOf(
            "911", "112", "999", "000", "08", "110", "118", "119", "995",
            // 111 = NZ emergency; 991 added safety-first (conformance C4).
            "111", "991",
        )

        /**
         * Normalize a target number for emergency comparison.
         *
         * Strips whitespace, dashes, parens, dots, tel:/sip: prefixes, @host suffixes,
         * leading +, and DTMF/pause chars. Returns the normalized dial string (digits/letters
         * that remain) and also exposes the raw lowercased form for urn:service:sos matching.
         */
        internal fun normalizeTarget(raw: String?): String {
            if (raw == null) return ""
            var s = raw.trim()
            val lower = s.lowercase()
            // urn:service:sos* check uses raw lowercased prefix (before stripping).
            // but we return normalized for digit-based checks; caller handles urn separately.
            if (lower.startsWith("urn:service:sos")) return "urn:service:sos"

            // strip scheme prefix tel: / sip:
            if (lower.startsWith("tel:")) {
                s = s.substring(4)
            } else if (lower.startsWith("sip:")) {
                s = s.substring(4)
            }
            // Drop URI parameters (tel: ...;phone-context=..., sip: ...;user=phone@...,
            // sip: ...?...headers) and DTMF '#' tails: everything from the first
            // ';', '?' or '#' is not part of the dialed number prefix. Fail-closed
            // truncation (ccpump defect on #496): keeping parameter names/values
            // would smuggle emergency numbers past the exact-set check
            // (e.g. "tel:112;phone-context=+1", "112#123").
            val paramCut = listOf(s.indexOf(';'), s.indexOf('?'), s.indexOf('#'))
                .filter { it >= 0 }
                .minOrNull()
            if (paramCut != null) s = s.substring(0, paramCut)
            // strip @host suffix
            val at = s.indexOf('@')
            if (at >= 0) s = s.substring(0, at)
            // strip visual separators and dtmf/pause chars and whitespace
            val sb = StringBuilder(s.length)
            for (c in s) {
                when {
                    c.isWhitespace() -> Unit
                    c == '-' || c == '(' || c == ')' || c == '.' -> Unit
                    c == ',' || c == ';' || c == '!' -> Unit // pause/wait
                    c == 'p' || c == 'P' || c == 'w' || c == 'W' -> Unit // pause/wait letters
                    else -> sb.append(c)
                }
            }
            s = sb.toString()
            // strip leading +
            while (s.startsWith("+")) s = s.substring(1)
            return s
        }

        /**
         * Fold percent-encoded sequences (bounded, 2 passes), Unicode
         * decimal digits to ASCII, and strip format characters
         * (zero-width space/BOM/ZWJ etc.) so encoded forms cannot slip
         * past the comparison. Comparison-only; never used for dialing.
         */
        private fun foldForEmergencyCompare(raw: String): String {
            var s = raw
            var passes = 0
            while (passes < 2) {
                val sb = StringBuilder(s.length)
                var changed = false
                var i = 0
                while (i < s.length) {
                    val c = s[i]
                    if (c == '%' && i + 2 < s.length) {
                        val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                        if (v != null) {
                            sb.append(v.toChar())
                            i += 3
                            changed = true
                            continue
                        }
                    }
                    sb.append(c)
                    i++
                }
                s = sb.toString()
                if (!changed) break
                passes++
            }
            val out = StringBuilder(s.length)
            for (c in s) {
                if (Character.getType(c) == Character.FORMAT.toInt()) continue
                val digit = c.digitToIntOrNull()
                if (digit != null) out.append('0' + digit) else out.append(c)
            }
            return out.toString()
        }

        private fun candidateIsEmergency(normalized: String): Boolean {
            // Service-code prefixes (*911, #911) do not de-risk the number.
            val c = normalized.trimStart('*', '#')
            if (c.isEmpty()) return false
            if (c.lowercase().startsWith("urn:service:sos")) return true
            if (c in EMERGENCY_NUMBERS) return true
            // NANP country-code form of a 3-digit emergency (tel:+1-911 -> 1911).
            if (c.length == 4 && c[0] == '1' && c.substring(1) in EMERGENCY_NUMBERS) return true
            // Emergency base followed by a non-digit tail ("911abc", "112x",
            // "112#"): blocked for every base, not just 911. A pure-digit
            // tail stays allowed ("9115550100", "0800") per requirements.
            for (base in EMERGENCY_NUMBERS) {
                if (c.length > base.length && c.startsWith(base) &&
                    c.substring(base.length).any { !it.isDigit() }
                ) {
                    return true
                }
            }
            return false
        }

        /** Unbypassable emergency-number hard-block. */
        fun isEmergencyTarget(rawTarget: String?): Boolean {
            if (rawTarget == null) return false
            val folded = foldForEmergencyCompare(rawTarget)
            val rawLower = folded.trim().lowercase()
            if (rawLower.startsWith("urn:service:sos")) return true

            // tel:/sip: parameters after ';' are not part of the number
            // (tel:112;phone-context=... must still compare as "112").
            var work = folded.trim()
            val lowerWork = work.lowercase()
            if (lowerWork.startsWith("tel:") || lowerWork.startsWith("sip:")) {
                val semi = work.indexOf(';')
                if (semi >= 0) work = work.substring(0, semi)
            }

            // Pause/wait segment: everything from the first , ; ! p P w W
            // on is DTMF/post-dial material; the segment before it is what
            // gets dialed first ("911,123" dials 911). Conformance C4.
            // Control whitespace also terminates the segment (embedded
            // newline forms); a plain space does not (it is a join
            // separator stripped by normalization, e.g. "9 11" -> "911").
            val pauseIdx = work.indexOfFirst {
                it == ',' || it == ';' || it == '!' || it == 'p' || it == 'P' || it == 'w' || it == 'W' ||
                    it == '\n' || it == '\r' || it == '\t'
            }
            val segment = if (pauseIdx >= 0) work.substring(0, pauseIdx) else work

            return candidateIsEmergency(normalizeTarget(segment)) ||
                candidateIsEmergency(normalizeTarget(work))
        }
    }
}
