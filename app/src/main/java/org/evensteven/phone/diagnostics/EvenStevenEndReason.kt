package org.evensteven.phone.diagnostics

/**
 * Issue #489: sanitized terminal reason for `call_state` ENDED events.
 *
 * The engine's raw end text (SIP phrase, server header, exception message) is
 * NEVER forwarded: a phrase can echo a caller-chosen string and an exception
 * can embed a number or a URI. Only two machine tokens survive:
 *  - a fixed cause label supplied by the caller (mapped from
 *    `android.telecom.DisconnectCause` in the coordinator), and
 *  - the numeric SIP response code when the engine text carried one
 *    (`SipEndReason.parse` extracts 1xx-6xx only).
 *
 * Result shape: `remote`, `local:487`, `rejected:486`, ... Pure and total.
 */
object EvenStevenEndReason {

    /** Whitelist for cause labels: lowercase snake token, nothing else can pass. */
    private val CAUSE = Regex("[a-z][a-z_]{0,15}")

    fun label(cause: String, sipCode: Int?): String {
        val safeCause = cause.trim().lowercase().takeIf { CAUSE.matches(it) } ?: "other"
        val code = sipCode?.takeIf { it in 100..699 }
        return if (code != null) "$safeCause:$code" else safeCause
    }
}
