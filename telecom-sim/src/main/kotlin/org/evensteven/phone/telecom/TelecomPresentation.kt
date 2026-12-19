package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.CallerPresentationDecision
import org.evensteven.phone.model.presentationAllowsIdentity

/**
 * Boundary mapping from Telecom presentation ints to the pure model.
 * Moved here from CellularCallManager in #17 slice13; the int literals below
 * mirror TelecomManager.PRESENTATION_* constants (compile-time inlined in
 * Android): ALLOWED=1, RESTRICTED=2, UNKNOWN=3, PAYPHONE=4, UNAVAILABLE=5.
 * Anything else (unknown/future values) maps to UNKNOWN: display follows the
 * populated value, but no contact lookup is allowed for it
 * (`CallerPresentationDecision.allowLookup` is ALLOWED-only). Top-level so
 * JVM tests can pin the mapping without a device.
 */
fun mapTelecomPresentation(telecomPresentation: Int): CallerPresentation =
    when (telecomPresentation) {
        1 -> CallerPresentation.ALLOWED
        2 -> CallerPresentation.RESTRICTED
        3 -> CallerPresentation.UNKNOWN
        4 -> CallerPresentation.PAYPHONE
        5 -> CallerPresentation.UNAVAILABLE
        else -> CallerPresentation.UNKNOWN
    }

/**
 * Raw-int presentation-decision kernel moved from CellularCallManager's
 * `Call.Details` member (#17 slice20): map both Telecom presentation ints,
 * then apply the pure policy. The Android `Call.Details` overload stays in
 * :app delegating here (slice10 pattern).
 */
fun presentationDecision(handlePresentation: Int, callerDisplayNamePresentation: Int): CallerPresentationDecision =
    presentationAllowsIdentity(
        mapTelecomPresentation(handlePresentation),
        mapTelecomPresentation(callerDisplayNamePresentation),
    )
