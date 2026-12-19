package org.evensteven.phone.remote

import java.io.File
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * #489 W4 pairing store: Ed25519 public keys authorized to drive this device.
 *
 * Canonical file (aligned with W1/rc-transport, board 21:42Z):
 *   filesDir/remote-control/authorized_keys.json
 *   {"keys":[{"keyId":"laptop-1","label":"Steve laptop",
 *             "publicKeyBase64Url":"<base64url X.509 DER or raw 32B>"}]}
 *
 * Fallback: if the .json file is absent, `authorized_keys.txt` lines of
 * `<keyId> [label] <base64url>` are read. Fail-closed: duplicate keyId or
 * any malformed entry rejects the WHOLE file (empty allowlist).
 *
 * Provisioning (debug/lab, via adb run-as) writes the JSON file atomically
 * (tmp + rename). Keys are public material only; private keys never touch
 * the device. Key bytes are never logged.
 *
 * The parser is a tiny strict JSON scanner for exactly this schema
 * (objects/arrays/strings only), keeping the store dependency-free and
 * JVM-unit-testable without org.json stubs.
 */
class RemoteControlKeyStore(
    private val jsonFile: File,
    private val txtFile: File? = null,
) {
    data class AuthorizedKey(val keyId: String, val label: String)

    /** Pairs each keyId with X.509 DER bytes, ready for Ed25519SignatureVerifier. */
    fun loadVerifierKeys(): Map<String, ByteArray> = readEntries().keysById

    fun listKeys(): List<AuthorizedKey> = readEntries().list

    private data class Entries(
        val keysById: Map<String, ByteArray>,
        val list: List<AuthorizedKey>,
    )

    private fun readEntries(): Entries {
        val content: String = when {
            jsonFile.isFile -> jsonFile.readText()
            txtFile != null && txtFile.isFile -> txtFile.readText()
            else -> return Entries(emptyMap(), emptyList())
        }
        val parsed = runCatching {
            if (content.trimStart().startsWith("{")) {
                parseJsonKeys(content)
            } else {
                parseLinesKeys(content)
            }
        }.getOrNull() ?: return Entries(emptyMap(), emptyList())
        return Entries(
            keysById = parsed.mapValues { it.value.der },
            list = parsed.values.map { AuthorizedKey(it.keyId, it.label) },
        )
    }

    private data class ParsedKey(val keyId: String, val label: String, val der: ByteArray)

    private fun parseLinesKeys(content: String): Map<String, ParsedKey>? {
        val out = LinkedHashMap<String, ParsedKey>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size !in 2..3) return null
            val keyId = parts[0]
            if (keyId.isEmpty() || out.containsKey(keyId)) return null
            val der = decodePublicKey(parts.last()) ?: return null
            out[keyId] = ParsedKey(
                keyId = keyId,
                label = if (parts.size == 3) parts[1] else "",
                der = der
            )
        }
        return out
    }

    private fun parseJsonKeys(content: String): Map<String, ParsedKey>? {
        val scanner = JsonScanner(content)
        val root = scanner.parseValue() as? Map<*, *> ?: return null
        if (!scanner.atEnd()) return null // trailing garbage: fail closed
        val keys = root["keys"] as? List<*> ?: return null
        val out = LinkedHashMap<String, ParsedKey>()
        for (entry in keys) {
            val obj = entry as? Map<*, *> ?: return null
            val keyId = obj["keyId"] as? String ?: return null
            val label = obj["label"] as? String ?: ""
            val b64 = obj["publicKeyBase64Url"] as? String ?: return null
            if (keyId.isEmpty() || out.containsKey(keyId)) return null
            val der = decodePublicKey(b64) ?: return null
            out[keyId] = ParsedKey(keyId, label, der)
        }
        return out
    }

    /** Minimal strict JSON scanner: objects, arrays, strings, literals. */
    private class JsonScanner(private val s: String) {
        private var i = 0

        fun parseValue(): Any? {
            skipWs()
            return when (peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> parseNumber()
            }
        }

        fun atEnd(): Boolean {
            skipWs()
            return i >= s.length
        }

        private fun peek(): Char = if (i < s.length) s[i] else '\u0000'

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun expect(c: Char): Boolean {
            skipWs()
            if (i < s.length && s[i] == c) {
                i++
                return true
            }
            return false
        }

        private fun literal(word: String, value: Any?): Any? {
            if (!s.regionMatches(i, word, 0, word.length)) throw IllegalArgumentException("bad literal")
            i += word.length
            return value
        }

        private fun parseNumber(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            if (i == start) throw IllegalArgumentException("bad value")
            return s.substring(start, i).toDouble()
        }

        private fun parseObject(): Map<String, Any?> {
            if (!expect('{')) throw IllegalArgumentException("expected {")
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (expect('}')) return out
            while (true) {
                skipWs()
                val key = parseString()
                if (!expect(':')) throw IllegalArgumentException("expected :")
                out[key] = parseValue()
                skipWs()
                if (expect('}')) return out
                if (!expect(',')) throw IllegalArgumentException("expected , in object")
            }
        }

        private fun parseArray(): List<Any?> {
            if (!expect('[')) throw IllegalArgumentException("expected [")
            val out = ArrayList<Any?>()
            skipWs()
            if (expect(']')) return out
            while (true) {
                out.add(parseValue())
                skipWs()
                if (expect(']')) return out
                if (!expect(',')) throw IllegalArgumentException("expected , in array")
            }
        }

        private fun parseString(): String {
            skipWs()
            if (peek() != '"') throw IllegalArgumentException("expected string")
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("bad escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("bad unicode escape")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("unknown escape")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }
    }

    companion object {
        const val DIR_NAME = "remote-control"
        const val JSON_FILE_NAME = "authorized_keys.json"
        const val TXT_FILE_NAME = "authorized_keys.txt"

        // X.509 SubjectPublicKeyInfo prefix for Ed25519 (RFC 8410).
        private val ED25519_DER_PREFIX = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00,
        )

        /** Decodes base64url X.509 DER (44B) or raw Ed25519 (32B); null when invalid. */
        fun decodePublicKey(base64url: String): ByteArray? {
            // Re-pad: some decoders (and CLI emitters) produce unpadded
            // base64url; padding to a multiple of 4 is accepted everywhere.
            val padded = base64url.trim() +
                "=".repeat((4 - base64url.trim().length % 4) % 4)
            val decoded = try {
                Base64.getUrlDecoder().decode(padded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val der = when (decoded.size) {
                32 -> ED25519_DER_PREFIX + decoded
                44 -> decoded
                else -> return null
            }
            return try {
                KeyFactory.getInstance("Ed25519")
                    .generatePublic(X509EncodedKeySpec(der))
                der
            } catch (_: java.security.NoSuchAlgorithmException) {
                structuralDerOrNull(der)
            } catch (_: java.security.spec.InvalidKeySpecException) {
                // In-app KeyFactory may resolve to AndroidKeyStore, which
                // refuses X509 import with InvalidKeySpecException
                // (observed on emulator-5580). Provider-absent fallback.
                structuralDerOrNull(der)
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Structural validation when no Ed25519 provider is usable
         * (x86_64 emulators): exact SPKI prefix required; the
         * pure-Kotlin verifier re-checks on-curve at verify time.
         */
        private fun structuralDerOrNull(der: ByteArray): ByteArray? =
            if (der.size == 44 &&
                der.copyOfRange(0, ED25519_DER_PREFIX.size)
                    .contentEquals(ED25519_DER_PREFIX)) der else null

        /** Internal parse entry for tests: JSON or lines content -> verifier map. */
        internal fun parseContentForTest(content: String): Map<String, ByteArray>? {
            val probe = RemoteControlKeyStore(
                File("/nonexistent/authorized_keys.json"),
                File("/nonexistent/authorized_keys.txt")
            )
            val parsed = if (content.trimStart().startsWith("{")) {
                probe.parseJsonKeys(content)
            } else {
                probe.parseLinesKeys(content)
            } ?: return null
            return parsed.mapValues { it.value.der }
        }
    }
}
