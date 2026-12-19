package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvenStevenEventSanitizerTest {

    private val s = EvenStevenEventSanitizer

    @Test
    fun digit_runs_shorter_than_four_are_kept() {
        assertEquals("SIP 486 Busy", s.maskNumbers("SIP 486 Busy"))
        assertEquals("key 5", s.maskNumbers("key 5"))
        assertEquals("0:00", s.maskNumbers("0:00"))
    }

    @Test
    fun four_digit_run_keeps_only_last_two() {
        assertEquals("code ***56", s.maskNumbers("code 123456"))
        assertEquals("***34", s.maskNumbers("1234"))
    }

    @Test
    fun international_number_is_masked_as_one_span() {
        val masked = s.maskNumbers("+1 (555) 123-4567")
        assertEquals("***67", masked)
        assertFalse(masked.contains("555"))
        assertFalse(masked.contains("123"))
    }

    @Test
    fun spaced_and_dashed_numbers_are_masked() {
        assertEquals("call ***00", s.maskNumbers("call 416 555 0100"))
        assertEquals("call ***89", s.maskNumbers("call 416-555-0189"))
    }

    @Test
    fun email_masks_user_and_domain() {
        val masked = s.maskEmails("alice.smith@example.org")
        assertEquals("***@***", masked)
        assertFalse(masked.contains("alice"))
        assertFalse(masked.contains("example"))
    }

    @Test
    fun sanitize_text_combines_rules() {
        val out = s.sanitizeText("SIP alice@example.org +1 555 010 9999")
        assertFalse(out.contains("alice"))
        assertFalse(out.contains("example"))
        assertFalse(out.contains("555"))
        assertTrue(out.contains("***@***"))
        assertTrue(out.contains("***99"))
    }

    @Test
    fun non_lab_account_label_is_suppressed_to_kind() {
        assertEquals("sip", s.sanitizeLineLabel("Steve's SIP", "sip"))
        assertEquals("sim", s.sanitizeLineLabel("Personal SIM 2", "sim"))
        assertEquals("sip", s.sanitizeLineLabel("", "sip"))
        assertEquals("sip", s.sanitizeLineLabel(null, "sip"))
    }

    @Test
    fun lab_account_label_is_kept_case_insensitively_and_masked() {
        assertEquals("Lab Test 1", s.sanitizeLineLabel("Lab Test 1", "sip"))
        assertEquals("lab ***67", s.sanitizeLineLabel("lab 555 123 4567", "sip"))
    }

    @Test
    fun unknown_kind_cannot_masquerade_as_personal_text() {
        assertEquals("line", s.sanitizeLineLabel("Alice", "Alice's phone"))
    }

    @Test
    fun dtmf_press_never_contains_the_digit() {
        val line = EvenStevenEventJson.toJson(
            EvenStevenEvent.Press(
                tMono = 1, tWall = 2, screen = "incall", tag = "incall_dtmf_key",
                key = EvenStevenEvent.Press.DTMF_KEY
            )
        )
        assertEquals("key", org.json.JSONObject(line).getString("key"))
        // the only digit in the event is the timestamp
        val withoutTimestamps = line.replace(Regex("\"t_mono\":\\d+"), "").replace(Regex("\"t_wall\":\\d+"), "")
        assertFalse(withoutTimestamps.contains('5'))
        assertFalse(withoutTimestamps.contains('9'))
    }

    @Test
    fun credential_shaped_fragments_are_redacted() {
        val secret = "hunter2"
        val out = s.sanitizeText("login password=$secret failed")
        assertFalse(out.contains(secret))
        assertTrue(out.contains("password=***"))
    }

    @Test
    fun bearer_tokens_are_redacted() {
        val token = "eyJhbGciOiJIUzI1NiJ9.payload.sig"
        val out = s.sanitizeText("Authorization: Bearer $token")
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(out.contains("***"))
    }

    @Test
    fun long_opaque_tokens_are_redacted() {
        val token = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val out = s.sanitizeText("value $token end")
        assertFalse(out.contains(token))
        assertTrue(out.contains("***"))
    }

    @Test
    fun text_is_bounded() {
        val out = s.sanitizeText("word ".repeat(100))
        assertTrue(out.length <= EvenStevenEventSanitizer.DEFAULT_MAX_TEXT_LENGTH + 1)
        assertTrue(out.endsWith("…"))
    }

    @Test
    fun sanitize_tag_keeps_catalog_ids_and_rejects_arbitrary_text() {
        assertEquals("incall_mute", s.sanitizeTag("incall_mute"))
        assertEquals("unknown", s.sanitizeTag("Steve's phone"))
        assertEquals("unknown", s.sanitizeTag("has space"))
    }
}
