package org.evensteven.phone.ui.settings

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.feature.FeatureAction
import org.evensteven.feature.FeatureReadModel
import org.evensteven.feature.OptionalFeature
import org.evensteven.phone.remote.RegisterRemoteControlHost
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.network.EmbeddedTailscaleState
import org.evensteven.phone.network.EmbeddedTailscaleStatus
import org.evensteven.phone.network.TailscaleStatus
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.evensteven.phone.push.UnifiedPushProtocol
import org.evensteven.phone.push.WebPushCrypto
import org.evensteven.phone.service.SipEngineSettingsState
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.service.canUseFullScreenIntentCompat
import org.evensteven.phone.service.shouldShowFsiExplainer
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sms.SmsRoleAction
import org.evensteven.phone.telecom.ScreeningRoleAction

/**
 * Settings sheet entry point (signature preserved for callers).
 *
 * This file is now only the wiring shell: it owns sheet/dialog visibility
 * state, platform launchers (battery-optimization refresh, ringback picker),
 * repository/runtime adapters, and LazyColumn assembly with the original
 * keys/contentTypes. Section UI lives in sibling files with narrow
 * immutable inputs/events:
 * - [SimSectionHeader]/[SimLineCard]/[SipSectionHeader]/[SipAccountCard] (SettingsLinesSections.kt)
 * - [DefaultDialerBanner]/[BatteryOptimizationBanner]/[TailscaleSettingsCard]/[PushSettingsCard] (SettingsNetworkSections.kt)
 * - [RoutingSettingsSection]/[AppearanceSettingsSection] (SettingsAppearanceSections.kt)
 * - [CallScreeningBanner] (SettingsNetworkSections.kt), [ScreeningSettingsSection] (SettingsScreeningSections.kt)
 *   Theme choice is shared with the shell through the existing
 *   onSetThemeMode -> SettingsRepository -> ShellPreferences path and
 *   shell-ui theme strings; no shell edits required.
 * - Dialogs in SettingsDialogs.kt / SettingsAccountDialogs.kt.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinesAndSettingsSheet(
    simInventory: SimInventory,
    sipAccounts: List<SipAccount>,
    statuses: Map<String, AccountStatus>,
    sipLogsFlow: StateFlow<List<String>>,
    sipLoggingEnabledFlow: StateFlow<Boolean>,
    onSetSipLoggingEnabled: (Boolean) -> Unit,
    onClearSipLogs: () -> Unit,
    sipEngineSettingsFlow: StateFlow<SipEngineSettingsState>,
    onRequestSipEngine: (SipEngineKind) -> Unit,
    tailscaleStatus: TailscaleStatus,
    embeddedTailscaleStatus: EmbeddedTailscaleStatus,
    currentTailscaleAuthKey: String,
    onRefreshTailscale: () -> Unit,
    onOpenTailscale: () -> Unit,
    onToggleEmbeddedTailscale: (Boolean) -> Unit,
    onOpenEmbeddedTailscaleLogin: () -> Unit,
    onConfigureEmbeddedTailscale: (hostname: String, authKey: String, controlUrl: String) -> Unit,
    onLogoutEmbeddedTailscale: () -> Unit,
    settings: AppSettings,
    isDefaultDialer: Boolean,
    onRequestDefaultDialer: () -> Unit,
    screeningRoleAction: ScreeningRoleAction,
    onRequestScreeningRole: () -> Unit,
    smsRoleAction: SmsRoleAction,
    onRequestSmsRole: () -> Unit,
    onSetScreeningEnabled: (Boolean) -> Unit,
    onSetScreeningRejectUnknown: (Boolean) -> Unit,
    onSetScreeningRejectWithheld: (Boolean) -> Unit,
    onSetScreeningRules: (deny: Set<String>, allow: Set<String>) -> Unit,
    onRenameSim: (CallLineId.Sim, String) -> Unit,
    onSaveSipAccount: (SipAccount) -> Unit,
    onDeleteSipAccount: (String) -> Unit,
    onToggleSipAccount: (SipAccount, Boolean) -> Unit,
    onReconnectAllSip: () -> Unit,
    onSetForceEmergencyViaSim: (Boolean) -> Unit,
    onSetListTapBehavior: (ListTapBehavior) -> Unit,
    onSetDialpadCallButtonMode: (DialpadCallButtonMode) -> Unit,
    onSetDialpadSkin: (DialpadSkin) -> Unit,
    onSetOpenDialpadOnStart: (Boolean) -> Unit,
    onLoadAudioCodecs: () -> List<AudioCodecInfo>,
    onSaveAudioCodecs: (List<AudioCodecPreference>) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSetDynamicColor: (Boolean) -> Unit,
    onSetCustomRingbackEnabled: (Boolean) -> Unit,
    onPickCustomRingback: (Uri) -> Result<String>,
    onResetCustomRingback: () -> Unit,
    onSetAutoStartSip: (Boolean) -> Unit,
    onSetGlyphEnabled: (Boolean) -> Unit,
    onSetRecordingConsentEnabled: (Boolean) -> Unit, // #60 persisted opt-in producer
    featureReadModelFlow: StateFlow<FeatureReadModel>,
    onFeatureAction: (OptionalFeature, FeatureAction) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var renamingSim by remember { mutableStateOf<SimLineDescriptor?>(null) }
    var editingSip by remember { mutableStateOf<SipAccount?>(null) }
    var isCreatingSip by remember { mutableStateOf(false) }
    var showEmergencyConfirm by remember { mutableStateOf(false) }
    var showSipLogs by remember { mutableStateOf(false) }
    var showFaq by remember { mutableStateOf(false) }
    var showPrivacyNotice by remember { mutableStateOf(false) }
    var showEmbeddedTsConfig by remember { mutableStateOf(false) }
    var showPushConfig by remember { mutableStateOf(false) }
    val app = remember { EvenStevenApp.instance }
    val pushRuntimeState by app.pushNotificationManager.state.collectAsState()
    val distributors = remember { UnifiedPushProtocol.discoverDistributors(context) }
    val featureModel by featureReadModelFlow.collectAsState()
    val sipEngineSettings by sipEngineSettingsFlow.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var isIgnoringBatteryOpt by remember {
        mutableStateOf(
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(context.packageName)
            }.getOrDefault(true)
        )
    }
    var canUseFsi by remember {
        mutableStateOf(runCatching { canUseFullScreenIntentCompat(context) }.getOrDefault(true))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = runCatching {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.isIgnoringBatteryOptimizations(context.packageName)
                }.getOrDefault(true)
                canUseFsi = runCatching { canUseFullScreenIntentCompat(context) }.getOrDefault(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var audioCodecsForDialog by remember { mutableStateOf<List<AudioCodecInfo>?>(null) }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onPickCustomRingback(uri)
                .onSuccess { name ->
                    Toast.makeText(
                        context,
                        context.getString(R.string.custom_ringback_saved, name),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .onFailure {
                    Toast.makeText(
                        context,
                        context.getString(R.string.custom_ringback_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
        }
    }

    ModalBottomSheet(
        modifier = Modifier.testTag("settings_sheet"),
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        // bg-tests (#489 A): register this sheet window's host (see DialpadSheet).
        RegisterRemoteControlHost(
            activityName = "org.evensteven.phone.ui.MainActivity",
            activeTab = { null },
            openDialogs = { listOf("settings_sheet") },
        )
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp)
        ) {
            item(key = "header", contentType = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_title),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(R.string.settings_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { showFaq = true },
                        modifier = Modifier.testTag("settings_faq_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.HelpOutline,
                            contentDescription = stringResource(R.string.faq_title)
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
            }

            item(key = "default_dialer", contentType = "banner") {
                DefaultDialerBanner(
                    isDefaultDialer = isDefaultDialer,
                    onRequestDefaultDialer = onRequestDefaultDialer
                )
            }

            item(key = "call_screening_role", contentType = "banner") {
                CallScreeningBanner(
                    action = screeningRoleAction,
                    onRequestScreeningRole = onRequestScreeningRole
                )
            }

            item(key = "sms_role", contentType = "banner") {
                SmsRoleBanner(
                    action = smsRoleAction,
                    onRequestSmsRole = onRequestSmsRole
                )
            }

            if (sipAccounts.any { it.enabled } && !isIgnoringBatteryOpt) {
                item(key = "battery_opt_banner", contentType = "banner") {
                    BatteryOptimizationBanner(
                        onOpenBatterySettings = {
                            val opened = runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                )
                            }.isSuccess
                            if (!opened) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null)
                                        )
                                    )
                                }
                            }
                        }
                    )
                }
            }

            if (
                shouldShowFsiExplainer(
                    sdkInt = Build.VERSION.SDK_INT,
                    canUseFsi = canUseFsi,
                    dismissed = settings.fsiExplainerDismissed
                )
            ) {
                item(key = "fsi_explainer", contentType = "banner") {
                    FullScreenIntentExplainerBanner(
                        onOpenSettings = { openFullScreenIntentSettings(context) },
                        onDismiss = { app.settingsRepository.setFsiExplainerDismissed(true) }
                    )
                }
            }

            item(key = "tailscale_card", contentType = "banner") {
                TailscaleSettingsCard(
                    state = TailscaleCardState(
                        embeddedEnabled = settings.embeddedTailscaleEnabled,
                        embeddedState = embeddedTailscaleStatus.state,
                        embeddedTailscaleIp = embeddedTailscaleStatus.tailscaleIp,
                        embeddedDetail = embeddedTailscaleStatus.detail,
                        embeddedLoginUrl = embeddedTailscaleStatus.loginUrl,
                        systemInstalled = tailscaleStatus.isInstalled,
                        systemConnected = tailscaleStatus.isConnected,
                        systemTailscaleIp = tailscaleStatus.tailscaleIp
                    ),
                    onToggleEmbedded = onToggleEmbeddedTailscale,
                    onOpenEmbeddedLogin = onOpenEmbeddedTailscaleLogin,
                    onConfigureClick = { showEmbeddedTsConfig = true },
                    onRefreshSystem = onRefreshTailscale,
                    onOpenSystem = onOpenTailscale
                )
            }

            item(key = "push_card", contentType = "push_card") {
                PushSettingsCard(
                    state = PushCardState(
                        pushEnabled = settings.pushEnabled,
                        pushConnected = pushRuntimeState.connected,
                        pushStatusDetail = pushRuntimeState.statusDetail,
                        pushMode = settings.pushMode,
                        displayEndpoint = pushRuntimeState.endpointUrl.ifBlank {
                            app.pushNotificationManager.currentDisplayEndpoint()
                        }
                    ),
                    onTogglePush = { enabled ->
                        app.settingsRepository.setPushEnabled(enabled)
                        if (enabled) {
                            SipForegroundService.start(context)
                        }
                        app.pushNotificationManager.startOrUpdate()
                        if (settings.pushRfc8599Enabled) {
                            app.callCoordinator.syncSipAccounts(sipAccounts)
                        }
                    },
                    onConfigureClick = { showPushConfig = true },
                    onCopyEndpointClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Push Endpoint", app.pushNotificationManager.currentShareableEndpoint()))
                        Toast.makeText(context, R.string.push_endpoint_copied, Toast.LENGTH_SHORT).show()
                    },
                    onTestWakeClick = {
                        app.pushNotificationManager.handleIncomingPushWake()
                        Toast.makeText(context, R.string.push_test_triggered, Toast.LENGTH_SHORT).show()
                    }
                )
            }

            item(key = "push_wake_choice", contentType = "push_wake_choice") {
                PushWakeChoiceSection(
                    state = PushWakeChoiceState(
                        selected = settings.pushWakeChoice,
                        distributorLabel = distributors.firstOrNull { it.packageName == settings.pushDistributorPackage }?.label
                            ?: distributors.firstOrNull()?.label.orEmpty(),
                        unifiedPushEndpoint = settings.pushUnifiedEndpoint,
                        ntfyServerUrl = settings.pushNtfyServerUrl,
                        ntfyTopic = settings.pushNtfyTopic,
                        runtimeConnected = pushRuntimeState.connected,
                        runtimeDetail = pushRuntimeState.statusDetail,
                        // zero-GMS build, Firebase/GMS excluded in app/build.gradle.kts and the
                        // manifest merger removal; no Google push code exists in this tree
                        googleAvailable = false,
                        sipRegisteredAccounts = statuses.values.count { it.state == RegistrationState.REGISTERED },
                        lastWakeAtMs = pushRuntimeState.lastWakeAtMs
                    ),
                    onSelect = { choice ->
                        app.settingsRepository.setPushWakeChoice(choice)
                        if (choice != PushWakeChoice.ALWAYS_ON) SipForegroundService.start(context)
                        app.pushNotificationManager.startOrUpdate()
                        if (settings.pushRfc8599Enabled) app.callCoordinator.syncSipAccounts(sipAccounts)
                    },
                    onConfigure = { showPushConfig = true },
                    onTest = { app.pushNotificationManager.handleIncomingPushWake() }
                )
            }

            item(key = "sim_header", contentType = "section_header") {
                SimSectionHeader(status = simInventory.status, hasLines = simInventory.lines.isNotEmpty())
            }

            items(simInventory.lines, key = { "sim_${it.id.storageKey}" }, contentType = { "sim_card" }) { sim ->
                SimLineCard(sim = sim, onRenameClick = { renamingSim = it })
            }

            item(key = "sip_header", contentType = "section_header") {
                SipSectionHeader(
                    isEmpty = sipAccounts.isEmpty(),
                    onReconnectAll = onReconnectAllSip,
                    onAddClick = {
                        editingSip = null
                        isCreatingSip = true
                    }
                )
            }

            items(sipAccounts, key = { "sip_${it.id}" }, contentType = { "sip_card" }) { acc ->
                SipAccountCard(
                    acc = acc,
                    status = statuses[acc.id],
                    onToggle = onToggleSipAccount,
                    onEditClick = {
                        editingSip = it
                        isCreatingSip = true
                    },
                    onDeleteClick = onDeleteSipAccount
                )
                MessageServerRow(acc)
            }

            item(key = "sip_engine", contentType = "settings_block") {
                SipEngineSection(
                    state = sipEngineSettings,
                    onSelect = onRequestSipEngine
                )
            }

            item(key = "strict_routing", contentType = "settings_block") {
                RoutingSettingsSection(
                    state = RoutingSectionState(
                        forceEmergencyViaSim = settings.forceEmergencyViaSim,
                        listTapBehavior = settings.listTapBehavior,
                        dialpadCallButtonMode = settings.dialpadCallButtonMode,
                        openDialpadOnStart = settings.openDialpadOnStart
                    ),
                    onForceEmergencyToggled = { enable ->
                        if (enable) onSetForceEmergencyViaSim(true) else showEmergencyConfirm = true
                    },
                    onSetListTapBehavior = onSetListTapBehavior,
                    onSetDialpadCallButtonMode = onSetDialpadCallButtonMode,
                    onSetOpenDialpadOnStart = onSetOpenDialpadOnStart
                )
            }

            item(key = "call_screening", contentType = "settings_block") {
                ScreeningSettingsSection(
                    state = ScreeningSectionState(
                        enabled = settings.screeningEnabled,
                        rejectUnknown = settings.screeningRejectUnknown,
                        rejectWithheld = settings.screeningRejectWithheld,
                        explicitDeny = settings.screeningExplicitDeny,
                        explicitAllow = settings.screeningExplicitAllow
                    ),
                    onSetScreeningEnabled = onSetScreeningEnabled,
                    onSetScreeningRejectUnknown = onSetScreeningRejectUnknown,
                    onSetScreeningRejectWithheld = onSetScreeningRejectWithheld,
                    onSetScreeningRules = onSetScreeningRules
                )
            }

            item(key = "appearance_audio", contentType = "settings_block") {
                AppearanceSettingsSection(
                    state = AppearanceSectionState(
                        themeMode = settings.themeMode,
                        dialpadSkin = settings.dialpadSkin,
                        dynamicColor = settings.dynamicColor,
                        showDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        customRingbackEnabled = settings.customRingbackEnabled,
                        customRingbackHasPath = !settings.customRingbackPath.isNullOrBlank(),
                        customRingbackName = settings.customRingbackName,
                        autoStartSipOnBoot = settings.autoStartSipOnBoot,
                        nothingGlyphEnabled = settings.nothingGlyphEnabled,
                        recordingConsentEnabled = settings.recordingConsentEnabled
                    ),
                    onSetThemeMode = onSetThemeMode,
                    onSetDialpadSkin = onSetDialpadSkin,
                    onSetDynamicColor = onSetDynamicColor,
                    onCustomRingbackToggled = { enabled ->
                        if (enabled && settings.customRingbackPath.isNullOrBlank()) {
                            audioPickerLauncher.launch(arrayOf("audio/*"))
                        } else {
                            onSetCustomRingbackEnabled(enabled)
                        }
                    },
                    onPickRingbackClick = { audioPickerLauncher.launch(arrayOf("audio/*")) },
                    onResetRingback = onResetCustomRingback,
                    onOpenAudioCodecs = { audioCodecsForDialog = onLoadAudioCodecs() },
                    onSetAutoStartSip = onSetAutoStartSip,
                    onSetGlyphEnabled = onSetGlyphEnabled,
                    onSetRecordingConsentEnabled = onSetRecordingConsentEnabled,
                    onShowFaq = { showFaq = true },
                    onShowPrivacyNotice = { showPrivacyNotice = true },
                    showSipLogs = showSipLogs,
                    onToggleSipLogs = { showSipLogs = !showSipLogs }
                )
            }

            item(key = "features", contentType = "settings_block") {
                FeatureSettingsSection(model = featureModel, onAction = onFeatureAction)
            }

            // #489 W4: remote-control kill switch. Off ends any active
            // session immediately (banner tap does the same). Pairing is
            // via adb-provisioned keys in debug (RemoteControlKeyStore).
            item(key = "remote_control", contentType = "settings_block") {
                val rcState by app.remoteControlSessionManager.state.collectAsState()
                val pairedKeyCount = remember {
                    runCatching { app.remoteControlKeyStore.listKeys().size }
                        .getOrDefault(0)
                }
                Column {
                    SettingsSectionHeader(
                        title = stringResource(R.string.remote_control_settings_title)
                    )
                    SettingsSwitchRow(
                        title = stringResource(R.string.remote_control_settings_title),
                        subtitle = stringResource(R.string.remote_control_settings_subtitle),
                        checked = rcState.isEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                app.remoteControlSessionManager.enable()
                                // #489 W6: settings opt-in also arms the W1
                                // listener (marker file = SFS keep-alive).
                                runCatching {
                                    org.evensteven.phone.remote.RemoteControlIntegration
                                        .writeEnabledMarker(context)
                                    org.evensteven.phone.remote.RemoteControlIntegration
                                        .startServer(context)
                                }
                            } else {
                                app.remoteControlSessionManager.stopAll()
                                runCatching {
                                    org.evensteven.phone.remote.RemoteControlIntegration
                                        .enabledMarker(context).delete()
                                }
                            }
                        },
                        testTag = "remote_control_enabled"
                    )
                    Text(
                        text = stringResource(R.string.remote_control_paired_keys, pairedKeyCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (showSipLogs) {
                item(key = "sip_log_panel", contentType = "sip_logs") {
                    SipLogPanel(
                        sipLogsFlow = sipLogsFlow,
                        sipLoggingEnabledFlow = sipLoggingEnabledFlow,
                        onSetSipLoggingEnabled = onSetSipLoggingEnabled,
                        onClearSipLogs = onClearSipLogs
                    )
                }
            }
        }
    }

    renamingSim?.let { sim ->
        SimRenameDialog(
            sim = sim,
            onRenameSim = onRenameSim,
            onDismiss = { renamingSim = null }
        )
    }

    if (showEmergencyConfirm) {
        EmergencyDisableDialog(
            onConfirm = {
                onSetForceEmergencyViaSim(false)
                showEmergencyConfirm = false
            },
            onDismiss = { showEmergencyConfirm = false }
        )
    }

    if (isCreatingSip) {
        SipAccountEditorDialog(
            existing = editingSip,
            embeddedTailscaleEnabled = settings.embeddedTailscaleEnabled,
            onSave = { account ->
                onSaveSipAccount(account)
                isCreatingSip = false
                editingSip = null
            },
            onDismiss = {
                isCreatingSip = false
                editingSip = null
            }
        )
    }

    if (showEmbeddedTsConfig) {
        EmbeddedTailscaleConfigDialog(
            initialHostname = settings.embeddedTailscaleHostname,
            initialAuthKey = currentTailscaleAuthKey,
            initialControlUrl = settings.embeddedTailscaleControlUrl,
            isRunning = embeddedTailscaleStatus.state == EmbeddedTailscaleState.RUNNING,
            onSave = { hostname, authKey, controlUrl ->
                onConfigureEmbeddedTailscale(hostname, authKey, controlUrl)
            },
            onLogout = { onLogoutEmbeddedTailscale() },
            onDismiss = { showEmbeddedTsConfig = false }
        )
    }

    if (showPushConfig) {
        PushConfigDialog(
            initialMode = settings.pushMode,
            initialDistributorPackage = settings.pushDistributorPackage,
            initialUnifiedEndpoint = settings.pushUnifiedEndpoint,
            initialNtfyServerUrl = settings.pushNtfyServerUrl,
            initialNtfyTopic = settings.pushNtfyTopic,
            initialNtfyToken = app.sipAccountRepository.getNtfyAuthToken(),
            initialRfc8599Enabled = settings.pushRfc8599Enabled,
            initialWebPushEncrypted = settings.pushWebPushEncrypted,
            shareableEndpointProvider = { mode, previewEndpoint, webPush ->
                if (mode == PushMode.UNIFIED_PUSH && webPush) {
                    WebPushCrypto.subscriptionJson(previewEndpoint, app.sipAccountRepository.getOrCreateWebPushKeys())
                } else {
                    previewEndpoint
                }
            },
            onSave = { save ->
                val prevDist = settings.pushDistributorPackage
                if (save.mode == PushMode.UNIFIED_PUSH && prevDist.isNotBlank() && prevDist != save.selectedDistributor) {
                    app.pushNotificationManager.unregisterUnifiedPushIfNeeded(prevDist)
                }
                app.settingsRepository.setPushMode(save.mode)
                if (save.mode == PushMode.UNIFIED_PUSH) {
                    app.settingsRepository.setPushDistributorPackage(save.selectedDistributor)
                } else {
                    app.settingsRepository.setPushNtfyConfig(save.ntfyServer, save.ntfyTopic)
                    app.sipAccountRepository.setNtfyAuthToken(save.ntfyToken)
                }
                app.settingsRepository.setPushRfc8599Enabled(save.rfc8599Enabled)
                app.settingsRepository.setPushWebPushEncrypted(save.webPushEncrypted)
                if (settings.pushEnabled) {
                    SipForegroundService.start(context)
                    app.pushNotificationManager.startOrUpdate()
                }
                app.callCoordinator.syncSipAccounts(sipAccounts)
            },
            onDismiss = { showPushConfig = false }
        )
    }

    audioCodecsForDialog?.let { initialCodecs ->
        AudioCodecsDialog(
            initialCodecs = initialCodecs,
            onSave = { updated ->
                onSaveAudioCodecs(audioCodecPreferencesForSave(updated))
                audioCodecsForDialog = null
            },
            onDismiss = { audioCodecsForDialog = null }
        )
    }

    if (showFaq) {
        FaqDialog(onDismiss = { showFaq = false })
    }

    if (showPrivacyNotice) {
        PrivacyNoticeDialog(onDismiss = { showPrivacyNotice = false })
    }
}

/**
 * Opens the per-app full-screen-intent settings page (API 34+). Guarded by
 * [android.content.pm.PackageManager.resolveActivity]; falls back to the
 * app-details page when the intent cannot be resolved or launched. Only
 * called from the settings explainer, which is visible on API 34+ only.
 */
@SuppressLint("NewApi")
private fun openFullScreenIntentSettings(context: Context) {
    val fsiIntent = Intent(
        Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
        Uri.fromParts("package", context.packageName, null)
    )
    if (fsiIntent.resolveActivity(context.packageManager) != null &&
        runCatching { context.startActivity(fsiIntent) }.isSuccess
    ) {
        return
    }
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
        )
    }
}
