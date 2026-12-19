package org.evensteven.remotecontrol

import java.util.Locale

/**
 * Hand-rolled canonical one-line JSON for [EvenStevenEvent] (issue #489).
 *
 * Follows the [RemoteControlAuditRingBuffer] precedent: zero third-party JSON
 * dependency, fixed key order per event type, RFC 8259 escaping via
 * [RemoteControlAuditRingBuffer.escapeJsonString] (quotes, backslashes,
 * control characters, lone surrogates), and plain decimal numbers only
 * (no exponent notation, no NaN/Infinity - a non-finite float is emitted as
 * `null`).
 *
 * Base key order is always `t_mono`, `t_wall`, `screen`, `type`, followed by
 * the type-specific keys in their declaration order below. The same event
 * always produces byte-identical output.
 */
object EvenStevenEventJson {

    fun toJson(event: EvenStevenEvent): String {
        val sb = StringBuilder(INITIAL_CAPACITY)
        sb.append("{\"t_mono\":").append(event.tMono)
        sb.append(",\"t_wall\":").append(event.tWall)
        sb.append(",\"screen\":").append(nullableString(event.screen))
        sb.append(",\"type\":").append(quoted(event.type))
        when (event) {
            is EvenStevenEvent.Press -> {
                sb.append(",\"tag\":").append(quoted(event.tag))
                sb.append(",\"before\":").append(nullableString(event.before))
                sb.append(",\"after\":").append(nullableString(event.after))
                sb.append(",\"key\":").append(nullableString(event.key))
            }

            is EvenStevenEvent.Text -> {
                sb.append(",\"kind\":").append(quoted(event.kind))
                sb.append(",\"text\":").append(quoted(event.text))
            }

            is EvenStevenEvent.CallState -> {
                sb.append(",\"phase\":").append(quoted(event.phase))
                sb.append(",\"previous_phase\":").append(nullableString(event.previousPhase))
                sb.append(",\"changed\":").append(nullableString(event.changed))
                sb.append(",\"reason\":").append(nullableString(event.reason))
                sb.append(",\"engine\":").append(nullableString(event.engine))
            }

            is EvenStevenEvent.Stats -> {
                sb.append(",\"engine\":").append(nullableString(event.engine))
                sb.append(",\"duration_sec\":").append(event.durationSec)
                sb.append(",\"muted\":").append(event.muted)
                sb.append(",\"audio_route\":").append(nullableString(event.audioRoute))
                sb.append(",\"video_direction\":").append(nullableString(event.videoDirection))
                sb.append(",\"video_codec\":").append(nullableString(event.videoCodec))
                sb.append(",\"audio_codec\":").append(nullableString(event.audioCodec))
                sb.append(",\"frames_sent\":").append(event.framesSent)
                sb.append(",\"frames_shown\":").append(event.framesShown)
                sb.append(",\"video_fps_sent\":").append(float(event.videoFpsSent))
                sb.append(",\"video_fps_shown\":").append(float(event.videoFpsShown))
                sb.append(",\"bitrate_kbps\":").append(float(event.bitrateKbps))
                sb.append(",\"packet_loss\":").append(event.packetLoss)
                sb.append(",\"keyframe_requests\":").append(event.keyframeRequests)
                sb.append(",\"jitter_ms\":").append(float(event.jitterMs))
                sb.append(",\"delay_ms\":").append(float(event.delayMs))
                sb.append(",\"camera_facing\":").append(nullableString(event.cameraFacing))
                sb.append(",\"camera_width\":").append(event.cameraWidth)
                sb.append(",\"camera_height\":").append(event.cameraHeight)
            }

            is EvenStevenEvent.Frame -> {
                sb.append(",\"stream\":").append(quoted(event.stream))
                sb.append(",\"kind\":").append(quoted(event.kind))
                sb.append(",\"fps\":").append(float(event.fps))
                sb.append(",\"since_ms\":").append(event.sinceMs)
            }

            is EvenStevenEvent.AudioRoute -> {
                sb.append(",\"requested\":").append(nullableString(event.requested))
                sb.append(",\"playback\":").append(nullableString(event.playback))
                sb.append(",\"capture\":").append(nullableString(event.capture))
            }

            is EvenStevenEvent.Mic -> {
                sb.append(",\"muted\":").append(event.muted)
                sb.append(",\"available\":").append(event.available)
            }
        }
        sb.append('}')
        return sb.toString()
    }

    private fun quoted(value: String): String = RemoteControlAuditRingBuffer.escapeJsonString(value)

    private fun nullableString(value: String?): String =
        if (value == null) "null" else quoted(value)

    /**
     * Plain decimal JSON number for a float: at most two fraction digits,
     * trailing zeros trimmed; non-finite values become `null`. Never uses
     * exponent notation (RFC 8259 allows it, but a fixed form is easier to
     * read and diff).
     */
    internal fun float(value: Float?): String {
        if (value == null || !value.isFinite()) return "null"
        val fixed = String.format(Locale.US, "%.2f", value)
        val trimmed = if (fixed.contains('.')) fixed.trimEnd('0').trimEnd('.') else fixed
        return if (trimmed == "-0") "0" else trimmed
    }

    private const val INITIAL_CAPACITY = 256
}
