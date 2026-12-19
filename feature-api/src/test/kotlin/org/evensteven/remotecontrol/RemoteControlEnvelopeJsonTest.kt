package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlEnvelopeJsonTest {

    private val baseEnvelope = RemoteControlEnvelope(
        requestId = "req-42",
        timestampMs = 1733000000000L,
        nonce = "nonce-abc",
        keyId = "key-1",
        action = "dial",
        targetNumber = "+1-555-0100",
        payloadCanonicalJson = "{\"action\":\"dial\"}",
        signatureBase64 = "MEUCIQ==",
    )

    @Test
    fun encode_isByteExactGolden() {
        val expected =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"nonce-abc\"," +
                "\"keyId\":\"key-1\",\"action\":\"dial\",\"targetNumber\":\"+1-555-0100\"," +
                "\"payloadCanonicalJson\":\"{\\\"action\\\":\\\"dial\\\"}\",\"signatureBase64\":\"MEUCIQ==\"}"
        assertEquals(expected, RemoteControlEnvelopeJson.encode(baseEnvelope))
    }

    @Test
    fun roundTrip_encodeThenDecodeIsIdentity() {
        val decoded = RemoteControlEnvelopeJson.decode(RemoteControlEnvelopeJson.encode(baseEnvelope))
        assertEquals(baseEnvelope, decoded)
    }

    @Test
    fun roundTrip_nullTargetNumberStaysNull() {
        val e = baseEnvelope.copy(targetNumber = null)
        val decoded = RemoteControlEnvelopeJson.decode(RemoteControlEnvelopeJson.encode(e))
        assertEquals(e, decoded)
        assertNull(decoded?.targetNumber)
    }

    @Test
    fun roundTrip_unicodeQuoteNewlinePayload() {
        val e = baseEnvelope.copy(
            payloadCanonicalJson = "{\"msg\":\"say \"\"hi\"\",\n\t嵌 \u0001\"}",
            targetNumber = null,
        )
        // Note: the payload above contains an unescaped control char inside the *payload string*.
        // Since payloadCanonicalJson is treated as an opaque string by the envelope codec, it
        // round-trips through escapeJsonString (which escapes the control char as \u0001).
        val decoded = RemoteControlEnvelopeJson.decode(RemoteControlEnvelopeJson.encode(e))
        assertEquals(e, decoded)
    }

    @Test
    fun decode_targetNumberAbsentDefaultsToNull() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        val decoded = RemoteControlEnvelopeJson.decode(json)
        assertNotNull(decoded)
        assertNull(decoded?.targetNumber)
        assertEquals("req-42", decoded?.requestId)
    }

    @Test
    fun decode_duplicateKeysAreRejected() {
        val json =
            "{\"v\":1,\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_unknownKeyIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\",\"foo\":\"bar\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_versionNotOneIsRejected() {
        val json =
            "{\"v\":2,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_fractionalTimestampIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000.5,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_missingRequiredFieldIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_trailingGarbageIsRejected() {
        val valid = RemoteControlEnvelopeJson.encode(baseEnvelope)
        assertNull(RemoteControlEnvelopeJson.decode(valid + " trailing"))
        assertNull(RemoteControlEnvelopeJson.decode(valid + "{}}"))
    }

    @Test
    fun decode_surrogatePairUnescapesToSupplementaryChar() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"\\uD83D\\uDE00\"," +
                "\"signatureBase64\":\"sig\"}"
        val decoded = RemoteControlEnvelopeJson.decode(json)
        assertNotNull(decoded)
        assertEquals("\uD83D\uDE00", decoded?.payloadCanonicalJson) // 😀
    }

    @Test
    fun decode_loneHighSurrogateIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"\\uD83D\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_loneLowSurrogateIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"\\uDC00\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_unescapedControlCharIsRejected() {
        // Raw U+0001 inside a string value (not escaped).
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{\u0001}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_whitespaceBetweenTokensIsAllowed() {
        val json =
            "{\n \"v\" : 1 ,\n \"requestId\" : \"req-42\" ,\n \"timestampMs\" : 1733000000000 ,\n " +
                "\"nonce\" : \"n\" ,\n \"keyId\" : \"k\" ,\n \"action\" : \"dial\" ,\n " +
                "\"payloadCanonicalJson\" : \"{}\" ,\n \"signatureBase64\" : \"sig\"\n}"
        val decoded = RemoteControlEnvelopeJson.decode(json)
        assertNotNull(decoded)
        assertEquals("req-42", decoded?.requestId)
    }

    @Test
    fun encodeResponse_okShapeEmbedsResultVerbatim() {
        val out = RemoteControlEnvelopeJson.encodeResponse("id-1", ok = true, "{\"a\":1}", null, null)
        assertEquals("{\"v\":1,\"requestId\":\"id-1\",\"result\":{\"a\":1}}", out)
    }

    @Test
    fun encodeResponse_okWithNullIdAndNullResult() {
        val out = RemoteControlEnvelopeJson.encodeResponse(null, ok = true, null, null, null)
        assertEquals("{\"v\":1,\"requestId\":null,\"result\":null}", out)
    }

    @Test
    fun encodeResponse_notOkShapeHasErrorObject() {
        val out = RemoteControlEnvelopeJson.encodeResponse("id-2", ok = false, null, "ERR", "boom")
        assertEquals("{\"v\":1,\"requestId\":\"id-2\",\"error\":{\"code\":\"ERR\",\"message\":\"boom\"}}", out)
    }

    @Test
    fun encodeResponse_escapesIdCodeAndMessage() {
        val out = RemoteControlEnvelopeJson.encodeResponse("a\"b", ok = false, null, "c\\d", "e\nf")
        assertEquals("{\"v\":1,\"requestId\":\"a\\\"b\",\"error\":{\"code\":\"c\\\\d\",\"message\":\"e\\nf\"}}", out)
    }

    @Test
    fun decode_nonObjectIsRejected() {
        assertNull(RemoteControlEnvelopeJson.decode("[1,2,3]"))
        assertNull(RemoteControlEnvelopeJson.decode("\"just a string\""))
        assertNull(RemoteControlEnvelopeJson.decode("42"))
        assertNull(RemoteControlEnvelopeJson.decode("null"))
        assertNull(RemoteControlEnvelopeJson.decode("true"))
        assertNull(RemoteControlEnvelopeJson.decode(""))
    }

    @Test
    fun decode_invalidEscapeIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"\\q\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_unterminatedStringIsRejected() {
        assertNull(RemoteControlEnvelopeJson.decode("{\"v\":1,\"requestId\":\"unterm"))
    }

    // -- D5: malformed targetNumber / leading zeros ------------------------------

    @Test
    fun decode_targetNumberMissingValueIsRejected() {
        // "targetNumber": with no value (colon then comma) is malformed, not null.
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"targetNumber\":,\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_targetNumberColonCloseBraceIsRejected() {
        // "targetNumber":} (colon then end of object) is malformed.
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\",\"targetNumber\":}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_jsonNullTargetNumberIsValid() {
        // JSON null for targetNumber is valid and decodes to null.
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"targetNumber\":null," +
                "\"payloadCanonicalJson\":\"{}\",\"signatureBase64\":\"sig\"}"
        val decoded = RemoteControlEnvelopeJson.decode(json)
        assertNotNull(decoded)
        assertNull(decoded?.targetNumber)
        assertEquals("req-42", decoded?.requestId)
    }

    @Test
    fun decode_leadingZeroVersionIsRejected() {
        val json =
            "{\"v\":01,\"requestId\":\"req-42\",\"timestampMs\":1733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_leadingZeroTimestampIsRejected() {
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":0733000000000,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        assertNull(RemoteControlEnvelopeJson.decode(json))
    }

    @Test
    fun decode_plainZeroTimestampIsAccepted() {
        // "0" (and "-0") are not leading zeros and must be accepted.
        val json =
            "{\"v\":1,\"requestId\":\"req-42\",\"timestampMs\":0,\"nonce\":\"n\"," +
                "\"keyId\":\"k\",\"action\":\"dial\",\"payloadCanonicalJson\":\"{}\"," +
                "\"signatureBase64\":\"sig\"}"
        val decoded = RemoteControlEnvelopeJson.decode(json)
        assertNotNull(decoded)
        assertEquals(0L, decoded?.timestampMs)
    }
}
