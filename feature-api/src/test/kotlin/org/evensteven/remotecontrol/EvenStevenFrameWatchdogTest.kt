package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvenStevenFrameWatchdogTest {

    private fun watchdog() = EvenStevenFrameWatchdog()

    @Test
    fun first_frame_sent_and_shown_emitted_once_per_stream() {
        val wd = watchdog()
        wd.setVideoActive(true)
        assertEquals(
            listOf(EvenStevenFrameSignal.FirstFrame(EvenStevenFrameStream.SENT)),
            wd.onFrame(EvenStevenFrameStream.SENT, 100)
        )
        assertEquals(
            listOf(EvenStevenFrameSignal.FirstFrame(EvenStevenFrameStream.SHOWN)),
            wd.onFrame(EvenStevenFrameStream.SHOWN, 110)
        )
        assertEquals(emptyList<EvenStevenFrameSignal>(), wd.onFrame(EvenStevenFrameStream.SENT, 200))
        assertEquals(emptyList<EvenStevenFrameSignal>(), wd.onFrame(EvenStevenFrameStream.SHOWN, 210))
    }

    @Test
    fun frames_while_video_inactive_are_ignored() {
        val wd = watchdog()
        wd.setVideoActive(false)
        assertEquals(emptyList<EvenStevenFrameSignal>(), wd.onFrame(EvenStevenFrameStream.SENT, 100))
        wd.setVideoActive(true)
        assertEquals(
            listOf(EvenStevenFrameSignal.FirstFrame(EvenStevenFrameStream.SENT)),
            wd.onFrame(EvenStevenFrameStream.SENT, 101)
        )
    }

    @Test
    fun no_frame_fires_at_exactly_two_seconds_but_not_before() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SHOWN, 1_000)
        assertTrue(wd.tick(2_999).none { it is EvenStevenFrameSignal.NoFrame })
        assertEquals(
            listOf(EvenStevenFrameSignal.NoFrame(EvenStevenFrameStream.SHOWN, 2_000)),
            wd.tick(3_000)
        )
        // edge: exactly 2000 ms after the last frame
        val wd2 = watchdog()
        wd2.setVideoActive(true)
        wd2.onFrame(EvenStevenFrameStream.SHOWN, 0)
        assertEquals(
            listOf(EvenStevenFrameSignal.NoFrame(EvenStevenFrameStream.SHOWN, 2_000)),
            wd2.tick(2_000)
        )
    }

    @Test
    fun no_frame_does_not_repeat_while_still_stalled() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SHOWN, 0)
        assertEquals(1, wd.tick(2_000).count { it is EvenStevenFrameSignal.NoFrame })
        assertEquals(0, wd.tick(5_000).count { it is EvenStevenFrameSignal.NoFrame })
    }

    @Test
    fun running_again_fires_on_first_update_after_stall() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SHOWN, 0)
        wd.tick(2_500)
        assertEquals(
            listOf(EvenStevenFrameSignal.RunningAgain(EvenStevenFrameStream.SHOWN)),
            wd.onFrame(EvenStevenFrameStream.SHOWN, 2_600)
        )
        assertEquals(emptyList<EvenStevenFrameSignal>(), wd.onFrame(EvenStevenFrameStream.SHOWN, 2_700))
    }

    @Test
    fun stream_that_never_framed_does_not_stall() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SENT, 0)
        assertTrue(wd.tick(10_000).none { it.stream == EvenStevenFrameStream.SHOWN })
    }

    @Test
    fun fps_estimated_from_trailing_window_timestamps() {
        val wd = watchdog()
        wd.setVideoActive(true)
        // 10 fps: 100 ms apart, 11 frames within a 1000 ms window
        for (i in 0..10) wd.onFrame(EvenStevenFrameStream.SHOWN, i * 100L)
        assertEquals(10f, wd.estimateFps(EvenStevenFrameStream.SHOWN, 1_000)!!, 0.001f)
        // oldest samples fall out of the window as time advances without frames
        assertEquals(10f, wd.estimateFps(EvenStevenFrameStream.SHOWN, 1_500)!!, 0.001f)
        assertNull(wd.estimateFps(EvenStevenFrameStream.SHOWN, 2_500))
    }

    @Test
    fun tick_emits_fps_only_when_rounded_value_changes() {
        val wd = watchdog()
        wd.setVideoActive(true)
        for (i in 0..10) wd.onFrame(EvenStevenFrameStream.SENT, i * 100L)
        val first = wd.tick(1_000).filterIsInstance<EvenStevenFrameSignal.Fps>()
        assertEquals(1, first.size)
        assertEquals(10f, first.single().fps, 0.001f)
        // same cadence: no repeat
        for (i in 11..20) wd.onFrame(EvenStevenFrameStream.SENT, i * 100L)
        assertEquals(0, wd.tick(2_000).count { it is EvenStevenFrameSignal.Fps })
        // faster cadence: rounded value changes
        for (i in 21..40) wd.onFrame(EvenStevenFrameStream.SENT, 2_000 + i * 20L)
        val faster = wd.tick(2_800).filterIsInstance<EvenStevenFrameSignal.Fps>()
        assertEquals(1, faster.size)
        assertTrue(faster.single().fps > 20f)
    }

    @Test
    fun reset_stream_drops_history() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SENT, 0)
        wd.reset(EvenStevenFrameStream.SENT)
        assertEquals(
            listOf(EvenStevenFrameSignal.FirstFrame(EvenStevenFrameStream.SENT)),
            wd.onFrame(EvenStevenFrameStream.SENT, 10)
        )
    }

    @Test
    fun inactive_video_clears_stall_state_so_a_new_stall_can_fire() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SHOWN, 0)
        assertEquals(1, wd.tick(2_000).count { it is EvenStevenFrameSignal.NoFrame })
        wd.setVideoActive(false)
        wd.setVideoActive(true)
        // still quiet after re-activation: a fresh stall edge is legitimate
        assertEquals(1, wd.tick(5_000).count { it is EvenStevenFrameSignal.NoFrame })
    }

    @Test
    fun inactive_video_never_stalls() {
        val wd = watchdog()
        wd.setVideoActive(true)
        wd.onFrame(EvenStevenFrameStream.SHOWN, 0)
        wd.setVideoActive(false)
        assertEquals(emptyList<EvenStevenFrameSignal>(), wd.tick(5_000))
    }
}
