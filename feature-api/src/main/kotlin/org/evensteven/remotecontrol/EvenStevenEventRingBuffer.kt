package org.evensteven.remotecontrol

/**
 * Where formatted events go. The Android emitter writes one logcat line per
 * event; tests use an in-memory recording sink. Implementations must be fast
 * and must never do file or network I/O (the event stream is memory/logcat
 * only by policy).
 */
fun interface EvenStevenEventSink {
    fun emit(event: EvenStevenEvent)
}

/** Sink that drops everything; the default in release-inert contexts and tests. */
object EvenStevenNoOpEventSink : EvenStevenEventSink {
    override fun emit(event: EvenStevenEvent) = Unit
}

/**
 * Thread-safe bounded FIFO of recent events, modeled on
 * [RemoteControlAuditRingBuffer] (issue #489): fixed capacity, oldest entry
 * evicted first, cumulative total that survives eviction, deterministic
 * one-line canonical JSON export, and no sensitive field in the model.
 */
class EvenStevenEventRingBuffer(val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity >= 1) { "capacity must be >= 1 (got $capacity)" }
    }

    private val lock = Any()
    private val ring = ArrayDeque<EvenStevenEvent>(capacity)
    private var totalRecordedCounter: Long = 0L

    val size: Int
        get() = synchronized(lock) { ring.size }

    val totalRecorded: Long
        get() = synchronized(lock) { totalRecordedCounter }

    fun record(event: EvenStevenEvent): EvenStevenEvent = synchronized(lock) {
        if (ring.size == capacity) ring.removeFirst()
        ring.addLast(event)
        totalRecordedCounter++
        event
    }

    fun snapshot(): List<EvenStevenEvent> = synchronized(lock) {
        java.util.Collections.unmodifiableList(java.util.ArrayList(ring))
    }

    fun clear() = synchronized(lock) {
        ring.clear()
    }

    /**
     * `{"schemaVersion":1,"capacity":N,"totalRecorded":M,"events":[<event>,...]}`
     * with events oldest-to-newest, each formatted by [EvenStevenEventJson].
     */
    fun toCanonicalJson(): String = synchronized(lock) {
        val sb = StringBuilder(INITIAL_JSON_CAPACITY)
        sb.append("{\"schemaVersion\":1,\"capacity\":").append(capacity)
        sb.append(",\"totalRecorded\":").append(totalRecordedCounter)
        sb.append(",\"events\":[")
        var first = true
        for (event in ring) {
            if (!first) sb.append(',')
            first = false
            sb.append(EvenStevenEventJson.toJson(event))
        }
        sb.append("]}")
        sb.toString()
    }

    /** Sink adapter so the ring can receive events directly from an emitter. */
    fun asSink(): EvenStevenEventSink = EvenStevenEventSink { record(it) }

    companion object {
        /** One page of evidence; same default retention as the audit ring. */
        const val DEFAULT_CAPACITY: Int = 256

        private const val INITIAL_JSON_CAPACITY: Int = 512
    }
}

/**
 * Debug-only emitter core (issue #489): builds sanitized events, stamps the
 * caller's clocks and forwards each one to [sink] exactly once. When
 * [enabled] is false every method returns early with zero emissions - this is
 * the release-inert seam (the Android layer flips it from `BuildConfig.DEBUG`).
 *
 * Pure JVM and thread-safe: no android.* types, no I/O. Clocks are injected
 * lambdas so tests are deterministic.
 */
class EvenStevenEventDispatcher(
    private val sink: EvenStevenEventSink,
    private val clock: () -> Long = { 0L },
    private val wallClock: () -> Long = { 0L },
    enabled: Boolean = true,
) {

    @Volatile
    var enabled: Boolean = enabled

    private val lock = Any()

    /** Stamps and emits [event] once; returns the emitted copy, or null when disabled. */
    fun emit(event: EvenStevenEvent): EvenStevenEvent? {
        if (!enabled) return null
        val stamped = event.withTimestamps(clock(), wallClock())
        synchronized(lock) {
            if (!enabled) return null
            sink.emit(stamped)
        }
        return stamped
    }

    fun press(
        tag: String,
        screen: String? = null,
        before: String? = null,
        after: String? = null,
        key: String? = null,
    ): EvenStevenEvent? = emit(
        EvenStevenEvent.Press(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            tag = EvenStevenEventSanitizer.sanitizeTag(tag),
            before = before?.let { EvenStevenEventSanitizer.sanitizeText(it) },
            after = after?.let { EvenStevenEventSanitizer.sanitizeText(it) },
            key = key,
        )
    )

    fun text(
        kind: String,
        text: String,
        screen: String? = null,
    ): EvenStevenEvent? = emit(
        EvenStevenEvent.Text(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            kind = kind,
            text = EvenStevenEventSanitizer.sanitizeText(text),
        )
    )

    fun callState(
        phase: String,
        previousPhase: String? = null,
        changed: String? = null,
        reason: String? = null,
        engine: String? = null,
        screen: String? = null,
    ): EvenStevenEvent? = emit(
        EvenStevenEvent.CallState(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            phase = phase,
            previousPhase = previousPhase,
            changed = changed,
            reason = reason?.let { EvenStevenEventSanitizer.sanitizeText(it, maxLength = 48) },
            engine = engine,
        )
    )

    fun stats(
        stats: EvenStevenEvent.Stats,
        screen: String? = null,
    ): EvenStevenEvent? = emit(
        stats.copy(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            engine = stats.engine,
            audioRoute = stats.audioRoute,
            videoCodec = stats.videoCodec?.let { EvenStevenEventSanitizer.sanitizeText(it, 32) },
            audioCodec = stats.audioCodec?.let { EvenStevenEventSanitizer.sanitizeText(it, 32) },
            cameraFacing = stats.cameraFacing,
        )
    )

    fun frame(
        stream: EvenStevenFrameStream,
        kind: String,
        fps: Float? = null,
        sinceMs: Long? = null,
        screen: String? = null,
    ): EvenStevenEvent? = emit(
        EvenStevenEvent.Frame(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            stream = when (stream) {
                EvenStevenFrameStream.SENT -> "sent"
                EvenStevenFrameStream.SHOWN -> "shown"
            },
            kind = kind,
            fps = fps,
            sinceMs = sinceMs,
        )
    )

    fun audioRoute(
        requested: String? = null,
        playback: String? = null,
        capture: String? = null,
        screen: String? = null,
    ): EvenStevenEvent? = emit(
        EvenStevenEvent.AudioRoute(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            requested = requested,
            playback = playback,
            capture = capture,
        )
    )

    fun mic(
        muted: Boolean,
        available: Boolean? = null,
        screen: String? = null,
    ): EvenStevenEvent? = emit(
        EvenStevenEvent.Mic(
            tMono = 0L,
            tWall = 0L,
            screen = screen,
            muted = muted,
            available = available,
        )
    )
}
