package org.evensteven.phone.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.evensteven.phone.push.PushWakeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * INDEPENDENT compose-semantics verification of the push-wake CHOICE section
 * (GOAL-push slice 8), adapted from the seat-3 draft 137-ember-1797691292 to
 * the real post-patch API in SettingsPushWakeSection.kt.
 *
 * androidTest only: the project has no Robolectric and ui-test-junit4 is an
 * androidTest dependency, so this cannot run as a host test. It is written to
 * be COMPILED now (:app:compileDebugAndroidTestKotlin) and executed on an
 * emulator when one is claimed.
 *
 * English labels are the values of the strings added by the patch
 * (push_wake_choice_* / push_wake_fallback_* / push_test_wake). Replace them
 * with composeRule.activity.getString(R.string.x) if they are renamed.
 *
 * Not asserted here (needs a first emulator run to pin semantics):
 * RadioButton(selected, onClick = null) selection exposure; row merge shape.
 */
class PushWakeChoiceSectionSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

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

    private fun setSection(
        state: PushWakeChoiceState,
        onSelect: (PushWakeChoice) -> Unit = {},
        onConfigure: () -> Unit = {},
        onTest: () -> Unit = {}
    ) {
        composeRule.setContent {
            MaterialTheme {
                PushWakeChoiceSection(
                    state = state,
                    onSelect = onSelect,
                    onConfigure = onConfigure,
                    onTest = onTest
                )
            }
        }
    }

    @Test
    fun rowsShownForSupportedChoices_googleRowHiddenWhenUnavailable() {
        setSection(state(googleAvailable = false))
        composeRule.onNodeWithText("Always connected").assertIsDisplayed()
        composeRule.onNodeWithText("UnifiedPush distributor").assertIsDisplayed()
        composeRule.onNodeWithText("My own ntfy server").assertIsDisplayed()
        composeRule.onNodeWithText("Google push").assertDoesNotExist()
    }

    @Test
    fun googleRowShownOnlyWhenAvailable() {
        setSection(state(googleAvailable = true))
        composeRule.onNodeWithText("Google push").assertIsDisplayed()
    }

    @Test
    fun choiceRowsAreClickableAndReportTheirChoice() {
        var clicked: PushWakeChoice? = null
        setSection(state(), onSelect = { clicked = it })

        composeRule.onNodeWithText("Always connected").assertHasClickAction()
        composeRule.onNodeWithText("UnifiedPush distributor").assertHasClickAction()
        composeRule.onNodeWithText("My own ntfy server").assertHasClickAction()

        composeRule.onNodeWithText("My own ntfy server").performClick()
        assertEquals(PushWakeChoice.NTFY, clicked)
        composeRule.onNodeWithText("Always connected").performClick()
        assertEquals(PushWakeChoice.ALWAYS_ON, clicked)
    }

    @Test
    fun testAndConfigureButtonsReportClicks() {
        var testClicked = false
        var configureClicked = false
        setSection(
            state(),
            onConfigure = { configureClicked = true },
            onTest = { testClicked = true }
        )

        composeRule.onNodeWithText("Test").assertIsDisplayed().performClick()
        assertTrue(testClicked)
        composeRule.onNodeWithText("Set up").assertIsDisplayed().performClick()
        assertTrue(configureClicked)
    }

    @Test
    fun testButtonHasAtLeast48dpTouchTarget() {
        setSection(state())
        composeRule.onNodeWithText("Test").assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun fallbackShownOnlyWhenSelectedChoiceIsBlocked() {
        var sectionState by mutableStateOf(
            state(selected = PushWakeChoice.UNIFIED_PUSH, distributorLabel = "")
        )
        composeRule.setContent {
            MaterialTheme {
                PushWakeChoiceSection(
                    state = sectionState,
                    onSelect = {},
                    onConfigure = {},
                    onTest = {}
                )
            }
        }
        // UnifiedPush selected with no distributor: visible fallback, never silent.
        composeRule.onNodeWithText("UnifiedPush is selected but no distributor", substring = true)
            .assertIsDisplayed()

        // Same choice with a distributor installed: no fallback.
        composeRule.runOnIdle {
            sectionState = state(selected = PushWakeChoice.UNIFIED_PUSH, distributorLabel = "ntfy")
        }
        composeRule.onNodeWithText("UnifiedPush is selected but no distributor", substring = true)
            .assertDoesNotExist()
    }

    @Test
    fun ntfyFallbackShownWhenServerOrTopicMissing() {
        var sectionState by mutableStateOf(
            state(selected = PushWakeChoice.NTFY, ntfyServerUrl = "", ntfyTopic = "")
        )
        composeRule.setContent {
            MaterialTheme {
                PushWakeChoiceSection(
                    state = sectionState,
                    onSelect = {},
                    onConfigure = {},
                    onTest = {}
                )
            }
        }
        composeRule.onNodeWithText("Your ntfy server is selected but no server or topic", substring = true)
            .assertIsDisplayed()

        composeRule.runOnIdle {
            sectionState = state(
                selected = PushWakeChoice.NTFY,
                ntfyServerUrl = "https://ntfy.example",
                ntfyTopic = "mytopic"
            )
        }
        composeRule.onNodeWithText("Your ntfy server is selected but no server or topic", substring = true)
            .assertDoesNotExist()
    }

    @Test
    fun testHintAlwaysShown_andResultNeverClaimsPass() {
        setSection(state(lastWakeAtMs = 0L))
        composeRule.onNodeWithText("The test wakes this app locally", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText("Not proven yet: no wake recorded.").assertIsDisplayed()
        // No PASS/OK claim anywhere.
        composeRule.onNodeWithText("OK").assertDoesNotExist()
        composeRule.onNodeWithText("PASS").assertDoesNotExist()
    }

    @Test
    fun resultLineSwitchesToSeenWording_whenWakeTimestampAdvances() {
        composeRule.setContent {
            var wakeAt by remember { mutableLongStateOf(0L) }
            MaterialTheme {
                androidx.compose.foundation.layout.Column {
                    PushWakeChoiceSection(
                        state = state(lastWakeAtMs = wakeAt),
                        onSelect = {},
                        onConfigure = {},
                        onTest = { wakeAt = 1234L }
                    )
                }
            }
        }
        composeRule.onNodeWithText("Not proven yet: no wake recorded.").assertIsDisplayed()
        composeRule.onNodeWithText("Test").performClick()
        composeRule.onNodeWithText("Wake handled in the app. The sender is still not proven.")
            .assertIsDisplayed()
    }

    @Test
    fun alwaysOnStateLineShowsRegisteredSipLineCount() {
        var sectionState by mutableStateOf(
            state(selected = PushWakeChoice.ALWAYS_ON, sipRegisteredAccounts = 2)
        )
        composeRule.setContent {
            MaterialTheme {
                PushWakeChoiceSection(
                    state = sectionState,
                    onSelect = {},
                    onConfigure = {},
                    onTest = {}
                )
            }
        }
        composeRule.onNodeWithText("2 SIP line(s) registered", substring = true)
            .assertIsDisplayed()

        composeRule.runOnIdle {
            sectionState = state(selected = PushWakeChoice.ALWAYS_ON, sipRegisteredAccounts = 0)
        }
        composeRule.onNodeWithText("No SIP line is registered right now", substring = true)
            .assertIsDisplayed()
    }
}
