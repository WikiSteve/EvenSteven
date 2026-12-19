package org.evensteven.phone.diagnostics

import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.TextureView
import org.evensteven.remotecontrol.EvenStevenFrameSignal
import org.evensteven.remotecontrol.EvenStevenFrameStream
import org.evensteven.remotecontrol.EvenStevenFrameWatchdog

/**
 * Issue #489: renderer frame evidence for the debug event stream.
 *
 * No pinned SIP SDK exposes a frame callback, so the two in-call
 * `TextureView`s are the only true frame evidence:
 *  - the local preview texture maps to [EvenStevenFrameStream.SENT] (frames the
 *    camera is producing),
 *  - the remote video texture maps to [EvenStevenFrameStream.SHOWN] (frames
 *    actually rendered).
 *
 * A process-wide singleton on purpose: the textures are fed from the in-call
 * composable while the periodic figures ticker (Track 3, coordinator side)
 * reads [tick]/[fps]/[frameCount] from a different component. One watchdog,
 * no second mechanism. Main thread only - every texture, lifecycle and ticker
 * callback already runs there.
 *
 * Lifecycle:
 *  - [setExpectingFrames] mirrors `showVideoStage && (remote || local video)`;
 *    a quiet texture is only a stall while frames are expected,
 *  - [onPause]/[onResume] suspend and re-arm the watchdog with the activity;
 *    a stall exit after re-arming is the watchdog's `running_again` signal.
 *
 * The signals produced by [tick] are `no_frame_2s` and `fps`; [fps] and
 * [frameCount] are the matching reads for the periodic Stats event.
 */
object EvenStevenFrameObserver {

    const val SCREEN: String = "incall"
    const val KIND_FIRST_FRAME: String = "first_frame"
    const val KIND_NO_FRAME: String = "no_frame_2s"
    const val KIND_RUNNING_AGAIN: String = "running_again"
    const val KIND_FPS: String = "fps"

    private val watchdog = EvenStevenFrameWatchdog()
    private val frameCounts = HashMap<EvenStevenFrameStream, Long>()
    private var expectingFrames = false

    /** Video is on screen: arm the watchdog; disarming drops stall edges but keeps history. */
    fun setExpectingFrames(expecting: Boolean) {
        expectingFrames = expecting
        watchdog.setVideoActive(expecting)
    }

    fun onPause() {
        watchdog.setVideoActive(false)
    }

    fun onResume() {
        watchdog.setVideoActive(expectingFrames)
    }

    /** Total texture updates observed for [stream] since its surface was (re)created. */
    fun frameCount(stream: EvenStevenFrameStream): Long = frameCounts[stream] ?: 0L

    /** Trailing-window fps estimate for the Stats event, or null with too few samples. */
    fun fps(stream: EvenStevenFrameStream, nowMs: Long = now()): Float? =
        watchdog.estimateFps(stream, nowMs)

    /** Ticker hook (Track 3): emits stall edges and fps changes, if any. */
    fun tick(nowMs: Long = now()) {
        watchdog.tick(nowMs).forEach(::emitSignal)
    }

    /** Listener to attach to the preview ([SENT]) or remote ([SHOWN]) TextureView. */
    fun listener(stream: EvenStevenFrameStream): TextureView.SurfaceTextureListener =
        object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                resetStream(stream)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                resetStream(stream)
                // Same ownership as the default TextureView behavior: release it.
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                val now = now()
                frameCounts[stream] = (frameCounts[stream] ?: 0L) + 1L
                watchdog.onFrame(stream, now).forEach(::emitSignal)
            }
        }

    private fun now(): Long = SystemClock.elapsedRealtime()

    private fun resetStream(stream: EvenStevenFrameStream) {
        watchdog.reset(stream)
        frameCounts.remove(stream)
    }

    private fun emitSignal(signal: EvenStevenFrameSignal) {
        val dispatcher = EvenStevenEvents.dispatcher
        when (signal) {
            is EvenStevenFrameSignal.FirstFrame ->
                dispatcher.frame(signal.stream, KIND_FIRST_FRAME, screen = SCREEN)

            is EvenStevenFrameSignal.NoFrame ->
                dispatcher.frame(signal.stream, KIND_NO_FRAME, sinceMs = signal.sinceMs, screen = SCREEN)

            is EvenStevenFrameSignal.RunningAgain ->
                dispatcher.frame(signal.stream, KIND_RUNNING_AGAIN, screen = SCREEN)

            is EvenStevenFrameSignal.Fps ->
                dispatcher.frame(signal.stream, KIND_FPS, fps = signal.fps, screen = SCREEN)
        }
    }
}
