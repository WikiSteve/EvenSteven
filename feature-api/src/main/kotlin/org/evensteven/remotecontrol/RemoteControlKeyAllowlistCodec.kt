package org.evensteven.remotecontrol

import java.util.Base64
import java.util.Collections

/**
 * One enrolled remote-control controller.
 *
 * Immutable: all fields are `val`, enrollment is validated exactly once at
 * construction time and never mutated afterwards (use [revoke] on the
 * enclosing allowlist to obtain an unchanged copy with `revoked = true`).
 *
 * Validation on enrollment (throws `IllegalArgumentException`):
 * - [keyId] must match `^[A-Za-z0-9._-]{1,64}$`.
 * - [publicKeyBase64] must be strict RFC 4648 base64 with padding (no
 *   whitespace, no garbage) whose decoded bytes are either 32 raw Ed25519
 *   bytes or a 44-byte X.509 SPKI Ed25519 DER (`302a300506032b6570032100` +
 *   32 bytes).
 *
 * `toString()` NEVER prints [publicKeyBase64]; see [toString].
 */
data class EnrolledControllerKey(
    val keyId: String,
    val publicKeyBase64: String,
    val label: String,
    val enrolledAtMs: Long,
    val revoked: Boolean = false,
) {
    init {
        require(KEY_ID_REGEX.matches(keyId)) {
            "keyId must match ^[A-Za-z0-9._-]{1,64}$: $keyId"
        }
        validatePublicKeyBase64(publicKeyBase64)
    }

    override fun toString(): String =
        "EnrolledControllerKey(keyId=$keyId, label=$label, enrolledAtMs=$enrolledAtMs, " +
            "revoked=$revoked, publicKeyBase64=REDACTED)"

    companion object {
        internal val KEY_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")
        internal val STRICT_BASE64 = Regex(
            "^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$"
        )

        /** 12-byte X.509 SPKI Ed25519 DER prefix (RFC 8410): 17f1... see below. */
        internal val SPKI_ED25519_DER_PREFIX_HEX = "302a300506032b6570032100"

        internal fun decodeHex(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "hex must be byte-aligned" }
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }

        /**
         * Validates that [publicKeyBase64] is strict base64 whose decoded bytes
         * are exactly one of the two supported Ed25519 encodings:
         * - 32 raw bytes (raw Ed25519 public key), or
         * - 44 bytes: X.509 SPKI Ed25519 DER (12-byte prefix + 32 key bytes).
         *
         * Throws `IllegalArgumentException` on any deviation.
         */
        internal fun validatePublicKeyBase64(publicKeyBase64: String): ByteArray {
            require(STRICT_BASE64.matches(publicKeyBase64)) {
                "publicKeyBase64 must be strict base64"
            }
            val bytes = Base64.getDecoder().decode(publicKeyBase64)
            val isRaw = bytes.size == RAW_ED25519_BYTES
            val prefix = if (bytes.size == X509_SPKI_ED25519_DER_BYTES) {
                SPKI_ED25519_DER_PREFIX_HEX.let { decodeHex(it) }
            } else {
                null
            }
            require(isRaw || (prefix != null && bytes.take(prefix.size).toByteArray().contentEquals(prefix))) {
                "publicKeyBase64 must be exactly 32 raw Ed25519 bytes or " +
                    "44 bytes of X.509 SPKI Ed25519 DER"
            }
            return bytes
        }

        internal const val RAW_ED25519_BYTES = 32
        internal const val X509_SPKI_ED25519_DER_BYTES = 44
    }
}

/**
 * Fail-closed, immutable allowlist of enrolled controller keys.
 *
 * OFF BY DEFAULT: [enabled] is `false` and [keys] is empty unless explicitly
 * supplied, so a freshly constructed instance — and any decoded corruption —
 * leaves remote control disabled. [keys] are canonicalized at construction:
 * sorted by [EnrolledControllerKey.keyId], with duplicate `keyId` rejected
 * ([IllegalArgumentException]).
 *
 * Lookup/revocation semantics:
 * - [findActiveKey] returns null when [enabled] is false, or the matching key
 *   is revoked, or the key is unknown — never a revoked key as "active".
 * - [revoke] is idempotent: revoking a missing or already-revoked key returns
 *   this allowlist unchanged.
 *
 * `toString()` never prints any `publicKeyBase64`.
 */
class RemoteControlKeyAllowlist(
    enabled: Boolean = false,
    keys: List<EnrolledControllerKey> = emptyList(),
 ) {
    val enabled: Boolean = enabled
    val keys: List<EnrolledControllerKey> = Collections.unmodifiableList(canonicalize(keys))

    private fun canonicalize(keys: List<EnrolledControllerKey>): List<EnrolledControllerKey> {
        val sorted = keys.sortedBy { it.keyId }
        var previousKeyId: String? = null
        for (key in sorted) {
            require(key.keyId != previousKeyId) { "duplicate keyId: ${key.keyId}" }
            previousKeyId = key.keyId
        }
        return sorted.toList()
    }

    fun findActiveKey(keyId: String): EnrolledControllerKey? =
        if (!enabled) null
        else keys.firstOrNull { it.keyId == keyId && !it.revoked }

    /** Returns a NEW allowlist; this instance is unchanged. Idempotent. */
    fun revoke(keyId: String): RemoteControlKeyAllowlist {
        val target = keys.firstOrNull { it.keyId == keyId } ?: return this
        if (target.revoked) return this
        return RemoteControlKeyAllowlist(
            enabled = enabled,
            keys = keys.map { if (it.keyId == keyId) it.copy(revoked = true) else it },
        )
    }

    override fun equals(other: Any?): Boolean =
        other is RemoteControlKeyAllowlist && enabled == other.enabled && keys == other.keys

    override fun hashCode(): Int = 31 * enabled.hashCode() + keys.hashCode()

    override fun toString(): String =
        "RemoteControlKeyAllowlist(enabled=$enabled, keys=${keys.size} key(s), " +
            "keyIds=[${keys.joinToString(",") { it.keyId }}], publicKeyBase64=REDACTED)"
}

/**
 * Deterministic, fail-closed codec for [RemoteControlKeyAllowlist]
 * persisted across process death.
 *
 * Format (line-based, deterministic key order — ascending [EnrolledControllerKey.keyId]):
 *
 * ```
 * RCKA1
 * <enabled: "0"|"1">
 * <keyCount: non-negative decimal>
 * <keyId> <label-base64> <publicKeyBase64> <enrolledAtMs> <"0"|"1">
 * ...
 * ```
 *
 * `label` is free text, so it is held as strict base64 of its UTF-8 bytes;
 * `keyId` is restricted to a safe alphabet by enrollment validation; the
 * public key is itself strict base64. Newlines, carriage returns and the
 * `:` delimiter never appear inside any field, so framing is unambiguous.
 *
 * [encode] output is canonical: the same allowlist always encodes to the same
 * string (keys are stored pre-sorted, `RCKA1` is the only version header).
 *
 * [decode] is fail-closed: null, blank, corrupt, truncated, wrong-version or
 * otherwise malformed input returns the OFF-BY-DEFAULT allowlist
 * (`enabled = false, keys = emptyList()`) — never an enabled allowlist, never
 * throws.
 */
object RemoteControlKeyAllowlistCodec {

    internal const val FORMAT_HEADER = "RCKA1"

    fun encode(allowlist: RemoteControlKeyAllowlist): String {
        val lines = mutableListOf(
            FORMAT_HEADER,
            if (allowlist.enabled) "1" else "0",
            allowlist.keys.size.toString(),
        )
        for (key in allowlist.keys) {
            lines += listOf(
                key.keyId,
                Base64.getEncoder().encodeToString(key.label.toByteArray(Charsets.UTF_8)),
                key.publicKeyBase64,
                key.enrolledAtMs.toString(),
                if (key.revoked) "1" else "0",
            ).joinToString(" ")
        }
        return lines.joinToString("\n")
    }

    fun decode(raw: String?): RemoteControlKeyAllowlist {
        if (raw == null || raw.isBlank()) return defaultAllowlist()
        try {
            return decodeOrThrow(raw)
        } catch (_: Exception) {
            return defaultAllowlist()
        }
    }

    private fun defaultAllowlist(): RemoteControlKeyAllowlist =
        RemoteControlKeyAllowlist(enabled = false, keys = emptyList())

    private fun decodeOrThrow(raw: String): RemoteControlKeyAllowlist {
        if (raw.indexOf('\r') >= 0) {
            throw IllegalArgumentException("carriage return in input")
        }
        val lines = raw.split("\n")
        require(lines.size >= 3) { "snapshot too short" }
        require(lines[0] == FORMAT_HEADER) { "unknown format header" }
        require(lines[1] == "0" || lines[1] == "1") { "bad enabled flag" }
        require(lines[2].matches(Regex("[0-9]+"))) { "bad key count" }
        val count = lines[2].toIntOrNull()
            ?: throw IllegalArgumentException("bad key count")
        require(count >= 0) { "negative key count" }
        require(lines.size == count + 3) { "key line count mismatch" }

        val keys = mutableListOf<EnrolledControllerKey>()
        for (index in 0 until count) {
            val fields = lines[3 + index].split(" ")
            require(fields.size == 5) { "bad key line" }
            val keyId = fields[0]
            val label = decodeLabel(fields[1])
            val publicKeyBase64 = fields[2]
            // Validated strictly here and again inside the constructor.
            EnrolledControllerKey.validatePublicKeyBase64(publicKeyBase64)
            val enrolledAtMs = parseLong(fields[3])
            val revoked = when (fields[4]) {
                "0" -> false
                "1" -> true
                else -> throw IllegalArgumentException("bad revoked flag")
            }
            keys += EnrolledControllerKey(keyId, publicKeyBase64, label, enrolledAtMs, revoked)
        }
        return RemoteControlKeyAllowlist(lines[1] == "1", keys)
    }

    private fun decodeLabel(labelB64: String): String {
        require(EnrolledControllerKey.STRICT_BASE64.matches(labelB64)) {
            "bad label base64"
        }
        val bytes = Base64.getDecoder().decode(labelB64)
        val label = String(bytes, Charsets.UTF_8)
        // Strict UTF-8 round-trip: invalid bytes would silently be replaced.
        require(Base64.getEncoder().encodeToString(label.toByteArray(Charsets.UTF_8)) == labelB64) {
            "label is not valid UTF-8"
        }
        return label
    }

    private fun parseLong(text: String): Long {
        if (!text.matches(Regex("-?[0-9]+"))) {
            throw IllegalArgumentException("bad enrolledAtMs")
        }
        return text.toLongOrNull() ?: throw IllegalArgumentException("bad enrolledAtMs")
    }
}
