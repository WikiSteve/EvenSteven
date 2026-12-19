package org.evensteven.remotecontrol

/**
 * Pure-JVM JSON codec for the #489 remote-control envelope wire format.
 *
 * Wire JSON is a FLAT object with keys in this exact encode order:
 * `v, requestId, timestampMs, nonce, keyId, action, targetNumber, payloadCanonicalJson,
 * signatureBase64`.
 *
 * No android.* imports. No third-party dependencies. The string escaper is a private
 * copy of the style used by [SeenScreenJsonModel.escapeJsonString]; that file is left
 * untouched.
 *
 * Decoding is strict / fail-closed: any malformed input returns `null`.
 */
object RemoteControlEnvelopeJson {

    private const val VERSION: Int = 1

    private val REQUIRED_KEYS = setOf(
        "v",
        "requestId",
        "timestampMs",
        "nonce",
        "keyId",
        "action",
        "payloadCanonicalJson",
        "signatureBase64",
    )

    /** All keys accepted by the decoder; anything else is rejected (fail-closed). */
    private val KNOWN_KEYS = REQUIRED_KEYS + "targetNumber"

    /**
     * Encode [envelope] as compact RFC 8259 JSON with keys in the fixed wire order.
     * `targetNumber` is emitted as a JSON string when present, or JSON `null` when absent.
     */
    fun encode(envelope: RemoteControlEnvelope): String {
        val sb = StringBuilder()
        sb.append('{')
        sb.append("\"v\":1")
        sb.append(",\"requestId\":").append(escapeJsonString(envelope.requestId))
        sb.append(",\"timestampMs\":").append(envelope.timestampMs)
        sb.append(",\"nonce\":").append(escapeJsonString(envelope.nonce))
        sb.append(",\"keyId\":").append(escapeJsonString(envelope.keyId))
        sb.append(",\"action\":").append(escapeJsonString(envelope.action))
        sb.append(",\"targetNumber\":").append(envelope.targetNumber?.let { escapeJsonString(it) } ?: "null")
        sb.append(",\"payloadCanonicalJson\":").append(escapeJsonString(envelope.payloadCanonicalJson))
        sb.append(",\"signatureBase64\":").append(escapeJsonString(envelope.signatureBase64))
        sb.append('}')
        return sb.toString()
    }

    /**
     * Decode [json] into a [RemoteControlEnvelope], or `null` if [json] is malformed in
     * any way (non-object, duplicate keys, unknown keys, wrong types, bad escapes,
     * trailing garbage, missing required fields, ...).
     *
     * `targetNumber` is optional: absent -> `null`.
     */
    fun decode(json: String): RemoteControlEnvelope? {
        val parser = Parser(json)
        return parser.parseEnvelope()
    }

    /**
     * Encode a remote-control response in the PR #502 `wireResponse` shape
     * (docs/remote-api/api-schema.json, test 1 of the conformance matrix):
     * `{"v":1,"requestId":<str|null>,"result":<raw json>}` on success, or
     * `{"v":1,"requestId":<str|null>,"error":{"code":...,"message":...,
     * "retryable":<bool, only when non-null>}}` on failure. `errorCode`
     * must be one of the schema `errorBody` enum values (the pipeline
     * maps guard outcomes and sanitizes handler codes). `requestId` is
     * null only when the request itself was unparseable. `resultJson`
     * (only when `ok`) is embedded verbatim.
     */
    fun encodeResponse(
        id: String?,
        ok: Boolean,
        resultJson: String?,
        errorCode: String?,
        errorMessage: String?,
        retryable: Boolean? = null,
    ): String {
        val sb = StringBuilder()
        sb.append('{')
        sb.append("\"v\":1")
        sb.append(",\"requestId\":").append(id?.let { escapeJsonString(it) } ?: "null")
        if (ok) {
            sb.append(",\"result\":").append(resultJson ?: "null")
        } else {
            sb.append(",\"error\":{")
            sb.append("\"code\":").append(errorCode?.let { escapeJsonString(it) } ?: "null")
            sb.append(",\"message\":").append(errorMessage?.let { escapeJsonString(it) } ?: "null")
            if (retryable != null) {
                sb.append(",\"retryable\":").append(retryable)
            }
            sb.append('}')
        }
        sb.append('}')
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // RFC 8259 string escaping (private copy of SeenScreenJsonModel style).
    // ------------------------------------------------------------------
    private fun escapeJsonString(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (c in value) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> {
                    out.append("\\u00")
                    out.append(JSON_HEX_DIGITS[(c.code shr 4) and 0xF])
                    out.append(JSON_HEX_DIGITS[c.code and 0xF])
                }
                else -> out.append(c)
            }
        }
        out.append('"')
        return out.toString()
    }

    private val JSON_HEX_DIGITS = "0123456789abcdef"

    // ------------------------------------------------------------------
    // Strict fail-closed parser.
    // ------------------------------------------------------------------
    private class Parser(private val s: String) {
        private var pos = 0

        fun parseEnvelope(): RemoteControlEnvelope? {
            skipWhitespace()
            if (!consume('{')) return null
            skipWhitespace()
            if (consume('}')) {
                // Empty object: missing required fields.
                return null
            }
            val seenKeys = mutableSetOf<String>()

            var v: Int? = null
            var requestId: String? = null
            var timestampMs: Long? = null
            var nonce: String? = null
            var keyId: String? = null
            var action: String? = null
            var targetNumber: String? = null
            var payloadCanonicalJson: String? = null
            var signatureBase64: String? = null

            while (true) {
                skipWhitespace()
                val key = parseString() ?: return null
                skipWhitespace()
                if (!consume(':')) return null
                skipWhitespace()

                if (!seenKeys.add(key)) return null // duplicate key

                when (key) {
                    "v" -> v = parseVersion() ?: return null
                    "requestId" -> requestId = parseString() ?: return null
                    "timestampMs" -> timestampMs = parseIntegerLong() ?: return null
                    "nonce" -> nonce = parseString() ?: return null
                    "keyId" -> keyId = parseString() ?: return null
                    "action" -> action = parseString() ?: return null
                    "targetNumber" -> {
                        val nullable = parseNullableString()
                        if (nullable === NULLABLE_STRING_FAILURE) return null // malformed value
                        targetNumber = nullable as? String // null (JSON null) or the string
                    }
                    "payloadCanonicalJson" -> payloadCanonicalJson = parseString() ?: return null
                    "signatureBase64" -> signatureBase64 = parseString() ?: return null
                    else -> return null // unknown key: reject (fail-closed)
                }

                skipWhitespace()
                if (consume('}')) break
                if (!consume(',')) return null
            }

            // All required fields must be present.
            if (v == null || requestId == null || timestampMs == null || nonce == null ||
                keyId == null || action == null || payloadCanonicalJson == null || signatureBase64 == null) {
                return null
            }
            if (v != VERSION) return null

            skipWhitespace()
            if (pos != s.length) return null // trailing garbage

            return RemoteControlEnvelope(
                requestId = requestId,
                timestampMs = timestampMs,
                nonce = nonce,
                keyId = keyId,
                action = action,
                targetNumber = targetNumber,
                payloadCanonicalJson = payloadCanonicalJson,
                signatureBase64 = signatureBase64,
            )
        }

        private fun skipWhitespace() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }

        private fun consume(c: Char): Boolean {
            return if (pos < s.length && s[pos] == c) { pos++; true } else false
        }

        /** Parse a JSON string value, unescaping escapes. Returns null on any invalid input. */
        private fun parseString(): String? {
            if (!consume('"')) return null
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) return null // unterminated string
                val c = s[pos]
                pos++
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (pos >= s.length) return null
                        val esc = s[pos]
                        pos++
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val cp = parseUnicodeEscape() ?: return null
                                sb.appendCodePoint(cp)
                            }
                            else -> return null // invalid escape
                        }
                    }
                    else -> {
                        if (c.code <= 0x1F) return null // unescaped control char
                        sb.append(c)
                    }
                }
            }
        }

        /** Parse a JSON string or the literal `null`.
         * Returns `null` for JSON null (targetNumber absent), a `String` for a
         * valid string value, or [NULLABLE_STRING_FAILURE] on malformed input so
         * the caller can distinguish JSON null from a decoding failure.
         */
        private fun parseNullableString(): Any? {
            skipWhitespace()
            if (consumeLiteral("null")) return null
            return parseString() ?: NULLABLE_STRING_FAILURE
        }

        /** Sentinel returned by [parseNullableString] on malformed input. */
        private object NULLABLE_STRING_FAILURE

        /** Parse an integer decimal (no fraction/exponent). Returns null on invalid.
         * Leading zeros are rejected ("01", "0733..."), except the plain "0" and "-0".
         */
        private fun parseIntegerLong(): Long? {
            skipWhitespace()
            val start = pos
            val negative = if (pos < s.length && s[pos] == '-') { pos++; true } else false
            var hasDigit = false
            while (pos < s.length && s[pos].isDigit()) {
                pos++
                hasDigit = true
            }
            if (!hasDigit) return null
            // Reject leading zeros: "01", "0733", "-01" invalid; "0" and "-0" allowed.
            val digitStart = if (negative) start + 1 else start
            val digits = s.substring(digitStart, pos)
            if (digits.length > 1 && digits[0] == '0') return null
            // Reject fraction / exponent.
            if (pos < s.length && (s[pos] == '.' || s[pos] == 'e' || s[pos] == 'E')) return null
            return s.substring(start, pos).toLongOrNull()
        }

        /** Parse the `v` field: must be the integer 1. */
        private fun parseVersion(): Int? {
            val v = parseIntegerLong() ?: return null
            return if (v == VERSION.toLong()) v.toInt() else null
        }

        private fun consumeLiteral(lit: String): Boolean {
            if (pos + lit.length > s.length) return false
            if (s.substring(pos, pos + lit.length) == lit) {
                pos += lit.length
                return true
            }
            return false
        }

        /**
         * Parse a `\uXXXX` escape (caller positioned after the `u`). Returns the code point,
         * handling surrogate pairs. Returns null on malformed/lone surrogates.
         */
        private fun parseUnicodeEscape(): Int? {
            if (pos + 4 > s.length) return null
            val hex = s.substring(pos, pos + 4)
            pos += 4
            val code = try {
                Integer.parseInt(hex, 16)
            } catch (_: NumberFormatException) {
                return null
            }
            return when {
                code in 0xD800..0xDBFF -> {
                    // High surrogate: must be followed by a low surrogate.
                    if (pos + 6 <= s.length && s[pos] == '\\' && s[pos + 1] == 'u') {
                        val lowHex = s.substring(pos + 2, pos + 6)
                        val lowCode = try {
                            Integer.parseInt(lowHex, 16)
                        } catch (_: NumberFormatException) {
                            return null
                        }
                        pos += 6
                        if (lowCode in 0xDC00..0xDFFF) {
                            0x10000 + (code - 0xD800) * 0x400 + (lowCode - 0xDC00)
                        } else {
                            null // low surrogate expected but not found
                        }
                    } else {
                        null // lone high surrogate
                    }
                }
                code in 0xDC00..0xDFFF -> null // lone low surrogate
                else -> code
            }
        }
    }
}
