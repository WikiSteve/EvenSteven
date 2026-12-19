package org.evensteven.remotecontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvenStevenEventJsonTest {

    private fun json(event: EvenStevenEvent): String = EvenStevenEventJson.toJson(event)

    @Test
    fun press_is_one_line_compact_and_keeps_base_key_order() {
        val line = json(
            EvenStevenEvent.Press(
                tMono = 1200L, tWall = 1_700_000_000_123L, screen = "incall",
                tag = "incall_mute", before = "active=false;enabled=true;state=Off", after = null
            )
        )
        assertFalse("must be a single line", line.contains('\n'))
        assertFalse("no pretty-print whitespace", line.contains(": "))
        assertEquals(
            "{\"t_mono\":1200,\"t_wall\":1700000000123,\"screen\":\"incall\",\"type\":\"press\"," +
                "\"tag\":\"incall_mute\",\"before\":\"active=false;enabled=true;state=Off\",\"after\":null,\"key\":null}",
            line
        )
        // base order is fixed
        assertTrue(line.indexOf("t_mono") < line.indexOf("t_wall"))
        assertTrue(line.indexOf("t_wall") < line.indexOf("screen"))
        assertTrue(line.indexOf("screen") < line.indexOf("type"))
        assertTrue(line.indexOf("type") < line.indexOf("tag"))
    }

    @Test
    fun press_without_screen_emits_json_null() {
        val line = json(EvenStevenEvent.Press(0, 0, null, "incall_answer_button"))
        assertTrue(line.contains("\"screen\":null"))
        assertEquals("incall_answer_button", JSONObject(line).getString("tag"))
    }

    @Test
    fun text_escapes_quotes_backslashes_and_controls() {
        val line = json(EvenStevenEvent.Text(1, 2, "main", "toast", "a\"b\\c\nd\te"))
        val parsed = JSONObject(line)
        assertEquals("a\"b\\c\nd\te", parsed.getString("text"))
        assertFalse(line.contains('\n'))
        assertTrue(line.contains("\\n"))
        assertTrue(line.contains("\\t"))
    }

    @Test
    fun stats_keeps_every_nullable_field_present_and_null_when_absent() {
        val line = json(EvenStevenEvent.Stats(5, 6, "coordinator", engine = "linphone"))
        val parsed = JSONObject(line)
        val expectedNullKeys = listOf(
            "duration_sec", "muted", "audio_route", "video_direction", "video_codec",
            "audio_codec", "frames_sent", "frames_shown", "video_fps_sent",
            "video_fps_shown", "bitrate_kbps", "packet_loss", "keyframe_requests",
            "jitter_ms", "delay_ms", "camera_facing", "camera_width", "camera_height"
        )
        for (key in expectedNullKeys) {
            assertTrue("missing key $key", parsed.has(key))
            assertTrue("$key must be JSON null", parsed.isNull(key))
        }
        assertEquals("linphone", parsed.getString("engine"))
    }

    @Test
    fun stats_populates_present_fields_and_formats_floats_plainly() {
        val line = json(
            EvenStevenEvent.Stats(
                7, 8, null, engine = "linphone", durationSec = 42, muted = false,
                bitrateKbps = 12.5f, jitterMs = 0.30000001f, delayMs = 60f,
                cameraWidth = 640, cameraHeight = 480, packetLoss = 3
            )
        )
        val parsed = JSONObject(line)
        assertEquals(42L, parsed.getLong("duration_sec"))
        assertEquals(false, parsed.getBoolean("muted"))
        assertEquals(12.5, parsed.getDouble("bitrate_kbps"), 0.001)
        assertEquals(0.3, parsed.getDouble("jitter_ms"), 0.001)
        assertEquals(60, parsed.getInt("delay_ms"))
        assertEquals(640, parsed.getInt("camera_width"))
        assertEquals(3, parsed.getInt("packet_loss"))
        assertFalse(line.contains("E-"))
    }

    @Test
    fun non_finite_floats_become_null_not_invalid_json() {
        val line = json(
            EvenStevenEvent.Frame(0, 0, null, "shown", "fps", fps = Float.NaN, sinceMs = 10)
        )
        val parsed = JSONObject(line)
        assertTrue(parsed.isNull("fps"))
        assertEquals(10L, parsed.getLong("since_ms"))
        assertEquals("shown", parsed.getString("stream"))
    }

    @Test
    fun every_event_type_serializes_to_parseable_one_line_json() {
        val events = listOf(
            EvenStevenEvent.Press(1, 1, "incall", "incall_dtmf_key", key = "key"),
            EvenStevenEvent.Text(1, 1, "main", "toast", "Copied"),
            EvenStevenEvent.CallState(1, 1, "coordinator", "ACTIVE", "CONNECTING", "phase", "connected", "linphone"),
            EvenStevenEvent.Stats(1, 1, null),
            EvenStevenEvent.Frame(1, 1, "incall", "sent", "first_frame"),
            EvenStevenEvent.AudioRoute(1, 1, "incall", "EARPIECE", "EARPIECE", "HEADSET"),
            EvenStevenEvent.Mic(1, 1, "incall", muted = true, available = true),
        )
        val types = events.map { JSONObject(json(it)).getString("type") }
        assertEquals(listOf("press", "text", "call_state", "stats", "frame", "audio_route", "mic"), types)
        for (event in events) assertFalse(json(event).contains('\n'))
    }
}
