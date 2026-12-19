package org.evensteven.phone.ui.incall

import org.evensteven.phone.R
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.ConferenceLeg
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.presentationAllowsIdentity
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.labelRes
import org.evensteven.phone.model.UnifiedCallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * behavioral regression tests for the in-call screen.
 *
 * These pin the pure decisions extracted from the original InCallActivity
 * into ui/incall — the canonical [InCallLogic] object in InCallLogic.kt, the
 * top-level stale-call helpers in the same file, and the keypad helpers /
 * [DtmfBuffer] in InCallKeypadState.kt — replayed without a device:
 *  - DTMF key input: valid keys are 0-9, '*', '#'; everything else rejected.
 *  - DTMF buffer reset on call replacement, preserved for the same call,
 *    and snapshot/restore across activity recreation.
 *  - Proximity-sensor lock predicate matrix.
 *  - Avatar initial edge cases (blank / sip: / sips: / '@' / digits / names).
 *  - Caller-source-label visibility matrix (issue #37 A3 staging).
 *  - Caller-source badge matrix (issue #37 icon-only badge).
 *  - Two-route audio toggle cycle and when the route dialog replaces it.
 *  - Duration formatting, elapsed seconds, timer-tick gating/clamping.
 *  - Stale-call guard negatives: mismatched id, mismatched transport, blank.
 *  - Video-stage, local-PiP, avatar-pulse, incoming-controls and
 *    video-offer banner predicates (incl. UnifiedCallInfo overloads).
 *  - Label-resource stability for route/phase names shown in the UI.
 *
 * Reference/a11y inventory of the original InCallActivity (now housed in
 * InCallScreen.kt after extraction) that integration must preserve —
 * verified by reading the original file fully, and re-grepped after the
 * extraction so the lead does not lose any of it:
 *  - No Modifier.testTag (except the media-failure banner added for media
 *    item b) and no semantics {} anywhere in ui/incall; no
 *    explicit view ids (Compose-only screen).
 *  - contentDescription is null (decorative) on almost every icon EXCEPT:
 *    the SIP stats badge icon (R.string.call_stats_title), the hangup
 *    button icon (R.string.hangup — that button carries no text, so this
 *    is its spoken name), and PixelControlTile, which passes its label as
 *    the icon contentDescription. Tile labels: R.string.keypad / mute /
 *    audio-route labelRes / merge / hold|resume / video / switch_camera.
 *  - Direct R.string labels: answer, decline, answer_with_video, swap,
 *    hangup, keypad, mute, merge, hold, resume, video, switch_camera,
 *    phase_on_hold, call_stats_title, call_stats_unavailable,
 *    call_stats_peer, call_stats_audio, call_stats_video,
 *    call_stats_traffic, call_stats_discarded, call_stats_jitter,
 *    media_encryption_label, close, audio_route_title, zrtp_sas_banner,
 *    zrtp_verify_action, zrtp_dialog_title, zrtp_dialog_body,
 *    zrtp_verify_confirm, zrtp_verify_reject, video_upgrade_request.
 *    Dynamic: phase.labelRes (secondary banner + timer fallback),
 *    audioRoute.labelRes, route.labelRes (audio dialog rows).
 *  - Hardcoded text (not resources): "SIM"/"SIP" transport prefix and the
 *    stats row labels "Call-ID", "RX", "TX", "RTT".
 *
 * Known gap: secondary-call banner visibility is still the inline check
 * `secondary != null` in InCallScreen.kt; no pure predicate was extracted
 * for it, so it cannot be unit-tested here without a Compose UI test.
 * [twoCallStateCarriesSecondaryForBanner] only pins the state shape.
 */
class InCallRegressionTest {

    private fun unifiedCall(
        callId: String = "call-1",
        transportType: CallTransportType = CallTransportType.SIP,
        phase: CallPhase = CallPhase.ACTIVE,
        remoteName: String = "Alice",
        remoteNumber: String = "sip:alice@example.com",
        audioRoute: AudioRoute = AudioRoute.EARPIECE,
        isVideoCall: Boolean = false,
        localVideoEnabled: Boolean = false,
        remoteVideoEnabled: Boolean = false,
        incomingVideoOffer: Boolean = false,
        isConference: Boolean = false,
        localHold: LocalHoldState = LocalHoldState.IDLE,
        remoteHold: Boolean = false
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = callId,
        transportType = transportType,
        lineId = null,
        lineLabel = if (transportType == CallTransportType.SIP) "SIP" else "SIM",
        remoteNumber = remoteNumber,
        remoteName = remoteName,
        isIncoming = phase == CallPhase.INCOMING,
        phase = phase,
        audioRoute = audioRoute,
        isVideoCall = isVideoCall,
        localVideoEnabled = localVideoEnabled,
        remoteVideoEnabled = remoteVideoEnabled,
        incomingVideoOffer = incomingVideoOffer,
        isConference = isConference,
        localHold = localHold,
        remoteHold = remoteHold
    )

    // ---------------------------------------------------------------- DTMF input

    @Test
    fun validDigitsStarAndHashAreAccepted() {
        for (ch in '0'..'9') {
            assertTrue("digit '$ch' must be valid DTMF", InCallLogic.isValidDtmf(ch))
            assertTrue("digit '$ch' must be valid DTMF", isValidDtmfDigit(ch))
        }
        assertTrue(InCallLogic.isValidDtmf('*'))
        assertTrue(InCallLogic.isValidDtmf('#'))
        assertTrue(isValidDtmfDigit('*'))
        assertTrue(isValidDtmfDigit('#'))
    }

    @Test
    fun invalidCharactersAreRejected() {
        val invalid = listOf(
            'A', 'a', 'P', 'W', // letters incl. dial-string pause/wait chars
            '+', '-', '.', ',', '/', '(', ')', // punctuation
            ' ', '\t', '\n', // whitespace/control
            '５', // fullwidth digit five: a digit, but not a DTMF key
            'é' // non-ASCII letter
        )
        for (ch in invalid) {
            assertFalse("'$ch' must not be valid DTMF", InCallLogic.isValidDtmf(ch))
            assertFalse("'$ch' must not be valid DTMF", isValidDtmfDigit(ch))
        }
    }

    // ------------------------------------------------- DTMF phase gate (#29/#30)

    @Test
    fun canSendDtmfOnlyWhileActive() {
        // Transport enforcement is ACTIVE-only on both paths (cellular
        // STATE_ACTIVE, SIP active snapshot), so the UI gate matches.
        assertTrue(canSendDtmf(CallPhase.ACTIVE))
        assertTrue(InCallLogic.canSendDtmf(CallPhase.ACTIVE))
        for (phase in CallPhase.entries) {
            if (phase == CallPhase.ACTIVE) continue
            assertFalse("phase $phase must not send DTMF", canSendDtmf(phase))
            assertFalse("phase $phase must not send DTMF", InCallLogic.canSendDtmf(phase))
        }
        assertFalse(canSendDtmf(null as CallPhase?))
        assertFalse(InCallLogic.canSendDtmf(null as CallPhase?))
    }

    @Test
    fun canSendDtmfOnCallInfoMatchesPhaseForBothTransports() {
        for (transport in CallTransportType.entries) {
            val active = unifiedCall(transportType = transport, phase = CallPhase.ACTIVE)
            assertTrue("$transport ACTIVE must send DTMF", active.canSendDtmf)
            assertTrue(InCallLogic.canSendDtmf(active))
            assertTrue(canSendDtmf(active))
            for (phase in listOf(CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ON_HOLD)) {
                val call = unifiedCall(transportType = transport, phase = phase)
                assertFalse("$transport $phase must not send DTMF", call.canSendDtmf)
                assertFalse(InCallLogic.canSendDtmf(call))
            }
        }
        assertFalse(InCallLogic.canSendDtmf(null as UnifiedCallInfo?))
        assertFalse(canSendDtmf(null as UnifiedCallInfo?))
    }

    @Test
    fun keypadVisibleRequiresRequestAndActivePhase() {
        assertTrue(keypadVisible(showKeypad = true, phase = CallPhase.ACTIVE))
        assertTrue(InCallLogic.keypadVisible(showKeypad = true, phase = CallPhase.ACTIVE))
        assertFalse(keypadVisible(showKeypad = false, phase = CallPhase.ACTIVE))
        // Left open across a phase exit (hold/swap/recreation): hidden, no dead keys.
        assertFalse(keypadVisible(showKeypad = true, phase = CallPhase.ON_HOLD))
        assertFalse(keypadVisible(showKeypad = true, phase = CallPhase.CONNECTING))
        assertFalse(keypadVisible(showKeypad = true, phase = null))
        assertFalse(InCallLogic.keypadVisible(showKeypad = true, phase = CallPhase.RINGING))
    }

    @Test
    fun keypadRowsMatchOriginalLayoutExactly() {
        val expected = listOf(
            listOf('1', '2', '3'),
            listOf('4', '5', '6'),
            listOf('7', '8', '9'),
            listOf('*', '0', '#')
        )
        assertEquals(expected, DTMF_KEYPAD_ROWS)
        assertEquals(expected, InCallLogic.DTMF_ROWS)
    }

    @Test
    fun dtmfKeysAreRowMajorFlatteningWithNoDuplicates() {
        val expected = listOf('1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '0', '#')
        assertEquals(expected, DTMF_KEYS)
        assertEquals(expected, InCallLogic.DTMF_KEYS)
        assertEquals(DTMF_KEYPAD_ROWS.flatten(), DTMF_KEYS)
        assertEquals(12, DTMF_KEYS.size)
        assertEquals(12, DTMF_KEYS.toSet().size)
        for (ch in DTMF_KEYS) {
            assertTrue("keypad key '$ch' must be valid DTMF", isValidDtmfDigit(ch))
        }
    }

    @Test
    fun sanitizeDtmfDigitsDropsInvalidCharactersAndHandlesNull() {
        assertEquals("", sanitizeDtmfDigits(null))
        assertEquals("", sanitizeDtmfDigits(""))
        assertEquals("45#6", sanitizeDtmfDigits("4A5# +6x"))
        assertEquals("*0#", sanitizeDtmfDigits("*５0#é"))
    }

    @Test
    fun dtmfTextAfterAppendOnlyAppendsValidDigits() {
        assertEquals("123", dtmfTextAfterAppend("12", '3'))
        assertEquals("12#", dtmfTextAfterAppend("12", '#'))
        assertEquals("12", dtmfTextAfterAppend("12", 'A'))
        assertEquals("12", dtmfTextAfterAppend("12", ' '))
        assertEquals("7", dtmfTextAfterAppend("", '7'))
    }

    @Test
    fun dtmfTextForCallClearsOnlyWhenCallIdChanges() {
        assertEquals("45", dtmfTextForCall("45", previousCallId = "call-1", newCallId = "call-1"))
        assertEquals("", dtmfTextForCall("45", previousCallId = "call-1", newCallId = "call-2"))
        assertEquals("", dtmfTextForCall("45", previousCallId = "call-1", newCallId = ""))
        assertEquals("45", dtmfTextForCall("45", previousCallId = "", newCallId = ""))
    }

    // ---------------------------------------------------------------- DTMF buffer

    @Test
    fun bufferDefaultsToEmptyUnbound() {
        val buffer = DtmfBuffer()
        assertEquals("", buffer.callId)
        assertEquals("", buffer.text)
        assertTrue(buffer.isEmpty)
        assertEquals(0, buffer.length)
    }

    @Test
    fun bufferToStringNeverContainsDialedDigits() {
        // #58 residual: toString must stay safe to log.
        val buffer = DtmfBuffer(callId = "call-1", initialText = "5#5")
        assertFalse(buffer.toString().contains("5#5"))
        assertFalse(buffer.toString().contains("55"))
    }

    @Test
    fun bufferConstructorSanitizesInitialText() {
        val buffer = DtmfBuffer(callId = "call-1", initialText = "1A2# x")
        assertEquals("call-1", buffer.callId)
        assertEquals("12#", buffer.text)
        assertFalse(buffer.isEmpty)
        assertEquals(3, buffer.length)
    }

    @Test
    fun appendValidDigitReturnsNewBufferAndLeavesOriginalUnchanged() {
        val original = DtmfBuffer("call-1", "1")
        val appended = original.append('2').append('#')
        assertEquals("1", original.text)
        assertEquals("12#", appended.text)
        assertEquals("call-1", appended.callId)
    }

    @Test
    fun appendInvalidDigitLeavesBufferUnchanged() {
        val buffer = DtmfBuffer("call-1", "5")
        for (ch in listOf('A', ' ', '+', '-', '\n', '５')) {
            assertEquals("append('$ch') must not change the buffer", buffer, buffer.append(ch))
        }
        assertEquals("5", buffer.text)
        assertEquals("call-1", buffer.callId)
    }

    @Test
    fun appendStringFoldsValidDigitsInOrder() {
        val buffer = DtmfBuffer("call-1").append("4A5#*0 ")
        assertEquals("45#*0", buffer.text)
        assertEquals("call-1", buffer.callId)
        assertEquals("", DtmfBuffer("call-1").append("A +").text)
    }

    @Test
    fun onCallIdChangedWithDifferentIdClearsBufferAndRebindsCall() {
        val replaced = DtmfBuffer("call-1", "99").onCallIdChanged("call-2")
        assertEquals("call-2", replaced.callId)
        assertEquals("", replaced.text)
    }

    @Test
    fun onCallIdChangedWithSameIdPreservesBuffer() {
        val buffer = DtmfBuffer("call-1", "45")
        assertEquals(buffer, buffer.onCallIdChanged("call-1"))
        assertEquals("45", buffer.onCallIdChanged("call-1").text)
    }

    @Test
    fun onCallIdChangedToBlankIdClearsWhenDifferentButNotWhenSame() {
        val cleared = DtmfBuffer("call-1", "7").onCallIdChanged("")
        assertEquals("", cleared.callId)
        assertEquals("", cleared.text)

        val preserved = DtmfBuffer("", "8").onCallIdChanged("")
        assertEquals("8", preserved.text)
    }

    @Test
    fun forCallIsAliasOfOnCallIdChanged() {
        val buffer = DtmfBuffer("call-1", "7")
        assertEquals(buffer.onCallIdChanged("call-2"), buffer.forCall("call-2"))
        assertEquals(buffer.onCallIdChanged("call-1"), buffer.forCall("call-1"))
    }

    @Test
    fun resetClearsTextButKeepsCallBinding() {
        val reset = DtmfBuffer("call-1", "123").reset()
        assertEquals("call-1", reset.callId)
        assertEquals("", reset.text)
        assertTrue(reset.isEmpty)
    }

    @Test
    fun digitsTypedAfterReplacementBelongOnlyToNewCall() {
        val buffer = DtmfBuffer("call-1", "12")
            .onCallIdChanged("call-2")
            .append('3')
            .append('#')
        assertEquals("call-2", buffer.callId)
        assertEquals("3#", buffer.text)
        assertEquals(DtmfBufferSnapshot("call-2", "3#"), buffer.snapshot())
    }

    @Test
    fun bufferEqualityIncludesCallIdAndText() {
        assertEquals(DtmfBuffer("call-1", "12"), DtmfBuffer("call-1", "12"))
        assertEquals(
            DtmfBuffer("call-1", "12").hashCode(),
            DtmfBuffer("call-1", "12").hashCode()
        )
        assertFalse(DtmfBuffer("call-1", "12") == DtmfBuffer("call-2", "12"))
        assertFalse(DtmfBuffer("call-1", "12") == DtmfBuffer("call-1", "13"))
    }

    // ------------------------------------------------- recreation snapshot / restore

    @Test
    fun snapshotCapturesCallIdAndTextWithEmptyDefaults() {
        assertEquals(
            DtmfBufferSnapshot("call-1", "6*0"),
            DtmfBuffer("call-1", "6*0").snapshot()
        )
        val default = DtmfBufferSnapshot()
        assertEquals("", default.callId)
        assertEquals("", default.text)
    }

    @Test
    fun snapshotRestoreRoundTripsAcrossRecreationForSameCall() {
        val before = DtmfBuffer("call-1", "12#")
        val recreated = DtmfBuffer.restore(before.snapshot(), currentCallId = "call-1")
        assertEquals(before, recreated)
        assertEquals("12#", recreated.text)
        assertEquals("call-1", recreated.callId)
    }

    @Test
    fun restoreDefaultsToSnapshotCallIdWhenCurrentIdOmitted() {
        val restored = DtmfBuffer.restore(DtmfBufferSnapshot("call-7", "89"))
        assertEquals("call-7", restored.callId)
        assertEquals("89", restored.text)
    }

    @Test
    fun restoreDiscardsSnapshotBelongingToReplacedCall() {
        val restored = DtmfBuffer.restore(
            DtmfBufferSnapshot("call-1", "12#"),
            currentCallId = "call-2"
        )
        assertEquals("call-2", restored.callId)
        assertEquals("", restored.text)
    }

    @Test
    fun restoreOfNullSnapshotYieldsEmptyBufferForCurrentCall() {
        val withCurrent = DtmfBuffer.restore(null, currentCallId = "call-9")
        assertEquals("call-9", withCurrent.callId)
        assertEquals("", withCurrent.text)

        val withoutCurrent = DtmfBuffer.restore(null)
        assertEquals("", withoutCurrent.callId)
        assertEquals("", withoutCurrent.text)
    }

    @Test
    fun restoreSanitizesSnapshotText() {
        val restored = DtmfBuffer.restore(
            DtmfBufferSnapshot("call-1", "1A2# x５"),
            currentCallId = "call-1"
        )
        assertEquals("12#", restored.text)
    }

    // ---------------------------------------------------------------- proximity

    @Test
    fun proximityPhaseSetMatchesOriginalLiveCallSet() {
        assertEquals(
            setOf(
                CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING,
                CallPhase.CONNECTING, CallPhase.ACTIVE, CallPhase.ON_HOLD
            ),
            PROXIMITY_LOCK_PHASES
        )
    }

    @Test
    fun proximityLocksForEveryLivePhaseOnEarpieceWithKeypadClosed() {
        for (phase in PROXIMITY_LOCK_PHASES) {
            assertTrue(
                "phase $phase on earpiece must lock proximity",
                InCallLogic.shouldLockProximity(
                    phase = phase,
                    audioRoute = AudioRoute.EARPIECE,
                    isVideoCall = false,
                    showKeypad = false
                )
            )
        }
    }

    @Test
    fun proximityNeverLocksForEndedPhasesOrNullPhase() {
        for (phase in listOf(CallPhase.IDLE, CallPhase.DISCONNECTING, CallPhase.ENDED)) {
            assertFalse(
                "phase $phase must not lock proximity",
                InCallLogic.shouldLockProximity(phase, AudioRoute.EARPIECE, false, false)
            )
        }
        assertFalse(InCallLogic.shouldLockProximity(null, AudioRoute.EARPIECE, false, false))
    }

    @Test
    fun proximityNeverLocksOnNonEarpieceRoutes() {
        for (route in listOf(AudioRoute.SPEAKER, AudioRoute.BLUETOOTH, AudioRoute.WIRED_HEADSET)) {
            assertFalse(
                "route $route must not lock proximity",
                InCallLogic.shouldLockProximity(CallPhase.ACTIVE, route, false, false)
            )
        }
        assertFalse(InCallLogic.shouldLockProximity(CallPhase.ACTIVE, null, false, false))
    }

    @Test
    fun proximityNeverLocksDuringVideoCallOrWhileKeypadShown() {
        assertFalse(InCallLogic.shouldLockProximity(CallPhase.ACTIVE, AudioRoute.EARPIECE, isVideoCall = true, showKeypad = false))
        assertFalse(InCallLogic.shouldLockProximity(CallPhase.ACTIVE, AudioRoute.EARPIECE, isVideoCall = false, showKeypad = true))
        assertFalse(InCallLogic.shouldLockProximity(CallPhase.ON_HOLD, AudioRoute.EARPIECE, isVideoCall = true, showKeypad = true))
        assertTrue(InCallLogic.shouldLockProximity(CallPhase.ON_HOLD, AudioRoute.EARPIECE, isVideoCall = false, showKeypad = false))
    }

    @Test
    fun proximityCallOverloadHandlesNullAndDelegates() {
        assertFalse(shouldLockProximity(null, showKeypad = false))
        assertTrue(shouldLockProximity(unifiedCall(), showKeypad = false))
        assertFalse(shouldLockProximity(unifiedCall(audioRoute = AudioRoute.SPEAKER), showKeypad = false))
        assertFalse(shouldLockProximity(unifiedCall(isVideoCall = true), showKeypad = false))
        assertFalse(shouldLockProximity(unifiedCall(phase = CallPhase.ENDED), showKeypad = false))
        assertFalse(shouldLockProximity(unifiedCall(), showKeypad = true))
    }

    // ---------------------------------------------------------------- avatar initial

    @Test
    fun avatarInitialForPlainNamesIsUppercaseFirstLetter() {
        assertEquals("A", InCallLogic.avatarInitial("alice"))
        assertEquals("B", InCallLogic.avatarInitial("Bob"))
        assertEquals("C", InCallLogic.avatarInitial("  carol"))
        assertEquals("A", InCallLogic.avatarInitial("Alice Smith"))
    }

    @Test
    fun avatarInitialIsNullForBlankNames() {
        assertNull(InCallLogic.avatarInitial(""))
        assertNull(InCallLogic.avatarInitial("   "))
        assertNull(InCallLogic.avatarInitial("\t\n"))
        assertNull(avatarInitial(null)) // top-level overload accepts null
    }

    @Test
    fun avatarInitialIsNullForSipUris() {
        assertNull(InCallLogic.avatarInitial("sip:alice@example.com"))
        assertNull(InCallLogic.avatarInitial("SIP:alice@example.com"))
        assertNull(InCallLogic.avatarInitial("sips:bob@example.com"))
        assertNull(InCallLogic.avatarInitial("Sips:bob@example.com"))
        assertNull(InCallLogic.avatarInitial("  sip:alice@example.com"))
    }

    @Test
    fun avatarInitialIsNullForBareAddressesContainingAtSign() {
        assertNull(InCallLogic.avatarInitial("alice@example.com"))
        assertNull(InCallLogic.avatarInitial("@example.com"))
        assertNull(InCallLogic.avatarInitial("alice@"))
    }

    @Test
    fun avatarInitialIsNullForDigitsOnlyAndSymbolicLabels() {
        assertNull(InCallLogic.avatarInitial("5550100"))
        assertNull(InCallLogic.avatarInitial("+1 555 0100"))
        assertNull(InCallLogic.avatarInitial("123"))
        assertNull(InCallLogic.avatarInitial("---"))
        assertNull(InCallLogic.avatarInitial("***"))
        assertNull(InCallLogic.avatarInitial("#42"))
    }

    @Test
    fun avatarInitialUsesFirstLetterAfterLeadingDigits() {
        // Labels containing a letter are not treated as numbers, and the
        // initial is the first *letter*, skipping leading digits/symbols.
        assertEquals("A", InCallLogic.avatarInitial("1alice"))
        assertEquals("B", InCallLogic.avatarInitial("42Bob"))
    }

    @Test
    fun avatarInitialHandlesUnicodeLetters() {
        assertEquals("É", InCallLogic.avatarInitial("émile"))
        assertEquals("Ñ", InCallLogic.avatarInitial("ñandú"))
    }

    @Test
    fun looksLikeSipUriOrNumberMatchesAvatarFallbackCases() {
        assertTrue(looksLikeSipUriOrNumber(null))
        assertTrue(looksLikeSipUriOrNumber(""))
        assertTrue(looksLikeSipUriOrNumber("   "))
        assertTrue(looksLikeSipUriOrNumber("sip:alice@example.com"))
        assertTrue(looksLikeSipUriOrNumber("alice@example.com"))
        assertTrue(looksLikeSipUriOrNumber("5550100"))
        assertFalse(looksLikeSipUriOrNumber("alice"))
        assertFalse(looksLikeSipUriOrNumber("1alice"))
    }

    @Test
    fun avatarInitialForCallUsesRemoteNameOnly() {
        assertEquals("A", avatarInitialForCall(unifiedCall(remoteName = "alice")))
        assertNull(avatarInitialForCall(null))
        assertNull(avatarInitialForCall(unifiedCall(remoteName = "sip:alice@example.com")))
        assertNull(avatarInitialForCall(unifiedCall(remoteName = "", remoteNumber = "Bob")))
    }

    // ------------------------------------------------- caller source label (issue #37 A3)

    @Test
    fun callerSourceLabelVisibleForContactNetworkAndSipFromWhenNameAllowed() {
        for (source in listOf(
            CallerNameSource.CONTACT,
            CallerNameSource.NETWORK,
            CallerNameSource.SIP_FROM
        )) {
            assertTrue(
                "$source must show a source label when the name may show",
                callerSourceLabelVisible(source, presentationAllowsName = true)
            )
        }
    }

    @Test
    fun callerSourceLabelVisibleHidesNumberCachedConferenceAndUnknownEvenWhenNameAllowed() {
        for (source in listOf(
            CallerNameSource.NUMBER,
            CallerNameSource.SYSTEM_CACHED,
            CallerNameSource.CONFERENCE,
            CallerNameSource.UNKNOWN
        )) {
            assertFalse(
                "$source must never show a source label",
                callerSourceLabelVisible(source, presentationAllowsName = true)
            )
        }
    }

    @Test
    fun callerSourceLabelVisibleHidesEverySourceWhenNamePresentationDisallows() {
        // Taxonomy pinned at the A1 (#37) merge: a new CallerNameSource value
        // must be deliberately classified in callerSourceLabelVisible and here.
        assertEquals(7, CallerNameSource.entries.size)
        for (source in CallerNameSource.entries) {
            assertFalse(
                "$source must be hidden when the name may not show",
                callerSourceLabelVisible(source, presentationAllowsName = false)
            )
        }
    }

    @Test
    fun callerSourceLabelVisibleFollowsShowNameFromPresentationDecision() {
        // Reuse #29 policy verbatim: the predicate input is showName, not
        // showNumber/allowLookup, and never derived from the resolved text.
        val allowedName = presentationAllowsIdentity(CallerPresentation.ALLOWED, CallerPresentation.ALLOWED)
        assertTrue(allowedName.showName)
        assertTrue(callerSourceLabelVisible(CallerNameSource.CONTACT, presentationAllowsName = allowedName.showName))

        // Number visible + lookup allowed, but name presentation restricted /
        // payphone: the label describing that name stays hidden.
        for (namePres in listOf(CallerPresentation.RESTRICTED, CallerPresentation.PAYPHONE)) {
            val decision = presentationAllowsIdentity(CallerPresentation.ALLOWED, namePres)
            assertTrue(decision.showNumber)
            assertFalse(decision.showName)
            assertFalse(
                "namePres=$namePres must hide the label",
                callerSourceLabelVisible(CallerNameSource.NETWORK, presentationAllowsName = decision.showName)
            )
        }

        // Number restricted (hidden, no lookup) but name presentation allowed:
        // showName alone governs, so a populated source stays label-visible.
        val restrictedNumber = presentationAllowsIdentity(CallerPresentation.RESTRICTED, CallerPresentation.ALLOWED)
        assertFalse(restrictedNumber.showNumber)
        assertFalse(restrictedNumber.allowLookup)
        assertTrue(restrictedNumber.showName)
        assertTrue(
            callerSourceLabelVisible(
                CallerNameSource.SIP_FROM,
                presentationAllowsName = restrictedNumber.showName
            )
        )

        val bothRestricted = presentationAllowsIdentity(CallerPresentation.RESTRICTED, CallerPresentation.RESTRICTED)
        assertFalse(bothRestricted.showName)
        assertFalse(
            callerSourceLabelVisible(
                CallerNameSource.CONTACT,
                presentationAllowsName = bothRestricted.showName
            )
        )
    }

    @Test
    fun callerSourceLabelVisibleCallOverloadDelegatesAndNullCallNeverShows() {
        fun visible(source: CallerNameSource, allowsName: Boolean): Boolean =
            callerSourceLabelVisible(
                unifiedCall().copy(nameSource = source),
                presentationAllowsName = allowsName
            )

        assertTrue(visible(CallerNameSource.CONTACT, allowsName = true))
        assertTrue(visible(CallerNameSource.NETWORK, allowsName = true))
        assertTrue(visible(CallerNameSource.SIP_FROM, allowsName = true))
        assertFalse(visible(CallerNameSource.CONTACT, allowsName = false))
        assertFalse(visible(CallerNameSource.NUMBER, allowsName = true))
        assertFalse(visible(CallerNameSource.SYSTEM_CACHED, allowsName = true))
        assertFalse(visible(CallerNameSource.UNKNOWN, allowsName = true))
        assertFalse(callerSourceLabelVisible(null as UnifiedCallInfo?, presentationAllowsName = true))
        assertFalse(callerSourceLabelVisible(null as UnifiedCallInfo?, presentationAllowsName = false))
    }

    // ------------------------------------------------- caller source badge (issue #37)

    @Test
    fun callerSourceBadgeMatrixForEverySourceAndPresentation() {
        // Full matrix: a badge only for CONTACT/NETWORK when the name may show.
        // NUMBER is mapped to its own badge but is still gated off by
        // callerSourceLabelVisible (a text label would merely repeat the
        // number), so it yields no badge under the current policy.
        val mapped = mapOf(
            CallerNameSource.CONTACT to CallerSourceBadge.CONTACT,
            CallerNameSource.NETWORK to CallerSourceBadge.NETWORK
        )
        for (source in CallerNameSource.entries) {
            for (allowsName in listOf(true, false)) {
                val call = unifiedCall().copy(nameSource = source)
                assertEquals(
                    "source=$source allowsName=$allowsName",
                    if (allowsName) mapped[source] else null,
                    callerSourceBadge(call, presentationAllowsName = allowsName)
                )
            }
        }
    }

    @Test
    fun callerSourceBadgeHidesUnknownAndConferenceSources() {
        for (source in listOf(CallerNameSource.UNKNOWN, CallerNameSource.CONFERENCE)) {
            for (allowsName in listOf(true, false)) {
                assertNull(
                    "$source must never show a badge",
                    callerSourceBadge(
                        unifiedCall().copy(nameSource = source),
                        presentationAllowsName = allowsName
                    )
                )
            }
        }
    }

    @Test
    fun callerSourceBadgeNullCallNeverShows() {
        assertNull(callerSourceBadge(null as UnifiedCallInfo?, presentationAllowsName = true))
        assertNull(callerSourceBadge(null as UnifiedCallInfo?, presentationAllowsName = false))
    }

    @Test
    fun callerSourceBadgeIsGatedExactlyByCallerSourceLabelVisible() {
        // The badge must never outlive the label decision: whenever a badge is
        // returned, the label predicate must be true for the same inputs. For
        // the badged sources the converse also holds. (SIP_FROM is
        // label-visible today but intentionally has no badge in this slice.)
        for (source in CallerNameSource.entries) {
            for (allowsName in listOf(true, false)) {
                val call = unifiedCall().copy(nameSource = source)
                val labelVisible = callerSourceLabelVisible(call, presentationAllowsName = allowsName)
                val badge = callerSourceBadge(call, presentationAllowsName = allowsName)
                if (badge != null) {
                    assertTrue("source=$source allowsName=$allowsName badge requires label", labelVisible)
                }
                if (source == CallerNameSource.CONTACT || source == CallerNameSource.NETWORK) {
                    assertEquals(
                        "source=$source allowsName=$allowsName",
                        labelVisible,
                        badge != null
                    )
                }
            }
        }
    }

    @Test
    fun callerSourceBadgeNeverPresentsNetworkNameAsContact() {
        // A caller-supplied CNAP name is not independently verified: it must
        // get the NETWORK badge, never the saved-contact one.
        val network = callerSourceBadge(
            unifiedCall(remoteName = "Alice").copy(nameSource = CallerNameSource.NETWORK),
            presentationAllowsName = true
        )
        assertEquals(CallerSourceBadge.NETWORK, network)
        assertTrue(
            "a network-provided name must not be badged as a saved contact",
            network != CallerSourceBadge.CONTACT
        )
    }

    @Test
    fun callerSourceBadgeFollowsShowNameFromPresentationDecision() {
        val allowedName = presentationAllowsIdentity(CallerPresentation.ALLOWED, CallerPresentation.ALLOWED)
        assertTrue(allowedName.showName)
        assertEquals(
            CallerSourceBadge.CONTACT,
            callerSourceBadge(
                unifiedCall().copy(nameSource = CallerNameSource.CONTACT),
                presentationAllowsName = allowedName.showName
            )
        )

        // Number visible, but name presentation restricted / payphone: no badge.
        for (namePres in listOf(CallerPresentation.RESTRICTED, CallerPresentation.PAYPHONE)) {
            val decision = presentationAllowsIdentity(CallerPresentation.ALLOWED, namePres)
            assertTrue(decision.showNumber)
            assertFalse(decision.showName)
            assertNull(
                "namePres=$namePres must hide the badge",
                callerSourceBadge(
                    unifiedCall().copy(nameSource = CallerNameSource.NETWORK),
                    presentationAllowsName = decision.showName
                )
            )
        }

        val bothRestricted = presentationAllowsIdentity(CallerPresentation.RESTRICTED, CallerPresentation.RESTRICTED)
        assertFalse(bothRestricted.showName)
        assertNull(
            callerSourceBadge(
                unifiedCall().copy(nameSource = CallerNameSource.CONTACT),
                presentationAllowsName = bothRestricted.showName
            )
        )
    }

    @Test
    fun callerNameAllowsNameForReadsTheCarriedPresentationGate() {
        // Issue #29/#30: the carried showName decision defaults true (SIP /
        // legacy constructions), respects an explicit false (restricted
        // cellular name presentation), and fails closed for a null call.
        assertTrue(callerNameAllowsNameFor(unifiedCall()))
        assertFalse(callerNameAllowsNameFor(unifiedCall().copy(callerNameAllowsName = false)))
        assertFalse(callerNameAllowsNameFor(null))
        assertTrue(InCallLogic.callerNameAllowsNameFor(unifiedCall()))
        assertFalse(InCallLogic.callerNameAllowsNameFor(null))
    }

    // ---------------------------------------------------------------- audio route cycle

    @Test
    fun nextAudioRouteFromSpeakerGoesToEarpiece() {
        assertEquals(AudioRoute.EARPIECE, InCallLogic.nextAudioRoute(AudioRoute.SPEAKER))
    }

    @Test
    fun nextAudioRouteFromEarpieceGoesToSpeaker() {
        assertEquals(AudioRoute.SPEAKER, InCallLogic.nextAudioRoute(AudioRoute.EARPIECE))
    }

    @Test
    fun nextAudioRouteFromBluetoothAndWiredHeadsetGoesToSpeaker() {
        // The original two-route toggle had a single else-branch: anything
        // that is not SPEAKER toggles to SPEAKER. Preserve that exactly.
        assertEquals(AudioRoute.SPEAKER, InCallLogic.nextAudioRoute(AudioRoute.BLUETOOTH))
        assertEquals(AudioRoute.SPEAKER, InCallLogic.nextAudioRoute(AudioRoute.WIRED_HEADSET))
    }

    @Test
    fun nextAudioRouteTwiceReturnsToOriginalForEarpieceAndSpeaker() {
        assertEquals(
            AudioRoute.SPEAKER,
            InCallLogic.nextAudioRoute(InCallLogic.nextAudioRoute(AudioRoute.SPEAKER))
        )
        assertEquals(
            AudioRoute.EARPIECE,
            InCallLogic.nextAudioRoute(InCallLogic.nextAudioRoute(AudioRoute.EARPIECE))
        )
    }

    @Test
    fun audioRouteDialogNeededOnlyWhenMoreThanTwoRoutesAvailable() {
        assertFalse(InCallLogic.needsAudioRouteDialog(0))
        assertFalse(InCallLogic.needsAudioRouteDialog(1))
        assertFalse(InCallLogic.needsAudioRouteDialog(2))
        assertTrue(InCallLogic.needsAudioRouteDialog(3))
        assertTrue(InCallLogic.needsAudioRouteDialog(4))
        assertFalse(InCallLogic.needsAudioRouteDialog(-1))

        assertFalse(needsAudioRouteDialog(emptyList<AudioRoute>()))
        assertFalse(
            needsAudioRouteDialog(listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER))
        )
        assertTrue(
            needsAudioRouteDialog(
                listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH)
            )
        )
        assertTrue(needsAudioRouteDialog(AudioRoute.values().toSet()))
    }

    // ---------------------------------------------------------------- duration / elapsed

    @Test
    fun formatDurationBelowOneHourIsZeroPaddedMmSs() {
        assertEquals("00:00", InCallLogic.formatDuration(0))
        assertEquals("00:05", InCallLogic.formatDuration(5))
        assertEquals("00:59", InCallLogic.formatDuration(59))
        assertEquals("01:00", InCallLogic.formatDuration(60))
        assertEquals("01:01", InCallLogic.formatDuration(61))
        assertEquals("09:59", InCallLogic.formatDuration(599))
        assertEquals("59:59", InCallLogic.formatDuration(3599))
    }

    @Test
    fun formatDurationAtAndAboveOneHourUsesUnpaddedHours() {
        assertEquals("1:00:00", InCallLogic.formatDuration(3600))
        assertEquals("1:01:01", InCallLogic.formatDuration(3661))
        assertEquals("10:00:00", InCallLogic.formatDuration(36000))
        assertEquals("23:59:59", InCallLogic.formatDuration(86399))
        assertEquals("100:00:00", InCallLogic.formatDuration(360000))
    }

    @Test
    fun formatDurationPreservesOriginalNegativeArithmetic() {
        // Frozen quirk: formatDuration does NOT coerce negatives (the
        // elapsedSeconds path already clamps, so the UI timer can never
        // reach this). -1s formats as "00:-1", -61s as "-1:-1".
        assertEquals("00:-1", InCallLogic.formatDuration(-1))
        assertEquals("-1:-1", InCallLogic.formatDuration(-61))
    }

    @Test
    fun elapsedSecondsComputesWholeSeconds() {
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 1000L, connectedAtMs = 1000L))
        assertEquals(1L, InCallLogic.elapsedSeconds(nowMs = 2000L, connectedAtMs = 1000L))
        assertEquals(61L, InCallLogic.elapsedSeconds(nowMs = 62_500L, connectedAtMs = 1000L))
        assertEquals(3600L, InCallLogic.elapsedSeconds(nowMs = 3_601_000L, connectedAtMs = 1000L))
    }

    @Test
    fun elapsedSecondsTruncatesSubSecondRemainder() {
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 1999L, connectedAtMs = 1000L))
        assertEquals(1L, InCallLogic.elapsedSeconds(nowMs = 2000L, connectedAtMs = 1000L))
        assertEquals(1L, InCallLogic.elapsedSeconds(nowMs = 2999L, connectedAtMs = 1000L))
    }

    @Test
    fun elapsedSecondsClampsNegativeDifferenceToZero() {
        // Clock skew / reconnect races must never show a negative timer.
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 500L, connectedAtMs = 1000L))
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 0L, connectedAtMs = 1000L))
    }

    @Test
    fun elapsedSecondsWithZeroConnectedAtYieldsZeroViaFacade() {
        // InCallLogic.elapsedSeconds delegates to the gated canonical
        // top-level form: a non-positive connect time yields 0 (the timer
        // composable additionally gates on ACTIVE/ON_HOLD via
        // shouldTickCallTimer, tested in the phase-overload test below).
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 10_000L, connectedAtMs = 0L))
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 0L, connectedAtMs = 0L))
        assertEquals(0L, InCallLogic.elapsedSeconds(nowMs = 10_000L, connectedAtMs = -5L))
    }

    @Test
    fun shouldTickCallTimerOnlyForActiveOrOnHoldWithConnectTime() {
        assertTrue(shouldTickCallTimer(CallPhase.ACTIVE, connectedAtMs = 1000L))
        assertTrue(shouldTickCallTimer(CallPhase.ON_HOLD, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(CallPhase.DIALING, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(CallPhase.RINGING, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(CallPhase.INCOMING, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(CallPhase.CONNECTING, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(CallPhase.ENDED, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(null, connectedAtMs = 1000L))
        assertFalse(shouldTickCallTimer(CallPhase.ACTIVE, connectedAtMs = 0L))
        assertFalse(shouldTickCallTimer(CallPhase.ON_HOLD, connectedAtMs = -1L))
        assertEquals(500L, CALL_TIMER_TICK_MS)
    }

    @Test
    fun elapsedSecondsPhaseOverloadGatesOnTimerPredicate() {
        // Canonical top-level overload takes (phase, connectedAtMs, nowMs):
        // 0 unless shouldTickCallTimer holds.
        assertEquals(
            61L,
            elapsedSeconds(phase = CallPhase.ACTIVE, connectedAtMs = 1000L, nowMs = 62_500L)
        )
        assertEquals(
            61L,
            elapsedSeconds(phase = CallPhase.ON_HOLD, connectedAtMs = 1000L, nowMs = 62_500L)
        )
        assertEquals(
            0L,
            elapsedSeconds(phase = CallPhase.DIALING, connectedAtMs = 1000L, nowMs = 62_500L)
        )
        assertEquals(
            0L,
            elapsedSeconds(phase = CallPhase.ACTIVE, connectedAtMs = 0L, nowMs = 62_500L)
        )
        assertEquals(
            0L,
            elapsedSeconds(phase = null, connectedAtMs = 1000L, nowMs = 62_500L)
        )
    }

    @Test
    fun monotonicElapsedBackwardWallJumpKeepsDisplayUnchanged() {
        // #606: stamp 5s after boot, wall connect at T=10s wall. At mono now
        // 25s the real elapsed is 20s; a backward wall jump (nowMs before the
        // wall connect moment) must not shrink the display.
        val normal = elapsedSeconds(
            connectedAtMs = 10_000L,
            connectedElapsedMs = 5_000L,
            nowMs = 25_000L,
            elapsedNowMs = 25_000L
        )
        val jumped = elapsedSeconds(
            connectedAtMs = 10_000L,
            connectedElapsedMs = 5_000L,
            nowMs = 5_000L,
            elapsedNowMs = 25_000L
        )
        assertEquals(20L, normal)
        assertEquals(20L, jumped)
        assertEquals(normal, jumped)
    }

    @Test
    fun monotonicElapsedForwardWallJumpUsesRealElapsedOnly() {
        // A forward wall jump must not inflate the display: only the monotonic
        // diff counts while the stamp is present.
        assertEquals(
            20L,
            elapsedSeconds(
                connectedAtMs = 10_000L,
                connectedElapsedMs = 5_000L,
                nowMs = 100_000L,
                elapsedNowMs = 25_000L
            )
        )
    }

    @Test
    fun monotonicElapsedFallbackToWallWhenNoStamp() {
        // Legacy/stampless call keeps exactly the old wall arithmetic.
        assertEquals(
            10L,
            elapsedSeconds(
                connectedAtMs = 10_000L,
                connectedElapsedMs = 0L,
                nowMs = 20_000L,
                elapsedNowMs = 20_000L
            )
        )
        assertEquals(
            0L,
            elapsedSeconds(
                connectedAtMs = 10_000L,
                connectedElapsedMs = 0L,
                nowMs = 5_000L,
                elapsedNowMs = 5_000L
            )
        )
    }

    @Test
    fun monotonicElapsedRebootedUptimeFallsBackToWall() {
        // Uptime reset: the monotonic now precedes the stamp, so the wall diff
        // runs instead of freezing at 0; negative skew still coerces to 0.
        assertEquals(
            10L,
            elapsedSeconds(
                connectedAtMs = 10_000L,
                connectedElapsedMs = 5_000L,
                nowMs = 20_000L,
                elapsedNowMs = 1_000L
            )
        )
        assertEquals(
            0L,
            elapsedSeconds(
                connectedAtMs = 10_000L,
                connectedElapsedMs = 5_000L,
                nowMs = 1_000L,
                elapsedNowMs = 4_999L
            )
        )
    }

    @Test
    fun monotonicElapsedNeverConnectedYieldsZero() {
        assertEquals(
            0L,
            elapsedSeconds(
                connectedAtMs = 0L,
                connectedElapsedMs = 5_000L,
                nowMs = 25_000L,
                elapsedNowMs = 25_000L
            )
        )
        assertEquals(
            0L,
            elapsedSeconds(
                connectedAtMs = -5L,
                connectedElapsedMs = 5_000L,
                nowMs = 25_000L,
                elapsedNowMs = 25_000L
            )
        )
    }

    @Test
    fun monotonicElapsedFacadeMemberDelegatesSameClockOrder() {
        // Pins the InCallLogic facade overload the timer composable calls:
        // member clock order (nowMs, connectedAtMs) plus stamp/elapsedNow.
        assertEquals(
            20L,
            InCallLogic.elapsedSeconds(
                nowMs = 25_000L,
                connectedAtMs = 10_000L,
                connectedElapsedMs = 5_000L,
                elapsedNowMs = 25_000L
            )
        )
        assertEquals(
            10L,
            InCallLogic.elapsedSeconds(
                nowMs = 20_000L,
                connectedAtMs = 10_000L,
                connectedElapsedMs = 0L,
                elapsedNowMs = 20_000L
            )
        )
    }

    // ---------------------------------------------------------------- stale-call guard

    @Test
    fun isCurrentCallAcceptsExactIdAndTransportMatch() {
        assertTrue(
            InCallLogic.isCurrentCall(
                expectedId = "call-1",
                expectedTransport = CallTransportType.SIP,
                actualId = "call-1",
                actualTransport = CallTransportType.SIP
            )
        )
        assertTrue(
            InCallLogic.isCurrentCall("call-2", CallTransportType.CELLULAR, "call-2", CallTransportType.CELLULAR)
        )
    }

    @Test
    fun isCurrentCallRejectsMismatchedId() {
        assertFalse(
            InCallLogic.isCurrentCall("call-1", CallTransportType.SIP, "call-2", CallTransportType.SIP)
        )
        assertFalse(
            InCallLogic.isCurrentCall("call-2", CallTransportType.CELLULAR, "call-1", CallTransportType.CELLULAR)
        )
        assertFalse(
            InCallLogic.isCurrentCall("Call-1", CallTransportType.SIP, "call-1", CallTransportType.SIP)
        )
    }

    @Test
    fun isCurrentCallRejectsMismatchedTransportWhenBothKnown() {
        assertFalse(
            InCallLogic.isCurrentCall("call-1", CallTransportType.SIP, "call-1", CallTransportType.CELLULAR)
        )
        assertFalse(
            InCallLogic.isCurrentCall("call-1", CallTransportType.CELLULAR, "call-1", CallTransportType.SIP)
        )
    }

    @Test
    fun isCurrentCallAllowsUnknownTransportOnEitherSideWhenIdsMatch() {
        // Transport guards only when both sides know it; a missing hint
        // must not block an otherwise exact id match.
        assertTrue(InCallLogic.isCurrentCall("call-1", null, "call-1", CallTransportType.SIP))
        assertTrue(InCallLogic.isCurrentCall("call-1", CallTransportType.SIP, "call-1", null))
        assertTrue(InCallLogic.isCurrentCall("call-1", null, "call-1", null))
    }

    @Test
    fun isCurrentCallRejectsBlankOrMissingIds() {
        val sip = CallTransportType.SIP
        assertFalse(InCallLogic.isCurrentCall("", sip, "call-1", sip))
        assertFalse(InCallLogic.isCurrentCall("   ", sip, "call-1", sip))
        assertFalse(InCallLogic.isCurrentCall(null, sip, "call-1", sip))
        assertFalse(InCallLogic.isCurrentCall("call-1", sip, "", sip))
        assertFalse(InCallLogic.isCurrentCall("call-1", sip, "   ", sip))
        assertFalse(InCallLogic.isCurrentCall("call-1", sip, null, sip))
        assertFalse(InCallLogic.isCurrentCall(null, null, null, null))
        assertFalse(InCallLogic.isCurrentCall("", null, "", null))
    }

    @Test
    fun callIdMatchesRequiresNonBlankExactEquality() {
        assertTrue(callIdMatches("call-1", "call-1"))
        assertFalse(callIdMatches("call-1", "call-2"))
        assertFalse(callIdMatches("Call-1", "call-1"))
        assertFalse(callIdMatches("", "call-1"))
        assertFalse(callIdMatches("   ", "call-1"))
        assertFalse(callIdMatches(null, "call-1"))
        assertFalse(callIdMatches("call-1", ""))
        assertFalse(callIdMatches("call-1", null))
        assertFalse(callIdMatches(null, null))
        assertFalse(callIdMatches("", ""))
    }

    @Test
    fun callIdentityMatchesUsesStrictTransportEquality() {
        // Canonical top-level identity is STRICT: transports must be exactly
        // equal (null equals only null). This deliberately differs from the
        // InCallLogic.isCurrentCall facade, where a null transport on either
        // side is a wildcard (see isCurrentCallAllowsUnknownTransport...).
        assertTrue(callIdentityMatches("call-1", CallTransportType.SIP, "call-1", CallTransportType.SIP))
        assertTrue(callIdentityMatches("call-1", null, "call-1", null))
        assertFalse(callIdentityMatches("call-1", null, "call-1", CallTransportType.SIP))
        assertFalse(callIdentityMatches("call-1", CallTransportType.SIP, "call-1", null))
        assertFalse(callIdentityMatches("call-1", CallTransportType.SIP, "call-1", CallTransportType.CELLULAR))
        assertFalse(callIdentityMatches("call-1", CallTransportType.SIP, "call-2", CallTransportType.SIP))
        assertFalse(callIdentityMatches("", CallTransportType.SIP, "call-1", CallTransportType.SIP))
        assertFalse(callIdentityMatches(null, null, "call-1", null))
    }

    @Test
    fun runIfCallMatchesOnlyRunsActionForCurrentCall() {
        var fired = false
        val matched = runIfCallMatches("call-1", CallTransportType.SIP, "call-1", CallTransportType.SIP) {
            fired = true
            "ran"
        }
        assertEquals("ran", matched)
        assertTrue(fired)

        fired = false
        val stale = runIfCallMatches("call-1", CallTransportType.SIP, "call-2", CallTransportType.SIP) {
            fired = true
            "ran"
        }
        assertNull(stale)
        assertFalse(fired)
    }

    @Test
    fun staleCallGuardCapturedFromCallMatchesOnlyThatCall() {
        val captured = unifiedCall(callId = "call-1", transportType = CallTransportType.SIP)
        val guard = StaleCallGuard(captured)
        assertEquals("call-1", guard.capturedCallId)
        assertEquals(CallTransportType.SIP, guard.capturedTransport)

        assertTrue(guard.matches(captured))
        assertTrue(guard.matches("call-1", CallTransportType.SIP))
        assertFalse(guard.matches("call-1", null)) // strict identity: null transport equals only null
        assertTrue(guard.matchesCallId("call-1")) // id-only by design
        assertFalse(guard.matches(unifiedCall(callId = "call-2")))
        assertFalse(guard.matches("call-1", CallTransportType.CELLULAR))
        assertFalse(guard.matches("call-2", CallTransportType.SIP))
        assertFalse(guard.matches(null as UnifiedCallInfo?))
        assertFalse(guard.matchesCallId(null))
        assertFalse(guard.matchesCallId(""))
        assertFalse(guard.matchesCallId("call-2"))
    }

    @Test
    fun staleCallGuardFromNullCallNeverMatches() {
        val guard = StaleCallGuard(null as UnifiedCallInfo?)
        assertNull(guard.capturedCallId)
        assertNull(guard.capturedTransport)
        assertFalse(guard.matches(unifiedCall()))
        assertFalse(guard.matches("call-1", CallTransportType.SIP))
        assertFalse(guard.matchesCallId("call-1"))

        val blankGuard = StaleCallGuard("", CallTransportType.SIP)
        assertFalse(blankGuard.matches("", CallTransportType.SIP))
        assertFalse(blankGuard.matchesCallId(""))
    }

    @Test
    fun staleCallGuardRunsActionOnlyWhileCapturedCallIsCurrent() {
        val guard = StaleCallGuard("call-1", CallTransportType.CELLULAR)
        var firedFor = ""

        assertFalse(guard.guard("call-2", CallTransportType.CELLULAR) { firedFor = "stale-id" })
        assertFalse(guard.guard("call-1", CallTransportType.SIP) { firedFor = "stale-transport" })
        assertFalse(guard.guard(null as UnifiedCallInfo?) { firedFor = "stale-null" })
        assertEquals("", firedFor)

        assertTrue(guard.guard("call-1", CallTransportType.CELLULAR) { firedFor = "current" })
        assertEquals("current", firedFor)

        val cellularCall = unifiedCall(callId = "call-1", transportType = CallTransportType.CELLULAR)
        assertTrue(guard.guard(cellularCall) { firedFor = "current-call" })
        assertEquals("current-call", firedFor)

        assertEquals("value", guard.runIfMatches("call-1", CallTransportType.CELLULAR) { "value" })
        assertNull(guard.runIfMatches("call-9", CallTransportType.CELLULAR) { "value" })
        assertNull(guard.runIfMatches(null as UnifiedCallInfo?) { "value" })
        assertEquals("value", guard.runIfMatches(cellularCall) { "value" })
        assertNull(
            guard.runIfMatches(unifiedCall(callId = "call-2", transportType = CallTransportType.CELLULAR)) { "value" }
        )
    }

    // ---------------------------------------------------------------- video stage / pulse / banners

    @Test
    fun showVideoStageRequiresSipWithSomeVideo() {
        assertTrue(
            InCallLogic.showVideoStage(
                transport = CallTransportType.SIP, phase = CallPhase.ACTIVE,
                localVideo = true, remoteVideo = false
            )
        )
        assertTrue(
            InCallLogic.showVideoStage(
                transport = CallTransportType.SIP, phase = CallPhase.ACTIVE,
                localVideo = false, remoteVideo = true
            )
        )
        assertTrue(
            InCallLogic.showVideoStage(
                transport = CallTransportType.SIP, phase = CallPhase.ACTIVE,
                localVideo = true, remoteVideo = true
            )
        )
    }

    @Test
    fun showVideoStageRejectsIncomingCellularAndAudiolessSipCalls() {
        assertFalse(
            InCallLogic.showVideoStage(
                transport = CallTransportType.SIP, phase = CallPhase.INCOMING,
                localVideo = true, remoteVideo = true
            )
        )
        assertFalse(
            InCallLogic.showVideoStage(
                transport = CallTransportType.CELLULAR, phase = CallPhase.ACTIVE,
                localVideo = true, remoteVideo = true
            )
        )
        assertFalse(
            InCallLogic.showVideoStage(
                transport = CallTransportType.SIP, phase = CallPhase.ACTIVE,
                localVideo = false, remoteVideo = false
            )
        )
    }

    @Test
    fun showVideoStageOnlyExcludesIncomingPhase() {
        for (phase in CallPhase.values()) {
            assertEquals(
                "phase $phase",
                phase != CallPhase.INCOMING,
                InCallLogic.showVideoStage(
                    transport = CallTransportType.SIP, phase = phase,
                    localVideo = false, remoteVideo = true
                )
            )
        }
    }

    @Test
    fun shouldShowVideoStageCallOverloadHandlesNullAndDelegates() {
        assertFalse(shouldShowVideoStage(null))
        assertTrue(shouldShowVideoStage(unifiedCall(localVideoEnabled = true)))
        assertTrue(shouldShowVideoStage(unifiedCall(remoteVideoEnabled = true)))
        assertFalse(shouldShowVideoStage(unifiedCall()))
        assertFalse(shouldShowVideoStage(unifiedCall(phase = CallPhase.INCOMING, localVideoEnabled = true)))
        assertFalse(
            InCallLogic.showVideoStage(
                unifiedCall(transportType = CallTransportType.CELLULAR, localVideoEnabled = true)
            )
        )
    }

    @Test
    fun localVideoPipRequiresStageAndLocalVideo() {
        assertTrue(shouldShowLocalVideoPip(showVideoStage = true, localVideoEnabled = true))
        assertFalse(shouldShowLocalVideoPip(showVideoStage = true, localVideoEnabled = false))
        assertFalse(shouldShowLocalVideoPip(showVideoStage = false, localVideoEnabled = true))
        assertFalse(shouldShowLocalVideoPip(showVideoStage = false, localVideoEnabled = false))

        assertFalse(shouldShowLocalVideoPip(null))
        assertTrue(shouldShowLocalVideoPip(unifiedCall(localVideoEnabled = true)))
        assertFalse(shouldShowLocalVideoPip(unifiedCall(remoteVideoEnabled = true)))
        assertFalse(shouldShowLocalVideoPip(unifiedCall(phase = CallPhase.INCOMING, localVideoEnabled = true)))
        assertFalse(
            shouldShowLocalVideoPip(
                unifiedCall(transportType = CallTransportType.CELLULAR, localVideoEnabled = true)
            )
        )
    }

    // ---------------------- video overlay: identity scrim + control auto-hide

    /** WCAG 2.x relative luminance of one 8-bit sRGB channel. */
    private fun channelLuminance(value: Int): Double {
        val c = value / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    /** WCAG 2.x relative luminance of an opaque sRGB color. */
    private fun relativeLuminance(r: Int, g: Int, b: Int): Double =
        0.2126 * channelLuminance(r) + 0.7152 * channelLuminance(g) + 0.0722 * channelLuminance(b)

    /** WCAG 2.x contrast ratio, symmetric in its arguments. */
    private fun contrastRatio(a: Double, b: Double): Double =
        (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)

    @Test
    fun headerScrimOnlyWhileVideoStageShows() {
        assertTrue(InCallLogic.headerOnVideoScrim(showVideoStage = true))
        assertFalse(InCallLogic.headerOnVideoScrim(showVideoStage = false))
        // It follows the stage predicate: SIP video ACTIVE is scrimmed ...
        assertTrue(
            headerOnVideoScrim(
                shouldShowVideoStage(
                    CallTransportType.SIP, CallPhase.ACTIVE,
                    localVideoEnabled = false, remoteVideoEnabled = true
                )
            )
        )
        // ... while an audio-only or a cellular-video call is not.
        assertFalse(
            headerOnVideoScrim(
                shouldShowVideoStage(CallTransportType.SIP, CallPhase.ACTIVE, false, false)
            )
        )
        assertFalse(
            headerOnVideoScrim(
                shouldShowVideoStage(CallTransportType.CELLULAR, CallPhase.ACTIVE, true, true)
            )
        )
    }

    @Test
    fun headerScrimAlphaKeepsWhiteTextReadableOverWhiteVideo() {
        // Worst case: a pure white video frame behind the scrim. The scrim is
        // black at VIDEO_HEADER_SCRIM_ALPHA, so the composited background is
        // (1 - alpha) * 255 on every channel and white text sits on top.
        val composited = ((1f - VIDEO_HEADER_SCRIM_ALPHA) * 255f).roundToInt()
        val white = relativeLuminance(255, 255, 255)
        val background = relativeLuminance(composited, composited, composited)
        val worstCase = contrastRatio(white, background)
        assertTrue(
            "white on scrim over white video is $worstCase:1, needs >= 4.5:1",
            worstCase >= 4.5
        )
        // Sanity: the calculation discriminates - a 50% scrim would fail.
        val halfScrim = relativeLuminance(128, 128, 128)
        assertTrue(contrastRatio(white, halfScrim) < 4.5)
    }

    @Test
    fun autoHideAppliesOnlyToVideoStageWithoutAccessibility() {
        assertTrue(InCallLogic.autoHideEligible(showVideoStage = true, a11yEnabled = false))
        assertFalse(InCallLogic.autoHideEligible(showVideoStage = true, a11yEnabled = true))
        assertFalse(InCallLogic.autoHideEligible(showVideoStage = false, a11yEnabled = false))
        assertFalse(InCallLogic.autoHideEligible(showVideoStage = false, a11yEnabled = true))
        // The idle delay is the 3s from the spec.
        assertEquals(3_000L, CONTROLS_AUTO_HIDE_MS)
    }

    @Test
    fun accessibilityDetectionHonoursTouchExplorationOrAnyService() {
        // TalkBack reports touch exploration; other services only isEnabled.
        assertTrue(
            InCallLogic.accessibilityEnabledForAutoHide(
                touchExplorationEnabled = true, accessibilityServiceEnabled = false
            )
        )
        assertTrue(
            InCallLogic.accessibilityEnabledForAutoHide(
                touchExplorationEnabled = false, accessibilityServiceEnabled = true
            )
        )
        assertTrue(
            InCallLogic.accessibilityEnabledForAutoHide(
                touchExplorationEnabled = true, accessibilityServiceEnabled = true
            )
        )
        assertFalse(
            InCallLogic.accessibilityEnabledForAutoHide(
                touchExplorationEnabled = false, accessibilityServiceEnabled = false
            )
        )
    }

    @Test
    fun controlsPanelVisibleFollowsTimerOnlyWhenAutoHideEligible() {
        // Not eligible (audio call, or any a11y aid): always visible.
        assertTrue(
            InCallLogic.controlsPanelVisible(
                showVideoStage = false, a11yEnabled = false, controlsVisible = false
            )
        )
        assertTrue(
            InCallLogic.controlsPanelVisible(
                showVideoStage = true, a11yEnabled = true, controlsVisible = false
            )
        )
        // Eligible: the interaction timer decides.
        assertTrue(
            InCallLogic.controlsPanelVisible(
                showVideoStage = true, a11yEnabled = false, controlsVisible = true
            )
        )
        assertFalse(
            InCallLogic.controlsPanelVisible(
                showVideoStage = true, a11yEnabled = false, controlsVisible = false
            )
        )
    }

    @Test
    fun controlsStayVisibleWhileKeypadOpenOrCallHeld() {
        // ccpump defect on #636: the deck must not hide (and strand the
        // keypad close control / Resume tile) while a mode is active.
        assertTrue(InCallLogic.autoHideSuppressedByMode(keypadVisible = true, callOnHold = false))
        assertTrue(InCallLogic.autoHideSuppressedByMode(keypadVisible = false, callOnHold = true))
        assertFalse(InCallLogic.autoHideSuppressedByMode(keypadVisible = false, callOnHold = false))
        // Even with the idle timer expired, an open keypad or a held call
        // keeps the panel composed on a video stage.
        assertTrue(
            InCallLogic.controlsPanelVisible(
                showVideoStage = true, a11yEnabled = false, controlsVisible = false,
                keypadVisible = true
            )
        )
        assertTrue(
            InCallLogic.controlsPanelVisible(
                showVideoStage = true, a11yEnabled = false, controlsVisible = false,
                callOnHold = true
            )
        )
        // Both modes closed: the timer hides the deck again.
        assertFalse(
            InCallLogic.controlsPanelVisible(
                showVideoStage = true, a11yEnabled = false, controlsVisible = false,
                keypadVisible = false, callOnHold = false
            )
        )
    }

    @Test
    fun remoteVideoSurfaceFollowsNegotiatedVideoAndHold() {
        // Issue #631 table: remote video on/off x hold on/off x recvonly.
        // recvonly is the row with local video off and remote video on; the
        // sendrecv row has both on; sendonly has only local on.
        val cases = buildList {
            for (remote in listOf(false, true)) {
                for (held in listOf(false, true)) {
                    for (local in listOf(false, true)) {
                        add(Triple(local, remote, held))
                    }
                }
            }
        }

        for ((local, remote, held) in cases) {
            val call = unifiedCall(
                phase = CallPhase.ACTIVE,
                localVideoEnabled = local,
                remoteVideoEnabled = remote,
                localHold = if (held) LocalHoldState.HELD else LocalHoldState.IDLE
            )
            val direction = when {
                local && remote -> "sendrecv"
                !local && remote -> "recvonly"
                local && !remote -> "sendonly"
                else -> "inactive"
            }
            val label = "$direction remote=$remote held=$held"
            val stage = shouldShowVideoStage(call)
            val active = remote && !held

            assertEquals("stage $label", local || remote, stage)
            assertEquals("remote active $label", active, remoteVideoActive(call))
            assertEquals("surface $label", stage && active, shouldShowRemoteVideoSurface(call))
            assertEquals("placeholder $label", stage && !active, shouldShowRemoteVideoOffPlaceholder(call))
        }
    }

    @Test
    fun remoteHoldAndPendingResumeKeepRemoteVideoHidden() {
        // Issue #631: a peer-initiated hold hides the picture even though the
        // negotiated remote video flag is still on.
        val remoteHeld = unifiedCall(remoteVideoEnabled = true, remoteHold = true)
        assertTrue(remoteHeld.isOnHold)
        assertFalse(remoteVideoActive(remoteHeld))
        assertFalse(shouldShowRemoteVideoSurface(remoteHeld))
        assertTrue(shouldShowRemoteVideoOffPlaceholder(remoteHeld))

        // A pending resume keeps the held display (no early publish), so the
        // picture stays hidden until resume is confirmed.
        val pendingResume = unifiedCall(
            remoteVideoEnabled = true,
            localHold = LocalHoldState.PENDING_RESUME
        )
        assertTrue(pendingResume.isOnHold)
        assertFalse(remoteVideoActive(pendingResume))

        // Confirmed resume brings the picture back.
        val resumed = unifiedCall(remoteVideoEnabled = true, localHold = LocalHoldState.IDLE)
        assertTrue(remoteVideoActive(resumed))
        assertTrue(shouldShowRemoteVideoSurface(resumed))
        assertFalse(shouldShowRemoteVideoOffPlaceholder(resumed))
    }

    @Test
    fun remoteVideoDerivationNullAndAudioOnlyCalls() {
        assertFalse(remoteVideoActive(null))
        assertFalse(shouldShowRemoteVideoSurface(null))
        assertFalse(shouldShowRemoteVideoOffPlaceholder(null))

        // Plain audio call: no video stage, so no "video is off" placeholder.
        val audioOnly = unifiedCall()
        assertFalse(shouldShowVideoStage(audioOnly))
        assertFalse(shouldShowRemoteVideoSurface(audioOnly))
        assertFalse(shouldShowRemoteVideoOffPlaceholder(audioOnly))

        // Incoming phase never shows the stage/placeholder.
        val incoming = unifiedCall(
            phase = CallPhase.INCOMING,
            localVideoEnabled = true,
            remoteVideoEnabled = true
        )
        assertFalse(shouldShowRemoteVideoSurface(incoming))
        assertFalse(shouldShowRemoteVideoOffPlaceholder(incoming))

        // Primitive form: recvonly remote picture is active until held.
        assertTrue(remoteVideoActive(remoteVideoEnabled = true, onHold = false))
        assertFalse(remoteVideoActive(remoteVideoEnabled = true, onHold = true))
        assertFalse(remoteVideoActive(remoteVideoEnabled = false, onHold = false))
    }

    @Test
    fun pulsingPhaseSetMatchesOriginalAvatarPulseSet() {
        assertEquals(
            setOf(CallPhase.DIALING, CallPhase.RINGING, CallPhase.INCOMING, CallPhase.CONNECTING),
            PULSING_PHASES
        )
        assertTrue(PROXIMITY_LOCK_PHASES.containsAll(PULSING_PHASES))
    }

    @Test
    fun isPulsingPhaseMatchesPulseSet() {
        for (phase in PULSING_PHASES) {
            assertTrue("$phase must pulse", InCallLogic.isPulsingPhase(phase))
        }
        for (phase in listOf(CallPhase.IDLE, CallPhase.ACTIVE, CallPhase.ON_HOLD, CallPhase.DISCONNECTING, CallPhase.ENDED)) {
            assertFalse("$phase must not pulse", InCallLogic.isPulsingPhase(phase))
        }
        // Canonical top-level forms additionally accept nulls.
        assertFalse(isPulsing(null as CallPhase?))
        assertFalse(isPulsing(null as UnifiedCallInfo?))
        assertTrue(isPulsing(unifiedCall(phase = CallPhase.RINGING)))
        assertFalse(isPulsing(unifiedCall(phase = CallPhase.ACTIVE)))
    }

    @Test
    fun incomingControlsVisibleOnlyForIncomingPhase() {
        assertTrue(isIncomingControlsVisible(CallPhase.INCOMING))
        assertFalse(isIncomingControlsVisible(CallPhase.ACTIVE))
        assertFalse(isIncomingControlsVisible(CallPhase.DIALING))
        assertFalse(isIncomingControlsVisible(CallPhase.ENDED))
        assertFalse(isIncomingControlsVisible(null))
    }

    @Test
    fun answerWithVideoRequiresIncomingSipVideoOffer() {
        assertTrue(
            shouldShowAnswerWithVideo(
                CallTransportType.SIP, CallPhase.INCOMING, incomingVideoOffer = true
            )
        )
        assertFalse(
            shouldShowAnswerWithVideo(
                CallTransportType.SIP, CallPhase.INCOMING, incomingVideoOffer = false
            )
        )
        assertFalse(
            shouldShowAnswerWithVideo(
                CallTransportType.CELLULAR, CallPhase.INCOMING, incomingVideoOffer = true
            )
        )
        assertFalse(
            shouldShowAnswerWithVideo(
                CallTransportType.SIP, CallPhase.ACTIVE, incomingVideoOffer = true
            )
        )
        assertFalse(shouldShowAnswerWithVideo(null, CallPhase.INCOMING, incomingVideoOffer = true))
        assertFalse(shouldShowAnswerWithVideo(CallTransportType.SIP, null, incomingVideoOffer = true))

        assertTrue(
            shouldShowAnswerWithVideo(
                unifiedCall(phase = CallPhase.INCOMING, incomingVideoOffer = true)
            )
        )
        assertFalse(shouldShowAnswerWithVideo(null))
        assertFalse(
            shouldShowAnswerWithVideo(
                unifiedCall(phase = CallPhase.INCOMING, incomingVideoOffer = false)
            )
        )
    }

    @Test
    fun incomingVideoUpgradeBannerRequiresActiveSipOffer() {
        assertTrue(
            shouldShowIncomingVideoUpgradeBanner(
                CallTransportType.SIP, CallPhase.ACTIVE, incomingVideoOffer = true
            )
        )
        assertFalse(
            shouldShowIncomingVideoUpgradeBanner(
                CallTransportType.SIP, CallPhase.ACTIVE, incomingVideoOffer = false
            )
        )
        assertFalse(
            shouldShowIncomingVideoUpgradeBanner(
                CallTransportType.SIP, CallPhase.INCOMING, incomingVideoOffer = true
            )
        )
        assertFalse(
            shouldShowIncomingVideoUpgradeBanner(
                CallTransportType.CELLULAR, CallPhase.ACTIVE, incomingVideoOffer = true
            )
        )
        assertFalse(
            shouldShowIncomingVideoUpgradeBanner(null, CallPhase.ACTIVE, incomingVideoOffer = true)
        )

        assertTrue(shouldShowIncomingVideoUpgradeBanner(unifiedCall(incomingVideoOffer = true)))
        assertFalse(shouldShowIncomingVideoUpgradeBanner(null))
        assertFalse(shouldShowIncomingVideoUpgradeBanner(unifiedCall(incomingVideoOffer = false)))
    }

    // Media item (b): camera/display failure banner.

    @Test
    fun videoFailureBannerRequiresLiveSipCallWithFailure() {
        assertTrue(
            shouldShowVideoFailureBanner(
                CallTransportType.SIP, CallPhase.ACTIVE, VideoFailure.CAMERA_NOT_WORKING
            )
        )
        assertTrue(
            shouldShowVideoFailureBanner(
                CallTransportType.SIP, CallPhase.DIALING, VideoFailure.UPGRADE_REJECTED
            )
        )
        assertFalse(shouldShowVideoFailureBanner(CallTransportType.SIP, CallPhase.ACTIVE, null))
        assertFalse(
            shouldShowVideoFailureBanner(
                CallTransportType.CELLULAR, CallPhase.ACTIVE, VideoFailure.CAMERA_NOT_WORKING
            )
        )
        assertFalse(
            shouldShowVideoFailureBanner(
                CallTransportType.SIP, CallPhase.ENDED, VideoFailure.VIDEO_DISPLAY_ERROR
            )
        )
        assertFalse(
            shouldShowVideoFailureBanner(
                CallTransportType.SIP, null, VideoFailure.CAMERA_NOT_WORKING
            )
        )

        assertFalse(shouldShowVideoFailureBanner(null))
        assertTrue(
            shouldShowVideoFailureBanner(
                unifiedCall().copy(videoFailure = VideoFailure.VIDEO_DISPLAY_ERROR)
            )
        )
        assertFalse(shouldShowVideoFailureBanner(unifiedCall()))
    }

    // ---------------------------------------------------------------- label / state references

    @Test
    fun audioRouteLabelResourcesAreStable() {
        assertEquals(R.string.audio_earpiece, AudioRoute.EARPIECE.labelRes)
        assertEquals(R.string.audio_speaker, AudioRoute.SPEAKER.labelRes)
        assertEquals(R.string.audio_bluetooth, AudioRoute.BLUETOOTH.labelRes)
        assertEquals(R.string.audio_headset, AudioRoute.WIRED_HEADSET.labelRes)
    }

    @Test
    fun callPhaseLabelResourcesAreStable() {
        // These back the secondary banner line and the timer fallback text.
        assertEquals(R.string.phase_ended, CallPhase.IDLE.labelRes)
        assertEquals(R.string.phase_dialing, CallPhase.DIALING.labelRes)
        assertEquals(R.string.phase_ringing, CallPhase.RINGING.labelRes)
        assertEquals(R.string.phase_incoming, CallPhase.INCOMING.labelRes)
        assertEquals(R.string.phase_connecting, CallPhase.CONNECTING.labelRes)
        assertEquals(R.string.phase_active, CallPhase.ACTIVE.labelRes)
        assertEquals(R.string.phase_on_hold, CallPhase.ON_HOLD.labelRes)
        assertEquals(R.string.phase_disconnecting, CallPhase.DISCONNECTING.labelRes)
        assertEquals(R.string.phase_ended, CallPhase.ENDED.labelRes)
    }

    @Test
    fun twoCallStateCarriesSecondaryForBanner() {
        val secondary = SecondaryCallInfo(
            callId = "secondary-1",
            transportType = CallTransportType.CELLULAR,
            remoteName = "Bob",
            remoteNumber = "+1 555 0100",
            phase = CallPhase.ON_HOLD,
            lineLabel = "SIM"
        )
        val state = UnifiedCallState(
            primaryCall = unifiedCall(),
            secondaryCall = secondary
        )
        assertEquals(secondary, state.secondaryCall)
        assertEquals("secondary-1", state.secondaryCall?.callId)
        assertTrue(state.hasActiveCall)

        val noSecondary = UnifiedCallState(primaryCall = unifiedCall(), secondaryCall = null)
        assertNull(noSecondary.secondaryCall)

        val empty = UnifiedCallState()
        assertNull(empty.primaryCall)
        assertNull(empty.secondaryCall)
        assertFalse(empty.hasActiveCall)
    }

    // ------------------------------------------------- issue #60 S1 recording

    @Test
    fun recordingTileEnabled_activeSipAllGates_true() {
        assertTrue(
            recordingTileEnabled(
                transportType = CallTransportType.SIP,
                phase = CallPhase.ACTIVE,
                isConference = false,
                consentGiven = true,
                engineSupports = true,
                recordAudioGranted = true
            )
        )
        assertTrue(recordingTileEnabled(unifiedCall(), consentGiven = true, engineSupports = true, recordAudioGranted = true))
    }

    @Test
    fun recordingTileEnabled_eachGateOff_false() {
        // Primitive form: every single gate off disables the tile.
        assertFalse(recordingTileEnabled(CallTransportType.CELLULAR, CallPhase.ACTIVE, false, true, true, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, CallPhase.ON_HOLD, false, true, true, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, CallPhase.INCOMING, false, true, true, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, CallPhase.ACTIVE, true, true, true, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, CallPhase.ACTIVE, false, false, true, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, CallPhase.ACTIVE, false, true, false, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, CallPhase.ACTIVE, false, true, true, false))
        assertFalse(recordingTileEnabled(null, CallPhase.ACTIVE, false, true, true, true))
        assertFalse(recordingTileEnabled(CallTransportType.SIP, null, false, true, true, true))
    }

    @Test
    fun recordingTileEnabled_callOverloadGatesAndNull_false() {
        assertFalse(recordingTileEnabled(null, consentGiven = true, engineSupports = true, recordAudioGranted = true))
        assertFalse(
            recordingTileEnabled(
                unifiedCall(transportType = CallTransportType.CELLULAR),
                consentGiven = true, engineSupports = true, recordAudioGranted = true
            )
        )
        assertFalse(
            recordingTileEnabled(
                unifiedCall(phase = CallPhase.ON_HOLD),
                consentGiven = true, engineSupports = true, recordAudioGranted = true
            )
        )
        assertFalse(
            recordingTileEnabled(
                unifiedCall(isConference = true),
                consentGiven = true, engineSupports = true, recordAudioGranted = true
            )
        )
        assertFalse(recordingTileEnabled(unifiedCall(), consentGiven = false, engineSupports = true, recordAudioGranted = true))
        assertFalse(recordingTileEnabled(unifiedCall(), consentGiven = true, engineSupports = false, recordAudioGranted = true))
        assertFalse(recordingTileEnabled(unifiedCall(), consentGiven = true, engineSupports = true, recordAudioGranted = false))
    }

    // ------------------------------------------------- issue #59 conference summary

    @Test
    fun conferenceParticipantSummary_countsOnlyLiveLegs() {
        val call = unifiedCall(isConference = true).copy(
            conferenceLegs = listOf(
                ConferenceLeg(callId = "leg-1", ended = false),
                ConferenceLeg(callId = "leg-2", ended = true),
                ConferenceLeg(callId = "leg-3", ended = false)
            )
        )
        assertEquals(ConferenceParticipantSummary(liveCount = 2), conferenceParticipantSummary(call))
        assertEquals(2, conferenceParticipantSummary(call)?.liveCount)
    }

    @Test
    fun conferenceParticipantSummary_allLegsEnded_stillReturnsZeroLiveCount() {
        val call = unifiedCall(isConference = true).copy(
            conferenceLegs = listOf(
                ConferenceLeg(callId = "leg-1", ended = true),
                ConferenceLeg(callId = "leg-2", ended = true)
            )
        )
        val summary = conferenceParticipantSummary(call)
        assertEquals(ConferenceParticipantSummary(liveCount = 0), summary)
        assertEquals(0, summary?.liveCount)
    }

    @Test
    fun conferenceParticipantSummary_conferenceWithEmptyLegs_isNull() {
        val call = unifiedCall(isConference = true).copy(conferenceLegs = emptyList())
        assertNull(conferenceParticipantSummary(call))
    }

    @Test
    fun conferenceParticipantSummary_nonConferenceWithLegs_isNull() {
        val call = unifiedCall(isConference = false).copy(
            conferenceLegs = listOf(ConferenceLeg(callId = "leg-1", ended = false))
        )
        assertNull(conferenceParticipantSummary(call))
    }

    @Test
    fun conferenceParticipantSummary_nullCall_isNull() {
        assertNull(conferenceParticipantSummary(null))
    }

    // ------------------------------------------------- issue #59 participant controls

    private fun secondaryInfo(callId: String, remoteName: String, remoteNumber: String) =
        SecondaryCallInfo(
            callId = callId,
            transportType = CallTransportType.SIP,
            remoteName = remoteName,
            remoteNumber = remoteNumber,
            phase = CallPhase.ACTIVE,
            lineLabel = "Office SIP",
        )

    @Test
    fun conferenceParticipantControls_resolveLabelsAndEndEligibility() {
        val primary = unifiedCall(remoteName = "Alice", remoteNumber = "+1555000101")
        val call = primary.copy(
            isConference = true,
            conferenceLegs = listOf(
                ConferenceLeg(callId = primary.callId, ended = false),
                ConferenceLeg(callId = "leg-2", ended = true),
            ),
        )
        val secondary = secondaryInfo("leg-2", "Bob", "+1555000102")

        val controls = conferenceParticipantControls(call, secondary)

        assertEquals(2, controls.size)
        assertEquals(
            ConferenceParticipantControl(primary.callId, "Alice", canEnd = true),
            controls[0],
        )
        assertEquals(
            ConferenceParticipantControl("leg-2", "Bob", canEnd = false),
            controls[1],
        )
    }

    @Test
    fun conferenceParticipantControls_fallBackToNumberThenNullLabel() {
        val primary = unifiedCall(remoteName = "", remoteNumber = "+1555000101")
        val call = primary.copy(
            isConference = true,
            conferenceLegs = listOf(
                ConferenceLeg(callId = primary.callId, ended = false),
                ConferenceLeg(callId = "leg-2", ended = false),
                ConferenceLeg(callId = "leg-3", ended = false),
            ),
        )
        val secondary = secondaryInfo("leg-2", "", "+1555000102")

        val controls = conferenceParticipantControls(call, secondary)

        assertEquals("+1555000101", controls[0].label)
        assertEquals("+1555000102", controls[1].label)
        // No snapshot knows leg-3: label stays null (UI shows localized Unknown).
        assertNull(controls[2].label)
        assertTrue(controls.all { it.canEnd })
    }

    @Test
    fun conferenceParticipantControls_emptyForNonConferenceAndMissingLegs() {
        assertTrue(conferenceParticipantControls(null, null).isEmpty())
        assertTrue(conferenceParticipantControls(unifiedCall(), null).isEmpty())
        val legLess = unifiedCall().copy(isConference = true, conferenceLegs = emptyList())
        assertTrue(conferenceParticipantControls(legLess, null).isEmpty())
    }

    // ------------------------------------------------- issue #57 hold/resume tile

    @Test
    fun holdResumeTileEnabledForActiveAndConfirmedHeldSipCalls() {
        // Issue #57: the tile is one toggle — enabled to hold while ACTIVE,
        // and enabled again (not dimmed by canHold=false) to resume once HELD.
        val active = unifiedCall(phase = CallPhase.ACTIVE)
        assertTrue(active.canHold)
        assertFalse(active.canResume)
        assertTrue(active.canToggleHold)

        val held = unifiedCall(phase = CallPhase.ON_HOLD)
            .copy(localHold = LocalHoldState.HELD)
        assertTrue(held.isOnHold)
        assertFalse(held.canHold)
        assertTrue(held.canResume)
        assertTrue(held.canToggleHold)
    }

    @Test
    fun holdResumeTileDisabledWhileHoldOrResumePending() {
        // Single-fire: while a request awaits confirmation the tile is
        // disabled, so rapid taps cannot issue a second peer hold/resume.
        val pendingHold = unifiedCall(phase = CallPhase.ACTIVE)
            .copy(localHold = LocalHoldState.PENDING_HOLD)
        assertTrue(pendingHold.holdPending)
        assertFalse(pendingHold.canToggleHold)

        val pendingResume = unifiedCall(phase = CallPhase.ON_HOLD)
            .copy(localHold = LocalHoldState.PENDING_RESUME)
        assertTrue(pendingResume.holdPending)
        assertTrue(pendingResume.isOnHold)
        assertFalse(pendingResume.canToggleHold)
    }

    @Test
    fun holdResumeTileDisabledForEndedUncertainAndRemoteHeldSipCalls() {
        val endedHeld = unifiedCall(phase = CallPhase.ENDED)
            .copy(localHold = LocalHoldState.HELD)
        assertFalse(endedHeld.canToggleHold)

        val uncertainOnHold = unifiedCall(phase = CallPhase.ON_HOLD)
            .copy(localHold = LocalHoldState.UNCERTAIN)
        assertTrue(uncertainOnHold.isOnHold)
        assertFalse(uncertainOnHold.canToggleHold)

        // Remote hold is the peer's state, not locally resumable.
        val remoteHeld = unifiedCall(phase = CallPhase.ON_HOLD)
            .copy(remoteHold = true)
        assertTrue(remoteHeld.isOnHold)
        assertFalse(remoteHeld.canToggleHold)
    }

    @Test
    fun holdResumeTileForCellularFollowsCapabilityGate() {
        // Cellular has no SIP canResume; resume rides the Telecom capability
        // gate (canHold), which must keep a held cellular tile enabled.
        val heldCellular = unifiedCall(
            transportType = CallTransportType.CELLULAR,
            phase = CallPhase.ON_HOLD
        ).copy(localHold = LocalHoldState.HELD)
        assertFalse(heldCellular.canResume)
        assertTrue(heldCellular.canToggleHold)

        assertFalse(heldCellular.copy(engineCanHold = false).canToggleHold)
    }
}
