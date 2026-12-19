package org.evensteven.phone.diagnostics

import org.evensteven.remotecontrol.EvenStevenEvent
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import org.evensteven.remotecontrol.EvenStevenEventJson
import org.evensteven.remotecontrol.EvenStevenEventSink
import org.evensteven.remotecontrol.EvenStevenTextDeduper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the in-call event sites (issue #489): exactly one press per
 * physical press, DTMF digit never emitted, disabled emitter inert, sanitizer
 * applied to every free-text field. Pure JVM - no Compose, no device.
 */
class InCallEventSitesTest {

    private class RecordingSink : EvenStevenEventSink {
        val events = ArrayList<EvenStevenEvent>()
        override fun emit(event: EvenStevenEvent) {
            events += event
        }
    }

    private fun dispatcher(sink: RecordingSink, enabled: Boolean = true) =
        EvenStevenEventDispatcher(
            sink = sink,
            clock = { 1_000L },
            wallClock = { 1_700_000_000_000L },
            enabled = enabled,
        )

    @Test
    fun every_in_call_press_tag_emits_exactly_one_event() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        for (tag in InCallTags.ALL) {
            val before = sink.events.size
            val event = if (tag == InCallTags.DTMF_KEY) {
                InCallEventSites.pressDtmf(d)
            } else {
                InCallEventSites.pressButton(d, tag)
            }
            assertNotNull("no event for $tag", event)
            assertEquals("exactly one event for $tag", before + 1, sink.events.size)
            assertEquals(tag, (sink.events.last() as EvenStevenEvent.Press).tag)
        }
        assertEquals(InCallTags.ALL.size, sink.events.size)
        assertEquals(InCallTags.ALL.size, InCallTags.ALL.toSet().size) // no duplicate tags
    }

    @Test
    fun dtmf_press_carries_literal_key_and_never_the_digit() {
        val sink = RecordingSink()
        InCallEventSites.pressDtmf(dispatcher(sink))
        val press = sink.events.single() as EvenStevenEvent.Press
        assertEquals(EvenStevenEvent.Press.DTMF_KEY, press.key)
        assertEquals("incall_dtmf_key", press.tag)
        val json = EvenStevenEventJson.toJson(press)
        // base timestamps are the only numbers; the payload has no digit at all
        val payload = json.substringAfter("\"type\":\"press\"")
        assertFalse(payload.any { it.isDigit() })
    }

    @Test
    fun disabled_dispatcher_emits_nothing_for_any_site() {
        val sink = RecordingSink()
        val d = dispatcher(sink, enabled = false)
        for (tag in InCallTags.ALL) {
            if (tag == InCallTags.DTMF_KEY) InCallEventSites.pressDtmf(d)
            else InCallEventSites.pressButton(d, tag)
        }
        InCallEventSites.pressTile(d, "incall_mute", active = false, enabled = true, stateDescription = "Off")
        InCallEventSites.textShown(d, EvenStevenTextDeduper(), "status", "status_line", "Active")
        assertEquals(0, sink.events.size)
    }

    @Test
    fun tile_press_captures_before_state_from_params() {
        val sink = RecordingSink()
        InCallEventSites.pressTile(
            dispatcher(sink),
            tag = "incall_mute",
            active = true,
            enabled = true,
            stateDescription = "On"
        )
        val press = sink.events.single() as EvenStevenEvent.Press
        assertEquals("incall_mute", press.tag)
        assertEquals("active=true;enabled=true;state=On", press.before)
        assertNull("after is carried by the following call_state event", press.after)
    }

    @Test
    fun disabled_tile_emits_nothing_because_compose_never_invokes_it() {
        val sink = RecordingSink()
        assertNull(
            InCallEventSites.pressTile(
                dispatcher(sink), "incall_hold", active = false, enabled = false, stateDescription = null
            )
        )
        assertEquals(0, sink.events.size)
    }

    @Test
    fun untagged_tile_uses_the_fallback_tag() {
        val sink = RecordingSink()
        InCallEventSites.pressTile(dispatcher(sink), null, active = false, enabled = true, stateDescription = null)
        assertEquals(InCallEventSites.TAG_TILE_FALLBACK, (sink.events.single() as EvenStevenEvent.Press).tag)
    }

    @Test
    fun text_shown_is_deduped_on_distinct_value() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        val deduper = EvenStevenTextDeduper()
        assertNotNull(InCallEventSites.textShown(d, deduper, "status_line", "status_line", "Active"))
        assertNull(InCallEventSites.textShown(d, deduper, "status_line", "status_line", "Active"))
        assertNotNull(InCallEventSites.textShown(d, deduper, "status_line", "status_line", "On hold"))
        assertEquals(2, sink.events.size)
    }

    @Test
    fun status_line_timer_digits_are_never_part_of_the_text() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        val deduper = EvenStevenTextDeduper()
        // The UI emits the PHASE LABEL only, keyed by phase; the 500 ms timer
        // value ("0:01", "0:02"...) never reaches the emitter.
        for (tick in 0..10) {
            InCallEventSites.textShown(d, deduper, "status_line", "status_line", "Active")
        }
        assertEquals(1, sink.events.size)
        assertFalse((sink.events.single() as EvenStevenEvent.Text).text.contains(":"))
    }

    @Test
    fun secrets_and_identities_never_reach_the_event_json() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        val inputs = listOf(
            "password=hunter2",
            "token: abcdef123456",
            "Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
            // message-like text: identifying numbers are masked; message bodies
            // have no schema field at all (see EvenStevenEvent KDoc).
            "message from +1 (555) 123-4567: 1234 Main St",
            "sip alice.smith@example.org",
            "line ${org.evensteven.remotecontrol.EvenStevenEventSanitizer.sanitizeLineLabel("Steve's SIP", "sip")}",
        )
        for (input in inputs) {
            d.text("toast", input)
            d.press("incall_answer_button", before = input)
        }
        val output = sink.events.joinToString("\n") { EvenStevenEventJson.toJson(it) }
        val forbidden = listOf(
            "hunter2", "abcdef123456", "eyJhbGciOiJIUzI1NiJ9",
            "555", "4567", "1234", "alice.smith", "example.org", "Steve's SIP",
        )
        for (value in forbidden) assertFalse("leaked: $value", output.contains(value))
    }

    @Test
    fun non_lab_line_label_never_appears() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        d.text("toast", org.evensteven.remotecontrol.EvenStevenEventSanitizer.sanitizeLineLabel("Steve's SIP", "sip"))
        d.text("toast", org.evensteven.remotecontrol.EvenStevenEventSanitizer.sanitizeLineLabel("Lab Test 1", "sip"))
        val texts = sink.events.map { (it as EvenStevenEvent.Text).text }
        assertEquals(listOf("sip", "Lab Test 1"), texts)
    }

    @Test
    fun press_before_state_is_sanitized() {
        val sink = RecordingSink()
        InCallEventSites.pressButton(dispatcher(sink), InCallTags.ANSWER, before = "number=+1 555 123 4567")
        val before = (sink.events.single() as EvenStevenEvent.Press).before!!
        assertFalse(before.contains("555"))
        assertTrue(before.contains("***67"))
    }
}
