package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #489 W3: schema-shaped payload codec (#502 shapes) + planner
 * decisions, incl. the emergency hard-block paths (targetNumber, TEXT
 * arming, dialpad-value + call-button tap, dialpad-value + KEY enter)
 * and node-state refusals. Pure JVM.
 */
class RemoteControlActionPlannerTest {

    private fun node(
        nodeId: String,
        testTag: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        enabled: Boolean = true,
        value: String? = null,
        text: String? = null,
    ) = SeenNode(
        nodeId = nodeId,
        testTag = testTag,
        clickable = clickable,
        editable = editable,
        enabled = enabled,
        value = value,
        text = text,
    )

    private fun snapshotWith(vararg nodes: SeenNode) = SeenScreenSnapshot(
        capturedAtMs = 1L,
        activityName = "Probe",
        remoteControlActive = true,
        root = SeenNode(nodeId = "root", children = nodes.toList()),
    )

    private fun dialerSnapshot(dialedValue: String?, viaText: Boolean = false) = snapshotWith(
        node(
            nodeId = "dialpad_number_textfield",
            testTag = "dialpad_number_textfield",
            editable = true,
            value = if (viaText) null else dialedValue,
            text = if (viaText) dialedValue else null,
        ),
        node(
            nodeId = "dialpad_single_pill_call_button",
            testTag = "dialpad_single_pill_call_button",
            clickable = true,
        ),
        node(
            nodeId = "main_lines_settings_button",
            testTag = "main_lines_settings_button",
            clickable = true,
        ),
    )

    // ---------------------------------------------------------------
    // Payload writer/parser (#502 schema shapes)
    // ---------------------------------------------------------------

    @Test
    fun payloadRoundtripsEveryKind() {
        val cases = listOf(
            // Writer defaults scope to "screen" (schema default).
            RemoteControlActionRequest(RemoteControlActionKind.SEEN, scope = "screen"),
            RemoteControlActionRequest(RemoteControlActionKind.SEEN, scope = "full"),
            RemoteControlActionRequest(
                RemoteControlActionKind.TAP,
                targetId = "incall_mute_tile",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.LONG_PRESS,
                targetId = "dialpad_backspace",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.TEXT,
                targetId = "dialpad_number_textfield",
                text = "+1 (902) 555-0100 \"x\" \\ ✓\n",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.KEY,
                key = "back",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.KEY,
                key = "dpad_down",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.DTMF,
                digit = '#',
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.SWIPE,
                targetId = "recents_list",
                text = "dialpad_sheet",
                key = "up",
            ),
        )
        for (request in cases) {
            assertEquals(request, RemoteControlActionPayload.parse(
                RemoteControlActionPayload.toCanonicalJson(request),
            ))
        }
    }

    @Test
    fun payloadWriterEmitsSchemaShapes() {
        assertEquals(
            """{"scope":"screen"}""",
            RemoteControlActionPayload.toCanonicalJson(
                RemoteControlActionRequest(RemoteControlActionKind.SEEN),
            ),
        )
        assertEquals(
            """{"op":"tap","ref":"incall_mute_tile"}""",
            RemoteControlActionPayload.toCanonicalJson(
                RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "incall_mute_tile"),
            ),
        )
        assertEquals(
            """{"op":"text_input","ref":"dialpad_number_textfield","value":"902"}""",
            RemoteControlActionPayload.toCanonicalJson(
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "902",
                ),
            ),
        )
        assertEquals(
            """{"op":"key","keyCode":"DPAD_DOWN"}""",
            RemoteControlActionPayload.toCanonicalJson(
                RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "dpad_down"),
            ),
        )
        assertEquals(
            """{"op":"key","dtmf":"#"}""",
            RemoteControlActionPayload.toCanonicalJson(
                RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '#'),
            ),
        )
    }

    @Test
    fun payloadParseRejectsShapeViolations() {
        val rejected = listOf(
            // trailing garbage / not an object / trailing whitespace
            """{"scope":"screen"}x""",
            """{"scope":"screen"} """,
            """[]""",
            """"""",
            // duplicate + unknown keys (incl. pre-schema dialect keys)
            """{"op":"tap","ref":"a","ref":"b"}""",
            """{"op":"tap","ref":"a","bogus":null}""",
            """{"action":"tap","targetId":"a"}""",
            """{"action":"seen"}""",
            // non-string values
            """{"op":7}""",
            """{"op":"key","dtmf":7}""",
            """{"op":"tap","ref":true}""",
            // bad escapes / raw control char / unterminated
            """{"op":"text_input","ref":"a","value":"\x"}""",
            "{\"op\":\"text_input\",\"ref\":\"a\",\"value\":\"b\tc\"}",
            """{"op":"text_input","ref":"a","value":"unterminated}""",
            // seen-get shape violations
            """{"scope":"everything"}""",
            """{"op":"seen"}""",
            // tap/long_press violations
            """{"op":"tap"}""",
            """{"op":"tap","ref":"  "}""",
            """{"op":"tap","ref":"a","value":"y"}""",
            """{"op":"long_press"}""",
            // text_input violations
            """{"op":"text_input","ref":"a"}""",
            """{"op":"text_input","value":"x"}""",
            // key violations
            """{"op":"key"}""",
            """{"op":"key","keyCode":"F5"}""",
            """{"op":"key","keyCode":"back"}""",
            """{"op":"key","keyCode":"BACK","dtmf":"5"}""",
            """{"op":"key","keyCode":"BACK","ref":"a"}""",
            """{"op":"key","dtmf":"12"}""",
            """{"op":"key","dtmf":"x"}""",
            """{"op":"key","dtmf":""}""",
            // swipe violations
            """{"op":"swipe","fromRef":"a"}""",
            """{"op":"swipe","fromRef":"a","toRef":"b","direction":"sideways"}""",
        )
        for (json in rejected) {
            assertNull("expected reject: $json", RemoteControlActionPayload.parse(json))
        }
    }

    @Test
    fun payloadParseAcceptsSchemaVariants() {
        // Empty seen payload = default scope.
        assertEquals(
            RemoteControlActionRequest(RemoteControlActionKind.SEEN),
            RemoteControlActionPayload.parse("""{}"""),
        )
        assertEquals(
            RemoteControlActionRequest(RemoteControlActionKind.SEEN, scope = "full"),
            RemoteControlActionPayload.parse("""{"scope":"full","sinceRevision":"r7"}"""),
        )
        // Shuffled keys + whitespace inside the object.
        assertEquals(
            RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '5'),
            RemoteControlActionPayload.parse("""{ "dtmf" : "5" , "op" : "key" }"""),
        )
        // keyCode single digit is a DTMF request.
        assertEquals(
            RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '9'),
            RemoteControlActionPayload.parse("""{"op":"key","keyCode":"9"}"""),
        )
        // Empty TEXT clears the field: valid.
        val cleared = RemoteControlActionPayload.parse(
            """{"op":"text_input","ref":"dialpad_number_textfield","value":""}""",
        )
        assertEquals("", cleared?.text)
        // DTMF A-D parse (schema alphabet) but the planner refuses them (no such key).
        val dtmfA = RemoteControlActionPayload.parse("""{"op":"key","dtmf":"A"}""")
        assertEquals('A', dtmfA?.digit)
    }

    // ---------------------------------------------------------------
    // Planner node-state decisions
    // ---------------------------------------------------------------

    @Test
    fun plannerSeenTapTextKeyDtmfHappyPaths() {
        val snap = snapshotWith(
            node("incall_mute_tile", "incall_mute_tile", clickable = true),
            node("field", "dialpad_number_textfield", editable = true, value = ""),
            node("incall_dtmf_key_5", "incall_dtmf_key_5", clickable = true),
            node("incall_dtmf_key_star", "incall_dtmf_key_star", clickable = true),
            node("incall_dtmf_key_hash", "incall_dtmf_key_hash", clickable = true),
        )
        assertEquals(
            RemoteControlActionPlan.Seen,
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.SEEN),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Tap("incall_mute_tile"),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "incall_mute_tile"),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.SetText("field", "902"),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "902",
                ),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.KeyPress("enter"),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "enter"),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Dtmf("incall_dtmf_key_star", '*'),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '*'),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Dtmf("incall_dtmf_key_hash", '#'),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '#'),
            ),
        )
    }

    @Test
    fun plannerRefusesNotFoundNotClickableNotEditableBadShapeAndUnsupported() {
        val snap = snapshotWith(
            node("plain_text", "some_text"),
            node("off_button", "off_button", clickable = true, enabled = false),
            node("ro_field", "ro_field"),
        )
        fun plan(req: RemoteControlActionRequest) = RemoteControlActionPlanner.plan(snap, req)

        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "missing")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "some_text")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP, targetId = "off_button")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE),
            plan(
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "ro_field",
                    text = "x",
                ),
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND),
            plan(RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = '3')),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "f5")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.TAP)),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = 'x')),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
            plan(RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = 'A')),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.UNSUPPORTED_ACTION),
            plan(RemoteControlActionRequest(RemoteControlActionKind.LONG_PRESS, targetId = "some_text")),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.UNSUPPORTED_ACTION),
            plan(
                RemoteControlActionRequest(
                    RemoteControlActionKind.SWIPE,
                    targetId = "a",
                    text = "b",
                    key = "up",
                ),
            ),
        )
    }

    // ---------------------------------------------------------------
    // Emergency hard-block (planner layer, defense in depth)
    // ---------------------------------------------------------------

    @Test
    fun plannerBlocksEmergencyTargetNumberForAllNonSeenKinds() {
        val snap = dialerSnapshot("9025550100")
        for (req in listOf(
            RemoteControlActionRequest(
                RemoteControlActionKind.TAP,
                targetId = "main_lines_settings_button",
                targetNumber = "9-1-1",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.DTMF,
                digit = '9',
                targetNumber = "tel:112",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.TEXT,
                targetId = "dialpad_number_textfield",
                text = "600",
                targetNumber = "+911",
            ),
            RemoteControlActionRequest(
                RemoteControlActionKind.LONG_PRESS,
                targetId = "main_lines_settings_button",
                targetNumber = "911",
            ),
        )) {
            assertEquals(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
                RemoteControlActionPlanner.plan(snap, req),
            )
        }
        // SEEN is read-only: an emergency targetNumber does not block it.
        assertEquals(
            RemoteControlActionPlan.Seen,
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.SEEN,
                    targetNumber = "911",
                ),
            ),
        )
    }

    @Test
    fun plannerBlocksTextArmingAnEmergencyNumberButAllowsLongerLookalike() {
        val snap = dialerSnapshot("")
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "911",
                ),
            ),
        )
        // "9115550100" is a normal long number, not an emergency target.
        assertTrue(
            RemoteControlActionPlanner.plan(
                snap,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TEXT,
                    targetId = "dialpad_number_textfield",
                    text = "9115550100",
                ),
            ) is RemoteControlActionPlan.SetText,
        )
    }

    @Test
    fun plannerBlocksCallButtonTapWhenDialpadHoldsEmergencyButNotOtherTaps() {
        val armed = dialerSnapshot("911")
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                armed,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ),
        )
        // Same armed dialpad, unrelated tap still plans fine.
        assertTrue(
            RemoteControlActionPlanner.plan(
                armed,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "main_lines_settings_button",
                ),
            ) is RemoteControlActionPlan.Tap,
        )
        // Emergency check precedes node lookup: absent call button still
        // reports EMERGENCY_NUMBER (fail-closed ordering).
        val noButton = snapshotWith(
            node(
                "dialpad_number_textfield",
                "dialpad_number_textfield",
                editable = true,
                value = "112",
            ),
        )
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                noButton,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ),
        )
        // Long lookalike number in the field does not block the call tap.
        val longNumber = dialerSnapshot("9115550100")
        assertTrue(
            RemoteControlActionPlanner.plan(
                longNumber,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ) is RemoteControlActionPlan.Tap,
        )
        // T9 mode: number rendered as Text (no editable value) still arms.
        val t9Armed = dialerSnapshot("999", viaText = true)
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                t9Armed,
                RemoteControlActionRequest(
                    RemoteControlActionKind.TAP,
                    targetId = "dialpad_single_pill_call_button",
                ),
            ),
        )
    }

    @Test
    fun plannerBlocksKeyEnterWhenDialpadHoldsEmergency() {
        // IME Go on the keyboard-mode number field places the call, so
        // KEY enter is call-equivalent when the dialpad is emergency-armed.
        val armed = dialerSnapshot("112")
        assertEquals(
            RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
            RemoteControlActionPlanner.plan(
                armed,
                RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "enter"),
            ),
        )
        // Other keys on the same armed dialpad still plan.
        assertTrue(
            RemoteControlActionPlanner.plan(
                armed,
                RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "back"),
            ) is RemoteControlActionPlan.KeyPress,
        )
        // Enter with a harmless number plans fine.
        val harmless = dialerSnapshot("9025550100")
        assertTrue(
            RemoteControlActionPlanner.plan(
                harmless,
                RemoteControlActionRequest(RemoteControlActionKind.KEY, key = "enter"),
            ) is RemoteControlActionPlan.KeyPress,
        )
    }

    @Test
    fun auditMappingMirrorsPlanOutcomes() {
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_EMERGENCY,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_CONFLICT,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_MALFORMED,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_MALFORMED,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.UNSUPPORTED_ACTION),
                dispatched = false,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.ACCEPTED,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Tap("x"),
                dispatched = true,
            ),
        )
        assertEquals(
            RemoteControlAuditOutcome.REJECTED_CONFLICT,
            RemoteControlActionAudit.auditOutcomeFor(
                RemoteControlActionPlan.Tap("x"),
                dispatched = false,
            ),
        )
    }

    @Test
    fun wireErrorCodesMatchSchemaEnum() {
        fun code(reason: RemoteControlActionPlan.Reason) =
            RemoteControlActionPlan.Rejected(reason).wireErrorCode()
        assertEquals("EMERGENCY_NUMBER_BLOCKED", code(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER))
        assertEquals("REF_NOT_FOUND", code(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND))
        assertEquals("NOT_ENABLED", code(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE))
        assertEquals("NOT_ENABLED", code(RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE))
        assertEquals("INVALID_PAYLOAD", code(RemoteControlActionPlan.Reason.INVALID_REQUEST))
        assertEquals("UNSUPPORTED_ACTION", code(RemoteControlActionPlan.Reason.UNSUPPORTED_ACTION))
    }
}
