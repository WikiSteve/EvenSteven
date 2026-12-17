package org.evensteven.phone.service

import org.evensteven.phone.model.UnifiedCallInfo

/**
 * Runs one native hold/resume request only for the live call. A true result means
 * the engine accepted the command, not that SIP confirmed it: confirmation is
 * tracked separately by [PendingHoldRequests].
 *
 * A native callback can end or replace the call before the command returns.
 */
internal inline fun acceptedSipHold(
    callId: String,
    current: () -> UnifiedCallInfo?,
    request: () -> Boolean,
): Boolean {
    val before = current() ?: return false
    if (before.callId != callId) return false
    if (!request()) return false
    // The token/attempt checks own replacement; this only rejects a call that is gone.
    return current()?.callId == callId
}
