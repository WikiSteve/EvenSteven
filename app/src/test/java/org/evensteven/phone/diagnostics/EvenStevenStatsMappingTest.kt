package org.evensteven.phone.diagnostics

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #489 T2: snapshot -> Stats mapping keeps "unavailable" distinct from a real zero. */
class EvenStevenStatsMappingTest {

    private fun snapshot(
        audioCodec: String = "opus",
        videoCodec: String = "",
        jitterMs: Float = 4f,
        roundTripMs: Float = 60f,
        delayMs: Float? = null,
        bitrateKbps: Float? = null,
        packetLoss: Int? = null,
        videoDirection: String? = null,
        framesSent: Long? = null,
        framesShown: Long? = null,
        videoFpsSent: Float? = null,
        videoFpsShown: Float? = null,
        cameraFacing: String? = null,
        cameraWidth: Int? = null,
        cameraHeight: Int? = null,
    ) = SipCallStatsSnapshot(
        remotePeer = "sip:peer@example.invalid",
        sipCallId = "call-1",
        audioCodec = audioCodec,
        audioSampleRateHz = 48000,
        videoCodec = videoCodec,
        encryption = "None",
        downloadKbps = 30f,
        uploadKbps = 20f,
        packetsRecv = 100,
        packetsSent = 90,
        bytesRecv = 1000,
        bytesSent = 900,
        lossRateRxPercent = 0f,
        lossRateTxPercent = 0f,
        discardedPackets = 0,
        jitterMs = jitterMs,
        roundTripMs = roundTripMs,
        delayMs = delayMs,
        bitrateKbps = bitrateKbps,
        packetLoss = packetLoss,
        videoDirection = videoDirection,
        framesSent = framesSent,
        framesShown = framesShown,
        videoFpsSent = videoFpsSent,
        videoFpsShown = videoFpsShown,
        cameraFacing = cameraFacing,
        cameraWidth = cameraWidth,
        cameraHeight = cameraHeight,
    )

    @Test
    fun placeholderCodecsBecomeNull() {
        val stats = EvenStevenStatsMapping.toStats(snapshot(audioCodec = "\u2014", videoCodec = ""))
        assertNull(stats.audioCodec)
        assertNull(stats.videoCodec)
    }

    @Test
    fun realCodecsSurvive() {
        val stats = EvenStevenStatsMapping.toStats(snapshot(audioCodec = "opus", videoCodec = "VP8"))
        assertEquals("opus", stats.audioCodec)
        assertEquals("VP8", stats.videoCodec)
    }

    @Test
    fun watchdogFillsFrameSlotsWhenEngineHasNoCounter() {
        val stats = EvenStevenStatsMapping.toStats(
            snapshot(),
            framesSent = 12L,
            framesShown = 7L,
            videoFpsSent = 30f,
            videoFpsShown = 29.5f,
        )
        assertEquals(12L, stats.framesSent)
        assertEquals(7L, stats.framesShown)
        assertEquals(30f, stats.videoFpsSent)
        assertEquals(29.5f, stats.videoFpsShown)
    }

    @Test
    fun engineCountersWinOverWatchdogFallback() {
        val stats = EvenStevenStatsMapping.toStats(
            snapshot(framesSent = 99L, videoFpsShown = 15f),
            framesSent = 12L,
            videoFpsShown = 29.5f,
        )
        assertEquals(99L, stats.framesSent)
        assertEquals(15f, stats.videoFpsShown)
    }

    @Test
    fun rttFillsTheOnlyDelaySlotWhenNoOneWayDelay() {
        assertEquals(60f, EvenStevenStatsMapping.toStats(snapshot()).delayMs)
        assertEquals(12f, EvenStevenStatsMapping.toStats(snapshot(delayMs = 12f)).delayMs)
    }

    @Test
    fun zeroRttIsWithheldNotShownAsZeroDelay() {
        assertNull(EvenStevenStatsMapping.toStats(snapshot(roundTripMs = 0f)).delayMs)
    }

    @Test
    fun extensionFieldsPassThroughVerbatim() {
        val stats = EvenStevenStatsMapping.toStats(
            snapshot(
                videoDirection = "SEND_RECV",
                bitrateKbps = 50f,
                packetLoss = 3,
                cameraFacing = "front",
                cameraWidth = 640,
                cameraHeight = 480,
            )
        )
        assertEquals("SEND_RECV", stats.videoDirection)
        assertEquals(50f, stats.bitrateKbps)
        assertEquals(3, stats.packetLoss)
        assertEquals("front", stats.cameraFacing)
        assertEquals(640, stats.cameraWidth)
        assertEquals(480, stats.cameraHeight)
    }
}
