package org.evensteven.phone.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import android.util.Log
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
import org.evensteven.phone.R
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.data.RECORDINGS_DIR_NAME
import org.evensteven.phone.data.recordingConsentGiven
import org.evensteven.phone.data.recordingDeleteTarget
import org.evensteven.phone.data.recordingFileName
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.model.AvailableLinesSnapshot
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
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.model.labelRes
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
import org.evensteven.phone.sip.Selection
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.SipTelecomHelper
import org.evensteven.phone.telecom.VoipConnection
import org.evensteven.phone.ui.incall.InCallActivity
import org.evensteven.phone.ui.incall.recordingTileEnabled
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

sealed class CallPlacementResult {
    data object Placed : CallPlacementResult()
    data class Blocked(val message: String) : CallPlacementResult()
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
    /**
     * Injected SIP engine provider seam (issue #22). [EvenStevenApp] passes the
     * Linphone factory when the Linphone feature is present. A build/flavor
     * without Linphone passes `null`: no engine is constructed and SIP stays
     * unavailable rather than falling back to another engine kind or rerouting
     * SIP actions to a cellular line.
     */
    private val createSipEngine: ((VoipEngineListener) -> SipEngine)?
) : VoipEngineListener {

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
    private var engineKind: SipEngineKind? = null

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

    private val pendingSipOutgoing = PendingSipOutgoing(SystemClock::elapsedRealtime)
    private val pendingHolds = PendingHoldRequests(SystemClock::elapsedRealtime)

    private var lastPlacedKey: String? = null
    private var lastPlacedAtMs: Long = 0L

    private val _accountStatuses = MutableStateFlow<Map<String, AccountStatus>>(emptyMap())
    val accountStatuses: StateFlow<Map<String, AccountStatus>> = _accountStatuses.asStateFlow()

    private val _sipActiveCall = MutableStateFlow<UnifiedCallInfo?>(null)
    // #59 fix-4 staging: second SIP leg on the same account (mirrors _sipActiveCall confinement).
    private val _sipSecondaryLeg = MutableStateFlow<UnifiedCallInfo?>(null)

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
        if (sipSecondary != null && sipCall != null && composed.secondaryCall == null) {
            composed.copy(secondaryCall = UnifiedCallComposer.sipAsSecondary(sipSecondary))
        } else {
            composed
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = UnifiedCallState()
    )

    init {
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
    }

    fun consumeStrictError() {
        _lastStrictError.value = null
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

                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle().apply {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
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
                    if (!held) {
                        val msg = appContext.getString(R.string.route_err_sip_busy)
                        _lastStrictError.value = msg
                        return CallPlacementResult.Blocked(msg)
                    }
                }

                SipForegroundService.start(appContext)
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
                        if (stageSecondLeg) {
                            // Staging failed before second leg became active; best-effort resume primary.
                            onSipLog("sip_merge_stage_failed reason=second_leg_start")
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
                ) ?: return CallPlacementResult.Blocked(appContext.getString(R.string.route_err_sip_busy))

                if (!sipTelecomHelper.placeOutgoingSipCall(requestId, decision.target)) {
                    val pending = pendingSipOutgoing.take(requestId)
                    val started = pending != null && startPendingSipCall(pending, null)
                    if (!started) {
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
                hangupSipCall(id)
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
                cellularCallManager.toggleHold()
                setSipHold(secondary.callId, false)
            }
            UnifiedCallActionPlanner.SwapAction.SIP_HOLD_CELLULAR_TOGGLE -> {
                if (setSipHold(primary.callId, true)) cellularCallManager.toggleHold()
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
        hangupSipCall(legCallId)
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
        val name = recordingFileName(info.callId, System.currentTimeMillis())
        val target = File(recordingsDirectory(), name)
        val started = runCatching { eng.startRecording(info.callId, target.absolutePath) }
            .getOrDefault(false)
        if (!started) {
            onSipLog("sip_recording_start_failed")
            return false
        }
        recordingCallId = info.callId
        currentRecordingName = name
        _sipRecordingActive.value = true
        onSipLog("sip_recording_started")
        return true
    }

    /** User stop (issue #60). Clears state only on engine-confirmed stop. */
    fun stopSipRecording(): Boolean {
        val callId = recordingCallId ?: return false
        val stopped = runCatching { engine?.stopRecording(callId) == true }.getOrDefault(false)
        if (!stopped && engine != null) return false
        recordingCallId = null
        currentRecordingName = null
        _sipRecordingActive.value = false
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
        runCatching { engine?.stopRecording(callId) }
        recordingCallId = null
        currentRecordingName = null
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
            val eng = engine ?: run {
                onSipLog("sip_merge_failed reason=engine_unavailable")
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
                current = primarySip,
                callId = primarySip.callId,
                secondaryCallId = secondarySip.callId
            ) ?: primarySip.copy(
                isConference = true,
                conferenceCount = 2,
                canMerge = false
            )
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
            val availableEngines = setOf(EngineSelection.currentKind)
            val rawChoice = settingsRepository.current.sipEngineChoiceRaw
            val hasActiveOrPendingCall =
                _sipActiveCall.value != null ||
                    _sipSecondaryLeg.value != null ||
                    pendingSipOutgoing.isBusy()
            val currentKind = engineKind ?: EngineSelection.currentKind
            val decision = EngineSelection.decideSwitch(
                rawPresent = rawChoice != null,
                raw = rawChoice,
                available = availableEngines,
                absentDefault = EngineSelection.currentKind,
                currentKind = currentKind,
                hasActiveOrPendingCall = hasActiveOrPendingCall,
            )
            if (decision != EngineSelection.EngineSwitchDecision.KEEP_CURRENT) {
                val key = Triple(decision, currentKind, hasActiveOrPendingCall)
                if (key != lastEngineSwitchDecisionKey) {
                    lastEngineSwitchDecisionKey = key
                    onSipLog("engine switch ${decision.name.lowercase(Locale.ROOT)} engine=${EngineSelection.logToken(currentKind)}")
                }
                // Issue #46: this decided switch is the ONLY replacement
                // disposal boundary. Never dispose while a call is live or
                // pending, and only when the switch resolves to an available
                // kind that actually differs from the running instance.
                // disposeEngine silences the old instance for the replacement
                // (identity binding + terminal shutdown) and keeps it when
                // shutdown is refused, so never construct or fall back then.
                val replacement = EngineSelection.resolve(
                    rawPresent = rawChoice != null,
                    raw = rawChoice,
                    available = availableEngines,
                    absentDefault = EngineSelection.currentKind,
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
                return existing
            }
        }
        // Fail-closed provider seam: without an injected factory no engine is
        // constructed and the existing nullable-engine paths keep refusing SIP.
        // Never substitute another engine kind or reroute to a cellular line.
        if (createSipEngine == null) {
            engineInitError = appContext.getString(R.string.route_err_sip_engine)
            onSipLog("Engine unavailable: provider_missing")
            return null
        }
        // Resolve before invoking the factory: an unavailable selection
        // constructs nothing and never falls back to another engine.
        // Available is the single-entry set of today; BARESIP joins only
        // with a real port and factory.
        val availableEngines = setOf(EngineSelection.currentKind)
        val rawChoice = settingsRepository.current.sipEngineChoiceRaw
        val selectedKind = when (val selection = EngineSelection.resolve(
            rawPresent = rawChoice != null,
            raw = rawChoice,
            available = availableEngines,
            absentDefault = EngineSelection.currentKind,
        )) {
            is Selection.Selected -> {
                lastUnavailableSelectionKey = null
                selection.kind
            }
            is Selection.Unavailable -> {
                val key = Triple(rawChoice != null, rawChoice, availableEngines)
                if (key != lastUnavailableSelectionKey) {
                    lastUnavailableSelectionKey = key
                    val unavailableCategory = selection.reason.name
                    onSipLog("Engine unavailable: $unavailableCategory")
                }
                engineInitError = appContext.getString(R.string.route_err_sip_engine)
                return null
            }
        }
        return try {
            // Issue #46 fix D wiring: bind listener to this specific engine instance.
            // The captured var is assigned only after construction returns, so any
            // callback arriving before assignment sees null and is dropped safely.
            // Identity precedent: requestSipEnd (engine === owner).
            // Both fields are set on the main thread immediately after construction,
            // before any subsequent main-thread callback dispatch.
            var createdInstance: SipEngine? = null
            val binding = EngineBinding(this) { val c = createdInstance; c != null && engine === c }
            val instance = createSipEngine(binding)
            createdInstance = instance
            engine = instance
            engineKind = selectedKind
            engineInitError = null
            engineLogToken = EngineSelection.logToken(selectedKind)
            lastEngineSwitchDecisionKey = null
            onSipLog("engine=${engineLogToken}")
            val savedCodecs = settingsRepository.current.audioCodecPreferences
            if (savedCodecs.isNotEmpty()) {
                instance.applyAudioCodecPreferences(savedCodecs)
            }
            instance
        } catch (t: Throwable) {
            val err = "${t.javaClass.simpleName}: ${t.message}"
            engineInitError = err
            onSipLog("Engine init error: ${t.javaClass.simpleName}")
            null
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
        engine?.onAppForeground()
    }

    fun onNetworkAvailable() {
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onNetworkAvailable()
    }

    fun onPushWakeReceived() {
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
     */
    @Synchronized
    fun disposeEngine(category: String): Boolean {
        val old = engine ?: return false
        val token = engineLogToken ?: "unknown"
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
        engineKind = null
        lastEngineSwitchDecisionKey = null
        if (activeCallId != null) {
            clearSipActiveCall(activeCallId)
        } else {
            // No active call: still reset the incoming-UI marker defensively.
            incomingSipUiShownForCallId = null
        }
        // Ensure active call is cleared even if ownership guard prevented clear.
        _sipActiveCall.value = null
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
        val canVideo = withVideo &&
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
                detailBadge = account.transport.label,
                mediaEncryption = account.mediaEncryption,
                isVideoCall = canVideo,
                localVideoEnabled = canVideo,
                canSwitchCamera = eng.canSwitchCamera()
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
        if (!SipCallTransitions.canAttachIncoming(
                current = current,
                callId = callId,
                connectionCallId = conn.sipCallId,
                connectionAccountId = conn.accountId,
                connectionIsIncoming = conn.isIncoming,
                alreadyBound = alreadyBound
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
        val info = _sipActiveCall.value
        if (!SipCallTransitions.shouldShowIncomingUi(info, callId, incomingSipUiShownForCallId)) return
        incomingSipUiShownForCallId = callId
        SipForegroundService.showIncomingCallNotification(appContext, info!!)
        launchInCallActivity()
    }

    // ---------------------------------------------------------------- SIP Call Control

    fun answerSipCall(callId: String, withVideo: Boolean = false) {
        val isSecondary = _sipSecondaryLeg.value?.callId == callId
        val info = (if (isSecondary) _sipSecondaryLeg.value else _sipActiveCall.value) ?: return
        val canVideo = withVideo &&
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
    }

    fun toggleSipVideo() {
        val info = _sipActiveCall.value ?: return
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.toggleVideo(info, hasPermission) ?: return
        engine?.setVideoEnabled(info.callId, result.nextEnabled)
        _sipActiveCall.value = result.info
        if (result.shouldUpgradeToSpeaker) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        SipForegroundService.showOngoingCallNotification(appContext, result.info)
    }

    fun respondToRemoteVideoUpgrade(accept: Boolean) {
        val info = _sipActiveCall.value ?: return
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.respondToVideoUpgrade(info, accept, hasPermission) ?: return
        engine?.respondToRemoteVideoUpgrade(info.callId, result.canAccept)
        _sipActiveCall.value = result.info
        if (result.shouldUpgradeToSpeaker) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        SipForegroundService.showOngoingCallNotification(appContext, result.info)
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
        val updated = SipCallTransitions.toggleMute(info) ?: return
        engine?.setMute(updated.isMuted)
        _sipActiveCall.value = updated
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
            delay(PendingHoldRequests.CONFIRM_TIMEOUT_MS)
            val expiry = pendingHolds.expireIfTimedOut(
                callId,
                token,
                SystemClock.elapsedRealtime()
            ) ?: return@launch
            resolveHoldExpiry(expiry)
        }
    }

    /**
     * Resolves an expired pending hold request. A null [HoldExpiry.lastIssued]
     * means the engine refused every operation and never moved, so the
     * pre-request baseline is still the truth. Otherwise an operation was
     * accepted but never confirmed: the call becomes UNCERTAIN and Telecom
     * follows the last accepted direction, never the baseline.
     */
    private fun resolveHoldExpiry(expiry: HoldExpiry) {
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
                updateSipCallById(callKey) { current ->
                    SipCallTransitions.confirmedLocalHold(current, callKey, signal.hold)
                }
                val connection = sipConnections[callKey]
                if (signal.hold) connection?.setOnHold() else connection?.setActive()
                if (signal.late) onSipLog("SIP hold/resume confirmed after expiry")
            }
            HoldSignalResult.Dropped -> Unit
        }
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
        // Restrict transmission to the intended active SIP call (primary or secondary leg).
        val isKnownActiveCall = (_sipActiveCall.value?.callId == callId) ||
            (_sipSecondaryLeg.value?.callId == callId)
        if (!isKnownActiveCall) {
            onSipLog("DTMF refused: unknown call")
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
        engine?.setAudioRoute(info.callId, current)
        val engRoutes = engine?.availableRoutes().orEmpty()
        val fresh = _sipActiveCall.value
        if (fresh?.callId == info.callId) {
            SipCallTransitions.audioRouteUpdated(fresh, current, available + engRoutes)?.let {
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
        hasDisplayName: Boolean
    ) {
        if (callKey.isBlank()) {
            engine?.decline(callKey)
            return
        }
        // #59 fix-4: incoming second call stays busy-declined (byte-identical behavior).
        if (SipCallGuards.isBusyForIncoming(sipActiveExists = _sipActiveCall.value != null || _sipSecondaryLeg.value != null)) {
            engine?.decline(callKey, busy = true)
            return
        }
        val account = sipAccountRepository.getAccount(accountId)
        if (!SipCallGuards.canAcceptIncoming(accountId, account?.enabled ?: false)) {
            engine?.decline(callKey)
            onSipLog("Incoming SIP rejected: account not usable")
            return
        }
        val callInfo = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
            lineLabel = account?.effectiveLabel ?: "SIP",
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
            detailBadge = account?.transport?.label ?: "SIP",
            mediaEncryption = account?.mediaEncryption ?: SipMediaEncryption.NONE,
            isVideoCall = hasVideoOffer,
            incomingVideoOffer = hasVideoOffer,
            canSwitchCamera = engine?.canSwitchCamera() ?: false
        )
        _sipActiveCall.value = callInfo
        SipForegroundService.start(appContext)
        glyphManager.startIncomingRing(settingsRepository.isNothingGlyphEnabled())

        showSipIncomingCallUi(callKey)
        val reported = sipTelecomHelper.reportIncomingSipCall(callKey, number, accountId, callInfo.remoteName)
        onSipLog("Incoming SIP (video=$hasVideoOffer, telecom=$reported)")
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
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes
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
        val cause = sipEnds.ended(callKey) ?: DisconnectCause.REMOTE
        sipConnections.remove(callKey)?.markDisconnected(cause)
        val secondaryInfo = _sipSecondaryLeg.value
        if (secondaryInfo?.callId == callKey) {
            // #59 fix-4: secondary leg ended; clear only leg2, never touch primary.
            val nowMs = System.currentTimeMillis()
            val ended = SipCallTransitions.classifyEnded(secondaryInfo, nowMs)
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
                durationSec = ended.durationSec
            )
            clearSipActiveCall(callKey)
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
        val ended = SipCallTransitions.classifyEnded(info, nowMs)

        if (ended.isMissed) {
            SipForegroundService.showMissedCallNotification(
                appContext,
                info.lineLabel,
                info.remoteName.ifBlank { info.remoteNumber }
            )
        }

        val accountId = (info.lineId as? CallLineId.Sip)?.accountId.orEmpty()
        callLogRepository.addSipCallRecord(
            remoteNumber = info.remoteNumber,
            remoteName = info.remoteName,
            accountId = accountId,
            accountLabel = info.lineLabel,
            direction = ended.direction,
            timestampMs = nowMs,
            durationSec = ended.durationSec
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

    override fun onAudioDevicesChanged() {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.audioDevicesUpdated(
            current = info,
            audioRoute = engine?.currentRoute(info.callId) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes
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
        val updated = SipCallTransitions.audioRouteReported(
            _sipActiveCall.value, callKey, requested, playback, capture
        ) ?: return
        _sipActiveCall.value = updated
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
            remoteAddress = canonicalRemote,
            remoteDisplayName = fromName,
            body = body,
            transport = VoipMessageTransport.SIP_SIMPLE,
            externalId = messageId
        ) ?: return

        if (activeMessageThreadKey == saved.threadKey) {
            voipMessageRepository.markThreadRead(saved.threadKey)
        } else {
            val lineLabel = account?.effectiveLabel ?: "SIP"
            SipForegroundService.showIncomingMessageNotification(
                context = appContext,
                lineLabel = lineLabel,
                senderName = saved.remoteDisplayName,
                body = saved.body,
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
        holdable = info.canHold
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
        }
        SipForegroundService.clearCallNotification(appContext)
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
    }
}
