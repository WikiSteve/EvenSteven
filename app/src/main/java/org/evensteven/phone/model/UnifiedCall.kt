package org.evensteven.phone.model

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import org.evensteven.phone.R

enum class CallPhase(@StringRes val labelRes: Int) {
    IDLE(R.string.phase_ended),
    DIALING(R.string.phase_dialing),
    RINGING(R.string.phase_ringing),
    INCOMING(R.string.phase_incoming),
    CONNECTING(R.string.phase_connecting),
    ACTIVE(R.string.phase_active),
    ON_HOLD(R.string.phase_on_hold),
    DISCONNECTING(R.string.phase_disconnecting),
    ENDED(R.string.phase_ended)
}

/** Engine-confirmed recording state for a call (issue #60 staging; default OFF, unconsumed). */
enum class RecordState {
    OFF,
    RECORDING,
    FAILED
}
enum class AudioRoute(@StringRes val labelRes: Int) {
    EARPIECE(R.string.audio_earpiece),
    SPEAKER(R.string.audio_speaker),
    BLUETOOTH(R.string.audio_bluetooth),
    WIRED_HEADSET(R.string.audio_headset)
}

/**
 * Local hold source of truth. [PENDING_HOLD]/[PENDING_RESUME] are requests
 * awaiting SIP confirmation; only confirmation writes [HELD]/[IDLE].
 * [UNCERTAIN] means an engine accepted a request but never confirmed it: it is
 * not a request and offers no hold/resume control.
 */
enum class LocalHoldState {
    IDLE,
    HELD,
    PENDING_HOLD,
    PENDING_RESUME,
    UNCERTAIN
}

@Immutable
data class UnifiedCallInfo(
    val callId: String,
    val transportType: CallTransportType,
    val lineId: CallLineId?,
    val lineLabel: String,
    val remoteNumber: String,
    val remoteName: String,
    val contactPhotoUri: String? = null,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    val isIncoming: Boolean,
    val phase: CallPhase = CallPhase.IDLE,
    val connectedAtMs: Long = 0L,
    val isMuted: Boolean = false,
    val localHold: LocalHoldState = LocalHoldState.IDLE,
    val remoteHold: Boolean = false,
    /**
     * Native/Telecom capability input. SIP engines still enforce their own
     * hold support inside the adapter; this field does not claim engine capability.
     */
    val engineCanHold: Boolean = true,
    val canMerge: Boolean = false,
    val isConference: Boolean = false,
    val conferenceCount: Int = 0,
    val audioRoute: AudioRoute = AudioRoute.EARPIECE,
    val availableRoutes: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
    val detailBadge: String = "",
    val mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
    val encryptionVerified: Boolean = false,
    val zrtpSasToken: String = "",
    val isVideoCall: Boolean = false,
    val localVideoEnabled: Boolean = false,
    val remoteVideoEnabled: Boolean = false,
    val incomingVideoOffer: Boolean = false,
    val canSwitchCamera: Boolean = false,
    /**
     * Route the app last asked the engine to apply, or null before any
     * request. Reuses [AudioRoute]; there is no parallel route enum.
     */
    val requestedAudioRoute: AudioRoute? = null,
    /**
     * Playback route the engine classified as actually applied. Null means
     * unknown: no engine event has confirmed a route (never inferred from
     * the request).
     */
    val confirmedAudioRoute: AudioRoute? = null,
    /**
     * Capture/microphone route the engine classified as actually applied.
     * Null means unknown. Category only - never a device name or address.
     */
    val confirmedCaptureAudioRoute: AudioRoute? = null,
    val recordState: RecordState = RecordState.OFF,
    val canRecord: Boolean = false
) {
    /**
     * Display only. The two sources stay independent: [localHold] is our
     * request/confirmed state and [remoteHold] is what the peer or PBX reports.
     * A pending resume keeps the last confirmed "held" display until it is
     * confirmed or expires (no early publish); pending hold stays unheld.
     */
    val isOnHold: Boolean
        get() = localHold == LocalHoldState.HELD ||
            localHold == LocalHoldState.PENDING_RESUME ||
            // An uncertain call shown ON_HOLD may be paused: keep the display
            // consistent with the phase. canHold/canResume stay false.
            (localHold == LocalHoldState.UNCERTAIN && phase == CallPhase.ON_HOLD) ||
            remoteHold

    /** A local hold/resume request is awaiting SIP confirmation. */
    val holdPending: Boolean
        get() = localHold == LocalHoldState.PENDING_HOLD || localHold == LocalHoldState.PENDING_RESUME

    /** Resume is offered only for a confirmed local hold. Remote hold is not resumable. */
    val canResume: Boolean
        get() = transportType == CallTransportType.SIP &&
            localHold == LocalHoldState.HELD &&
            (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)

    /**
     * Cellular keeps its Telecom capability. SIP derives the gate from the call
     * state; the engine adapter still enforces its own native hold support.
     */
    val canHold: Boolean
        get() = when (transportType) {
            CallTransportType.CELLULAR -> engineCanHold
            CallTransportType.SIP -> engineCanHold &&
                phase == CallPhase.ACTIVE &&
                localHold == LocalHoldState.IDLE &&
                !remoteHold
        }
}

/**
 * Secondary leg summary. It intentionally carries no hold fields: hold/resume
 * controls are offered only for the primary [UnifiedCallInfo].
 */
@Immutable
data class SecondaryCallInfo(
    val callId: String,
    val transportType: CallTransportType,
    val remoteName: String,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    val remoteNumber: String,
    val phase: CallPhase,
    val lineLabel: String
)

@Immutable
data class UnifiedCallState(
    val primaryCall: UnifiedCallInfo? = null,
    val secondaryCall: SecondaryCallInfo? = null
) {
    val hasActiveCall: Boolean get() = primaryCall != null
}

@Immutable
data class UnifiedCallRecord(
    val uniqueKey: String,
    val localDbId: Long? = null,
    val systemCallLogId: Long? = null,
    val transportType: CallTransportType,
    val lineId: CallLineId?,
    val lineLabel: String,
    val remoteNumber: String,
    val remoteName: String,
    val nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
    val direction: CallDirection,
    val timestampMs: Long,
    val durationSec: Long,
    val personalLabel: String? = null
) {
    val initialChar: String = remoteName.ifBlank { remoteNumber }
        .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
}

/**
 * Cellular caller-name precedence: conference > contact > CNAP > number > fallback.
 * CNAP is trimmed (the former primary-call policy); a non-blank contact or number
 * is returned untrimmed, and a blank contact falls through, matching both former
 * inline merges. A non-null [conference] label wins; the fallback tier is UNKNOWN.
 */
fun resolveCallerName(
    conference: String?,
    contact: String?,
    network: String?,
    number: String,
    fallback: String
): Pair<String, CallerNameSource> {
    if (conference != null) return conference to CallerNameSource.CONFERENCE
    val resolvedContact = contact?.takeIf { it.isNotBlank() }
    if (resolvedContact != null) return resolvedContact to CallerNameSource.CONTACT
    val trimmedNetwork = network?.trim().orEmpty()
    if (trimmedNetwork.isNotBlank()) return trimmedNetwork to CallerNameSource.NETWORK
    if (number.isNotBlank()) return number to CallerNameSource.NUMBER
    return fallback to CallerNameSource.UNKNOWN
}

@Immutable
data class FavoriteContact(
    val id: Long = 0,
    val name: String,
    val number: String,
    val pinnedLineKey: String = ""
) {
    val pinnedLineId: CallLineId?
        get() = CallLineId.fromStorageKey(pinnedLineKey)
}

@Immutable
data class DeviceContact(
    val id: String,
    val name: String,
    val number: String,
    val photoUri: String? = null,
    val contactId: Long? = null,
    val digitsOnly: String = numberIndex(number),
    val t9Name: String = toT9Key(name),
    val sourceCall: UnifiedCallRecord? = null
) {
    val initialChar: String = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"

    companion object {
        fun numberIndex(number: String): String =
            searchDigits(number.substringBefore('@').substringBefore(';').substringBefore('?'))

        // Search indexes only. Never rewrite the stored or dialed address.
        fun searchDigits(text: String, dialpadOnly: Boolean = false): String = buildString(text.length) {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                val digit = Character.digit(cp, 10)
                if (digit >= 0) append(digit)
                else if (dialpadOnly && cp !in listOf('+'.code, '*'.code, '#'.code)) return ""
            }
        }

        fun toT9Key(text: String): String = buildString(text.length) {
            val normalized = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            var i = 0
            while (i < normalized.length) {
                val cp = normalized.codePointAt(i)
                i += Character.charCount(cp)
                val digit = Character.digit(cp, 10)
                when {
                    digit >= 0 -> append(digit)
                    cp > Char.MAX_VALUE.code -> if (Character.isLetter(cp)) append('|')
                    else -> when (val ch = cp.toChar()) {
                        in 'a'..'c', 'а', 'б', 'в', 'г', 'ґ' -> append('2')
                        in 'd'..'f', 'д', 'е', 'є', 'ж', 'з' -> append('3')
                        in 'g'..'i', 'и', 'і', 'к', 'л' -> append('4')
                        in 'j'..'l', 'м', 'н', 'о', 'п' -> append('5')
                        in 'm'..'o', 'р', 'с', 'т', 'у' -> append('6')
                        in 'p'..'s', 'ф', 'х', 'ц', 'ч' -> append('7')
                        in 't'..'v', 'ш', 'щ', 'ъ', 'ы', 'ь' -> append('8')
                        in 'w'..'z', 'э', 'ю', 'я' -> append('9')
                        // Never join keypad matches across an unmapped letter.
                        else -> if (ch.isLetter()) append('|')
                    }
                }
            }
        }
    }
}
