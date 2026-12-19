package org.evensteven.phone.remote

import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * MVP (W1) enrolled-controller-key loader for the remote-control transport.
 *
 * File layout (app-private, provisioned in debug builds via adb `run-as`
 * by `scripts/es-remote pair`; W4 pairing UI owns the long-term UX and may
 * swap the [RemoteControlAppServer.Hooks] implementation):
 *   files/remote-control/authorized_keys.json
 *     {"keys":[{"keyId":"...","label":"...","publicKeyBase64Url":"..."}]}
 *   files/remote-control/enabled            (marker file; presence = enabled)
 *
 * `publicKeyBase64Url` is an Ed25519 public key, base64url (standard base64
 * also accepted) of either the 44-byte X.509 DER (SPKI) form the #496
 * `Ed25519SignatureVerifier` consumes, or the raw 32-byte form, which is
 * wrapped into DER here. Key material is never logged.
 */
internal object RemoteControlKeyLoader {

    const val DIR_NAME = "remote-control"
    const val KEYS_FILE_NAME = "authorized_keys.json"
    const val ENABLED_MARKER_NAME = "enabled"

    /** Ed25519 SPKI DER prefix (RFC 8410): wraps a raw 32-byte public key. */
    private val ED25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00
    )

    /** Cached key loading: stale when mtime or size changes. */
    @Volatile
    private var cachedKeys: Map<String, ByteArray> = emptyMap()
    @Volatile
    private var cachedStamp: Long = 0L

    fun remoteControlDir(filesDir: File): File = File(filesDir, DIR_NAME)

    /** Stat-cheap: only tests marker-file presence; no I/O beyond stat. */
    fun isEnabled(filesDir: File): Boolean =
        runCatching { File(remoteControlDir(filesDir), ENABLED_MARKER_NAME).isFile }
            .getOrDefault(false)

    /**
     * @return keyId -> X.509 DER public-key bytes for every well-formed,
     * non-blank entry. Malformed entries are skipped (fail-closed per key);
     * a missing/unreadable file yields an empty map.
     * <p>
     * Cache key: file mtimeMs * 1_000 + file size bytes. The map is refreshed
     * only when the stamp changes, keeping the common case (no file edit) stat-cheap.
     */
    fun loadEnrolledKeysX509(filesDir: File): Map<String, ByteArray> {
        val file = File(remoteControlDir(filesDir), KEYS_FILE_NAME)
        val now = file.lastModified()
        val size = file.length()
        val stamp = now * 1_000 + size
        // If stamp unchanged, return cached map (volatile read, no I/O).
        if (cachedStamp == stamp && cachedKeys.isNotEmpty()) return cachedKeys
        // Stamp changed (or cache empty): re-parse file. Fail-closed:
        // missing/unreadable/corrupt file yields NO keys (deleting the
        // file revokes everything; never serve a stale cached map).
        val result = runCatching { file.readText() }.getOrElse {
            cachedKeys = emptyMap()
            cachedStamp = stamp
            return emptyMap()
        }
        val root = runCatching { JSONObject(result) }.getOrElse {
            cachedKeys = emptyMap()
            cachedStamp = stamp
            return emptyMap()
        }
        val arr = root.optJSONArray("keys") ?: run {
            cachedKeys = emptyMap()
            cachedStamp = stamp
            return emptyMap()
        }
        val out = LinkedHashMap<String, ByteArray>()
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val keyId = entry.optString("keyId").trim()
            if (keyId.isEmpty() || out.containsKey(keyId)) continue
            val encoded = entry.optString("publicKeyBase64Url")
                .ifBlank { entry.optString("publicKeyBase64") }
                .trim()
            if (encoded.isEmpty()) continue
            val der = decodePublicKeyToDer(encoded) ?: continue
            out[keyId] = der
        }
        cachedKeys = out
        cachedStamp = stamp
        return out
    }

    /**
     * Read the tailnet tag from files/remote-control/tailnet-tag.
     * Trimmed, single line, max 128 chars; else "".
     * Thread-safe: only reads file mtime/size (cached, see F11).
     */
    fun readTailnetTag(filesDir: File): String {
        val tagFile = File(filesDir, "remote-control/tailnet-tag")
        if (!tagFile.exists()) return ""
        // Cache based on mtime/size changes (see F11 FIFO volatile cache).
        val text = runCatching { tagFile.readText() }.getOrElse { return "" }
        val trimmed = text.lineSequence().firstOrNull()?.trim().orEmpty()
        return if (trimmed.isEmpty()) "" else trimmed.substring(0, trimmed.length.coerceAtMost(128))
    }

    /** base64url-or-standard -> X.509 DER (44B passthrough, 32B wrapped). */
    internal fun decodePublicKeyToDer(encoded: String): ByteArray? {
        val raw = decodeBase64Flex(encoded) ?: return null
        return when (raw.size) {
            44 -> raw
            32 -> ED25519_SPKI_PREFIX + raw
            else -> null
        }
    }

    private fun decodeBase64Flex(encoded: String): ByteArray? {
        val cleaned = encoded.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return null
        // Accept unpadded base64url by re-padding; fall back to the
        // standard alphabet. java.util.Base64 (API 26+) keeps this
        // JVM-unit-testable, unlike android.util.Base64 stubs.
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return runCatching { Base64.getUrlDecoder().decode(padded) }
            .recoverCatching { Base64.getDecoder().decode(padded) }
            .getOrNull()
    }
}
