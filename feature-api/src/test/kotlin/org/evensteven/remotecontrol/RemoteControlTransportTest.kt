package org.evensteven.remotecontrol

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RemoteControlTransportTest {

    private val servers = mutableListOf<RemoteControlLoopbackServer>()
    private fun track(s: RemoteControlLoopbackServer): RemoteControlLoopbackServer { servers.add(s); return s }

    @After
    fun tearDown() {
        for (s in servers) { try { s.stop() } catch (_: Throwable) {} }
        servers.clear()
    }

    private data class Fixture(
        val keyId: String = "key-1",
        val publicKey: ByteArray,
        val privateKey: java.security.PrivateKey,
        val verifier: Ed25519SignatureVerifier,
        val guard: RemoteControlEnvelopeGuard,
        val clock: AtomicLong,
    )

    private fun makeFixture(
        now: Long = 1_000_000L,
        idempotencyTtlMs: Long = 300_000L,
    ): Fixture {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        val clock = AtomicLong(now)
        val verifier = Ed25519SignatureVerifier(mapOf("key-1" to kp.public.encoded))
        val guard = RemoteControlEnvelopeGuard(
            verifier = verifier,
            clockMs = { clock.get() },
            maxSkewMs = 30_000L,
            nonceTtlMs = 120_000L,
            idempotencyTtlMs = idempotencyTtlMs,
        )
        return Fixture(
            keyId = "key-1",
            publicKey = kp.public.encoded,
            privateKey = kp.private,
            verifier = verifier,
            guard = guard,
            clock = clock,
        )
    }

    private fun signEnvelope(
        fx: Fixture,
        requestId: String = "req-1",
        timestampMs: Long = 1_000_000L,
        nonce: String = "nonce-1",
        action: String = "ping",
        targetNumber: String? = "+15550199",
        payloadCanonicalJson: String = "{\"source\":\"test\"}",
    ): RemoteControlEnvelope {
        val unsigned = RemoteControlEnvelope(
            requestId = requestId,
            timestampMs = timestampMs,
            nonce = nonce,
            keyId = fx.keyId,
            action = action,
            targetNumber = targetNumber,
            payloadCanonicalJson = payloadCanonicalJson,
            signatureBase64 = "",
        )
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(fx.privateKey)
        sig.update(unsigned.canonicalSigningPayload())
        val signatureBase64 = Base64.getEncoder().encodeToString(sig.sign())
        return unsigned.copy(signatureBase64 = signatureBase64)
    }

    private fun startServer(
        pipeline: RemoteControlPipeline,
        port: Int = 0,
    ): RemoteControlLoopbackServer {
        val s = track(RemoteControlLoopbackServer(pipeline, port = port))
        assertTrue(s.start())
        return s
    }

    private fun newPipeline(
        fx: Fixture,
        handler: RemoteControlRequestHandler,
        enabled: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(true),
        clockMs: () -> Long = { fx.clock.get() },
        responseCacheTtlMs: Long = 300_000L,
    ): RemoteControlPipeline {
        return RemoteControlPipeline(
            guard = fx.guard,
            audit = RemoteControlAuditRingBuffer(),
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "test-peer",
            enabled = { enabled.get() },
            clockMs = clockMs,
            responseCacheTtlMs = responseCacheTtlMs,
        )
    }

    private fun sendFrame(socket: Socket, payload: ByteArray) {
        val out = socket.getOutputStream()
        out.write((payload.size shr 24) and 0xFF)
        out.write((payload.size shr 16) and 0xFF)
        out.write((payload.size shr 8) and 0xFF)
        out.write(payload.size and 0xFF)
        out.write(payload)
        out.flush()
    }

    private fun readFrame(socket: Socket): ByteArray {
        val inp = socket.getInputStream()
        val header = ByteArray(4)
        readFully(inp, header)
        val size = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        val payload = ByteArray(size)
        if (size > 0) readFully(inp, payload)
        return payload
    }

    private fun readFully(inp: java.io.InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.EOFException()
            off += n
        }
    }

    private fun str(b: ByteArray): String = String(b, Charsets.UTF_8)

    @Test
    fun pingResultRoundTripOverSocket() {
        val fx = makeFixture()
        val counter = AtomicInteger(0)
        val handler = RemoteControlRequestHandler { ctx ->
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        val env = signEnvelope(fx)
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("\"result\""))
            assertTrue(str(resp).contains("pong"))
        }
        assertEquals(1, counter.get())
    }

    @Test
    fun unknownKeyInvalidSignaturePlusAudit() {
        val fx = makeFixture()
        val counter = AtomicInteger(0)
        val handler = RemoteControlRequestHandler { counter.incrementAndGet(); RemoteControlHandlerResult.Result("{}") }
        val audit = RemoteControlAuditRingBuffer()
        val pipeline = RemoteControlPipeline(
            guard = fx.guard,
            audit = audit,
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "p",
            enabled = { true },
            clockMs = { fx.clock.get() },
        )
        // verifier with no keys -> unknown key
        val guard2 = RemoteControlEnvelopeGuard(
            verifier = Ed25519SignatureVerifier(emptyMap()),
            clockMs = { fx.clock.get() },
        )
        val pipeline2 = RemoteControlPipeline(
            guard = guard2,
            audit = audit,
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "p",
            enabled = { true },
            clockMs = { fx.clock.get() },
        )
        val server = startServer(pipeline2)
        val env = signEnvelope(fx) // signed for key-1, but verifier has no key
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("AUTH_REFUSED"))
        }
        assertEquals(0, counter.get())
        val counts = audit.countsByOutcome()
        assertEquals(1L, counts[RemoteControlAuditOutcome.REJECTED_SIGNATURE])
    }

    @Test
    fun tamperedPayloadInvalidSignature() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        val env = signEnvelope(fx).copy(payloadCanonicalJson = "{\"tampered\":true}")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("AUTH_REFUSED"))
        }
    }

    @Test
    fun emergencyTargetEmergencyNumber() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        val env = signEnvelope(fx, targetNumber = "911", action = "dial")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("EMERGENCY_NUMBER_BLOCKED"))
        }
    }

    @Test
    fun replaySameNonceNewSigNonceReplay() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        // first request accepted
        val env1 = signEnvelope(fx, requestId = "req-1", nonce = "nonce-replay")
        val req1 = RemoteControlEnvelopeJson.encode(env1).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, req1)
            readFrame(s)
        }
        // second request: new requestId, same nonce, new signature
        val env2 = signEnvelope(fx, requestId = "req-2", nonce = "nonce-replay")
        val req2 = RemoteControlEnvelopeJson.encode(env2).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, req2)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("REPLAY_REFUSED"))
        }
    }

    @Test
    fun duplicateIdenticalRequestSameBytesHandlerOnce() {
        val fx = makeFixture()
        val counter = AtomicInteger(0)
        val handler = RemoteControlRequestHandler { counter.incrementAndGet(); RemoteControlHandlerResult.Result("{\"n\":1}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        val env = signEnvelope(fx, requestId = "dup-req", nonce = "dup-nonce")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        var first: ByteArray
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            first = readFrame(s)
        }
        var second: ByteArray
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            second = readFrame(s)
        }
        assertTrue(first.contentEquals(second))
        assertEquals(1, counter.get())
    }

    @Test
    fun duplicateAfterCacheExpiryDuplicateError() {
        val fx = makeFixture()
        val clock = AtomicLong(fx.clock.get())
        val pipelineClock = AtomicLong(fx.clock.get())
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{\"n\":1}") }
        val pipeline = RemoteControlPipeline(
            guard = fx.guard,
            audit = RemoteControlAuditRingBuffer(),
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "p",
            enabled = { true },
            clockMs = { pipelineClock.get() },
            responseCacheTtlMs = 1L,
        )
        val server = startServer(pipeline)
        val env = signEnvelope(fx, requestId = "dup2", nonce = "dup2-nonce")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            readFrame(s)
        }
        // advance pipeline clock to expire cache; guard clock unchanged
        pipelineClock.addAndGet(10_000L)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("duplicate"))
        }
    }

    @Test
    fun disabledDisabledGuardNonceNotBurned() {
        val fx = makeFixture()
        val enabled = java.util.concurrent.atomic.AtomicBoolean(false)
        val counter = AtomicInteger(0)
        val handler = RemoteControlRequestHandler { counter.incrementAndGet(); RemoteControlHandlerResult.Result("{}") }
        val pipeline = RemoteControlPipeline(
            guard = fx.guard,
            audit = RemoteControlAuditRingBuffer(),
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "p",
            enabled = { enabled.get() },
            clockMs = { fx.clock.get() },
        )
        val server = startServer(pipeline)
        val env = signEnvelope(fx, requestId = "dis-req", nonce = "dis-nonce")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        // disabled
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("SESSION_IDLE_CLOSED"))
        }
        assertEquals(0, counter.get())
        // re-enable; same envelope should now be accepted (nonce not burned)
        enabled.set(true)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("\"result\""))
        }
        assertEquals(1, counter.get())
    }

    @Test
    fun malformedJsonFrameMalformedErrorConnStaysUsable() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{\"ok\":true}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        Socket("127.0.0.1", server.boundPort).use { s ->
            // malformed frame
            val bad = "{not json".toByteArray(Charsets.UTF_8)
            sendFrame(s, bad)
            val resp1 = readFrame(s)
            assertTrue(str(resp1).contains("malformed"))
            // valid frame on same conn
            val env = signEnvelope(fx, requestId = "m-req", nonce = "m-nonce")
            val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
            sendFrame(s, reqBytes)
            val resp2 = readFrame(s)
            assertTrue(str(resp2).contains("\"result\""))
        }
    }

    @Test
    fun oversizeFrameHeaderConnClosedServerStillServes() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        // oversize header
        try {
            Socket("127.0.0.1", server.boundPort).use { s ->
                val out = s.getOutputStream()
                // 0x7FFFFFFF
                out.write(0x7F); out.write(0xFF); out.write(0xFF); out.write(0xFF)
                out.flush()
                // read should fail (conn closed)
                val inp = s.getInputStream()
                val buf = ByteArray(16)
                try { inp.read(buf) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        // next client served
        val env = signEnvelope(fx, requestId = "os-req", nonce = "os-nonce")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("\"result\""))
        }
    }

    @Test
    fun stopIdempotentX2PortFreedRebind() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = newPipeline(fx, handler)
        val port = 18765
        val s1 = track(RemoteControlLoopbackServer(pipeline, port = port))
        assertTrue(s1.start())
        s1.stop()
        s1.stop() // idempotent
        // rebind ok
        val s2 = track(RemoteControlLoopbackServer(pipeline, port = port))
        assertTrue(s2.start())
        s2.stop()
    }

    @Test
    fun bindConflictSecondServerStartFalse() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = newPipeline(fx, handler)
        val port = 18766
        val s1 = track(RemoteControlLoopbackServer(pipeline, port = port))
        assertTrue(s1.start())
        val s2 = track(RemoteControlLoopbackServer(pipeline, port = port))
        assertFalse(s2.start())
        s1.stop()
        s2.stop()
    }

    @Test
    fun auditCountsSnapshotCheck() {
        val fx = makeFixture()
        val audit = RemoteControlAuditRingBuffer()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{}") }
        val pipeline = RemoteControlPipeline(
            guard = fx.guard,
            audit = audit,
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "p",
            enabled = { true },
            clockMs = { fx.clock.get() },
        )
        val server = startServer(pipeline)
        // unknown key via separate guard? Use invalid signature by tampering
        val envBad = signEnvelope(fx, requestId = "bad", nonce = "bad-nonce").copy(payloadCanonicalJson = "X")
        val badBytes = RemoteControlEnvelopeJson.encode(envBad).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, badBytes)
            readFrame(s)
        }
        val counts = audit.countsByOutcome()
        assertEquals(1L, counts[RemoteControlAuditOutcome.REJECTED_SIGNATURE])
        assertTrue(audit.totalRecorded >= 1)
    }

    @Test
    fun handlerThrowingHandlerErrorAuditAccepted() {
        val fx = makeFixture()
        val audit = RemoteControlAuditRingBuffer()
        val handler = RemoteControlRequestHandler { throw RuntimeException("boom") }
        val pipeline = RemoteControlPipeline(
            guard = fx.guard,
            audit = audit,
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "p",
            enabled = { true },
            clockMs = { fx.clock.get() },
        )
        val server = startServer(pipeline)
        val env = signEnvelope(fx, requestId = "throw-req", nonce = "throw-nonce")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        Socket("127.0.0.1", server.boundPort).use { s ->
            sendFrame(s, reqBytes)
            val resp = readFrame(s)
            assertTrue(str(resp).contains("INTERNAL"))
        }
        val counts = audit.countsByOutcome()
        assertEquals(1L, counts[RemoteControlAuditOutcome.ACCEPTED])
    }

    @Test
    fun framingChunkedByteByByteAnswered() {
        val fx = makeFixture()
        val handler = RemoteControlRequestHandler { RemoteControlHandlerResult.Result("{\"chunked\":true}") }
        val pipeline = newPipeline(fx, handler)
        val server = startServer(pipeline)
        val env = signEnvelope(fx, requestId = "chunk-req", nonce = "chunk-nonce")
        val reqBytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)
        // build frame
        val frame = ByteArray(4 + reqBytes.size)
        frame[0] = ((reqBytes.size shr 24) and 0xFF).toByte()
        frame[1] = ((reqBytes.size shr 16) and 0xFF).toByte()
        frame[2] = ((reqBytes.size shr 8) and 0xFF).toByte()
        frame[3] = (reqBytes.size and 0xFF).toByte()
        System.arraycopy(reqBytes, 0, frame, 4, reqBytes.size)
        Socket("127.0.0.1", server.boundPort).use { s ->
            val out = s.getOutputStream()
            for (b in frame) {
                out.write(b.toInt() and 0xFF)
                out.flush()
                Thread.sleep(1)
            }
            val resp = readFrame(s)
            assertTrue(str(resp).contains("chunked"))
        }
    }
}
