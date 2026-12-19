package org.evensteven.phone.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import org.evensteven.feature.FeatureAction
import android.provider.ContactsContract
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.R
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.i18n.TelephoneSearch
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ContactMatch
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.service.CallPlacementResult
import org.evensteven.phone.service.CustomRingbackManager
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.phone.sms.SmsRoleAction
import org.evensteven.phone.sms.SmsRoleSupportHolder
import org.evensteven.phone.telecom.ScreeningRoleAction
import org.evensteven.phone.telecom.decideScreeningRoleAction
import org.evensteven.phone.ui.components.LinePickerDialog
import org.evensteven.phone.ui.components.StrictRouteErrorDialog
import org.evensteven.phone.ui.contacts.ContactCardSheet
import org.evensteven.phone.ui.dialpad.DialpadSheet
import org.evensteven.phone.ui.incall.InCallActivity
import org.evensteven.phone.ui.messages.MessageThreadSheet
import org.evensteven.phone.ui.messages.MessagesTab
import org.evensteven.phone.ui.messages.NewSipMessageDialog
import org.evensteven.phone.remote.RegisterRemoteControlHost
import org.evensteven.phone.ui.settings.LinesAndSettingsSheet
import org.evensteven.phone.ui.theme.EvenStevenTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val intentEvents = MutableStateFlow<IncomingIntentEvent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        parseIntent(intent)

        setContent {
            val app = EvenStevenApp.instance
            val settings by app.settingsRepository.settings.collectAsState()
            val pendingEvent by intentEvents.collectAsState()

            EvenStevenTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor
            ) {
                EvenStevenMainScreen(
                    incomingEvent = pendingEvent,
                    onConsumeIncomingEvent = { intentEvents.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        parseIntent(intent)
    }

    private fun parseIntent(intent: Intent?) {
        // Routing precedence lives in MainIntentRouter; only tel: parts are Uri-decoded there
        // (via decodeTel), so SIP %40 escapes can never turn into '@'.
        val route = MainIntentRouter.routeNullable(
            snapshot = intent?.let {
                MainIntentSnapshot(
                    openMessageThreadKey = it.getStringExtra(EXTRA_OPEN_MESSAGE_THREAD),
                    initialNumber = it.getStringExtra(EXTRA_INITIAL_NUMBER),
                    openLinePicker = it.getBooleanExtra(EXTRA_OPEN_LINE_PICKER, false),
                    dataScheme = it.data?.scheme,
                    dataSchemeSpecificPart = it.data?.schemeSpecificPart
                )
            },
            decodeTel = { Uri.decode(it) }
        )
        MainIntentRouter.toEvent(route)?.let { intentEvents.value = it }
    }

    companion object {
        const val EXTRA_INITIAL_NUMBER = "extra_initial_number"
        const val EXTRA_OPEN_LINE_PICKER = "extra_open_line_picker"
        const val EXTRA_OPEN_MESSAGE_THREAD = "extra_open_message_thread"
    }
}

// #489 catalog ids for controls rendered by two mutually exclusive
// layout branches: one const, one runtime instance — never both at once.
private const val TAG_MAIN_SET_DEFAULT_DIALER_BUTTON = "main_set_default_dialer_button"
private const val TAG_MAIN_DISMISS_DEFAULT_BANNER = "main_dismiss_default_banner"

@Composable
private fun EvenStevenMainScreen(
    incomingEvent: IncomingIntentEvent?,
    onConsumeIncomingEvent: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val app = EvenStevenApp.instance

    // Note: sipLogsFlow is intentionally NOT collected here so background SIP logs never recompose scrolling lists.
    val settings by app.settingsRepository.settings.collectAsState()
    val simInventory by app.simRepository.inventory.collectAsState()
    val sims = simInventory.lines
    val sipAccounts by app.sipAccountRepository.accounts.collectAsState()
    val sipStatuses by app.callCoordinator.accountStatuses.collectAsState()
    val availableLines by app.callCoordinator.availableLines.collectAsState()
    val callState by app.callCoordinator.callState.collectAsState()
    val callLogs by app.callLogRepository.callLogs.collectAsState()
    val favorites by app.callLogRepository.favorites.collectAsState()
    val tailscaleStatus by app.tailscaleMonitor.status.collectAsState()
    val embeddedTsStatus by app.embeddedTailscaleManager.status.collectAsState()
    val strictError by app.callCoordinator.lastStrictError.collectAsState()
    // #489 W4: REMOTE CONTROL banner state (visible only during a session).
    val remoteControlState by app.remoteControlSessionManager.state.collectAsState()
    val sipConversations by app.voipMessageRepository.conversations.collectAsState()
    val totalUnreadMessages by app.voipMessageRepository.totalUnreadCount.collectAsState()
    val messagesVersion by app.voipMessageRepository.messagesVersion.collectAsState()

    // #9: Int is natively Bundle-saveable, so a locale/config change keeps the
    // selected tab. A stale out-of-range index still clamps: snapshotNav() goes
    // through MainTab.fromIndex (RECENTS fallback) and the LaunchedEffect below
    // writes the corrected index back via applyNav().
    var selectedTab by rememberSaveable {
        mutableIntStateOf(MainNavigationDefaults.DEFAULT_TAB.index)
    }
    // Carrier SMS history in Messages (issue #42 overnight §1-B):
    // proof-flavor provider reads merged over the SIP conversations.
    // Release builds have no CarrierSmsHistorySupport impl -> empty.
    var carrierConversations by remember { mutableStateOf<List<org.evensteven.phone.model.VoipConversation>>(emptyList()) }
    var carrierVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(selectedTab, carrierVersion) {
        if (selectedTab == MainTab.MESSAGES.index &&
            org.evensteven.phone.sms.CarrierSmsHistoryHolder.available()
        ) {
            carrierConversations = withContext(Dispatchers.IO) {
                org.evensteven.phone.sms.CarrierSmsHistoryHolder.conversations(app)
            }
        }
    }
    // New carrier texts appear without reopening Messages (overnight §1-B.1).
    DisposableEffect(Unit) {
        val handle = org.evensteven.phone.sms.CarrierSmsHistoryHolder
            .startObserving(app) { carrierVersion++ }
        onDispose { handle?.close() }
    }
    val conversations = remember(sipConversations, carrierConversations) {
        (sipConversations + carrierConversations)
            .sortedByDescending { it.lastTimestampMs }
    }
    // #9: enums need an explicit saver; name()/valueOf mirrors the persisted
    // settings pattern (SettingsSnapshotMapper.enum). Unknown names fall back
    // to ALL instead of throwing.
    var recentsFilter by rememberSaveable(
        stateSaver = Saver(
            save = { it.name },
            restore = { runCatching { RecentsFilter.valueOf(it) }.getOrDefault(RecentsFilter.ALL) }
        )
    ) { mutableStateOf(RecentsFilter.ALL) }
    var selectedRecentKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedContactForCard by remember { mutableStateOf<DeviceContact?>(null) }
    // Saveable like showDialpad/dialpadNumber below: a locale/config change
    // (activity recreation) must not silently drop the typed query (#9).
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showDialpad by rememberSaveable {
        mutableStateOf(
            MainNavigationDefaults.initialShowDialpad(
                openDialpadOnStart = app.settingsRepository.current.openDialpadOnStart,
                hasIncomingEvent = incomingEvent != null
            )
        )
    }
    var dialpadNumber by rememberSaveable { mutableStateOf("") }
    // #9: the Lines/Settings sheet is a main surface; keep it open across a
    // locale/config change (its LazyColumn scroll state is Saveable internally).
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var showAddFavoriteDialog by remember { mutableStateOf(false) }
    var editingFavorite by remember { mutableStateOf<FavoriteContact?>(null) }
    var contactsRefreshTick by remember { mutableIntStateOf(0) }
    // #9: String? is Bundle-saveable, so the open thread survives recreation.
    // The draft text itself (MessagesTab threadState) is still lost; deferred.
    var activeMessageThreadKey by rememberSaveable { mutableStateOf<String?>(null) }
    var showNewMessageDialog by remember { mutableStateOf(false) }
    var pendingLinePick by remember { mutableStateOf<PendingLinePick?>(null) }
    var isDefaultDialer by remember { mutableStateOf(DefaultDialerHelper.isDefaultDialer(context)) }
    var screeningRoleAction by remember {
        mutableStateOf(
            decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))
        )
    }
    // SMS role (proof flavor only; UNAVAILABLE in release builds).
    var smsRoleAction by remember {
        mutableStateOf(SmsRoleSupportHolder.actionFor(context))
    }
    var dismissDefaultBanner by remember { mutableStateOf(false) }

    // Hoisted scroll states preserve smooth scroll position across tab switches
    val favoritesGridState = rememberLazyGridState()
    val recentsListState = rememberLazyListState()
    val contactsListState = rememberLazyListState()
    val messagesListState = rememberLazyListState()

    var hasContactsPermission by remember {
        mutableStateOf(hasPermission(context, Manifest.permission.READ_CONTACTS))
    }
    var hasPhonePermission by remember {
        mutableStateOf(hasPermission(context, Manifest.permission.READ_PHONE_STATE))
    }
    val contactDirectoryState = remember { org.evensteven.phone.ui.contacts.ContactDirectoryState<DeviceContact>() }
    var deviceContacts by remember { mutableStateOf<List<DeviceContact>>(emptyList()) }

    // Navigation transitions go through the pure MainNavigationState reducer; Compose vars
    // remain the storage (showDialpad/dialpadNumber stay rememberSaveable for recreation).
    fun snapshotNav(): MainNavigationState = MainNavigationState(
        tab = MainTab.fromIndex(selectedTab),
        showDialpad = showDialpad,
        dialpadNumber = dialpadNumber,
        activeMessageThreadKey = activeMessageThreadKey,
        pendingLinePick = pendingLinePick,
        recentsFilter = recentsFilter,
        selectedRecentKeys = selectedRecentKeys
    )

    fun applyNav(next: MainNavigationState) {
        selectedTab = next.tab.index
        showDialpad = next.showDialpad
        dialpadNumber = next.dialpadNumber
        activeMessageThreadKey = next.activeMessageThreadKey
        pendingLinePick = next.pendingLinePick
        recentsFilter = next.recentsFilter
        selectedRecentKeys = next.selectedRecentKeys
    }

    // #489 W2: register this composition as the remote-control seen host.
    // Tab/dialog lambdas are re-read at capture time (rememberUpdatedState
    // in RegisterRemoteControlHost), so no re-registration on state change.
    RegisterRemoteControlHost(
        activityName = "org.evensteven.phone.ui.MainActivity",
        activeTab = { MainTab.fromIndex(selectedTab).name.lowercase() },
        openDialogs = {
            buildList {
                if (showSettingsSheet) add("settings_sheet")
                if (showDialpad) add("dialpad_sheet")
                if (showAddFavoriteDialog || editingFavorite != null) add("favorite_editor")
                if (selectedContactForCard != null) add("contact_card_sheet")
                if (activeMessageThreadKey != null &&
                    conversations.any { it.threadKey == activeMessageThreadKey }) {
                    add("message_thread_sheet")
                }
                if (showNewMessageDialog) add("new_message_dialog")
                if (pendingLinePick != null) add("line_picker")
                if (strictError != null) add("strict_route_error")
            }
        },
    )

    fun refreshContactsPermission() {
        hasContactsPermission = hasPermission(context, Manifest.permission.READ_CONTACTS)
        if (!hasContactsPermission) {
            contactDirectoryState.onPermissionRevoked()
            deviceContacts = emptyList()
            selectedContactForCard = null
        }
    }

    fun selectContact(contact: DeviceContact?) {
        if (contact != null) refreshContactsPermission()
        contactDirectoryState.onContactSelected(contact)
        selectedContactForCard = contactDirectoryState.selectedContact
    }

    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshContactsPermission()
        hasPhonePermission = hasPermission(context, Manifest.permission.READ_PHONE_STATE)
        app.simRepository.refreshSims()
        app.callLogRepository.refreshAll()
    }

    val defaultDialerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)
        if (isDefaultDialer) {
            val grantedCallLog = listOf(
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.WRITE_CALL_LOG
            ).filter { hasPermission(context, it) }.toSet()
            val missing = MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
                isDefaultDialer = isDefaultDialer,
                granted = grantedCallLog
            )
            if (missing.isNotEmpty() && DefaultDialerHelper.isDefaultDialer(context)) {
                permissionsLauncher.launch(missing.toTypedArray())
            }
        }
        app.simRepository.refreshSims()
        app.callLogRepository.refreshAll()
    }

    // Independent CALL_SCREENING role (#35): on return ONLY re-read the
    // screening role state. Never request call-log permissions and never
    // refresh dialer/SIM state here - those belong to the dialer launcher.
    val screeningRoleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        screeningRoleAction =
            decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))
    }

    // SMS role return: re-read only (snapshot also syncs component
    // enablement in the proof flavor; no-op in release).
    val smsRoleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        smsRoleAction = SmsRoleSupportHolder.actionFor(context)
    }

    // Camera permission is requested on demand when the user places a SIP video call
    var pendingCameraAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingCameraAction
        pendingCameraAction = null
        if (granted) action?.invoke()
    }

    val placeCallAndCloseDialpad: (String, CallLineId?, String, Boolean) -> Unit =
        { number, lineId, displayName, withVideo ->
            val place = {
                val result = app.callCoordinator.placeCall(
                    number,
                    lineId,
                    displayName,
                    withVideo = withVideo
                )
                if (result is CallPlacementResult.Placed) {
                    applyNav(snapshotNav().closeDialpad())
                }
            }
            if (MainPermissionDecisions.needsCameraPermissionForCall(
                    withVideo = withVideo,
                    hasCamera = hasPermission(context, Manifest.permission.CAMERA)
                )
            ) {
                pendingCameraAction = place
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            } else {
                place()
            }
        }

    LaunchedEffect(incomingEvent) {
        if (incomingEvent != null) {
            applyNav(snapshotNav().applyIncomingEvent(incomingEvent))
            if (incomingEvent.openMessageThreadKey.isNotBlank()) {
                app.voipMessageRepository.markThreadRead(incomingEvent.openMessageThreadKey)
            }
            onConsumeIncomingEvent()
        }
    }

    LaunchedEffect(Unit) {
        val perms = MainPermissionDecisions.startupPermissions(Build.VERSION.SDK_INT)
        val granted = perms.filter { hasPermission(context, it) }.toSet()
        val missing = MainPermissionDecisions.missingPermissions(perms, granted)
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
        }
        if (MainPermissionDecisions.shouldStartSipForegroundService(
                hasEnabledSip = sipAccounts.any { it.enabled },
                embeddedTsEnabled = settings.embeddedTailscaleEnabled
            )
        ) {
            SipForegroundService.start(context)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)
                screeningRoleAction =
                    decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))
                smsRoleAction = SmsRoleSupportHolder.actionFor(context)
                refreshContactsPermission()
                hasPhonePermission = hasPermission(context, Manifest.permission.READ_PHONE_STATE)
                app.simRepository.refreshSims()
                // Role/permission may have changed while backgrounded: invalidate
                // synchronously before reloading.
                app.callLogRepository.onRoleOrPermissionChanged()
                contactsRefreshTick++
                app.tailscaleMonitor.refresh(notifyIfChanged = true)
                app.callCoordinator.onAppForeground()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Public-API role-change signal (RoleManager has no public role-holder listener).
    // Registered for the composition lifetime and always unregistered on dispose.
    DisposableEffect(context) {
        val dialerChangedReceiver = DefaultDialerHelper.registerDefaultDialerChangedReceiver(context) {
            isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)
            app.callLogRepository.onRoleOrPermissionChanged()
        }
        onDispose {
            DefaultDialerHelper.unregisterDefaultDialerChangedReceiver(context, dialerChangedReceiver)
        }
    }

    LaunchedEffect(hasContactsPermission, contactsRefreshTick) {
        if (MainPermissionDecisions.shouldLoadDeviceContacts(hasContactsPermission)) {
            val generation = contactDirectoryState.onPermissionGranted()
            val loaded = withContext(Dispatchers.IO) { loadDeviceContacts(context) }
            refreshContactsPermission()
            if (hasContactsPermission && contactDirectoryState.loadGeneration == generation) {
                contactDirectoryState.onContactsLoaded(generation, loaded)
                deviceContacts = contactDirectoryState.contacts
                if (selectedContactForCard?.contactId != null) {
                    selectedContactForCard = contactDirectoryState.selectedContact
                }
            }
        }
    }

    // Exit Recents multi-select mode cleanly on back press or tab switch
    BackHandler(enabled = selectedRecentKeys.isNotEmpty()) {
        selectedRecentKeys = emptySet()
    }
    LaunchedEffect(selectedTab) {
        applyNav(snapshotNav().selectTab(MainTab.fromIndex(selectedTab)))
    }

    val requestDefaultDialer: () -> Unit = remember(context) {
        {
            DefaultDialerHelper.createRequestDefaultDialerIntent(context)?.let { intent ->
                defaultDialerLauncher.launch(intent)
            }
        }
    }

    val requestScreeningRole: () -> Unit = remember(context) {
        {
            // Fresh gate at tap time. Both branches launch through the
            // screening-only launcher (its callback only re-reads the
            // screening role state), so neither can trigger dialer or
            // call-log side effects.
            when (decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))) {
                ScreeningRoleAction.REQUEST_SCREENING ->
                    DefaultDialerHelper.createRequestCallScreeningRoleIntent(context)?.let { intent ->
                        screeningRoleLauncher.launch(intent)
                    }
                ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS ->
                    screeningRoleLauncher.launch(DefaultDialerHelper.createDefaultAppsSettingsIntent())
                else -> Unit
            }
        }
    }

    val requestSmsRole: () -> Unit = remember(context) {
        {
            // Fresh gate at tap time; proof flavor only (action is
            // UNAVAILABLE in release, so this never launches there).
            when (SmsRoleSupportHolder.actionFor(context)) {
                SmsRoleAction.REQUEST_SMS ->
                    SmsRoleSupportHolder.requestIntent(context)?.let { intent ->
                        smsRoleLauncher.launch(intent)
                    }
                SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS ->
                    smsRoleLauncher.launch(SmsRoleSupportHolder.defaultAppsSettingsIntent())
                else -> Unit
            }
        }
    }

    val handleListTap: (TapSource) -> Unit = remember {
        { source ->
            when (val decision = app.callCoordinator.resolveListTap(source)) {
                is ListTapDecision.DialWithLine -> {
                    app.callCoordinator.placeCall(source.number, decision.lineId, source.displayName)
                }
                ListTapDecision.AskUser -> {
                    pendingLinePick = PendingLinePick(source.number, source.displayName)
                }
            }
        }
    }

    val query = remember(searchQuery) { TelephoneSearch.parseQuery(searchQuery) }
    val favoriteDigits = remember(favorites) { favorites.map { TelephoneSearch.indexDigits(it.number) } }
    val recentDigits = remember(callLogs) { callLogs.map { TelephoneSearch.indexDigits(it.remoteNumber) } }
    val filteredFavorites = remember(favorites, query) {
        if (query.raw.isBlank()) favorites
        else favorites.filterIndexed { i, favorite ->
            TelephoneSearch.matchesFavorite(favorite, query, favoriteDigits[i]) ||
                favorite.name.contains(query.raw, ignoreCase = true)
        }
    }

    val filteredLogs = remember(callLogs, recentsFilter, query) {
        if (recentsFilter == RecentsFilter.ALL && query.raw.isBlank()) callLogs
        else callLogs.filterIndexed { i, rec ->
            val matchesFilter = when (recentsFilter) {
                RecentsFilter.ALL -> true
                RecentsFilter.SIM -> rec.transportType == CallTransportType.CELLULAR
                RecentsFilter.SIP -> rec.transportType == CallTransportType.SIP
            }
            matchesFilter && (query.raw.isBlank() ||
                TelephoneSearch.matchesRecent(rec, query, recentDigits[i]) ||
                rec.remoteName.contains(query.raw, ignoreCase = true) ||
                rec.lineLabel.contains(query.raw, ignoreCase = true))
        }
    }

    val hasVisibleSipLogs = remember(filteredLogs) {
        filteredLogs.any { it.transportType == CallTransportType.SIP }
    }

    val filteredContacts = remember(deviceContacts, query) {
        if (query.raw.isBlank()) deviceContacts
        else deviceContacts.filter { contact ->
            TelephoneSearch.matchesContact(contact, query) ||
                TelephoneSearch.matchesContactT9(contact, query) ||
                contact.name.contains(query.raw, ignoreCase = true)
        }
    }

    val filteredConversations = remember(conversations, searchQuery) {
        if (searchQuery.isBlank()) conversations
        else conversations.filter { c ->
            c.remoteDisplayName.contains(searchQuery, ignoreCase = true) ||
                c.remoteAddress.contains(searchQuery, ignoreCase = true) ||
                c.lastMessagePreview.contains(searchQuery, ignoreCase = true)
        }
    }

    val enabledSips = remember(sipAccounts) { sipAccounts.filter { it.enabled } }
    val onlineSipsCount = remember(enabledSips, sipStatuses) {
        enabledSips.count { sipStatuses[it.id]?.state == RegistrationState.REGISTERED }
    }
    val hasSipError = remember(enabledSips, sipStatuses) {
        enabledSips.any { sipStatuses[it.id]?.state == RegistrationState.ERROR }
    }
    val statusDotColor = when {
        enabledSips.isNotEmpty() && onlineSipsCount == enabledSips.size -> Color(0xFF34A853)
        onlineSipsCount > 0 -> Color(0xFFFBBC04)
        hasSipError -> MaterialTheme.colorScheme.error
        sims.isNotEmpty() -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }

    val badgeLabel = when {
        enabledSips.isNotEmpty() && sims.isNotEmpty() -> "${sims.size} SIM • SIP"
        enabledSips.isNotEmpty() -> stringResource(R.string.sip_badge)
        sims.isNotEmpty() -> "${sims.size} SIM"
        else -> stringResource(R.string.lines_badge)
    }

    // Feature boundaries: only the selected tab and flagged sheets are composed below.
    // Unselected features (settings, dialpad, message thread, editors) are never initialized.
    val shellPlan = MainShellFeatureBoundaries.plan(
        state = snapshotNav(),
        showSettingsSheet = showSettingsSheet,
        hasSelectedContact = selectedContactForCard != null,
        hasConversationForActiveThread = conversations.any {
            it.threadKey == activeMessageThreadKey
        },
        showNewMessageDialog = showNewMessageDialog,
        showAddFavoriteDialog = showAddFavoriteDialog,
        hasEditingFavorite = editingFavorite != null,
        strictErrorPresent = strictError != null
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                // #489 W4: REMOTE CONTROL banner — first child so it is above
                // search/banners; renders nothing unless a session is active.
                org.evensteven.phone.remote.RemoteControlIndicatorBanner(
                    state = remoteControlState,
                    onTapToEnd = { app.remoteControlSessionManager.stopAll() }
                )
                // Compact search row (#8 slice 6): threshold on the Surface width;
                // 308dp here == 340dp screen width (topBar Column pads 16dp/side),
                // so <340dp screens compact and >=360dp phones are unchanged.
                // Slice 9: fontScale >= 1.2f also compacts (360dp/1.3 pill starves
                // the field); 1.15-1.19 residual ellipsizing accepted.
                BoxWithConstraints {
                    val compactSearch = maxWidth < 308.dp || LocalDensity.current.fontScale >= 1.2f
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 1.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.search_hint),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    enabled = !showDialpad,
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    // Compact: reserve end space for the overlaid clear
                                    // button below so typed text never slides under it.
                                    modifier = Modifier.fillMaxWidth().then(
                                        if (compactSearch && searchQuery.isNotEmpty()) {
                                            Modifier.padding(end = 32.dp)
                                        } else {
                                            Modifier
                                        }
                                    )
                                )
                                if (compactSearch && searchQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { searchQuery = "" },
                                        modifier = Modifier.align(Alignment.CenterEnd).size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Clear,
                                            contentDescription = stringResource(R.string.clear_search),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                            if (!compactSearch && searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { searchQuery = "" },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Clear,
                                        contentDescription = stringResource(R.string.clear_search),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.width(4.dp))
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { showSettingsSheet = true }
                                    .testTag("main_lines_settings_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = if (compactSearch) 8.dp else 10.dp,
                                        vertical = 6.dp
                                    ),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(statusDotColor)
                                    )
                                    // Compact: dot+gear only — the badge text is what
                                    // starved the field; gear CD/semantics unchanged.
                                    if (!compactSearch) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = badgeLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Icon(
                                        Icons.Rounded.Settings,
                                        contentDescription = stringResource(R.string.settings_title),
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                callState.primaryCall?.let { call ->
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1E8E3E),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .testTag("main_active_call_banner")
                            .clickable {
                                context.startActivity(
                                    Intent(context, InCallActivity::class.java).apply {
                                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    }
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Call,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = stringResource(
                                    R.string.active_call_banner,
                                    call.remoteName.ifBlank { call.remoteNumber }
                                ),
                                color = Color.White,
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(R.string.return_to_call),
                                color = Color.White.copy(alpha = 0.9f),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                if (!isDefaultDialer && !dismissDefaultBanner) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        // Compact/font-large (#8 slice 9): Set-default drops below
                        // the text (full-width column); close stays top-end but is
                        // composed LAST (overlay) so TalkBack order remains
                        // title -> subtitle -> button -> close in both layouts.
                        // 308dp == 340dp screen (topBar pads 16dp/side), as search.
                        BoxWithConstraints {
                            val compactBanner = maxWidth < 308.dp || LocalDensity.current.fontScale >= 1.2f
                            if (compactBanner) {
                                Box(
                                    modifier = Modifier.padding(
                                        start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp
                                    )
                                ) {
                                    Column {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                Icons.Rounded.PhoneAndroid,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Spacer(Modifier.width(10.dp))
                                            Column(Modifier.weight(1f).padding(end = 34.dp)) {
                                                Text(
                                                    text = stringResource(R.string.default_dialer_title),
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = stringResource(R.string.default_dialer_subtitle),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            TextButton(onClick = requestDefaultDialer, modifier = Modifier.testTag(TAG_MAIN_SET_DEFAULT_DIALER_BUTTON)) {
                                                Text(stringResource(R.string.set_default))
                                            }
                                        }
                                    }
                                    IconButton(
                                        onClick = { dismissDefaultBanner = true },
                                        modifier = Modifier.align(Alignment.TopEnd).size(28.dp)
                                            .testTag(TAG_MAIN_DISMISS_DEFAULT_BANNER)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.close),
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Rounded.PhoneAndroid,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.default_dialer_title),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            // 2 lines unconditionally (#8 slice 7): fits-on-1-line
                                            // widths are unchanged; narrow/1.3 wraps instead of
                                            // ellipsizing the title to dots.
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = stringResource(R.string.default_dialer_subtitle),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    TextButton(onClick = requestDefaultDialer, modifier = Modifier.testTag(TAG_MAIN_SET_DEFAULT_DIALER_BUTTON)) {
                                        Text(stringResource(R.string.set_default))
                                    }
                                    IconButton(
                                        onClick = { dismissDefaultBanner = true },
                                        modifier = Modifier.size(28.dp)
                                            .testTag(TAG_MAIN_DISMISS_DEFAULT_BANNER)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.close),
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            if (shellPlan.fabAction == MainFabAction.COMPOSE_NEW_MESSAGE) {
                FloatingActionButton(
                    onClick = { showNewMessageDialog = true },
                    modifier = Modifier.testTag("main_fab_compose_message"),
                    shape = RoundedCornerShape(18.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.messages_new))
                }
            } else {
                FloatingActionButton(
                    onClick = { applyNav(snapshotNav().openDialpad()) },
                    modifier = Modifier.testTag("main_fab_open_dialpad"),
                    shape = RoundedCornerShape(18.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Icon(Icons.Rounded.Dialpad, contentDescription = stringResource(R.string.dialpad_desc))
                }
            }
        },
        bottomBar = {
            // Compact nav (#8 slice 6, same <340dp threshold as slice 5):
            // labels may wrap to 2 lines instead of ellipsizing at narrow
            // widths; bar grows ~10dp only when a label actually wraps.
            // Slice 9: fontScale >= 1.2f also compacts (360dp/1.3 "Messages"
            // ellipsized); 1.15-1.19 residual accepted.
            BoxWithConstraints {
                val compactNav = maxWidth < 340.dp || LocalDensity.current.fontScale >= 1.2f
                val labelMaxLines = if (compactNav) 2 else 1
                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        modifier = Modifier.testTag("main_tab_favorites"),
                        icon = { Icon(Icons.Rounded.Star, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_favorites), maxLines = labelMaxLines, overflow = TextOverflow.Ellipsis) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        modifier = Modifier.testTag("main_tab_recents"),
                        icon = { Icon(Icons.Rounded.Schedule, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_recents), maxLines = labelMaxLines, overflow = TextOverflow.Ellipsis) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.testTag("main_tab_contacts"),
                        icon = { Icon(Icons.Rounded.People, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_contacts), maxLines = labelMaxLines, overflow = TextOverflow.Ellipsis) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        modifier = Modifier.testTag("main_tab_messages"),
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (totalUnreadMessages > 0) {
                                        Badge { Text(totalUnreadMessages.coerceAtMost(99).toString()) }
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.ChatBubble, contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(R.string.tab_messages), maxLines = labelMaxLines, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (shellPlan.tab) {
                MainTab.FAVORITES -> FavoritesTab(
                    favorites = filteredFavorites,
                    gridState = favoritesGridState,
                    availableLines = availableLines,
                    onCall = { fav ->
                        handleListTap(
                            TapSource.Favorite(
                                number = fav.number,
                                displayName = fav.name,
                                pinnedLineId = fav.pinnedLineId
                            )
                        )
                    },
                    onAddClick = { showAddFavoriteDialog = true },
                    onEdit = { fav -> editingFavorite = fav },
                    onRemove = { app.callLogRepository.removeFavorite(it) }
                )

                MainTab.RECENTS -> RecentsTab(
                    logs = filteredLogs,
                    hasVisibleSipLogs = hasVisibleSipLogs,
                    listState = recentsListState,
                    filter = recentsFilter,
                    selectedKeys = selectedRecentKeys,
                    onFilterChange = {
                        applyNav(snapshotNav().changeRecentsFilter(it))
                    },
                    onToggleSelect = { key ->
                        applyNav(snapshotNav().toggleRecentSelection(key))
                    },
                    onSelectAll = {
                        applyNav(
                            snapshotNav().selectVisibleRecents(
                                filteredLogs.map { it.uniqueKey }.toSet()
                            )
                        )
                    },
                    onClearSelection = { applyNav(snapshotNav().clearRecentSelection()) },
                    onDeleteSelected = {
                        val toDelete = filteredLogs.filter { it.uniqueKey in selectedRecentKeys }
                        app.callLogRepository.deleteCallRecords(toDelete)
                        applyNav(snapshotNav().clearRecentSelection())
                    },
                    onCall = { rec ->
                        handleListTap(
                            TapSource.Recent(
                                number = rec.remoteNumber,
                                displayName = rec.remoteName,
                                lastLineId = rec.lineId
                            )
                        )
                    },
                    onOpenDetails = { rec ->
                        // One transport-aware matcher for both entry points. Only a
                        // unique identity is attached; an ambiguous recent entry
                        // opens as itself instead of borrowing another contact.
                        val matched = (CallIdentityMatcher.contactFor(rec, deviceContacts)
                            as? ContactMatch.Unique)?.contact
                        selectContact(matched)
                        if (selectedContactForCard == null) selectedContactForCard = DeviceContact(
                            id = "recent_${rec.uniqueKey}",
                            name = rec.remoteName.ifBlank { rec.remoteNumber },
                            number = rec.remoteNumber,
                            sourceCall = rec
                        )
                    },
                    onAddFavorite = { rec ->
                        app.callLogRepository.addFavorite(
                            FavoriteContact(
                                name = rec.remoteName.ifBlank { rec.remoteNumber },
                                number = rec.remoteNumber,
                                pinnedLineKey = rec.lineId?.storageKey.orEmpty()
                            )
                        )
                    },
                    // Personal labels are local-only annotations (#37): these
                    // callbacks key off the row's visible number and never
                    // touch screening, blocking, or any network path.
                    onSetLabel = { rec, label ->
                        app.callLogRepository.setLabel(rec.remoteNumber, label)
                    },
                    onClearLabel = { rec ->
                        app.callLogRepository.clearLabel(rec.remoteNumber)
                    },
                    onClearSip = { app.callLogRepository.clearSipCallLogs() }
                )

                MainTab.CONTACTS -> ContactsTab(
                    contacts = filteredContacts,
                    listState = contactsListState,
                    hasPermission = MainPermissionDecisions.canShowContactsContent(
                        hasContacts = hasContactsPermission,
                        hasPhone = hasPhonePermission
                    ),
                    onRequestPermission = {
                        permissionsLauncher.launch(
                            MainPermissionDecisions.contactsTabPermissions().toTypedArray()
                        )
                    },
                    onOpenContactCard = { contact -> selectContact(contact) },
                    onQuickCall = { contact ->
                        handleListTap(TapSource.Contact(contact.number, contact.name))
                    }
                )

                MainTab.MESSAGES -> MessagesTab(
                    conversations = filteredConversations,
                    listState = messagesListState,
                    sipAccounts = sipAccounts,
                    sipStatuses = sipStatuses,
                    onOpenConversation = { conv ->
                        applyNav(snapshotNav().openMessageThread(conv.threadKey))
                        if (conv.transport == org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS) {
                            Thread {
                                org.evensteven.phone.sms.CarrierSmsHistoryHolder
                                    .markRead(app, conv.threadKey)
                                android.os.Handler(android.os.Looper.getMainLooper())
                                    .post { carrierVersion++ }
                            }.start()
                        } else {
                            app.voipMessageRepository.markThreadRead(conv.threadKey)
                        }
                    },
                    onDeleteConversation = { key ->
                        applyNav(snapshotNav().onConversationDeleted(key))
                        // Carrier rows are system-provider-owned; deletion is
                        // out of scope for the history merge (close-only).
                        val conv = conversations.firstOrNull { it.threadKey == key }
                        if (conv?.transport != org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS) {
                            app.deleteMessageThread(key)
                        }
                    },
                    onComposeNew = { showNewMessageDialog = true }
                )
            }
        }
    }

    if (shellPlan.showDialpadSheet) {
        DialpadSheet(
            initialNumber = dialpadNumber,
            lines = availableLines,
            selectedLineId = settings.selectedLineId,
            forceEmergencyViaSim = settings.forceEmergencyViaSim,
            listTapBehavior = settings.listTapBehavior,
            callButtonMode = settings.dialpadCallButtonMode,
            skin = settings.dialpadSkin,
            emergencyDetector = app.callCoordinator.emergencyDetector,
            contacts = deviceContacts,
            onSelectLine = { app.settingsRepository.setSelectedLine(it, markAsUserChosen = true) },
            onCall = { number, lineId, displayName, withVideo ->
                placeCallAndCloseDialpad(number, lineId, displayName, withVideo)
            },
            onAskLine = { number, displayName, filterKind, withVideo ->
                pendingLinePick = PendingLinePick(number, displayName, filterKind, withVideo)
            },
            onDismiss = { applyNav(snapshotNav().closeDialpad()) }
        )
    }

    if (shellPlan.showSettingsSheet) {
        LinesAndSettingsSheet(
            simInventory = simInventory,
            sipAccounts = sipAccounts,
            statuses = sipStatuses,
            sipLogsFlow = app.callCoordinator.sipLogs,
            sipLoggingEnabledFlow = app.callCoordinator.sipLoggingEnabled,
            onSetSipLoggingEnabled = { app.callCoordinator.setSipLoggingEnabled(it) },
            onClearSipLogs = { app.callCoordinator.clearSipLogs() },
            sipEngineSettingsFlow = app.callCoordinator.sipEngineSettings,
            onRequestSipEngine = { app.callCoordinator.requestSipEngine(it) },
            tailscaleStatus = tailscaleStatus,
            embeddedTailscaleStatus = embeddedTsStatus,
            currentTailscaleAuthKey = app.sipAccountRepository.getTailscaleAuthKey(),
            onRefreshTailscale = { app.tailscaleMonitor.refresh(notifyIfChanged = true) },
            onOpenTailscale = { TailscaleMonitor.launchTailscaleApp(context) },
            onToggleEmbeddedTailscale = { enable ->
                if (enable) {
                    SipForegroundService.start(context)
                    app.embeddedTailscaleManager.enable()
                } else {
                    app.embeddedTailscaleManager.disable()
                }
            },
            onOpenEmbeddedTailscaleLogin = { app.embeddedTailscaleManager.openLoginUrl(context) },
            onConfigureEmbeddedTailscale = { hostname, authKey, controlUrl ->
                app.settingsRepository.setEmbeddedTailscaleConfig(hostname, controlUrl)
                app.sipAccountRepository.setTailscaleAuthKey(authKey)
                app.embeddedTailscaleManager.restartIfEnabled()
            },
            onLogoutEmbeddedTailscale = {
                app.embeddedTailscaleManager.disableAndLogout()
            },
            settings = settings,
            isDefaultDialer = isDefaultDialer,
            onRequestDefaultDialer = requestDefaultDialer,
            screeningRoleAction = screeningRoleAction,
            onRequestScreeningRole = requestScreeningRole,
            smsRoleAction = smsRoleAction,
            onRequestSmsRole = requestSmsRole,
            onSetScreeningEnabled = { enabled ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.copy(enabled = enabled)
                )
            },
            onSetScreeningRejectUnknown = { rejectUnknown ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.copy(
                        rejectUnknown = rejectUnknown
                    )
                )
            },
            onSetScreeningRejectWithheld = { rejectWithheld ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.copy(
                        rejectWithheld = rejectWithheld
                    )
                )
            },
            onSetScreeningRules = { deny, allow ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.copy(
                        explicitDeny = deny,
                        explicitAllow = allow
                    )
                )
            },
            onRenameSim = { id, newName ->
                app.simRepository.setCustomName(id, newName)
                app.callLogRepository.refreshAll()
            },
            onSaveSipAccount = { acc ->
                // Issue #591: a refused write (unreadable store) leaves the
                // stored lines untouched; tell the user instead of silently
                // syncing/starting SIP as if the save had happened.
                if (!app.sipAccountRepository.saveAccount(acc)) {
                    Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()
                } else {
                    if (acc.enabled) SipForegroundService.start(context)
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                }
            },
            onDeleteSipAccount = { accId ->
                if (!app.sipAccountRepository.deleteAccount(accId)) {
                    Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()
                } else {
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                }
            },
            onToggleSipAccount = { acc, enabled ->
                if (!app.sipAccountRepository.saveAccount(acc.copy(enabled = enabled))) {
                    Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()
                } else {
                    if (enabled) SipForegroundService.start(context)
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                }
            },
            onReconnectAllSip = {
                if (app.sipAccountRepository.getAccounts().any { it.enabled }) {
                    SipForegroundService.start(context)
                }
                app.callCoordinator.reconnectAllSip()
            },
            onSetForceEmergencyViaSim = { app.settingsRepository.setForceEmergencyViaSim(it) },
            onSetListTapBehavior = { app.settingsRepository.setListTapBehavior(it) },
            onSetDialpadCallButtonMode = { app.settingsRepository.setDialpadCallButtonMode(it) },
            onSetDialpadSkin = { app.settingsRepository.setDialpadSkin(it) },
            onSetOpenDialpadOnStart = { app.settingsRepository.setOpenDialpadOnStart(it) },
            onLoadAudioCodecs = { app.callCoordinator.getSipAudioCodecs() },
            onSaveAudioCodecs = { app.callCoordinator.updateAudioCodecPreferences(it) },
            onSetThemeMode = { app.settingsRepository.setThemeMode(it) },
            onSetDynamicColor = { app.settingsRepository.setDynamicColor(it) },
            onSetCustomRingbackEnabled = { app.settingsRepository.setCustomRingbackEnabled(it) },
            onPickCustomRingback = { uri ->
                CustomRingbackManager.saveRingback(context, app.settingsRepository, uri)
            },
            onResetCustomRingback = { CustomRingbackManager.clearRingback(app.settingsRepository) },
            onSetAutoStartSip = { app.settingsRepository.setAutoStartSipOnBoot(it) },
            onSetGlyphEnabled = { app.settingsRepository.setNothingGlyphEnabled(it) },
            onSetRecordingConsentEnabled = { app.settingsRepository.setRecordingConsentEnabled(it) }, // #60
            featureReadModelFlow = app.featureReadModel,
            onFeatureAction = { feature, action ->
                // Issue #13: manager ops return via its serial executor; the
                // bundled adapters complete synchronously, results publish
                // back through featureReadModel.
                when (action) {
                    FeatureAction.INSTALL -> app.featureManager.install(feature)
                    FeatureAction.CANCEL -> app.featureManager.cancel(feature)
                    FeatureAction.START -> app.featureManager.start(feature)
                    FeatureAction.STOP -> app.featureManager.stop(feature)
                    FeatureAction.ENABLE -> app.featureManager.enable(feature)
                    FeatureAction.DISABLE -> app.featureManager.disable(feature)
                    FeatureAction.UNINSTALL -> app.featureManager.uninstall(feature)
                }
            },
            onDismiss = { showSettingsSheet = false }
        )
    }

    // Contact Card Sheet (opens on contact tap instead of immediate call)
    if (shellPlan.showContactCard) selectedContactForCard?.let { contact ->
        ContactCardSheet(
            contact = contact,
            lines = availableLines,
            recentHistory = callLogs,
            onCallDefault = {
                selectContact(null)
                handleListTap(TapSource.Contact(contact.number, contact.name))
            },
            onCallViaLine = { chosenLine ->
                selectContact(null)
                app.callCoordinator.placeCall(contact.number, chosenLine, contact.name)
            },
            onOpenInDialpad = {
                selectContact(null)
                applyNav(snapshotNav().openDialpad(contact.number))
            },
            onAddToFavorites = {
                app.callLogRepository.addFavorite(
                    FavoriteContact(name = contact.name, number = contact.number)
                )
            },
            onDismiss = { selectContact(null) }
        )
    }

    if (shellPlan.showLinePicker) pendingLinePick?.let { pick ->
        LinePickerDialog(
            targetDisplay = pick.displayName.ifBlank { pick.number },
            lines = availableLines,
            filterKind = pick.filterKind ?: if (SipTarget.looksLikeSipTarget(pick.number)) LineTransportKind.SIP else null,
            onSelectLine = { chosenLine ->
                pendingLinePick = null
                placeCallAndCloseDialpad(
                    pick.number,
                    chosenLine,
                    pick.displayName,
                    pick.withVideo
                )
            },
            onDismiss = { pendingLinePick = null }
        )
    }

    activeMessageThreadKey?.let { threadKey ->
        val conv = conversations.firstOrNull { it.threadKey == threadKey }
        if (shellPlan.showMessageThread && conv != null) {
            val isCarrier = conv.transport ==
                org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS
            val threadMessages = remember(threadKey, messagesVersion, carrierVersion) {
                if (isCarrier) {
                    org.evensteven.phone.sms.CarrierSmsHistoryHolder.messages(app, threadKey)
                } else {
                    app.voipMessageRepository.getMessagesForThread(threadKey)
                }
            }
            val acc = sipAccounts.firstOrNull { it.id == conv.accountId }
            MessageThreadSheet(
                conversation = conv,
                messages = threadMessages,
                account = acc,
                accountStatus = sipStatuses[conv.accountId],
                onSend = { accountId, target, body, displayName ->
                    if (isCarrier) {
                        // Carrier send blocks on the sent-report latch:
                        // run off-thread, optimistic dispatch now, honest
                        // provider-row status after refresh on completion.
                        val subId = accountId.removePrefix("carrier:").toIntOrNull() ?: -1
                        Thread {
                            org.evensteven.phone.sms.CarrierSmsHistoryHolder
                                .send(app, subId, target, body)
                            android.os.Handler(android.os.Looper.getMainLooper())
                                .post { carrierVersion++ }
                        }.start()
                        VoipMessageSendResult.Dispatched("carrier-pending", threadKey)
                    } else {
                        app.callCoordinator.sendSipMessage(accountId, target, body, displayName)
                    }
                },
                onCallPeer = { accountId, target, displayName ->
                    applyNav(snapshotNav().closeMessageThread())
                    app.callCoordinator.placeCall(target, CallLineId.Sip(accountId), displayName)
                },
                onDeleteMessage = { msgId ->
                    // Carrier rows are provider-owned; deletion is out of
                    // scope for the history merge (no-op, close-only UI).
                    if (!isCarrier) {
                        app.voipMessageRepository.deleteMessage(msgId)
                        app.providerMessages.forget(listOf(msgId))
                    }
                },
                onDeleteThread = {
                    applyNav(snapshotNav().closeMessageThread())
                    if (!isCarrier) {
                        app.deleteMessageThread(threadKey)
                    }
                },
                onActiveThreadChanged = { openKey ->
                    app.callCoordinator.activeMessageThreadKey = openKey
                },
                onDismiss = { applyNav(snapshotNav().closeMessageThread()) }
            )
        }
    }

    if (shellPlan.showNewMessageDialog) {
        NewSipMessageDialog(
            sipAccounts = sipAccounts,
            sipStatuses = sipStatuses,
            carrierOptions = remember(simInventory) {
                if (org.evensteven.phone.sms.CarrierSmsHistoryHolder.available() &&
                    org.evensteven.phone.sms.SmsRoleSupportHolder.actionFor(app) ==
                    org.evensteven.phone.sms.SmsRoleAction.ALREADY_HELD
                ) {
                    simInventory.bindings.mapNotNull { binding ->
                        val subId = binding.subscriptionId?.takeIf { it >= 0 }
                            ?: return@mapNotNull null
                        org.evensteven.phone.ui.messages.AccountOptionUi(
                            id = "carrier:$subId",
                            label = binding.descriptor.effectiveLabel,
                            registrationKind = org.evensteven.phone.ui.messages.RegistrationKind.REGISTERED,
                            isSelected = false,
                        )
                    }
                } else {
                    emptyList()
                }
            },
            onSend = { accountId, target, body ->
                val result = if (accountId.startsWith("carrier:")) {
                    val subId = accountId.removePrefix("carrier:").toIntOrNull() ?: -1
                    Thread {
                        org.evensteven.phone.sms.CarrierSmsHistoryHolder
                            .send(app, subId, target, body)
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .post { carrierVersion++ }
                    }.start()
                    VoipMessageSendResult.Dispatched(
                        externalMessageId = "carrier-pending",
                        threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper
                            .carrierThreadKey(subId, target),
                    )
                } else {
                    app.callCoordinator.sendSipMessage(accountId, target, body)
                }
                if (result is VoipMessageSendResult.Dispatched) {
                    applyNav(
                        snapshotNav().openMessageThread(
                            result.threadKey.ifBlank {
                                VoipMessageRepository.threadKeyOf(accountId, target)
                            }
                        )
                    )
                }
                result
            },
            onDismiss = { showNewMessageDialog = false }
        )
    }

    if (shellPlan.showFavoriteEditor) {
        val currentFav = editingFavorite
        FavoriteEditorDialog(
            existing = currentFav,
            availableLines = availableLines,
            onSave = { name, number, pinnedLine ->
                if (currentFav != null) {
                    app.callLogRepository.updateFavorite(
                        currentFav.copy(
                            name = name,
                            number = number,
                            pinnedLineKey = pinnedLine?.storageKey.orEmpty()
                        )
                    )
                } else {
                    app.callLogRepository.addFavorite(
                        FavoriteContact(
                            name = name,
                            number = number,
                            pinnedLineKey = pinnedLine?.storageKey.orEmpty()
                        )
                    )
                }
                showAddFavoriteDialog = false
                editingFavorite = null
            },
            onDismiss = {
                showAddFavoriteDialog = false
                editingFavorite = null
            }
        )
    }

    if (shellPlan.showStrictError) strictError?.let { errorMsg ->
        StrictRouteErrorDialog(
            message = errorMsg,
            onDismiss = { app.callCoordinator.consumeStrictError() }
        )
    }
}

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

