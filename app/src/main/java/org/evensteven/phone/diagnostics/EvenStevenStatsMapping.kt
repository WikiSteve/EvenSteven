package org.evensteven.phone.diagnostics

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.remotecontrol.EvenStevenEvent

/**
 * Issue #489: pure mapping from the engine-neutral
 * [SipCallStatsSnapshot] to the debug stream's [EvenStevenEvent.Stats].
 *
 * The snapshot is the single engine boundary: Linphone fills what the pinned
 * SDK exposes, baresip leaves the extensions null. This mapper therefore
 * never invents a value - it only:
 *  - normalizes engine placeholders (blank codec, the em-dash "no codec"
 *    marker Linphone uses) to null,
 *  - fills the frame/fps slots from the in-call renderer watchdog when the
 *    engine itself has no counter (no pinned engine does),
 *  - publishes the RTT in `delay_ms`: the event has exactly one delay slot and
 *    no pinned SDK exposes a distinct one-way delay, so the measured RTT is
 *    the honest value there (jitter stays in its own field).
 *
 * The dispatcher stamps clocks and screen; the returned value carries zeros.
 */
object EvenStevenStatsMapping {

    /** Linphone's placeholder for "no audio payload type". */
    private const val NO_CODEC: String = "\u2014"

    fun toStats(
        snapshot: SipCallStatsSnapshot,
        engine: String? = null,
        durationSec: Long? = null,
        muted: Boolean? = null,
        audioRoute: String? = null,
        framesSent: Long? = null,
        framesShown: Long? = null,
        videoFpsSent: Float? = null,
        videoFpsShown: Float? = null,
    ): EvenStevenEvent.Stats = EvenStevenEvent.Stats(
        tMono = 0L,
        tWall = 0L,
        screen = null,
        engine = engine,
        durationSec = durationSec,
        muted = muted,
        audioRoute = audioRoute,
        videoDirection = snapshot.videoDirection,
        videoCodec = codecOrNull(snapshot.videoCodec),
        audioCodec = codecOrNull(snapshot.audioCodec),
        framesSent = snapshot.framesSent ?: framesSent,
        framesShown = snapshot.framesShown ?: framesShown,
        videoFpsSent = snapshot.videoFpsSent ?: videoFpsSent,
        videoFpsShown = snapshot.videoFpsShown ?: videoFpsShown,
        bitrateKbps = snapshot.bitrateKbps,
        packetLoss = snapshot.packetLoss,
        keyframeRequests = snapshot.keyframeRequests,
        jitterMs = snapshot.jitterMs,
        delayMs = snapshot.delayMs ?: snapshot.roundTripMs.takeIf { it > 0f },
        cameraFacing = snapshot.cameraFacing,
        cameraWidth = snapshot.cameraWidth,
        cameraHeight = snapshot.cameraHeight,
    )

    private fun codecOrNull(value: String): String? =
        value.trim().takeIf { it.isNotEmpty() && it != NO_CODEC }
}
