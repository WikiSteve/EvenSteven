package org.evensteven.remotecontrol

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Adversarial (robustness) tests for the #489 W1 loopback transport pipeline/server.
 *
 * These are NEW tests only; RemoteControlTransportTest.kt is untouched. The Ed25519
 * fixture and the client frame helpers mirror RemoteControlTransportTest.kt but are
 * copied privately here so the existing fixture cannot drift under these tests.
 *
 * Server-side facts these tests pin down (see branch feat/issue489-transport-local):
 *  - FrameReadResult.FrameTooLarge / EmptyFrame / TruncatedFrame / EndOfStream all
 *    break that connection loop; only Ok continues the connection.
 *  - The pipeline never throws; malformed JSON -> INVALID_PAYLOAD, handler Error with
 *    a non-schema code -> INTERNAL with the handler message preserved, and a handler
 *    that throws any Throwable -> INTERNAL "handler failed".
 *  - Guard/pipeline/idempotency/nonces/audit are in-memory per instance; a new
 *    pipeline+guard re-executes an identical envelope even if the nonce is a replay
 *    for the old instance (restart semantics, case 9).
 */
class RemoteControlTransportAdversarialTest {

    private val servers = mutableListOf<RemoteControlLoopbackServer>()

    @After
    fun tearDown() {
        for (s in servers) {
            try { s.stop() } catch (_: Throwable) {}
        }
        servers.clear()
    }

    // ------------------------------------------------------------------
    // Fixture (mirrors RemoteControlTransportTest.makeFixture / signEnvelope)
    // ------------------------------------------------------------------

    private class Fixture(
        val keyId: String,
        val privateKey: PrivateKey,
        val publicKeyX509: ByteArray,
        val clock: AtomicLong,
        val maxSkewMs: Long,
    ) {
        val verifier: Ed25519SignatureVerifier =
            Ed25519SignatureVerifier(mapOf(keyId to publicKeyX509))

        fun newGuard(
            nonceTtlMs: Long = 120_000L,
            idempotencyTtlMs: Long = 300_000L,
        ): RemoteControlEnvelopeGuard =
            RemoteControlEnvelopeGuard(
                verifier = verifier,
                clockMs = { clock.get() },
                maxSkewMs = maxSkewMs,
                nonceTtlMs = nonceTtlMs,
                idempotencyTtlMs = idempotencyTtlMs,
            )
    }

    private fun makeFixture(maxSkewMs: Long = 60_000L): Fixture {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        return Fixture(
            keyId = "key-1",
            privateKey = kp.private,
            publicKeyX509 = kp.public.encoded,
            clock = AtomicLong(1_700_000_000_000L),
            maxSkewMs = maxSkewMs,
        )
    }

    private fun signEnvelope(
        fx: Fixture,
        requestId: String = "req-1",
        timestampMs: Long = fx.clock.get(),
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
        return unsigned.copy(signatureBase64 = Base64.getEncoder().encodeToString(sig.sign()))
    }

    private fun newPipeline(
        fx: Fixture,
        guard: RemoteControlEnvelopeGuard,
        audit: RemoteControlAuditRingBuffer,
        handler: RemoteControlRequestHandler,
        clockMs: () -> Long = { fx.clock.get() },
        enabled: () -> Boolean = { true },
        responseCacheTtlMs: Long = 300_000L,
    ): RemoteControlPipeline =
        RemoteControlPipeline(
            guard = guard,
            audit = audit,
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "adversarial-peer",
            enabled = enabled,
            clockMs = clockMs,
            responseCacheTtlMs = responseCacheTtlMs,
        )

    private fun startServer(pipeline: RemoteControlPipeline): RemoteControlLoopbackServer {
        val s = RemoteControlLoopbackServer(pipeline, port = 0)
        assertTrue("loopback server failed to start", s.start())
        servers.add(s)
        return s
    }

    // ------------------------------------------------------------------
    // Client helpers (mirror sendFrame/readFrame from RemoteControlTransportTest)
    // ------------------------------------------------------------------

    private sealed class ReadResult {
        data class Frame(val bytes: ByteArray) : ReadResult()
        object Eof : ReadResult()
    }

    private fun frameWithPayload(payload: ByteArray): ByteArray {
        val frame = ByteArray(4 + payload.size)
        frame[0] = ((payload.size shr 24) and 0xFF).toByte()
        frame[1] = ((payload.size shr 16) and 0xFF).toByte()
        frame[2] = ((payload.size shr 8) and 0xFF).toByte()
        frame[3] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, payload.size)
        return frame
    }

    private fun sendFrame(out: OutputStream, payload: ByteArray) {
        val frame = frameWithPayload(payload)
        out.write(frame, 0, frame.size)
        out.flush()
    }

    /** Reads one frame; returns Eof if the server closed the connection. */
    private fun readFrameOrEof(socket: Socket): ReadResult {
        val input = socket.getInputStream()
        val header = ByteArray(4)
        val headerRead = readFullyOrEof(input, header)
        if (headerRead == 0) return ReadResult.Eof
        if (headerRead < 4) throw AssertionError("partial frame header: $headerRead of 4 bytes")
        val size = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (size == 0) return ReadResult.Frame(ByteArray(0))
        val payload = ByteArray(size)
        val payloadRead = readFullyOrEof(input, payload)
        if (payloadRead < size) throw AssertionError("truncated response frame: $payloadRead of $size")
        return ReadResult.Frame(payload)
    }

    /** Like readFrameOrEof but a socket reset/close also counts as Eof (no hang). */
    private fun readFrameOrEofLenient(socket: Socket): ReadResult =
        try {
            readFrameOrEof(socket)
        } catch (_: SocketException) {
            ReadResult.Eof
        }

    private fun readFullyOrEof(input: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = try {
                input.read(buf, off, buf.size - off)
            } catch (_: SocketTimeoutException) {
                throw AssertionError("socket timed out waiting for bytes ($off/${buf.size})")
            }
            if (n < 0) return off
            off += n
        }
        return off
    }

    private fun readFrame(socket: Socket): ByteArray =
        when (val r = readFrameOrEof(socket)) {
            is ReadResult.Frame -> r.bytes
            ReadResult.Eof -> throw AssertionError("unexpected EOF while reading a response frame")
        }

    private fun request(port: Int, payload: ByteArray): ByteArray {
        val s = Socket("127.0.0.1", port)
        try {
            s.soTimeout = 10_000
            sendFrame(s.getOutputStream(), payload)
            return readFrame(s)
        } finally {
            try { s.close() } catch (_: Throwable) {}
        }
    }

    private fun str(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

    /** Minimal extractor for a top-level string field in the pipeline's flat response. */
    private fun jsonStringField(json: String, key: String): String? {
        val marker = "\"$key\""
        val idx = json.indexOf(marker)
        if (idx < 0) return null
        var i = idx + marker.length
        while (i < json.length && json[i] != ':') i++
        if (i >= json.length) return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        i++
        val sb = StringBuilder()
        while (i < json.length) {
            val c = json[i]
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> {
                    i++
                    if (i >= json.length) return null
                    when (json[i]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 >= json.length) return null
                            sb.append(Integer.parseInt(json.substring(i + 1, i + 5), 16))
                            i += 4
                        }
                        else -> sb.append(json[i])
                    }
                }
                else -> sb.append(c)
            }
            i++
        }
        return null
    }

    private fun frameHeader(declaredLen: Long): ByteArray = byteArrayOf(
        ((declaredLen shr 24) and 0xFF).toByte(),
        ((declaredLen shr 16) and 0xFF).toByte(),
        ((declaredLen shr 8) and 0xFF).toByte(),
        (declaredLen and 0xFF).toByte(),
    )

    // ------------------------------------------------------------------
    // 1. Slow-loris: 2 of 4 header bytes, pause, rest + payload
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun slowLorisPartialHeaderThenCompleteFrameGetsNormalResponse() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "slowloris-1", nonce = "slow-nonce-1")
        val frame = frameWithPayload(RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            out.write(frame, 0, 2) // first 2 of 4 header bytes only
            out.flush()
            Thread.sleep(300)
            out.write(frame, 2, frame.size - 2) // rest of header + payload
            out.flush()

            val json = str(readFrame(s))
            assertTrue("slow-loris frame should get a normal success response, got: $json", json.contains("\"result\""))
            assertTrue(json.contains("pong"))
            assertEquals(1, counter.get())

            // server alive on the SAME connection: a second frame must still work
            val env2 = signEnvelope(fx, requestId = "slowloris-2", nonce = "slow-nonce-2")
            sendFrame(out, RemoteControlEnvelopeJson.encode(env2).toByteArray(Charsets.UTF_8))
            val json2 = str(readFrame(s))
            assertTrue("server should still answer after slow-loris frame, got: $json2", json2.contains("\"result\""))
            assertEquals(2, counter.get())
        }
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 2. Partial frame then abrupt close mid-payload; next client works
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun partialFrameThenAbruptCloseMidPayloadThenNextClientWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        // First connection: header + 10 payload bytes, then abruptly close.
        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val env = signEnvelope(fx, requestId = "trunc-1", nonce = "trunc-nonce-1")
            val frame = frameWithPayload(RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))
            val out = s.getOutputStream()
            out.write(frame, 0, 4 + 10)
            out.flush()
            try { s.setSoLinger(true, 0) } catch (_: Throwable) {} // abrupt RST-style close
            s.close()
        }
        Thread.sleep(200)

        // Next client on a new connection must be served normally.
        val env2 = signEnvelope(fx, requestId = "trunc-2", nonce = "trunc-nonce-2")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env2).toByteArray(Charsets.UTF_8)))
        assertTrue("next client after truncated frame should get a normal response, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 3. Random 1 KiB as a frame payload: structured INVALID_PAYLOAD or EOF,
    //    and the next connection must work.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun garbageOneKiBPayloadIsRejectedStructuredOrEofAndNextConnectionWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val rnd = java.util.Random(489)
        val garbage = ByteArray(1024) { (rnd.nextInt() and 0xFF).toByte() }

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            sendFrame(s.getOutputStream(), garbage)
            when (val r = readFrameOrEofLenient(s)) {
                is ReadResult.Frame -> {
                    val json = str(r.bytes)
                    assertEquals(
                        "garbage frame payload should yield INVALID_PAYLOAD (or EOF), got: $json",
                        "INVALID_PAYLOAD",
                        jsonStringField(json, "code"),
                    )
                    assertNull("malformed payload response should have null requestId", jsonStringField(json, "requestId"))
                }
                ReadResult.Eof -> { /* documented alternative: connection closed */ }
            }
        }

        // Both branches must leave the server usable by a fresh connection.
        val env = signEnvelope(fx, requestId = "garbage-next", nonce = "garbage-next-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after garbage payload should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 4. Header declares 0xFFFFFFFF -> immediate close, no OOM/hang, next conn works
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun headerDeclares0xFFFFFFFFClosesQuicklyAndNextConnectionWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write(frameHeader(0xFFFFFFFFuL.toLong()), 0, 4)
            out.flush()
            val closed = readFrameOrEofLenient(s) is ReadResult.Eof
            assertTrue("server should close the connection on 0xFFFFFFFF header (no hang/OOM), got closed=$closed", closed)
        }

        val env = signEnvelope(fx, requestId = "after-ffff", nonce = "after-ffff-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after 0xFFFFFFFF header should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 5. Header declares exactly 1 MiB + 1 then nothing -> FrameTooLarge path,
    //    no 1 MiB+1 allocation, next conn works.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun headerDeclaresOneMiBPlusOneThenNothingClosesAndNextConnectionWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val tooLarge = RemoteControlFrameCodec.DEFAULT_MAX_FRAME_BYTES.toLong() + 1L
        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write(frameHeader(tooLarge), 0, 4)
            out.flush() // deliberately no payload
            val closed = readFrameOrEofLenient(s) is ReadResult.Eof
            assertTrue("server should close on 1 MiB+1 header via FrameTooLarge, got closed=$closed", closed)
        }

        val env = signEnvelope(fx, requestId = "after-1mib1", nonce = "after-1mib1-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after 1 MiB+1 header should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 6. Concurrent hammer: 16 threads x 10 requests, each on its own connection.
    // ------------------------------------------------------------------

    @Test(timeout = 60_000)
    fun concurrentHammer16ThreadsX10AllSucceedAndCountsMatch() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val audit = RemoteControlAuditRingBuffer()
        val server = startServer(newPipeline(fx, fx.newGuard(), audit, handler))

        val threads = 16
        val perThread = 10
        val total = threads * perThread
        val errors = ConcurrentLinkedQueue<Throwable>()
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        val futures: List<Future<Boolean>> = (0 until threads).map { t ->
            pool.submit(Callable {
                try {
                    for (i in 0 until perThread) {
                        val env = signEnvelope(
                            fx,
                            requestId = "hammer-$t-$i",
                            nonce = "hammer-nonce-$t-$i",
                            action = "session.status",
                            payloadCanonicalJson = "{\"cmd\":\"status\",\"i\":$i}",
                        )
                        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
                        if (!json.contains("\"result\"")) throw AssertionError("hammer $t/$i got: $json")
                    }
                    true
                } catch (e: Throwable) {
                    errors.add(e)
                    false
                }
            })
        }
        val allOk = try {
            futures.all { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertTrue("all hammer tasks should succeed; errors=$errors", allOk && errors.isEmpty())

        assertEquals("handler counter should equal request total", total, counter.get())
        val counts = audit.countsByOutcome()
        assertEquals(
            "audit ACCEPTED should equal request total",
            total.toLong(),
            counts[RemoteControlAuditOutcome.ACCEPTED] ?: 0L,
        )
        assertEquals("audit totalRecorded should equal request total", total.toLong(), audit.totalRecorded)
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 7. Same connection, 50 sequential requests: framing stays in sync.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun sameConnectionFiftySequentialRequestsKeepFramingInSync() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            for (i in 0 until 50) {
                val env = signEnvelope(fx, requestId = "seq-$i", nonce = "seq-nonce-$i")
                sendFrame(out, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))
                val json = str(readFrame(s))
                assertTrue("sequential request $i failed: $json", json.contains("\"result\""))
            }
            assertEquals("handler counter should be 50", 50, counter.get())
        }
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 8. Clock skew boundaries with maxSkewMs = 60_000 (as RemoteControlAppServer).
    //    Guard and pipeline share the same fake clock.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun clockSkewBoundariesAroundPipeline60s() {
        val fx = makeFixture(maxSkewMs = 60_000L)
        val now = fx.clock.get()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val audit = RemoteControlAuditRingBuffer()
        // RemoteControlAppServer constructs the guard with maxSkewMs=60_000 and lets
        // both clocks default to the system clock. Here both are wired to the same
        // fake clock so the boundary is deterministic. The pipeline clock does not
        // drive skew; the guard clock does.
        val guard = fx.newGuard()
        val server = startServer(newPipeline(fx, guard, audit, handler, clockMs = { fx.clock.get() }))

        // now + 59_999 -> inside the +/-60s window
        val before = signEnvelope(fx, requestId = "skew-59999", timestampMs = now + 59_999, nonce = "skew-nonce-59999")
        val jsonBefore = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(before).toByteArray(Charsets.UTF_8)))
        assertTrue("now+59999 should be accepted, got: $jsonBefore", jsonBefore.contains("\"result\""))
        assertEquals(1, counter.get())

        // exactly +60_000 is inclusive (boundary)
        val exact = signEnvelope(fx, requestId = "skew-60000", timestampMs = now + 60_000, nonce = "skew-nonce-60000")
        val jsonExact = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(exact).toByteArray(Charsets.UTF_8)))
        assertTrue("now+60000 should be accepted (inclusive boundary), got: $jsonExact", jsonExact.contains("\"result\""))
        assertEquals(2, counter.get())

        // now + 60_001 -> outside the window -> STALE_TIMESTAMP, handler not called
        val beyond = signEnvelope(fx, requestId = "skew-60001", timestampMs = now + 60_001, nonce = "skew-nonce-60001")
        val jsonBeyond = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(beyond).toByteArray(Charsets.UTF_8)))
        assertEquals("now+60001 should be STALE_TIMESTAMP", "STALE_TIMESTAMP", jsonStringField(jsonBeyond, "code"))
        assertEquals("rejected skew request must not run the handler", 2, counter.get())

        // symmetric past-side boundary: now - 60_001 also rejected
        val past = signEnvelope(fx, requestId = "skew-neg60001", timestampMs = now - 60_001, nonce = "skew-nonce-neg60001")
        val jsonPast = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(past).toByteArray(Charsets.UTF_8)))
        assertEquals("now-60001 should be STALE_TIMESTAMP", "STALE_TIMESTAMP", jsonStringField(jsonPast, "code"))
        assertEquals("rejected past-skew request must not run the handler", 2, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 9. Restart semantics: new in-memory guard/ledger/audit re-executes the
    //    identical envelope (documented MVP behavior, not a crash).
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun restartWithNewGuardReExecutesIdenticalEnvelope() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"restarts\":true}")
        }
        val env = signEnvelope(fx, requestId = "restart-1", nonce = "restart-nonce-1")
        val bytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)

        // Instance A: guard + audit + pipeline + server.
        val auditA = RemoteControlAuditRingBuffer()
        val serverA = startServer(newPipeline(fx, fx.newGuard(), auditA, handler))
        val jsonA = str(request(serverA.boundPort, bytes))
        assertTrue("instance A should accept the envelope, got: $jsonA", jsonA.contains("\"result\""))
        assertEquals(1, counter.get())
        assertEquals("instance A ACCEPTED", 1L, auditA.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED] ?: 0L)
        serverA.stop()

        // Simulated app restart: NEW guard/ledger and NEW audit, same key material
        // and shared handler counter. The envelope is byte-identical (same requestId,
        // nonce, signature, timestamp).
        val auditB = RemoteControlAuditRingBuffer()
        val serverB = startServer(newPipeline(fx, fx.newGuard(), auditB, handler))
        val jsonB = str(request(serverB.boundPort, bytes))
        assertTrue(
            "restart should not crash; identical envelope re-executes (in-memory ledger), got: $jsonB",
            jsonB.contains("\"result\""),
        )
        assertEquals("handler must run twice after in-memory restart", 2, counter.get())
        assertEquals(
            "instance B (fresh ledger) ACCEPTED",
            1L,
            auditB.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED] ?: 0L,
        )
        assertTrue("new server should be running", serverB.isRunning)
    }

    // ------------------------------------------------------------------
    // 10. Handler result > 1 MiB -> writeFrame throws -> conn closed, server alive.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun handlerResultOverOneMiBClosesConnAndServerServesNextRequest() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val bigJson = "{\"pad\":\"" + "x".repeat(RemoteControlFrameCodec.DEFAULT_MAX_FRAME_BYTES + 64) + "\"}"
        val handler = RemoteControlRequestHandler { ctx ->
            counter.incrementAndGet()
            if (ctx.envelope.requestId == "big-1") RemoteControlHandlerResult.Result(bigJson)
            else RemoteControlHandlerResult.Result("{\"small\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val bigEnv = signEnvelope(fx, requestId = "big-1", nonce = "big-nonce-1")
        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            sendFrame(s.getOutputStream(), RemoteControlEnvelopeJson.encode(bigEnv).toByteArray(Charsets.UTF_8))
            // writeFrame throws before writing the oversized response; the conn loop
            // breaks and closes the socket.
            assertTrue(
                "oversized handler result should close the connection (EOF), got: ${readFrameOrEofLenient(s)}",
                readFrameOrEofLenient(s) is ReadResult.Eof,
            )
        }
        assertTrue("server should still be running after oversize write", server.isRunning)

        val smallEnv = signEnvelope(fx, requestId = "small-2", nonce = "small-nonce-2")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(smallEnv).toByteArray(Charsets.UTF_8)))
        assertTrue("next request after oversize result should succeed, got: $json", json.contains("\"small\":true"))
        assertEquals(2, counter.get())
    }

    // ------------------------------------------------------------------
    // 11. UTF-8 multibyte (emoji/CJK) delivered one byte at a time.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun utf8MultibyteSplitOneByteAtATimeIsAcceptedAndCorrect() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val captured = AtomicReference<String>()
        val payload = "{\"msg\":\"héllo ☃ 🚀 你好\",\"emoji\":\"😀\",\"cjk\":\"世界\"}"
        val handler = RemoteControlRequestHandler { ctx ->
            counter.incrementAndGet()
            captured.set(ctx.envelope.payloadCanonicalJson)
            RemoteControlHandlerResult.Result("{\"utf8\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "utf-1", nonce = "utf-nonce-1", payloadCanonicalJson = payload)
        val frame = frameWithPayload(RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 20_000
            val out = s.getOutputStream()
            for (b in frame) {
                out.write(b.toInt() and 0xFF)
                out.flush()
                Thread.sleep(1) // force one byte per TCP write/segment
            }
            val json = str(readFrame(s))
            assertTrue("UTF-8 frame should be accepted, got: $json", json.contains("\"result\""))
            assertTrue(json.contains("\"utf8\":true"))
        }
        assertEquals("handler must receive the exact UTF-8 payload", payload, captured.get())
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 12. Duplicate JSON keys in the wire text: validly signed over the fields,
    //     but the decoder must reject before dispatch.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun duplicateJsonKeysInWireTextAreRejectedBeforeHandler() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"should\":false}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "dup-req", nonce = "dup-nonce")
        val encoded = RemoteControlEnvelopeJson.encode(env)
        // Signature covers the envelope FIELDS (canonicalSigningPayload), not this
        // wire text. Add a duplicate key; the strict decoder must reject it.
        val duplicateWire = encoded.dropLast(1) + ",\"requestId\":\"dup-req\"}"
        assertTrue("duplicate key must actually be present", duplicateWire != encoded)

        val json = str(request(server.boundPort, duplicateWire.toByteArray(Charsets.UTF_8)))
        assertEquals("duplicate keys must be INVALID_PAYLOAD", "INVALID_PAYLOAD", jsonStringField(json, "code"))
        assertNull("malformed response should have null requestId", jsonStringField(json, "requestId"))
        assertEquals("handler must not run for duplicate keys", 0, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 13. timestampMs as a JSON float (1.0 style) must be rejected strictly.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun floatTimestampTextIsRejectedByStrictDecoder() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"should\":false}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val ts = fx.clock.get()
        val env = signEnvelope(fx, requestId = "float-ts", timestampMs = ts, nonce = "float-ts-nonce")
        val encoded = RemoteControlEnvelopeJson.encode(env)
        // Signature is over the Long timestamp; the wire text is deliberately a float.
        val floatWire = encoded.replace("\"timestampMs\":$ts", "\"timestampMs\":$ts.0")
        assertTrue("wire must actually contain a fractional timestamp", floatWire != encoded)

        val json = str(request(server.boundPort, floatWire.toByteArray(Charsets.UTF_8)))
        assertEquals("timestampMs 1.0-style float must be INVALID_PAYLOAD", "INVALID_PAYLOAD", jsonStringField(json, "code"))
        assertEquals("handler must not run for float timestamp", 0, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 14. Handler returns Error with non-schema code "weird" -> INTERNAL,
    //     message preserved.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun handlerErrorWithNonSchemaCodeIsSanitizedToInternalWithMessagePreserved() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val audit = RemoteControlAuditRingBuffer()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Error("weird", "weird-detail")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), audit, handler))

        val env = signEnvelope(fx, requestId = "weird-1", nonce = "weird-nonce-1")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertFalse("handler Error must not return a result field", json.contains("\"result\""))
        assertEquals("non-schema handler code must sanitize to INTERNAL", "INTERNAL", jsonStringField(json, "code"))
        assertEquals("handler message must be preserved", "weird-detail", jsonStringField(json, "message"))
        assertEquals(1, counter.get())
        assertEquals("accepted handler Error is still audited ACCEPTED", 1L, audit.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED] ?: 0L)
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // Additional adversarial cases (beyond the 14 required).
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun handlerThrowingJavaLangErrorIsInternalWithGenericMessage() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            throw Error("boom")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "throw-error", nonce = "throw-error-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertEquals("thrown java.lang.Error must sanitize to INTERNAL", "INTERNAL", jsonStringField(json, "code"))
        assertEquals(
            "pipeline catch-all replaces the thrown message",
            "handler failed",
            jsonStringField(json, "message"),
        )
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    @Test(timeout = 20_000)
    fun zeroLengthFrameClosesConnAndServerServesNextConnection() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write(frameHeader(0L), 0, 4) // empty frame -> EmptyFrame -> close
            out.flush()
            assertTrue(
                "server should close the connection on a zero-length frame, got: ${readFrameOrEofLenient(s)}",
                readFrameOrEofLenient(s) is ReadResult.Eof,
            )
        }

        val env = signEnvelope(fx, requestId = "after-empty", nonce = "after-empty-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after zero-length frame should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }
}