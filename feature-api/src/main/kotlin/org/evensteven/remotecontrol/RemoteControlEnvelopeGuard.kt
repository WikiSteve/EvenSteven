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
 *
 * Platform note (#489 W6, observed on emulator-5570 API36): the JDK
 * Ed25519 provider is ABSENT on x86_64 Android emulators
 * (NoSuchAlgorithmException from KeyFactory/Signature). Only in that
 * case this verifier falls back to the pure-Kotlin RFC 8032
 * implementation ([PureEd25519Verifier], KAT-pinned by
 * PureEd25519VerifierTest). Malformed keys/signatures still fail
 * closed on every path; the fallback never accepts what the JDK
 * path would reject for a structural reason (same SPKI prefix and
 * length checks apply).
 */
class Ed25519SignatureVerifier(
    private val publicKeysById: Map<String, ByteArray>,
    private val forcePureFallback: Boolean = false,
) : RemoteControlSignatureVerifier {
    override fun verify(keyId: String, payload: ByteArray, signatureBase64: String): Boolean {
        val encodedKey = publicKeysById[keyId] ?: return false
        if (forcePureFallback) return verifyPure(encodedKey, payload, signatureBase64)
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
        } catch (_: java.security.NoSuchAlgorithmException) {
            verifyPure(encodedKey, payload, signatureBase64)
        } catch (_: java.security.spec.InvalidKeySpecException) {
            // In-app on Android, KeyFactory.getInstance("Ed25519") may
            // resolve to the AndroidKeyStore provider, which refuses
            // X509 import with InvalidKeySpecException (observed on
            // emulator-5580 instrumentation). Same provider-absent
            // situation: pure fallback re-validates prefix + on-curve,
            // so malformed keys still fail closed.
            verifyPure(encodedKey, payload, signatureBase64)
        } catch (_: Exception) {
            // Any malformed key/signature case is a verification failure.
            false
        }
    }

    private fun verifyPure(
        encodedKey: ByteArray,
        payload: ByteArray,
        signatureBase64: String,
    ): Boolean {
        val raw = PureEd25519Verifier.rawKeyFromEncoded(encodedKey) ?: return false
        val sigBytes = try {
            Base64.getDecoder().decode(signatureBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return try {
            PureEd25519Verifier.verify(raw, payload, sigBytes)
        } catch (_: Exception) {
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
        val key: String,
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
     * Order is intentional: structural checks -> timestamp -> emergency hard-block ->
     * idempotency lookup -> signature -> nonce replay reservation. Emergency block
     * happens before any dispatch decision and cannot be overridden.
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

        evictExpired(now)

        val fingerprint = idempotencyFingerprint(envelope)
        val existing = idempotencyMap[nonceKey(envelope.keyId, envelope.requestId)]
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

        val verified = try {
            verifier.verify(envelope.keyId, envelope.canonicalSigningPayload(), envelope.signatureBase64)
        } catch (_: Exception) {
            false
        }
        if (!verified) {
            return GuardOutcome.RejectedInvalidSignature(envelope.requestId, envelope.keyId)
        }

        // Reserve nonce only after successful verification (invalid signatures don't burn nonces).
        val nonceEntry = NonceEntry(envelope.keyId, envelope.nonce, now + nonceTtlMs)
        nonceOrder.addLast(nonceEntry)
        nonceSet.add(nonceKey)
        evictNonceOverflow()

        val accepted = GuardOutcome.Accepted(envelope)
        val idemKey = nonceKey(envelope.keyId, envelope.requestId)
        val idemEntry = IdempotencyEntry(idemKey, envelope.requestId, fingerprint, accepted, now + idempotencyTtlMs)
        idempotencyOrder.addLast(idemEntry)
        idempotencyMap[idemKey] = idemEntry
        evictIdempotencyOverflow()

        return accepted
    }

    private fun validateStructure(envelope: RemoteControlEnvelope): GuardOutcome? {
        if (envelope.requestId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "requestId blank")
        if (envelope.keyId.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "keyId blank")
        if (envelope.action.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "action blank")
        if (envelope.signatureBase64.isBlank()) return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "signatureBase64 blank")
        // SAFETY GATE: unparseable target refuses (present targetNumber
        // that normalizes to nothing never reaches dispatch).
        val target = envelope.targetNumber
        if (target != null && normalizeTarget(target).isEmpty()) {
            return GuardOutcome.RejectedInvalidEnvelope(envelope.requestId, "targetNumber unparseable")
        }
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
            val cur = idempotencyMap[head.key]
            if (cur === head) {
                idempotencyMap.remove(head.key)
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
                idempotencyMap.remove(head.key)
            }
        }
    }

    companion object {
        // Canonical set (safety gate 2026-12-19): union of the sets the
        // four stacked heads had diverged to, incl. 111 (NZ) and the
        // safety-first 991.
        private val EMERGENCY_NUMBERS = setOf(
            "911", "112", "999", "000", "08", "110", "118", "119", "995", "111", "991",
        )

        /**
         * Normalize a target number for emergency comparison, mirroring
         * the app's own dial normalization (`DialStringNormalizer`:
         * fold every Unicode decimal digit to ASCII, keep only
         * `[0-9+*#,;]`-class characters) so the guard cannot be narrower
         * than the dialer. Steps: strip tel:/sip: scheme, percent-decode
         * `%HH` (SIP user parts arrive encoded), cut `@host`, trim
         * leading pause/wait chars, cut at the first pause/wait char
         * (the dialed prefix connects first), fold Nd digits, keep only
         * `+*`# plus digits, strip leading `+`.
         */
        internal fun normalizeTarget(raw: String?): String {
            if (raw == null) return ""
            var s = raw.trim()
            val lower = s.lowercase()
            // urn:service:sos* check uses raw lowercased prefix (before stripping).
            // but we return normalized for digit-based checks; caller handles urn separately.
            if (lower.startsWith("urn:service:sos")) return "urn:service:sos"

            // strip scheme prefix tel: / sip: / sips: (longest first)
            if (lower.startsWith("sips:")) {
                s = s.substring(5)
            } else if (lower.startsWith("tel:")) {
                s = s.substring(4)
            } else if (lower.startsWith("sip:")) {
                s = s.substring(4)
            }
            // Percent-decode %HH triplets (SIP user parts are encoded;
            // "sip:9%31%31@host" dials 911). A % not followed by two hex
            // digits stays literal (and is dropped by the filter below).
            s = percentDecode(s)
            // strip @host suffix
            val at = s.indexOf('@')
            if (at >= 0) s = s.substring(0, at)
            // Leading pause/wait chars must not erase the target
            // (",911" dials 911): trim them, then cut at the first
            // pause/wait char — digits before it connect first, so
            // "911p5" / "911,123" / "911;8135" dial 911.
            s = s.trimStart { it.isWhitespace() || it in ",;!pPwW" }
            val pauseAt = s.indexOfAny(charArrayOf(',', ';', '!', 'p', 'P', 'w', 'W'))
            if (pauseAt >= 0) s = s.substring(0, pauseAt)
            // Fold every Unicode decimal digit (Arabic-Indic, Devanagari,
            // fullwidth, ...) to ASCII — the dialer does the same via
            // Character.getNumericValue — and keep only digits/+/*/#.
            // Everything else (letters, dashes incl. U+2013/U+2212,
            // fullwidth punctuation, brackets, %, FORMAT chars such as
            // U+200B) is dropped, matching the dial filter.
            val sb = StringBuilder(s.length)
            for (c in s) {
                when {
                    Character.getType(c.code) == Character.DECIMAL_DIGIT_NUMBER.toInt() ->
                        sb.append(('0' + Character.getNumericValue(c)).toChar())
                    c == '+' || c == '*' || c == '#' -> sb.append(c)
                    else -> Unit
                }
            }
            s = sb.toString()
            // strip leading +
            while (s.startsWith("+")) s = s.substring(1)
            return s
        }

        /**
         * Pause/wait-separated segments of [raw] after the same
         * scheme/percent/@ extraction as [normalizeTarget]. Segments
         * contain no pause chars by construction.
         */
        private fun pauseSegmentsOf(raw: String?): List<String> {
            if (raw == null) return emptyList()
            var s = raw.trim()
            val lower = s.lowercase()
            if (lower.startsWith("sips:")) {
                s = s.substring(5)
            } else if (lower.startsWith("tel:")) {
                s = s.substring(4)
            } else if (lower.startsWith("sip:")) {
                s = s.substring(4)
            }
            s = percentDecode(s)
            val at = s.indexOf('@')
            if (at >= 0) s = s.substring(0, at)
            return s.split(Regex("[,;!pPwW\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
        }

        /** Bounded 2-pass %HH decoding: double-encoded forms (%252C) decode too. */
        /**
         * [core] plus its international-prefix remainders. Drop-1 is
         * unconditional (gate settlement: bare "1911" blocks); 00 and
         * 011 prefixes strip one layer, plus a following country-1.
         */
        private fun intlRemainders(core: String): List<String> {
            val out = ArrayList<String>(4)
            out += core
            if (core.startsWith("1")) out += core.drop(1)
            if (core.startsWith("00")) {
                out += core.drop(2)
                if (core.drop(2).startsWith("1")) out += core.drop(3)
            }
            if (core.startsWith("011")) {
                out += core.drop(3)
                if (core.drop(3).startsWith("1")) out += core.drop(4)
            }
            return out
        }

        private fun percentDecode(value: String): String {
            var s = value
            repeat(2) {
                if ('%' !in s) return s
                val sb = StringBuilder(s.length)
                var i = 0
                while (i < s.length) {
                    val c = s[i]
                    if (c == '%' && i + 2 < s.length) {
                        val hi = Character.digit(s[i + 1], 16)
                        val lo = Character.digit(s[i + 2], 16)
                        if (hi >= 0 && lo >= 0) {
                            sb.append((hi * 16 + lo).toChar())
                            i += 3
                            continue
                        }
                    }
                    sb.append(c)
                    i++
                }
                s = sb.toString()
            }
            return s
        }

        /** Unbypassable emergency-number hard-block. */
        fun isEmergencyTarget(rawTarget: String?): Boolean {
            if (rawTarget == null) return false
            val rawLower = rawTarget.trim().lowercase()
            if (rawLower.startsWith("urn:service:sos")) return true

            // Unparseable target: refuse (gate rule). Null/blank stay
            // false (no target present). Non-blank input that normalizes
            // to nothing is refused UNLESS it is letter-only (a SIP user
            // name like "alice" is not a dial target and must pass;
            // punctuation garbage like "---" is refused).
            if (rawTarget.isBlank()) return false
            val normalized = normalizeTarget(rawTarget)
            if (normalized.isEmpty()) return rawTarget.none { it.isLetter() }
            if (normalized.lowercase().startsWith("urn:service:sos")) return true

            // Percent-encoded forms are strict: if the raw target
            // carried %HH encodings, a decoded emergency-code prefix
            // blocks even with a digit tail ("sip:9%311@h" -> "9111").
            val decoded = percentDecode(rawTarget)
            if (decoded != rawTarget) {
                val decodedCore = normalizeTarget(decoded).trimStart('#', '*')
                if (intlRemainders(decodedCore)
                    .any { cand -> EMERGENCY_NUMBERS.any { cand.substringBefore('#').startsWith(it) } }
                ) {
                    return true
                }
            }

            // Pause-separated segments dial in sequence: "tel:+1,911"
            // reaches 911 after the pause even though the pre-pause
            // prefix is just "+1". If any segment is itself an
            // emergency target, block. Segments contain no pause chars,
            // so the recursion terminates at depth 1.
            val segments = pauseSegmentsOf(rawTarget)
            if (segments.size > 1 && segments.any { isEmergencyTarget(it) }) {
                return true
            }

            // Pause-inside-digits ("9,11", "91,1") dial the rejoined
            // digits on some paths: also compare with every pause/wait
            // and whitespace char removed (conservative, gate fail-closed).
            val rejoined = normalizeTarget(
                rawTarget.replace(Regex("[,;!pPwW\\s]"), "")
            )
            if (rejoined.isNotEmpty() && rejoined != normalized &&
                isEmergencyTarget(rejoined)) {
                return true
            }

            // Leading */# service prefixes do not disguise the number
            // ("#911", "*911#" dial 911 on the dial path).
            val core = normalized.trimStart('#', '*')
            if (core.isEmpty()) return true // unparseable ("***", "#")

            // Candidates: the core itself plus international-prefix
            // remainders. Gate settlement (2026-12-19): bare "1911" is
            // BLOCK — a remote caller loses nothing, a person can still
            // dial it by hand. The 00 prefix ("001911") and 011
            // ("011911", "0111911") dial the emergency number too.
            val candidates = intlRemainders(core)

            for (candidate in candidates) {
                // Extension suffix after '#' is not part of the dialed
                // network number: "9115550100#12" stays allowed.
                val net = candidate.substringBefore('#')
                if (net.isEmpty()) continue
                if (net in EMERGENCY_NUMBERS) return true
                // Emergency code with a non-digit tail ("112abc" — after
                // normalization letters are dropped, so this fires on
                // */# tails): generalized from the old 911-only rule.
                // All-digit tails are long numbers, not emergencies
                // ("9115550100" stays allowed).
                for (code in EMERGENCY_NUMBERS) {
                    if (net.startsWith(code) && net.length > code.length &&
                        net.drop(code.length).any { !it.isDigit() }
                    ) {
                        return true
                    }
                }
            }
            return false
        }
    }
}
