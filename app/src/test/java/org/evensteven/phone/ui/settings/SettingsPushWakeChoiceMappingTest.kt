package org.evensteven.phone.ui.settings

import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.data.SettingsSnapshotMapper
import org.evensteven.phone.data.SettingsValueEncoder
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GOAL-push slice 8: pins the gaps around SettingsPushWakeSectionTest -
 * cross-knob independence (one bad input must not drag down another
 * choice), the status/fallback agreement table, "runtime connected never
 * masks unconfigured ntfy", and the preference decode precedence
 * (explicit stored choice > legacy pair > defaults) plus encode/decode
 * round-trip. Adapted from verification seat draft 137-ember-1797691292;
 * mutations m1-m3 in VERIFY-SUMMARY were caught by these tests.
 */
class SettingsPushWakeChoiceMappingTest {

    private fun state(
        selected: PushWakeChoice = PushWakeChoice.ALWAYS_ON,
        distributorLabel: String = "",
        unifiedPushEndpoint: String = "",
        ntfyServerUrl: String = "",
        ntfyTopic: String = "",
        runtimeConnected: Boolean = false,
        runtimeDetail: String = "",
        googleAvailable: Boolean = false,
        sipRegisteredAccounts: Int = 0,
        lastWakeAtMs: Long = 0L
    ) = PushWakeChoiceState(
        selected = selected,
        distributorLabel = distributorLabel,
        unifiedPushEndpoint = unifiedPushEndpoint,
        ntfyServerUrl = ntfyServerUrl,
        ntfyTopic = ntfyTopic,
        runtimeConnected = runtimeConnected,
        runtimeDetail = runtimeDetail,
        googleAvailable = googleAvailable,
        sipRegisteredAccounts = sipRegisteredAccounts,
        lastWakeAtMs = lastWakeAtMs
    )

    private fun status(choice: PushWakeChoice, s: PushWakeChoiceState) =
        pushWakeChoiceStatus(choice, s)

    private fun fallback(choice: PushWakeChoice, s: PushWakeChoiceState) =
        pushWakeFallback(choice, s)

    // -----------------------------------------------------------------------------------
    // Cross-knob independence: one missing/bad input must only affect its own choice.
    // -----------------------------------------------------------------------------------

    @Test
    fun blankDistributor_onlyAffectsUnifiedPush() {
        val s = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "",
            unifiedPushEndpoint = "",
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "mytopic",
            googleAvailable = true
        )
        assertEquals(PushWakeChoiceStatus.UNAVAILABLE, status(PushWakeChoice.UNIFIED_PUSH, s))
        // The other choices do not depend on the distributor.
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.ALWAYS_ON, s))
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.NTFY, s))
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.GOOGLE, s))
    }

    @Test
    fun missingNtfyConfig_onlyAffectsNtfy() {
        val s = state(
            selected = PushWakeChoice.NTFY,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = "https://push.example/token",
            ntfyServerUrl = "",
            ntfyTopic = "",
            googleAvailable = true
        )
        assertEquals(PushWakeChoiceStatus.NEEDS_SETUP, status(PushWakeChoice.NTFY, s))
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.UNIFIED_PUSH, s))
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.GOOGLE, s))
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.ALWAYS_ON, s))
    }

    @Test
    fun missingGoogleModule_onlyAffectsGoogle() {
        val s = state(
            selected = PushWakeChoice.GOOGLE,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = "https://push.example/token",
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "mytopic",
            runtimeConnected = true,
            googleAvailable = false
        )
        assertEquals(PushWakeChoiceStatus.UNAVAILABLE, status(PushWakeChoice.GOOGLE, s))
        assertEquals(PushWakeChoiceStatus.READY, status(PushWakeChoice.UNIFIED_PUSH, s))
        assertEquals(PushWakeChoiceStatus.ACTIVE, status(PushWakeChoice.NTFY, s))
    }

    @Test
    fun runtimeConnected_neverMasksUnconfiguredNtfy() {
        // Connected while the endpoint is still blank must stay NEEDS_SETUP,
        // not ACTIVE: the "connected" flag cannot prove a missing config.
        val s = state(
            selected = PushWakeChoice.NTFY,
            ntfyServerUrl = "https://ntfy.example",
            ntfyTopic = "   ",
            runtimeConnected = true
        )
        assertEquals(PushWakeChoiceStatus.NEEDS_SETUP, status(PushWakeChoice.NTFY, s))
    }

    // -----------------------------------------------------------------------------------
    // Status/fallback agreement table.
    // -----------------------------------------------------------------------------------

    @Test
    fun fallback_isNonNullExactlyForTheThreeBlockingCases() {
        val matrix = buildList {
            for (label in listOf("", "ntfy")) {
                for (endpoint in listOf("", "https://push.example/token")) {
                    for (server in listOf("", "https://ntfy.example")) {
                        for (topic in listOf("", "mytopic")) {
                            for (google in listOf(false, true)) {
                                for (choice in PushWakeChoice.entries) {
                                    add(
                                        state(
                                            selected = choice,
                                            distributorLabel = label,
                                            unifiedPushEndpoint = endpoint,
                                            ntfyServerUrl = server,
                                            ntfyTopic = topic,
                                            googleAvailable = google
                                        ) to choice
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        for ((s, choice) in matrix) {
            val blocked = when (choice) {
                PushWakeChoice.ALWAYS_ON -> false
                PushWakeChoice.UNIFIED_PUSH -> s.distributorLabel.isBlank()
                PushWakeChoice.NTFY -> s.ntfyServerUrl.isBlank() || s.ntfyTopic.isBlank()
                PushWakeChoice.GOOGLE -> !s.googleAvailable
            }
            val reason = fallback(choice, s)
            if (blocked) {
                assertTrue(
                    "expected a visible fallback for $choice in $s",
                    reason != null
                )
            } else {
                assertNull("expected no fallback for $choice in $s", reason)
            }
            // A non-null fallback always comes with a non-working status.
            if (reason != null) {
                assertTrue(
                    "fallback $reason must not coexist with a READY/ACTIVE status for $choice",
                    status(choice, s) == PushWakeChoiceStatus.UNAVAILABLE ||
                        status(choice, s) == PushWakeChoiceStatus.NEEDS_SETUP
                )
            }
        }
    }

    @Test
    fun unifiedPush_withLabelButBlankEndpoint_hasNeedsSetupButNoFallback() {
        // Contract: fallback = "cannot work at all", not "not set up yet".
        val s = state(
            selected = PushWakeChoice.UNIFIED_PUSH,
            distributorLabel = "ntfy",
            unifiedPushEndpoint = ""
        )
        assertEquals(PushWakeChoiceStatus.NEEDS_SETUP, status(PushWakeChoice.UNIFIED_PUSH, s))
        assertNull(fallback(PushWakeChoice.UNIFIED_PUSH, s))
    }

    @Test
    fun alwaysOn_hasNoFallbackForEveryKnobCombination() {
        for (label in listOf("", "ntfy")) {
            for (server in listOf("", "https://ntfy.example")) {
                for (google in listOf(false, true)) {
                    val s = state(
                        selected = PushWakeChoice.ALWAYS_ON,
                        distributorLabel = label,
                        ntfyServerUrl = server,
                        ntfyTopic = "topic",
                        googleAvailable = google
                    )
                    assertNull(fallback(PushWakeChoice.ALWAYS_ON, s))
                }
            }
        }
    }

    // -----------------------------------------------------------------------------------
    // ACTIVE is earned, never assumed.
    // -----------------------------------------------------------------------------------

    @Test
    fun active_onlyForSelectedAlwaysOnOrConnectedConfiguredNtfy() {
        // ALWAYS_ON: ACTIVE only while selected.
        assertEquals(
            PushWakeChoiceStatus.ACTIVE,
            status(PushWakeChoice.ALWAYS_ON, state(selected = PushWakeChoice.ALWAYS_ON))
        )
        assertEquals(
            PushWakeChoiceStatus.READY,
            status(PushWakeChoice.ALWAYS_ON, state(selected = PushWakeChoice.NTFY))
        )
        // NTFY: ACTIVE only with config AND runtime connection.
        assertEquals(
            PushWakeChoiceStatus.ACTIVE,
            status(
                PushWakeChoice.NTFY,
                state(ntfyServerUrl = "https://ntfy.example", ntfyTopic = "t", runtimeConnected = true)
            )
        )
        assertEquals(
            PushWakeChoiceStatus.READY,
            status(
                PushWakeChoice.NTFY,
                state(ntfyServerUrl = "https://ntfy.example", ntfyTopic = "t", runtimeConnected = false)
            )
        )
        // UNIFIED_PUSH and GOOGLE are never ACTIVE in this pure layer.
        for (choice in listOf(PushWakeChoice.UNIFIED_PUSH, PushWakeChoice.GOOGLE)) {
            val s = state(
                selected = choice,
                distributorLabel = "ntfy",
                unifiedPushEndpoint = "https://push.example/token",
                runtimeConnected = true,
                googleAvailable = true
            )
            assertEquals(PushWakeChoiceStatus.READY, status(choice, s))
        }
    }

    // -----------------------------------------------------------------------------------
    // Preference decode precedence and round-trip (SettingsSnapshotMapper/Encoder).
    // -----------------------------------------------------------------------------------

    @Test
    fun mapper_explicitStoredChoiceWinsOverLegacyKeys() {
        val s = SettingsSnapshotMapper.map(
            mapOf(
                SettingsSnapshotMapper.KEY_PUSH_WAKE_CHOICE to "NTFY",
                "push_enabled" to true,
                "push_mode" to "UNIFIED_PUSH"
            )
        )
        assertEquals(PushWakeChoice.NTFY, s.pushWakeChoice)
    }

    @Test
    fun mapper_absentChoiceDerivesFromLegacyPair() {
        assertEquals(
            PushWakeChoice.ALWAYS_ON,
            SettingsSnapshotMapper.map(mapOf("push_enabled" to false)).pushWakeChoice
        )
        assertEquals(
            PushWakeChoice.UNIFIED_PUSH,
            SettingsSnapshotMapper.map(
                mapOf("push_enabled" to true, "push_mode" to "UNIFIED_PUSH")
            ).pushWakeChoice
        )
        assertEquals(
            PushWakeChoice.NTFY,
            SettingsSnapshotMapper.map(
                mapOf("push_enabled" to true, "push_mode" to "DIRECT_NTFY")
            ).pushWakeChoice
        )
        assertEquals(
            PushWakeChoice.ALWAYS_ON,
            SettingsSnapshotMapper.map(emptyMap()).pushWakeChoice
        )
    }

    @Test
    fun mapper_unknownStoredChoiceFallsBackToLegacyPair() {
        val s = SettingsSnapshotMapper.map(
            mapOf(
                SettingsSnapshotMapper.KEY_PUSH_WAKE_CHOICE to "NOT_A_CHOICE",
                "push_enabled" to true,
                "push_mode" to "DIRECT_NTFY"
            )
        )
        assertEquals(PushWakeChoice.NTFY, s.pushWakeChoice)
    }

    @Test
    fun mapper_emptyMapKeepsAppSettingsDefaults() {
        // Contract requirement: defaults must keep map(emptyMap()) == AppSettings().
        assertEquals(AppSettings(), SettingsSnapshotMapper.map(emptyMap()))
    }

    @Test
    fun encoder_roundTripsEveryChoiceThroughMapper() {
        for (choice in PushWakeChoice.entries) {
            val encoded = SettingsValueEncoder.encodePushWakeChoice(choice)
            assertEquals(choice.name, encoded)
            assertEquals(
                choice,
                SettingsSnapshotMapper.map(
                    mapOf(SettingsSnapshotMapper.KEY_PUSH_WAKE_CHOICE to encoded)
                ).pushWakeChoice
            )
        }
    }

    @Test
    fun fromLegacy_coversEveryEnabledModeCombination() {
        assertEquals(
            PushWakeChoice.ALWAYS_ON,
            PushWakeChoice.fromLegacy(pushEnabled = false, mode = PushMode.UNIFIED_PUSH)
        )
        assertEquals(
            PushWakeChoice.ALWAYS_ON,
            PushWakeChoice.fromLegacy(pushEnabled = false, mode = PushMode.DIRECT_NTFY)
        )
        assertEquals(
            PushWakeChoice.UNIFIED_PUSH,
            PushWakeChoice.fromLegacy(pushEnabled = true, mode = PushMode.UNIFIED_PUSH)
        )
        assertEquals(
            PushWakeChoice.NTFY,
            PushWakeChoice.fromLegacy(pushEnabled = true, mode = PushMode.DIRECT_NTFY)
        )
    }
}
