package org.evensteven.phone.sip

import org.junit.Assert.*
import org.junit.Test

/**
 * Pins issue #47 F1: absent (first-run) selects the default, while a
 * present-but-invalid or unavailable value refuses — never defaults.
 * Normalization pinned here: trim, then uppercase, matched against the
 * enum name. Selection carries no raw stored value.
 */
class EngineSelectionTest {

    private val both = setOf(SipEngineKind.LINPHONE, SipEngineKind.BARESIP)
    private val linphoneOnly = setOf(SipEngineKind.LINPHONE)

    @Test
    fun absentWithDefaultSelectsDefault() {
        assertEquals(
            Selection.Selected(SipEngineKind.LINPHONE),
            EngineSelection.resolve(
                rawPresent = false, raw = null,
                available = both, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun absentWithoutDefaultIsUnavailable() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = false, raw = null,
                available = linphoneOnly, absentDefault = null,
            )
        )
    }

    @Test
    fun absentDefaultNotInAvailableSetIsUnavailable() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = false, raw = null,
                available = emptySet(), absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun presentLinphoneAvailableIsSelected() {
        assertEquals(
            Selection.Selected(SipEngineKind.LINPHONE),
            EngineSelection.resolve(
                rawPresent = true, raw = "LINPHONE",
                available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun presentValueIsTrimmedAndCaseInsensitive() {
        for (raw in listOf("linphone", "Linphone ", "  LINPHONE  ")) {
            assertEquals(
                "'$raw' must normalize to LINPHONE",
                Selection.Selected(SipEngineKind.LINPHONE),
                EngineSelection.resolve(
                    rawPresent = true, raw = raw,
                    available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
                )
            )
        }
    }

    @Test
    fun presentBaresipSelectedWhenAvailable() {
        assertEquals(
            Selection.Selected(SipEngineKind.BARESIP),
            EngineSelection.resolve(
                rawPresent = true, raw = "baresip",
                available = both, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun presentBlankIsUnavailableNeverDefault() {
        for (raw in listOf("", "   ")) {
            assertEquals(
                "blank must refuse, not take the absent default",
                Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE),
                EngineSelection.resolve(
                    rawPresent = true, raw = raw,
                    available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
                )
            )
        }
    }

    @Test
    fun presentNullRawIsUnavailableNeverDefault() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE),
            EngineSelection.resolve(
                rawPresent = true, raw = null,
                available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun unknownValueIsUnavailableAndNeverDefaults() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE),
            EngineSelection.resolve(
                rawPresent = true, raw = "baresip2",
                available = both, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun knownButUnavailableIsNotAvailable() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = true, raw = "BARESIP",
                available = linphoneOnly, absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun emptyAvailableSetRefusesKnownKind() {
        assertEquals(
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE),
            EngineSelection.resolve(
                rawPresent = true, raw = "LINPHONE",
                available = emptySet(), absentDefault = SipEngineKind.LINPHONE,
            )
        )
    }

    @Test
    fun logTokenIsLowercaseKindName() {
        assertEquals("linphone", EngineSelection.logToken(SipEngineKind.LINPHONE))
        assertEquals("baresip", EngineSelection.logToken(SipEngineKind.BARESIP))
    }

    // --- decideSwitch matrix (issue #47) -----------------------------------
    // Category-only: no raw stored value in the result. Uses resolve() internally.

    @Test
    fun decideSwitchAbsentRawSameAsCurrentKeepsCurrent() {
        val bothCalls = listOf(false, true)
        for (active in bothCalls) {
            assertEquals(
                "absent raw resolves to default=current; active=$active",
                EngineSelection.EngineSwitchDecision.KEEP_CURRENT,
                EngineSelection.decideSwitch(
                    rawPresent = false,
                    raw = null,
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchAbsentRawDefaultUnavailableIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "absent raw with unavailable default; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = false,
                    raw = null,
                    available = emptySet(),
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchSameSelectedKeepsCurrent() {
        for (active in listOf(false, true)) {
            assertEquals(
                "selected == current; active=$active",
                EngineSelection.EngineSwitchDecision.KEEP_CURRENT,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "LINPHONE",
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchDifferentSelectedNoActiveCallSwitchesOnRestart() {
        assertEquals(
            EngineSelection.EngineSwitchDecision.SWITCH_ON_RESTART,
            EngineSelection.decideSwitch(
                rawPresent = true,
                raw = "BARESIP",
                available = both,
                absentDefault = SipEngineKind.LINPHONE,
                currentKind = SipEngineKind.LINPHONE,
                hasActiveOrPendingCall = false,
            )
        )
    }

    @Test
    fun decideSwitchDifferentSelectedWithActiveCallDefers() {
        assertEquals(
            EngineSelection.EngineSwitchDecision.DEFERRED_ACTIVE_CALL,
            EngineSelection.decideSwitch(
                rawPresent = true,
                raw = "BARESIP",
                available = both,
                absentDefault = SipEngineKind.LINPHONE,
                currentKind = SipEngineKind.LINPHONE,
                hasActiveOrPendingCall = true,
            )
        )
    }

    @Test
    fun decideSwitchUnavailableUnknownValueIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "unknown value must be unavailable; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "bogus",
                    available = both,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchUnavailableKnownButNotAvailableIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "known but unavailable; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "BARESIP",
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }

    @Test
    fun decideSwitchPresentBlankIsUnavailable() {
        for (active in listOf(false, true)) {
            assertEquals(
                "present blank must be unavailable; active=$active",
                EngineSelection.EngineSwitchDecision.UNAVAILABLE,
                EngineSelection.decideSwitch(
                    rawPresent = true,
                    raw = "   ",
                    available = linphoneOnly,
                    absentDefault = SipEngineKind.LINPHONE,
                    currentKind = SipEngineKind.LINPHONE,
                    hasActiveOrPendingCall = active,
                )
            )
        }
    }
}
