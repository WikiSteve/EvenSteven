package org.evensteven.remotecontrol

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.ArrayList
import java.util.List
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM transport pipeline + loopback socket server for remote control.
 * Zero android.* imports.
 */

fun interface RemoteControlRequestHandler {
    fun handle(context: RemoteControlRequestContext): RemoteControlHandlerResult
}

data class RemoteControlRequestContext(
    val envelope: RemoteControlEnvelope,
    val transport: RemoteControlTransport,
    val peerLabel: String,
)

sealed class RemoteControlHandlerResult {
    data class Result(val resultJson: String) : RemoteControlHandlerResult()
    data class Error(val code: String, val message: String) : RemoteControlHandlerResult()
}

private data class CacheEntry(val bytes: ByteArray, val expiresAtMs: Long)

/** PR #502 api-schema `errorBody.code` enum. */
private val SCHEMA_ERROR_CODES = setOf(
    "AUTH_REFUSED", "REPLAY_REFUSED", "STALE_TIMESTAMP", "IDEMPOTENCY_CONFLICT",
    "REF_NOT_FOUND", "NOT_VISIBLE", "NOT_ENABLED", "EMERGENCY_NUMBER_BLOCKED",
    "INVALID_PAYLOAD", "UNSUPPORTED_ACTION", "SESSION_IDLE_CLOSED", "INTERNAL",
)

class RemoteControlPipeline(
    private val guard: RemoteControlEnvelopeGuard,
    private val audit: RemoteControlAuditRingBuffer,
    private val handler: RemoteControlRequestHandler,
    private val transport: RemoteControlTransport,
    private val peerLabel: String,
    private val enabled: () -> Boolean = { true },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val responseCacheTtlMs: Long = 300_000L,
    private val responseCacheMaxEntries: Int = 256,
    private val responseCacheMaxBytes: Long = 16L * 1024 * 1024, // 16 MiB
) {
    private val cacheLock = Any()
    private val cacheOrder = java.util.ArrayDeque<String>()
    private val cache = LinkedHashMap<String, CacheEntry>()
    /** Track sum of cached entry sizes for byte-budget eviction. */
    @Volatile
    private var cachedBytes: Long = 0L
    /** Flood-throttle: record REJECTED_MALFORMED at most once per 10s (pipeline clockMs). */
    @Volatile
    private var lastMalformedRecorded: Long = 0L

    /**
     * Handles one request's JSON bytes and returns response JSON bytes.
     * Never throws.
     */
    fun handleRequestJson(requestBytes: ByteArray): ByteArray {
        val started = clockMs()
        return try {
            // 1. strict UTF-8 decode (invalid UTF-8 routes to the same
            // throttled malformed+audit branch as malformed JSON — ccpump #510 D2)
            val text = try {
                decodeUtf8Strict(requestBytes)
            } catch (_: Exception) {
                null
            }
            val env = text?.let { RemoteControlEnvelopeJson.decode(it) }
            if (env == null) {
                val end = clockMs()
                // Flood-throttle: only record REJECTED_MALFORMED once per 10s.
                val now = clockMs()
                if (lastMalformedRecorded == 0L || (now - lastMalformedRecorded) >= 10_000L) {
                    lastMalformedRecorded = now
                    audit.record(
                        timestampMs = end,
                        requestId = "",
                        keyId = "",
                        transport = transport,
                        action = "",
                        outcome = RemoteControlAuditOutcome.REJECTED_MALFORMED,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                }
                val resp = RemoteControlEnvelopeJson.encodeResponse(
                    id = null,
                    ok = false,
                    resultJson = null,
                    errorCode = "INVALID_PAYLOAD",
                    errorMessage = "malformed",
                )
                return resp.toByteArray(StandardCharsets.UTF_8)
            }

            // 2. enabled check (before guard, don't burn nonce)
            if (!enabled()) {
                val end = clockMs()
                audit.record(
                    timestampMs = end,
                    requestId = env.requestId,
                    keyId = env.keyId,
                    transport = transport,
                    action = env.action,
                    outcome = RemoteControlAuditOutcome.REJECTED_DISABLED,
                    durationMs = (end - started).coerceAtLeast(0),
                )
                val resp = RemoteControlEnvelopeJson.encodeResponse(
                    id = env.requestId,
                    ok = false,
                    resultJson = null,
                    errorCode = "SESSION_IDLE_CLOSED",
                    errorMessage = "disabled",
                )
                return resp.toByteArray(StandardCharsets.UTF_8)
            }

            // 3. guard
            val outcome = guard.evaluate(env)
            val endForAudit: () -> Long = { clockMs() }

            when (outcome) {
                is GuardOutcome.Accepted -> {
                    var handlerResult: RemoteControlHandlerResult
                    var threw = false
                    try {
                        handlerResult = handler.handle(
                            RemoteControlRequestContext(env, transport, peerLabel)
                        )
                    } catch (_: Throwable) {
                        threw = true
                        handlerResult = RemoteControlHandlerResult.Error("INTERNAL", "handler failed")
                    }
                    val respBytes: ByteArray
                    val ok: Boolean
                    val errorCode: String?
                    val errorMessage: String?
                    val resultJson: String?
                    when (handlerResult) {
                        is RemoteControlHandlerResult.Result -> {
                            ok = true
                            resultJson = handlerResult.resultJson
                            errorCode = null
                            errorMessage = null
                        }
                        is RemoteControlHandlerResult.Error -> {
                            ok = false
                            resultJson = null
                            // Handler codes must be schema errorBody enum values;
                            // anything else collapses to INTERNAL (message kept).
                            errorCode = handlerResult.code.takeIf { it in SCHEMA_ERROR_CODES }
                                ?: "INTERNAL"
                            errorMessage = handlerResult.message
                        }
                    }
                    val respStr = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = ok,
                        resultJson = resultJson,
                        errorCode = errorCode,
                        errorMessage = errorMessage,
                    )
                    respBytes = respStr.toByteArray(StandardCharsets.UTF_8)
                    val end = clockMs()
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.ACCEPTED,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    // cache after dispatch
                    cacheResponse(cacheKey(env.keyId, env.requestId), respBytes, clockMs())
                    return respBytes
                }

                is GuardOutcome.DuplicateIdempotent -> {
                    val cached = getCached(cacheKey(env.keyId, env.requestId), clockMs())
                    val end = clockMs()
                    if (cached != null) {
                        audit.record(
                            timestampMs = end,
                            requestId = env.requestId,
                            keyId = env.keyId,
                            transport = transport,
                            action = env.action,
                            outcome = RemoteControlAuditOutcome.DUPLICATE_IDEMPOTENT,
                            durationMs = (end - started).coerceAtLeast(0),
                        )
                        return cached
                    }
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.DUPLICATE_IDEMPOTENT,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "IDEMPOTENCY_CONFLICT",
                        errorMessage = "duplicate request, cached response expired",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }

                is GuardOutcome.IdempotencyConflict -> {
                    val end = clockMs()
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.REJECTED_CONFLICT,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "IDEMPOTENCY_CONFLICT",
                        errorMessage = "idempotency_conflict",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }

                is GuardOutcome.RejectedInvalidSignature -> {
                    val end = clockMs()
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.REJECTED_SIGNATURE,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "AUTH_REFUSED",
                        errorMessage = "invalid_signature",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }

                is GuardOutcome.RejectedTimestampSkew -> {
                    val end = clockMs()
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.REJECTED_SKEW,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "STALE_TIMESTAMP",
                        errorMessage = "timestamp_skew",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }

                is GuardOutcome.RejectedNonceReplay -> {
                    val end = clockMs()
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.REJECTED_REPLAY,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "REPLAY_REFUSED",
                        errorMessage = "nonce_replay",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }

                is GuardOutcome.RejectedEmergencyNumber -> {
                    val end = clockMs()
                    audit.record(
                        timestampMs = end,
                        requestId = env.requestId,
                        keyId = env.keyId,
                        transport = transport,
                        action = env.action,
                        outcome = RemoteControlAuditOutcome.REJECTED_EMERGENCY,
                        durationMs = (end - started).coerceAtLeast(0),
                    )
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "EMERGENCY_NUMBER_BLOCKED",
                        errorMessage = "emergency_number",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }

                is GuardOutcome.RejectedInvalidEnvelope -> {
                    val end = clockMs()
                    // Flood-throttle: only record REJECTED_MALFORMED once per 10s.
                    val now = clockMs()
                    if (lastMalformedRecorded == 0L || (now - lastMalformedRecorded) >= 10_000L) {
                        lastMalformedRecorded = now
                        audit.record(
                            timestampMs = end,
                            requestId = env.requestId,
                            keyId = env.keyId,
                            transport = transport,
                            action = env.action,
                            outcome = RemoteControlAuditOutcome.REJECTED_MALFORMED,
                            durationMs = (end - started).coerceAtLeast(0),
                        )
                    }
                    val resp = RemoteControlEnvelopeJson.encodeResponse(
                        id = env.requestId,
                        ok = false,
                        resultJson = null,
                        errorCode = "INVALID_PAYLOAD",
                        errorMessage = "malformed",
                    )
                    return resp.toByteArray(StandardCharsets.UTF_8)
                }
            }
        } catch (_: Throwable) {
            try {
                val resp = RemoteControlEnvelopeJson.encodeResponse(
                    id = null,
                    ok = false,
                    resultJson = null,
                    errorCode = "INVALID_PAYLOAD",
                    errorMessage = "malformed",
                )
                return resp.toByteArray(StandardCharsets.UTF_8)
            } catch (_: Throwable) {
                return RemoteControlEnvelopeJson.encodeResponse(
                    id = null,
                    ok = false,
                    resultJson = null,
                    errorCode = "INTERNAL",
                    errorMessage = "internal error",
                ).toByteArray(StandardCharsets.UTF_8)
            }
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
        decoder.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        decoder.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val bb = java.nio.ByteBuffer.wrap(bytes)
        val cb = decoder.decode(bb)
        return cb.toString()
    }

    // Per-key response cache (#510 defect 3): documented ledger is
    // (keyId, requestId), never requestId alone across enrolled keys.
    private fun cacheKey(keyId: String, requestId: String): String =
        keyId.length.toString() + ":" + keyId + "|" + requestId

    private fun cacheResponse(requestId: String, bytes: ByteArray, now: Long) {
        val entrySize = bytes.size.toLong()
        synchronized(cacheLock) {
            // evict expired
            val it = cacheOrder.iterator()
            while (it.hasNext()) {
                val k = it.next()
                val e = cache[k]
                if (e != null && e.expiresAtMs <= now) {
                    cache.remove(k)
                    it.remove()
                    cachedBytes -= e.bytes.size.toLong()
                }
            }
            // FIFO evict until under both entry count and byte budget
            while (
                cache.size >= responseCacheMaxEntries ||
                cachedBytes + entrySize > responseCacheMaxBytes
            ) {
                val k = cacheOrder.pollFirst() ?: break
                val evicted = cache.remove(k) ?: continue
                cachedBytes -= evicted.bytes.size.toLong()
            }
            cache.remove(requestId)?.let { cachedBytes -= it.bytes.size.toLong() }
            cache[requestId] = CacheEntry(bytes.copyOf(), now + responseCacheTtlMs)
            cachedBytes += entrySize
            // ensure order uniqueness
            cacheOrder.remove(requestId)
            cacheOrder.addLast(requestId)
        }
    }

    private fun getCached(requestId: String, now: Long): ByteArray? {
        synchronized(cacheLock) {
            val e = cache[requestId] ?: return null
            if (e.expiresAtMs <= now) {
                // expired; remove (keep byte budget accurate - ccpump #510 defect 10)
                cache.remove(requestId)
                cacheOrder.remove(requestId)
                cachedBytes -= e.bytes.size.toLong()
                return null
            }
            return e.bytes.copyOf()
        }
    }
}

class RemoteControlLoopbackServer(
    private val pipeline: RemoteControlPipeline,
    private val port: Int = 8477,
    private val maxFrameBytes: Int = RemoteControlFrameCodec.DEFAULT_MAX_FRAME_BYTES,
) {
    private var acceptThread: Thread? = null

    /** Maximum concurrent client connections the loopback server will accept. */
    private val MAX_CONCURRENT_CONNECTIONS = 32

    /**
     * Semaphore capping concurrent accepted client connections at [MAX_CONCURRENT_CONNECTIONS].
     * When the cap is reached, new accepting connections are immediately closed.
     */
    private val acceptedSemaphore = java.util.concurrent.Semaphore(MAX_CONCURRENT_CONNECTIONS, false)

    /**
     * Maximum socket read timeout in milliseconds (30 seconds).
     * Over-cap accept will immediately close the socket.
     */
    private val MAX_SO_TIMEOUT_MS = 30_000

    private val running = AtomicBoolean(false)
    private var listener: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Socket>()

    @Volatile
    private var _boundPort: Int = -1

    val boundPort: Int
        get() = _boundPort

    val isRunning: Boolean
        get() = running.get()

    fun start(): Boolean {
        if (running.get()) return true
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            listener = ss
            _boundPort = ss.localPort
            running.set(true)
            val t = Thread({
                acceptLoop(ss)
            }, "rc-loopback-accept")
            t.isDaemon = true
            acceptThread = t
            t.start()
            true
        } catch (_: Throwable) {
            try { listener?.close() } catch (_: Throwable) {}
            listener = null
            _boundPort = -1
            running.set(false)
            false
        }
    }

    /**
     * Accepts incoming connections up to [MAX_CONCURRENT_CONNECTIONS].
     * Connections beyond the cap are accepted then immediately closed.
     * Socket read timeout is [MAX_SO_TIMEOUT_MS] (30s).
     */
    private fun acceptLoop(ss: ServerSocket) {
        // Loop condition: exit if running false OR the listener was replaced/stale.
        // This prevents a thread from a previous start() from spinning on a
        // closed socket if start() was called again on the same instance.
        while (running.get() && listener === ss) {
            try {
                val client = ss.accept()
                // Cap concurrent connections: if at capacity, close immediately.
                if (!acceptedSemaphore.tryAcquire()) {
                    try { client.close() } catch (_: Throwable) {}
                    continue
                }
                try { client.soTimeout = MAX_SO_TIMEOUT_MS } catch (_: Throwable) {}
                clients.add(client)
                val t = Thread({ handleClient(client) }, "rc-loopback-conn")
                t.isDaemon = true
                t.start()
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (running.get()) {
                when (val r = RemoteControlFrameCodec.readFrame(input, maxFrameBytes)) {
                    is RemoteControlFrameCodec.FrameReadResult.Ok -> {
                        val resp = pipeline.handleRequestJson(r.bytes)
                        try {
                            RemoteControlFrameCodec.writeFrame(output, resp, maxFrameBytes)
                        } catch (_: Throwable) {
                            break
                        }
                    }
                    is RemoteControlFrameCodec.FrameReadResult.EndOfStream -> {
                        break
                    }
                    else -> {
                        break
                    }
                }
            }
        } catch (_: Throwable) {
            // close conn only
        } finally {
            // Release the semaphore slot when the client disconnects.
            acceptedSemaphore.release()
            clients.remove(socket)
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    fun stop() {
        if (!running.get() && listener == null) {
            // idempotent
            running.set(false)
            _boundPort = -1
            return
        }
        running.set(false)
        try { listener?.close() } catch (_: Throwable) {}
        for (c in clients) {
            try { c.close() } catch (_: Throwable) {}
        }
        clients.clear()
        try { acceptThread?.join(1000) } catch (_: Throwable) {}
        acceptThread = null
        listener = null
        _boundPort = -1
    }
}
