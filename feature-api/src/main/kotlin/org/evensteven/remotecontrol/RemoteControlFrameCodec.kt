package org.evensteven.remotecontrol

import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Pure-JVM wire codec for the #489 remote-control frame contract.
 *
 * One pipeline, both transports (SIP signalling and tsnet tailnet): a length-prefixed
 * binary frame, NOT HTTP.
 *
 * Wire format (big-endian, unsigned):
 *   `[4-byte length][N UTF-8 payload bytes]`
 *
 * The length header is validated against [DEFAULT_MAX_FRAME_BYTES] BEFORE the payload
 * buffer is allocated, so a hostile header (`0x7FFFFFFF`, `0xFFFFFFFF`, ...) can never
 * trigger an OOM. Every `InputStream.read` is looped because TCP/tsnet streams deliver
 * data in arbitrary chunks — a single read is never trusted.
 *
 * Signing is verify-before-parse at the envelope layer: the receiver verifies the
 * #496 [RemoteControlEnvelope.canonicalSigningPayload] over the received payload bytes
 * before any JSON payload is touched. The legacy `ESRC1|...|sha256(payload)` transcript
 * from the earlier cursor patch is superseded by `canonicalSigningPayload` and is
 * deliberately absent from this file.
 */
object RemoteControlFrameCodec {

    /** Default cap on a single frame's payload size: 1 MiB (arch-core B2 amendment). */
    const val DEFAULT_MAX_FRAME_BYTES: Int = 1_048_576

    /** Size of the big-endian unsigned 32-bit length header, in bytes. */
    const val HEADER_SIZE: Int = 4

    /** UTF-8 charset used for all wire text. */
    private val UTF_8: Charset = StandardCharsets.UTF_8

    /** Result of reading one frame from a stream. */
    sealed class FrameReadResult {
        /** A complete frame was read; [bytes] holds the payload (never null). */
        data class Ok(val bytes: ByteArray) : FrameReadResult()
        /** Clean EOF at a frame boundary: no frame bytes remain. */
        object EndOfStream : FrameReadResult()
        /** Declared length exceeds [maxFrameBytes]; no payload buffer was allocated. */
        data class FrameTooLarge(val declaredLen: Long) : FrameReadResult()
        /** Declared length was zero: an empty frame, no payload read. */
        object EmptyFrame : FrameReadResult()
        /** Stream ended mid-frame: [expected] bytes declared, [actual] payload bytes read. */
        data class TruncatedFrame(val expected: Long, val actual: Int) : FrameReadResult()
    }

    /**
     * Read one length-prefixed frame from [input].
     *
     * Loops on partial `read()` results until the full header and payload are read,
     * the stream reaches clean EOF, or a truncation/oversize condition is detected.
     *
     * @param maxFrameBytes maximum allowed payload size; enforced before allocation.
     */
    fun readFrame(input: InputStream, maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES): FrameReadResult {
        require(maxFrameBytes >= 0) { "maxFrameBytes must be non-negative, got $maxFrameBytes" }

        val header = ByteArray(HEADER_SIZE)
        val headerRead = readFully(input, header, 0, HEADER_SIZE)
        return when {
            headerRead == 0 -> FrameReadResult.EndOfStream
            headerRead < HEADER_SIZE -> FrameReadResult.TruncatedFrame(expected = HEADER_SIZE.toLong(), actual = headerRead)
            else -> {
                // Unsigned 32-bit big-endian length (all shifts in Long so 0x80000000+ stays positive).
                val declaredLen = (
                        (header[0].toInt() and 0xFF).toLong() shl 24 or
                                ((header[1].toInt() and 0xFF).toLong() shl 16) or
                                ((header[2].toInt() and 0xFF).toLong() shl 8) or
                                (header[3].toInt() and 0xFF).toLong()
                )

                when {
                    declaredLen == 0L -> FrameReadResult.EmptyFrame
                    declaredLen > maxFrameBytes.toLong() ->
                        FrameReadResult.FrameTooLarge(declaredLen) // no allocation: zero-OOM
                    else -> readPayload(input, declaredLen.toInt(), maxFrameBytes)
                }
            }
        }
    }

    private fun readPayload(input: InputStream, declaredLen: Int, maxFrameBytes: Int): FrameReadResult {
        // declaredLen <= maxFrameBytes here, so this allocation is bounded.
        val payload = ByteArray(declaredLen)
        val bodyRead = readFully(input, payload, 0, declaredLen)
        return if (bodyRead < declaredLen) {
            FrameReadResult.TruncatedFrame(expected = declaredLen.toLong(), actual = bodyRead)
        } else {
            FrameReadResult.Ok(bytes = payload.copyOfRange(0, bodyRead))
        }
    }

    /**
     * Read exactly [len] bytes, looping on partial reads, returning the number of bytes
     * actually read before clean EOF (-1 from the underlying stream).
     */
    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int): Int {
        var remaining = len
        var pos = off
        while (remaining > 0) {
            val read = input.read(buf, pos, remaining)
            if (read < 0) return len - remaining // clean EOF
            pos += read
            remaining -= read
        }
        return len
    }

    /**
     * Write one length-prefixed frame to [output].
     *
     * @param maxFrameBytes maximum allowed payload size; enforced before writing.
     * @throws IllegalArgumentException if [payload] exceeds [maxFrameBytes].
     */
    fun writeFrame(output: OutputStream, payload: ByteArray, maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES) {
        require(maxFrameBytes >= 0) { "maxFrameBytes must be non-negative, got $maxFrameBytes" }
        if (payload.size > maxFrameBytes) {
            throw IllegalArgumentException(
                "payload size ${payload.size} exceeds maxFrameBytes $maxFrameBytes",
            )
        }
        val header = ByteArray(HEADER_SIZE)
        header[0] = (payload.size shr 24).toByte()
        header[1] = (payload.size shr 16).toByte()
        header[2] = (payload.size shr 8).toByte()
        header[3] = payload.size.toByte()
        output.write(header)
        output.write(payload)
        output.flush()
    }
}
