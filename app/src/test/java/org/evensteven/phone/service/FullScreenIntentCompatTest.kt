package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure API-34 full-screen-intent gate used by both incoming-call
 * notification paths. 34 is UPSIDE_DOWN_CAKE, from which the platform can deny FSI.
 */
class FullScreenIntentCompatTest {

    @Test
    fun shouldSetFullScreenIntent_belowApi34_rawFalse_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 33, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun shouldSetFullScreenIntent_belowApi34_rawTrue_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 33, canUseFullScreenIntentRaw = true))
    }

    @Test
    fun shouldSetFullScreenIntent_atApi34_rawFalse_false() {
        assertFalse(shouldSetFullScreenIntent(sdkInt = 34, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun shouldSetFullScreenIntent_atApi34_rawTrue_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 34, canUseFullScreenIntentRaw = true))
    }

    @Test
    fun shouldSetFullScreenIntent_aboveApi34_rawFalse_false() {
        assertFalse(shouldSetFullScreenIntent(sdkInt = 36, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun incomingPresentation_canFsiTrue_unlocked_fullScreen() {
        assertEquals(
            IncomingPresentation.FULL_SCREEN,
            incomingPresentation(canFsi = true, isKeyguardLocked = false)
        )
    }

    @Test
    fun incomingPresentation_canFsiTrue_locked_fullScreen() {
        assertEquals(
            IncomingPresentation.FULL_SCREEN,
            incomingPresentation(canFsi = true, isKeyguardLocked = true)
        )
    }

    @Test
    fun incomingPresentation_canFsiFalse_unlocked_notification() {
        assertEquals(
            IncomingPresentation.NOTIFICATION,
            incomingPresentation(canFsi = false, isKeyguardLocked = false)
        )
    }

    @Test
    fun incomingPresentation_canFsiFalse_locked_notification() {
        assertEquals(
            IncomingPresentation.NOTIFICATION,
            incomingPresentation(canFsi = false, isKeyguardLocked = true)
        )
    }

    @Test
    fun incomingPresentationMatrix_belowApi34_alwaysFullScreen() {
        // Below the FSI gate canFsi is always true, regardless of raw permission or keyguard.
        for (sdkInt in listOf(33)) {
            for (raw in listOf(false, true)) {
                for (locked in listOf(false, true)) {
                    assertEquals(
                        "sdk=$sdkInt raw=$raw locked=$locked",
                        IncomingPresentation.FULL_SCREEN,
                        decisionFor(sdkInt, raw, locked)
                    )
                }
            }
        }
    }

    @Test
    fun incomingPresentationMatrix_atApi34_rawDenied_notification() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.NOTIFICATION,
                decisionFor(sdkInt = 34, raw = false, isKeyguardLocked = locked)
            )
        }
    }

    @Test
    fun incomingPresentationMatrix_atApi34_rawAllowed_fullScreen() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.FULL_SCREEN,
                decisionFor(sdkInt = 34, raw = true, isKeyguardLocked = locked)
            )
        }
    }

    @Test
    fun incomingPresentationMatrix_aboveApi34_rawDenied_notification() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.NOTIFICATION,
                decisionFor(sdkInt = 36, raw = false, isKeyguardLocked = locked)
            )
        }
    }

    @Test
    fun incomingPresentationMatrix_aboveApi34_rawAllowed_fullScreen() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.FULL_SCREEN,
                decisionFor(sdkInt = 36, raw = true, isKeyguardLocked = locked)
            )
        }
    }

    private fun decisionFor(
        sdkInt: Int,
        raw: Boolean,
        isKeyguardLocked: Boolean
    ): IncomingPresentation =
        incomingPresentation(
            canFsi = shouldSetFullScreenIntent(sdkInt, raw),
            isKeyguardLocked = isKeyguardLocked
        )
}
