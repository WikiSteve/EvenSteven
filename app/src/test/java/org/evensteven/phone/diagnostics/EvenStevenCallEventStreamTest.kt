package org.evensteven.phone.diagnostics

import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventSanitizer
import org.evensteven.remotecontrol.EvenStevenEventSink
import org.evensteven.remotecontrol.EvenStevenFrameStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3 (#489): stats mapper, tick cadence, frame watchdog drive and the debug
 * call-mode switch. Pure JVM - fake clock, recording sink, no Android calls.
 */
class EvenStevenCallEventStreamTest {

    private class RecordingSink : EvenStevenEventSink {
        val events = ArrayList<EvenStevenEvent>()
        override fun emit(event: EvenStevenEvent) {
            events += event
        }
    }

    private var now: Long = 0L

    private fun dispatcher(sink: RecordingSink, enabled: Boolean = true) =
        EvenStevenEventDispatcher(
            sink = sink,
            clock = { now },
            wallClock = { WALL_BASE + now },
            enabled = enabled,
        )

    private fun stream(
        sink: RecordingSink,
        enabled: () -> Boolean = { true },
    ) = EvenStevenCallEventStream(
        dispatcher = dispatcher(sink),
        isEnabled = enabled,
        clock = { now },
        debugBuild = true,
    )

    private fun call(
        phase: CallPhase = CallPhase.ACTIVE,
        connectedAtMs: Long = 0L,
        muted: Boolean = false,
        video: Boolean = false,
        localVideo: Boolean = false,
        remoteVideo: Boolean = false,
        route: AudioRoute = AudioRoute.EARPIECE,
    ) = UnifiedCallInfo(
        callId = "call-1",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Lab SIP",
        remoteNumber = "+15551234567",
        remoteName = "Alice",
        isIncoming = false,
        phase = phase,
        connectedAtMs = connectedAtMs,
        isMuted = muted,
        audioRoute = route,
        isVideoCall = video,
        localVideoEnabled = localVideo,
        remoteVideoEnabled = remoteVideo,
    )

    private fun snapshot(
        audioCodec: String = "opus",
        videoCodec: String = "",
        downloadKbps: Float = 24.5f,
        uploadKbps: Float = 12.0f,
        lossRateRxPercent: Float = 1.6f,
        jitterMs: Float = 8f,
        roundTripMs: Float = 42f,
    ) = SipCallStatsSnapshot(
        remotePeer = "sip:alice@example.org",
        sipCallId = "abc",
        audioCodec = audioCodec,
        audioSampleRateHz = 48_000,
        videoCodec = videoCodec,
        encryption = "SRTP_AES_128",
        downloadKbps = downloadKbps,
        uploadKbps = uploadKbps,
        packetsRecv = 100,
        packetsSent = 90,
        bytesRecv = 10_000,
        bytesSent = 9_000,
        lossRateRxPercent = lossRateRxPercent,
        lossRateTxPercent = 0.2f,
        discardedPackets = 1,
        jitterMs = jitterMs,
        roundTripMs = roundTripMs,
    )

    private fun frameEvents(sink: RecordingSink): List<EvenStevenEvent.Frame> =
        sink.events.filterIsInstance<EvenStevenEvent.Frame>()

    private fun statsEvents(sink: RecordingSink): List<EvenStevenEvent.Stats> =
        sink.events.filterIsInstance<EvenStevenEvent.Stats>()

    // ------------------------------------------------------------------
    // debug call-mode switch (release inert)
    // ------------------------------------------------------------------

    @Test
    fun gate_release_build_is_always_off_whatever_is_stored() {
        assertFalse(EvenStevenEventStreamGate.enabled(debugBuild = false, prefEnabled = true))
        assertFalse(EvenStevenEventStreamGate.enabled(debugBuild = false, prefEnabled = false))
    }

    @Test
    fun gate_debug_build_follows_the_stored_switch_default_on() {
        assertTrue(AppSettings().debugEventStreamEnabled)
        assertTrue(EvenStevenEventStreamGate.enabled(debugBuild = true, prefEnabled = true))
        assertFalse(EvenStevenEventStreamGate.enabled(debugBuild = true, prefEnabled = false))
    }

    // ------------------------------------------------------------------
    // pure stats mapper
    // ------------------------------------------------------------------

    @Test
    fun mapper_unavailable_snapshot_keeps_every_media_field_null() {
        val stats = EvenStevenCallStatsMapper.map(
            snapshot = null,
            context = EvenStevenStatsContext(
                engine = "LINPHONE",
                durationSec = 12L,
                muted = true,
                audioRoute = "EARPIECE",
            ),
        )
        assertEquals("linphone", stats.engine)
        assertEquals(12L, stats.durationSec)
        assertEquals(true, stats.muted)
        assertEquals("earpiece", stats.audioRoute)
        assertNull(stats.videoDirection)
        assertNull(stats.audioCodec)
        assertNull(stats.videoCodec)
        assertNull(stats.bitrateKbps)
        assertNull(stats.packetLoss)
        assertNull(stats.jitterMs)
        assertNull(stats.delayMs)
        assertNull(stats.framesSent)
        assertNull(stats.framesShown)
        assertNull(stats.videoFpsSent)
        assertNull(stats.videoFpsShown)
        assertNull(stats.keyframeRequests)
        assertNull(stats.cameraFacing)
        assertNull(stats.cameraWidth)
        assertNull(stats.cameraHeight)
    }

    @Test
    fun mapper_maps_available_fields_and_keeps_unavailable_ones_null() {
        val stats = EvenStevenCallStatsMapper.map(snapshot(), EvenStevenStatsContext())
        assertEquals("opus", stats.audioCodec)
        // Blank codec is unknown, never an empty string.
        assertNull(stats.videoCodec)
        assertEquals(24.5f, stats.bitrateKbps)
        assertEquals(2, stats.packetLoss) // 1.6 % rounded
        assertEquals(8f, stats.jitterMs)
        assertEquals(42f, stats.delayMs)
        // No pinned engine/SDK exposes these: unavailable stays null.
        assertNull(stats.framesSent)
        assertNull(stats.framesShown)
        assertNull(stats.videoFpsSent)
        assertNull(stats.videoFpsShown)
        assertNull(stats.keyframeRequests)
    }

    @Test
    fun mapper_duration_is_null_before_connect_and_clamped_after() {
        assertNull(EvenStevenCallStatsMapper.durationSeconds(connectedAtMs = 0L, nowWallMs = 10_000L))
        assertEquals(5L, EvenStevenCallStatsMapper.durationSeconds(connectedAtMs = 1_000L, nowWallMs = 6_500L))
        // Clock skew never yields a negative figure or a fabricated one.
        assertEquals(0L, EvenStevenCallStatsMapper.durationSeconds(connectedAtMs = 2_000L, nowWallMs = 1_000L))
    }

    @Test
    fun mapper_labels_are_allowlisted_tokens_only() {
        val stats = EvenStevenCallStatsMapper.map(
            snapshot = null,
            context = EvenStevenStatsContext(
                engine = "Lab Pixel 8 (+1 555 123 4567)",
                audioRoute = "EAR PIECE",
                videoDirection = "SendRecv",
            ),
        )
        // Free text (spaces, number groups) is rejected whole, never trimmed into a label.
        assertNull(stats.engine)
        assertNull(stats.audioRoute)
        assertEquals("sendrecv", stats.videoDirection)
    }

    @Test
    fun account_label_rule_keeps_lab_labels_only() {
        assertEquals("Lab Pixel 8", EvenStevenEventSanitizer.sanitizeLineLabel("Lab Pixel 8", "sip"))
        assertEquals("sip", EvenStevenEventSanitizer.sanitizeLineLabel("Alice's phone", "sip"))
        assertEquals("line", EvenStevenEventSanitizer.sanitizeLineLabel("Alice's phone", "not-a-kind"))
    }

    // ------------------------------------------------------------------
    // cadence planner (fake clock, no scope needed)
    // ------------------------------------------------------------------

    @Test
    fun planner_emits_stats_once_per_second_not_per_tick() {
        val planner = EvenStevenTickPlanner()
        val emits = listOf(0L, 500L, 1000L, 1500L, 2000L, 2600L)
            .map { planner.onTick(it, videoActive = false).emitStats }
        assertEquals(listOf(true, false, true, false, true, false), emits)
    }

    @Test
    fun planner_polls_watchdog_every_500ms_only_while_video_active() {
        val planner = EvenStevenTickPlanner()
        assertFalse(planner.onTick(0L, videoActive = false).pollWatchdog)
        assertTrue(planner.onTick(500L, videoActive = true).pollWatchdog)
        assertFalse(planner.onTick(700L, videoActive = true).pollWatchdog)
        assertTrue(planner.onTick(1000L, videoActive = true).pollWatchdog)
        assertFalse(planner.onTick(1500L, videoActive = false).pollWatchdog)
    }

    @Test
    fun planner_reset_restarts_the_cadence() {
        val planner = EvenStevenTickPlanner()
        assertTrue(planner.onTick(0L, videoActive = false).emitStats)
        assertFalse(planner.onTick(100L, videoActive = false).emitStats)
        planner.reset()
        assertTrue(planner.onTick(200L, videoActive = false).emitStats)
    }

    // ------------------------------------------------------------------
    // stream drive
    // ------------------------------------------------------------------

    @Test
    fun stream_emits_one_stats_per_second_and_queries_the_engine_only_then() {
        val sink = RecordingSink()
        val stream = stream(sink)
        var snapshotQueries = 0
        val info = call(connectedAtMs = 5_000L)

        stream.onCallTick(info, "LINPHONE", { snapshotQueries++; null }, nowMonoMs = 0L, nowWallMs = 10_000L)
        stream.onCallTick(info, "LINPHONE", { snapshotQueries++; null }, nowMonoMs = 500L, nowWallMs = 10_500L)
        stream.onCallTick(info, "LINPHONE", { snapshotQueries++; null }, nowMonoMs = 1000L, nowWallMs = 11_000L)

        assertEquals(2, snapshotQueries)
        val stats = statsEvents(sink)
        assertEquals(2, stats.size)
        assertEquals(5L, stats[0].durationSec)
        assertEquals(6L, stats[1].durationSec)
        assertEquals("linphone", stats[0].engine)
    }

    @Test
    fun toggle_off_silences_the_stream_within_one_tick() {
        val sink = RecordingSink()
        var enabled = true
        val stream = stream(sink, enabled = { enabled })

        now = 0L
        stream.onCallTick(call(), null, { null }, nowMonoMs = 0L, nowWallMs = WALL_BASE)
        assertEquals(1, statsEvents(sink).size)

        enabled = false
        stream.onCallTick(call(), null, { null }, nowMonoMs = 1000L, nowWallMs = WALL_BASE + 1000L)
        stream.onFrame(EvenStevenFrameStream.SHOWN, nowMonoMs = 1000L)
        assertEquals(1, statsEvents(sink).size)

        enabled = true
        stream.onCallTick(call(), null, { null }, nowMonoMs = 2000L, nowWallMs = WALL_BASE + 2000L)
        assertEquals(2, statsEvents(sink).size)
    }

    @Test
    fun watchdog_drive_emits_first_frame_fps_no_frame_and_running_again() {
        val sink = RecordingSink()
        val stream = stream(sink)
        val video = call(video = true, localVideo = true)

        stream.onCallTick(video, null, { null }, nowMonoMs = 0L, nowWallMs = WALL_BASE)
        stream.onFrame(EvenStevenFrameStream.SENT, nowMonoMs = 0L)
        stream.onFrame(EvenStevenFrameStream.SENT, nowMonoMs = 400L)
        stream.onFrame(EvenStevenFrameStream.SENT, nowMonoMs = 800L)

        stream.onCallTick(video, null, { null }, nowMonoMs = 1000L, nowWallMs = WALL_BASE + 1000L)
        stream.onCallTick(video, null, { null }, nowMonoMs = 2800L, nowWallMs = WALL_BASE + 2800L)
        stream.onFrame(EvenStevenFrameStream.SENT, nowMonoMs = 2900L)
        stream.onFrame(EvenStevenFrameStream.SENT, nowMonoMs = 3800L)
        stream.onCallTick(video, null, { null }, nowMonoMs = 3900L, nowWallMs = WALL_BASE + 3900L)

        val frames = frameEvents(sink)
        assertEquals(
            listOf("first_frame", "fps", "no_frame_2s", "running_again", "fps"),
            frames.map { it.kind },
        )
        assertEquals("sent", frames[0].stream)
        assertEquals(2_000L, frames[2].sinceMs)
    }

    @Test
    fun watchdog_stays_quiet_for_audio_only_calls() {
        val sink = RecordingSink()
        val stream = stream(sink)
        val audioOnly = call(video = false)

        stream.onCallTick(audioOnly, null, { null }, nowMonoMs = 0L, nowWallMs = WALL_BASE)
        stream.onFrame(EvenStevenFrameStream.SHOWN, nowMonoMs = 0L)
        stream.onCallTick(audioOnly, null, { null }, nowMonoMs = 3000L, nowWallMs = WALL_BASE + 3000L)

        assertTrue(frameEvents(sink).isEmpty())
    }

    @Test
    fun stream_phase_policy_streams_every_non_idle_phase() {
        assertFalse(EvenStevenCallPhasePolicy.isStreamPhase(CallPhase.IDLE))
        assertFalse(EvenStevenCallPhasePolicy.isStreamPhase(CallPhase.ENDED))
        assertFalse(EvenStevenCallPhasePolicy.isStreamPhase(CallPhase.DISCONNECTING))
        for (phase in CallPhase.entries - setOf(CallPhase.IDLE, CallPhase.ENDED, CallPhase.DISCONNECTING)) {
            assertTrue(phase.name, EvenStevenCallPhasePolicy.isStreamPhase(phase))
        }
    }

    private companion object {
        const val WALL_BASE = 1_700_000_000_000L
    }
}
