package org.evensteven.remotecontrol

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure-Kotlin Ed25519 fallback (x86_64 emulator Conscrypt has
 * no Ed25519 provider) against the same KAT vectors as
 * RemoteControlKatTest, through the forced-pure verifier path.
 */
class PureEd25519VerifierTest {

    private fun loadVectors(): JSONObject {
        val text = javaClass.getResourceAsStream("/remotecontrol/kat-vectors.json")
            ?.bufferedReader(Charsets.UTF_8)?.readText()
            ?: error("kat-vectors.json resource missing")
        return JSONObject(text)
    }

    @Test
    fun katVectorsVerifyThroughPureFallback() {
        val doc = loadVectors()
        val testKey = doc.getJSONObject("testKey")
        val keyId = testKey.getString("keyId")
        val x509 = Base64.getDecoder().decode(testKey.getString("publicKeyX509Base64"))
        val verifier = Ed25519SignatureVerifier(
            mapOf(keyId to x509),
            forcePureFallback = true
        )

        val vectors = doc.getJSONArray("vectors")
        assertEquals(4, vectors.length())
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val envelope = RemoteControlEnvelope(
                requestId = v.getString("requestId"),
                timestampMs = v.getLong("timestampMs"),
                nonce = v.getString("nonce"),
                keyId = v.getString("keyId"),
                action = v.getString("action"),
                targetNumber = if (v.isNull("targetNumber")) null
                else v.getString("targetNumber"),
                payloadCanonicalJson = v.getString("payloadCanonicalJson"),
                signatureBase64 = v.getString("signatureBase64"),
            )
            assertEquals(
                "vector ${v.getString("requestId")}",
                v.getBoolean("expectedValid"),
                verifier.verify(keyId, envelope.canonicalSigningPayload(),
                    v.getString("signatureBase64"))
            )
        }
    }

    @Test
    fun tamperedSignatureAndPayloadRejected() {
        val doc = loadVectors()
        val testKey = doc.getJSONObject("testKey")
        val keyId = testKey.getString("keyId")
        val x509 = Base64.getDecoder().decode(testKey.getString("publicKeyX509Base64"))
        val verifier = Ed25519SignatureVerifier(
            mapOf(keyId to x509),
            forcePureFallback = true
        )
        val v = doc.getJSONArray("vectors").getJSONObject(0)
        val payload = hexToBytes(v.getString("canonicalPayloadHex"))
        val sig = v.getString("signatureBase64")

        // Flipped signature byte.
        val badSig = Base64.getDecoder().decode(sig)
        badSig[10] = (badSig[10].toInt() xor 1).toByte()
        assertFalse(
            verifier.verify(keyId, payload, Base64.getEncoder().encodeToString(badSig))
        )
        // Flipped payload byte.
        val badPayload = payload.copyOf()
        badPayload[badPayload.size - 1] =
            (badPayload[badPayload.size - 1].toInt() xor 1).toByte()
        assertFalse(verifier.verify(keyId, badPayload, sig))
        // Unknown key / garbage signature encoding.
        assertFalse(verifier.verify("nope", payload, sig))
        assertFalse(verifier.verify(keyId, payload, "!!!not-base64!!!"))
        assertFalse(verifier.verify(keyId, payload, Base64.getEncoder().encodeToString(ByteArray(12))))
    }

    @Test
    fun rawKeyFormAcceptedAndWrongPrefixRejected() {
        val doc = loadVectors()
        val testKey = doc.getJSONObject("testKey")
        val keyId = testKey.getString("keyId")
        val x509 = Base64.getDecoder().decode(testKey.getString("publicKeyX509Base64"))
        val raw = x509.copyOfRange(12, 44)
        val v = doc.getJSONArray("vectors").getJSONObject(0)
        val payload = hexToBytes(v.getString("canonicalPayloadHex"))
        val sig = v.getString("signatureBase64")

        val rawVerifier = Ed25519SignatureVerifier(
            mapOf(keyId to raw),
            forcePureFallback = true
        )
        assertTrue(rawVerifier.verify(keyId, payload, sig))

        val badPrefix = x509.copyOf()
        badPrefix[0] = 0x31
        val badVerifier = Ed25519SignatureVerifier(
            mapOf(keyId to badPrefix),
            forcePureFallback = true
        )
        assertFalse(badVerifier.verify(keyId, payload, sig))
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[2 * i], 16) shl 4) + Character.digit(hex[2 * i + 1], 16)).toByte()
        }
}
