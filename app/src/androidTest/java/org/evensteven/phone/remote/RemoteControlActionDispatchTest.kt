package org.evensteven.phone.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import org.evensteven.remotecontrol.RemoteControlActionKind
import org.evensteven.remotecontrol.RemoteControlActionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

/**
 * #489 W3 dispatch proof: the semantics executor invokes the SAME
 * OnClick/SetText actions a finger triggers (counters/state change
 * through the real handlers), and the registry executes a planned TAP
 * end-to-end. Emulator execution is the VM136 leg (same owed leg as
 * [SeenSemanticsCaptureTest]); this compiles into assembleDebugAndroidTest.
 */
class RemoteControlActionDispatchTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun tapInvokesRealClickHandlerAndSetTextEditsRealField() {
        var clicks = 0
        var fieldText = ""
        composeRule.setContent {
            Column {
                Button(
                    onClick = { clicks++ },
                    modifier = Modifier.testTag("probe_button"),
                ) {
                    Text("Probe")
                }
                OutlinedTextField(
                    value = fieldText,
                    onValueChange = { fieldText = it },
                    modifier = Modifier.testTag("probe_field"),
                )
            }
        }
        composeRule.waitForIdle()
        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()

        assertEquals(
            RemoteControlSemanticsExecutor.TapOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchTap(root, "probe_button"),
        )
        assertEquals(1, clicks)

        assertEquals(
            RemoteControlSemanticsExecutor.TextOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchSetText(root, "probe_field", "9025550100"),
        )
        composeRule.waitForIdle()
        assertEquals("9025550100", fieldText)
        composeRule.onNodeWithTag("probe_field").assertTextEquals("9025550100")

        assertEquals(
            RemoteControlSemanticsExecutor.TapOutcome.NOT_FOUND,
            RemoteControlSemanticsExecutor.dispatchTap(root, "probe_missing"),
        )
    }

    @Test
    fun tapTogglesRealSwitchThroughSemantics() {
        var checked = true
        composeRule.setContent {
            Switch(
                checked = checked,
                onCheckedChange = { checked = it },
                modifier = Modifier.testTag("probe_switch"),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("probe_switch").assertIsOn()

        val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(
            RemoteControlSemanticsExecutor.TapOutcome.PERFORMED,
            RemoteControlSemanticsExecutor.dispatchTap(root, "probe_switch"),
        )
        composeRule.waitForIdle()
        assertEquals(false, checked)
        composeRule.onNodeWithTag("probe_switch").assertIsOff()
    }

    @Test
    fun registryCaptureAndExecuteTapEndToEnd() {
        var clicks = 0
        var remoteDuringClick: Boolean? = null
        composeRule.setContent {
            Button(
                onClick = {
                    clicks++
                    // SAFETY GATE layer 2: API dispatch must be marked
                    // remote-originated for the click duration (PR #539
                    // placeCall second layer reads this marker).
                    remoteDuringClick = RemoteControlDispatchContext.isRemoteDispatch()
                },
                modifier = Modifier.testTag("probe_registry_button"),
            ) {
                Text("Registry probe")
            }
        }
        composeRule.waitForIdle()
        val registration = RemoteControlRegistry.register(
            RemoteControlHost(
                activityName = "ProbeActivity",
                activeTab = { "probe" },
                openDialogs = { emptyList() },
                semanticsRoot = {
                    composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
                },
                keyView = { null },
            ),
        )
        try {
            val snapshot = RemoteControlRegistry.captureSeenOnMain()
            assertNotNull("registry captures a seen snapshot", snapshot)
            assertNotNull(snapshot?.findByTestTag("probe_registry_button"))

            val execution = RemoteControlRegistry.executeOnMain(
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "probe_registry_button",
                ),
            )
            assertEquals(
                RemoteControlExecution.TapPerformed("probe_registry_button"),
                execution,
            )
            assertEquals(1, clicks)
            assertEquals(true, remoteDuringClick)
            assertEquals(
                false,
                RemoteControlDispatchContext.isRemoteDispatch(),
            )
        } finally {
            registration.close()
        }
    }
}
