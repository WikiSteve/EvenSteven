package org.evensteven.phone.telecom

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.evensteven.phone.R
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallerPresentationDecision
import org.evensteven.phone.model.labelRes
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.service.IncomingPresentation
import org.evensteven.phone.service.canUseFullScreenIntentCompat
import org.evensteven.phone.service.fsiLaunchSuppressionReason
import org.evensteven.phone.service.incomingPresentation
import org.evensteven.phone.service.shouldLaunchDirectActivity
import org.evensteven.phone.service.CustomRingbackManager
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.ui.incall.InCallActivity
import java.util.UUID


/**
 * Manages cellular (GSM / VoLTE / VoWiFi / CDMA) calls received from Android's InCallService.
 * Strictly ignores EvenSteven's own self-managed SIP calls.
 */
class CellularCallManager(
    private val context: Context,
    private val simRepository: SimRepository,
    private val settingsRepository: SettingsRepository,
    private val glyphManager: NothingGlyphManager,
    private val onCallLogDirty: () -> Unit,
    private val onCellularIncomingWhileSipActive: () -> Unit,
    // Issue #59 fix 2: a refused cellular merge (no conferenceable leg,
    // no merge capability, or a Telecom call throwing) is silent today;
    // this callback lets the coordinator log that refusal category-only.
    // Defaulted so existing constructions keep compiling unchanged.
    private val onMergeRefused: () -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dtmf = CellularDtmf<Call>(
        play = { call, digit -> call.playDtmfTone(digit) },
        stop = { call -> call.stopDtmfTone() },
        schedule = { task, delay -> mainHandler.postDelayed(task, delay) },
    )
    private val lookupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val binding = InCallBinding<InCallService>(::clearServiceState)
    val inCallService: InCallService? get() = binding.current

    private val calls = mutableListOf<Call>()
    private val callIds = HashMap<Call, String>()
    private val callbacks = HashMap<Call, Call.Callback>()
    private val contacts = CallContacts<Call, ResolvedContact>()
    // Generation guard for async contact lookups: confined to the same
    // Telecom-callback/main-handler thread as the rest of this manager state.
    private val lookupGuard = CallerIdentityLookupGuard()

    // Issue #30: a contacts change only invalidates the per-call cache and
    // re-runs refreshState(), i.e. the existing display paths (snapshot and
    // notification). It adds no new identity exposure; presentation gating
    // stays with issue #29. No logging on this path.
    private var contactsObserverRegistered = false
    private val contactsRefreshTask = Runnable {
        if (calls.isEmpty()) return@Runnable
        // Issue #30: stale in-flight lookups must not repopulate the cache
        // after a contact edit/delete cleared it (a call not rebuilt by the
        // refresh below could otherwise land a pre-edit result).
        lookupGuard.invalidateAll()
        contacts.invalidateAll()
        refreshState()
    }
    private val contactsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (calls.isEmpty()) return
            // Coalesce sync bursts. 180 ms mirrors the handler-delay precedent
            // wired in this file: CellularDtmf's 180 ms stop scheduled via
            // mainHandler.postDelayed (CellularDtmf.kt:20, scheduled at :76).
            mainHandler.removeCallbacks(contactsRefreshTask)
            mainHandler.postDelayed(contactsRefreshTask, CONTACTS_CHANGE_COALESCE_MS)
        }
    }

    // Display snapshot only: these values are seeded locally and are NOT
    // framework truth until the first onAudioStateChanged callback arrives.
    // Telecom's CallAudioState stays authoritative; resetAudioState() restores
    // the same defaults for the next call.
    private var currentAudioRoute: AudioRoute = AudioRoute.EARPIECE
    private var availableAudioRoutes: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
    private var isMuted: Boolean = false

    // Per-call assert-repair bookkeeping (mirrors the per-call callIds /
    // callbacks maps): each call gets at most one framework audio repair
    // sequence, reset when the call is added or released. A clean callback
    // that needs no repair does not consume the assert, so a later transient
    // mute on the same call can still be repaired once.
    private val audioAssertedCalls = HashSet<Call>()
    // Session-wide user-mute intent (#177 residual): Telecom mute and
    // CallAudioState are service-wide, not per-Call, so any user mute toggle
    // (on or off) latches intent for the whole audio session. It is cleared
    // when the last call is released, a new session starts, or the service
    // is destroyed — never by unmuting and never keyed to whichever Call
    // happens to be primary. Prevents a future repair path from clearing an
    // intentional user mute (observation-only today; see logAudioAssertCandidate).
    private var userMuteToggledInSession = false
    private var lastLoggedAudioState: LoggedAudioState? = null
    private var droppedBindingCallbacks = 0

    private val _snapshot = MutableStateFlow(CellularCallsSnapshot())
    val snapshot: StateFlow<CellularCallsSnapshot> = _snapshot.asStateFlow()

    /**
     * #606: monotonic connect stamp per Telecom call, taken once when the call
     * connects. Every rebuild (Telecom state/details, audio, contacts, mute)
     * reuses the stored stamp so the in-call timer never resets and stays
     * wall-jump immune; the entry dies with the call (release / teardown).
     */
    private val connectedElapsedStamps = HashMap<Call, Long>()

    /**
     * 3-layer isolation guard: ensures self-managed SIP calls can NEVER be double-handled
     * as cellular calls by EvenStevenInCallService.
     */
    fun shouldIgnoreCall(call: Call): Boolean {
        val details = call.details ?: return false
        if (details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)) return true
        val handle = details.accountHandle
        if (handle != null && handle.componentName.packageName == context.packageName) return true
        if (handle?.id == SipTelecomHelper.ACCOUNT_ID) return true
        return false
    }

    fun onCallAdded(service: InCallService, call: Call) {
        val staleBinding = !binding.owns(service)
        if (staleBinding || shouldIgnoreCall(call)) {
            droppedBindingCallbacks++
            Log.w(
                TAG,
                "onCallAdded dropped: ${if (staleBinding) "stale-binding" else "filtered-call"} " +
                    "(dropped=$droppedBindingCallbacks)"
            )
            return
        }
        ensureNotificationChannels()

        if (calls.contains(call)) return
        if (calls.isEmpty()) userMuteToggledInSession = false
        val callId = "cell_${UUID.randomUUID()}"
        calls.add(call)
        callIds[call] = callId
        audioAssertedCalls.remove(call)
        registerContactsObserver()

        val callback = object : Call.Callback() {
            private fun refreshIfCurrent() {
                if (binding.owns(service) && callbacks[call] === this) refreshState()
            }

            override fun onStateChanged(c: Call, state: Int) {
                refreshIfCurrent()
            }

            override fun onDetailsChanged(c: Call, details: Call.Details) {
                // Issue #30: a late-arriving or changed number arrives here.
                // Refresh the snapshot and start a lookup only when the
                // presentation gate allows identity (no new provider access).
                if (binding.owns(service) && callbacks[call] === this) {
                    refreshState()
                    maybeStartIdentityLookup(call)
                }
            }

            override fun onChildrenChanged(c: Call, children: MutableList<Call>) {
                refreshIfCurrent()
            }

            override fun onParentChanged(c: Call, parent: Call?) {
                refreshIfCurrent()
            }

            override fun onConferenceableCallsChanged(c: Call, conferenceableCalls: MutableList<Call>) {
                refreshIfCurrent()
            }
        }
        callbacks[call] = callback
        call.registerCallback(callback)

        val isIncoming = call.stateCompat() == Call.STATE_RINGING
        if (isIncoming) {
            onCellularIncomingWhileSipActive()
            glyphManager.startIncomingRing(settingsRepository.isNothingGlyphEnabled())
        }

        refreshState()
        // Issue #30: start the initial lookup (onCallAdded was the only
        // trigger before; onDetailsChanged now covers late numbers too).
        maybeStartIdentityLookup(call)
        launchInCallScreenIfNeeded(isIncoming)
    }

    fun onCallRemoved(service: InCallService, call: Call) {
        if (!binding.owns(service) || call !in calls) return
        refreshState(removed = call)
    }

    /**
     * Single release path for a tracked call: unregister its callback and drop
     * its id and entry. Returns false for calls we never tracked (e.g. filtered
     * self-managed SIP), so their removal callbacks stay ignored.
     */
    private fun releaseCall(call: Call): Boolean {
        val callback = callbacks.remove(call) ?: return false
        val callKey = callIds[call]
        dtmf.disconnected(call)
        runCatching { call.unregisterCallback(callback) }
        calls.remove(call)
        if (calls.isEmpty()) userMuteToggledInSession = false
        callIds.remove(call)
        connectedElapsedStamps.remove(call)
        audioAssertedCalls.remove(call)
        // Issue #30: invalidate so any in-flight lookup for this call is stale.
        if (callKey != null) lookupGuard.invalidate(callKey)
        // Issue #29/#30: drop the cached contact with the call itself, so a
        // released call can never serve its identity/photo again.
        contacts.forget(call)
        return true
    }

    fun onCallRemoved(call: Call) {
        // Strictly ignore removal callbacks for calls we filtered out (e.g. self-managed SIP)
        if (!releaseCall(call)) return

        if (calls.isEmpty()) {
            isMuted = false
            CustomRingbackManager.stop()
            glyphManager.stop()
            cancelCellularNotification()
        }

        refreshState()
        onCallLogDirty()
    }

    @Suppress("DEPRECATION")
    fun onAudioStateChanged(service: InCallService, audioState: CallAudioState) {
        if (!binding.owns(service)) {
            droppedBindingCallbacks++
            Log.w(TAG, "onAudioStateChanged dropped: stale-binding (dropped=$droppedBindingCallbacks)")
            return
        }
        // #599 cellular parity: a Telecom-originated mute flip (headset/car
        // button) is a user toggle for the session latch, same as the UI
        // toggle in toggleMute(). Route-only callbacks don't flip, and
        // echoes of our own setMuted match the value toggleMute already set.
        if (audioState.isMuted != isMuted) userMuteToggledInSession = true
        isMuted = audioState.isMuted
        currentAudioRoute = mapRoute(audioState.route)
        availableAudioRoutes = supportedRoutes(audioState.supportedRouteMask)
            .ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
        logAudioStateTransition(audioState)
        logAudioAssertCandidate(audioState)
        refreshState()
    }

    /**
     * Restores the local display snapshot only. These defaults are not framework
     * truth: Telecom's CallAudioState remains authoritative and the next
     * onAudioStateChanged callback overwrites them.
     */
    private fun resetAudioState() {
        isMuted = false
        currentAudioRoute = AudioRoute.EARPIECE
        availableAudioRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
    }

    private fun registerContactsObserver() {
        if (contactsObserverRegistered) return
        val registered = runCatching {
            context.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                contactsObserver
            )
        }.isSuccess
        if (registered) contactsObserverRegistered = true
    }

    private fun unregisterContactsObserver() {
        if (!contactsObserverRegistered) return
        contactsObserverRegistered = false
        mainHandler.removeCallbacks(contactsRefreshTask)
        runCatching { context.contentResolver.unregisterContentObserver(contactsObserver) }
    }

    fun onServiceDestroyed() {
        dtmf.finish()
        resetAudioState()
        audioAssertedCalls.clear()
        userMuteToggledInSession = false
        lastLoggedAudioState = null
        droppedBindingCallbacks = 0
        unregisterContactsObserver()
        // Issue #30: invalidate in-flight lookups on teardown.
        lookupGuard.invalidateAll()
        contacts.clear()
        if (callbacks.isEmpty() && calls.isEmpty()) return

        val registered = callbacks.toMap()
        callbacks.clear()
        registered.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
        }
        calls.clear()
        callIds.clear()
        connectedElapsedStamps.clear()
        CustomRingbackManager.stop()
        glyphManager.stop()
        cancelCellularNotification()
        _snapshot.value = CellularCallsSnapshot()
    }

    private fun clearServiceState() = onServiceDestroyed()

    // ---------------------------------------------------------------- Actions

    fun answer(callId: String? = null) = dispatch(callId, CellularAction.ANSWER)

    fun decline(callId: String? = null) = dispatch(callId, CellularAction.DECLINE)

    fun hangup(callId: String? = null) = dispatch(callId, CellularAction.HANGUP)

    private fun dispatch(callId: String?, action: CellularAction) = dispatchCellularAction(
        topLevelCalls(), callId, action, ::primaryCallObject, callIds::get,
        phaseOf = { mapPhase(it.stateCompat()) },
        stopGlyph = { glyphManager.stop() },
        stopRingback = { CustomRingbackManager.stop() },
    ) { target, operation ->
        when (operation) {
            CellularAction.ANSWER -> target.answer(VideoProfile.STATE_AUDIO_ONLY)
            CellularAction.DECLINE -> target.reject(false, null)
            CellularAction.HANGUP -> target.disconnect()
        }
    }

    fun toggleMute() {
        val next = !isMuted
        // Issue #29/#30: not optimistic. The displayed state (and the #177
        // session latch) move only when Telecom accepts the request; a
        // refused/unbound call keeps the last confirmed state, corrected
        // by the next CallAudioState callback. Failures are logged, never
        // swallowed into a false "muted" display.
        val result = runCatching {
            inCallService?.setMuted(next)
                ?: throw IllegalStateException("setMuted with no InCallService bound")
        }
        if (result.isSuccess) {
            isMuted = next
            // Latch any user toggle for the session (#177 residual D1/D2):
            // never cleared by unmuting, never dependent on the current
            // primary Call.
            userMuteToggledInSession = true
        } else {
            Log.w(TAG, "toggleMute refused: ${result.exceptionOrNull()?.message}")
        }
        refreshState()
    }

    fun toggleHold() {
        val target = primaryCallObject() ?: return
        // Issue #29/#30: capability is enforced here, not only by the UI
        // tile gate — a stale or direct caller can never hold a call whose
        // details do not offer hold. Refusals are logged, never swallowed.
        val canHold = target.details.can(Call.Details.CAPABILITY_HOLD) ||
            target.details.can(Call.Details.CAPABILITY_SUPPORT_HOLD)
        if (!canHold) {
            Log.w(TAG, "toggleHold refused: call does not offer hold capability")
            return
        }
        val result = runCatching {
            if (target.stateCompat() == Call.STATE_HOLDING) {
                target.unhold()
            } else {
                target.hold()
            }
        }
        if (result.isFailure) {
            Log.w(TAG, "toggleHold refused: ${result.exceptionOrNull()?.message}")
        }
    }

    fun swapCalls() {
        val topLevel = topLevelCalls()
        if (topLevel.size < 2) return
        val held = topLevel.firstOrNull { it.stateCompat() == Call.STATE_HOLDING }
        runCatching { held?.unhold() }
    }

    fun mergeConference() {
        val primary = primaryCallObject() ?: return
        var attempted = false
        val result = runCatching {
            val conf = primary.conferenceableCalls
            if (conf.isNotEmpty()) {
                attempted = true
                primary.conference(conf.first())
            } else if (primary.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) {
                attempted = true
                primary.mergeConference()
            }
        }
        if (result.isFailure || !attempted) onMergeRefused()
    }

    @Suppress("DEPRECATION")
    fun selectAudioRoute(route: AudioRoute) {
        val telecomRoute = when (route) {
            AudioRoute.EARPIECE -> CallAudioState.ROUTE_EARPIECE
            AudioRoute.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            AudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            AudioRoute.WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
        }
        val result = runCatching { inCallService?.setAudioRoute(telecomRoute) }
        if (result.isFailure) {
            Log.w(TAG, "selectAudioRoute refused: ${result.exceptionOrNull()?.message}")
        }
    }

    fun sendDtmf(callId: String, digit: Char) {
        val target = primaryCallObject()
        if (target == null) {
            Log.w(TAG, "sendDtmf refused: no primary cellular call")
            return
        }
        // Issue #29/#30: refusals are logged with their reason instead of
        // silently dropping the digit (the UI gates on ACTIVE/callId, so
        // this is defence in depth, and the log proves it when it fires).
        if (callIds[target] != callId) {
            Log.w(TAG, "sendDtmf refused: callId mismatch")
            return
        }
        if (target.stateCompat() != Call.STATE_ACTIVE) {
            Log.w(TAG, "sendDtmf refused: call not active (state=${target.stateCompat()})")
            return
        }
        dtmf.send(target, digit)
    }

    // ---------------------------------------------------------------- Internal State

    private fun refreshState(removed: Call? = null) {
        // Telecom may report DISCONNECTED before onCallRemoved or skip that state.
        // Release callback and id first, or a later onCallRemoved would return
        // early and leak them (issue #66).
        val retired = calls.filter { it === removed || it.stateCompat() == Call.STATE_DISCONNECTED }
        for (call in retired) {
            contacts.forget(call)
            releaseCall(call)
        }
        if (retired.isNotEmpty() && calls.isEmpty()) resetAudioState()

        val topLevel = topLevelCalls()
        val primary = selectPrimaryCall(topLevel)
        val secondary = topLevel.firstOrNull { it !== primary }
        // A conference child can change identity while it has no displayed row.
        calls.forEach { if (it !== primary && it !== secondary) contacts.forget(it) }

        syncRingbackAndGlyph(primary)

        val primaryInfo = primary?.let { buildUnifiedInfo(it) }
        val secondaryInfo = secondary?.let { buildSecondaryInfo(it) }

        _snapshot.value = CellularCallsSnapshot(primary = primaryInfo, secondary = secondaryInfo)

        if (primaryInfo != null) {
            postCellularNotification(primaryInfo)
        } else {
            cancelCellularNotification()
        }
        if (retired.isNotEmpty()) onCallLogDirty()
    }

    private fun syncRingbackAndGlyph(primary: Call?) {
        val state = primary?.stateCompat()
        if (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING) {
            CustomRingbackManager.startIfEnabled(context, settingsRepository)
        } else {
            CustomRingbackManager.stop()
        }

        if (state == Call.STATE_ACTIVE) {
            glyphManager.onCallConnected(settingsRepository.isNothingGlyphEnabled())
        } else if (state != Call.STATE_RINGING) {
            glyphManager.stop()
        }
    }

    private fun topLevelCalls(): List<Call> = calls.filter { it.parent == null }

    private fun selectPrimaryCall(topLevel: List<Call>): Call? {
        if (topLevel.isEmpty()) return null
        if (topLevel.size == 1) return topLevel.first()
        // Priority: incoming ringing -> dialing/connecting -> active -> holding -> first
        return topLevel.firstOrNull { it.stateCompat() == Call.STATE_RINGING }
            ?: topLevel.firstOrNull {
                val s = it.stateCompat()
                s == Call.STATE_DIALING || s == Call.STATE_CONNECTING
            }
            ?: topLevel.firstOrNull { it.stateCompat() == Call.STATE_ACTIVE }
            ?: topLevel.firstOrNull { it.stateCompat() == Call.STATE_HOLDING }
            ?: topLevel.first()
    }

    private fun primaryCallObject(): Call? = selectPrimaryCall(topLevelCalls())

    private fun buildUnifiedInfo(call: Call): UnifiedCallInfo {
        val id = callIds[call] ?: "cell_unknown"
        val details = call.details
        val state = call.stateCompat()
        val isConf = details.hasProperty(Call.Details.PROPERTY_CONFERENCE)
        // Presentation gate (issue #29 D1): decide before any contact lookup.
        // No lookup runs without allowLookup, and any cached contact is
        // forgotten so an allowed->restricted transition cannot reuse it.
        // Gated inputs feed snapshot composition (#37 A1 / #25 A): the
        // composer re-enforces the gate and, when no shown identity value
        // remains, falls back to history_unknown instead of sim_badge.
        val presentation = presentationDecision(details)
        val number = if (presentation.showNumber) extractNumber(call) else ""
        val cached = if (presentation.allowLookup) {
            contactFor(call, number)
        } else {
            // Issue #29/#30: a no-lookup build forgets the cached contact
            // AND invalidates any in-flight generation for this call.
            lookupGuard.invalidate(id)
            contacts.forget(call)
            null
        }
        val callerDisplayName = if (presentation.showName) {
            details.callerDisplayName?.trim().orEmpty()
        } else {
            ""
        }
        val composed = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = number,
            contactName = if (presentation.showName) cached?.name else null,
            callerDisplayName = callerDisplayName,
            conferenceLabel = if (isConf) {
                context.resources.getQuantityString(R.plurals.conference_call, call.children.size.coerceAtLeast(2), call.children.size.coerceAtLeast(2))
            } else {
                null
            },
            simBadgeFallback = context.getString(R.string.sim_badge),
            historyUnknownFallback = noIdentityLabel(details),
            contactPhotoUri = cached?.photoUri,
        )

        val handle = details.accountHandle
        val lineId = handle?.let {
            CallLineId.Sim(
                packageName = it.componentName.packageName,
                componentClassName = it.componentName.className,
                handleId = it.id,
                userId = userIdFromHandleString(it.userHandle.toString())
            )
        }
        val simLabel = simRepository.resolveLabelForHandle(handle)
        val isHd = details.hasProperty(Call.Details.PROPERTY_HIGH_DEF_AUDIO)
        val isWifi = details.hasProperty(Call.Details.PROPERTY_WIFI)
        val badge = when {
            isWifi && isHd -> "VoWiFi HD"
            isWifi -> "VoWiFi"
            isHd -> "HD"
            else -> ""
        }

        val phase = mapPhase(state)
        val canHold = details.can(Call.Details.CAPABILITY_HOLD) ||
            details.can(Call.Details.CAPABILITY_SUPPORT_HOLD)
        val canMerge = call.conferenceableCalls.isNotEmpty() ||
            details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)

        return UnifiedCallInfo(
            callId = id,
            transportType = CallTransportType.CELLULAR,
            lineId = lineId,
            lineLabel = simLabel,
            remoteNumber = composed.remoteNumber,
            remoteName = composed.displayName,
            nameSource = composed.nameSource,
            // Photo is gated with the name (audit §8.3 assumption): the
            // composer keeps it only when the name may show and a lookup
            // was allowed to run; manager pre-gating above stays intact.
            contactPhotoUri = composed.contactPhotoUri,
            isIncoming = state == Call.STATE_RINGING ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    details.callDirection == Call.Details.DIRECTION_INCOMING),
            phase = phase,
            connectedAtMs = details.connectTimeMillis,
            connectedElapsedMs = connectedElapsedStampFor(call),
            isMuted = isMuted,
            localHold = if (state == Call.STATE_HOLDING) LocalHoldState.HELD else LocalHoldState.IDLE,
            engineCanHold = canHold,
            canMerge = canMerge,
            isConference = isConf,
            conferenceCount = call.children.size,
            audioRoute = currentAudioRoute,
            availableRoutes = availableAudioRoutes,
            detailBadge = badge,
            callerNameAllowsName = presentation.showName
        )
    }

    /**
     * #606 stamp-once: the monotonic connect stamp for [call]. Before connect
     * (ringing/dialing, connectTimeMillis == 0) there is no stamp, so a
     * ringing-time value can never lock in. Once connected the first build
     * mints the stamp and every rebuild carries it unchanged; a service rebind
     * after process death re-derives it from the surviving wall stamp so the
     * timer does not restart at ~0.
     */
    private fun connectedElapsedStampFor(call: Call): Long {
        val connectAtMs = call.details.connectTimeMillis
        if (connectAtMs <= 0L) return 0L
        val existing = connectedElapsedStamps[call]
        if (existing != null) return existing
        val wallSinceConnect = (System.currentTimeMillis() - connectAtMs).coerceAtLeast(0L)
        val stamp = SystemClock.elapsedRealtime() - wallSinceConnect
        connectedElapsedStamps[call] = stamp
        return stamp
    }

    private fun buildSecondaryInfo(call: Call): SecondaryCallInfo {
        val id = callIds[call] ?: "cell_secondary"
        // Same presentation gate as the primary info (issue #29 D1/D3):
        // decided before any contact lookup; cached contact forgotten when
        // lookup is not allowed.
        val presentation = presentationDecision(call.details)
        val number = if (presentation.showNumber) extractNumber(call) else ""
        val cached = if (presentation.allowLookup) {
            contactFor(call, number)
        } else {
            // Issue #29/#30: same as the primary build — forget the cached
            // contact and invalidate any in-flight generation for this call.
            lookupGuard.invalidate(id)
            contacts.forget(call)
            null
        }
        val isConf = call.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)
        val callerDisplayName = if (presentation.showName) {
            call.details.callerDisplayName.orEmpty()
        } else {
            ""
        }
        val composed = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = number,
            contactName = if (presentation.showName) cached?.name else null,
            callerDisplayName = callerDisplayName,
            conferenceLabel = if (isConf) {
                context.resources.getQuantityString(R.plurals.conference_call, call.children.size.coerceAtLeast(2), call.children.size.coerceAtLeast(2))
            } else {
                null
            },
            simBadgeFallback = context.getString(R.string.sim_badge),
            historyUnknownFallback = noIdentityLabel(call.details),
            contactPhotoUri = cached?.photoUri,
        )
        return SecondaryCallInfo(
            callId = id,
            transportType = CallTransportType.CELLULAR,
            remoteName = composed.displayName,
            nameSource = composed.nameSource,
            remoteNumber = composed.remoteNumber,
            phase = mapPhase(call.stateCompat()),
            lineLabel = simRepository.resolveLabelForHandle(call.details.accountHandle),
            callerNameAllowsName = presentation.showName
        )
    }

    private fun extractNumber(call: Call): String {
        val uri = call.details?.handle ?: return ""
        return Uri.decode(uri.schemeSpecificPart.orEmpty())
    }

    /**
     * Single presentation-decision site (issue #29/#30): every identity
     * build and lookup start/gate re-derives the decision from the call's
     * current Telecom details through [mapTelecomPresentation] here, so no
     * site can drift onto a stale or partial mapping.
     */
    private fun presentationDecision(details: Call.Details): CallerPresentationDecision =
        presentationDecision(details.handlePresentation, details.callerDisplayNamePresentation)

    /**
     * Localized no-identity label for this call's presentations (issue
     * #29 AC2): the number presentation's own label (private/payphone/
     * unavailable) when it hides identity, else the name presentation's,
     * else the generic unknown label. Distinct from the plain
     * history_unknown collapse the snapshot composer used before #483's
     * localized strings existed; the notification title flows from the
     * composed name, so it inherits the same label.
     */
    private fun noIdentityLabel(details: Call.Details): String {
        val res = mapTelecomPresentation(details.handlePresentation).labelRes
            ?: mapTelecomPresentation(details.callerDisplayNamePresentation).labelRes
        return res?.let { context.getString(it) }
            ?: context.getString(R.string.history_unknown)
    }

    private fun canReadContacts() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Starts a lookup through the existing CallContacts/lookupContact path when
     * the presentation gate allows identity and a number is present. Reuses the
     * existing provider lookup entry point only; no new provider access.
     */
    private fun maybeStartIdentityLookup(call: Call) {
        val callKey = callIds[call] ?: return
        val presentation = presentationDecision(call.details)
        if (!presentation.allowLookup) {
            // Permission/presentation loss or restriction: forget cached
            // identity and invalidate any in-flight lookup for this call.
            lookupGuard.invalidate(callKey)
            contacts.forget(call)
            return
        }
        val number = extractNumber(call)
        if (number.isBlank()) {
            lookupGuard.invalidate(callKey)
            contacts.forget(call)
            return
        }
        contactFor(call, number)
    }

    private fun contactFor(call: Call, number: String): ResolvedContact? {
        val callKey = callIds[call]
        if (!canReadContacts()) {
            // Permission loss: discard in-flight results and cached numbers.
            lookupGuard.invalidateAll()
            contacts.clear()
            return null
        }
        return contacts.resolve(call, number) { complete ->
            // Capture the generation token at lookup start (main/callback thread).
            val token = if (callKey != null) lookupGuard.begin(callKey, number) else -1L
            lookupScope.launch {
                // Null completes the request as authoritative not-found; the
                // display merge then falls back to CNAP/number, and the
                // contacts observer invalidates the cache for recovery.
                val resolved = lookupContact(number)
                mainHandler.post {
                    // Single grep-auditable apply gate: only apply when the
                    // token is still current, permission still granted, the
                    // presentation policy still allows a lookup, and the call
                    // still carries the same number. The lookup allowance is
                    // re-decided from the call's current details BEFORE the
                    // number comparison, so a completion landing after an
                    // allowed->restricted transition is discarded even for
                    // the same number. This discards stale results after
                    // number replacement, restriction, disconnect/end,
                    // permission loss, or service teardown.
                    val allowsLookup = presentationDecision(call.details).allowLookup
                    val currentNumber = extractNumber(call)
                    if (callKey != null &&
                        shouldApplyLookupResult(
                            isCurrent = lookupGuard.isCurrent(callKey, number, token),
                            hasPermission = canReadContacts(),
                            allowsLookup = allowsLookup,
                            currentNumber = currentNumber,
                            queriedNumber = number,
                        ) &&
                        complete(resolved)
                    ) {
                        refreshState()
                    }
                }
            }
        }
    }

    private fun lookupContact(phoneNumber: String): ResolvedContact? {
        if (!canReadContacts()) return null
        return runCatching {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                lookupUri,
                arrayOf(
                    ContactsContract.PhoneLookup.DISPLAY_NAME,
                    ContactsContract.PhoneLookup.PHOTO_URI
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0).orEmpty()
                    val photo = cursor.getString(1)
                    if (name.isNotBlank() || photo != null) {
                        ResolvedContact(name = name, photoUri = photo)
                    } else null
                } else null
            }
        }.getOrNull()
    }

    private fun launchInCallScreenIfNeeded(isIncoming: Boolean) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isScreenOff = pm?.isInteractive == false
        val isLocked = km?.isDeviceLocked == true
        val canFsi = canUseFullScreenIntentCompat(context)

        // The predicate governs the incoming (FSI-equivalent) presentation
        // only. Non-incoming calls keep launching as before: this is the
        // sole path to the in-call UI for outgoing/active added calls.
        val shouldLaunch = !isIncoming ||
            shouldLaunchDirectActivity(isIncoming, canFsi, isLocked, isScreenOff)
        if (!shouldLaunch) {
            Log.i(
                TAG,
                "fgs_launch_suppressed reason=${fsiLaunchSuppressionReason(isLocked, isScreenOff)} canFsi=$canFsi"
            )
            return
        }
        runCatching {
            context.startActivity(
                Intent(context, InCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        }
    }

    private fun ensureNotificationChannels() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CELL_INCOMING,
                context.getString(R.string.channel_incoming_calls),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // Android Telecom plays the system SIM ringtone; silence channel sound to avoid double ring
                setSound(null, null)
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CELL_ONGOING,
                context.getString(R.string.channel_ongoing_calls),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun postCellularNotification(info: UnifiedCallInfo) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val canFsi = canUseFullScreenIntentCompat(context)
        val isKeyguardLocked =
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        val presentation = incomingPresentation(canFsi, isKeyguardLocked)

        val openIntent = PendingIntent.getActivity(
            context,
            20,
            Intent(context, InCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isIncoming = info.phase == CallPhase.INCOMING
        val channelId = if (isIncoming) CHANNEL_CELL_INCOMING else CHANNEL_CELL_ONGOING

        val declineOrHangupIntent = PendingIntent.getBroadcast(
            context,
            21,
            Intent(context, CallActionReceiver::class.java).apply {
                action = if (isIncoming) CallActionReceiver.ACTION_DECLINE else CallActionReceiver.ACTION_HANGUP
                data = Uri.parse(cellularActionUri(info.callId))
                putExtra(CallActionReceiver.EXTRA_CALL_ID, info.callId)
                putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.CELLULAR.name)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val answerIntent = PendingIntent.getActivity(
            context,
            22,
            Intent(context, InCallActivity::class.java).apply {
                action = CallActionReceiver.ACTION_ANSWER
                data = Uri.parse(cellularActionUri(info.callId))
                putExtra(CallActionReceiver.EXTRA_CALL_ID, info.callId)
                putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.CELLULAR.name)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Issue #29/#30: one pure title/body seam for both builders, over
        // the already-gated snapshot values. No shown number -> no
        // bullet/number in the body; no identity at all -> Unknown title.
        val identity = cellularNotificationIdentity(
            remoteName = info.remoteName,
            remoteNumber = info.remoteNumber,
            lineLabel = info.lineLabel,
            unknownLabel = context.getString(R.string.history_unknown),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(identity.title)
                .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher_foreground))
                .setImportant(true)
                .build()
            val builder = Notification.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(identity.title)
                .setContentText(identity.body)
                .setContentIntent(openIntent)
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)

            if (isIncoming) {
                builder.setStyle(
                    Notification.CallStyle.forIncomingCall(caller, declineOrHangupIntent, answerIntent)
                )
                if (presentation == IncomingPresentation.FULL_SCREEN) builder.setFullScreenIntent(openIntent, true)
            } else {
                builder.setStyle(Notification.CallStyle.forOngoingCall(caller, declineOrHangupIntent))
                if (info.connectedAtMs > 0L) {
                    builder.setWhen(info.connectedAtMs)
                    builder.setUsesChronometer(true)
                }
            }
            // Lockscreen defense-in-depth (issue #29 D2): the public version
            // carries no number/name; actions/contentIntent stay on the
            // main notification only.
            val publicVersion = Notification.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.history_unknown))
                .build()
            builder.setPublicVersion(publicVersion)
            val posted = runCatching { nm.notify(CELLULAR_NOTIFICATION_ID, builder.build()) }.isSuccess
            if (posted) return
        }

        // Fallback if API < 31 or Android 14+ rejects non-FGS CallStyle
        val fallbackBuilder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(identity.title)
            .setContentText(identity.body)
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
        if (isIncoming) {
            fallbackBuilder.setPriority(NotificationCompat.PRIORITY_MAX)
            if (presentation == IncomingPresentation.FULL_SCREEN) fallbackBuilder.setFullScreenIntent(openIntent, true)
            fallbackBuilder.addAction(0, context.getString(R.string.notif_answer), answerIntent)
            fallbackBuilder.addAction(0, context.getString(R.string.notif_decline), declineOrHangupIntent)
        } else {
            fallbackBuilder.addAction(0, context.getString(R.string.notif_hangup), declineOrHangupIntent)
            if (info.connectedAtMs > 0L) {
                fallbackBuilder.setWhen(info.connectedAtMs)
                fallbackBuilder.setUsesChronometer(true)
            }
        }
        // Lockscreen defense-in-depth (issue #29 D2): generic public version,
        // no number/name and no actions; main builder keeps its actions.
        val publicFallbackVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.history_unknown))
            .build()
        fallbackBuilder.setPublicVersion(publicFallbackVersion)
        runCatching { nm.notify(CELLULAR_NOTIFICATION_ID, fallbackBuilder.build()) }
    }

    private fun cancelCellularNotification() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(CELLULAR_NOTIFICATION_ID)
    }

    /**
     * Enum-only transition log, throttled to actual changes: route class, mute
     * flag and supported route classes. Never raw route/mask ints or call
     * identities.
     */
    @Suppress("DEPRECATION")
    private fun logAudioStateTransition(audioState: CallAudioState) {
        val state = LoggedAudioState(
            route = mapRoute(audioState.route),
            muted = audioState.isMuted,
            supported = supportedRoutes(audioState.supportedRouteMask)
        )
        if (state == lastLoggedAudioState) return
        lastLoggedAudioState = state
        Log.w(
            TAG,
            "audioState: route=${state.route} muted=${state.muted} " +
                "supported=${state.supported.joinToString(",").ifEmpty { "none" }}"
        )
    }

    /**
     * Observation-only successor to the #166 assert-repair: the policy still
     * classifies a candidate transient-mute/unknown-route state on ACTIVE
     * calls, but nothing is repaired anymore. The diagnosis behind #166 was
     * not confirmed (the S25 silence was the system-wide silent setting,
     * which neither mic-unmute nor an earpiece assert can fix), and the fixed
     * build was never device-proven, so the app must not override call audio
     * state on speculation. User mute toggles and explicit routes were
     * already guarded by the policy; this keeps only the one-shot enum-only
     * log so a future reproduced case is observable. Future no-audio
     * diagnoses start with ringer/DND/stream volumes (see
     * goals/handset-lanes/no-audio-first-steps.md).
     */
    @Suppress("DEPRECATION")
    private fun logAudioAssertCandidate(audioState: CallAudioState) {
        val call = primaryCallObject() ?: return
        if (call.stateCompat() != Call.STATE_ACTIVE) return

        val route = routeClass(audioState.route)
        val decision = CellularAudioAssertPolicy.decide(
            route = route,
            isMuted = audioState.isMuted,
            bluetoothSupported =
                (audioState.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH) != 0,
            userMuteToggled = userMuteToggledInSession,
            alreadyRepaired = audioAssertedCalls.contains(call)
        )
        if (!decision.needsRepair) return

        // Consume the one-shot observation only for a real candidate.
        audioAssertedCalls.add(call)
        Log.w(
            TAG,
            "audio assert candidate: clearMute=${decision.clearMute} " +
                "resetRoute=${decision.resetRouteToEarpiece} route=$route muted=${audioState.isMuted}"
        )
    }



    private fun Call.stateCompat(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            details.state
        } else {
            @Suppress("DEPRECATION")
            state
        }
    }

    companion object {
        private const val TAG = "CellularCallManager"
        private const val CHANNEL_CELL_INCOMING = "cellular_incoming_call"
        private const val CHANNEL_CELL_ONGOING = "cellular_ongoing_call"
        private const val CELLULAR_NOTIFICATION_ID = 2001
        private const val CONTACTS_CHANGE_COALESCE_MS = 180L
    }
}
