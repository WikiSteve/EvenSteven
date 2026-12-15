package org.evensteven.phone.model

import androidx.compose.runtime.Immutable

/**
 * Persisted user preference for a single SIP audio codec (ordered by priority).
 * [key] has the canonical format `"MIME/CLOCK_RATE/CHANNELS"`, e.g. `"AMR-WB/16000/1"`, `"OPUS/48000/2"`, `"PCMU/8000/1"`.
 */
@Immutable
data class AudioCodecPreference(
    val key: String,
    val enabled: Boolean
)

/**
 * Runtime descriptor of an audio codec exposed by liblinphone.
 */
@Immutable
data class AudioCodecInfo(
    val key: String,
    val mimeType: String,
    val clockRate: Int,
    val channels: Int,
    val enabled: Boolean,
    val description: String = ""
) {
    val displayTitle: String
        get() = mimeType.uppercase()

    /** PCMU and PCMA (G.711) are universal PBX fallback codecs and must stay enabled to prevent SIP 488. */
    val isMandatoryFallback: Boolean
        get() = isMandatoryFallback(mimeType)

    val displaySubtitle: String
        get() {
            val khz = if (clockRate % 1000 == 0) "${clockRate / 1000} kHz" else "$clockRate Hz"
            val ch = if (channels > 1) "${channels}ch" else "mono"
            return "$khz • $ch"
        }

    companion object {
        fun isMandatoryFallback(mimeType: String): Boolean =
            mimeType.equals("PCMU", ignoreCase = true) || mimeType.equals("PCMA", ignoreCase = true)

        fun keyOf(mimeType: String, clockRate: Int, channels: Int): String =
            "${mimeType.trim().uppercase()}/$clockRate/$channels"

        fun serializePreferences(list: List<AudioCodecPreference>): String =
            list.joinToString(";") { "${it.key}=${if (it.enabled) 1 else 0}" }

        fun parsePreferences(raw: String?): List<AudioCodecPreference> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(';')
                .mapNotNull { entry ->
                    val idx = entry.lastIndexOf('=')
                    if (idx <= 0 || idx >= entry.length - 1) return@mapNotNull null
                    val key = entry.substring(0, idx).trim().uppercase()
                    val flag = entry.substring(idx + 1).trim()
                    if (key.isEmpty()) null else AudioCodecPreference(key = key, enabled = flag == "1")
                }
        }
    }
}
