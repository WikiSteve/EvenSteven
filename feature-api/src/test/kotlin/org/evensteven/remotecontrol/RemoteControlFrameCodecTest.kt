package org.evensteven.remotecontrol

import org.evensteven.remotecontrol.RemoteControlFrameCodec.FrameReadResult.EmptyFrame
import org.evensteven.remotecontrol.RemoteControlFrameCodec.FrameReadResult.EndOfStream
import org.evensteven.remotecontrol.RemoteControlFrameCodec.FrameReadResult.FrameTooLarge
import org.evensteven.remotecontrol.RemoteControlFrameCodec.FrameReadResult.Ok
import org.evensteven.remotecontrol.RemoteControlFrameCodec.FrameReadResult.TruncatedFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class RemoteControlFrameCodecTest {

    private val codec = RemoteControlFrameCodec

    @Test
    fun roundTrip_encodeThenReadFrameRecoversExactPayload() {
        val payload = "{\"action\":\"dial\",\"sipUri\":\"sip:alice@example.tel\"}".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        codec.writeFrame(out, payload)
        val result = codec.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertTrue(result is Ok)
        assertArrayEquals(payload, (result as Ok).bytes)
    }

    @Test
    fun readFrame_preservesUtf8AndNonAsciiPayloadBytes() {
        val payload = "您好・こんにちは 🚀 émoji".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        codec.writeFrame(out, payload)
        val result = codec.readFrame(ByteArrayInputStream(out.toByteArray()))
        assertTrue(result is Ok)
        assertArrayEquals(payload, (result as Ok).bytes)
    }

    @Test
    fun readFrame_handlesOneByteAtATimeChunkedReads() {
        val payload = "chunked-tcp-delivery".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        codec.writeFrame(out, payload)
        val wire = out.toByteArray()
        val chunked = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos >= wire.size) -1 else wire[pos++].toInt() and 0xFF
            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                if (pos >= wire.size) return -1
                buf[off] = wire[pos++]
                return 1 // strictly one byte per read, like a choked TCP/tsnet stream
            }
        }
        val result = codec.readFrame(chunked)
        assertTrue(result is Ok)
        assertArrayEquals(payload, (result as Ok).bytes)
        // clean EOF at frame boundary
        assertEquals(EndOfStream, codec.readFrame(chunked))
    }

    @Test
    fun readFrame_readsMultipleFramesThenCleanEndOfStream() {
        val first = "frame-one".toByteArray(Charsets.UTF_8)
        val second = "frame-two-payload".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        codec.writeFrame(out, first)
        codec.writeFrame(out, second)
        val input = ByteArrayInputStream(out.toByteArray())

        val r1 = codec.readFrame(input)
        assertTrue(r1 is Ok)
        assertArrayEquals(first, (r1 as Ok).bytes)

        val r2 = codec.readFrame(input)
        assertTrue(r2 is Ok)
        assertArrayEquals(second, (r2 as Ok).bytes)

        // No more frames: clean EOF at a frame boundary.
        assertEquals(EndOfStream, codec.readFrame(input))
    }

    @Test
    fun readFrame_emptyStreamIsEndOfStream() {
        assertEquals(EndOfStream, codec.readFrame(ByteArrayInputStream(byteArrayOf())))
    }

    @Test
    fun readFrame_truncatedHeader() {
        for (headerBytes in listOf(byteArrayOf(0x00), byteArrayOf(0x00, 0x00), byteArrayOf(0x00, 0x00, 0x00))) {
            val result = codec.readFrame(ByteArrayInputStream(headerBytes))
            assertTrue("expected TruncatedFrame for $headerBytes, got $result", result is TruncatedFrame)
            val truncated = result as TruncatedFrame
            assertEquals(4L, truncated.expected)
            assertEquals(headerBytes.size, truncated.actual)
        }
    }

    @Test
    fun readFrame_truncatedBody() {
        // Header declares 100 payload bytes; the stream delivers 37 then clean EOF.
        val header = byteArrayOf(0x00, 0x00, 0x00, 100.toByte())
        val body = ByteArray(37)
        val input = ByteArrayInputStream(header + body)
        val result = codec.readFrame(input)
        assertTrue(result is TruncatedFrame)
        val truncated = result as TruncatedFrame
        assertEquals(100L, truncated.expected)
        assertEquals(37, truncated.actual)
    }

    @Test
    fun readFrame_declaredLengthZeroIsEmptyFrame() {
        val header = byteArrayOf(0x00, 0x00, 0x00, 0x00)
        val stream = ByteArrayInputStream(header)
        assertEquals(EmptyFrame, codec.readFrame(stream))
        // The same stream is now positioned at clean EOF.
        assertEquals(EndOfStream, codec.readFrame(stream))
    }

    @Test
    fun readFrame_rejectsOversizeDeclaredLength0x7FFFFFFFBeforeAllocation() {
        // 0x7FFFFFFF = 2,147,483,647: must be rejected before any payload buffer is allocated.
        val header = byteArrayOf(0x7F.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val result = codec.readFrame(ByteArrayInputStream(header))
        assertTrue(result is FrameTooLarge)
        assertEquals(0x7FFFFFFF.toLong(), (result as FrameTooLarge).declaredLen)
    }

    @Test
    fun readFrame_rejectsOversizeDeclaredLength0x80000000BeforeAllocation() {
        // 0x80000000 as an unsigned 32-bit length = 2,147,483,648: must be rejected.
        val header = byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x00)
        val result = codec.readFrame(ByteArrayInputStream(header))
        assertTrue(result is FrameTooLarge)
        assertEquals(2147483648L, (result as FrameTooLarge).declaredLen)
    }

    @Test
    fun readFrame_rejectsDeclaredLengthAboveCustomMax() {
        val header = byteArrayOf(0x00, 0x00, 0x01, 0x00) // 256 bytes declared
        val result = codec.readFrame(ByteArrayInputStream(header), maxFrameBytes = 100)
        assertTrue(result is FrameTooLarge)
        assertEquals(256L, (result as FrameTooLarge).declaredLen)
    }

    @Test
    fun readFrame_declaredLengthEqualToMaxIsAccepted() {
        val max = 1024 * 1024 // 1 MiB per arch-core B2 amendment
        val payload = ByteArray(max) // exactly at the cap
        val out = ByteArrayOutputStream()
        codec.writeFrame(out, payload)
        // Sanity: wire header really is 1048576 = 0x00100000.
        assertArrayEquals(byteArrayOf(0x00, 0x10, 0x00, 0x00), out.toByteArray().copyOfRange(0, 4))
        val result = codec.readFrame(ByteArrayInputStream(out.toByteArray()), maxFrameBytes = max)
        assertTrue(result is Ok)
        assertEquals(max, (result as Ok).bytes.size)
    }

    @Test
    fun readFrame_declaredLengthOneOverMaxIsRejected() {
        val max = 1024 * 1024
        val header = byteArrayOf(0x00, 0x10, 0x00, 0x01) // 1048577 declared
        val result = codec.readFrame(ByteArrayInputStream(header), maxFrameBytes = max)
        assertTrue(result is FrameTooLarge)
        assertEquals((max + 1).toLong(), (result as FrameTooLarge).declaredLen)
    }

    @Test
    fun writeFrame_payloadOverMaxThrowsBeforeWriting() {
        val max = 1024 * 1024
        val payload = ByteArray(max + 1)
        val out = ByteArrayOutputStream()
        try {
            codec.writeFrame(out, payload)
            fail("expected IllegalArgumentException for oversize payload")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exceeds maxFrameBytes"))
        }
        assertEquals(0, out.toByteArray().size) // nothing written on rejection
    }

    @Test
    fun writeFrame_producesBigEndianLengthHeader() {
        val payload = "abcd".toByteArray(Charsets.UTF_8) // 4 bytes
        val out = ByteArrayOutputStream()
        codec.writeFrame(out, payload)
        val wire = out.toByteArray()
        assertEquals(4 + 4, wire.size)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x04), wire.copyOfRange(0, 4))
        assertArrayEquals(payload, wire.copyOfRange(4, 8))
    }

    @Test
    fun defaultMaxFrameBytesIsOneMebibyte() {
        assertEquals(1_048_576, RemoteControlFrameCodec.DEFAULT_MAX_FRAME_BYTES)
    }
}
