package org.evensteven.remotecontrol

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure-Kotlin RFC 8032 Ed25519 verification (BigInteger math, no JCE).
 *
 * Exists because the JDK `KeyFactory.getInstance("Ed25519")` is NOT
 * available on x86_64 Android emulators (Conscrypt there throws
 * NoSuchAlgorithmException — observed live on emulator-5570, API 36,
 * while real ARM handsets work). [Ed25519SignatureVerifier] uses the JDK
 * path first and falls back to this implementation only when the
 * provider is missing. Equations mirror the RFC 8032 reference formulas
 * (twisted Edwards a=-1: x=(x1y2+x2y1)/(1+d·x1x2y1y2),
 * y=(y1y2+x1x2)/(1−d·x1x2y1y2)); correctness is pinned by
 * RemoteControlKatTest KAT vectors through the forced-pure path
 * (PureEd25519VerifierTest).
 *
 * Fail-closed: any malformed key/signature/point returns false.
 */
internal object PureEd25519Verifier {

    private val Q: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger =
        BigInteger.valueOf(-121665).multiply(inv(BigInteger.valueOf(121666))).mod(Q)
    private val I: BigInteger =
        BigInteger.valueOf(2).modPow(Q.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), Q)

    private val BY: BigInteger =
        BigInteger.valueOf(4).multiply(inv(BigInteger.valueOf(5))).mod(Q)
    private val B: Point by lazy { decodePoint(BASE_POINT_BYTES)!! }

    private val BASE_POINT_BYTES: ByteArray = byteArrayOf(
        0x58, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66,
        0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66,
        0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66,
        0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66, 0x66,
    )

    private const val SPKI_ED25519_PREFIX_HEX = "302a300506032b6570032100"

    private data class Point(val x: BigInteger, val y: BigInteger)

    private fun inv(x: BigInteger): BigInteger = x.mod(Q).modInverse(Q)

    private fun decodeIntLE(bytes: ByteArray, offset: Int, length: Int): BigInteger {
        val reversed = ByteArray(length) { bytes[offset + length - 1 - it] }
        return BigInteger(1, reversed)
    }

    private fun encodeIntLE(value: BigInteger, length: Int): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(length)
        for (i in 0 until length) {
            val src = be.size - 1 - i
            out[i] = if (src >= 0) be[src] else 0
        }
        return out
    }

    private fun decodePoint(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val sign = (bytes[31].toInt() shr 7) and 1
        val yBytes = bytes.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = decodeIntLE(yBytes, 0, 32)
        if (y >= Q) return null
        val y2 = y.multiply(y).mod(Q)
        val xx = y2.subtract(BigInteger.ONE)
            .multiply(inv(D.multiply(y2).add(BigInteger.ONE))).mod(Q)
        var x = xx.modPow(Q.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(8)), Q)
        if (!x.multiply(x).mod(Q).subtract(xx).mod(Q).equals(BigInteger.ZERO)) {
            x = x.multiply(I).mod(Q)
        }
        if (!x.multiply(x).mod(Q).subtract(xx).mod(Q).equals(BigInteger.ZERO)) return null
        if (x.testBit(0) != (sign == 1)) x = Q.subtract(x)
        val p = Point(x, y)
        return if (onCurve(p)) p else null
    }

    private fun onCurve(p: Point): Boolean {
        val left = p.y.multiply(p.y).subtract(p.x.multiply(p.x)).mod(Q)
        val right = BigInteger.ONE
            .add(D.multiply(p.x).multiply(p.x).multiply(p.y).multiply(p.y))
            .mod(Q)
        return left.subtract(right).mod(Q).equals(BigInteger.ZERO)
    }

    private fun encodePoint(p: Point): ByteArray {
        val out = encodeIntLE(p.y, 32)
        if (p.x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun add(p: Point, q: Point): Point {
        val t = D.multiply(p.x).multiply(q.x).multiply(p.y).multiply(q.y).mod(Q)
        val x = p.x.multiply(q.y).add(q.x.multiply(p.y))
            .multiply(inv(BigInteger.ONE.add(t))).mod(Q)
        val y = p.y.multiply(q.y).add(p.x.multiply(q.x))
            .multiply(inv(BigInteger.ONE.subtract(t))).mod(Q)
        return Point(x, y)
    }

    private fun scalarmult(p: Point, e: BigInteger): Point {
        var result = Point(BigInteger.ZERO, BigInteger.ONE)
        var addend = p
        var bits = e
        while (bits.signum() > 0) {
            if (bits.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            bits = bits.shiftRight(1)
        }
        return result
    }

    /** Verifies [signature] (64B) over [message] under a raw 32-byte Ed25519 key. */
    fun verify(publicKeyRaw32: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKeyRaw32.size != 32 || signature.size != 64) return false
        val aPoint = decodePoint(publicKeyRaw32) ?: return false
        val rBytes = signature.copyOfRange(0, 32)
        val rPoint = decodePoint(rBytes) ?: return false
        val s = decodeIntLE(signature, 32, 32)
        if (s >= L) return false
        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(rBytes)
        digest.update(publicKeyRaw32)
        digest.update(message)
        // RFC 8032 Hint interprets the digest little-endian (bit i of the
        // byte string), i.e. reversed relative to BigInteger(1, bytes).
        val h = BigInteger(1, digest.digest().reversedArray()).mod(L)
        val left = encodePoint(scalarmult(B, s))
        val right = encodePoint(add(rPoint, scalarmult(aPoint, h)))
        return left.contentEquals(right)
    }

    /**
     * Extracts the raw 32-byte key from 44-byte SPKI DER (prefix-checked)
     * or a raw 32-byte key; null otherwise.
     */
    fun rawKeyFromEncoded(encoded: ByteArray): ByteArray? {
        if (encoded.size == 32) return encoded
        if (encoded.size != 44) return null
        val prefix = ByteArray(12)
        for (i in 0 until 12) {
            prefix[i] = SPKI_ED25519_PREFIX_HEX.substring(i * 2, i * 2 + 2)
                .toInt(16).toByte()
        }
        if (!encoded.copyOfRange(0, 12).contentEquals(prefix)) return null
        return encoded.copyOfRange(12, 44)
    }
}
