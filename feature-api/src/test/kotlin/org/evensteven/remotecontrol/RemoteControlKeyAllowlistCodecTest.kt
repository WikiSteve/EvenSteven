package org.evensteven.remotecontrol

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [RemoteControlKeyAllowlistCodec] (issue #489 Slice B).
 *
 * Covers: round-trip encode/decode (incl. delimiter/newline-bearing labels),
 * off-by-default, fail-closed decode (null/empty/corrupt/truncated/wrong-version),
 * strict enrollment validation (keyId regex, raw/SPKI key length), duplicate
 * keyId rejection, revoke + disabled lookup semantics, and toString() redaction.
 */
class RemoteControlKeyAllowlistCodecTest {

    private val spkiPrefix = "302a300506032b6570032100".chunked(2)
        .map { it.toInt(16).toByte() }
        .toByteArray()

    private fun rawKeyBase64(seed: Int = 0): String =
        Base64.getEncoder().encodeToString(ByteArray(32) { (it + seed).toByte() })

    private fun spkiKeyBase64(seed: Int = 0): String {
        val der = ByteArray(44)
        spkiPrefix.copyInto(der, 0)
        for (i in 0 until 32) der[12 + i] = (i + seed).toByte()
        return Base64.getEncoder().encodeToString(der)
    }

    private fun rawKey(suffix: Int = 0, revoked: Boolean = false) = EnrolledControllerKey(
        keyId = "alice-$suffix",
        publicKeyBase64 = rawKeyBase64(seed = suffix),
        label = "Alice phone",
        enrolledAtMs = 1_700_000_000_000L + suffix,
        revoked = revoked,
    )

    private fun spkiKey(suffix: Int = 0, revoked: Boolean = false) = EnrolledControllerKey(
        keyId = "bob-$suffix",
        publicKeyBase64 = spkiKeyBase64(seed = suffix),
        label = "Bob phone",
        enrolledAtMs = 1_700_000_001_000L + suffix,
        revoked = revoked,
    )

    // --- Round-trip -------------------------------------------------------

    @Test
    fun roundTripPreservesAllowlist() {
        val original = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey(), spkiKey()),
        )

        val decoded = RemoteControlKeyAllowlistCodec.decode(
            RemoteControlKeyAllowlistCodec.encode(original))

        assertEquals(original, decoded)
        // Encoding the decoded allowlist must reproduce the exact same string.
        assertEquals(RemoteControlKeyAllowlistCodec.encode(original),
            RemoteControlKeyAllowlistCodec.encode(decoded))
    }

    @Test
    fun roundTripSurvivesDelimitersNewlinesAndUnicode() {
        val trickyLabel = "a b\nRCKA1 1 0 0\nembedded|pipe %\n\"quotes\" ünïcodé ✓"
        val key = EnrolledControllerKey(
            keyId = "tricky",
            publicKeyBase64 = rawKeyBase64(),
            label = trickyLabel,
            enrolledAtMs = 42L,
        )
        val original = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(key),
        )

        val decoded = RemoteControlKeyAllowlistCodec.decode(
            RemoteControlKeyAllowlistCodec.encode(original))

        assertEquals(original, decoded)
        assertEquals(trickyLabel, decoded.keys.single().label)
    }

    @Test
    fun roundTripPreservesDisabledAllowlist() {
        val original = RemoteControlKeyAllowlist(
            enabled = false,
            keys = listOf(rawKey(), spkiKey(1)),
        )

        val decoded = RemoteControlKeyAllowlistCodec.decode(
            RemoteControlKeyAllowlistCodec.encode(original))

        assertEquals(original, decoded)
        assertFalse(decoded.enabled)
    }

    @Test
    fun roundTripEmptyAllowlist() {
        val original = RemoteControlKeyAllowlist()
        assertEquals(original, RemoteControlKeyAllowlistCodec.decode(
            RemoteControlKeyAllowlistCodec.encode(original)))
    }

    @Test
    fun encodeIsDeterministicAcrossInsertionOrder() {
        val first = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(spkiKey(1), rawKey(2), rawKey(0)),
        )
        val second = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey(0), rawKey(2), spkiKey(1)),
        )

        assertEquals(RemoteControlKeyAllowlistCodec.encode(first),
            RemoteControlKeyAllowlistCodec.encode(second))
        assertEquals(first, second)
    }

    // --- Off by default ----------------------------------------------------

    @Test
    fun offByDefault() {
        val allowlist = RemoteControlKeyAllowlist()

        assertFalse(allowlist.enabled)
        assertEquals(emptyList<EnrolledControllerKey>(), allowlist.keys)
        assertNull(allowlist.findActiveKey("alice-0"))
    }

    @Test
    fun offByDefaultWhenConstructedWithExplicitDefaults() {
        val allowlist = RemoteControlKeyAllowlist(enabled = false, keys = emptyList())

        assertFalse(allowlist.enabled)
        assertTrue(allowlist.keys.isEmpty())
    }

    // --- Fail-closed decode ------------------------------------------------

    @Test
    fun decodeNullFailsClosed() {
        assertEquals(RemoteControlKeyAllowlist(),
            RemoteControlKeyAllowlistCodec.decode(null))
    }

    @Test
    fun decodeBlankFailsClosed() {
        for (input in listOf("", " ", "   \n  ", "\n\n")) {
            assertEquals("expected fail-closed for: '$input'",
                RemoteControlKeyAllowlist(), RemoteControlKeyAllowlistCodec.decode(input))
        }
    }

    @Test
    fun decodeCorruptFailsClosed() {
        val corrupt = listOf(
            "hello world",
            "RCKA2\n1\n0", // wrong version
            "RCKA1", // truncated to header only
            "RCKA1\nx\n0", // bad enabled flag
            "RCKA1\n2\n0", // enabled flag out of range? 2 is invalid
            "RCKA1\n1\nnot-a-number", // bad count
            "RCKA1\n1\n-1", // negative count
            "RCKA1\n1\n2", // key line count mismatch (says 2, has 1)
            "RCKA1\n1\n1\nalice !!!notbase64!!! !!!notbase64!!! 1 0", // bad label/pub key
            "RCKA1\n1\n1\nalice YQ== ${rawKeyBase64()} not-a-long 0", // bad timestamp
            "RCKA1\n1\n1\nalice YQ== ${rawKeyBase64()} 1 2", // bad revoked flag
            "RCKA1\n1\n1\nalice YQ== ${rawKeyBase64()} 1 0 extra-field", // too many fields
            "RCKA1\n1\n1\nalice YQ== ${rawKeyBase64()} 1 0 extra-field\nextra line", // trailing data
            "RCKA1\n1\n1\nalice YQ== ${rawKeyBase64()} 1 0\nextra",
        )
        for (input in corrupt) {
            assertEquals("expected fail-closed for: '$input'",
                RemoteControlKeyAllowlist(), RemoteControlKeyAllowlistCodec.decode(input))
        }
    }

    @Test
    fun decodeTruncatedFailsClosed() {
        val valid = RemoteControlKeyAllowlistCodec.encode(RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey(), spkiKey()),
        ))
        for (cut in 1 until valid.length - 1) {
            val input = valid.substring(0, cut)
            assertEquals("expected fail-closed at cut=$cut",
                RemoteControlKeyAllowlist(), RemoteControlKeyAllowlistCodec.decode(input))
        }
    }

    @Test
    fun decodeWrongVersionFailsClosed() {
        val valid = RemoteControlKeyAllowlistCodec.encode(RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey()),
        ))
        for (header in listOf("RCKA2", "RCKA0", "ESMS1", "RCKA1 ", "rcka1", "RCKA1\n")) {
            val input = header + "\n" + valid.substringAfter("\n")
            assertEquals("expected fail-closed for header '$header'",
                RemoteControlKeyAllowlist(), RemoteControlKeyAllowlistCodec.decode(input))
        }
    }

    @Test
    fun decodeWithCarrierReturnFailsClosed() {
        val valid = RemoteControlKeyAllowlistCodec.encode(RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey()),
        ))
        assertEquals(RemoteControlKeyAllowlist(),
            RemoteControlKeyAllowlistCodec.decode(valid.replace("\n", "\r\n")))
    }

    @Test
    fun decodeRejectsDuplicatedKeyLines() {
        val pub = rawKeyBase64(seed = 3)
        val raw = "RCKA1\n1\n2\n" +
            "alice YQ== $pub 1 0\n" +
            "alice YQ== $pub 2 0"

        assertEquals(RemoteControlKeyAllowlist(),
            RemoteControlKeyAllowlistCodec.decode(raw))
    }

    @Test
    fun decodeRejectsInjectedExtraKey() {
        val pub = rawKeyBase64()
        val raw = "RCKA1\n1\n1\nalice YQ== $pub 1 0\n" +
            "mallory YQ== ${rawKeyBase64(seed = 9)} 1 0"

        assertEquals(RemoteControlKeyAllowlist(),
            RemoteControlKeyAllowlistCodec.decode(raw))
    }

    // --- Strict enrollment validation --------------------------------------

    @Test
    fun invalidKeyIdRejected() {
        val tooLong = "a".repeat(65)
        val withSpace = "bad key"
        val withNewline = "bad\nkey"
        val empty = ""

        for (bad in listOf(tooLong, withSpace, withNewline, empty, "bad:key", "bad/key")) {
            assertThrows("expected throw for keyId '$bad'", IllegalArgumentException::class.java) {
                EnrolledControllerKey(bad, rawKeyBase64(), "label", 1L)
            }
        }
        // Boundary: 1 and 64 chars are valid; `-` `_` `.` `0`..`9` `A`..`Z` `a`..`z` are allowed.
        assertNotNull(EnrolledControllerKey("a", rawKeyBase64(), "label", 1L))
        assertNotNull(EnrolledControllerKey("a".repeat(64), rawKeyBase64(), "label", 1L))
        assertNotNull(EnrolledControllerKey("a.b_c-d-0", rawKeyBase64(), "label", 1L))
    }

    @Test
    fun invalidPublicKeyBase64Rejected() {
        val notBase64 = "%%%notbase64%%%"
        val wrongPadding = "AQID\nBA"
        val thirtyOne = Base64.getEncoder().encodeToString(ByteArray(31))
        val thirtyThree = Base64.getEncoder().encodeToString(ByteArray(33))
        val fortyThree = Base64.getEncoder().encodeToString(ByteArray(43))
        val fortyFourWrongPrefix = Base64.getEncoder().encodeToString(
            ByteArray(44) { (it % 256).toByte() }  // wrong SPKI prefix
        )
        val fortyFourValidPrefixButWrongLength = Base64.getEncoder().encodeToString(
            ByteArray(43) { (it % 256).toByte() }
        )

        for (bad in listOf(notBase64, wrongPadding, thirtyOne, thirtyThree,
            fortyThree, fortyFourWrongPrefix, fortyFourValidPrefixButWrongLength)) {
            assertThrows("expected throw for publicKeyBase64 '$bad'", IllegalArgumentException::class.java) {
                EnrolledControllerKey("alice", bad, "label", 1L)
            }
        }
        // 32 raw and a proper 44-byte SPKI are accepted.
        assertNotNull(EnrolledControllerKey("alice", rawKeyBase64(), "label", 1L))
        assertNotNull(EnrolledControllerKey("alice", spkiKeyBase64(), "label", 1L))
    }

    @Test
    fun duplicateKeyIdRejected() {
        val key = rawKey()

        assertThrows(IllegalArgumentException::class.java) {
            RemoteControlKeyAllowlist(enabled = true, keys = listOf(key, rawKey()))
        }
        // Duplicates are detected regardless of listed order.
        assertThrows(IllegalArgumentException::class.java) {
            RemoteControlKeyAllowlist(enabled = true, keys = listOf(spkiKey(), rawKey(), spkiKey()))
        }
    }

    // --- Lookup and revocation ---------------------------------------------

    @Test
    fun findActiveKeyReturnsNullWhenDisabled() {
        val disabled = RemoteControlKeyAllowlist(enabled = false, keys = listOf(rawKey()))

        assertNull(disabled.findActiveKey("alice-0"))
    }

    @Test
    fun findActiveKeyReturnsNullWhenRevoked() {
        val revoked = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey(revoked = true)),
        )

        assertNull(revoked.findActiveKey("alice-0"))
    }

    @Test
    fun findActiveKeyReturnsKeyWhenEnabledAndNotRevoked() {
        val allowlist = RemoteControlKeyAllowlist(enabled = true, keys = listOf(rawKey()))

        val found = allowlist.findActiveKey("alice-0")
        assertNotNull(found)
        assertEquals("alice-0", found!!.keyId)
    }

    @Test
    fun revokeMarksKeyRevokedAndIsIdempotent() {
        val original = RemoteControlKeyAllowlist(enabled = true, keys = listOf(rawKey()))

        val revoked = original.revoke("alice-0")

        assertFalse(original.findActiveKey("alice-0") == null)  // sanity: pre-revoke
        assertTrue(revoked.findActiveKey("alice-0") == null)
        // Original instance unchanged.
        assertTrue(original.findActiveKey("alice-0") != null)
        // Revoking twice returns an equal allowlist (idempotent no-op).
        val revokedAgain = revoked.revoke("alice-0")
        assertEquals(revoked, revokedAgain)
        // Revoking an unknown key returns the same instance.
        assertTrue(revoked.revoke("nonexistent") === revoked)
    }

    @Test
    fun revokeLeavesOtherKeysUntouched() {
        val original = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey(0), spkiKey(1)),
        )

        val revoked = original.revoke("alice-0")

        assertNull(revoked.findActiveKey("alice-0"))
        assertNotNull(revoked.findActiveKey("bob-1"))
        assertEquals(2, revoked.keys.size)
    }

    // --- toString redaction --------------------------------------------------

    @Test
    fun toStringRedactsPublicKeyBase64() {
        val raw = rawKeyBase64()
        val spki = spkiKeyBase64()
        val key = EnrolledControllerKey("alice-0", raw, "Alice phone", 42L)
        val spkiKeyInstance = EnrolledControllerKey("bob-0", spki, "Bob phone", 43L)
        val allowlist = RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(key, spkiKeyInstance),
        )

        for (rawText in listOf(
            key.toString(),
            spkiKeyInstance.toString(),
            allowlist.toString(),
        )) {
            // The full base64 public key must never appear in any toString.
            assertFalse("leaked raw key: $rawText", rawText.contains(raw))
            assertFalse("leaked SPKI key: $rawText", rawText.contains(spki))
        }
        // Encoded string legitimately carries the public keys (it's the persistence format);
        // it is never a toString() output.
        assertTrue(RemoteControlKeyAllowlistCodec.encode(allowlist).contains(raw))
        assertTrue(allowlist.toString().contains("REDACTED"))
        assertTrue(key.toString().contains("REDACTED"))
    }

    @Test
    fun enrollmentRejectsCorruptEncodedFramedInput() {
        val raw = RemoteControlKeyAllowlistCodec.encode(RemoteControlKeyAllowlist(
            enabled = true,
            keys = listOf(rawKey()),
        ))
        // A raw string whose framed key line was tampered (extra space) fails closed.
        val tampered = raw.replace("alice-0 ", "alice-0  ")
        assertEquals(RemoteControlKeyAllowlist(),
            RemoteControlKeyAllowlistCodec.decode(tampered))
    }
}
