package org.evensteven.phone.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
