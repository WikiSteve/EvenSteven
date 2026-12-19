package org.evensteven.smsprovider

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for [MmsPduCodec] (issue #42 MMS PDU slice).
 *
 * Covers M-Send.req round-trip/encode, M-Notification.ind decode,
 * M-Retrieve.conf multipart decode, size-cap enforcement, and
 * fail-closed behavior on truncated/malformed/negative-length inputs.
 */
class MmsPduCodecTest {

    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte(), 0x00, 0x01, 0x02)

    private fun assertEncodeOk(result: MmsPduCodec.MmsEncodeResult): ByteArray {
        assertTrue("expected Ok but was $result", result is MmsPduCodec.MmsEncodeResult.Ok)
        return (result as MmsPduCodec.MmsEncodeResult.Ok).bytes
    }

    private fun <T> assertDecodeOk(result: MmsPduCodec.MmsDecodeResult<T>): T {
        assertTrue("expected Ok but was $result", result is MmsPduCodec.MmsDecodeResult.Ok)
        return (result as MmsPduCodec.MmsDecodeResult.Ok<T>).value
    }

    private fun <T> assertDecodeErr(
        result: MmsPduCodec.MmsDecodeResult<T>,
        expected: MmsPduCodec.MmsPduDecodeError,
    ) {
        assertTrue("expected Err($expected) but was $result", result is MmsPduCodec.MmsDecodeResult.Err)
        assertEquals(expected, (result as MmsPduCodec.MmsDecodeResult.Err).error)
    }

    // ---------------- M-Send.req encode ----------------

    @Test
    fun sendReq_singleRecipient_textOnly_roundTripsViaRetrieveShape() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-1",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("Hello MMS"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        // Decode as a generic PDU by re-wrapping as retrieve.conf? No - different message type.
        // Instead verify structure by decoding the body manually via a retrieve-conf wrapper:
        // We encode a retrieve-conf-like byte stream by patching the message type.
        val patched = bytes.copyOf()
        // byte[0] is HDR_MESSAGE_TYPE (0x8C), byte[1] is type value
        assertEquals(0x8C.toByte(), patched[0])
        assertEquals(0x80.toByte(), patched[1]) // M-Send.req
        patched[1] = 0x84.toByte() // M-Retrieve.conf
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        assertEquals(listOf("+15551234567"), decoded.to)
        assertEquals(1, decoded.parts.size)
        assertEquals("text/plain", decoded.parts[0].contentType)
        assertEquals("Hello MMS", String(decoded.parts[0].data, Charsets.UTF_8))
    }

    @Test
    fun sendReq_groupRecipients_textAndJpegAttachment() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-group",
            to = listOf("+15550001111", "+15550002222"),
            cc = listOf("+15550003333"),
            subject = "Group pic",
            text = MmsPduCodec.TextPartInput("Hi all"),
            attachments = listOf(
                MmsPduCodec.AttachmentPartInput(
                    contentType = "image/jpeg",
                    data = jpegBytes,
                    name = "photo.jpg",
                    contentId = "<img1>",
                ),
            ),
            deliveryReport = true,
            readReport = true,
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 50_000))
        val patched = bytes.copyOf()
        patched[1] = 0x84.toByte() // as retrieve-conf for decode
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 50_000))
        assertEquals(listOf("+15550001111", "+15550002222"), decoded.to)
        assertEquals(listOf("+15550003333"), decoded.cc)
        assertEquals("Group pic", decoded.subject)
        assertEquals(2, decoded.parts.size)
        assertEquals("text/plain", decoded.parts[0].contentType)
        assertEquals("Hi all", String(decoded.parts[0].data, Charsets.UTF_8))
        assertEquals("image/jpeg", decoded.parts[1].contentType)
        assertArrayEquals(jpegBytes, decoded.parts[1].data)
        assertEquals("photo.jpg", decoded.parts[1].name)
        assertEquals("<img1>", decoded.parts[1].contentId)
    }

    @Test
    fun sendReq_utf8Emoji_roundTrip() {
        val text = "Hello 👋 family 🌍 — café"
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-emoji",
            to = listOf("+15559990000"),
            subject = "Résumé 🌟",
            text = MmsPduCodec.TextPartInput(text),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        val patched = bytes.copyOf()
        patched[1] = 0x84.toByte()
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        assertEquals("Résumé 🌟", decoded.subject)
        assertEquals(text, String(decoded.parts[0].data, Charsets.UTF_8))
    }

    @Test
    fun sendReq_oversizedPayload_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-big",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("A".repeat(500)),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 100)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        val err = (result as MmsPduCodec.MmsEncodeResult.Err).error
        assertEquals(MmsPduCodec.MmsPduEncodeError.MessageTooLarge, err)
    }

    @Test
    fun sendReq_noRecipients_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-none",
            to = emptyList(),
            text = MmsPduCodec.TextPartInput("hi"),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 10_000)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.NoRecipients,
            (result as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    @Test
    fun sendReq_noParts_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-empty",
            to = listOf("+15551234567"),
            text = null,
            attachments = emptyList(),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 10_000)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.NoParts,
            (result as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    @Test
    fun sendReq_blankTransactionId_rejected() {
        val req = MmsPduCodec.SendReq(
            transactionId = " ",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("hi"),
        )
        val result = MmsPduCodec.encodeSendReq(req, maxMessageBytes = 10_000)
        assertTrue(result is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.InvalidHeader,
            (result as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    // ---------------- M-Notification.ind decode ----------------

    private fun buildNotificationInd(
        transactionId: String = "tx-notif",
        contentLocation: String = "http://mmsc.example.com/mms/123",
        messageSize: Long? = 42000,
        expirySeconds: Long? = 3600,
        from: String? = "+15551112222",
        subject: String? = "Hi",
    ): ByteArray {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C) // X-Mms-Message-Type
        b.writeByte(0x82) // m-notification-ind
        b.writeByte(0x98) // X-Mms-Transaction-Id
        b.writeTextString(transactionId)
        b.writeByte(0x8D) // X-Mms-MMS-Version
        b.writeByte(0x92) // 1.2
        b.writeByte(0x83) // Content-Location
        b.writeTextString(contentLocation)
        if (messageSize != null) {
            b.writeByte(0x8E) // X-Mms-Message-Size
            b.writeLongInteger(messageSize)
        }
        if (expirySeconds != null) {
            b.writeByte(0x88) // X-Mms-Expiry
            // value-length + (token + delta-seconds-value)
            val expiryPayload = ByteArrayBuilder()
            expiryPayload.writeByte(0x80) // absolute token
            expiryPayload.writeLongInteger(expirySeconds)
            val ep = expiryPayload.toByteArray()
            b.writeValueLength(ep.size)
            b.writeBytes(ep)
        }
        if (from != null) {
            b.writeByte(0x89) // From
            val fromPayload = ByteArrayBuilder()
            fromPayload.writeEncodedStringValue(from)
            val fp = fromPayload.toByteArray()
            b.writeValueLength(fp.size)
            b.writeBytes(fp)
        }
        if (subject != null) {
            b.writeByte(0x96) // Subject
            b.writeEncodedStringValue(subject)
        }
        return b.toByteArray()
    }

    /** Local builder mirroring codec's writer for test fixture construction. */
    private class ByteArrayBuilder {
        private val buf = ArrayList<Byte>(128)
        fun toByteArray(): ByteArray = ByteArray(buf.size) { i -> buf[i] }
        fun writeByte(v: Int) { buf.add((v and 0xFF).toByte()) }
        fun writeBytes(bytes: ByteArray) { for (bb in bytes) buf.add(bb) }
        fun writeUintVar(value: Long) {
            require(value >= 0)
            if (value < 0x80) { writeByte(value.toInt()); return }
            val bytes = ArrayList<Int>(5)
            var v = value
            bytes.add((v and 0x7F).toInt())
            v = v ushr 7
            while (v > 0) { bytes.add(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
            for (i in bytes.size - 1 downTo 0) writeByte(bytes[i])
        }
        fun writeValueLength(len: Int) {
            require(len >= 0)
            if (len < 31) writeByte(len) else { writeByte(31); writeUintVar(len.toLong()) }
        }
        fun writeTextString(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            for (b in bytes) require(b.toInt() != 0)
            writeBytes(bytes); writeByte(0x00)
        }
        fun writeEncodedStringValue(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val isAscii = bytes.all { (it.toInt() and 0xFF) in 0x20..0x7E }
            if (isAscii) { writeTextString(text) } else {
                val inner = ByteArrayBuilder()
                inner.writeByte(0xEA) // UTF-8 charset well-known
                inner.writeBytes(bytes)
                val innerBytes = inner.toByteArray()
                writeValueLength(innerBytes.size)
                writeBytes(innerBytes)
            }
        }
        fun writeLongInteger(value: Long) {
            require(value >= 0)
            if (value == 0L) { writeByte(1); writeByte(0); return }
            var n = 0; var v = value
            while (v != 0L) { n++; v = v ushr 8 }
            writeByte(n)
            for (i in n - 1 downTo 0) writeByte(((value ushr (i * 8)) and 0xFF).toInt())
        }
    }

    @Test
    fun notificationInd_decodesValidPdu() {
        val bytes = buildNotificationInd()
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(bytes))
        assertEquals("tx-notif", n.transactionId)
        assertEquals("http://mmsc.example.com/mms/123", n.contentLocation)
        assertEquals(42000L, n.messageSize)
        assertEquals(3600L, n.expirySeconds)
        assertEquals("+15551112222", n.from)
        assertEquals("Hi", n.subject)
    }

    @Test
    fun notificationInd_missingContentLocation_failsClosed() {
        // Build without content-location
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx1")
        b.writeByte(0x8D); b.writeByte(0x92)
        // no content-location
        val r = MmsPduCodec.decodeNotificationInd(b.toByteArray())
        assertTrue(r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun notificationInd_wrongMessageType_rejected() {
        val bytes = buildNotificationInd()
        val mutated = bytes.copyOf()
        mutated[1] = 0x84.toByte() // retrieve-conf, not notif
        val r = MmsPduCodec.decodeNotificationInd(mutated)
        assertDecodeErr(r, MmsPduCodec.MmsPduDecodeError.UnsupportedMessageType)
    }

    // ---------------- M-Retrieve.conf decode ----------------

    private fun buildRetrieveConf(
        transactionId: String? = "tx-r",
        from: String? = "+15550001111",
        to: List<String> = listOf("+15550002222"),
        cc: List<String> = emptyList(),
        subject: String? = "Subject",
        text: String = "Hello",
        jpeg: ByteArray? = jpegBytes,
    ): ByteArray {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92) // version
        if (transactionId != null) { b.writeByte(0x98); b.writeTextString(transactionId) }
        b.writeByte(0x8B); b.writeTextString("msg-1") // message-id
        if (from != null) {
            b.writeByte(0x89)
            val fp = ByteArrayBuilder(); fp.writeEncodedStringValue(from); val f = fp.toByteArray()
            b.writeValueLength(f.size); b.writeBytes(f)
        }
        for (addr in to) { b.writeByte(0x97); b.writeEncodedStringValue(addr) }
        for (addr in cc) { b.writeByte(0x82); b.writeEncodedStringValue(addr) }
        b.writeByte(0x85) // Date
        b.writeLongInteger(1_700_000_000L)
        if (subject != null) { b.writeByte(0x96); b.writeEncodedStringValue(subject) }

        // Content-Type (multipart/related)
        val ct = ByteArrayBuilder()
        ct.writeByte(0xB3) // application/vnd.wap.multipart.related (well-known)
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84) // Content-Type header
        b.writeValueLength(ctBytes.size)
        b.writeBytes(ctBytes)

        // Body (carrier/general form content types)
        val parts = mutableListOf<Pair<ByteArray, ByteArray>>()
        val textData = text.toByteArray(Charsets.UTF_8)
        val textHeaders = ByteArrayBuilder()
        // general form: value-length + media(short-int) + params(name, charset)
        val textCt = ByteArrayBuilder()
        textCt.writeByte(0x83) // text/plain well-known
        textCt.writeByte(0x85); textCt.writeTextString("text.txt") // name
        textCt.writeByte(0x81); textCt.writeByte(0xEA) // charset=UTF-8
        val textCtBytes = textCt.toByteArray()
        textHeaders.writeValueLength(textCtBytes.size)
        textHeaders.writeBytes(textCtBytes)
        parts.add(textHeaders.toByteArray() to textData)
        if (jpeg != null) {
            val imgHeaders = ByteArrayBuilder()
            val imgCt = ByteArrayBuilder()
            imgCt.writeByte(0x9E) // image/jpeg well-known short code
            imgCt.writeByte(0x85); imgCt.writeTextString("photo.jpg")
            val imgCtBytes = imgCt.toByteArray()
            imgHeaders.writeValueLength(imgCtBytes.size)
            imgHeaders.writeBytes(imgCtBytes)
            parts.add(imgHeaders.toByteArray() to jpeg)
        }
        b.writeUintVar(parts.size.toLong())
        for ((h, d) in parts) {
            b.writeUintVar(h.size.toLong())
            b.writeUintVar(d.size.toLong())
            b.writeBytes(h)
            b.writeBytes(d)
        }
        return b.toByteArray()
    }

    @Test
    fun retrieveConf_decodesMultipartTextAndJpeg() {
        val bytes = buildRetrieveConf()
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(bytes))
        assertEquals("tx-r", r.transactionId)
        assertEquals("msg-1", r.messageId)
        assertEquals("+15550001111", r.from)
        assertEquals(listOf("+15550002222"), r.to)
        assertEquals("Subject", r.subject)
        assertEquals(1_700_000_000L, r.dateSeconds)
        assertEquals(2, r.parts.size)
        assertEquals("text/plain", r.parts[0].contentType)
        assertEquals("Hello", String(r.parts[0].data, Charsets.UTF_8))
        assertEquals("image/jpeg", r.parts[1].contentType)
        assertArrayEquals(jpegBytes, r.parts[1].data)
        assertEquals("photo.jpg", r.parts[1].name)
    }

    @Test
    fun retrieveConf_groupRecipients() {
        val bytes = buildRetrieveConf(to = listOf("+1", "+2"), cc = listOf("+3"))
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(bytes))
        assertEquals(listOf("+1", "+2"), r.to)
        assertEquals(listOf("+3"), r.cc)
    }

    @Test
    fun retrieveConf_utf8SubjectAndEmojiBody() {
        val emoji = "Café ☕️"
        val bytes = buildRetrieveConf(subject = "Résumé 🌟", text = emoji, jpeg = null)
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(bytes))
        assertEquals("Résumé 🌟", r.subject)
        assertEquals(emoji, String(r.parts[0].data, Charsets.UTF_8))
    }

    // ---------------- fail-closed / malformed / fuzz ----------------

    @Test
    fun decode_empty_isTruncated() {
        assertDecodeErr(MmsPduCodec.decodeNotificationInd(ByteArray(0)), MmsPduCodec.MmsPduDecodeError.Truncated)
        assertDecodeErr(MmsPduCodec.decodeRetrieveConf(ByteArray(0)), MmsPduCodec.MmsPduDecodeError.Truncated)
    }

    @Test
    fun decode_truncatedHeader_failsClosed() {
        val full = buildNotificationInd()
        // Every truncation must never throw; truncations that cut inside mandatory
        // fields (before content-location is complete) must fail-closed.
        // Full layout: type(2) + tid(2+8+1=11) + ver(2) + content-location(2+31+1=34) = 49 bytes
        val mandatoryEnd = 46 // conservative: before content-location value is fully parsed in this fixture
        var errCount = 0
        for (cut in 1 until full.size) {
            val truncated = full.copyOf(cut)
            val r = try {
                MmsPduCodec.decodeNotificationInd(truncated)
            } catch (t: Throwable) {
                throw AssertionError("threw on cut=$cut: $t", t)
            }
            if (r is MmsPduCodec.MmsDecodeResult.Err) errCount++
            if (cut < mandatoryEnd) {
                assertTrue("cut=$cut (within mandatory region) should fail but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
            }
        }
        // Sanity: most truncations must fail (not silently produce Ok with garbage)
        assertTrue("expected most truncations to fail, got errCount=$errCount of ${full.size - 1}", errCount >= (full.size - 1) / 2)
    }

    @Test
    fun decode_oversizedInput_rejectedWithoutOom() {
        // Do not actually allocate 10MB; just pass a length claim via a small array with a tiny maxBytes.
        val bytes = buildNotificationInd()
        val r = MmsPduCodec.decodeNotificationInd(bytes, maxBytes = 5)
        assertDecodeErr(r, MmsPduCodec.MmsPduDecodeError.Oversized)
    }

    @Test
    fun decode_malformedUintVar_failsClosed() {
        // Build a retrieve-conf with a multipart body where nParts uintvar is 5 bytes all continuation (malformed)
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92)
        // content-type header
        val ct = ByteArrayBuilder(); ct.writeByte(0xA3) // multipart/mixed
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84); b.writeValueLength(ctBytes.size); b.writeBytes(ctBytes)
        // malformed uintvar for part count: 5 continuation bytes
        b.writeByte(0xFF); b.writeByte(0xFF); b.writeByte(0xFF)
        b.writeByte(0xFF); b.writeByte(0xFF)
        val r = MmsPduCodec.decodeRetrieveConf(b.toByteArray())
        assertTrue("expected Err but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun decode_negativeOrHugePartLength_failsClosed() {
        // Craft a multipart with dataLen = 0x7FFFFFFF (huge) but no actual data
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92)
        val ct = ByteArrayBuilder(); ct.writeByte(0xA3)
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84); b.writeValueLength(ctBytes.size); b.writeBytes(ctBytes)
        b.writeUintVar(1) // 1 part
        b.writeUintVar(5) // headersLen
        // huge dataLen encoded as uintvar (0x7FFFFFFF)
        b.writeUintVar(0x7FFFFFFF)
        // minimal headers
        b.writeTextString("text/plain")
        // no data bytes (truncated relative to claim)
        val r = MmsPduCodec.decodeRetrieveConf(b.toByteArray())
        assertTrue("expected Err but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun decode_garbageFuzz_neverThrows() {
        val seeds = listOf(
            byteArrayOf(0x00),
            byteArrayOf(0x8C.toByte()),
            byteArrayOf(0x8C.toByte(), 0x82.toByte()),
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            ByteArray(64) { 0x41 },
            ByteArray(256) { i -> i.toByte() },
        )
        // also random-ish deterministic fuzz
        val rnd = java.util.Random(42)
        val randoms = (0 until 50).map {
            val len = rnd.nextInt(200)
            ByteArray(len).also { rnd.nextBytes(it) }
        }
        val all = seeds + randoms
        for (input in all) {
            val r1 = try {
                MmsPduCodec.decodeNotificationInd(input)
            } catch (t: Throwable) {
                throw AssertionError("notificationInd threw on ${input.size} bytes: $t", t)
            }
            val r2 = try {
                MmsPduCodec.decodeRetrieveConf(input)
            } catch (t: Throwable) {
                throw AssertionError("retrieveConf threw on ${input.size} bytes: $t", t)
            }
            assertTrue(r1 is MmsPduCodec.MmsDecodeResult.Err)
            assertTrue(r2 is MmsPduCodec.MmsDecodeResult.Err)
        }
    }

    @Test
    fun decode_retrieveConf_truncatedBody_failsClosed() {
        val full = buildRetrieveConf()
        for (cut in listOf(full.size - 1, full.size - 2, full.size / 2)) {
            if (cut <= 0) continue
            val truncated = full.copyOf(cut)
            val r = MmsPduCodec.decodeRetrieveConf(truncated)
            assertTrue("cut=$cut should fail but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
        }
    }

    // ---------------- carrier fixes (issue #42) ----------------

    @Test
    fun notificationInd_expiryAbsoluteToken_0x80_decodes() {
        // 0x80 = absolute
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx-abs")
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x83); b.writeTextString("http://mmsc/abs")
        b.writeByte(0x88) // expiry
        val ep = ByteArrayBuilder(); ep.writeByte(0x80); ep.writeLongInteger(7200)
        val epb = ep.toByteArray(); b.writeValueLength(epb.size); b.writeBytes(epb)
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(b.toByteArray()))
        assertEquals(7200L, n.expirySeconds)
    }

    @Test
    fun notificationInd_expiryRelativeToken_0x81_decodes() {
        // 0x81 = relative
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx-rel")
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x83); b.writeTextString("http://mmsc/rel")
        b.writeByte(0x88) // expiry
        val ep = ByteArrayBuilder(); ep.writeByte(0x81); ep.writeLongInteger(3600)
        val epb = ep.toByteArray(); b.writeValueLength(epb.size); b.writeBytes(epb)
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(b.toByteArray()))
        assertEquals(3600L, n.expirySeconds)
    }

    @Test
    fun notificationInd_expiryUnknownToken_0x82_rejected() {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx-bad")
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x83); b.writeTextString("http://mmsc/bad")
        b.writeByte(0x88) // expiry
        val ep = ByteArrayBuilder(); ep.writeByte(0x82); ep.writeLongInteger(3600)
        val epb = ep.toByteArray(); b.writeValueLength(epb.size); b.writeBytes(epb)
        val r = MmsPduCodec.decodeNotificationInd(b.toByteArray())
        assertTrue("expected Err but was $r", r is MmsPduCodec.MmsDecodeResult.Err)
    }

    @Test
    fun notificationInd_unknownWellKnownHeader_skipped() {
        // Insert unknown well-known header 0x99 (unknown) with short-int value 0x80, then valid subject
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx-unk")
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x83); b.writeTextString("http://mmsc/unk")
        b.writeByte(0x99); b.writeByte(0x80) // unknown well-known header + short-int value
        b.writeByte(0x96); b.writeEncodedStringValue("Subj") // subject after unknown
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(b.toByteArray()))
        assertEquals("tx-unk", n.transactionId)
        assertEquals("Subj", n.subject)
    }

    @Test
    fun notificationInd_unknownApplicationHeader_skipped() {
        // Application-header: text-string name "X-Foo" followed by text-string value "bar"
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx-app")
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x83); b.writeTextString("http://mmsc/app")
        b.writeTextString("X-Foo"); b.writeTextString("bar") // unknown app header
        b.writeByte(0x96); b.writeEncodedStringValue("After") // subject after
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(b.toByteArray()))
        assertEquals("tx-app", n.transactionId)
        assertEquals("After", n.subject)
    }

    @Test
    fun retrieveConf_unknownHeaders_skipped() {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x98); b.writeTextString("tx-runk")
        b.writeByte(0x8B); b.writeTextString("msg-unk")
        // unknown well-known header with short-int value
        b.writeByte(0x99); b.writeByte(0x80)
        // unknown application header
        b.writeTextString("X-Custom"); b.writeTextString("v1")
        b.writeByte(0x97); b.writeEncodedStringValue("+15550002222") // To
        // Content-Type
        val ct = ByteArrayBuilder(); ct.writeByte(0xA3)
        val ctBytes = ct.toByteArray()
        b.writeByte(0x84); b.writeValueLength(ctBytes.size); b.writeBytes(ctBytes)
        // body: 1 text part
        b.writeUintVar(1)
        val textData = "Hi".toByteArray(Charsets.UTF_8)
        val textHeaders = ByteArrayBuilder()
        val textCt = ByteArrayBuilder(); textCt.writeByte(0x83); val textCtB = textCt.toByteArray()
        textHeaders.writeValueLength(textCtB.size); textHeaders.writeBytes(textCtB)
        val th = textHeaders.toByteArray()
        b.writeUintVar(th.size.toLong()); b.writeUintVar(textData.size.toLong())
        b.writeBytes(th); b.writeBytes(textData)
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(b.toByteArray()))
        assertEquals("tx-runk", r.transactionId)
        assertEquals(listOf("+15550002222"), r.to)
        assertEquals("Hi", String(r.parts[0].data, Charsets.UTF_8))
    }

    @Test
    fun sendReq_encodesAddressWithTypePlmn_andDecodeStrips() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-addr",
            from = "+15550001111",
            to = listOf("+15551234567"),
            cc = listOf("+15559876543"),
            text = MmsPduCodec.TextPartInput("Hi"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        val patched = bytes.copyOf(); patched[1] = 0x84.toByte()
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        // decoded should strip /TYPE=PLMN
        assertEquals("+15550001111", decoded.from)
        assertEquals(listOf("+15551234567"), decoded.to)
        assertEquals(listOf("+15559876543"), decoded.cc)
        // and the wire should contain /TYPE=PLMN
        val asLatin = String(bytes, Charsets.ISO_8859_1)
        assertTrue("wire should contain TYPE=PLMN", asLatin.contains("/TYPE=PLMN"))
    }

    @Test
    fun sendReq_doesNotDoubleAppendTypePlmn() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-addr2",
            to = listOf("+15551234567/TYPE=PLMN"),
            text = MmsPduCodec.TextPartInput("Hi"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        val asLatin = String(bytes, Charsets.ISO_8859_1)
        // should appear once, not twice
        val count = Regex("(?i)/TYPE=PLMN").findAll(asLatin).count()
        assertEquals("should not double-append TYPE", 1, count)
    }

    @Test
    fun sendReq_encodesTextPartAsGeneralFormWithCharset() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-gf",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("Hello"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        // Find the text part content-type: general form means value-length byte followed by 0x83 (text/plain short int)
        // followed by 0x85 (name param) ... 0x81 (charset) 0xEA (utf-8)
        // Scan for sequence 0x81 0xEA (charset param = utf-8) in bytes
        var foundCharset = false
        for (i in 0 until bytes.size - 1) {
            if ((bytes[i].toInt() and 0xFF) == 0x81 && (bytes[i + 1].toInt() and 0xFF) == 0xEA) {
                // make sure this is inside a content-type context (preceded somewhere by 0x83 text/plain) - heuristic
                foundCharset = true
                break
            }
        }
        assertTrue("encoded text part should contain charset param 0x81 0xEA (UTF-8)", foundCharset)
        // Also verify the content-type is encoded as general form (value-length then 0x83), not bare 0x83 text-string
        // Look for value-length followed by 0x83 followed by 0x85 (name) or 0x81 (charset)
        var foundGeneralForm = false
        for (i in 0 until bytes.size - 2) {
            val v = bytes[i].toInt() and 0xFF
            val next = bytes[i + 1].toInt() and 0xFF
            val next2 = bytes[i + 2].toInt() and 0xFF
            if (v in 1..30 && next == 0x83 && (next2 == 0x85 || next2 == 0x81)) {
                // v should equal length of (0x83 + params)
                foundGeneralForm = true
                break
            }
        }
        assertTrue("text/plain should be encoded as general-form (value-length + 0x83 + params)", foundGeneralForm)
    }

    @Test
    fun sendReq_encodesJpegPngGifAsShortCodeMedia() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-imgs",
            to = listOf("+15551234567"),
            text = MmsPduCodec.TextPartInput("pics"),
            attachments = listOf(
                MmsPduCodec.AttachmentPartInput("image/jpeg", byteArrayOf(1, 2), "a.jpg", "<a>"),
                MmsPduCodec.AttachmentPartInput("image/png", byteArrayOf(3, 4), "b.png", "<b>"),
                MmsPduCodec.AttachmentPartInput("image/gif", byteArrayOf(5, 6), "c.gif", "<c>"),
            ),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 50_000))
        fun containsSeq(seq: ByteArray): Boolean {
            outer@ for (i in 0..bytes.size - seq.size) {
                for (j in seq.indices) if (bytes[i + j] != seq[j]) continue@outer
                return true
            }
            return false
        }
        // general form: value-length, then short-int media, then 0x85 name param
        assertTrue("should contain jpeg short code 0x9E", containsSeq(byteArrayOf(0x9E.toByte(), 0x85.toByte())))
        assertTrue("should contain png short code 0xA0", containsSeq(byteArrayOf(0xA0.toByte(), 0x85.toByte())))
        assertTrue("should contain gif short code 0x9D", containsSeq(byteArrayOf(0x9D.toByte(), 0x85.toByte())))
    }

    @Test
    fun retrieveConf_decodesShortCodeImageParts() {
        // Build retrieve-conf with image parts using short codes in general form
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84) // retrieve-conf
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x98); b.writeTextString("tx-img")
        b.writeByte(0x8B); b.writeTextString("msg-img")
        b.writeByte(0x89); val fp = ByteArrayBuilder(); fp.writeEncodedStringValue("+1555"); val f = fp.toByteArray(); b.writeValueLength(f.size); b.writeBytes(f)
        b.writeByte(0x97); b.writeEncodedStringValue("+1666")
        // content-type multipart/related
        val ct = ByteArrayBuilder(); ct.writeByte(0xB3); val ctBytes = ct.toByteArray()
        b.writeByte(0x84); b.writeValueLength(ctBytes.size); b.writeBytes(ctBytes)
        // 3 parts: jpeg, png, gif
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val png = byteArrayOf(0x89.toByte(), 0x50)
        val gif = byteArrayOf(0x47, 0x49)
        fun part(media: Int, name: String, data: ByteArray): Pair<ByteArray, ByteArray> {
            val h = ByteArrayBuilder()
            val ctInner = ByteArrayBuilder()
            ctInner.writeByte(media)
            ctInner.writeByte(0x85); ctInner.writeTextString(name)
            val ctb = ctInner.toByteArray()
            h.writeValueLength(ctb.size); h.writeBytes(ctb)
            return h.toByteArray() to data
        }
        val parts = listOf(part(0x9E, "j.jpg", jpeg), part(0xA0, "p.png", png), part(0x9D, "g.gif", gif))
        b.writeUintVar(parts.size.toLong())
        for ((h, d) in parts) { b.writeUintVar(h.size.toLong()); b.writeUintVar(d.size.toLong()); b.writeBytes(h); b.writeBytes(d) }

        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(b.toByteArray()))
        assertEquals(3, r.parts.size)
        assertEquals("image/jpeg", r.parts[0].contentType)
        assertEquals("image/png", r.parts[1].contentType)
        assertEquals("image/gif", r.parts[2].contentType)
        assertArrayEquals(jpeg, r.parts[0].data)
        assertArrayEquals(png, r.parts[1].data)
        assertArrayEquals(gif, r.parts[2].data)
    }

    @Test
    fun notifyRespInd_encodesExactBytes_retrieved() {
        val bytes = assertEncodeOk(MmsPduCodec.encodeNotifyRespInd("tx-123", retrieved = true))
        // 8C 83 98 <"tx-123"\0> 8D 92 95 81
        val expected = byteArrayOf(
            0x8C.toByte(), 0x83.toByte(), // type = m-notifyresp-ind
            0x98.toByte(), // transaction-id
            't'.code.toByte(), 'x'.code.toByte(), '-'.code.toByte(), '1'.code.toByte(), '2'.code.toByte(), '3'.code.toByte(), 0x00,
            0x8D.toByte(), 0x92.toByte(), // mms-version 1.2
            0x95.toByte(), 0x81.toByte(), // status = retrieved
        )
        assertArrayEquals(expected, bytes)
    }

    @Test
    fun notifyRespInd_encodesExactBytes_deferred() {
        val bytes = assertEncodeOk(MmsPduCodec.encodeNotifyRespInd("tx-123", retrieved = false))
        val expected = byteArrayOf(
            0x8C.toByte(), 0x83.toByte(),
            0x98.toByte(),
            't'.code.toByte(), 'x'.code.toByte(), '-'.code.toByte(), '1'.code.toByte(), '2'.code.toByte(), '3'.code.toByte(), 0x00,
            0x8D.toByte(), 0x92.toByte(),
            0x95.toByte(), 0x83.toByte(), // status = deferred (0x80 would be expired)
        )
        assertArrayEquals(expected, bytes)
    }

    @Test
    fun notifyRespInd_blankTransactionId_rejected() {
        val r = MmsPduCodec.encodeNotifyRespInd("  ", retrieved = true)
        assertTrue(r is MmsPduCodec.MmsEncodeResult.Err)
        assertEquals(
            MmsPduCodec.MmsPduEncodeError.InvalidHeader,
            (r as MmsPduCodec.MmsEncodeResult.Err).error,
        )
    }

    // ---------------- ccpump review defects (a125a3b3) ----------------

    private fun buildNotificationWithSubjectBytes(subjectField: ByteArray): ByteArray {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x82)
        b.writeByte(0x98); b.writeTextString("tx-notif")
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x83); b.writeTextString("http://mmsc.example.com/mms/123")
        b.writeByte(0x96); b.writeBytes(subjectField)
        return b.toByteArray()
    }

    @Test
    fun notificationInd_latin1SubjectCharsetShortInt_decodes() {
        // ESV: value-length(6) charset 0x84 (ISO-8859-1) "caf\u00e9" 0x00
        val latin1 = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())
        val field = ByteArrayBuilder()
        field.writeValueLength(1 + latin1.size + 1)
        field.writeByte(0x84); field.writeBytes(latin1); field.writeByte(0x00)
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(buildNotificationWithSubjectBytes(field.toByteArray())))
        assertEquals("caf\u00e9", n.subject)
    }

    @Test
    fun notificationInd_longIntCharsetSubject_decodes() {
        // ESV: value-length, Char-set as long-integer (01 6A = MIB 106 UTF-8), text, NUL
        val utf8 = "h\u00e9llo".toByteArray(Charsets.UTF_8)
        val field = ByteArrayBuilder()
        field.writeValueLength(2 + utf8.size + 1)
        field.writeByte(0x01); field.writeByte(0x6A); field.writeBytes(utf8); field.writeByte(0x00)
        val n = assertDecodeOk(MmsPduCodec.decodeNotificationInd(buildNotificationWithSubjectBytes(field.toByteArray())))
        assertEquals("h\u00e9llo", n.subject)
    }

    private fun buildRetrieveConfWithContentType(ctField: ByteArray): ByteArray {
        val b = ByteArrayBuilder()
        b.writeByte(0x8C); b.writeByte(0x84)
        b.writeByte(0x8D); b.writeByte(0x92)
        b.writeByte(0x98); b.writeTextString("tx-r")
        b.writeByte(0x84); b.writeBytes(ctField)
        val headers = ByteArrayBuilder()
        val ct = ByteArrayBuilder(); ct.writeValueLength(1); ct.writeByte(0xA3)
        headers.writeBytes(ct.toByteArray())
        val data = "Hello".toByteArray(Charsets.UTF_8)
        b.writeUintVar(1)
        b.writeUintVar(headers.toByteArray().size.toLong())
        b.writeUintVar(data.size.toLong())
        b.writeBytes(headers.toByteArray()); b.writeBytes(data)
        return b.toByteArray()
    }

    @Test
    fun retrieveConf_shortIntContentType_decodes() {
        val ct = ByteArrayBuilder(); ct.writeByte(0xB3) // bare constrained-media
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(buildRetrieveConfWithContentType(ct.toByteArray())))
        assertEquals(1, r.parts.size)
        assertEquals("Hello", String(r.parts[0].data, Charsets.UTF_8))
    }

    @Test
    fun retrieveConf_textStringContentType_decodes() {
        val ct = ByteArrayBuilder(); ct.writeTextString("application/vnd.wap.multipart.related")
        val r = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(buildRetrieveConfWithContentType(ct.toByteArray())))
        assertEquals(1, r.parts.size)
    }

    @Test
    fun sendReq_emailRecipient_notTaggedPlmn() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-mail",
            to = listOf("user@example.com"),
            text = MmsPduCodec.TextPartInput("hi"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        val wire = String(bytes, Charsets.ISO_8859_1)
        assertTrue(wire.contains("user@example.com"))
        assertTrue(!wire.contains("user@example.com/TYPE=PLMN"))
        val patched = bytes.copyOf(); patched[1] = 0x84.toByte()
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        assertEquals(listOf("user@example.com"), decoded.to)
    }

    @Test
    fun sendReq_nonAsciiSubject_esvIsNulTerminated() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-subj",
            to = listOf("+15551234567"),
            subject = "R\u00e9sum\u00e9",
            text = MmsPduCodec.TextPartInput("hi"),
        )
        val bytes = assertEncodeOk(MmsPduCodec.encodeSendReq(req, maxMessageBytes = 30_000))
        var ea = -1
        for (i in 10 until bytes.size) if (bytes[i] == 0xEA.toByte()) { ea = i; break }
        assertTrue("charset octet 0xEA not found", ea >= 0)
        // 8 UTF-8 bytes of Resum\u00e9 then the ESV Text-string NUL terminator.
        assertEquals(0x00.toByte(), bytes[ea + 1 + 8])
        val patched = bytes.copyOf(); patched[1] = 0x84.toByte()
        val decoded = assertDecodeOk(MmsPduCodec.decodeRetrieveConf(patched, 30_000))
        assertEquals("R\u00e9sum\u00e9", decoded.subject)
    }

    @Test
    fun sendReqAndTextPart_toStringNeverLeaksContent() {
        val req = MmsPduCodec.SendReq(
            transactionId = "tx-leak",
            to = listOf("+15551234567"),
            subject = "secret subject",
            text = MmsPduCodec.TextPartInput("secret body"),
        )
        val reqString = req.toString()
        assertTrue(!reqString.contains("secret"))
        assertTrue(!reqString.contains("+15551234567"))
        assertTrue(!req.text.toString().contains("secret body"))
    }

}
