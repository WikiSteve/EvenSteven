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
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.TelecomManager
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
import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.presentationAllowsIdentity
import org.evensteven.phone.model.resolveCallerName
import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.service.IncomingPresentation
import org.evensteven.phone.service.canUseFullScreenIntentCompat
import org.evensteven.phone.service.incomingPresentation
import org.evensteven.phone.service.CustomRingbackManager
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.ui.incall.InCallActivity
import java.util.UUID

data class CellularCallsSnapshot(
    val primary: UnifiedCallInfo? = null,
    val secondary: SecondaryCallInfo? = null
)

private data class ResolvedContact(
    val name: String,
    val photoUri: String?
)

/**
 * Enum-only audio-state signature for transition logging. Holds route classes,
 * the mute flag and supported route classes; never raw Telecom ints or call
 * identities.
 */
private data class LoggedAudioState(
    val route: AudioRoute,
    val muted: Boolean,
    val supported: Set<AudioRoute>
)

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

    // Issue #30: a contacts change only invalidates the per-call cache and
    // re-runs refreshState(), i.e. the existing display paths (snapshot and
    // notification). It adds no new identity exposure; presentation gating
    // stays with issue #29. No logging on this path.
    private var contactsObserverRegistered = false
    private val contactsRefreshTask = Runnable {
        if (calls.isEmpty()) return@Runnable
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
    // Per-call user-mute intent: set when the user toggles mute, cleared when
    // the call is added/released. Prevents the assert from clearing an
    // intentional user mute.
    private val userMuteToggledCalls = HashSet<Call>()
    private var lastLoggedAudioState: LoggedAudioState? = null
    private var droppedBindingCallbacks = 0

    private val _snapshot = MutableStateFlow(CellularCallsSnapshot())
    val snapshot: StateFlow<CellularCallsSnapshot> = _snapshot.asStateFlow()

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
        val callId = "cell_${UUID.randomUUID()}"
        calls.add(call)
        callIds[call] = callId
        audioAssertedCalls.remove(call)
        userMuteToggledCalls.remove(call)
        registerContactsObserver()

        val callback = object : Call.Callback() {
            private fun refreshIfCurrent() {
                if (binding.owns(service) && callbacks[call] === this) refreshState()
            }

            override fun onStateChanged(c: Call, state: Int) {
                refreshIfCurrent()
            }

            override fun onDetailsChanged(c: Call, details: Call.Details) {
                refreshIfCurrent()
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
        dtmf.disconnected(call)
        runCatching { call.unregisterCallback(callback) }
        calls.remove(call)
        callIds.remove(call)
        audioAssertedCalls.remove(call)
        userMuteToggledCalls.remove(call)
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
        isMuted = audioState.isMuted
        currentAudioRoute = mapRoute(audioState.route)
        availableAudioRoutes = supportedRoutes(audioState.supportedRouteMask)
            .ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
        logAudioStateTransition(audioState)
        assertAudioStateForActiveCall(audioState)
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
        userMuteToggledCalls.clear()
        lastLoggedAudioState = null
        droppedBindingCallbacks = 0
        unregisterContactsObserver()
        contacts.clear()
        if (callbacks.isEmpty() && calls.isEmpty()) return

        val registered = callbacks.toMap()
        callbacks.clear()
        registered.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
        }
        calls.clear()
        callIds.clear()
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
        isMuted = next
        primaryCallObject()?.let { call ->
            if (next) userMuteToggledCalls.add(call) else userMuteToggledCalls.remove(call)
        }
        runCatching { inCallService?.setMuted(next) }
        refreshState()
    }

    fun toggleHold() {
        val target = primaryCallObject() ?: return
        runCatching {
            if (target.stateCompat() == Call.STATE_HOLDING) {
                target.unhold()
            } else {
                target.hold()
            }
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
        runCatching { inCallService?.setAudioRoute(telecomRoute) }
    }

    fun sendDtmf(callId: String, digit: Char) {
        val target = primaryCallObject() ?: return
        if (callIds[target] != callId || target.stateCompat() != Call.STATE_ACTIVE) return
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
        // Gated inputs feed resolveCallerName (#37 A1); when both number and
        // name are gated the display falls back to history_unknown instead
        // of the resolver's sim_badge fallback.
        val presentation = presentationAllowsIdentity(
            mapPresentation(details.handlePresentation),
            mapPresentation(details.callerDisplayNamePresentation),
        )
        val number = if (presentation.showNumber) extractNumber(call) else ""
        val cached = if (presentation.allowLookup) {
            contactFor(call, number)
        } else {
            contacts.forget(call)
            null
        }
        val callerDisplayName = if (presentation.showName) {
            details.callerDisplayName?.trim().orEmpty()
        } else {
            ""
        }
        val (resolvedNameRaw, resolvedSource) = resolveCallerName(
            conference = if (isConf) {
                context.getString(R.string.conference_call, call.children.size.coerceAtLeast(2))
            } else {
                null
            },
            contact = if (presentation.showName) cached?.name else null,
            network = callerDisplayName,
            number = number,
            fallback = context.getString(R.string.sim_badge)
        )
        val bothGated = !isConf && !presentation.showNumber && !presentation.showName
        val resolvedName = if (bothGated) {
            context.getString(R.string.history_unknown)
        } else {
            resolvedNameRaw
        }
        val nameSource = if (bothGated) CallerNameSource.UNKNOWN else resolvedSource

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
            remoteNumber = number,
            remoteName = resolvedName,
            nameSource = nameSource,
            // Photo is gated with the name (audit §8.3 assumption): no photo
            // unless the name may show and a lookup was allowed to run.
            contactPhotoUri = if (presentation.showName && presentation.allowLookup) {
                cached?.photoUri
            } else {
                null
            },
            isIncoming = state == Call.STATE_RINGING ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    details.callDirection == Call.Details.DIRECTION_INCOMING),
            phase = phase,
            connectedAtMs = details.connectTimeMillis,
            isMuted = isMuted,
            localHold = if (state == Call.STATE_HOLDING) LocalHoldState.HELD else LocalHoldState.IDLE,
            engineCanHold = canHold,
            canMerge = canMerge,
            isConference = isConf,
            conferenceCount = call.children.size,
            audioRoute = currentAudioRoute,
            availableRoutes = availableAudioRoutes,
            detailBadge = badge
        )
    }

    private fun buildSecondaryInfo(call: Call): SecondaryCallInfo {
        val id = callIds[call] ?: "cell_secondary"
        // Same presentation gate as the primary info (issue #29 D1/D3):
        // decided before any contact lookup; cached contact forgotten when
        // lookup is not allowed.
        val presentation = presentationAllowsIdentity(
            mapPresentation(call.details.handlePresentation),
            mapPresentation(call.details.callerDisplayNamePresentation),
        )
        val number = if (presentation.showNumber) extractNumber(call) else ""
        val cached = if (presentation.allowLookup) {
            contactFor(call, number)
        } else {
            contacts.forget(call)
            null
        }
        val isConf = call.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)
        val callerDisplayName = if (presentation.showName) {
            call.details.callerDisplayName.orEmpty()
        } else {
            ""
        }
        val (nameRaw, sourceRaw) = resolveCallerName(
            conference = if (isConf) {
                context.getString(R.string.conference_call, call.children.size.coerceAtLeast(2))
            } else {
                null
            },
            contact = if (presentation.showName) cached?.name else null,
            network = callerDisplayName,
            number = number,
            fallback = context.getString(R.string.sim_badge)
        )
        val bothGatedSecondary = !isConf && !presentation.showNumber && !presentation.showName
        val name = if (bothGatedSecondary) {
            context.getString(R.string.history_unknown)
        } else {
            nameRaw
        }
        val nameSource = if (bothGatedSecondary) CallerNameSource.UNKNOWN else sourceRaw
        return SecondaryCallInfo(
            callId = id,
            transportType = CallTransportType.CELLULAR,
            remoteName = name,
            nameSource = nameSource,
            remoteNumber = number,
            phase = mapPhase(call.stateCompat()),
            lineLabel = simRepository.resolveLabelForHandle(call.details.accountHandle)
        )
    }

    private fun extractNumber(call: Call): String {
        val uri = call.details?.handle ?: return ""
        return Uri.decode(uri.schemeSpecificPart.orEmpty())
    }

    /**
     * Boundary mapping from Telecom presentation ints to the pure model.
     * TelecomManager: ALLOWED=1, RESTRICTED=2, UNKNOWN=3, PAYPHONE=4,
     * UNAVAILABLE=5. Anything else (including UNAVAILABLE and unknown
     * future values) maps to UNKNOWN: display follows the populated value,
     * but no contact lookup is allowed for it.
     */
    private fun mapPresentation(telecomPresentation: Int): CallerPresentation =
        when (telecomPresentation) {
            TelecomManager.PRESENTATION_ALLOWED -> CallerPresentation.ALLOWED
            TelecomManager.PRESENTATION_RESTRICTED -> CallerPresentation.RESTRICTED
            TelecomManager.PRESENTATION_PAYPHONE -> CallerPresentation.PAYPHONE
            else -> CallerPresentation.UNKNOWN
        }

    private fun canReadContacts() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    private fun contactFor(call: Call, number: String): ResolvedContact? {
        if (!canReadContacts()) {
            contacts.clear()
            return null
        }
        return contacts.resolve(call, number) { complete ->
            lookupScope.launch {
                // Null completes the request as authoritative not-found; the
                // display merge then falls back to CNAP/number, and the
                // contacts observer invalidates the cache for recovery.
                val resolved = lookupContact(number)
                mainHandler.post {
                    if (canReadContacts() && extractNumber(call) == number && complete(resolved)) {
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
        val locked = pm?.isInteractive == false || km?.isDeviceLocked == true
        val canFsi = canUseFullScreenIntentCompat(context)

        if (!isIncoming || !locked || !canFsi) {
            runCatching {
                context.startActivity(
                    Intent(context, InCallActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                )
            }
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(info.remoteName.ifBlank { info.remoteNumber })
                .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher_foreground))
                .setImportant(true)
                .build()
            val builder = Notification.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(info.remoteName.ifBlank { info.remoteNumber })
                .setContentText("SIM (${info.lineLabel}) • ${info.remoteNumber}")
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
            .setContentTitle(info.remoteName.ifBlank { info.remoteNumber })
            .setContentText("SIM (${info.lineLabel}) • ${info.remoteNumber}")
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

    @Suppress("DEPRECATION")
    private fun mapRoute(route: Int): AudioRoute = when (route) {
        CallAudioState.ROUTE_SPEAKER -> AudioRoute.SPEAKER
        CallAudioState.ROUTE_BLUETOOTH -> AudioRoute.BLUETOOTH
        CallAudioState.ROUTE_WIRED_HEADSET -> AudioRoute.WIRED_HEADSET
        else -> AudioRoute.EARPIECE
    }

    @Suppress("DEPRECATION")
    private fun supportedRoutes(mask: Int): Set<AudioRoute> = buildSet {
        if ((mask and CallAudioState.ROUTE_EARPIECE) != 0) add(AudioRoute.EARPIECE)
        if ((mask and CallAudioState.ROUTE_SPEAKER) != 0) add(AudioRoute.SPEAKER)
        if ((mask and CallAudioState.ROUTE_BLUETOOTH) != 0) add(AudioRoute.BLUETOOTH)
        if ((mask and CallAudioState.ROUTE_WIRED_HEADSET) != 0) add(AudioRoute.WIRED_HEADSET)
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
     * Assert-repair from the S25 default-dialer cellular diagnosis: Telecom
     * engaged MODE_IN_CALL with earpiece route values and a transient
     * mute=true at call start, leaving both directions silent. On an ACTIVE
     * call, clear a transient framework mute (never when the user toggled
     * mute on this call) and force earpiece only for an UNKNOWN/unspecified
     * route when Bluetooth is NOT in the supported mask. Bluetooth/speaker/
     * wired-headset routes are left alone. The one-shot flag is consumed only
     * when a repair is actually performed, so a clean first callback cannot
     * spend it and a later transient mute is still repaired once. At most one
     * repair sequence per call.
     */
    @Suppress("DEPRECATION")
    private fun assertAudioStateForActiveCall(audioState: CallAudioState) {
        val call = primaryCallObject() ?: return
        if (call.stateCompat() != Call.STATE_ACTIVE) return

        val decision = CellularAudioAssertPolicy.decide(
            route = routeClass(audioState.route),
            isMuted = audioState.isMuted,
            bluetoothSupported =
                (audioState.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH) != 0,
            userMuteToggled = userMuteToggledCalls.contains(call),
            alreadyRepaired = audioAssertedCalls.contains(call)
        )
        if (!decision.needsRepair) return

        // Consume the one-shot assert only for a real repair sequence.
        audioAssertedCalls.add(call)

        if (decision.clearMute) {
            Log.w(TAG, "audio assert: clearing transient framework mute")
            runCatching { inCallService?.setMuted(false) }
        }
        if (decision.resetRouteToEarpiece) {
            Log.w(
                TAG,
                "audio assert: route=${mapRoute(audioState.route)} -> EARPIECE (BT not supported)"
            )
            runCatching { inCallService?.setAudioRoute(CallAudioState.ROUTE_EARPIECE) }
        }
    }

    @Suppress("DEPRECATION")
    private fun routeClass(route: Int): CellularAudioAssertPolicy.RouteClass = when (route) {
        CallAudioState.ROUTE_EARPIECE -> CellularAudioAssertPolicy.RouteClass.EARPIECE
        CallAudioState.ROUTE_SPEAKER -> CellularAudioAssertPolicy.RouteClass.SPEAKER
        CallAudioState.ROUTE_WIRED_HEADSET -> CellularAudioAssertPolicy.RouteClass.WIRED_HEADSET
        CallAudioState.ROUTE_BLUETOOTH -> CellularAudioAssertPolicy.RouteClass.BLUETOOTH
        else -> CellularAudioAssertPolicy.RouteClass.UNKNOWN
    }

    private fun mapPhase(state: Int): CallPhase = when (state) {
        Call.STATE_RINGING -> CallPhase.INCOMING
        Call.STATE_DIALING -> CallPhase.DIALING
        Call.STATE_CONNECTING -> CallPhase.CONNECTING
        Call.STATE_ACTIVE -> CallPhase.ACTIVE
        Call.STATE_HOLDING -> CallPhase.ON_HOLD
        Call.STATE_DISCONNECTING -> CallPhase.DISCONNECTING
        Call.STATE_DISCONNECTED -> CallPhase.ENDED
        else -> CallPhase.CONNECTING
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
