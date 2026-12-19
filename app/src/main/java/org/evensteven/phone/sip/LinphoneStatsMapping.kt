package org.evensteven.phone.sip

/**
 * Issue #489: pure, SDK-free mapping helpers for the debug event-stream
 * extensions of [org.evensteven.phone.model.SipCallStatsSnapshot].
 *
 * Everything here takes primitives or already-extracted SDK values so it is
 * unit-testable on the JVM without liblinphone. [LinphoneEngine.getCallStats]
 * is the only caller; it stays a thin extraction layer over these functions.
 *
 * Availability contract: a null result means "the pinned engine cannot
 * report this", never a zero-filled guess. Only values that javap confirms in
 * the pinned Linphone SDK 5.4.129 (`CallParams.getVideoDirection()`,
 * `CallStats.getRtpCumPacketLoss()`, `Call.videoStats`,
 * `Core.currentPreviewVideoDefinition()`, `Core.getVideoDevice()`) are read.
 */
internal object LinphoneStatsMapping {

    /**
     * `MediaDirection` enum name -> stable upper-snake token understood by the
     * event stream. `Invalid` and unknown names are withheld (null) rather
     * than echoed as if negotiated.
     */
    fun directionToken(enumName: String?): String? =
        when (enumName?.trim()?.lowercase()) {
            "sendrecv" -> "SEND_RECV"
            "sendonly" -> "SEND_ONLY"
            "recvonly" -> "RECV_ONLY"
            "inactive" -> "INACTIVE"
            else -> null // null, blank, "invalid", or a future unknown value.
        }

    /**
     * Camera facing from the active Linphone video-device name. Uses exactly
     * the evidence the existing front-camera preference already trusts
     * ("front" / "facing=1" in [LinphoneEngine.selectPreferredFrontCamera]).
     *
     * Returns null when there is no device name at all, and `unknown` when a
     * device exists but its name carries no facing hint - the two are
     * different facts and must not collapse into one.
     */
    fun cameraFacing(deviceName: String?): String? {
        val name = deviceName?.trim().orEmpty()
        if (name.isEmpty()) return null
        val lower = name.lowercase()
        return when {
            lower.contains("front") || lower.contains("facing=1") -> "front"
            lower.contains("back") || lower.contains("rear") || lower.contains("facing=0") -> "back"
            else -> "unknown"
        }
    }

    /**
     * Aggregate media bitrate in kbit/s: every reported direction summed.
     * Null only when no stream reported anything; a reported 0 stays 0 (it is
     * a real measurement, not an absence). Negative values are clamped away.
     */
    fun aggregateBitrateKbps(
        audioDownloadKbps: Float?,
        audioUploadKbps: Float?,
        videoDownloadKbps: Float?,
        videoUploadKbps: Float?,
    ): Float? {
        if (audioDownloadKbps == null && audioUploadKbps == null &&
            videoDownloadKbps == null && videoUploadKbps == null
        ) {
            return null
        }
        return (audioDownloadKbps ?: 0f).coerceAtLeast(0f) +
            (audioUploadKbps ?: 0f).coerceAtLeast(0f) +
            (videoDownloadKbps ?: 0f).coerceAtLeast(0f) +
            (videoUploadKbps ?: 0f).coerceAtLeast(0f)
    }

    /**
     * Cumulative RTP loss count, summed across the streams that reported one.
     * Null only when neither stream has a stats object; a stream reporting a
     * real 0 contributes 0.
     */
    fun cumulativePacketLoss(audio: Int?, video: Int?): Int? {
        if (audio == null && video == null) return null
        return (audio ?: 0).coerceAtLeast(0) + (video ?: 0).coerceAtLeast(0)
    }

    /**
     * Valid preview definition, or null. Linphone returns an unset
     * [org.linphone.core.VideoDefinition] as 0x0, which must not be published
     * as a real capture size.
     */
    fun previewSize(width: Int, height: Int): Pair<Int, Int>? =
        if (width > 0 && height > 0) width to height else null
}
