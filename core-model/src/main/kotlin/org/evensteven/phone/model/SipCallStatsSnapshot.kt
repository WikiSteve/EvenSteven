package org.evensteven.phone.model

/**
 * Live SIP/RTP diagnostic statistics for an active call (zero telemetry, read locally from liblinphone).
 */
data class SipCallStatsSnapshot(
    val remotePeer: String,
    val sipCallId: String,
    val audioCodec: String,
    val audioSampleRateHz: Int,
    val videoCodec: String,
    val encryption: String,
    val downloadKbps: Float,
    val uploadKbps: Float,
    val packetsRecv: Int,
    val packetsSent: Int,
    val bytesRecv: Int,
    val bytesSent: Int,
    val lossRateRxPercent: Float,
    val lossRateTxPercent: Float,
    val discardedPackets: Int,
    val jitterMs: Float,
    val roundTripMs: Float,
    // Negotiated ICE state enum name only (issue #53 attribution, e.g.
    // RelayConnection/HostConnection/ReflexiveConnection/Failed), or
    // "unknown" when the engine cannot report it. Never a candidate
    // address or relay hostname.
    val iceState: String = "unknown",

    // ---- Issue #489 debug event-stream extensions ------------------------
    // Every field below is defaulted and nullable: null means "this engine
    // cannot report it", never a fabricated zero. Fields that already exist
    // above are not re-declared (audioCodec, videoCodec, jitterMs,
    // roundTripMs, downloadKbps/uploadKbps).

    /**
     * Negotiated video direction token: `SEND_RECV`/`SEND_ONLY`/`RECV_ONLY`/
     * `INACTIVE`; null when the engine cannot report it. Linphone fills it from
     * `CallParams.getVideoDirection()`.
     */
    val videoDirection: String? = null,

    /**
     * Renderer/engine frame counters. No pinned engine exposes a frame counter
     * (javap-verified absence in the pinned `CallStats` surface; the other
     * engine shim has no stats JNI), so these stay null. The in-call
     * TextureView watchdog counts frames separately for the debug event stream.
     */
    val framesSent: Long? = null,
    val framesShown: Long? = null,

    /**
     * Video fps sent/shown. Absent from both pinned engines' stats surfaces,
     * so null.
     */
    val videoFpsSent: Float? = null,
    val videoFpsShown: Float? = null,

    /**
     * Aggregate media bitrate in kbit/s across audio+video, both directions,
     * summed from every stream the engine reports. Null when nothing is
     * reported.
     */
    val bitrateKbps: Float? = null,

    /**
     * Cumulative RTP packet loss COUNT (`CallStats.getRtpCumPacketLoss`), as
     * opposed to the loss RATE percentages above. Null when unavailable.
     */
    val packetLoss: Int? = null,

    /** FIR/PLI/keyframe request counter. Not exposed by any pinned engine, so null. */
    val keyframeRequests: Long? = null,

    /**
     * End-to-end delay estimate in ms when an engine can report a distinct
     * one-way figure. No pinned engine can, so null; [roundTripMs] carries RTT.
     */
    val delayMs: Float? = null,

    /** `front`/`back`/`unknown` when the port can classify the active camera; null otherwise. */
    val cameraFacing: String? = null,

    /** Active preview/capture definition when reported (Linphone `Core.currentPreviewVideoDefinition`). */
    val cameraWidth: Int? = null,
    val cameraHeight: Int? = null
)
