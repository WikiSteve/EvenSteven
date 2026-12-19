package org.evensteven.phone.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.diagnostics.EvenStevenCallEventStream
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.diagnostics.EvenStevenEventStreamGate
import org.evensteven.phone.data.routingPolicy
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.data.RECORDINGS_DIR_NAME
import org.evensteven.phone.data.discardRecordingPartial
import org.evensteven.phone.data.publishRecording
import org.evensteven.phone.data.recordingConsentGiven
import org.evensteven.phone.data.recordingDeleteTarget
import org.evensteven.phone.data.recordingFileName
import org.evensteven.phone.data.recordingPartialName
import org.evensteven.phone.diagnostics.EvenStevenCallDiff
import org.evensteven.phone.diagnostics.EvenStevenCallSignal
import org.evensteven.phone.diagnostics.EvenStevenEndReason
import org.evensteven.phone.messaging.NanpNumber
import org.evensteven.phone.messaging.ProviderMedia
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.ProviderSendPolicy
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.model.labelRes
import org.evensteven.phone.remote.RemoteControlDispatchContext
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.RouteDecision
import org.evensteven.phone.routing.RouteError
import org.evensteven.phone.routing.RouteResult
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.sip.DtmfPolicy
import org.evensteven.phone.sip.EngineBinding
import org.evensteven.phone.sip.EngineSelection
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.Selection
import org.evensteven.phone.sip.SipEndReason
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineFactoryRegistry
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.SipTelecomHelper
import org.evensteven.phone.telecom.VoipConnection
import org.evensteven.phone.ui.incall.InCallActivity
import org.evensteven.phone.ui.incall.recordingTileEnabled
import org.evensteven.remotecontrol.EvenStevenEventDispatcher
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

sealed class CallPlacementResult {
    data object Placed : CallPlacementResult()
    data class Blocked(val message: String) : CallPlacementResult()
}

/**
 * #489 P5 refusal decision: an API-originated (remote-control) dial of an
 * emergency number is refused, while the same number dialed by touch keeps
 * the existing emergency handling (cellular emergency routing).
 *
 * [number] is normalized exactly like
 * [org.evensteven.phone.routing.RoutingPolicyEngine.route]: strip invisible
 * bidi marks, trim, extract the dialable emergency candidate, then ask the
 * platform [isEmergency] detector. A blank candidate is never emergency.
 * Pure so it is unit-testable without the Android framework.
 */
internal fun shouldRefuseRemoteEmergency(
    number: String,
    remoteOriginated: Boolean,
    isEmergency: (String) -> Boolean
): Boolean {
    if (!remoteOriginated) return false
    val cleaned = CallRouter.stripInvisibleBidi(number).trim()
    val candidate = CallRouter.extractEmergencyCandidate(cleaned)
    return candidate.isNotEmpty() && isEmergency(candidate)
}

/**
 * Central coordinator uniting Cellular (GSM/VoLTE/VoWiFi/CDMA via InCallService)
 * and SIP (SipEngine + Self-Managed ConnectionService) behind strict fail-closed routing.
 */
class UnifiedCallCoordinator(
    private val context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val settingsRepository: SettingsRepository,
    private val callLogRepository: UnifiedCallLogRepository,
    val glyphManager: NothingGlyphManager,
    private val voipMessageRepository: VoipMessageRepository? = null,
    private val providerMessages: ProviderMessageService? = null,
    /**
     * Injected SIP engine factory map (issues #22/#47). [EvenStevenApp]
     * passes the factories this build actually bundles (today: Linphone
     * wired; BARESIP registered fail-closed — its native library is
     * build-staged and unavailable builds surface an explicit error).
     * The map keys are the
     * availability set: an explicit persisted choice for a kind with no
     * entry here is unavailable, surfaces a user-visible error, and never
     * falls back to another engine kind or reroutes to a cellular line.
     * An empty map means no provider: likewise fail-closed.
     */
    sipEngineFactories: Map<SipEngineKind, (VoipEngineListener) -> SipEngine> = emptyMap()
) : VoipEngineListener {

    private val engineFactoryRegistry = SipEngineFactoryRegistry(sipEngineFactories)

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val telecomManager = appContext.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    val emergencyDetector = AndroidEmergencyDetector(appContext)
    val sipTelecomHelper = SipTelecomHelper(appContext)

    val cellularCallManager = CellularCallManager(
        context = appContext,
        simRepository = simRepository,
        settingsRepository = settingsRepository,
        glyphManager = glyphManager,
        onCallLogDirty = { callLogRepository.refreshAll() },
        onCellularIncomingWhileSipActive = { pauseActiveSipCallIfAny() },
        onMergeRefused = {
            val transportName = CallTransportType.CELLULAR.name
            onSipLog("mergeConference refused: transport=" + transportName)
        }
    )

    private var engine: SipEngine? = null
    private var engineInitError: String? = null
    // Log token for the current engine instance (e.g. "linphone"); set on
    // successful construction, cleared on disposal. Used for category-only logs.
    private var engineLogToken: String? = null
    // Kind of the current engine instance; paired with engineLogToken.
    // Backed by a StateFlow so the settings sheet observes the active engine
    // (issue #47) without polling or a parallel selector.
    private val _activeEngineKind = MutableStateFlow<SipEngineKind?>(null)

    // Last unavailable selection key (rawPresent + raw + available) already
    // latched/logged in ensureEngine; internal only — the raw stored value
    // is never logged. Reset whenever a call resolves Selected.
    private var lastUnavailableSelectionKey: Triple<Boolean, String?, Set<SipEngineKind>>? = null

    // Last switch decision key (decision, currentKind, hasActiveOrPendingCall)
    // already logged for the running engine; category-only, no raw stored value.
    private var lastEngineSwitchDecisionKey: Triple<EngineSelection.EngineSwitchDecision, SipEngineKind, Boolean>? = null

    /** Thread key currently open in the foreground UI (suppresses redundant notifications for that thread). */
    @Volatile
    var activeMessageThreadKey: String? = null

    private val sipConnections = HashMap<String, VoipConnection>()
    private var incomingSipUiShownForCallId: String? = null

    // #55 tombstone: keys of ended SIP calls, bounded FIFO. A duplicate or
    // delayed incoming callback reusing an ended key must never resurrect
    // the call (re-ring, re-report to Telecom) after cancellation/end.
    private val endedSipCallKeys = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            while (size > ENDED_SIP_CALL_KEY_CAP) {
                val eldest = iterator().next()
                remove(eldest)
            }
            return added
        }
    }

    private val pendingSipOutgoing = PendingSipOutgoing(SystemClock::elapsedRealtime)
    private val pendingHolds = PendingHoldRequests(SystemClock::elapsedRealtime)

    // #489 T3 debug event stream. Release-inert: the gate is
    // BuildConfig.DEBUG AND the persisted master switch, consulted before
    // every emission (see EvenStevenCallEventStream). One Stats line per
    // second while a SIP call is non-idle, frame watchdog polled every
    // 500 ms while video is active.
    private val evenStevenEventDispatcher = EvenStevenEvents.dispatcher
    private val evenStevenEventStream = EvenStevenCallEventStream(
        dispatcher = evenStevenEventDispatcher,
        isEnabled = {
            EvenStevenEventStreamGate.enabled(
                debugBuild = BuildConfig.DEBUG,
                prefEnabled = settingsRepository.current.debugEventStreamEnabled,
            )
        },
    )

    // #532: an engine may report a refused video upgrade synchronously inside
    // the toggle call (baresip port error, linphone update rc). The sequence
    // token lets the post-call optimistic commit detect that the rejection
    // callback already reverted the state; the captured pre-toggle local flag
    // is what the revert restores (remote video is kept independently).
    // Stale/duplicate rejections and call-end cleanup live in the tracker.
    private val videoToggles = SipVideoToggleTracker()

    // #449/#462: cross-transport continuations live in CrossTransportHoldTracker
    // (mirrors PendingHoldRequests): the second leg is never touched until the
    // first leg's hold is confirmed (or observed ON_HOLD for Telecom), and a
    // contingent outgoing dial rolls back when its hold expires unconfirmed.
    private val crossTransportHolds = CrossTransportHoldTracker(SystemClock::elapsedRealtime)

    private var lastPlacedKey: String? = null
    private var lastPlacedAtMs: Long = 0L

    /**
     * Test-only cellular placement seam (issue #28 exact-handle automation).
     *
     * While set, a cellular placement hands the exact [PhoneAccountHandle]
     * and Telecom extras it would dial with to this hook instead of calling
     * [TelecomManager.placeCall]. Production never sets it; on-device
     * instrumentation installs it by reflection so an Exact explicit-handle
     * routing test can assert the placed identity without placing a real
     * call. The hook must not throw; an exception is reported as a failed
     * placement, exactly like a Telecom rejection.
     */
    @VisibleForTesting
    @Volatile
    internal var cellularPlacementHookForTest: ((PhoneAccountHandle, Uri, Bundle) -> Unit)? = null

    private val _accountStatuses = MutableStateFlow<Map<String, AccountStatus>>(emptyMap())
    val accountStatuses: StateFlow<Map<String, AccountStatus>> = _accountStatuses.asStateFlow()

    private val _sipActiveCall = MutableStateFlow<UnifiedCallInfo?>(null)
    // #59 fix-4 staging: second SIP leg on the same account (mirrors _sipActiveCall confinement).
    private val _sipSecondaryLeg = MutableStateFlow<UnifiedCallInfo?>(null)

    // Issue #489 debug event stream: last snapshots seen by the diff collectors
    // and the sanitized terminal reason of a call that is about to leave the
    // model (the reason itself is transient, never part of UnifiedCallInfo).
    private var debugLastPrimaryCall: UnifiedCallInfo? = null
    private var debugLastSecondaryCall: UnifiedCallInfo? = null
    private var debugLastEngineKind: SipEngineKind? = null
    private val debugEndReasons = LinkedHashMap<String, String>()

    // Issue #59: primary callId held specifically to stage a second leg for
    // merge. Only this primary auto-resumes if the staged leg ends unmerged;
    // a manually held primary is never touched.
    private var mergeStagedPrimaryCallId: String? = null

    private val _sipLogs = MutableStateFlow<List<String>>(emptyList())
    val sipLogs: StateFlow<List<String>> = _sipLogs.asStateFlow()

    private val _sipLoggingEnabled = MutableStateFlow(true)
    val sipLoggingEnabled: StateFlow<Boolean> = _sipLoggingEnabled.asStateFlow()

    fun setSipLoggingEnabled(enabled: Boolean) {
        _sipLoggingEnabled.value = enabled
    }

    fun clearSipLogs() {
        _sipLogs.value = emptyList()
    }

    private val _lastStrictError = MutableStateFlow<String?>(null)
    val lastStrictError: StateFlow<String?> = _lastStrictError.asStateFlow()

    // Localized unavailable/construction message for the engine-choice UI.
    // Sanitized only: the raw stored value and throwable text never enter it.
    private val _sipEngineError = MutableStateFlow<String?>(null)

    /**
     * SIP engine choice state for the settings sheet (issue #47): the
     * registry's available kinds, the running kind, the persisted request and
     * the localized error. Derived from existing state; no parallel selector.
     */
    val sipEngineSettings: StateFlow<SipEngineSettingsState> =
        combine(settingsRepository.settings, _activeEngineKind, _sipEngineError) { settings, active, error ->
            SipEngineSettingsState.of(
                raw = settings.sipEngineChoiceRaw,
                active = active,
                available = engineFactoryRegistry.availableKinds,
                error = error,
            )
        }.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = SipEngineSettingsState(
                available = engineFactoryRegistry.availableKinds.sorted()
            )
        )

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    val availableLines: StateFlow<AvailableLinesSnapshot> = combine(
        simRepository.inventory,
        sipAccountRepository.accounts,
        _accountStatuses
    ) { inventory, sipAccounts, statuses ->
        UnifiedCallComposer.buildAvailableLines(inventory.lines, sipAccounts, statuses)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = AvailableLinesSnapshot(emptyList(), emptyList())
    )

    val callState: StateFlow<UnifiedCallState> = combine(
        cellularCallManager.snapshot,
        _sipActiveCall,
        _sipSecondaryLeg
    ) { cellSnap, sipCall, sipSecondary ->
        val composed = UnifiedCallComposer.compose(cellSnap.primary, cellSnap.secondary, sipCall)
        // #59 fix-4: surface same-account second SIP leg via existing secondary channel when free.
        val withSecondary =
            if (sipSecondary != null && sipCall != null && composed.secondaryCall == null) {
                composed.copy(secondaryCall = UnifiedCallComposer.sipAsSecondary(sipSecondary))
            } else {
                composed
            }
        // Issue #59 Bug A: nothing ever set canMerge=true for SIP, so the
        // merge tile was unreachable. Publish it exactly when the planner
        // says MERGE_READY for the live primary/secondary pair AND the
        // engine reports a verified conference capability.
        if (sipCall != null && sipSecondary != null &&
            withSecondary.primaryCall?.callId == sipCall.callId &&
            engine?.canConference() == true &&
            UnifiedCallActionPlanner.planMerge(
                sipMergeDescriptor(sipCall),
                sipMergeDescriptor(sipSecondary)
            ) == MergeAction.SIP_MERGE_READY
        ) {
            withSecondary.copy(
                primaryCall = withSecondary.primaryCall?.copy(canMerge = true)
            )
        } else {
            withSecondary
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = UnifiedCallState()
    )

    init {
        // #449: complete cross-transport swaps only after Telecom confirms the
        // cellular hold, and auto-resume a held leg when the other transport's
        // leg ends. Snapshot-driven so CellularCallManager needs no new hook.
        scope.launch {
            var lastCellularPrimaryId: String? = null
            cellularCallManager.snapshot.collect { snap ->
                val cell = snap.primary
                val previousId = lastCellularPrimaryId
                lastCellularPrimaryId = cell?.callId
                // #462: observed cellular ON_HOLD confirms swap continuations
                // (resume SIP) and clears outgoing-SIP contingencies; a vanished
                // tracked leg clears without touching SIP (kept held).
                executeCrossTransportActions(
                    crossTransportHolds.onCellularSnapshot(cell?.callId, cell?.phase)
                )
                val sip = _sipActiveCall.value
                if (sip != null && UnifiedCallActionPlanner.CrossTransportSwapPolicy.resumeSipAfterCellularEnd(
                        cellularEnded = previousId != null && cell == null,
                        sipIsOnHold = sip.isOnHold
                    )
                ) {
                    setSipHold(sip.callId, false)
                }
            }
        }
        // Strictly validate persisted line whenever SIMs or SIP accounts change.
        // Never silently jumps to another line if the selected line vanishes.
        scope.launch {
            availableLines.collect { lines ->
                val cfg = settingsRepository.current
                val rawSelected = cfg.selectedLineId
                val legacy = rawSelected as? CallLineId.LegacySim
                val migrated = legacy?.let { resolveLegacy(it, lines.sims.map { sim -> sim.id }) }
                if (legacy != null && migrated == null) {
                    // Ambiguous/missing legacy selection: leave the stored
                    // value intact; it stays unavailable for ordinary routing
                    // (fail-closed downstream) until a unique match exists or
                    // the user re-selects a line.
                } else {
                    val effective = migrated ?: rawSelected
                    if (migrated != null) {
                        settingsRepository.setSelectedLine(migrated, markAsUserChosen = false)
                    }
                    val validated = CallRouter.validateSelectedLine(
                        current = effective,
                        lines = lines,
                        hasEverSelectedLine = cfg.hasEverSelectedLine
                    )
                    if (validated != effective) {
                        settingsRepository.setSelectedLine(validated, markAsUserChosen = false)
                    }
                }
            }
        }
        // Issue #489 debug event stream. Debug builds only: release registers
        // no collector at all, so the stream is inert there.
        if (BuildConfig.DEBUG) {
            scope.launch {
                _sipActiveCall.collect { current ->
                    emitDebugCallSignals(EvenStevenCallSignal.LEG_PRIMARY, debugLastPrimaryCall, current)
                    debugLastPrimaryCall = current
                }
            }
            scope.launch {
                _sipSecondaryLeg.collect { current ->
                    emitDebugCallSignals(EvenStevenCallSignal.LEG_SECONDARY, debugLastSecondaryCall, current)
                    debugLastSecondaryCall = current
                }
            }
            scope.launch {
                _activeEngineKind.collect { kind ->
                    val previous = debugLastEngineKind
                    debugLastEngineKind = kind
                    val info = _sipActiveCall.value
                    if (previous != kind && kind != null && info != null) {
                        EvenStevenEvents.dispatcher.callState(
                            phase = info.phase.name,
                            changed = "engine",
                            engine = debugEngineToken(),
                            screen = debugScreen(EvenStevenCallSignal.LEG_PRIMARY),
                        )
                    }
                }
            }
        }
        // #489 T3: figures ticker + frame watchdog drive on the existing Main
        // scope. Debug-only and toggle-gated per emission inside the stream;
        // release builds never bind.
        if (BuildConfig.DEBUG) {
            evenStevenEventStream.bind(
                scope = scope,
                calls = _sipActiveCall,
                secondaryCalls = _sipSecondaryLeg,
                engineLabel = { _activeEngineKind.value?.name },
                snapshot = { callId -> getSipCallStats(callId) },
            )
        }
    }

    fun consumeStrictError() {
        _lastStrictError.value = null
    }

    /**
     * Surfaces a strict routing error through the same state the Blocked
     * placement path uses (MainActivity's StrictRouteErrorDialog), for
     * callers that must stop before [placeCall] — e.g. CallIntentActivity's
     * non-Exact explicit-handle gate. Formatting reuses [formatRouteError],
     * so the existing route_err_* strings apply unchanged.
     */
    fun reportStrictError(error: RouteError) {
        _lastStrictError.value = formatRouteError(error)
    }

    /**
     * Builds an immediate, synchronous snapshot of live SIMs, SIP accounts, and SIP statuses.
     * Prevents any coroutine dispatch lag from `combine(...).stateIn(...)` during strict routing.
     */
    fun currentLinesSnapshot(): AvailableLinesSnapshot = linesFor(simRepository.inventory.value)

    private fun linesFor(inventory: SimInventory): AvailableLinesSnapshot =
        UnifiedCallComposer.buildAvailableLines(
            sims = inventory.lines,
            accounts = sipAccountRepository.accounts.value,
            statuses = _accountStatuses.value
        )

    fun resolveListTap(source: TapSource): ListTapDecision {
        val inventory = simRepository.refreshSims()
        val cfg = settingsRepository.current
        // Parse-only legacy pins (favorites DB / recents) are substituted here,
        // at use, only on a unique full-identity match; the stored legacy key
        // is not rewritten. Unresolved legacy values flow through unchanged
        // and fail closed to AskUser in the router below.
        val legacyCandidates = inventory.lines.map { it.id }
        val resolvedSource: TapSource = when (source) {
            is TapSource.Recent -> (source.lastLineId as? CallLineId.LegacySim)
                ?.let { legacy -> resolveLegacy(legacy, legacyCandidates) }
                ?.let { resolved -> source.copy(lastLineId = resolved) } ?: source
            is TapSource.Favorite -> (source.pinnedLineId as? CallLineId.LegacySim)
                ?.let { legacy -> resolveLegacy(legacy, legacyCandidates) }
                ?.let { resolved -> source.copy(pinnedLineId = resolved) } ?: source
            is TapSource.Contact -> source
        }
        return CallRouter.resolveListTap(
            source = resolvedSource,
            currentSelectedLine = cfg.selectedLineId,
            lines = currentLinesSnapshot(),
            policy = cfg.routingPolicy,
            emergencyDetector = emergencyDetector
        )
    }

    /**
     * Strict fail-closed call placement entry point.
     * Routes exclusively via CallRouter and executes ONLY the exact approved RouteDecision.
     */
    fun placeCall(
        rawNumber: String,
        requestedLine: CallLineId?,
        displayName: String = rawNumber,
        withVideo: Boolean = false
    ): CallPlacementResult {
        // #489 P5: API-originated dials of emergency numbers are refused. The
        // dispatcher cannot always recover the number from the tapped node, so
        // the guard lives here, keyed on dispatch origin. Touch-originated
        // dials (context false) keep the existing emergency routing below.
        if (shouldRefuseRemoteEmergency(
                number = rawNumber,
                remoteOriginated = RemoteControlDispatchContext.isRemoteDispatch(),
                isEmergency = { emergencyDetector.isEmergencyNumber(it) }
            )
        ) {
            // Category-only log: never log the dialed number.
            onSipLog("remote emergency dial refused")
            val msg = appContext.getString(R.string.route_err_remote_emergency)
            _lastStrictError.value = msg
            return CallPlacementResult.Blocked(msg)
        }

        // Prevent accidental rapid double-tap duplicate calls within 800ms
        val now = System.currentTimeMillis()
        val dedupeKey = CallPlacementGuard.dedupeKey(rawNumber, requestedLine?.storageKey, withVideo)
        if (CallPlacementGuard.isDuplicate(dedupeKey, lastPlacedKey, lastPlacedAtMs, now)) {
            return CallPlacementResult.Placed
        }

        val inventory = simRepository.refreshSims()
        val lines = linesFor(inventory)
        val policy = settingsRepository.current.routingPolicy

        return when (
            val result = CallRouter.route(
                rawNumber = rawNumber,
                requestedLine = requestedLine,
                lines = lines,
                policy = policy,
                emergencyDetector = emergencyDetector
            )
        ) {
            is RouteResult.Rejected -> {
                val msg = formatRouteError(result.error)
                onSipLog("STRICT ROUTE BLOCKED")
                _lastStrictError.value = msg
                CallPlacementResult.Blocked(msg)
            }

            is RouteResult.Proceed -> {
                val placedResult = executeDecision(result.decision, inventory, displayName, withVideo)
                if (placedResult is CallPlacementResult.Placed) {
                    lastPlacedKey = dedupeKey
                    lastPlacedAtMs = System.currentTimeMillis()
                }
                placedResult
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun executeDecision(
        decision: RouteDecision,
        inventory: SimInventory,
        displayName: String,
        withVideo: Boolean = false
    ): CallPlacementResult {
        return when (decision) {
            is RouteDecision.PlaceCellularCall -> {
                if (!decision.isEmergency &&
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    val msg = appContext.getString(R.string.route_err_sim_permission)
                    _lastStrictError.value = msg
                    return CallPlacementResult.Blocked(msg)
                }

                val handle = if (decision.isEmergency) {
                    simRepository.findHandle(decision.sim.id)
                } else {
                    simRepository.revalidateHandle(inventory, decision.sim.id)
                }
                if (handle == null) {
                    val msg = appContext.getString(R.string.route_err_sim_unavailable, decision.sim.effectiveLabel)
                    _lastStrictError.value = msg
                    return CallPlacementResult.Blocked(msg)
                }

                // #449/#462: never dial cellular over an unconfirmed-held SIP
                // leg. Emergency dialing is exempt (never delay an emergency
                // on a hold). The dial is contingent on the SIP hold: register
                // BEFORE issuing it so both confirmation paths (async signal
                // and reentrant ConfirmedWhileInFlight) and the inbound expiry
                // (resolveHoldExpiry) are scoped to this dial; on expiry the
                // placed cellular leg rolls back instead of overlapping SIP.
                val sipToHold = _sipActiveCall.value
                var cellularDialToken: Long? = null
                if (!decision.isEmergency && sipToHold != null &&
                    (!sipToHold.isOnHold || sipToHold.holdPending)
                ) {
                    val token = crossTransportHolds.register(
                        kind = CrossTransportHoldTracker.Kind.SIP_HOLD_FOR_CELLULAR_DIAL,
                        sipCallId = sipToHold.callId,
                        cellularCallId = null,
                        baselineCellularCallId = cellularCallManager.snapshot.value.primary?.callId
                    )
                    scheduleCrossTransportTimeout(token)
                    cellularDialToken = token
                    val accepted = sipToHold.holdPending || setSipHold(sipToHold.callId, true)
                    if (!accepted) {
                        crossTransportHolds.cancel(token)
                        val msg = appContext.getString(R.string.route_err_sip_busy)
                        _lastStrictError.value = msg
                        return CallPlacementResult.Blocked(msg)
                    }
                }

                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle().apply {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    }
                    val hook = cellularPlacementHookForTest
                    if (hook != null) hook(handle, uri, extras) else telecomManager.placeCall(uri, extras)
                }.isSuccess

                if (placed) {
                    CallPlacementResult.Placed
                } else {
                    // Dial never placed: no contingency to roll back.
                    cellularDialToken?.let { crossTransportHolds.cancel(it) }
                    val msg = appContext.getString(R.string.route_err_cellular_failed)
                    _lastStrictError.value = msg
                    CallPlacementResult.Blocked(msg)
                }
            }

            is RouteDecision.PlaceEmergencyCellular -> {
                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle()
                    decision.preferredSim?.let { sim ->
                        simRepository.findHandle(sim.id)?.let { handle ->
                            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                        }
                    }
                    telecomManager.placeCall(uri, extras)
                }.isSuccess

                if (placed) {
                    CallPlacementResult.Placed
                } else {
                    val msg = appContext.getString(R.string.route_err_cellular_failed)
                    _lastStrictError.value = msg
                    CallPlacementResult.Blocked(msg)
                }
            }

            is RouteDecision.PlaceSipCall -> {
                val activeSip = _sipActiveCall.value
                val secondarySip = _sipSecondaryLeg.value
                val stageSecondLeg = if (activeSip != null && secondarySip == null && !pendingSipOutgoing.isBusy()) {
                    // #59 fix-4: relax ONLY the outgoing-second-leg gate when planMerge allows staging.
                    val primaryDesc = sipMergeDescriptor(activeSip)
                    val account = sipAccountRepository.getAccount(decision.accountId)
                    val candidateDesc = MergeLegDescriptor(
                        transport = CallTransportType.SIP,
                        phase = CallPhase.CONNECTING,
                        accountId = decision.accountId,
                        requiredEncryption = account?.mediaEncryption,
                        holdable = false
                    )
                    UnifiedCallActionPlanner.planMerge(primaryDesc, candidateDesc) == MergeAction.SIP_STAGE
                } else {
                    false
                }
                if ((activeSip != null && !stageSecondLeg) || pendingSipOutgoing.isBusy() || secondarySip != null) {
                    val msg = appContext.getString(R.string.route_err_sip_busy)
                    _lastStrictError.value = msg
                    return CallPlacementResult.Blocked(msg)
                }
                if (stageSecondLeg) {
                    // Hold first leg via existing path; refuse staging if hold is not accepted.
                    val held = setSipHold(activeSip!!.callId, true)
                    if (held) mergeStagedPrimaryCallId = activeSip!!.callId // #59 staging marker
                    if (!held) {
                        val msg = appContext.getString(R.string.route_err_sip_busy)
                        _lastStrictError.value = msg
                        return CallPlacementResult.Blocked(msg)
                    }
                }

                SipForegroundService.start(appContext)
                // #449/#462: hold a live cellular leg before the SIP leg goes
                // out. Telecom hold is async, so the request is contingent:
                // register BEFORE toggling; the snapshot collector clears the
                // contingency when Telecom reports ON_HOLD, and the timeout
                // cancels this SIP dial (restoring the cellular baseline) when
                // confirmation never arrives — mirroring PendingHoldRequests.
                // Emergency-like PBX dials are exempt from the contingency
                // (never delay/cancel an emergency dial on a hold, mirroring
                // the outgoing-cellular exemption above); the toggle request
                // is still issued best-effort.
                val cellToHold = cellularCallManager.snapshot.value.primary
                var outgoingSipHoldToken: Long? = null
                if (cellToHold != null && cellToHold.phase != CallPhase.ON_HOLD) {
                    if (!decision.bypassTelecomForEmergency) {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.CELLULAR_HOLD_FOR_SIP_DIAL,
                            sipCallId = null,
                            cellularCallId = cellToHold.callId,
                            baselineSipCallId = _sipActiveCall.value?.callId
                        )
                        scheduleCrossTransportTimeout(token)
                        outgoingSipHoldToken = token
                    }
                    cellularCallManager.toggleHold()
                }
                val effectiveDisplayName = displayName.ifBlank { decision.target }

                // CRITICAL: When dialing an emergency-like PBX number (e.g. 112/911) with
                // forceEmergencyViaSim == false, bypass TelecomManager.placeCall() completely
                // so Android/OEM firmware can NEVER hijack it into real cellular emergency services.
                if (decision.bypassTelecomForEmergency) {
                    onSipLog("Local PBX mode: direct SIP INVITE (Telecom bypassed)")
                    val started = initiateSipOutgoing(
                        conn = null,
                        number = decision.target,
                        accountId = decision.accountId,
                        displayName = effectiveDisplayName,
                        withVideo = withVideo,
                        asSecondaryLeg = stageSecondLeg
                    )
                    return if (started) {
                        CallPlacementResult.Placed
                    } else {
                        cancelOutgoingSipHoldContingency(outgoingSipHoldToken)
                        if (stageSecondLeg) {
                            // Staging failed before second leg became active; best-effort resume primary.
                            onSipLog("sip_merge_stage_failed reason=second_leg_start")
                            mergeStagedPrimaryCallId = null
                            val primaryId = activeSip?.callId
                            if (primaryId != null) runCatching { setSipHold(primaryId, false) }
                        }
                        val msg = appContext.getString(R.string.route_err_sip_engine)
                        _lastStrictError.value = msg
                        CallPlacementResult.Blocked(msg)
                    }
                }

                val requestId = pendingSipOutgoing.register(
                    SipDialRequest(decision.target, decision.accountId, effectiveDisplayName, withVideo, stageSecondLeg)
                )
                if (requestId == null) {
                    cancelOutgoingSipHoldContingency(outgoingSipHoldToken)
                    return CallPlacementResult.Blocked(appContext.getString(R.string.route_err_sip_busy))
                }

                if (!sipTelecomHelper.placeOutgoingSipCall(requestId, decision.target)) {
                    val pending = pendingSipOutgoing.take(requestId)
                    val started = pending != null && startPendingSipCall(pending, null)
                    if (!started) {
                        cancelOutgoingSipHoldContingency(outgoingSipHoldToken)
                        if (stageSecondLeg) {
                            onSipLog("sip_merge_stage_failed reason=second_leg_start")
                        }
                        val msg = appContext.getString(R.string.route_err_sip_engine)
                        _lastStrictError.value = msg
                        return CallPlacementResult.Blocked(msg)
                    }
                }
                CallPlacementResult.Placed
            }
        }
    }

    fun formatRouteError(error: RouteError): String = when (error) {
        RouteError.EmptyNumber -> appContext.getString(R.string.route_err_empty_number)
        RouteError.NoLineSelected -> appContext.getString(R.string.route_err_no_line)
        is RouteError.InvalidNumberForSim ->
            appContext.getString(R.string.route_err_invalid_number_for_sim, error.number)
        is RouteError.SimUnavailable ->
            appContext.getString(R.string.route_err_sim_unavailable, error.requestedHandleId)
        is RouteError.SipAccountNotFound ->
            appContext.getString(R.string.route_err_sip_missing)
        is RouteError.SipAccountDisabled ->
            appContext.getString(R.string.route_err_sip_disabled, error.accountLabel)
        is RouteError.SipAccountNotOnline -> {
            val stateLabel = appContext.getString(error.state.labelRes)
            val detailSuffix = if (error.detail.isNotBlank()) " — ${error.detail}" else ""
            appContext.getString(R.string.route_err_sip_offline, error.accountLabel, "$stateLabel$detailSuffix")
        }
        is RouteError.InvalidSipTarget ->
            appContext.getString(R.string.route_err_invalid_sip_target, error.input)
    }

    // ---------------------------------------------------------------- Unified In-Call Actions

    fun answerCurrentOrById(
        callId: String? = null,
        transportHint: CallTransportType? = null,
        withVideo: Boolean = false
    ) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.answer(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId ?: return
                answerSipCall(id, withVideo = withVideo)
            }
        }
    }

    fun declineCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.decline(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId ?: return
                declineSipCall(id)
            }
        }
    }

    fun hangupCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.hangup(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: _sipSecondaryLeg.value?.callId ?: return
                // Issue #59: hanging up a conference primary releases every
                // live leg, not just the primary's own dialog.
                val primary = _sipActiveCall.value
                if (primary != null && primary.isConference && primary.callId == id) {
                    primary.conferenceLegs.filter { !it.ended }.forEach { hangupSipCall(it.callId) }
                } else {
                    hangupSipCall(id)
                }
            }
        }
    }

    fun toggleMute() {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.toggleMute()
            CallTransportType.SIP -> toggleSipMute()
        }
    }

    fun toggleHold() {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.toggleHold()
            CallTransportType.SIP -> {
                // While pending, a toggle joins the request instead of reading the
                // not-yet-published display state.
                val pending = pendingHolds.pendingFor(primary.callId)
                val target = if (pending != null) !pending.targetHold else !primary.isOnHold
                setSipHold(primary.callId, target)
            }
        }
    }

    fun swapCalls() {
        val state = callState.value
        val primary = state.primaryCall ?: return
        val secondary = state.secondaryCall ?: return
        when (UnifiedCallActionPlanner.planSwap(primary.transportType, secondary.transportType)) {
            UnifiedCallActionPlanner.SwapAction.CELLULAR_SWAP -> cellularCallManager.swapCalls()
            UnifiedCallActionPlanner.SwapAction.CELLULAR_HOLD_SIP_UNHOLD -> {
                // #449/#462: hold cellular first; resume SIP only once Telecom reports
                // the cellular leg ON_HOLD (snapshot collector completes it, or
                // the contingency times out and SIP simply stays held).
                when (UnifiedCallActionPlanner.CrossTransportSwapPolicy.cellularPrimaryStep(
                    cellularCallManager.snapshot.value.primary?.phase
                )) {
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.RESUME_SIP ->
                        setSipHold(secondary.callId, false)
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.WAIT_CELLULAR_HOLD -> {
                        val cellId = cellularCallManager.snapshot.value.primary?.callId
                        if (cellId != null) {
                            val token = crossTransportHolds.register(
                                kind = CrossTransportHoldTracker.Kind.CELLULAR_HOLD_THEN_SIP_RESUME,
                                sipCallId = secondary.callId,
                                cellularCallId = cellId
                            )
                            scheduleCrossTransportTimeout(token)
                        }
                        cellularCallManager.toggleHold()
                    }
                    else -> Unit
                }
            }
            UnifiedCallActionPlanner.SwapAction.SIP_HOLD_CELLULAR_TOGGLE -> {
                // #449/#462: do not toggle cellular until the SIP hold is
                // CONFIRMED. A pending (unconfirmed) hold waits for its signal
                // or expiry; on timeout/rollback cellular stays untouched.
                // Register BEFORE issuing the hold so a reentrant confirmation
                // during setSipHold (ConfirmedWhileInFlight) completes it.
                when (UnifiedCallActionPlanner.CrossTransportSwapPolicy.sipPrimaryStep(
                    sipIsOnHold = primary.isOnHold,
                    sipHoldPending = primary.holdPending
                )) {
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.TOGGLE_CELLULAR ->
                        cellularCallManager.toggleHold()
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.WAIT_SIP_HOLD -> {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE,
                            sipCallId = primary.callId,
                            cellularCallId = secondary.callId
                        )
                        scheduleCrossTransportTimeout(token)
                    }
                    UnifiedCallActionPlanner.CrossTransportSwapPolicy.Step.HOLD_SIP_FIRST -> {
                        val token = crossTransportHolds.register(
                            kind = CrossTransportHoldTracker.Kind.SIP_HOLD_THEN_CELLULAR_TOGGLE,
                            sipCallId = primary.callId,
                            cellularCallId = secondary.callId
                        )
                        scheduleCrossTransportTimeout(token)
                        if (!setSipHold(primary.callId, true)) {
                            crossTransportHolds.cancel(token)
                        }
                    }
                    else -> Unit
                }
            }
            UnifiedCallActionPlanner.SwapAction.NONE -> Unit
        }
    }

    /**
     * Issue #59 participant control: ends one live conference leg through the
     * existing hangup path (secondary-leg clear / conferenceLegEnded keeps
     * the primary snapshot alive while legs remain). No-op for non-conference
     * calls, unknown legs, and already-ended legs.
     */
    fun endConferenceParticipant(legCallId: String) {
        val primary = _sipActiveCall.value ?: return
        if (!primary.isConference) return
        val leg = primary.conferenceLegs.firstOrNull { it.callId == legCallId } ?: return
        if (leg.ended) return
        // Issue #59: leaving a conference removes the participant from the
        // mix first; hangup is the fallback only when the engine refuses
        // removal, so the remaining legs keep their audio either way.
        val removed = runCatching { engine?.removeParticipant(legCallId) == true }.getOrDefault(false)
        if (!removed) {
            hangupSipCall(legCallId)
        }
    }

    // Issue #60: consent-based local recording wiring. Recording starts only
    // through toggleSipRecording (persisted opt-in + explicit tap + engine
    // support + RECORD_AUDIO), writes only inside the private recordings
    // directory, and stops on call end (clearSipActiveCall hook below).
    // State follows the engine-confirmed start/stop results, never the tap.
    private val _sipRecordingActive = MutableStateFlow(false)
    val sipRecordingActive: StateFlow<Boolean> = _sipRecordingActive.asStateFlow()

    private var recordingCallId: String? = null
    private var currentRecordingName: String? = null

    private fun recordingsDirectory(): File =
        File(appContext.filesDir, RECORDINGS_DIR_NAME).apply { mkdirs() }

    /** File name of the current/last recording in private storage, if any. */
    fun currentRecordingFileName(): String? = currentRecordingName

    /**
     * Whether the record tile is usable right now (issue #60): active SIP
     * call, persisted opt-in, engine-confirmed support, permission granted.
     * The explicit per-call consent is the tap itself, applied in
     * [toggleSipRecording]; this only pre-gates the tile.
     */
    fun recordingTileNow(recordAudioGranted: Boolean): Boolean {
        val info = _sipActiveCall.value ?: return false
        return recordingTileEnabled(
            call = info,
            consentGiven = settingsRepository.isRecordingConsentEnabled(),
            engineSupports = engine?.canRecordCall() ?: false,
            recordAudioGranted = recordAudioGranted
        )
    }

    /**
     * Starts recording when inactive, stops it when active (issue #60).
     * Returns true only on an engine-confirmed start/stop. Fail-closed:
     * any missing gate leaves recording off and logs a category token only
     * (never a call id, path, or number).
     */
    fun toggleSipRecording(explicitTapConsent: Boolean, recordAudioGranted: Boolean): Boolean {
        if (_sipRecordingActive.value) return stopSipRecording()
        val info = _sipActiveCall.value ?: return false
        val eng = engine ?: return false
        val consent = recordingConsentGiven(
            settingsRepository.isRecordingConsentEnabled(), explicitTapConsent
        )
        if (!recordingTileEnabled(info, consent, eng.canRecordCall(), recordAudioGranted)) {
            onSipLog("sip_recording_start_refused")
            return false
        }
        // Issue #60: atomic publish + exhaustion preflight. The engine
        // writes a `.partial.wav`; it becomes a `.wav` only after a
        // confirmed stop with a non-empty file (publishRecording).
        val dir = recordingsDirectory()
        val freeBytes = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(0L)
        if (freeBytes < RECORDING_MIN_FREE_BYTES) {
            onSipLog("sip_recording_start_refused_storage")
            publishRecordingFailed(info.callId)
            return false
        }
        val partialName = recordingPartialName(recordingFileName(info.callId, System.currentTimeMillis()))
        val target = File(dir, partialName)
        val started = runCatching { eng.startRecording(info.callId, target.absolutePath) }
            .getOrDefault(false)
        if (!started) {
            discardRecordingPartial(dir, partialName)
            onSipLog("sip_recording_start_failed")
            publishRecordingFailed(info.callId)
            return false
        }
        recordingCallId = info.callId
        currentRecordingName = partialName
        _sipRecordingActive.value = true
        updateSipCallById(info.callId) { current ->
            SipCallTransitions.recordingStarted(current, info.callId)
        }
        onSipLog("sip_recording_started")
        return true
    }

    /** Publishes FAILED record state on the live snapshot (#60 model wiring). */
    private fun publishRecordingFailed(callId: String) {
        updateSipCallById(callId) { current ->
            SipCallTransitions.recordingFailed(current, callId)
        }
    }

    /**
     * Permission-loss lifecycle stop (#60): when RECORD_AUDIO is no longer
     * granted while recording, stop engine-confirmed and discard the
     * partial (publishing marketable audio captured without permission
     * would be worse than discarding it).
     */
    fun reconcileRecordingPermission(recordAudioGranted: Boolean) {
        if (recordAudioGranted || !_sipRecordingActive.value) return
        val callId = recordingCallId ?: return
        runCatching { engine?.stopRecording(callId) }
        currentRecordingName?.let { discardRecordingPartial(recordingsDirectory(), it) }
        recordingCallId = null
        currentRecordingName = null
        _sipRecordingActive.value = false
        updateSipCallById(callId) { current ->
            SipCallTransitions.recordingStopped(current, callId)
        }
        onSipLog("sip_recording_stopped_permission_lost")
    }

    /**
     * User stop (issue #60). Clears state only on engine-confirmed stop.
     * On confirmed stop the partial is published (rename, non-empty only)
     * and the FINAL name is retained so explicit deletion stays reachable;
     * an empty/failed publish discards the partial instead.
     */
    fun stopSipRecording(): Boolean {
        val callId = recordingCallId ?: return false
        val eng = engine
        val stopped = runCatching { eng?.stopRecording(callId) == true }.getOrDefault(false)
        if (!stopped && eng != null) return false
        val dir = recordingsDirectory()
        // Issue #60 (checker): publish ONLY on an engine-confirmed stop. A
        // missing engine cannot confirm, so the partial is discarded
        // instead of renamed into a plausible-looking final file.
        currentRecordingName = if (stopped) {
            currentRecordingName?.let { publishRecording(dir, it) }
        } else {
            currentRecordingName?.let { discardRecordingPartial(dir, it); null }
        }
        recordingCallId = null
        _sipRecordingActive.value = false
        updateSipCallById(callId) { current ->
            SipCallTransitions.recordingStopped(current, callId)
        }
        onSipLog("sip_recording_stopped")
        return true
    }

    /**
     * Call-end stop (issue #60): the call is ending, so recording state is
     * cleared even if the engine stop reports failure — the engine is
     * tearing the call down anyway. Scoped to the recording call only.
     */
    private fun stopSipRecordingForCallEnd(callId: String) {
        if (recordingCallId != callId) return
        val stopped = runCatching { engine?.stopRecording(callId) == true }.getOrDefault(false)
        recordingCallId = null
        // Issue #60 (checker): same publish gate as user stop — only an
        // engine-confirmed stop publishes; otherwise the partial (possibly
        // truncated mid-write by teardown) is discarded, never renamed.
        val dir = recordingsDirectory()
        currentRecordingName = if (stopped) {
            currentRecordingName?.let { publishRecording(dir, it) }
        } else {
            currentRecordingName?.let { discardRecordingPartial(dir, it); null }
        }
        _sipRecordingActive.value = false
        onSipLog("sip_recording_stopped_call_ended")
    }

    /**
     * Explicit deletion path (issue #60): deletes one finished recording
     * strictly inside the private recordings directory. Refuses while the
     * named file is the active recording (stop first).
     */
    fun deleteSipRecording(fileName: String): Boolean {
        if (_sipRecordingActive.value && currentRecordingName == fileName) return false
        val target = recordingDeleteTarget(recordingsDirectory(), fileName) ?: return false
        return runCatching { !target.exists() || target.delete() }.getOrDefault(false)
    }

    fun mergeConference() {
        val primary = callState.value.primaryCall
        if (primary == null) {
            onSipLog("mergeConference refused: no primary call")
            return
        }
        if (primary.transportType == CallTransportType.CELLULAR) {
            cellularCallManager.mergeConference()
            return
        }
        // #59 fix-4: SIP conference merge attempt (user-triggered). Only when planMerge==SIP_MERGE_READY.
        if (primary.transportType == CallTransportType.SIP) {
            val primarySip = _sipActiveCall.value ?: return
            val secondarySip = _sipSecondaryLeg.value ?: return
            val action = UnifiedCallActionPlanner.planMerge(
                sipMergeDescriptor(primarySip),
                sipMergeDescriptor(secondarySip)
            )
            if (action != MergeAction.SIP_MERGE_READY) {
                onSipLog("mergeConference refused: transport=" + primary.transportType.name)
                return
            }
            // Issue #60: recording is not conference-capable; stop (and
            // publish) it BEFORE the merge attempt so no conference audio
            // is ever captured into a non-conference recording.
            if (_sipRecordingActive.value) stopSipRecording()
            val eng = engine ?: run {
                onSipLog("sip_merge_failed reason=engine_unavailable")
                return
            }
            // Issue #59: unsupported combinations stay unavailable —
            // capability is checked before any engine merge attempt.
            if (!eng.canConference()) {
                onSipLog("sip_merge_failed reason=unsupported_engine")
                return
            }
            val ok = runCatching {
                eng.mergeIntoConference(listOf(primarySip.callId, secondarySip.callId))
            }.getOrElse {
                onSipLog("sip_merge_failed reason=exception")
                false
            }
            if (!ok) {
                // Preserve first leg exactly (no state change except logging). Second leg remains separate.
                onSipLog("sip_merge_failed reason=engine_rejected")
                return
            }
            // Engine accepted: record both legs on the primary conference snapshot.
            // Secondary slot retained (no dedicated conference-call-id / per-participant model).
            _sipActiveCall.value = SipCallTransitions.conferenceMerged(
                current = _sipActiveCall.value ?: primarySip,
                callId = primarySip.callId,
                secondaryCallId = secondarySip.callId
            ) ?: primarySip.copy(
                isConference = true,
                conferenceCount = 2,
                canMerge = false
            )
            mergeStagedPrimaryCallId = null // merged: staging marker consumed
            onSipLog("sip_merge_started")
            return
        }
        val transportName = primary.transportType.name
        onSipLog("mergeConference refused: transport=" + transportName)
    }

    fun selectAudioRoute(route: AudioRoute) {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.selectAudioRoute(route)
            CallTransportType.SIP -> selectSipAudioRoute(route)
        }
    }

    fun sendDtmf(digit: Char) {
        val primary = callState.value.primaryCall
        if (primary == null) {
            onSipLog("DTMF refused: no primary call")
            return
        }
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.sendDtmf(primary.callId, digit)
            CallTransportType.SIP -> sendSipDtmf(primary.callId, digit)
        }
    }

    private fun resolveTransport(callId: String?, hint: CallTransportType?): CallTransportType? {
        val cellular = cellularCallManager.snapshot.value
        return UnifiedCallActionPlanner.resolveTransport(
            callId = callId,
            sipCallId = _sipActiveCall.value?.callId,
            sipSecondaryCallId = _sipSecondaryLeg.value?.callId,
            cellularPrimaryId = cellular.primary?.callId,
            cellularSecondaryId = cellular.secondary?.callId,
            primaryTransport = callState.value.primaryCall?.transportType,
            transportHint = hint,
        )
    }

    // ---------------------------------------------------------------- SIP Engine Management

    // Issue #261: synchronized on the same monitor as disposeEngine (the
    // only decided-switch disposal boundary, called below) so the
    // observe-decide-dispose-install sequence is atomic against a concurrent
    // disposeEngine: a refused dispose keeps the old instance, a successful
    // one installs its replacement exactly once. Reentrant: the dispose call
    // below re-enters this same monitor on the same thread.
    @Synchronized
    private fun ensureEngine(): SipEngine? {
        val existing = engine
        if (existing != null) {
            val availableEngines = engineFactoryRegistry.availableKinds
            val rawChoice = settingsRepository.current.sipEngineChoiceRaw
            val hasActiveOrPendingCall =
                _sipActiveCall.value != null ||
                    _sipSecondaryLeg.value != null ||
                    pendingSipOutgoing.isBusy()
            val currentKind = _activeEngineKind.value ?: EngineSelection.currentKind
            _activeEngineKind.value = currentKind
            val decision = engineFactoryRegistry.decideSwitch(
                rawPresent = rawChoice != null,
                raw = rawChoice,
                currentKind = currentKind,
                hasActiveOrPendingCall = hasActiveOrPendingCall,
            )
            if (decision != EngineSelection.EngineSwitchDecision.KEEP_CURRENT) {
                val key = Triple(decision, currentKind, hasActiveOrPendingCall)
                if (key != lastEngineSwitchDecisionKey) {
                    lastEngineSwitchDecisionKey = key
                    onSipLog("engine switch ${decision.name.lowercase(Locale.ROOT)} engine=${EngineSelection.logToken(currentKind)}")
                }
                if (decision == EngineSelection.EngineSwitchDecision.UNAVAILABLE) {
                    // Issue #47 gap: a switch request to an unavailable engine
                    // used to be silent while the running engine was kept.
                    // Surface the same localized message as the create path,
                    // latched so ensureEngine reads do not republish it.
                    val unavailableKey = Triple(rawChoice != null, rawChoice, availableEngines)
                    if (unavailableKey != lastUnavailableSelectionKey) {
                        lastUnavailableSelectionKey = unavailableKey
                        surfaceEngineUnavailable()
                    }
                } else {
                    // Requested kind is available: drop any stale error.
                    lastUnavailableSelectionKey = null
                    _sipEngineError.value = null
                }
                // Issue #46: this decided switch is the ONLY replacement
                // disposal boundary. Never dispose while a call is live or
                // pending, and only when the switch resolves to an available
                // kind that actually differs from the running instance.
                // disposeEngine silences the old instance for the replacement
                // (identity binding + terminal shutdown) and keeps it when
                // shutdown is refused, so never construct or fall back then.
                val replacement = engineFactoryRegistry.resolveSelection(
                    rawPresent = rawChoice != null,
                    raw = rawChoice,
                )
                val canReplace = !hasActiveOrPendingCall &&
                    replacement is Selection.Selected &&
                    replacement.kind != currentKind
                if (!canReplace || !disposeEngine("engineSwitch")) {
                    return existing
                }
                // Old instance is terminally closed and its listener binding
                // invalidated: fall through and install the replacement below.
            } else {
                lastEngineSwitchDecisionKey = null
                // Requested kind is the running one: no pending error.
                lastUnavailableSelectionKey = null
                _sipEngineError.value = null
                return existing
            }
        }
        // Fail-closed factory seam (issue #47): the registry resolves the
        // persisted explicit choice against the injected factory map before
        // invoking anything. An unavailable/absent selection constructs
        // nothing, surfaces the localized unavailable message, and never
        // falls back to another engine. A failed construction likewise
        // starts no other engine and registers no account on one.
        val availableEngines = engineFactoryRegistry.availableKinds
        val rawChoice = settingsRepository.current.sipEngineChoiceRaw
        // Issue #46 fix D wiring: bind listener to this specific engine instance.
        // The captured var is assigned only after construction returns, so any
        // callback arriving before assignment sees null and is dropped safely.
        // Identity precedent: requestSipEnd (engine === owner).
        // Both fields are set on the main thread immediately after construction,
        // before any subsequent main-thread callback dispatch.
        var createdInstance: SipEngine? = null
        val binding = EngineBinding(this) { val c = createdInstance; c != null && engine === c }
        return when (val created = engineFactoryRegistry.createSelected(
            rawPresent = rawChoice != null,
            raw = rawChoice,
            listener = binding,
        )) {
            is SipEngineFactoryRegistry.CreateResult.Created -> {
                val instance = created.engine
                createdInstance = instance
                engine = instance
                _activeEngineKind.value = created.kind
                engineInitError = null
                _sipEngineError.value = null
                engineLogToken = EngineSelection.logToken(created.kind)
                lastUnavailableSelectionKey = null
                lastEngineSwitchDecisionKey = null
                onSipLog("engine=${engineLogToken}")
                val savedCodecs = settingsRepository.current.audioCodecPreferences
                if (savedCodecs.isNotEmpty()) {
                    instance.applyAudioCodecPreferences(savedCodecs)
                }
                instance
            }
            is SipEngineFactoryRegistry.CreateResult.Unavailable -> {
                val key = Triple(rawChoice != null, rawChoice, availableEngines)
                if (key != lastUnavailableSelectionKey) {
                    lastUnavailableSelectionKey = key
                    val unavailableCategory = created.reason.name
                    onSipLog(
                        if (availableEngines.isEmpty()) "Engine unavailable: provider_missing"
                        else "Engine unavailable: $unavailableCategory"
                    )
                }
                surfaceEngineUnavailable()
                null
            }
            is SipEngineFactoryRegistry.CreateResult.Failed -> {
                // Issue #47: a failed selection must be VISIBLE, in the
                // localized unavailable message (parity with the Unavailable
                // branch), not only a throwable simple-name in logs/account
                // status. The sanitized category stays in the log line;
                // no other factory is called and nothing falls back.
                surfaceEngineUnavailable()
                onSipLog("Engine init error: ${created.errorCategory}")
                null
            }
        }
    }

    /**
     * Publishes the existing localized unavailable/construction message to
     * every consumer (strict routing error, engine-init status, settings UI).
     * Sanitized by construction: never the raw stored value or throwable text.
     */
    private fun surfaceEngineUnavailable() {
        val msg = appContext.getString(R.string.route_err_sip_engine_unavailable)
        engineInitError = msg
        _lastStrictError.value = msg
        _sipEngineError.value = msg
    }

    /**
     * Persists the user's engine choice through the existing repository
     * writer and reuses [ensureEngine]/[EngineSelection.decideSwitch]: the
     * switch applies immediately when idle and stays deferred while a call
     * or outgoing request is pending. Accounts are re-synced only when the
     * running instance actually changed.
     */
    fun requestSipEngine(kind: SipEngineKind) {
        settingsRepository.setSipEngineChoiceRaw(kind.name)
        val previous = engine
        val current = ensureEngine()
        if (current != null && current !== previous) {
            current.syncAccounts(sipAccountRepository.getAccounts())
        }
    }

    fun getSipAudioCodecs(): List<AudioCodecInfo> {
        val eng = ensureEngine() ?: return emptyList()
        return eng.getAudioCodecs()
    }

    fun updateAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        settingsRepository.setAudioCodecPreferences(preferences)
        engine?.applyAudioCodecPreferences(preferences)
    }

    fun sendSipMessage(
        accountId: String,
        target: String,
        body: String,
        displayName: String = ""
    ): VoipMessageSendResult {
        val cleanTarget = target.trim()
        val cleanBody = body.trim()
        if (!VoipMessageRepository.isValidSipMessageTarget(cleanTarget)) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_invalid_target))
        }
        if (cleanBody.isEmpty()) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_empty_body))
        }

        // Fail-closed: strictly validate the exact requested SIP account is enabled & REGISTERED.
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }
        val status = _accountStatuses.value[accountId]
        when (val gate = SipCallGuards.gateForMessage(
            accountExists = account != null,
            accountEnabled = account?.enabled ?: false,
            status = status
        )) {
            SipCallGuards.MessageAccountGate.Ok -> Unit
            SipCallGuards.MessageAccountGate.Missing -> return VoipMessageSendResult.Failed(
                appContext.getString(R.string.route_err_sip_missing)
            )
            SipCallGuards.MessageAccountGate.Disabled -> return VoipMessageSendResult.Failed(
                appContext.getString(R.string.route_err_sip_disabled, account!!.effectiveLabel)
            )
            is SipCallGuards.MessageAccountGate.NotOnline -> {
                val stateLabel = appContext.getString(gate.state.labelRes)
                val detailSuffix = if (gate.detail.isNotBlank()) " — ${gate.detail}" else ""
                return VoipMessageSendResult.Failed(
                    appContext.getString(R.string.route_err_sip_offline, account!!.effectiveLabel, "$stateLabel$detailSuffix")
                )
            }
        }
        val usableAccount = account!!
        val registeredStatus = status!!

        // Issue #42: what does not fit one SMS leaves through the line's
        // provider service (if it has one), the same for every SIP engine.
        when (ProviderSendPolicy.choose(cleanTarget, cleanBody, emptyList(), providerMessages?.isReady(accountId) == true)) {
            ProviderSendPolicy.Way.SIP -> Unit
            ProviderSendPolicy.Way.PROVIDER -> return sendThroughProvider(usableAccount, cleanTarget, cleanBody, displayName, emptyList())
            ProviderSendPolicy.Way.TOO_LARGE -> return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_too_large))
        }

        val eng = ensureEngine()
            ?: return VoipMessageSendResult.Failed(engineInitError ?: appContext.getString(R.string.route_err_sip_engine))
        val canonicalRemote = VoipMessageRepository.canonicalizeRemoteAddress(cleanTarget, usableAccount.domain)
        val canonicalThreadKey = VoipMessageRepository.threadKeyOf(accountId, canonicalRemote, usableAccount.domain)
        val msgId = eng.sendSipMessage(accountId, cleanTarget, cleanBody)
        val label = displayName.trim().ifBlank { canonicalRemote.substringBefore('@').ifBlank { canonicalRemote } }
        return if (msgId != null) {
            voipMessageRepository?.recordOutgoing(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = label,
                body = cleanBody,
                status = VoipMessageStatus.SENDING,
                transport = VoipMessageTransport.SIP_SIMPLE,
                externalId = msgId
            )
            VoipMessageSendResult.Dispatched(msgId, canonicalThreadKey)
        } else {
            val stateLabel = appContext.getString((registeredStatus.state).labelRes)
            val err = appContext.getString(R.string.route_err_sip_offline, usableAccount.effectiveLabel, stateLabel)
            voipMessageRepository?.recordOutgoing(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = label,
                body = cleanBody,
                status = VoipMessageStatus.FAILED,
                transport = VoipMessageTransport.SIP_SIMPLE,
                errorDetail = err
            )
            VoipMessageSendResult.Failed(err)
        }
    }

    /**
     * Pictures, with optional text, on a line with a provider service. There
     * is no SIP form of this, so without the service nothing is sent.
     */
    fun sendPictures(accountId: String, target: String, body: String, displayName: String, pictures: List<ProviderMedia>): VoipMessageSendResult {
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId && it.enabled }
            ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.route_err_sip_missing))
        val ready = providerMessages?.isReady(accountId) == true
        if (pictures.isEmpty() || ProviderSendPolicy.choose(target, body, pictures.map { it.bytes.size }, ready) != ProviderSendPolicy.Way.PROVIDER) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_too_large))
        }
        return sendThroughProvider(account, target.trim(), body.trim(), displayName, pictures)
    }

    private fun sendThroughProvider(
        account: SipAccount,
        target: String,
        body: String,
        displayName: String,
        pictures: List<ProviderMedia>
    ): VoipMessageSendResult {
        val remote = NanpNumber.sameContact(
            VoipMessageRepository.canonicalizeRemoteAddress(target, account.domain),
            voipMessageRepository?.remoteAddresses(account.id).orEmpty()
        )
        val label = displayName.trim().ifBlank { remote.substringBefore('@') }
        val stored = providerMessages!!.send(account.id, remote, label, body, pictures)
        return VoipMessageSendResult.Dispatched(stored.id, stored.threadKey)
    }

    fun syncSipAccounts(accounts: List<SipAccount>) {
        if (accounts.none { it.enabled }) {
            engine?.removeAll()
            _accountStatuses.value = emptyMap()
            SipForegroundService.updateStatusNotification(appContext)
            return
        }
        val eng = ensureEngine()
        if (eng == null) {
            val err = engineInitError ?: "Engine init failed"
            _accountStatuses.value = accounts.filter { it.enabled }.associate {
                it.id to AccountStatus(it.id, RegistrationState.ERROR, err)
            }
            return
        }
        eng.syncAccounts(accounts)
        val ids = accounts.filter { it.enabled }.map { it.id }.toSet()
        _accountStatuses.value = _accountStatuses.value.filterKeys { it in ids }
    }

    fun refreshSipRegistrations() {
        val eng = ensureEngine() ?: return
        eng.syncAccounts(sipAccountRepository.getAccounts())
        eng.refreshRegistrations()
    }

    fun onAppForeground() {
        providerMessages?.requestSync()
        engine?.onAppForeground()
    }

    fun onNetworkAvailable() {
        providerMessages?.requestSync()
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onNetworkAvailable()
    }

    /**
     * Issue #52/#53: invoked on the main thread when the SOCKS5+TURN network
     * plugin has rebound its sockets/TURN allocations after a network change.
     * Triggers an in-dialog re-INVITE on active calls bound to [relayKey] and
     * refreshes registrations on whichever SIP engine is active.
     */
    fun onSocksTurnRelayRebound(relayKey: String) {
        onSipLog("SOCKS+TURN relay rebound — refreshing active calls")
        val eng = engine ?: return
        eng.reinviteActiveRelayCalls(relayKey)
        eng.refreshRegistrations()
    }

    /**
     * Issue #52/#53: invoked on the main thread when the SOCKS5+TURN network
     * plugin suffers an unrecoverable TURN media/refresh failure. Terminates
     * affected calls fail-closed on whichever SIP engine is active; never
     * falls back to direct media and never logs [relayKey] or raw [reason].
     */
    fun onSocksTurnRelayMediaFailed(relayKey: String, reason: String) {
        onSipLog("SOCKS+TURN media relay lost — terminating affected calls (fail-closed)")
        engine?.terminateRelayCallsOnFailure(relayKey, reason)
    }

    fun onPushWakeReceived() {
        providerMessages?.requestSync()
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onPushWake()
    }

    fun reconnectAllSip() {
        val eng = ensureEngine() ?: return
        eng.removeAll()
        eng.syncAccounts(sipAccountRepository.getAccounts())
    }

    fun stopAllSip() {
        engine?.removeAll()
        _accountStatuses.value = emptyMap()
    }

    /**
     * Issue #46 fix D: coordinator-owned engine disposal boundary.
     *
     * Sequence (must hold as written):
     * 1) Take/clear pending outgoing FIRST so a late Telecom/outgoing
     *    callback cannot resurrect engine work mid-disposal.
     * 2) Call [SipEngine.shutdown] on the current engine instance.
     * 3) ONLY if shutdown() returns true (instance terminally closed):
     *    detach engine reference, clear SIP active-call/connections/
     *    account-status state (mirror the existing clear sites; the
     *    call-notification reset goes through [clearSipActiveCall]),
     *    and treat the engine as gone. The [EngineBinding] wrapper is
     *    invalidated implicitly because it compares against the
     *    coordinator-held engine reference (identity precedent:
     *    [requestSipEnd]); clearing the reference makes it drop
     *    callbacks. Binding must not be invalidated before shutdown
     *    returns true (see [EngineBinding] KDoc).
     * 4) If shutdown() returns false: abort disposal, keep engine and
     *    state intact, log a category-only refusal.
     *
     * Returns true only when the old engine was terminally closed and
     * coordinator state was cleared. No-op (returns false) when there
     * is no engine, so a second disposal/replacement can never
     * double-close harmfully; [SipEngine.shutdown] is itself idempotent.
     *
     * Single call site (grep-auditable): [ensureEngine], when an
     * engine-kind switch is actually decided and can be performed.
     * Future trigger (deferred):
     * - [SipForegroundService.onDestroy] replacement of [stopAllSip]
     * Explicitly excluded (per issue): background/onTaskRemoved,
     * account sync ([syncSipAccounts], [reconnectAllSip], [stopAllSip]),
     * and mere engine-selection reads ([ensureEngine] keeping current).
     *
     * #46 residual self-guard: disposal also refuses (returns false) while
     * a primary/secondary call is present or outgoing is pending, so the
     * property no longer depends solely on the ensureEngine gate.
     *
     * History asymmetry (documented decision): Linphone emits per-call ends
     * during shutdown (flag-last), so a disposed active call gets a history
     * row; Baresip close suppresses synchronous ends by design, so a call
     * active at disposal gets no history row. The self-guard makes disposal
     * under a live call unreachable from the only call site, so in practice
     * neither case arises; the asymmetry is recorded, not "fixed", because
     * synthesizing ends mid-shutdown risks coordinator re-entry.
     */
    @Synchronized
    fun disposeEngine(category: String): Boolean {
        val old = engine ?: return false
        val token = engineLogToken ?: "unknown"
        // #46 residual self-guard (defense in depth): the never-dispose-while-live
        // property previously lived solely in ensureEngine's canReplace gate.
        // Refuse here too so no future caller can dispose under a live call.
        if (_sipActiveCall.value != null || _sipSecondaryLeg.value != null ||
            pendingSipOutgoing.isBusy()
        ) {
            onSipLog("engine shutdown refused: call active or pending engine=$token category=$category")
            return false
        }
        // 1) Clear pending outgoing before shutdown so late callbacks cannot take it.
        pendingSipOutgoing.clear()

        // 2) Attempt terminal shutdown of the current instance.
        val closed = old.shutdown()
        if (!closed) {
            // Refusal: keep engine + state intact (coordinator must not replace a live engine).
            onSipLog("engine shutdown refused engine=$token category=$category")
            return false
        }

        // 3) Shutdown succeeded: detach and clear coordinator SIP state.
        //    Binding invalidation is implicit: EngineBinding compares against the
        //    coordinator-held engine reference; nulling it drops late callbacks.
        //    This happens only AFTER shutdown() returned true so final onCallEnded
        //    callbacks during shutdown were still forwarded.
        val activeCallId = _sipActiveCall.value?.callId
        engine = null
        engineLogToken = null
        _activeEngineKind.value = null
        lastEngineSwitchDecisionKey = null
        if (activeCallId != null) {
            clearSipActiveCall(activeCallId)
        } else {
            // No active call: still reset the incoming-UI marker defensively.
            incomingSipUiShownForCallId = null
        }
        // Ensure active call is cleared even if ownership guard prevented clear.
        _sipActiveCall.value = null
        // #46 residual: explicitly clear any secondary leg still present.
        // With the self-guard above this is reachable only when a leg
        // appears reentrantly during shutdown() (callbacks are still
        // forwarded until this point); it must not survive disposal
        // pointing at the dead engine.
        _sipSecondaryLeg.value?.let { secondary ->
            stopSipRecordingForCallEnd(secondary.callId)
            pendingHolds.drop(secondary.callId)
            _sipSecondaryLeg.value = null
        }
        sipConnections.clear()
        _accountStatuses.value = emptyMap()
        onSipLog("engine shutdown ok engine=$token category=$category")
        return true
    }

    // ---------------------------------------------------------------- SIP ConnectionService Callbacks

    internal fun onSipOutgoingConnectionCreated(
        requestId: String,
        createConnection: (SipDialRequest) -> VoipConnection
    ): VoipConnection? {
        val pending = pendingSipOutgoing.take(requestId) ?: return null
        val conn = createConnection(pending)
        startPendingSipCall(pending, conn)
        return conn
    }

    fun onSipTelecomOutgoingRejected(requestId: String) {
        val pending = pendingSipOutgoing.take(requestId) ?: return
        onSipLog("Telecom rejected self-managed SIP call, dialing strictly via the selected SIP engine")
        startPendingSipCall(pending, null)
    }

    private fun startPendingSipCall(request: SipDialRequest, conn: VoipConnection?): Boolean {
        val started = initiateSipOutgoing(
            conn,
            request.number,
            request.accountId,
            request.displayName,
            request.withVideo,
            request.asSecondaryLeg
        )
        if (!started) {
            if (request.asSecondaryLeg) {
                // Staging failed; preserve first leg (best-effort resume) and keep it separate.
                onSipLog("sip_merge_stage_failed reason=second_leg_start")
                mergeStagedPrimaryCallId = null
                _sipActiveCall.value?.let { runCatching { setSipHold(it.callId, false) } }
            }
            _lastStrictError.value = appContext.getString(R.string.route_err_sip_engine)
        }
        return started
    }

    private fun initiateSipOutgoing(
        conn: VoipConnection?,
        number: String,
        accountId: String,
        displayName: String,
        withVideo: Boolean = false,
        asSecondaryLeg: Boolean = false
    ): Boolean {
        val activeSip = _sipActiveCall.value
        val busy = SipCallGuards.isBusyForIncoming(sipActiveExists = activeSip != null)
        val allowSecondLeg = asSecondaryLeg && busy && _sipSecondaryLeg.value == null && activeSip != null &&
            run {
                val primaryDesc = sipMergeDescriptor(activeSip)
                val account = sipAccountRepository.getAccount(accountId)
                val candidateDesc = MergeLegDescriptor(
                    transport = CallTransportType.SIP,
                    phase = CallPhase.CONNECTING,
                    accountId = accountId,
                    requiredEncryption = account?.mediaEncryption,
                    holdable = false
                )
                UnifiedCallActionPlanner.planMerge(primaryDesc, candidateDesc) == MergeAction.SIP_STAGE
            }
        if (busy && !allowSecondLeg) {
            conn?.markDisconnected(DisconnectCause.BUSY)
            return false
        }
        // STRICT: exact accountId lookup ONLY — zero fallback to any other account
        val lookedUp = sipAccountRepository.getAccount(accountId)
        val eng = ensureEngine()
        if (!SipCallGuards.accountUsableForOutgoing(lookedUp?.enabled) || eng == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val account = lookedUp!!
        // Issue #532: audio-only providers (voip.ms) 488 video INVITEs —
        // never offer video there; the call goes out audio-first instead
        // of a guaranteed rejection + redial round-trip.
        val canVideo = withVideo &&
            !SipCallTransitions.isAudioOnlyProviderDomain(account.domain) &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val key = eng.makeCall(account.id, number, withVideo = canVideo) { id ->
            if (conn != null) {
                conn.sipCallId = id
                sipConnections[id] = conn
            }

            val outgoingInfo = UnifiedCallInfo(
                callId = id,
                transportType = CallTransportType.SIP,
                lineId = CallLineId.Sip(account.id),
                lineLabel = account.effectiveLabel,
                remoteNumber = number,
                remoteName = displayName,
                nameSource = CallerNameSource.UNKNOWN,
                isIncoming = false,
                phase = CallPhase.DIALING,
                audioRoute = eng.currentRoute(id) ?: AudioRoute.EARPIECE,
                availableRoutes = eng.availableRoutes(),
                availableCaptureRoutes = eng.availableCaptureRoutes(),
                detailBadge = account.transport.label,
                // #50: seed negotiated-unknown (NONE), never the desired
                // config; only an engine Forward overwrites this.
                mediaEncryption = SipMediaEncryption.NONE,
                isVideoCall = canVideo,
                localVideoEnabled = canVideo,
                canSwitchCamera = eng.canSwitchCamera(),
                engineCanHold = eng.canHold() // #57: capability pre-gate
            )
            if (asSecondaryLeg && _sipActiveCall.value != null && _sipSecondaryLeg.value == null) {
                _sipSecondaryLeg.value = outgoingInfo
                onSipLog("sip_merge_stage_started")
            } else {
                _sipActiveCall.value = outgoingInfo
                CustomRingbackManager.startIfEnabled(appContext, settingsRepository)
            }
            launchInCallActivity()
        }
        if (key == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        return true
    }

    fun acceptIncomingConnection(callId: String, conn: VoipConnection): Boolean {
        val current = _sipActiveCall.value
        val alreadyBound = sipConnections[callId]?.let { it !== conn } ?: false
        // #55: validate the LIVE engine call (not just the snapshot) and the
        // ended-key tombstone before attaching or allowing setRinging().
        val engineLive = callId !in endedSipCallKeys && engine?.isLiveIncomingCall(callId) == true
        if (!SipCallTransitions.canAttachIncoming(
                current = current,
                callId = callId,
                connectionCallId = conn.sipCallId,
                connectionAccountId = conn.accountId,
                connectionIsIncoming = conn.isIncoming,
                alreadyBound = alreadyBound,
                engineLive = engineLive
            )) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val existing = sipConnections.putIfAbsent(callId, conn)
        if (existing != null && existing !== conn) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        return true
    }

    fun onSipIncomingConnectionCreated(callId: String, conn: VoipConnection) {
        acceptIncomingConnection(callId, conn)
    }

    internal fun ownsSipConnection(conn: VoipConnection): Boolean =
        sipConnections.ownsSipConnection(_sipActiveCall.value?.callId, conn.sipCallId, conn) ||
            sipConnections.ownsSipConnection(_sipSecondaryLeg.value?.callId, conn.sipCallId, conn)

    fun showSipIncomingCallUi(callId: String) {
        if (callId in endedSipCallKeys) return // #55: cancelled calls never reappear.
        val info = _sipActiveCall.value
        if (!SipCallTransitions.shouldShowIncomingUi(info, callId, incomingSipUiShownForCallId)) return
        incomingSipUiShownForCallId = callId
        SipForegroundService.showIncomingCallNotification(appContext, info!!)
        val isScreenOff =
            (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == false
        val isLocked =
            (appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceLocked == true
        val canFsi = canUseFullScreenIntentCompat(appContext)
        if (shouldLaunchDirectActivity(info!!.isIncoming, canFsi, isLocked, isScreenOff)) {
            launchInCallActivity()
        } else {
            Log.i(
                TAG,
                "fgs_launch_suppressed reason=${fsiLaunchSuppressionReason(isLocked, isScreenOff)} canFsi=$canFsi"
            )
        }
    }

    // ---------------------------------------------------------------- SIP Call Control

    fun answerSipCall(callId: String, withVideo: Boolean = false) {
        val isSecondary = _sipSecondaryLeg.value?.callId == callId
        val info = (if (isSecondary) _sipSecondaryLeg.value else _sipActiveCall.value) ?: return
        // #55: never publish CONNECTING for an incoming call the engine no
        // longer holds live (remote cancelled / answered elsewhere but the
        // callback has not been processed into the snapshot yet).
        if (info.isIncoming && info.phase == CallPhase.INCOMING &&
            engine?.isLiveIncomingCall(callId) != true
        ) {
            onSipLog("answer refused: incoming call no longer live")
            return
        }
        val answerAccountId = (info.lineId as? CallLineId.Sip)?.accountId
        val canVideo = withVideo &&
            !SipCallTransitions.isAudioOnlyProviderDomain(
                answerAccountId?.let { sipAccountRepository.getAccount(it)?.domain }
            ) &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val updated = SipCallTransitions.answer(info, callId, canVideo) ?: return
        if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                callId, _sipActiveCall.value, _sipSecondaryLeg.value
            )) {
            glyphManager.stop()
        }
        if (isSecondary) {
            _sipSecondaryLeg.value = updated
        } else {
            _sipActiveCall.value = updated
            SipForegroundService.showOngoingCallNotification(appContext, updated)
        }
        sipConnections[callId]?.setActive()
        engine?.answer(callId, withVideo = canVideo)
        launchInCallActivity()
    }

    fun setSipVideoWindows(remoteView: Any?, previewView: Any?) {
        engine?.setVideoWindows(remoteView, previewView)
        // #489 T3: renderer texture updates are the only true frame evidence;
        // feed them to the watchdog (debug builds only, no surface ownership).
        evenStevenEventStream.attachRendererWindows(remote = remoteView, preview = previewView)
    }

    fun toggleSipVideo() {
        val info = _sipActiveCall.value ?: return
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.toggleVideo(info, hasPermission) ?: return
        val seq = videoToggles.begin(
            info.callId,
            capturedLocalVideo = info.localVideoEnabled,
            expectsVerdict = result.nextEnabled
        )
        engine?.setVideoEnabled(info.callId, result.nextEnabled)
        // #532: commit the optimistic snapshot only if no rejection callback
        // landed during the engine call (it invalidates the sequence and has
        // already applied the revert); overwriting it here re-claimed video.
        if (videoToggles.isCurrent(info.callId, seq)) {
            _sipActiveCall.value = result.info
            if (result.shouldUpgradeToSpeaker) {
                selectSipAudioRoute(AudioRoute.SPEAKER)
            }
        }
        videoToggles.commit(info.callId, seq)
        SipForegroundService.showOngoingCallNotification(appContext, _sipActiveCall.value ?: result.info)
    }

    fun respondToRemoteVideoUpgrade(accept: Boolean) {
        val info = _sipActiveCall.value ?: return
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.respondToVideoUpgrade(info, accept, hasPermission) ?: return
        val seq = videoToggles.begin(
            info.callId,
            capturedLocalVideo = info.localVideoEnabled,
            expectsVerdict = result.canAccept
        )
        engine?.respondToRemoteVideoUpgrade(info.callId, result.canAccept)
        // Same ordering guard as toggleSipVideo above.
        if (videoToggles.isCurrent(info.callId, seq)) {
            _sipActiveCall.value = result.info
            if (result.shouldUpgradeToSpeaker) {
                selectSipAudioRoute(AudioRoute.SPEAKER)
            }
        }
        videoToggles.commit(info.callId, seq)
        SipForegroundService.showOngoingCallNotification(appContext, _sipActiveCall.value ?: result.info)
    }

    fun switchSipCamera() {
        engine?.switchCamera()
    }

    fun verifyZrtpSas(verified: Boolean) {
        val info = _sipActiveCall.value ?: return
        engine?.verifyZrtpSas(info.callId, verified)
    }

    fun getSipCallStats(callId: String): SipCallStatsSnapshot? = engine?.getCallStats(callId)

    private fun stopCustomRingbackIfCellularIdle() {
        val cellPhase = cellularCallManager.snapshot.value.primary?.phase
        if (UnifiedCallActionPlanner.shouldStopCustomRingback(cellPhase)) {
            CustomRingbackManager.stop()
        }
    }

    fun declineSipCall(callId: String) = requestSipEnd(callId, DisconnectCause.REJECTED)

    fun hangupSipCall(callId: String) = requestSipEnd(callId, DisconnectCause.LOCAL)

    private val sipEnds = SipEndRequests { check ->
        scope.launch {
            delay(5_000L)
            check()
        }
    }

    private fun requestSipEnd(callId: String, cause: Int) {
        val owner = engine ?: return
        val connection = sipConnections[callId]
        sipEnds.request(
            callId, cause,
            ownsCall = {
                val activeId = _sipActiveCall.value?.callId
                val secondaryId = _sipSecondaryLeg.value?.callId
                engine === owner && (activeId == callId || secondaryId == callId) &&
                    sipConnections[callId] === connection
            },
            hasCall = { owner.hasCall(callId) },
            reconcile = { owner.reconcileEnd(callId) },
            send = {
                if (cause == DisconnectCause.REJECTED) owner.decline(callId) else owner.hangup(callId)
            },
            finish = {
                // #55: ringback cleanup is cellular-idle-gated internally and
                // safe for either leg; glyph stops only when no other leg rings.
                stopCustomRingbackIfCellularIdle()
                if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                        callId, _sipActiveCall.value, _sipSecondaryLeg.value
                    )) {
                    glyphManager.stop()
                }
                sipConnections.remove(callId)?.markDisconnected(cause)
                clearSipActiveCall(callId)
            },
        )
    }

    private fun toggleSipMute() {
        val info = _sipActiveCall.value ?: return
        applySipMute(!info.isMuted)
    }

    /**
     * Applies an explicit SIP mute state (#599). Publishes before the
     * engine call (same ordering as the route F1 precedent) so a
     * synchronous engine callback never reads stale mute state.
     * There is no Connection.setMuted API to push back into Telecom
     * (javap android-35/36: only onMuteStateChanged callback), so
     * Telecom-originated and UI-originated applies both end here.
     */
    private fun applySipMute(muted: Boolean) {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.setMute(info, muted) ?: return
        _sipActiveCall.value = updated
        engine?.setMute(updated.isMuted)
    }

    /**
     * Telecom-originated mute update for [callId] (headset/car/system
     * mute, #599). Idempotent: ignores echoes of state we already
     * applied. Primary-leg only — a mute arriving on the secondary
     * leg's connection must not flip the primary (review R2).
     */
    fun onSipTelecomMuteUpdated(callId: String, muted: Boolean) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callId || info.isMuted == muted) return
        applySipMute(muted)
    }

    fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {
        val operation = if (hold) "hold" else "resume"
        val liveEngine = engine
        if (liveEngine == null) {
            onSipLog("SIP $operation failed: engine unavailable")
            return false
        }
        val connection = sipConnections[callId]
        if (source != null && source !== connection) {
            onSipLog("SIP $operation failed: stale connection")
            return false
        }
        val current = sipCallById(callId)
        if (current == null) {
            onSipLog("SIP $operation failed: not accepted")
            return false
        }

        val pending = pendingHolds.pendingFor(callId)
        if (pending != null) {
            // Double-toggle join: move the target only; at most one op stays in flight.
            val followUp = pendingHolds.join(callId, hold)
            if (followUp == null) return true
            return runHoldIssue(liveEngine, connection, followUp)
        }

        val pendingInfo = SipCallTransitions.hold(current, callId, hold)
        if (pendingInfo == null) {
            onSipLog("SIP $operation failed: not accepted")
            return false
        }
        val baseline = HoldBaseline(
            localHold = current.localHold == LocalHoldState.HELD,
            remoteHold = current.remoteHold,
            phase = current.phase
        )
        val issue = pendingHolds.begin(callId, hold, baseline)
        // Pending is a separate field: isOnHold/phase stay at the confirmed baseline.
        publishSipCall(callId, pendingInfo)
        scheduleHoldTimeout(callId, issue.token)
        return runHoldIssue(liveEngine, connection, issue)
    }

    private fun runHoldIssue(eng: SipEngine, connection: VoipConnection?, issue: HoldIssue): Boolean {
        var outcome = issueHoldAttempt(eng, issue)
        while (outcome is HoldOutcome.FollowUp) {
            outcome = issueHoldAttempt(eng, outcome.issue)
        }
        if (eng !== engine || connection !== sipConnections[issue.callId]) {
            val pending = pendingHolds.pendingFor(issue.callId)
            pendingHolds.drop(issue.callId)
            // A replaced call that still exists must not stay stuck in PENDING; an
            // ended call has nothing left to restore.
            if (pending != null && sipCallById(issue.callId) != null) {
                resolveHoldExpiry(
                    HoldExpiry(issue.callId, issue.token, pending.baseline, pending.lastIssued)
                )
            }
            return false
        }
        return when (outcome) {
            HoldOutcome.Accepted -> true
            // #57: engine confirmed reentrantly inside setHold; publish the
            // confirmed state now instead of waiting for a second signal.
            is HoldOutcome.ConfirmedWhileInFlight -> {
                publishConfirmedLocalHold(issue.callId, outcome.hold, late = false)
                // #462 caveat#1: a reentrant confirmation settles HERE, not via
                // onSipLocalHoldChanged, so cross-transport continuations must
                // complete from this path too (registration precedes the issue).
                executeCrossTransportActions(
                    crossTransportHolds.onSipHoldConfirmed(issue.callId, outcome.hold)
                )
                true
            }
            is HoldOutcome.Expired -> {
                resolveHoldExpiry(outcome.expiry)
                onSipLog("SIP ${if (issue.hold) "hold" else "resume"} failed: not accepted")
                false
            }
            // Unreachable: the while loop above drains every FollowUp.
            is HoldOutcome.FollowUp -> error("FollowUp reached settled when: ${outcome.issue}")
            HoldOutcome.Dropped -> false
        }
    }

    private fun issueHoldAttempt(eng: SipEngine, issue: HoldIssue): HoldOutcome {
        val accepted = acceptedSipHold(issue.callId, { sipCallById(issue.callId) }) {
            runCatching { eng.setHold(issue.callId, issue.hold) }.getOrDefault(false)
        }
        return pendingHolds.onEngineResult(issue, accepted)
    }

    private fun scheduleHoldTimeout(callId: String, token: Long) {
        scope.launch {
            // #57: timeout is per attempt; a follow-up resets the attempt
            // clock, so re-arm while the same token is still pending.
            while (true) {
                delay(PendingHoldRequests.CONFIRM_TIMEOUT_MS)
                val expiry = pendingHolds.expireIfTimedOut(
                    callId,
                    token,
                    SystemClock.elapsedRealtime()
                )
                if (expiry != null) {
                    resolveHoldExpiry(expiry)
                    return@launch
                }
                if (pendingHolds.pendingFor(callId)?.token != token) return@launch
            }
        }
    }

    /**
     * Executes [CrossTransportHoldTracker] actions. Rollbacks are scoped to
     * legs that did not exist at registration (baselines are never touched),
     * and a cancelled SIP dial resumes a held cellular leg only when no SIP
     * leg end will do it via `clearSipActiveCall`'s auto-resume (no double toggle).
     */
    private fun executeCrossTransportActions(actions: List<CrossTransportHoldTracker.Action>) {
        for (action in actions) {
            when (action.kind) {
                CrossTransportHoldTracker.ActionKind.TOGGLE_CELLULAR -> {
                    // Revalidate the target: the tracked cellular leg may have
                    // ended or been replaced between confirmation and this
                    // action. Never toggle a different call.
                    val current = cellularCallManager.snapshot.value.primary
                    if (action.cellularCallId != null && current?.callId == action.cellularCallId) {
                        onSipLog("cross_transport_toggle_cellular sip=${action.sipCallId} confirmed=true")
                        cellularCallManager.toggleHold()
                    } else {
                        onSipLog(
                            "cross_transport_toggle_cellular_skipped " +
                                "sip=${action.sipCallId} tracked=${action.cellularCallId} " +
                                "current=${current?.callId}"
                        )
                    }
                }
                CrossTransportHoldTracker.ActionKind.RESUME_SIP -> {
                    action.sipCallId?.let { setSipHold(it, false) }
                }
                CrossTransportHoldTracker.ActionKind.ROLLBACK_CELLULAR_DIAL -> {
                    // Revalidate the target: the contingent cellular leg may
                    // have ended or been replaced between the dial and this
                    // rollback. Hang up only the tracked leg, never a
                    // replacement, and never the baseline leg.
                    val current = cellularCallManager.snapshot.value.primary
                    if (current != null && current.callId == action.cellularCallId &&
                        current.callId != action.baselineCellularCallId
                    ) {
                        onSipLog("cross_transport_rollback_cellular_dial cell=${current.callId} sip_hold_unconfirmed")
                        cellularCallManager.hangup(current.callId)
                        _lastStrictError.value = appContext.getString(R.string.route_err_sip_busy)
                    } else {
                        onSipLog(
                            "cross_transport_rollback_cellular_dial_skipped " +
                                "tracked=${action.cellularCallId} baseline=${action.baselineCellularCallId} " +
                                "current=${current?.callId}"
                        )
                    }
                }
                CrossTransportHoldTracker.ActionKind.CANCEL_SIP_OUTGOING -> {
                    pendingSipOutgoing.clear()
                    val active = _sipActiveCall.value
                    val secondary = _sipSecondaryLeg.value
                    var hungUpPrimary = false
                    if (active != null && active.callId != action.baselineSipCallId) {
                        onSipLog("cross_transport_cancel_sip_outgoing sip=${active.callId} cellular_hold_unconfirmed")
                        hangupSipCall(active.callId)
                        hungUpPrimary = true
                    }
                    if (secondary != null && secondary.callId != action.baselineSipCallId) {
                        onSipLog("cross_transport_cancel_sip_outgoing sip=${secondary.callId} cellular_hold_unconfirmed")
                        hangupSipCall(secondary.callId)
                    }
                    // clearSipActiveCall auto-resumes cellular ONLY when the
                    // primary SIP leg ends with no surviving secondary; a
                    // secondary-only cancel (or a promoted survivor) never
                    // triggers it, so restore cellular here in those cases.
                    val autoResumeOnPrimaryEnd = hungUpPrimary && secondary == null
                    if (!autoResumeOnPrimaryEnd) {
                        val cell = cellularCallManager.snapshot.value.primary
                        if (cell?.phase == CallPhase.ON_HOLD) cellularCallManager.toggleHold()
                    }
                    _lastStrictError.value = appContext.getString(R.string.route_err_sip_busy)
                }
            }
        }
    }

    /**
     * Mirrors [scheduleHoldTimeout] for cross-transport contingencies: after
     * each confirm window, re-observe the cellular snapshot (a raced ON_HOLD
     * still confirms), then expire the token. Registration removal (confirm,
     * expiry hook, cancel, call end) stops the loop.
     */
    private fun scheduleCrossTransportTimeout(token: Long) {
        scope.launch {
            while (true) {
                delay(CrossTransportHoldTracker.CONFIRM_TIMEOUT_MS)
                val snap = cellularCallManager.snapshot.value
                executeCrossTransportActions(
                    crossTransportHolds.onCellularSnapshot(snap.primary?.callId, snap.primary?.phase)
                )
                if (!crossTransportHolds.isPending(token)) return@launch
                executeCrossTransportActions(
                    crossTransportHolds.expireIfTimedOut(token, SystemClock.elapsedRealtime())
                )
                if (!crossTransportHolds.isPending(token)) return@launch
            }
        }
    }

    /**
     * The contingent SIP dial never started: cancel its cellular-hold
     * contingency and resume the cellular leg if the toggle already took effect.
     */
    private fun cancelOutgoingSipHoldContingency(token: Long?) {
        if (token != null) crossTransportHolds.cancel(token)
        val cell = cellularCallManager.snapshot.value.primary
        if (cell?.phase == CallPhase.ON_HOLD) cellularCallManager.toggleHold()
    }

    /**
     * Resolves an expired pending hold request. A null [HoldExpiry.lastIssued]
     * means the engine refused every operation and never moved, so the
     * pre-request baseline is still the truth. Otherwise an operation was
     * accepted but never confirmed: the call becomes UNCERTAIN and Telecom
     * follows the last accepted direction, never the baseline.
     */
    private fun resolveHoldExpiry(expiry: HoldExpiry) {
        // #449/#462: an unconfirmed SIP hold cancels the cross-transport swap
        // scoped to THIS leg (cellular stays exactly as it was) and rolls back
        // a contingent outgoing cellular dial (see CrossTransportHoldTracker).
        executeCrossTransportActions(crossTransportHolds.onSipHoldExpired(expiry.callId))
        val lastIssued = expiry.lastIssued
        if (lastIssued == null) {
            updateSipCallById(expiry.callId) { current ->
                SipCallTransitions.restoreHoldBaseline(current, expiry.baseline)
            }
            // Re-sync Telecom with the restored local state (VoipConnection onHold/onUnhold direction).
            val connection = sipConnections[expiry.callId]
            if (expiry.baseline.localHold) connection?.setOnHold() else connection?.setActive()
            onSipLog("SIP hold/resume unconfirmed: rolled back")
            return
        }
        updateSipCallById(expiry.callId) { current ->
            SipCallTransitions.holdUncertain(current, expiry.callId, lastIssued)
        }
        // Telecom follows the last accepted engine direction; the coordinator UI
        // stays UNCERTAIN until a late confirmation arrives.
        val connection = sipConnections[expiry.callId]
        if (lastIssued) connection?.setOnHold() else connection?.setActive()
        onSipLog("SIP hold/resume unconfirmed: uncertain")
    }

    override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
        when (val signal = pendingHolds.onLocalSignal(callKey, onHold)) {
            is HoldSignalResult.Confirmed -> {
                // Issue #60: recording is ACTIVE-only; a confirmed hold
                // stops it before the phase leaves ACTIVE.
                if (signal.hold && recordingCallId == callKey && _sipRecordingActive.value) {
                    stopSipRecording()
                }
                publishConfirmedLocalHold(callKey, signal.hold, late = signal.late)
                // #449/#462: cross-transport continuations wait for this
                // confirmation before touching the other transport. A late
                // confirmation after expiry finds no registration (no-op).
                executeCrossTransportActions(
                    crossTransportHolds.onSipHoldConfirmed(callKey, signal.hold)
                )
            }
            HoldSignalResult.Dropped -> Unit
        }
    }

    /**
     * Publishes a confirmed local hold/resume (#57). Telecom follows only
     * when the snapshot actually accepted the transition (ended-phase and
     * identity guards in [SipCallTransitions.confirmedLocalHold]).
     */
    private fun publishConfirmedLocalHold(callKey: String, hold: Boolean, late: Boolean) {
        val published = updateSipCallById(callKey) { current ->
            SipCallTransitions.confirmedLocalHold(current, callKey, hold)
        }
        if (!published) return
        val connection = sipConnections[callKey]
        if (hold) connection?.setOnHold() else connection?.setActive()
        if (late) onSipLog("SIP hold/resume confirmed after expiry")
    }

    private fun sipCallById(callId: String): UnifiedCallInfo? {
        val secondary = _sipSecondaryLeg.value
        if (secondary?.callId == callId) return secondary
        return _sipActiveCall.value?.takeIf { it.callId == callId }
    }

    private fun publishSipCall(callId: String, info: UnifiedCallInfo) {
        if (_sipSecondaryLeg.value?.callId == callId) {
            _sipSecondaryLeg.value = info
        } else {
            _sipActiveCall.value = info
        }
    }

    private fun pauseActiveSipCallIfAny() {
        val sip = _sipActiveCall.value ?: return
        if (UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(sip.phase, sip.isOnHold)) {
            setSipHold(sip.callId, true)
        }
    }

    private fun selectSipAudioRoute(route: AudioRoute) {
        val info = _sipActiveCall.value ?: return
        sipConnections[info.callId]?.switchAudioRoute(route)
        // #178 defect 2: record the request BEFORE the engine call, re-reading
        // fresh state, so a synchronous engine confirmation published during
        // setAudioRoute is not nulled afterwards by audioRouteRequested for
        // the same request.
        val fresh = _sipActiveCall.value
        if (fresh?.callId == info.callId) {
            SipCallTransitions.audioRouteRequested(fresh, route)?.let { _sipActiveCall.value = it }
        }
        engine?.setAudioRoute(info.callId, route)
    }

    /**
     * Sends a SIP DTMF digit. Returns true only when the digit was normalized to
     * the supported keypad alphabet and accepted by the active SIP engine for the
     * intended call. Returns false on rejection (invalid/unsupported digit, no
     * engine, unknown/inactive call, or engine/send failure). Never logs the digit.
     */
    fun sendSipDtmf(callId: String, digit: Char): Boolean {
        val eng = engine
        if (eng == null) {
            onSipLog("DTMF refused: no SIP engine")
            return false
        }
        // Restrict transmission to the intended ACTIVE SIP call (primary or
        // secondary leg), not merely a known snapshot (#58 residual).
        SipCallTransitions.dtmfTargetCall(_sipActiveCall.value, _sipSecondaryLeg.value, callId)
            ?: run {
                onSipLog("DTMF refused: unknown or inactive call")
                return false
            }
        // Normalize once via common policy before reaching the engine/native code.
        val normalized = DtmfPolicy.normalize(digit) ?: run {
            onSipLog("SIP: invalid DTMF digit")
            return false
        }
        return eng.sendDtmf(callId, normalized)
    }

    fun onSipAudioRouteUpdated(current: AudioRoute, available: Set<AudioRoute>) {
        val info = _sipActiveCall.value ?: return
        // #178 residual F1 (second site, mirrors selectSipAudioRoute): record
        // the framework route as the current request BEFORE the engine call,
        // so a synchronous engine report for this route is accepted instead
        // of being dropped as stale against the previous request (e.g. BT
        // disconnect -> Telecom earpiece while requested still says BT).
        val fresh = _sipActiveCall.value
        if (fresh?.callId == info.callId) {
            SipCallTransitions.audioRouteRequested(fresh, current)?.let { _sipActiveCall.value = it }
        }
        engine?.setAudioRoute(info.callId, current)
        val engRoutes = engine?.availableRoutes().orEmpty()
        val after = _sipActiveCall.value
        if (after?.callId == info.callId) {
            // #178 F12: capture set is engine truth — Telecom `available` is
            // playback-only info and must not be merged into capture availability.
            SipCallTransitions.audioRouteUpdated(
                after, current, available + engRoutes,
                availableCaptureRoutes = engine?.availableCaptureRoutes() ?: after.availableCaptureRoutes
            )?.let {
                _sipActiveCall.value = it
            }
        }
    }

    // ---------------------------------------------------------------- VoipEngineListener

    override fun onRegistrationChanged(status: AccountStatus) {
        _accountStatuses.value = _accountStatuses.value + (status.accountId to status)
        SipForegroundService.updateStatusNotification(appContext)
    }

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?
    ) {
        if (callKey.isBlank()) {
            onSipLog("Incoming SIP declined: blank call key")
            engine?.decline(callKey)
            return
        }
        // #55 tombstone: a duplicate/delayed callback for an ended key must
        // not resurrect the call.
        if (callKey in endedSipCallKeys) {
            onSipLog("Incoming SIP declined: ended-key tombstone hit")
            engine?.decline(callKey)
            return
        }
        // #55 live gate at publication: never publish/ring a call the
        // engine no longer holds live (cancelled/answered-elsewhere race).
        // Both production engines insert their live entry before invoking
        // this callback, so a genuine INVITE passes; an engine present but
        // unable to prove liveness fails closed.
        val eng = engine
        if (eng != null && !eng.isLiveIncomingCall(callKey)) {
            onSipLog("Incoming SIP declined: engine no longer holds call live")
            engine?.decline(callKey)
            return
        }
        // #59 fix-4: incoming second call stays busy-declined (byte-identical behavior).
        // #449: a live cellular leg also makes SIP busy (never two active transports).
        if (SipCallGuards.isBusyForIncoming(
                sipActiveExists = _sipActiveCall.value != null || _sipSecondaryLeg.value != null,
                crossTransportActiveExists = cellularCallManager.snapshot.value.primary != null
            )
        ) {
            onSipLog("Incoming SIP declined: busy (another call present)")
            engine?.decline(callKey, busy = true)
            return
        }
        // #49: with an engine-pinned snapshot, identity/policy/enabled all
        // come from the INVITE-time pin — never a repository re-read, so an
        // account edited/disabled after syncAccounts cannot diverge the
        // displayed line from the enforced pin. Legacy path (no snapshot)
        // keeps the repository read/gate.
        val account = if (accountSnapshot == null) sipAccountRepository.getAccount(accountId) else null
        val usableAtPin = accountSnapshot?.enabledAtPin
            ?: SipCallGuards.canAcceptIncoming(accountId, account?.enabled ?: false)
        if (!usableAtPin) {
            engine?.decline(callKey)
            onSipLog("Incoming SIP rejected: account not usable")
            return
        }
        val callInfo = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
            lineLabel = accountSnapshot?.lineLabel ?: account?.effectiveLabel ?: "SIP",
            remoteNumber = number,
            remoteName = name.ifBlank { number },
            nameSource = when {
                hasDisplayName && name.isNotBlank() -> CallerNameSource.SIP_FROM
                name.isNotBlank() || number.isNotBlank() -> CallerNameSource.NUMBER
                else -> CallerNameSource.UNKNOWN
            },
            isIncoming = true,
            phase = CallPhase.INCOMING,
            availableRoutes = engine?.availableRoutes() ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            availableCaptureRoutes = engine?.availableCaptureRoutes() ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            detailBadge = accountSnapshot?.transportLabel ?: account?.transport?.label ?: "SIP",
            // #50: seed negotiated-unknown (NONE), never desired config
            // (the #49 snapshot carries the pinned DESIRED mode for policy;
            // this field is negotiated state, overwritten only on Forward).
            mediaEncryption = SipMediaEncryption.NONE,
            isVideoCall = hasVideoOffer,
            incomingVideoOffer = hasVideoOffer,
            canSwitchCamera = engine?.canSwitchCamera() ?: false,
            engineCanHold = engine?.canHold() ?: false // #57: capability pre-gate
        )
        _sipActiveCall.value = callInfo
        if (!SipForegroundService.start(appContext)) {
            Log.w(TAG, "fgs_start_denied state=incoming")
        }
        glyphManager.startIncomingRing(settingsRepository.isNothingGlyphEnabled())

        showSipIncomingCallUi(callKey)
        val reported = sipTelecomHelper.reportIncomingSipCall(callKey, number, accountId, callInfo.remoteName)
        onSipLog("Incoming SIP (video=$hasVideoOffer, telecom=$reported)")
    }

    /**
     * Issue #49: an incoming SIP call was refused before binding because its
     * local identity was ambiguous/unresolved (or the account is gone). No
     * account was chosen. Make the refusal visible: unconditional log plus a
     * history row with no account, instead of the previous silent decline.
     */
    override fun onIncomingRejected(
        callKey: String,
        number: String,
        name: String,
        tier: String,
        candidates: Int
    ) {
        onSipLog("Incoming SIP refused: $tier local account (candidates=$candidates)")
        callLogRepository.addSipCallRecord(
            remoteNumber = number,
            remoteName = name.ifBlank { number },
            accountId = "",
            accountLabel = "SIP",
            direction = CallDirection.MISSED,
            timestampMs = System.currentTimeMillis(),
            durationSec = 0L
        )
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        val secondary = _sipSecondaryLeg.value
        val current = if (secondary?.callId == callKey) secondary else _sipActiveCall.value
        val result = SipCallTransitions.ringing(current, callKey, earlyMedia)
        if (result.stopRingback) {
            // Remote PBX is playing early media audio; stop local custom ringback to prevent clash
            CustomRingbackManager.stop()
        }
        result.info?.let { updated ->
            if (secondary?.callId == callKey) _sipSecondaryLeg.value = updated else _sipActiveCall.value = updated
        }
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        val secondary = _sipSecondaryLeg.value
        val isSecondary = secondary?.callId == callKey
        val info = if (isSecondary) secondary else _sipActiveCall.value
        info ?: return
        val updated = SipCallTransitions.connected(
            current = info,
            callKey = callKey,
            codecName = codecName,
            nowMs = System.currentTimeMillis(),
            audioRoute = engine?.currentRoute(callKey) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes,
            availableCaptureRoutes = engine?.availableCaptureRoutes() ?: info.availableCaptureRoutes
        ) ?: return
        CustomRingbackManager.stop()
        if (info.connectedAtMs <= 0L && !updated.isOnHold && !updated.holdPending) {
            glyphManager.onCallConnected(settingsRepository.isNothingGlyphEnabled())
            sipConnections[callKey]?.setActive()
        }
        if (isSecondary) {
            _sipSecondaryLeg.value = updated
            // Keep primary notification/state authoritative; secondary is surfaced via composer only.
        } else {
            _sipActiveCall.value = updated
            SipForegroundService.showOngoingCallNotification(appContext, updated)
        }
    }

    override fun onCallEnded(callKey: String, reason: String) {
        if (callKey.isNotBlank()) endedSipCallKeys.add(callKey) // #55 tombstone.
        val cause = sipEnds.ended(callKey) ?: DisconnectCause.REMOTE
        // #532: structured view of the engine's ended-reason text. Both
        // engines report code+phrase in it when they have one; it is null
        // for generic ends ("Call ended", "local hangup").
        val endReason = SipEndReason.parse(reason)
        // Issue #489: sanitized terminal reason for the debug ENDED event.
        recordDebugEndReason(callKey, cause, endReason.code)
        // #34: a local UI/Telecom decline arrives as a pending REJECTED request;
        // thread it into history classification so a declined SIP call is not
        // recorded as missed. Peer cancel/timeout carry no local request.
        val endedCause = if (cause == DisconnectCause.REJECTED) {
            SipCallTransitions.EndedCause.LOCAL_DECLINE
        } else {
            SipCallTransitions.EndedCause.OTHER
        }
        // #532: a final SIP rejection fills Telecom's Label/Description/
        // Reason instead of an empty (REMOTE) cause. Generic ends keep the
        // old single-argument cause (unchanged presentation).
        sipConnections.remove(callKey)?.markDisconnected(
            cause = cause,
            label = endReason.code?.takeIf { endReason.isFinalResponse }?.toString(),
            description = endReason.phrase.takeIf { endReason.isFinalResponse && it.isNotBlank() },
            reason = endReason.display.takeIf { endReason.isFinalResponse && it.isNotBlank() }
        )
        val secondaryInfo = _sipSecondaryLeg.value
        if (secondaryInfo?.callId == callKey) {
            // #59 fix-4: secondary leg ended; clear only leg2, never touch primary.
            val nowMs = System.currentTimeMillis()
            val ended = SipCallTransitions.classifyEnded(secondaryInfo, nowMs, endedCause)
            val accountId = (secondaryInfo.lineId as? CallLineId.Sip)?.accountId.orEmpty()
            val primaryInfo = _sipActiveCall.value
            if (primaryInfo != null && primaryInfo.isConference &&
                primaryInfo.conferenceLegs.any { it.callId == callKey }
            ) {
                val updatedPrimary = SipCallTransitions.conferenceLegEnded(primaryInfo, primaryInfo.callId, callKey)
                if (updatedPrimary != null) {
                    _sipActiveCall.value = updatedPrimary
                    val hasLiveLegs = updatedPrimary.conferenceLegs.any { !it.ended }
                    val primaryLegEnded = updatedPrimary.conferenceLegs
                        .firstOrNull { it.callId == primaryInfo.callId }?.ended == true
                    if (!hasLiveLegs && primaryLegEnded) {
                        // Last live leg ended after primary was already ended; clear primary now.
                        clearSipActiveCall(primaryInfo.callId)
                    }
                }
            }
            callLogRepository.addSipCallRecord(
                remoteNumber = secondaryInfo.remoteNumber,
                remoteName = secondaryInfo.remoteName,
                accountId = accountId,
                accountLabel = secondaryInfo.lineLabel,
                direction = ended.direction,
                timestampMs = nowMs,
                durationSec = ended.durationSec,
                nameSource = secondaryInfo.nameSource
            )
            clearSipActiveCall(callKey)
            // Issue #59: if this leg was staged for a merge that now cannot
            // happen (rejected/ended before merging), resume the primary
            // that was held FOR STAGING (mergeStagedPrimaryCallId) —
            // preserve-and-resume, no redial. A manually held primary is
            // never auto-resumed. The marker is consumed either way.
            val survivingPrimary = _sipActiveCall.value
            val stagedForMerge = mergeStagedPrimaryCallId == survivingPrimary?.callId
            mergeStagedPrimaryCallId = null
            if (stagedForMerge && survivingPrimary != null && !survivingPrimary.isConference &&
                survivingPrimary.localHold == LocalHoldState.HELD
            ) {
                setSipHold(survivingPrimary.callId, false)
            }
            // #55: the ended secondary leg's alerting cleanup is scoped like
            // the primary path — ringback (cellular-idle gated) always, glyph
            // only when no other leg is still ringing.
            stopCustomRingbackIfCellularIdle()
            if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                    callKey, _sipActiveCall.value, _sipSecondaryLeg.value
                )) {
                glyphManager.stop()
            }
            return
        }
        val info = _sipActiveCall.value
        if (info == null || info.callId != callKey) return
        stopCustomRingbackIfCellularIdle()
        if (SipCallTransitions.shouldStopGlyphAfterCallEnds(
                callKey, _sipActiveCall.value, _sipSecondaryLeg.value
            )) {
            glyphManager.stop()
        }

        val nowMs = System.currentTimeMillis()
        val ended = SipCallTransitions.classifyEnded(info, nowMs, endedCause)

        if (ended.isMissed) {
            SipForegroundService.showMissedCallNotification(
                appContext,
                info.lineLabel,
                info.remoteName.ifBlank { info.remoteNumber }
            )
        }

        val accountId = (info.lineId as? CallLineId.Sip)?.accountId.orEmpty()
        // Issue #532: 488 to a never-connected outgoing VIDEO invite ->
        // one automatic AUDIO redial (same account via normal placement,
        // so encryption policy is unchanged). Decided here from the
        // pre-cleanup snapshot; executed after clearSipActiveCall below.
        // #532 follow-up: a local cancel/hangup can still carry the final
        // response the network generated for it (487 for our CANCEL). That is
        // our end, not a peer rejection: neither surface nor redial on it.
        val locallyEnded = cause == DisconnectCause.LOCAL || cause == DisconnectCause.REJECTED
        val audioRedial = !info.isConference &&
            SipCallTransitions.shouldRedialAudioAfterVideoReject(info, reason, locallyEnded)
        callLogRepository.addSipCallRecord(
            remoteNumber = info.remoteNumber,
            remoteName = info.remoteName,
            accountId = accountId,
            accountLabel = info.lineLabel,
            direction = ended.direction,
            timestampMs = nowMs,
            durationSec = ended.durationSec,
            nameSource = info.nameSource
        )
        if (info.isConference && info.conferenceLegs.any { it.callId == callKey }) {
            val updatedPrimary = SipCallTransitions.conferenceLegEnded(info, callKey, callKey)
            val hasLiveLegs = updatedPrimary?.conferenceLegs?.any { !it.ended } == true
            if (updatedPrimary != null && hasLiveLegs) {
                _sipActiveCall.value = updatedPrimary
                // Primary leg ended but conference still has live legs; keep primary snapshot alive.
                if (SipCallTransitions.shouldResetIncomingUiShown(incomingSipUiShownForCallId, callKey)) {
                    incomingSipUiShownForCallId = null
                }
                return
            }
            if (updatedPrimary != null) {
                _sipActiveCall.value = updatedPrimary
            }
        }
        clearSipActiveCall(callKey)
        if (audioRedial) {
            val msg = withSipReason(
                appContext.getString(R.string.sip_video_not_supported_line), endReason
            )
            _lastStrictError.value = msg
            onSipLog("sip_video_488_audio_redial")
            placeCall(
                rawNumber = info.remoteNumber,
                requestedLine = CallLineId.Sip(accountId),
                displayName = info.remoteName,
                withVideo = false
            )
        } else if (SipCallTransitions.shouldSurfaceOutgoingRejection(info, reason, locallyEnded)) {
            // #532: any other final 4xx/5xx/6xx to the initial INVITE is
            // shown with its code/phrase instead of a silent generic end.
            _lastStrictError.value = appContext.getString(
                R.string.sip_call_rejected, endReason.display
            )
            onSipLog("sip_invite_rejected code=${endReason.code}")
        }
    }

    /** #532: append the engine's SIP code/phrase to a user-facing base message. */
    private fun withSipReason(base: String, reason: SipEndReason): String =
        if (reason.display.isBlank()) base else "$base: ${reason.display}"

    override fun onSipVideoUpgradeRejected(callKey: String, reason: String) {
        // Issue #532: the audio call stays up (engine kept it); revert the
        // optimistic toggle so the UI stops claiming video, and surface why
        // the upgrade did not land instead of a silent no-op.
        // Only the newest pending upgrade attempt may be rejected: a late
        // rejection after call end or after a newer toggle is ignored here
        // (the tracker is consumed exactly once and never reinserts state).
        if (sipCallById(callKey) == null) return
        val previousLocal = videoToggles.consumeRejection(callKey) ?: return
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoUpgradeFailed(current, callKey, previousLocal)
        }
        _lastStrictError.value = withSipReason(
            appContext.getString(R.string.sip_video_not_available), SipEndReason.parse(reason)
        )
        onSipLog("sip_video_upgrade_rejected")
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        updateSipCallById(callKey) { current -> SipCallTransitions.remoteHold(current, callKey, onHold) }
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String
    ) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.encryption(current, callKey, encryption, verified, sasToken)
        }
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean
    ) {
        val secondary = _sipSecondaryLeg.value
        val isSecondary = secondary?.callId == callKey
        val info = if (isSecondary) secondary else _sipActiveCall.value ?: return
        val result = SipCallTransitions.videoState(
            current = info,
            callKey = callKey,
            local = localVideoEnabled,
            remote = remoteVideoEnabled,
            incomingOffer = incomingVideoOffer,
            canSwitch = canSwitchCamera
        )
        val updated = result.info ?: return
        if (updated.callId != callKey) return
        if (isSecondary) {
            _sipSecondaryLeg.value = updated
        } else {
            _sipActiveCall.value = updated
            if (result.shouldUpgradeToSpeaker) {
                selectSipAudioRoute(AudioRoute.SPEAKER)
            }
            if (result.shouldNotify) {
                SipForegroundService.showOngoingCallNotification(appContext, updated)
            }
        }
    }

    /**
     * Media item (b): the camera could not be used; the user's picture is not
     * being sent. Same call-identity dispatch as the other per-call events
     * (secondary leg included) and never a terminal transition.
     */
    override fun onSipCameraNotWorking(callKey: String) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoFailure(current, callKey, VideoFailure.CAMERA_NOT_WORKING)
        }
        onSipLog("sip_camera_not_working")
    }

    /** Media item (b): the remote video could not be displayed. */
    override fun onSipVideoDisplayError(callKey: String) {
        updateSipCallById(callKey) { current ->
            SipCallTransitions.videoFailure(current, callKey, VideoFailure.VIDEO_DISPLAY_ERROR)
        }
        onSipLog("sip_video_display_error")
    }

    override fun onAudioDevicesChanged() {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.audioDevicesUpdated(
            current = info,
            audioRoute = engine?.currentRoute(info.callId) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes,
            availableCaptureRoutes = engine?.availableCaptureRoutes() ?: info.availableCaptureRoutes
        ) ?: return
        _sipActiveCall.value = updated
    }

    override fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?
    ) {
        // Per-call by identity: a report for an ended/replaced call is dropped
        // by the same callId check used by the other listener transitions.
        // #56 residual: route reports for the secondary leg land on the
        // secondary call, not the primary (same dispatch as other transitions).
        val isSecondary = _sipSecondaryLeg.value?.callId == callKey
        val target = if (isSecondary) _sipSecondaryLeg.value else _sipActiveCall.value
        val updated = SipCallTransitions.audioRouteReported(
            target, callKey, requested, playback, capture
        ) ?: return
        if (isSecondary) _sipSecondaryLeg.value = updated else _sipActiveCall.value = updated
    }

    override fun onSipLog(line: String) {
        if (!_sipLoggingEnabled.value) return
        val stamped = "${LocalTime.now().format(timeFormatter)}  $line"
        _sipLogs.value = (_sipLogs.value + stamped).takeLast(60)
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String
    ) {
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }
        val canonicalRemote = VoipMessageRepository.canonicalizeRemoteAddress(
            fromAddress,
            account?.domain.orEmpty()
        )
        val saved = voipMessageRepository?.recordIncoming(
            accountId = accountId,
            remoteAddress = NanpNumber.sameContact(canonicalRemote, voipMessageRepository.remoteAddresses(accountId)),
            remoteDisplayName = fromName,
            body = body,
            transport = VoipMessageTransport.SIP_SIMPLE,
            externalId = messageId
        ) ?: return
        announceIncomingMessage(saved)
    }

    /** Notification, or "read" when its thread is on screen; the same for SIP and provider messages. */
    fun announceIncomingMessage(saved: VoipMessage) {
        if (activeMessageThreadKey == saved.threadKey) {
            voipMessageRepository?.markThreadRead(saved.threadKey)
        } else {
            val lineLabel = sipAccountRepository.getAccount(saved.accountId)?.effectiveLabel ?: "SIP"
            SipForegroundService.showIncomingMessageNotification(
                context = appContext,
                lineLabel = lineLabel,
                senderName = saved.remoteDisplayName,
                body = saved.body.ifBlank { appContext.getString(R.string.messages_mms_picture_message) },
                threadKey = saved.threadKey
            )
        }
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String
    ) {
        voipMessageRepository?.updateStatus(messageId, status, errorDetail)
    }

    private fun sipMergeDescriptor(info: UnifiedCallInfo): MergeLegDescriptor = MergeLegDescriptor(
        transport = CallTransportType.SIP,
        phase = info.phase,
        accountId = (info.lineId as? CallLineId.Sip)?.accountId,
        requiredEncryption = info.mediaEncryption,
        // Issue #59 Bug B: `canHold` requires ACTIVE+IDLE, so a primary held
        // to stage the second leg read as "not holdable" and planMerge
        // refused at merge time. The planner's holdable means "engine can
        // hold this leg and it is not mid-transition": a HELD primary is
        // exactly the staged state merge expects.
        holdable = info.engineCanHold &&
            info.localHold != LocalHoldState.PENDING_HOLD &&
            info.localHold != LocalHoldState.PENDING_RESUME &&
            info.localHold != LocalHoldState.UNCERTAIN
    )

    private fun isSecondarySipCall(callKey: String): Boolean = _sipSecondaryLeg.value?.callId == callKey

    private fun updateSipCallById(callKey: String, transform: (UnifiedCallInfo) -> UnifiedCallInfo?): Boolean {
        val secondary = _sipSecondaryLeg.value
        if (secondary?.callId == callKey) {
            val updated = transform(secondary) ?: return false
            if (updated.callId == callKey) _sipSecondaryLeg.value = updated
            return true
        }
        val primary = _sipActiveCall.value
        if (primary?.callId == callKey) {
            val updated = transform(primary) ?: return false
            if (updated.callId == callKey) _sipActiveCall.value = updated
            return true
        }
        return false
    }

    private fun clearSipActiveCall(callKey: String) {
        // Issue #60: ending the recorded call stops its recording first.
        stopSipRecordingForCallEnd(callKey)
        // Call end/replacement drops pending without rollback: nothing left to restore.
        pendingHolds.drop(callKey)
        videoToggles.clear(callKey)
        crossTransportHolds.onSipCallEnded(callKey)
        // #59 fix-4: secondary leg end/hangup clears ONLY leg2; primary untouched.
        val secondary = _sipSecondaryLeg.value
        if (secondary?.callId == callKey) {
            _sipSecondaryLeg.value = null
            onSipLog("sip_merge_secondary_cleared")
            // Do not touch primary call state or shared primary notification.
            if (_sipActiveCall.value == null) {
                SipForegroundService.clearCallNotification(appContext)
            }
            return
        }
        if (SipCallTransitions.shouldResetIncomingUiShown(incomingSipUiShownForCallId, callKey)) {
            incomingSipUiShownForCallId = null
        }
        val info = _sipActiveCall.value
        if (!SipCallNotificationOwnership.mayClearSharedCallNotification(info?.callId, callKey)) {
            // Stale or duplicate end for a call that is no longer current: the shared
            // ongoing-call notification and FGS ownership belong to the current call.
            return
        }
        if (info != null) {
            _sipActiveCall.value = null
            // Promote surviving secondary SIP leg to primary so it remains controllable.
            val promoted = _sipSecondaryLeg.value
            if (promoted != null) {
                _sipSecondaryLeg.value = null
                _sipActiveCall.value = promoted
                SipForegroundService.showOngoingCallNotification(appContext, promoted)
                return
            }
            // #449: no SIP leg survives; resume a cellular leg left held by a swap.
            val cell = cellularCallManager.snapshot.value.primary
            if (UnifiedCallActionPlanner.CrossTransportSwapPolicy.resumeCellularAfterSipEnd(
                    sipEnded = true,
                    cellularPhase = cell?.phase
                )
            ) {
                cellularCallManager.toggleHold()
            }
        }
        SipForegroundService.clearCallNotification(appContext)
    }

    // ---------------------------------------------------------------- Issue #489 debug events

    private fun debugEngineToken(): String? = _activeEngineKind.value?.name?.lowercase(Locale.US)

    /**
     * Mute CAPABILITY, not measured state: Linphone applies
     * `core.setMicEnabled`, while the production baresip port returns
     * Unsupported for setMute. Neither port has a mute getter, so this is the
     * app's request state plus what the engine can do with it.
     */
    private fun debugMicAvailable(): Boolean? = when (_activeEngineKind.value) {
        SipEngineKind.LINPHONE -> true
        SipEngineKind.BARESIP -> false
        null -> null
    }

    private fun debugScreen(leg: String): String =
        if (leg == EvenStevenCallSignal.LEG_PRIMARY) DEBUG_SCREEN_PRIMARY else DEBUG_SCREEN_SECONDARY

    /** Turns one model diff into sanitized event lines; never values, only field names and enums. */
    private fun emitDebugCallSignals(leg: String, previous: UnifiedCallInfo?, current: UnifiedCallInfo?) {
        val signals = EvenStevenCallDiff.diff(leg, previous, current, micAvailable = debugMicAvailable())
        for (signal in signals) {
            when (signal) {
                is EvenStevenCallSignal.State -> {
                    // The end reason is transient: consume it exactly once when the
                    // call leaves the model, never for ordinary field updates.
                    val reason = if (signal.phase == EvenStevenCallSignal.PHASE_ENDED) {
                        previous?.callId?.let { debugEndReasons.remove(it) }
                    } else {
                        null
                    }
                    EvenStevenEvents.dispatcher.callState(
                        phase = signal.phase,
                        previousPhase = signal.previousPhase,
                        changed = signal.changed,
                        reason = reason,
                        engine = debugEngineToken(),
                        screen = debugScreen(leg),
                    )
                }

                is EvenStevenCallSignal.Route -> EvenStevenEvents.dispatcher.audioRoute(
                    requested = signal.requested,
                    playback = signal.playback,
                    capture = signal.capture,
                    screen = debugScreen(leg),
                )

                is EvenStevenCallSignal.Mic -> EvenStevenEvents.dispatcher.mic(
                    muted = signal.muted,
                    available = signal.available,
                    screen = debugScreen(leg),
                )
            }
        }
    }

    /**
     * Caches the sanitized terminal reason for the coming ENDED event. The
     * cause becomes a fixed label; the SIP code stays numeric; the engine's
     * raw text (phrase, server, exception message) never enters the stream.
     */
    private fun recordDebugEndReason(callKey: String, cause: Int, sipCode: Int?) {
        if (!BuildConfig.DEBUG) return
        if (debugEndReasons.size >= DEBUG_END_REASON_CAP) debugEndReasons.clear()
        debugEndReasons[callKey] = EvenStevenEndReason.label(debugCauseLabel(cause), sipCode)
    }

    private fun debugCauseLabel(cause: Int): String = when (cause) {
        DisconnectCause.LOCAL -> "local"
        DisconnectCause.REMOTE -> "remote"
        DisconnectCause.REJECTED -> "rejected"
        DisconnectCause.BUSY -> "busy"
        DisconnectCause.CANCELED -> "canceled"
        DisconnectCause.MISSED -> "missed"
        DisconnectCause.ERROR -> "error"
        DisconnectCause.RESTRICTED -> "restricted"
        else -> "other"
    }

    private fun launchInCallActivity() {
        val result = runCatching {
            val intent = Intent(appContext, InCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            appContext.startActivity(intent)
        }
        if (result.isFailure) {
            Log.w(TAG, "launchInCallActivity: startActivity failed", result.exceptionOrNull())
        }
    }

    private companion object {
        const val TAG = "UnifiedCallCoordinator"

        /** #55: ended-call tombstones retained (FIFO) to block resurrection. */
        const val ENDED_SIP_CALL_KEY_CAP = 64

        /** Issue #60: refuse recording start below this free-space floor. */
        const val RECORDING_MIN_FREE_BYTES = 1_000_000L

        /** Issue #489: debug stream screens, leg-qualified (never a call id or number). */
        const val DEBUG_SCREEN_PRIMARY = "coordinator"
        const val DEBUG_SCREEN_SECONDARY = "coordinator:leg2"

        /** Issue #489: bounded end-reason cache (a conference leg may never consume its entry). */
        const val DEBUG_END_REASON_CAP = 16
    }
}
