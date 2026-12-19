package org.evensteven.phone.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.interfaces.EdECPublicKey
import java.util.Base64

class RemoteControlKeyStoreTest {

    private fun ed25519KeyPair(): Pair<ByteArray, ByteArray> {
        val gen = KeyPairGenerator.getInstance("Ed25519")
        val pair = gen.generateKeyPair()
        val der = pair.public.encoded
        val raw = (pair.public as EdECPublicKey).point.let { pt ->
            // X9.62 uncompressed point is 0x04 || X(32) little-endian reversed on wire;
            // the DER suffix is the canonical raw32 the prefix wraps, so slice it directly.
            der.takeLast(32).toByteArray()
        }
        return der to raw
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    @Test
    fun decodesDerAndRawKeysToSameDer() {
        val (der, raw) = ed25519KeyPair()

        assertEquals(44, der.size)
        assertTrue(RemoteControlKeyStore.decodePublicKey(b64url(der))!!.contentEquals(der))
        assertTrue(RemoteControlKeyStore.decodePublicKey(b64url(raw))!!.contentEquals(der))
    }

    @Test
    fun rejectsGarbageAndWrongSizes() {
        assertNull(RemoteControlKeyStore.decodePublicKey("not-base64!!"))
        assertNull(RemoteControlKeyStore.decodePublicKey(b64url(byteArrayOf(1, 2, 3))))
        assertNull(RemoteControlKeyStore.decodePublicKey(""))
    }

    @Test
    fun jsonFileParsingMatchesVerifierSchema() {
        val (derA, _) = ed25519KeyPair()
        val (derB, rawB) = ed25519KeyPair()
        val dir = Files.createTempDirectory("rc-keys").toFile()
        val file = File(dir, "authorized_keys.json")
        file.writeText(
            """{"keys":[{"keyId":"laptop-1","label":"Steve laptop","publicKeyBase64Url":"${b64url(derA)}"},""" +
                """{"keyId":"phone-2","label":"Lab phone","publicKeyBase64Url":"${b64url(rawB)}"}]}"""
        )

        val store = RemoteControlKeyStore(file)
        val keys = store.loadVerifierKeys()

        assertEquals(setOf("laptop-1", "phone-2"), keys.keys)
        assertTrue(keys.getValue("laptop-1").contentEquals(derA))
        assertTrue(keys.getValue("phone-2").contentEquals(derB))
        assertEquals("Steve laptop", store.listKeys().first { it.keyId == "laptop-1" }.label)
    }

    @Test
    fun linesFallbackAndFailClosedRules() {
        val (derA, _) = ed25519KeyPair()
        val (derB, _) = ed25519KeyPair()
        val dir = Files.createTempDirectory("rc-keys").toFile()
        val file = File(dir, "authorized_keys.txt")

        file.writeText("# comment\nlaptop-1\tlaptop\t${b64url(derA)}\nphone-2 ${b64url(derB)}\n")
        assertEquals(setOf("laptop-1", "phone-2"), RemoteControlKeyStore(file).loadVerifierKeys().keys)

        // Duplicate keyId -> whole file rejected.
        file.writeText("dup ${b64url(derA)}\ndup ${b64url(derB)}\n")
        assertTrue(RemoteControlKeyStore(file).loadVerifierKeys().isEmpty())

        // Malformed line -> whole file rejected.
        file.writeText("ok ${b64url(derA)}\nbroken\n")
        assertTrue(RemoteControlKeyStore(file).loadVerifierKeys().isEmpty())

        // Malformed JSON -> empty, never throws.
        val json = File(dir, "authorized_keys.json")
        json.writeText("{not json")
        assertTrue(RemoteControlKeyStore(json).loadVerifierKeys().isEmpty())

        // Valid JSON + trailing garbage -> empty (fail closed).
        json.writeText("""{"keys":[]} trailing""")
        assertTrue(RemoteControlKeyStore(json).loadVerifierKeys().isEmpty())
    }

    @Test
    fun missingFileYieldsNoKeys() {
        val store = RemoteControlKeyStore(File("/nonexistent/authorized_keys.txt"))
        assertTrue(store.loadVerifierKeys().isEmpty())
        assertTrue(store.listKeys().isEmpty())
    }
}
