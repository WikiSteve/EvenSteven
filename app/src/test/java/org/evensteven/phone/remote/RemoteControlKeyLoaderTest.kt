package org.evensteven.phone.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class RemoteControlKeyLoaderTest {

    private val raw32 = ByteArray(32) { it.toByte() }
    private val derPrefix = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00
    )

    @Test
    fun raw32Base64UrlUnpaddedWrapsToDer() {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw32)
        val der = RemoteControlKeyLoader.decodePublicKeyToDer(encoded)
        assertArrayEquals(derPrefix + raw32, der)
    }

    @Test
    fun der44PassesThroughUnchanged() {
        val der44 = derPrefix + raw32
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(der44)
        assertArrayEquals(der44, RemoteControlKeyLoader.decodePublicKeyToDer(encoded))
    }

    @Test
    fun standardBase64WithPaddingAccepted() {
        val encoded = Base64.getEncoder().encodeToString(raw32)
        assertArrayEquals(derPrefix + raw32, RemoteControlKeyLoader.decodePublicKeyToDer(encoded))
    }

    @Test
    fun wrongLengthsAndGarbageRejected() {
        assertNull(RemoteControlKeyLoader.decodePublicKeyToDer(""))
        assertNull(RemoteControlKeyLoader.decodePublicKeyToDer("   "))
        assertNull(RemoteControlKeyLoader.decodePublicKeyToDer("!!!not-base64!!!"))
        assertNull(
            RemoteControlKeyLoader.decodePublicKeyToDer(
                Base64.getEncoder().encodeToString(ByteArray(16))
            )
        )
        assertNull(
            RemoteControlKeyLoader.decodePublicKeyToDer(
                Base64.getEncoder().encodeToString(ByteArray(64))
            )
        )
    }

    @Test
    fun enabledMarkerReflectsFilePresence() {
        val filesDir = Files.createTempDirectory("es-remote-keys").toFile()
        try {
            assertFalse(RemoteControlKeyLoader.isEnabled(filesDir))
            val dir = File(filesDir, RemoteControlKeyLoader.DIR_NAME)
            assertTrue(dir.mkdirs())
            assertTrue(File(dir, RemoteControlKeyLoader.ENABLED_MARKER_NAME).createNewFile())
            assertTrue(RemoteControlKeyLoader.isEnabled(filesDir))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun loaderConstantsMatchPairingLayout() {
        assertEquals("remote-control", RemoteControlKeyLoader.DIR_NAME)
        assertEquals("authorized_keys.json", RemoteControlKeyLoader.KEYS_FILE_NAME)
        assertEquals("enabled", RemoteControlKeyLoader.ENABLED_MARKER_NAME)
    }

    // -- D3: cache must be keyed by content hash, not mtime/size ------------------

    @Test
    fun loadEnrolledKeysX509_missingFileYieldsEmptyMap() {
        val filesDir = Files.createTempDirectory("es-rc-loader-missing").toFile()
        try {
            assertTrue(RemoteControlKeyLoader.loadEnrolledKeysX509(filesDir).isEmpty())
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun loadEnrolledKeysX509_cacheKeyedByContentNotTimestamp() {
        val filesDir = Files.createTempDirectory("es-rc-loader-cache").toFile()
        try {
            val dir = File(filesDir, RemoteControlKeyLoader.DIR_NAME)
            assertTrue(dir.mkdirs())
            val keysFile = File(dir, RemoteControlKeyLoader.KEYS_FILE_NAME)

            val keyA32 = ByteArray(32) { 0xAA.toByte() }
            val keyB32 = ByteArray(32) { 0xBB.toByte() }
            val derA = RemoteControlKeyLoader.decodePublicKeyToDer(
                Base64.getUrlEncoder().withoutPadding().encodeToString(keyA32))
            val derB = RemoteControlKeyLoader.decodePublicKeyToDer(
                Base64.getUrlEncoder().withoutPadding().encodeToString(keyB32))
            assertNotNull(derA)
            assertNotNull(derB)
            val derABytes = derA!!
            val derBBytes = derB!!
            // Same-length encodings so a timestamp-preserving rewrite keeps mtime+size identical.
            assertEquals(derABytes.size, derBBytes.size)

            fun writeKey(keyId: String, der: ByteArray) {
                val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(der)
                keysFile.writeText("{\"keys\":[{\"keyId\":\"$keyId\",\"publicKeyBase64Url\":\"$b64\"}]}")
            }

            writeKey("key-a", derABytes)
            val mtime = keysFile.lastModified()
            val size = keysFile.length()

            val first = RemoteControlKeyLoader.loadEnrolledKeysX509(filesDir)
            assertEquals(1, first.size)
            assertArrayEquals(derABytes, first["key-a"])

            // Timestamp-preserving rewrite: revoked key-a, new key-b, same mtime and size.
            // The old mtime*1000+size stamp would be unchanged and wrongly serve key-a.
            writeKey("key-b", derBBytes)
            keysFile.setLastModified(mtime)
            assertEquals(size, keysFile.length())

            val second = RemoteControlKeyLoader.loadEnrolledKeysX509(filesDir)
            assertEquals(1, second.size)
            assertFalse("revoked key must not be served after rewrite", second.containsKey("key-a"))
            assertArrayEquals(derBBytes, second["key-b"])
        } finally {
            filesDir.deleteRecursively()
        }
    }
}
