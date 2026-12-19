package org.evensteven.phone.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.evensteven.phone.routing.RoutingPolicy
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.shell.settings.ShellPreferences
import java.util.UUID


    val AppSettings.routingPolicy: RoutingPolicy
        get() = RoutingPolicy(
            forceEmergencyViaSim = forceEmergencyViaSim,
            listTapBehavior = listTapBehavior
        )

    val AppSettings.screeningConfig: ScreeningConfig
        get() = ScreeningConfig(
            enabled = screeningEnabled,
            rejectUnknown = screeningRejectUnknown,
            rejectWithheld = screeningRejectWithheld,
            foreignPrefixes = screeningForeignPrefixes,
            explicitDeny = screeningExplicitDeny,
            explicitAllow = screeningExplicitAllow,
        )

class SettingsRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val shellPreferences = ShellPreferences(context)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val current: AppSettings get() = _settings.value

    private fun load(): AppSettings {
        val base = SettingsSnapshotMapper.map(
            values = prefs.all,
            themeMode = shellPreferences.themeMode
        )
        // #36 screening policy decodes from the same prefs map via its codec
        // (rebased onto the #211 mapper load; AppSettings defaults stay fail-open).
        val screening = ScreeningConfigCodec.decode(prefs.all)
        return base.copy(
            screeningEnabled = screening.enabled,
            screeningRejectUnknown = screening.rejectUnknown,
            screeningRejectWithheld = screening.rejectWithheld,
            screeningForeignPrefixes = screening.foreignPrefixes,
            screeningExplicitDeny = screening.explicitDeny,
            screeningExplicitAllow = screening.explicitAllow,
        )
    }

    fun setThemeMode(mode: ThemeMode) {
        shellPreferences.themeMode = mode
        _settings.value = _settings.value.copy(themeMode = mode)
    }

    fun setDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DYNAMIC_COLOR, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(dynamicColor = enabled)
    }

    fun setForceEmergencyViaSim(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FORCE_EMERGENCY_SIM, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(forceEmergencyViaSim = enabled)
    }

    fun setListTapBehavior(behavior: ListTapBehavior) {
        prefs.edit().putString(KEY_LIST_TAP_BEHAVIOR, SettingsValueEncoder.encodeListTapBehavior(behavior)).apply()
        _settings.value = _settings.value.copy(listTapBehavior = behavior)
    }

    fun setDialpadCallButtonMode(mode: DialpadCallButtonMode) {
        prefs.edit().putString(KEY_DIALPAD_BUTTON_MODE, SettingsValueEncoder.encodeDialpadCallButtonMode(mode)).apply()
        _settings.value = _settings.value.copy(dialpadCallButtonMode = mode)
    }

    fun setDialpadSkin(skin: DialpadSkin) {
        prefs.edit().putString(KEY_DIALPAD_SKIN, SettingsValueEncoder.encodeDialpadSkin(skin)).apply()
        _settings.value = _settings.value.copy(dialpadSkin = skin)
    }

    fun setOpenDialpadOnStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OPEN_DIALPAD_ON_START, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(openDialpadOnStart = enabled)
    }

    fun setAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        val serialized = SettingsValueEncoder.encodeAudioCodecPreferences(preferences)
        prefs.edit().putString(KEY_AUDIO_CODECS, serialized).apply()
        _settings.value = _settings.value.copy(audioCodecPreferences = preferences)
    }

    fun setSelectedLine(lineId: CallLineId?, markAsUserChosen: Boolean = true) {
        val nextHasEver = if (markAsUserChosen && lineId != null) true else _settings.value.hasEverSelectedLine
        prefs.edit()
            .putString(KEY_SELECTED_LINE, SettingsValueEncoder.encodeSelectedLineKey(lineId))
            .putBoolean(KEY_HAS_EVER_SELECTED, SettingsValueEncoder.encodeBoolean(nextHasEver))
            .apply()
        _settings.value = _settings.value.copy(
            selectedLineId = lineId,
            hasEverSelectedLine = nextHasEver
        )
    }

    fun setAutoStartSipOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_BOOT, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(autoStartSipOnBoot = enabled)
    }

    fun isAutoStartSipOnBoot(): Boolean = _settings.value.autoStartSipOnBoot

    fun setNothingGlyphEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLYPH_ENABLED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(nothingGlyphEnabled = enabled)
    }

    fun isNothingGlyphEnabled(): Boolean = _settings.value.nothingGlyphEnabled

    fun setCustomRingbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RINGBACK_ENABLED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(customRingbackEnabled = enabled)
    }

    fun setCustomRingbackFile(path: String?, name: String?, enabled: Boolean) {
        prefs.edit()
            .putString(KEY_RINGBACK_PATH, SettingsValueEncoder.encodeString(path))
            .putString(KEY_RINGBACK_NAME, SettingsValueEncoder.encodeString(name))
            .putBoolean(KEY_RINGBACK_ENABLED, SettingsValueEncoder.encodeBoolean(enabled))
            .apply()
        _settings.value = _settings.value.copy(
            customRingbackPath = path,
            customRingbackName = name,
            customRingbackEnabled = enabled
        )
    }

    fun setEmbeddedTailscaleEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EMBEDDED_TS_ENABLED, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(embeddedTailscaleEnabled = enabled)
    }

    fun setEmbeddedTailscaleConfig(hostname: String, controlUrl: String) {
        val cleanHost = SettingsValueEncoder.encodeEmbeddedTailscaleHostname(hostname)
        val cleanControl = SettingsValueEncoder.encodeEmbeddedTailscaleControlUrl(controlUrl)
        prefs.edit()
            .putString(KEY_EMBEDDED_TS_HOSTNAME, cleanHost)
            .putString(KEY_EMBEDDED_TS_CONTROL_URL, cleanControl)
            .apply()
        _settings.value = _settings.value.copy(
            embeddedTailscaleHostname = cleanHost,
            embeddedTailscaleControlUrl = cleanControl
        )
    }

    fun setPushEnabled(enabled: Boolean) {
        val current = _settings.value
        val choice = when {
            !enabled -> PushWakeChoice.ALWAYS_ON
            current.pushWakeChoice == PushWakeChoice.ALWAYS_ON -> PushWakeChoice.fromLegacy(true, current.pushMode)
            else -> current.pushWakeChoice
        }
        val mirroredMode = when (choice) {
            PushWakeChoice.NTFY -> PushMode.DIRECT_NTFY
            PushWakeChoice.UNIFIED_PUSH -> PushMode.UNIFIED_PUSH
            PushWakeChoice.GOOGLE, PushWakeChoice.ALWAYS_ON -> current.pushMode
        }
        val mirroredEnabled = choice != PushWakeChoice.ALWAYS_ON
        prefs.edit()
            .putBoolean(KEY_PUSH_ENABLED, SettingsValueEncoder.encodeBoolean(mirroredEnabled))
            .putString(KEY_PUSH_MODE, SettingsValueEncoder.encodePushMode(mirroredMode))
            .putString(KEY_PUSH_WAKE_CHOICE, SettingsValueEncoder.encodePushWakeChoice(choice))
            .apply()
        _settings.value = current.copy(
            pushEnabled = mirroredEnabled,
            pushMode = mirroredMode,
            pushWakeChoice = choice
        )
    }

    fun setPushMode(mode: PushMode) {
        val current = _settings.value
        val choice = PushWakeChoice.fromLegacy(current.pushEnabled, mode)
        prefs.edit()
            .putString(KEY_PUSH_MODE, SettingsValueEncoder.encodePushMode(mode))
            .putString(KEY_PUSH_WAKE_CHOICE, SettingsValueEncoder.encodePushWakeChoice(choice))
            .apply()
        _settings.value = current.copy(
            pushMode = mode,
            pushWakeChoice = choice
        )
    }

    fun setPushWakeChoice(choice: PushWakeChoice) {
        val current = _settings.value
        val mirroredEnabled = choice != PushWakeChoice.ALWAYS_ON
        val mirroredMode = when (choice) {
            PushWakeChoice.UNIFIED_PUSH -> PushMode.UNIFIED_PUSH
            PushWakeChoice.NTFY -> PushMode.DIRECT_NTFY
            PushWakeChoice.ALWAYS_ON, PushWakeChoice.GOOGLE -> current.pushMode
        }
        prefs.edit()
            .putString(KEY_PUSH_WAKE_CHOICE, SettingsValueEncoder.encodePushWakeChoice(choice))
            .putBoolean(KEY_PUSH_ENABLED, SettingsValueEncoder.encodeBoolean(mirroredEnabled))
            .putString(KEY_PUSH_MODE, SettingsValueEncoder.encodePushMode(mirroredMode))
            .apply()
        _settings.value = current.copy(
            pushWakeChoice = choice,
            pushEnabled = mirroredEnabled,
            pushMode = mirroredMode
        )
    }

    fun setPushDistributorPackage(pkg: String) {
        val clean = SettingsValueEncoder.encodePushDistributorPackage(pkg)
        prefs.edit().putString(KEY_PUSH_DISTRIBUTOR, clean).apply()
        _settings.value = _settings.value.copy(pushDistributorPackage = clean)
    }

    fun setPushUnifiedEndpoint(endpoint: String) {
        val clean = SettingsValueEncoder.encodePushUnifiedEndpoint(endpoint)
        prefs.edit().putString(KEY_PUSH_UNIFIED_ENDPOINT, clean).apply()
        _settings.value = _settings.value.copy(pushUnifiedEndpoint = clean)
    }

    fun setPushNtfyConfig(serverUrl: String, topic: String) {
        val cleanServer = SettingsValueEncoder.encodePushNtfyServerUrl(serverUrl)
        val cleanTopic = SettingsValueEncoder.encodePushNtfyTopic(topic)
        prefs.edit()
            .putString(KEY_PUSH_NTFY_SERVER_URL, cleanServer)
            .putString(KEY_PUSH_NTFY_TOPIC, cleanTopic)
            .apply()
        _settings.value = _settings.value.copy(
            pushNtfyServerUrl = cleanServer,
            pushNtfyTopic = cleanTopic
        )
    }

    fun setPushNtfyTopic(topic: String) {
        val cleanTopic = SettingsValueEncoder.encodePushNtfyTopic(topic)
        prefs.edit().putString(KEY_PUSH_NTFY_TOPIC, cleanTopic).apply()
        _settings.value = _settings.value.copy(pushNtfyTopic = cleanTopic)
    }

    fun setPushRfc8599Enabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_RFC8599, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(pushRfc8599Enabled = enabled)
    }

    fun setPushWebPushEncrypted(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PUSH_WEBPUSH, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(pushWebPushEncrypted = enabled)
    }

    fun setRecordingConsentEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RECORDING_CONSENT, enabled).apply()
        _settings.value = _settings.value.copy(recordingConsentEnabled = enabled)
    }

    fun isRecordingConsentEnabled(): Boolean = _settings.value.recordingConsentEnabled

    fun setSmsSavedSendersOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMS_SAVED_SENDERS_ONLY, SettingsValueEncoder.encodeSmsSavedSendersOnly(enabled)).apply()
        _settings.value = _settings.value.copy(smsSavedSendersOnly = enabled)
    }

    fun setFsiExplainerDismissed(dismissed: Boolean) {
        prefs.edit().putBoolean(KEY_FSI_EXPLAINER_DISMISSED, SettingsValueEncoder.encodeBoolean(dismissed)).apply()
        _settings.value = _settings.value.copy(fsiExplainerDismissed = dismissed)
    }

    /**
     * #489 debug stream master switch. Stored like every other setting; the
     * consumer ANDs it with BuildConfig.DEBUG so release stays inert.
     * No developer-settings UI exists yet, so this accessor is the switch.
     */
    fun setDebugEventStreamEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEBUG_EVENT_STREAM, SettingsValueEncoder.encodeBoolean(enabled)).apply()
        _settings.value = _settings.value.copy(debugEventStreamEnabled = enabled)
    }

    fun isDebugEventStreamEnabled(): Boolean = _settings.value.debugEventStreamEnabled

    /** Stores the raw value verbatim; unknown strings are preserved, never mapped to a default. Null removes the key (absent). */
    fun setSipEngineChoiceRaw(raw: String?) {
        prefs.edit().putString(KEY_SIP_ENGINE_CHOICE, SettingsValueEncoder.encodeSipEngineChoiceRaw(raw)).apply()
        _settings.value = _settings.value.copy(sipEngineChoiceRaw = raw)
    }

    fun setScreeningConfig(config: ScreeningConfig) {
        val encoded = ScreeningConfigCodec.encode(config)
        prefs.edit()
            .putBoolean(ScreeningConfigCodec.KEY_ENABLED, encoded[ScreeningConfigCodec.KEY_ENABLED] as Boolean)
            .putBoolean(ScreeningConfigCodec.KEY_REJECT_UNKNOWN, encoded[ScreeningConfigCodec.KEY_REJECT_UNKNOWN] as Boolean)
            .putBoolean(ScreeningConfigCodec.KEY_REJECT_WITHHELD, encoded[ScreeningConfigCodec.KEY_REJECT_WITHHELD] as Boolean)
            .putString(ScreeningConfigCodec.KEY_FOREIGN_PREFIXES, encoded[ScreeningConfigCodec.KEY_FOREIGN_PREFIXES] as String)
            .putString(ScreeningConfigCodec.KEY_EXPLICIT_DENY, encoded[ScreeningConfigCodec.KEY_EXPLICIT_DENY] as String)
            .putString(ScreeningConfigCodec.KEY_EXPLICIT_ALLOW, encoded[ScreeningConfigCodec.KEY_EXPLICIT_ALLOW] as String)
            .apply()
        // Re-decode to normalize (trim/drop blanks) exactly as persisted.
        val normalized = ScreeningConfigCodec.decode(encoded)
        _settings.value = _settings.value.copy(
            screeningEnabled = normalized.enabled,
            screeningRejectUnknown = normalized.rejectUnknown,
            screeningRejectWithheld = normalized.rejectWithheld,
            screeningForeignPrefixes = normalized.foreignPrefixes,
            screeningExplicitDeny = normalized.explicitDeny,
            screeningExplicitAllow = normalized.explicitAllow,
        )
    }

    fun getOrCreatePushToken(): String {
        val existing = prefs.getString(KEY_PUSH_UP_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_PUSH_UP_TOKEN, created).apply()
        return created
    }

    companion object {
        private const val PREFS_NAME = "evensteven_settings"
        private const val KEY_DYNAMIC_COLOR = SettingsSnapshotMapper.KEY_DYNAMIC_COLOR
        private const val KEY_FORCE_EMERGENCY_SIM = SettingsSnapshotMapper.KEY_FORCE_EMERGENCY_SIM
        private const val KEY_LIST_TAP_BEHAVIOR = SettingsSnapshotMapper.KEY_LIST_TAP_BEHAVIOR
        private const val KEY_DIALPAD_BUTTON_MODE = SettingsSnapshotMapper.KEY_DIALPAD_BUTTON_MODE
        private const val KEY_DIALPAD_SKIN = SettingsSnapshotMapper.KEY_DIALPAD_SKIN
        private const val KEY_OPEN_DIALPAD_ON_START = SettingsSnapshotMapper.KEY_OPEN_DIALPAD_ON_START
        private const val KEY_AUDIO_CODECS = SettingsSnapshotMapper.KEY_AUDIO_CODECS
        private const val KEY_SELECTED_LINE = SettingsSnapshotMapper.KEY_SELECTED_LINE
        private const val KEY_HAS_EVER_SELECTED = SettingsSnapshotMapper.KEY_HAS_EVER_SELECTED
        private const val KEY_AUTO_START_BOOT = SettingsSnapshotMapper.KEY_AUTO_START_BOOT
        private const val KEY_GLYPH_ENABLED = SettingsSnapshotMapper.KEY_GLYPH_ENABLED
        private const val KEY_RINGBACK_ENABLED = SettingsSnapshotMapper.KEY_RINGBACK_ENABLED
        private const val KEY_RINGBACK_PATH = SettingsSnapshotMapper.KEY_RINGBACK_PATH
        private const val KEY_RINGBACK_NAME = SettingsSnapshotMapper.KEY_RINGBACK_NAME
        private const val KEY_EMBEDDED_TS_ENABLED = SettingsSnapshotMapper.KEY_EMBEDDED_TS_ENABLED
        private const val KEY_EMBEDDED_TS_HOSTNAME = SettingsSnapshotMapper.KEY_EMBEDDED_TS_HOSTNAME
        private const val KEY_EMBEDDED_TS_CONTROL_URL = SettingsSnapshotMapper.KEY_EMBEDDED_TS_CONTROL_URL
        private const val KEY_PUSH_ENABLED = SettingsSnapshotMapper.KEY_PUSH_ENABLED
        private const val KEY_PUSH_MODE = SettingsSnapshotMapper.KEY_PUSH_MODE
        private const val KEY_PUSH_WAKE_CHOICE = SettingsSnapshotMapper.KEY_PUSH_WAKE_CHOICE
        private const val KEY_PUSH_DISTRIBUTOR = SettingsSnapshotMapper.KEY_PUSH_DISTRIBUTOR
        private const val KEY_PUSH_UNIFIED_ENDPOINT = SettingsSnapshotMapper.KEY_PUSH_UNIFIED_ENDPOINT
        private const val KEY_PUSH_NTFY_SERVER_URL = SettingsSnapshotMapper.KEY_PUSH_NTFY_SERVER_URL
        private const val KEY_PUSH_NTFY_TOPIC = SettingsSnapshotMapper.KEY_PUSH_NTFY_TOPIC
        private const val KEY_PUSH_RFC8599 = SettingsSnapshotMapper.KEY_PUSH_RFC8599
        private const val KEY_PUSH_WEBPUSH = SettingsSnapshotMapper.KEY_PUSH_WEBPUSH
        private const val KEY_RECORDING_CONSENT = SettingsSnapshotMapper.KEY_RECORDING_CONSENT
        private const val KEY_SMS_SAVED_SENDERS_ONLY = SettingsSnapshotMapper.KEY_SMS_SAVED_SENDERS_ONLY
        private const val KEY_FSI_EXPLAINER_DISMISSED = SettingsSnapshotMapper.KEY_FSI_EXPLAINER_DISMISSED
        private const val KEY_DEBUG_EVENT_STREAM = SettingsSnapshotMapper.KEY_DEBUG_EVENT_STREAM
        private const val KEY_SIP_ENGINE_CHOICE = SettingsSnapshotMapper.KEY_SIP_ENGINE_CHOICE
        private const val KEY_PUSH_UP_TOKEN = "push_up_token"
    }
}
