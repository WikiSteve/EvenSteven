package org.evensteven.remotecontrol

import kotlin.math.roundToInt

/** Which renderer stream a frame observation came from. */
enum class EvenStevenFrameStream {
    /** Local preview texture cadence: frames the camera is producing ("sent"). */
    SENT,

    /** Remote video texture cadence: frames actually rendered ("shown"). */
    SHOWN,
}

/** Pure watchdog output; the Android layer maps these onto [EvenStevenEvent.Frame]. */
sealed interface EvenStevenFrameSignal {
    val stream: EvenStevenFrameStream

    data class FirstFrame(override val stream: EvenStevenFrameStream) : EvenStevenFrameSignal

    /** No texture update for >= the threshold while video is active. */
    data class NoFrame(override val stream: EvenStevenFrameStream, val sinceMs: Long) : EvenStevenFrameSignal

    /** First update after a [NoFrame] signal. */
    data class RunningAgain(override val stream: EvenStevenFrameStream) : EvenStevenFrameSignal

    /** Trailing-window fps estimate, emitted only when the rounded value changes. */
    data class Fps(override val stream: EvenStevenFrameStream, val fps: Float) : EvenStevenFrameSignal
}

/**
 * Fake-clock-testable frame watchdog (issue #489).
 *
 * Fed by `TextureView.SurfaceTextureListener.onSurfaceTextureUpdated` timestamps
 * from the in-call screen (preview -> [EvenStevenFrameStream.SENT],
 * remote -> [EvenStevenFrameStream.SHOWN]). There is no engine frame callback
 * in either pinned SIP SDK, so the renderer is the only true frame evidence.
 *
 * Semantics:
 *  - frames arriving while video is not active are ignored (nothing is
 *    expected on screen, so a quiet texture is not a stall);
 *  - the first frame per stream while active emits [EvenStevenFrameSignal.FirstFrame];
 *  - [tick] emits [EvenStevenFrameSignal.NoFrame] once when a stream that has
 *    framed before has been quiet for >= [noFrameThresholdMs] (edge at exactly
 *    the threshold fires: `>=`);
 *  - the next frame after a stall emits [EvenStevenFrameSignal.RunningAgain];
 *  - [tick] also emits a trailing-window fps estimate when its rounded value
 *    changes.
 */
class EvenStevenFrameWatchdog(
    private val noFrameThresholdMs: Long = DEFAULT_NO_FRAME_MS,
    private val fpsWindowMs: Long = DEFAULT_FPS_WINDOW_MS,
) {

    private val timestamps = HashMap<EvenStevenFrameStream, ArrayDeque<Long>>()
    private val framed = HashSet<EvenStevenFrameStream>()
    private val stalled = HashSet<EvenStevenFrameStream>()
    private val lastReportedFps = HashMap<EvenStevenFrameStream, Int>()
    private val frameCounts = HashMap<EvenStevenFrameStream, Long>()
    private var videoActive: Boolean = false

    /** Turns the watchdog on/off; going inactive clears stall state but keeps history. */
    fun setVideoActive(active: Boolean) {
        videoActive = active
        if (!active) {
            stalled.clear()
            lastReportedFps.clear()
        }
    }

    val isVideoActive: Boolean get() = videoActive

    /** Records one renderer update at [nowMs]; returns the signals it produced. */
    fun onFrame(stream: EvenStevenFrameStream, nowMs: Long): List<EvenStevenFrameSignal> {
        if (!videoActive) return emptyList()
        val out = ArrayList<EvenStevenFrameSignal>(2)
        val deque = timestamps.getOrPut(stream) { ArrayDeque() }
        deque.addLast(nowMs)
        frameCounts[stream] = (frameCounts[stream] ?: 0L) + 1L
        while (deque.isNotEmpty() && nowMs - deque.first() > fpsWindowMs) deque.removeFirst()
        if (framed.add(stream)) out += EvenStevenFrameSignal.FirstFrame(stream)
        if (stalled.remove(stream)) out += EvenStevenFrameSignal.RunningAgain(stream)
        return out
    }

    /** Periodic (ticker-cadence) evaluation: stall edges and fps changes. */
    fun tick(nowMs: Long): List<EvenStevenFrameSignal> {
        if (!videoActive) return emptyList()
        val out = ArrayList<EvenStevenFrameSignal>(4)
        for (stream in EvenStevenFrameStream.entries) {
            val deque = timestamps[stream] ?: continue
            val last = deque.lastOrNull() ?: continue
            if (stream !in stalled && nowMs - last >= noFrameThresholdMs) {
                stalled += stream
                out += EvenStevenFrameSignal.NoFrame(stream, nowMs - last)
            }
            val fps = estimateFps(stream, nowMs) ?: continue
            val rounded = fps.roundToInt()
            if (rounded > 0 && lastReportedFps[stream] != rounded) {
                lastReportedFps[stream] = rounded
                out += EvenStevenFrameSignal.Fps(stream, fps)
            }
        }
        return out
    }

    /**
     * Frames-per-second over the trailing [fpsWindowMs] window, or null with
     * fewer than two samples in it. Needs no tick: pure query for tests.
     */
    fun estimateFps(stream: EvenStevenFrameStream, nowMs: Long): Float? {
        val deque = timestamps[stream] ?: return null
        val window = deque.filter { nowMs - it <= fpsWindowMs }
        if (window.size < 2) return null
        val spanMs = (window.last() - window.first()).toFloat()
        if (spanMs <= 0f) return null
        return (window.size - 1) * 1000f / spanMs
    }

    /** Total active frames observed for [stream] since reset (stats readout). */
    fun frameCount(stream: EvenStevenFrameStream): Long = frameCounts[stream] ?: 0L

    /** Drops all history for one stream (e.g. video stage torn down). */
    fun reset(stream: EvenStevenFrameStream) {
        timestamps.remove(stream)
        framed.remove(stream)
        stalled.remove(stream)
        lastReportedFps.remove(stream)
        frameCounts.remove(stream)
    }

    fun resetAll() {
        timestamps.clear()
        framed.clear()
        stalled.clear()
        lastReportedFps.clear()
        frameCounts.clear()
    }

    companion object {
        const val DEFAULT_NO_FRAME_MS: Long = 2_000L
        const val DEFAULT_FPS_WINDOW_MS: Long = 1_000L
    }
}
