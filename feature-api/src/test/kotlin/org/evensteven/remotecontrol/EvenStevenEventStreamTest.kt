package org.evensteven.remotecontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvenStevenEventStreamTest {

    private class RecordingSink : EvenStevenEventSink {
        val events = ArrayList<EvenStevenEvent>()
        override fun emit(event: EvenStevenEvent) {
            events += event
        }
    }

    // ------------------------------------------------------------------
    // ring buffer
    // ------------------------------------------------------------------

    @Test
    fun ring_evicts_oldest_first_and_counts_total_across_eviction() {
        val ring = EvenStevenEventRingBuffer(capacity = 2)
        ring.record(EvenStevenEvent.Text(1, 1, null, "toast", "a"))
        ring.record(EvenStevenEvent.Text(2, 2, null, "toast", "b"))
        ring.record(EvenStevenEvent.Text(3, 3, null, "toast", "c"))
        assertEquals(2, ring.size)
        assertEquals(3L, ring.totalRecorded)
        assertEquals(listOf("b", "c"), ring.snapshot().map { (it as EvenStevenEvent.Text).text })
    }

    @Test
    fun ring_canonical_json_is_deterministic_and_parseable() {
        val ring = EvenStevenEventRingBuffer(capacity = 4)
        ring.record(EvenStevenEvent.Press(1, 10, "incall", "incall_mute"))
        ring.record(EvenStevenEvent.Mic(2, 20, "incall", muted = true))
        val first = ring.toCanonicalJson()
        assertEquals(first, ring.toCanonicalJson())
        val parsed = JSONObject(first)
        assertEquals(1, parsed.getInt("schemaVersion"))
        assertEquals(4, parsed.getInt("capacity"))
        assertEquals(2, parsed.getJSONArray("events").length())
        assertEquals("press", parsed.getJSONArray("events").getJSONObject(0).getString("type"))
        assertFalse(first.contains('\n'))
    }

    @Test
    fun ring_sink_adapter_records() {
        val ring = EvenStevenEventRingBuffer(4)
        val sink = ring.asSink()
        sink.emit(EvenStevenEvent.Text(1, 1, null, "toast", "x"))
        assertEquals(1, ring.size)
    }

    // ------------------------------------------------------------------
    // deduper
    // ------------------------------------------------------------------

    @Test
    fun deduper_suppresses_same_value_per_key_only() {
        val d = EvenStevenTextDeduper()
        assertTrue(d.shouldEmit("status_line", "Active"))
        assertFalse(d.shouldEmit("status_line", "Active"))
        assertTrue(d.shouldEmit("status_line", "On hold"))
        assertTrue(d.shouldEmit("other", "Active"))
        d.reset("status_line")
        assertTrue(d.shouldEmit("status_line", "On hold"))
    }

    // ------------------------------------------------------------------
    // dispatcher: exactly-once press, before/after capture, disabled inert
    // ------------------------------------------------------------------

    private fun dispatcher(sink: RecordingSink, enabled: Boolean = true) =
        EvenStevenEventDispatcher(
            sink = sink,
            clock = { 1_234L },
            wallClock = { 1_700_000_000_000L },
            enabled = enabled,
        )

    @Test
    fun press_emits_exactly_one_event_and_captures_before_after() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        val event = d.press(
            tag = "incall_mute",
            screen = "incall",
            before = "active=false;enabled=true;state=Off",
            after = "active=true;enabled=true;state=On",
        )
        assertEquals(1, sink.events.size)
        val press = sink.events.single() as EvenStevenEvent.Press
        assertEquals("incall_mute", press.tag)
        assertEquals("active=false;enabled=true;state=Off", press.before)
        assertEquals("active=true;enabled=true;state=On", press.after)
        assertEquals(1_234L, press.tMono)
        assertEquals(1_700_000_000_000L, press.tWall)
        assertEquals(press, event)
    }

    @Test
    fun press_without_after_state_is_null_and_documented() {
        val sink = RecordingSink()
        dispatcher(sink).press(tag = "incall_hold")
        assertNull((sink.events.single() as EvenStevenEvent.Press).after)
    }

    @Test
    fun disabled_dispatcher_emits_zero_events() {
        val sink = RecordingSink()
        val d = dispatcher(sink, enabled = false)
        assertNull(d.press("incall_mute"))
        assertNull(d.text("toast", "hello"))
        assertNull(d.callState("ACTIVE"))
        assertNull(d.stats(EvenStevenEvent.Stats(0, 0, null, engine = "linphone")))
        assertNull(d.frame(EvenStevenFrameStream.SHOWN, "first_frame"))
        assertNull(d.audioRoute(playback = "EARPIECE"))
        assertNull(d.mic(muted = true))
        assertEquals(0, sink.events.size)
    }

    @Test
    fun disabling_after_construction_is_inert_too() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        d.press("incall_mute")
        d.enabled = false
        d.press("incall_mute")
        assertEquals(1, sink.events.size)
    }

    @Test
    fun stats_mapping_preserves_nulls_and_sanitizes_codec() {
        val sink = RecordingSink()
        dispatcher(sink).stats(
            EvenStevenEvent.Stats(
                0, 0, null, engine = "linphone", audioCodec = "opus",
                videoCodec = null, bitrateKbps = null
            )
        )
        val stats = sink.events.single() as EvenStevenEvent.Stats
        assertEquals("linphone", stats.engine)
        assertEquals("opus", stats.audioCodec)
        assertNull(stats.videoCodec)
        assertNull(stats.bitrateKbps)
        assertNull(stats.framesSent)
    }

    @Test
    fun text_and_press_are_sanitized_at_the_dispatcher_boundary() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        d.text("toast", "OTP sent to alice@example.org from +1 555 123 4567")
        d.press("incall_answer_button", before = "+1 555 123 4567")
        val text = (sink.events[0] as EvenStevenEvent.Text).text
        val before = (sink.events[1] as EvenStevenEvent.Press).before!!
        for (value in listOf(text, before)) {
            assertFalse(value.contains("alice"))
            assertFalse(value.contains("example"))
            assertFalse(value.contains("555"))
            assertFalse(value.contains("4567"))
        }
    }

    @Test
    fun secrets_never_reach_the_output_json() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        val secrets = listOf(
            "password=hunter2",
            "token: abcdef123456",
            "api_key=sk-live-9f8e7d6c5b4a",
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abc.def",
            "secret 0123456789abcdef0123456789abcdef",
        )
        for (secret in secrets) d.text("toast", secret)
        val output = sink.events.joinToString("\n") { EvenStevenEventJson.toJson(it) }
        for (leak in listOf("hunter2", "abcdef123456", "sk-live", "eyJhbGciOiJIUzI1NiJ9", "0123456789abcdef0123456789abcdef")) {
            assertFalse("leaked: $leak", output.contains(leak))
        }
        // every emitted line stays valid one-line JSON
        for (event in sink.events) JSONObject(EvenStevenEventJson.toJson(event))
    }

    @Test
    fun message_like_text_with_identity_is_masked() {
        val sink = RecordingSink()
        dispatcher(sink).text("toast", "Message from Bob at 416-555-0199: see you at 1234 Main St")
        val text = (sink.events.single() as EvenStevenEvent.Text).text
        assertFalse(text.contains("0199"))
        assertFalse(text.contains("1234"))
        assertTrue(text.contains("***99"))
        assertTrue(text.contains("***34"))
    }

    @Test
    fun frame_dispatcher_maps_stream_names() {
        val sink = RecordingSink()
        val d = dispatcher(sink)
        d.frame(EvenStevenFrameStream.SENT, "first_frame")
        d.frame(EvenStevenFrameStream.SHOWN, "no_frame_2s", sinceMs = 2_000)
        assertEquals("sent", (sink.events[0] as EvenStevenEvent.Frame).stream)
        assertEquals("shown", (sink.events[1] as EvenStevenEvent.Frame).stream)
        assertEquals(2_000L, (sink.events[1] as EvenStevenEvent.Frame).sinceMs)
    }
}
