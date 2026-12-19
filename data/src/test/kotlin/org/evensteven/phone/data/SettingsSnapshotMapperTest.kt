package org.evensteven.phone.data

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSnapshotMapperTest {

    @Test
    fun emptyMap_usesAllDefaults() {
        val settings = SettingsSnapshotMapper.map(emptyMap())

        assertEquals(AppSettings(), settings)
        assertEquals(ThemeMode.SYSTEM, settings.themeMode)
        assertTrue(settings.dynamicColor)
        assertTrue(settings.forceEmergencyViaSim)
        assertEquals(ListTapBehavior.SMART_REMEMBER, settings.listTapBehavior)
        assertEquals(DialpadCallButtonMode.SELECTED_LINE, settings.dialpadCallButtonMode)
        assertEquals(DialpadSkin.MATERIAL_PILLS, settings.dialpadSkin)
        assertFalse(settings.openDialpadOnStart)
        assertEquals(emptyList<AudioCodecPreference>(), settings.audioCodecPreferences)
        assertNull(settings.selectedLineId)
        assertFalse(settings.hasEverSelectedLine)
        assertTrue(settings.autoStartSipOnBoot)
        assertTrue(settings.nothingGlyphEnabled)
        assertFalse(settings.customRingbackEnabled)
        assertNull(settings.customRingbackPath)
        assertNull(settings.customRingbackName)
        assertFalse(settings.embeddedTailscaleEnabled)
        assertEquals("evensteven", settings.embeddedTailscaleHostname)
        assertEquals("", settings.embeddedTailscaleControlUrl)
        assertFalse(settings.pushEnabled)
        assertEquals(PushMode.UNIFIED_PUSH, settings.pushMode)
        assertEquals("", settings.pushDistributorPackage)
        assertEquals("", settings.pushUnifiedEndpoint)
        assertEquals("https://ntfy.sh", settings.pushNtfyServerUrl)
        assertEquals("", settings.pushNtfyTopic)
        assertFalse(settings.pushRfc8599Enabled)
        assertFalse(settings.pushWebPushEncrypted)
        assertFalse(settings.smsSavedSendersOnly)
        assertNull(settings.sipEngineChoiceRaw)
        assertFalse(settings.fsiExplainerDismissed)
        assertTrue(settings.debugEventStreamEnabled)
    }

    @Test
    fun themeModeComesFromCallerAndDefaultsToSystem() {
        assertEquals(ThemeMode.SYSTEM, SettingsSnapshotMapper.map(emptyMap()).themeMode)
        assertEquals(
            ThemeMode.DARK,
            SettingsSnapshotMapper.map(emptyMap<String, Any?>(), ThemeMode.DARK).themeMode
        )
    }

    @Test
    fun eachKey_decodesToSameValueAsRepository() {
        val alternateListTap = ListTapBehavior.entries.first { it != ListTapBehavior.SMART_REMEMBER }
        val alternateDialpadMode =
            DialpadCallButtonMode.entries.first { it != DialpadCallButtonMode.SELECTED_LINE }
        val alternateDialpadSkin = DialpadSkin.entries.first { it != DialpadSkin.MATERIAL_PILLS }
        val selectedLine = CallLineId.Sim(
            packageName = "com.example",
            componentClassName = "com.example.Sim",
            handleId = "h0",
            userId = 0
        )
        val values: Map<String, Any?> = mapOf(
            "dynamic_color" to false,
            "force_emergency_via_sim" to false,
            "list_tap_behavior" to alternateListTap.name,
            "dialpad_call_button_mode" to alternateDialpadMode.name,
            "dialpad_skin" to alternateDialpadSkin.name,
            "open_dialpad_on_start" to true,
            "sip_audio_codecs" to "OPUS/48000/2=1;PCMU/8000/1=0",
            "selected_line_key" to selectedLine.storageKey,
            "has_ever_selected_line" to true,
            "auto_start_sip_boot" to false,
            "nothing_glyph_enabled" to false,
            "custom_ringback_enabled" to true,
            "custom_ringback_path" to "/data/ringback.ogg",
            "custom_ringback_name" to "Ring.ogg",
            "embedded_ts_enabled" to true,
            "embedded_ts_hostname" to "my-phone",
            "embedded_ts_control_url" to "https://control.example",
            "push_enabled" to true,
            "push_mode" to PushMode.DIRECT_NTFY.name,
            "push_distributor_pkg" to "com.example.distributor",
            "push_unified_endpoint" to "https://push.example/endpoint",
            "push_ntfy_server_url" to "https://ntfy.example",
            "push_ntfy_topic" to "my-topic",
            "push_rfc8599_enabled" to true,
            "push_webpush_encrypted" to true,
            "sms_saved_senders_only" to true,
            "sip_engine_choice" to "PJSIP",
            "fsi_explainer_dismissed" to true,
            "debug_event_stream_enabled" to false
        )

        val settings = SettingsSnapshotMapper.map(values, ThemeMode.DARK)

        assertEquals(ThemeMode.DARK, settings.themeMode)
        assertFalse(settings.dynamicColor)
        assertFalse(settings.forceEmergencyViaSim)
        assertEquals(alternateListTap, settings.listTapBehavior)
        assertEquals(alternateDialpadMode, settings.dialpadCallButtonMode)
        assertEquals(alternateDialpadSkin, settings.dialpadSkin)
        assertTrue(settings.openDialpadOnStart)
        assertEquals(
            listOf(
                AudioCodecPreference("OPUS/48000/2", true),
                AudioCodecPreference("PCMU/8000/1", false)
            ),
            settings.audioCodecPreferences
        )
        assertEquals(selectedLine, settings.selectedLineId)
        assertTrue(settings.hasEverSelectedLine)
        assertFalse(settings.autoStartSipOnBoot)
        assertFalse(settings.nothingGlyphEnabled)
        assertTrue(settings.customRingbackEnabled)
        assertEquals("/data/ringback.ogg", settings.customRingbackPath)
        assertEquals("Ring.ogg", settings.customRingbackName)
        assertTrue(settings.embeddedTailscaleEnabled)
        assertEquals("my-phone", settings.embeddedTailscaleHostname)
        assertEquals("https://control.example", settings.embeddedTailscaleControlUrl)
        assertTrue(settings.pushEnabled)
        assertEquals(PushMode.DIRECT_NTFY, settings.pushMode)
        assertEquals("com.example.distributor", settings.pushDistributorPackage)
        assertEquals("https://push.example/endpoint", settings.pushUnifiedEndpoint)
        assertEquals("https://ntfy.example", settings.pushNtfyServerUrl)
        assertEquals("my-topic", settings.pushNtfyTopic)
        assertTrue(settings.pushRfc8599Enabled)
        assertTrue(settings.pushWebPushEncrypted)
        assertTrue(settings.smsSavedSendersOnly)
        assertEquals("PJSIP", settings.sipEngineChoiceRaw)
        assertTrue(settings.fsiExplainerDismissed)
        assertFalse(settings.debugEventStreamEnabled)
    }

    @Test
    fun wrongTypeValues_fallBackToDefaultsWithoutCoercion() {
        val wrongTypes: Map<String, Any?> = mapOf(
            // Strings like "true" must not be coerced to booleans.
            "dynamic_color" to "true",
            "force_emergency_via_sim" to 1,
            "list_tap_behavior" to 3,
            "dialpad_call_button_mode" to false,
            "dialpad_skin" to listOf("MATERIAL_PILLS"),
            "open_dialpad_on_start" to "false",
            "sip_audio_codecs" to 42,
            "selected_line_key" to true,
            "has_ever_selected_line" to 0,
            "auto_start_sip_boot" to "true",
            "nothing_glyph_enabled" to 1,
            "custom_ringback_enabled" to "true",
            "custom_ringback_path" to 5,
            "custom_ringback_name" to false,
            "embedded_ts_enabled" to "yes",
            "embedded_ts_hostname" to 7,
            "embedded_ts_control_url" to 8,
            "push_enabled" to "true",
            "push_mode" to 9,
            "push_distributor_pkg" to 10,
            "push_unified_endpoint" to 11,
            "push_ntfy_server_url" to 12,
            "push_ntfy_topic" to 13,
            "push_rfc8599_enabled" to "false",
            "push_webpush_encrypted" to "false",
            "sms_saved_senders_only" to "true",
            "sip_engine_choice" to 14,
            "fsi_explainer_dismissed" to "true",
            "debug_event_stream_enabled" to "false"
        )

        assertEquals(AppSettings(), SettingsSnapshotMapper.map(wrongTypes))
    }

    @Test
    fun unknownOrBlankEnumNames_fallBackToDefaults() {
        val values: Map<String, Any?> = mapOf(
            "list_tap_behavior" to "",
            "dialpad_call_button_mode" to "NOT_A_REAL_MODE",
            "dialpad_skin" to "   ",
            "push_mode" to "direct_ntfy" // valueOf is case-sensitive.
        )

        val settings = SettingsSnapshotMapper.map(values)

        assertEquals(ListTapBehavior.SMART_REMEMBER, settings.listTapBehavior)
        assertEquals(DialpadCallButtonMode.SELECTED_LINE, settings.dialpadCallButtonMode)
        assertEquals(DialpadSkin.MATERIAL_PILLS, settings.dialpadSkin)
        assertEquals(PushMode.UNIFIED_PUSH, settings.pushMode)
    }

    @Test
    fun blankTailscaleHostnameAndNtfyServerFallBackToDefaultsWhileNonBlankIsNotTrimmed() {
        val blankValues: Map<String, Any?> = mapOf(
            "embedded_ts_hostname" to "",
            "push_ntfy_server_url" to "   "
        )
        val blanks = SettingsSnapshotMapper.map(blankValues)
        assertEquals("evensteven", blanks.embeddedTailscaleHostname)
        assertEquals("https://ntfy.sh", blanks.pushNtfyServerUrl)

        val paddedValues: Map<String, Any?> = mapOf(
            "embedded_ts_hostname" to "  my-phone  ",
            "push_ntfy_server_url" to " https://ntfy.example "
        )
        val padded = SettingsSnapshotMapper.map(paddedValues)
        assertEquals("  my-phone  ", padded.embeddedTailscaleHostname)
        assertEquals(" https://ntfy.example ", padded.pushNtfyServerUrl)
    }

    @Test
    fun sipEngineChoiceRaw_isPreservedVerbatimIncludingBlankAndUnknownStrings() {
        val samples = listOf(
            "",
            "   ",
            "unknown-engine",
            "  PJSIP  ",
            "SYSTEM",
            "null"
        )
        for (raw in samples) {
            val settings = SettingsSnapshotMapper.map(mapOf("sip_engine_choice" to raw))
            assertEquals(raw, settings.sipEngineChoiceRaw)
        }

        assertNull(SettingsSnapshotMapper.map(emptyMap()).sipEngineChoiceRaw)
        assertNull(
            SettingsSnapshotMapper.map(mapOf<String, Any?>("sip_engine_choice" to null)).sipEngineChoiceRaw
        )
    }
}