package org.evensteven.phone.data

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val forceEmergencyViaSim: Boolean = true,
    val listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
    val dialpadCallButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
    val dialpadSkin: DialpadSkin = DialpadSkin.MATERIAL_PILLS,
    val openDialpadOnStart: Boolean = false,
    val audioCodecPreferences: List<AudioCodecPreference> = emptyList(),
    val selectedLineId: CallLineId? = null,
    val hasEverSelectedLine: Boolean = false,
    val autoStartSipOnBoot: Boolean = true,
    val nothingGlyphEnabled: Boolean = true,
    val customRingbackEnabled: Boolean = false,
    val customRingbackPath: String? = null,
    val customRingbackName: String? = null,
    val embeddedTailscaleEnabled: Boolean = false,
    val embeddedTailscaleHostname: String = "evensteven",
    val embeddedTailscaleControlUrl: String = "",
    val pushEnabled: Boolean = false,
    val pushMode: PushMode = PushMode.UNIFIED_PUSH,
    val pushDistributorPackage: String = "",
    val pushUnifiedEndpoint: String = "",
    val pushNtfyServerUrl: String = "https://ntfy.sh",
    val pushNtfyTopic: String = "",
    val pushRfc8599Enabled: Boolean = false,
    val pushWebPushEncrypted: Boolean = false,
    val pushWakeChoice: PushWakeChoice = PushWakeChoice.ALWAYS_ON,
    // Persisted opt-in for local call recording. Defaults off; a per-call
    // explicit tap consent is still required before anything is recorded.
    val recordingConsentEnabled: Boolean = false,
    // Persisted inbound-alert preference (#39): false (default) alerts
    // for every completed inbound message; true alerts only for resolved
    // saved contacts. Pure/proof layer only — no release runtime consumer
    // reads this yet.
    val smsSavedSendersOnly: Boolean = false,
    // Raw stored SIP engine choice; null = absent. Preserved verbatim
    // (unknown values included) — never mapped to an enum/default here.
    val sipEngineChoiceRaw: String? = null,
    // Local call-screening policy (#36). Defaults are fail-open: disabled and
    // no rules unless explicitly enabled.
    val screeningEnabled: Boolean = false,
    val screeningRejectUnknown: Boolean = false,
    val screeningRejectWithheld: Boolean = false,
    val screeningForeignPrefixes: Set<String> = emptySet(),
    val screeningExplicitDeny: Set<String> = emptySet(),
    val screeningExplicitAllow: Set<String> = emptySet(),
    // One-time dismissal of the settings-only full-screen-intent explainer.
    val fsiExplainerDismissed: Boolean = false,
    // #489 debug-only live-call event stream master switch. Defaults on so a
    // debug build streams out of the box; the consumer still ANDs it with
    // BuildConfig.DEBUG, so release builds are inert regardless of this value.
    val debugEventStreamEnabled: Boolean = true,
) {
}
