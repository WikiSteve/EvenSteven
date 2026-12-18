package org.evensteven.phone.sip.baresip

import org.evensteven.phone.data.SipAccountRecords
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.sip.SipEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BaresipSipEngineTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account(
        id: String = "acc-1",
        transport: SipTransport = SipTransport.TLS,
        media: SipMediaEncryption = SipMediaEncryption.SRTP,
        mandatory: Boolean = true,
        enabled: Boolean = true,
        username: String = "alice",
    ) = SipAccount(
        id = id,
        displayName = "Alice",
        username = username,
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = transport,
        mediaEncryption = media,
        mediaEncryptionMandatory = mandatory,
        enabled = enabled,
    )

    private fun startCall(mandatory: Boolean = true): String {
        engine.syncAccounts(listOf(account(mandatory = mandatory)))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        return key!!
    }

    // ------------------------------------------------------------ accounts

    @Test
    fun mapsRealSipAccountIdUriAndAuthUser() {
        engine.syncAccounts(listOf(account(id = "real-account-id-42")))
        val native = port.added.single()
        assertEquals("real-account-id-42", native.id)
        assertEquals("sip:alice@example.com", native.uri)
        assertEquals("alice", native.authUser)
        assertEquals(listOf("real-account-id-42" to false), port.registered)
        assertEquals(
            AccountStatus("real-account-id-42", RegistrationState.REGISTERING),
            listener.registrations.last(),
        )
    }

    @Test
    fun damagedStoredLineDoesNotRegisterAlongsideHealthyLine() {
        val records = SipAccountRecords.decode(
            """[
                {"id":"bad","username":"alice","password":"","domain":"example.invalid","transport":"unknown"},
                {"id":"good","username":"bob","password":"","domain":"example.invalid","transport":"TLS"}
            ]"""
        )
        engine.syncAccounts(records.accounts)
        assertEquals(listOf("good"), port.added.map { it.id })
        assertEquals(listOf("good" to false), port.registered)
    }

    @Test
    fun unchangedAccountIsNotReadded() {
        engine.syncAccounts(listOf(account()))
        engine.syncAccounts(listOf(account()))
        assertEquals(1, port.added.size)
        assertEquals(1, port.registered.size)
        assertTrue(port.updated.isEmpty())
    }

    @Test
    fun changedAccountIsUpdated() {
        engine.syncAccounts(listOf(account()))
        engine.syncAccounts(listOf(account(username = "bob")))
        assertEquals(1, port.updated.size)
        assertEquals("sip:bob@example.com", port.updated.single().uri)
        assertEquals(2, port.registered.size)
    }

    @Test
    fun missingOrDisabledAccountIsRemoved() {
        engine.syncAccounts(listOf(account(), account(id = "acc-2")))
        engine.syncAccounts(listOf(account()))
        assertEquals(listOf("acc-2"), port.removed)
        engine.syncAccounts(listOf(account(enabled = false)))
        assertTrue("acc-1" in port.removed)
    }

    // ----------------------------------------------------- fail-closed policy

    @Test
    fun mandatoryEncryptionUnavailableFailsClosed() {
        port.caps = port.caps.copy(srtp = false)
        engine.syncAccounts(listOf(account()))
        assertTrue(port.added.isEmpty())
        assertTrue(port.registered.isEmpty())
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertTrue(status.detail.contains("refusing unencrypted fallback"))
    }

    @Test
    fun mandatoryEncryptionWithNoneMediaIsRejected() {
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.NONE, mandatory = true)))
        assertTrue(port.added.isEmpty())
        assertTrue(listener.registrations.last().detail.contains("media encryption is NONE"))
    }

    @Test
    fun mandatoryEncryptionRequiresTlsSignalling() {
        engine.syncAccounts(listOf(account(transport = SipTransport.UDP, mandatory = true)))
        assertTrue(port.added.isEmpty())
        assertTrue(listener.registrations.last().detail.contains("requires TLS"))
    }

    @Test
    fun missingTlsCapabilityFailsClosed() {
        port.caps = port.caps.copy(tls = false)
        engine.syncAccounts(listOf(account()))
        assertTrue(port.added.isEmpty())
        assertTrue(listener.registrations.last().detail.contains("refusing plaintext signalling"))
    }

    @Test
    fun eachMediaEncryptionCapabilityIsCheckedSeparately() {
        port.caps = port.caps.copy(dtls = false, zrtp = false)
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.DTLS)))
        assertTrue(port.added.isEmpty())
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.ZRTP)))
        assertTrue(port.added.isEmpty())
        port.caps = port.caps.copy(dtls = true, zrtp = true)
        engine.syncAccounts(listOf(account(id = "dtls-acc", media = SipMediaEncryption.DTLS)))
        engine.syncAccounts(listOf(account(id = "zrtp-acc", media = SipMediaEncryption.ZRTP)))
        assertEquals(2, port.added.size)
    }

    @Test
    fun explicitPlaintextOptOutIsAllowedAndLogged() {
        engine.syncAccounts(
            listOf(account(transport = SipTransport.UDP, media = SipMediaEncryption.NONE, mandatory = false)),
        )
        assertEquals(1, port.added.size)
        assertTrue(listener.logs.any { it.contains("without encryption") })
    }

    // ------------------------------------------------- signaling route (issue #51)

    @Test
    fun relayRequiredAccountIsRefusedBeforePort() {
        engine.syncAccounts(
            listOf(
                account().copy(
                    useEmbeddedTailscale = true,
                    domain = "relay-sentinel.example",
                    password = "SECRET_PW_RELAY",
                )
            ),
        )
        // No direct request after relay failure: the port never sees the account.
        assertTrue(port.added.isEmpty())
        assertTrue(port.registered.isEmpty())
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertTrue(status.detail.contains("useEmbeddedTailscale"))
        assertTrue(listener.logs.any { it.contains("useEmbeddedTailscale") })
        assertTrue(listener.logs.none { it.contains("relay-sentinel") || it.contains("SECRET_PW_RELAY") })
        assertFalse(status.detail.contains("relay-sentinel") || status.detail.contains("SECRET_PW_RELAY"))
    }

    @Test
    fun relayRequirementAppearingOnUpdateRemovesExistingAccount() {
        engine.syncAccounts(listOf(account()))
        assertEquals(1, port.added.size)
        engine.syncAccounts(listOf(account().copy(useEmbeddedTailscale = true)))
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, port.added.size)
        assertEquals(1, port.registered.size)
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
    }

    @Test
    fun conflictingEmbeddedAndFieldPortsAreRefusedBeforePort() {
        engine.syncAccounts(
            listOf(account().copy(domain = "conflict-sentinel.example:5070", port = 5080)),
        )
        assertTrue(port.added.isEmpty())
        assertTrue(port.registered.isEmpty())
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertTrue(status.detail.contains("port") && status.detail.contains("domain"))
        assertTrue(listener.logs.none { it.contains("conflict-sentinel") })
        assertFalse(status.detail.contains("conflict-sentinel"))
    }

    @Test
    fun descriptorRouteFieldsAreCapturedByPortForNormalAccount() {
        engine.syncAccounts(
            listOf(account().copy(outboundProxy = "proxy.example.com:5090", port = 5090)),
        )
        val native = port.added.single()
        assertEquals("proxy.example.com", native.routeHostBare)
        assertEquals(5090, native.routePort)
        assertEquals("proxy.example.com", native.tlsServerName)
        assertFalse(native.requiresRelay)
        assertEquals(SipTransport.TLS, native.transport)
        // Identity URI and the raw stored fields keep their previous meaning.
        assertEquals("sip:alice@example.com", native.uri)
        assertEquals("proxy.example.com:5090", native.outboundProxy)
        assertEquals(5090, native.port)
    }

    @Test
    fun ipv6RouteIsCarriedInBaresipPortContract() {
        engine.syncAccounts(listOf(account().copy(domain = "[2001:db8::1]", port = 5061)))
        val native = port.added.single()
        assertEquals("2001:db8::1", native.routeHostBare)
        assertEquals(5061, native.routePort)
        assertEquals("2001:db8::1", native.tlsServerName)
        assertFalse(native.requiresRelay)
    }

    @Test
    fun attributionLogNamesDroppedFieldWithoutDomainOrPasswordValues() {
        engine.syncAccounts(
            listOf(
                account().copy(
                    domain = "attribution-sentinel.example",
                    password = "SECRET_PW_ATTR",
                )
            ),
        )
        assertEquals(1, port.added.size)
        assertTrue(listener.logs.any { it.contains("displayName") })
        assertTrue(
            listener.logs.none {
                it.contains("attribution-sentinel") || it.contains("SECRET_PW_ATTR")
            }
        )
    }

    @Test
    fun socks5RequiredAccountIsRefusedBeforePortWithoutLeakingProxyValues() {
        engine.syncAccounts(
            listOf(
                account().copy(
                    signalingProxyType = SignalingProxyType.SOCKS5,
                    signalingProxyHost = "socks-sentinel.example",
                    signalingProxyPort = 1080,
                    signalingProxyUsername = "SOCKS_USER_SENTINEL",
                    signalingProxyPassword = "SOCKS_PASS_SENTINEL",
                    signalingProxyAuthRequired = true,
                )
            ),
        )
        // Required proxy with no dialer refuses: never direct, port never called.
        assertTrue(port.added.isEmpty())
        assertTrue(port.updated.isEmpty())
        assertTrue(port.registered.isEmpty())
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertTrue(status.detail.contains("SOCKS5"))
        assertTrue(status.detail.contains("signalingProxyType"))
        assertTrue(listener.logs.any { it.contains("SOCKS5") && it.contains("signalingProxyType") })
        // DiagnosticPrivacy-style sentinel check: no proxy host/user/pass in
        // any log line or in the registration detail.
        assertTrue(
            listener.logs.none {
                it.contains("socks-sentinel") ||
                    it.contains("SOCKS_USER_SENTINEL") ||
                    it.contains("SOCKS_PASS_SENTINEL")
            }
        )
        assertFalse(
            status.detail.contains("socks-sentinel") ||
                status.detail.contains("SOCKS_USER_SENTINEL") ||
                status.detail.contains("SOCKS_PASS_SENTINEL")
        )
    }

    @Test
    fun socks5RequirementAppearingOnUpdateRemovesExistingAccount() {
        engine.syncAccounts(listOf(account()))
        assertEquals(1, port.added.size)
        engine.syncAccounts(
            listOf(
                account().copy(
                    signalingProxyType = SignalingProxyType.SOCKS5,
                    signalingProxyHost = "socks.example",
                    signalingProxyUsername = "socks-user",
                    signalingProxyPassword = "SOCKS_PASS_SENTINEL",
                    signalingProxyAuthRequired = true,
                )
            ),
        )
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, port.added.size)
        assertEquals(1, port.registered.size)
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertTrue(listener.logs.none { it.contains("SOCKS_PASS_SENTINEL") })
    }

    // -------------------------------------------- media relay (issue #53)

    @Test
    fun relayOnlyAccountIsRefusedBeforePortWithoutLeakingValues() {
        assertFalse(port.caps.turnRelay)
        engine.syncAccounts(
            listOf(
                account().copy(
                    mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
                    domain = "relay-only-sentinel.example",
                    password = "SECRET_PW_RELAY_ONLY",
                )
            ),
        )
        // No TURN surface exists: refuse, never direct, port never called
        // with the account (no add/update/register).
        assertTrue(port.added.isEmpty())
        assertTrue(port.updated.isEmpty())
        assertTrue(port.registered.isEmpty())
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertTrue(status.detail.contains("cannot restrict media to relay"))
        assertTrue(status.detail.contains("refusing direct fallback"))
        assertTrue(status.detail.contains("mediaRelayPolicy"))
        assertTrue(listener.logs.any { it.contains("mediaRelayPolicy") })
        assertTrue(
            listener.logs.none {
                it.contains("relay-only-sentinel") || it.contains("SECRET_PW_RELAY_ONLY")
            }
        )
        assertFalse(
            status.detail.contains("relay-only-sentinel") ||
                status.detail.contains("SECRET_PW_RELAY_ONLY")
        )
    }

    @Test
    fun relayOnlyRequirementAppearingOnUpdateRemovesExistingAccount() {
        engine.syncAccounts(listOf(account()))
        assertEquals(1, port.added.size)
        engine.syncAccounts(
            listOf(account().copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY)),
        )
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, port.added.size)
        assertEquals(1, port.registered.size)
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
    }

    @Test
    fun offAndRelayPreferredPassValidationAndReachPortStaged() {
        engine.syncAccounts(
            listOf(
                account(id = "acc-1"),
                account(id = "acc-2").copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED),
            )
        )
        assertEquals(2, port.added.size)
        assertEquals(MediaRelayPolicy.OFF, port.added[0].mediaRelayPolicy)
        assertEquals(MediaRelayPolicy.RELAY_PREFERRED, port.added[1].mediaRelayPolicy)
        assertEquals(2, port.registered.size)
        assertTrue(listener.registrations.none { it.state == RegistrationState.ERROR })
    }

    @Test
    fun relayOnlyPassesValidationWhenBuildClaimsTurnRelay() {
        // Staged boundary only: a build claiming turnRelay lets the account
        // reach the port carrying the policy; no native TURN exists yet.
        port.caps = port.caps.copy(turnRelay = true)
        engine.syncAccounts(
            listOf(account().copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY)),
        )
        assertEquals(1, port.added.size)
        assertEquals(MediaRelayPolicy.RELAY_ONLY, port.added.single().mediaRelayPolicy)
    }

    @Test
    fun endedCallCannotRerouteTheNextCall() {
        val ended = startCall()
        assertTrue(engine.hangup(ended))
        port.nextCallId = "call-2"
        val active = engine.makeCall("acc-1", "sip:carol@example.com")!!
        engine.setAudioRoute(active, AudioRoute.EARPIECE)

        engine.setAudioRoute(ended, AudioRoute.SPEAKER)

        assertEquals(listOf(AudioRoute.EARPIECE), port.routesSet)
        assertEquals(AudioRoute.EARPIECE, engine.currentRoute(active))
    }

    private fun duringRouteLookup(callback: () -> Unit) {
        engine = BaresipSipEngine(object : BaresipNativePort by port {
            override fun availableRoutes(): Set<AudioRoute> {
                callback()
                return port.availableRoutes()
            }
        }, listener)
    }

    @Test
    fun callEndingDuringLookupCannotRerouteAnotherCall() {
        duringRouteLookup { port.emitCallEnded("call-1", port.epochOf("call-1"), "normal") }
        val first = startCall()
        port.nextCallId = "call-2"
        val other = engine.makeCall("acc-1", "sip:carol@example.com")!!

        engine.setAudioRoute(first, AudioRoute.SPEAKER)

        assertFalse(engine.hasCall(first))
        assertTrue(engine.hasCall(other))
        assertTrue(port.routesSet.isEmpty())
    }

    @Test
    fun endingAnotherCallDuringLookupPreservesTargetRouteChange() {
        duringRouteLookup { port.emitCallEnded("call-2", port.epochOf("call-2"), "normal") }
        val target = startCall()
        port.nextCallId = "call-2"
        val other = engine.makeCall("acc-1", "sip:carol@example.com")!!

        engine.setAudioRoute(target, AudioRoute.SPEAKER)

        assertFalse(engine.hasCall(other))
        assertEquals(listOf(AudioRoute.SPEAKER), port.routesSet)
    }

    @Test
    fun replacementWithSameNativeIdCannotInheritRouteChange() {
        var replacement: String? = null
        duringRouteLookup {
            port.emitCallEnded("call-1", port.epochOf("call-1"), "normal")
            // #45 F3: a recycled native id binds a new logical key, so the old
            // app handle can never inherit the replacement's state.
            port.nextCallId = "call-1"
            replacement = engine.makeCall("acc-1", "sip:bob@example.com")
        }
        val first = startCall()

        engine.setAudioRoute(first, AudioRoute.SPEAKER)

        assertFalse(engine.hasCall(first))
        assertNotNull(replacement)
        assertTrue(engine.hasCall(replacement!!))
        assertTrue(port.routesSet.isEmpty())
    }

    @Test
    fun unknownCallCannotReadTheGlobalRoute() {
        startCall()
        engine.setAudioRoute(null, AudioRoute.SPEAKER)
        assertEquals(AudioRoute.SPEAKER, engine.currentRoute(null))
        assertNull(engine.currentRoute("unknown"))
    }

    @Test
    fun unavailableRouteIsNotApplied() {
        port.routes = setOf(AudioRoute.EARPIECE)
        val key = startCall()
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertTrue(port.routesSet.isEmpty())
        assertTrue(listener.logs.any { it.contains("is not available") })
    }

    @Test
    fun unavailableRoutePublishesUnknownConfirmationAndKeepsTheLogByteForByte() {
        port.routes = setOf(AudioRoute.EARPIECE)
        val key = startCall()

        engine.setAudioRoute(key, AudioRoute.SPEAKER)

        assertEquals(listOf("$key:SPEAKER:null:null"), listener.audioRouteReports)
        assertEquals(
            "evensteven: Audio route SPEAKER: unavailable (is not available); " +
                "no playback device available, route unchanged; playback=null, capture=null, " +
                "state=UNAVAILABLE",
            listener.logs.last()
        )
    }

    @Test
    fun endedCallCannotPublishARouteReport() {
        val ended = startCall()
        assertTrue(engine.hangup(ended))

        engine.setAudioRoute(ended, AudioRoute.SPEAKER)

        assertTrue(listener.audioRouteReports.isEmpty())
    }

    @Test
    fun replacementDuringUnavailableRouteLookupCannotReceiveStaleReport() {
        port.routes = setOf(AudioRoute.EARPIECE)
        var replacement: String? = null
        port.availableRoutesHook = {
            port.availableRoutesHook = null
            port.emitCallEnded("call-1", port.epochOf("call-1"), "normal")
            // #45 F3: a recycled native id binds a new logical key, so the old
            // app handle can never inherit the replacement's state.
            port.nextCallId = "call-1"
            replacement = engine.makeCall("acc-1", "sip:bob@example.com")
        }
        val first = startCall()
        listener.audioRouteReports.clear()

        engine.setAudioRoute(first, AudioRoute.SPEAKER)

        assertFalse(engine.hasCall(first))
        assertNotNull(replacement)
        assertTrue(engine.hasCall(replacement!!))
        assertTrue("stale unavailable report must not be published for the replaced call", listener.audioRouteReports.isEmpty())
        assertTrue(port.routesSet.isEmpty())
    }

    // #178 defect 3: a teardown that begins during the unavailable-route
    // lookup and is refused/restored rebinds the same entry object, so
    // identity alone passes; the teardown generation must still refuse
    // the publish for the incarnation that entered teardown.
    @Test
    fun teardownAndRestoreDuringUnavailableRouteLookupCannotPublish() {
        port.routes = setOf(AudioRoute.EARPIECE)
        val first = startCall()
        listener.audioRouteReports.clear()
        port.hangupResult = BaresipNativePort.Result.Error(1, "failed")
        port.availableRoutesHook = {
            port.availableRoutesHook = null
            // Refused hangup: beginTeardown + finishTeardown restore the
            // same entry (terminating reset) before setAudioRoute resumes.
            assertFalse(engine.hangup(first))
        }

        engine.setAudioRoute(first, AudioRoute.SPEAKER)

        assertTrue(engine.hasCall(first))
        assertTrue("unavailable report must not be published after teardown began", listener.audioRouteReports.isEmpty())
        assertTrue(port.routesSet.isEmpty())
    }

    @Test
    fun availableRouteIsApplied() {
        val key = startCall()
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertEquals(listOf(AudioRoute.SPEAKER), port.routesSet)
        assertEquals(AudioRoute.SPEAKER, engine.currentRoute(key))
    }

    @Test
    fun successfulRouteApplicationDoesNotFabricateAConfirmation() {
        val key = startCall()

        engine.setAudioRoute(key, AudioRoute.SPEAKER)

        assertEquals(listOf(AudioRoute.SPEAKER), port.routesSet)
        // Result.Ok carries no route class; only an actual route event may confirm.
        assertTrue(listener.audioRouteReports.isEmpty())
    }

    // --------------------------------------------------------------- calls

    private fun ring(id: String = "acc-1", key: String = "pending") {
        port.emitIncomingCall(key, port.epochOf(key), id, "101", "Bob")
    }

    @Test
    fun nativeUpdateRefusalWithdrawsPendingCallAndRejectsStaleRegistration() {
        engine.syncAccounts(listOf(account()))
        val previous = port.attempts.getValue("acc-1")
        ring()
        port.hangupReentersEnd = true
        port.updateResult = BaresipNativePort.Result.Error(403, "private native details")
        engine.syncAccounts(listOf(account(username = "bob")))
        assertEquals(1, port.updated.size)
        assertEquals(listOf("acc-1"), port.removed)
        port.emit(BaresipNativePort.Event.Registration("acc-1", previous, RegistrationState.REGISTERED))
        engine.answer("pending")
        assertTrue(port.answered.isEmpty())
        assertEquals(listOf("pending"), port.hungUp)
        assertEquals(listOf("pending:normal"), listener.ended)
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
    }

    @Test
    fun disablingAccountEndsOnlyItsPendingCallsOnce() {
        engine.syncAccounts(listOf(account(), account("other")))
        ring()
        ring("other", "survivor")
        port.hangupReentersEnd = true
        engine.syncAccounts(listOf(account(enabled = false), account("other")))
        port.emitCallEnded("pending", port.epochOf("pending"), "late")
        engine.answer("pending")
        engine.answer("survivor")
        assertEquals(listOf("pending"), port.hungUp)
        assertEquals(listOf("pending:normal"), listener.ended)
        assertEquals(listOf("survivor" to false), port.answered)
    }

    @Test
    fun invalidAccountUpdateWithdrawsPendingCall() {
        engine.syncAccounts(listOf(account()))
        ring()
        engine.syncAccounts(listOf(account(transport = SipTransport.UDP)))
        port.emitEncryption("pending", port.epochOf("pending"), SipMediaEncryption.NONE)
        engine.answer("pending")
        assertTrue(port.answered.isEmpty())
        assertFalse(engine.hasCall("pending"))
        assertEquals(1, listener.ended.size)
    }

    @Test
    fun failedHangupCannotMakeOldCallAnswerableOnReaddedAccount() {
        engine.syncAccounts(listOf(account()))
        ring()
        port.hangupResult = BaresipNativePort.Result.Error(1, "failed")
        engine.syncAccounts(emptyList())
        engine.syncAccounts(listOf(account(username = "replacement")))
        engine.answer("pending")
        assertTrue(port.answered.isEmpty())
        assertEquals(listOf("pending"), port.hungUp)
        assertTrue(engine.hasCall("pending"))
        assertTrue(listener.ended.isEmpty())
        port.emitCallEnded("pending", port.epochOf("pending"), "remote")
        assertEquals(listOf("pending:remote"), listener.ended)
    }

    @Test
    fun answeredCallSurvivesRemovalBeforeConnectedEvent() {
        engine.syncAccounts(listOf(account()))
        ring()
        engine.answer("pending")
        engine.syncAccounts(emptyList())
        assertTrue(engine.hasCall("pending"))
        assertTrue(port.hungUp.isEmpty())
    }

    @Test
    fun incomingCallLifecycleIsForwarded() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("call-9")
        port.emitIncomingCall("call-9", epoch, "acc-1", "+1555", "Bob", true)
        assertEquals(listOf("call-9:acc-1:+1555:Bob:true"), listener.incoming)
        assertTrue(engine.hasCall("call-9"))

        engine.answer("call-9")
        assertEquals(listOf("call-9" to false), port.answered)

        port.emitCallRinging("call-9", epoch, false)
        // The account is mandatory: negotiate the pinned mode before the
        // connect is forwarded (the connected gate).
        port.emitEncryption("call-9", epoch, SipMediaEncryption.SRTP)
        port.emitCallConnected("call-9", epoch, "opus")
        port.emitRemoteHold("call-9", epoch, true)
        assertEquals(listOf("call-9:false"), listener.ringing)
        assertEquals(listOf("call-9:opus"), listener.connected)
        assertEquals(listOf("call-9" to true), listener.remoteHold)

        port.emitCallEnded("call-9", epoch, "normal")
        assertFalse(engine.hasCall("call-9"))
        assertEquals(listOf("call-9:normal"), listener.ended)
    }

    @Test
    fun answerOnLiveCallRecordsOneRequestWithVideoFlag() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("live-answer")
        port.emitIncomingCall("live-answer", epoch, "acc-1", "101", "Bob", hasVideoOffer = true)
        engine.answer("live-answer", true)
        assertEquals(listOf("live-answer" to true), port.answered)
        // A second answer after the port accepted the first must not re-answer.
        engine.answer("live-answer", false)
        assertEquals(listOf("live-answer" to true), port.answered)
        assertTrue(engine.hasCall("live-answer"))
    }

    @Test
    fun answerAfterEndRecordsNothingNewAtPort() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("ended-answer")
        port.emitIncomingCall("ended-answer", epoch, "acc-1", "101", "Bob")
        port.emitCallEnded("ended-answer", epoch, "normal")
        assertFalse(engine.hasCall("ended-answer"))
        assertTrue(port.answered.isEmpty())
        engine.answer("ended-answer", false)
        engine.answer("ended-answer", true)
        assertTrue(port.answered.isEmpty())
        assertFalse(engine.hasCall("ended-answer"))
    }

    @Test
    fun reentrantEndDuringAnswerEndsCallExactlyOnce() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("answer-reenter")
        port.emitIncomingCall("answer-reenter", epoch, "acc-1", "101", "Bob")
        port.answerReentersEnd = true
        engine.answer("answer-reenter", false)
        assertEquals(listOf("answer-reenter" to false), port.answered)
        assertFalse(engine.hasCall("answer-reenter"))
        assertEquals(listOf("answer-reenter:normal"), listener.ended)
        // A duplicate native end after the re-entrant one stays suppressed.
        port.emitCallEnded("answer-reenter", epoch, "duplicate")
        assertEquals(listOf("answer-reenter:normal"), listener.ended)
    }

    @Test
    fun failedEndRequestsKeepTheCallUntilNativeEnd() {
        engine.syncAccounts(listOf(account()))
        val failures = listOf(
            BaresipNativePort.Result.Error(500, "failed"),
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.CALL_STATS),
        )
        for ((index, failure) in failures.withIndex()) {
            for (decline in listOf(true, false)) {
                val key = "in-$index-$decline"
                port.emitIncomingCall(key, port.epochOf(key), "acc-1", "+1555", "Bob")
                port.declineResult = failure
                port.hangupResult = failure
                assertFalse(if (decline) engine.decline(key) else engine.hangup(key))
                assertTrue(engine.hasCall(key))
                assertFalse(listener.ended.contains("$key:normal"))
                port.emitCallEnded(key, port.epochOf(key), "normal")
                port.emitCallEnded(key, port.epochOf(key), "duplicate")
                assertFalse(engine.hasCall(key))
                assertEquals(listOf("$key:normal"), listener.ended.filter { it.startsWith("$key:") })
            }
        }
        assertEquals(2, port.declined.size)
        assertEquals(2, port.hungUp.size)
    }

    @Test
    fun synchronousEndBeforeAnErrorDoesNotReviveOrRepeatTheRequest() {
        engine.syncAccounts(listOf(account()))
        port.declineReentersEnd = true
        port.hangupReentersEnd = true
        port.declineResult = BaresipNativePort.Result.Error(500, "failed")
        port.hangupResult = port.declineResult
        for (key in listOf("decline", "hangup")) {
            port.emitIncomingCall(key, port.epochOf(key), "acc-1", "+1555", "Bob")
            repeat(2) {
                assertFalse(if (key == "decline") engine.decline(key) else engine.hangup(key))
            }
            assertFalse(engine.hasCall(key))
            port.emitCallEnded(key, port.epochOf(key), "duplicate")
        }
        assertEquals(listOf("decline:normal", "hangup:normal"), listener.ended)
        assertEquals(listOf("decline" to false), port.declined)
        assertEquals(listOf("hangup"), port.hungUp)
    }

    @Test
    fun outgoingCallEndedRemovesKey() {
        val key = startCall()
        assertTrue(engine.hasCall(key))
        port.emitCallEnded(key, port.epochOf(key), "busy")
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun unencryptedMediaOnMandatoryCallTerminatesIt() {
        val key = startCall()
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.NONE)
        assertEquals(listOf(key), port.hungUp)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
        assertTrue(listener.encryptions.isEmpty())
    }

    @Test
    fun encryptedMediaIsForwarded() {
        val key = startCall()
        port.emitEncryption(
            key, port.epochOf(key), SipMediaEncryption.SRTP, verified = true, sasToken = "1234",
        )
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, true)), listener.encryptions)
        assertTrue(port.hungUp.isEmpty())
    }

    @Test
    fun unknownCallOperationsAreExplicitNoOps() {
        engine.answer("nope")
        engine.setHold("nope", true)
        engine.sendDtmf("nope", '1')
        engine.setVideoEnabled("nope", true)
        assertFalse(engine.hangup("nope"))
        assertTrue(port.answered.isEmpty())
        assertTrue(port.held.isEmpty())
        assertTrue(port.dtmf.isEmpty())
        assertTrue(listener.logs.any { it.contains("unknown call") })
    }

    @Test
    fun videoOperationsFailExplicitlyWhenUnsupported() {
        port.caps = port.caps.copy(video = false)
        engine.syncAccounts(listOf(account()))
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com", withVideo = true))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        engine.setVideoEnabled(key, true)
        engine.setVideoWindows(null, null)
        engine.respondToRemoteVideoUpgrade(key, true)
        assertFalse(engine.switchCamera())
        assertFalse(engine.canSwitchCamera())
        assertEquals(5, listener.logs.count { it.contains("unsupported") })
        assertTrue(port.videoEnabled.isEmpty())
        assertTrue(port.videoUpgrades.isEmpty())
    }

    @Test
    fun conferenceStagingFailsExplicitlyWhenConfUnsupported() {
        port.caps = port.caps.copy(conf = false)
        val key = startCall()
        listener.logs.clear()
        assertFalse(engine.mergeIntoConference(listOf(key)))
        assertFalse(engine.removeParticipant(key))
        assertEquals(2, listener.logs.count { it.contains("unsupported") && it.contains("CONFERENCE") })
        // Port untouched and the live call survives the refused staging calls.
        assertTrue(port.answered.isEmpty())
        assertTrue(port.held.isEmpty())
        assertTrue(port.hungUp.isEmpty())
        assertTrue(port.dtmf.isEmpty())
        assertTrue(engine.hasCall(key))
    }

    @Test
    fun videoOperationsDelegateWhenSupported() {
        val key = startCall()
        engine.setVideoEnabled(key, true)
        engine.setVideoWindows(null, null)
        engine.respondToRemoteVideoUpgrade(key, true)
        assertTrue(engine.switchCamera())
        assertTrue(engine.canSwitchCamera())
        assertEquals(listOf(key to true), port.videoEnabled)
        assertEquals(listOf(key to true), port.videoUpgrades)
    }

    @Test
    fun messagingIsExplicitWhenUnsupportedAndWhenSupported() {
        port.caps = port.caps.copy(messaging = false)
        engine.syncAccounts(listOf(account()))
        assertNull(engine.sendSipMessage("acc-1", "sip:bob@example.com", "hi"))
        port.caps = port.caps.copy(messaging = true)
        port.messageResult = BaresipNativePort.Result.Ok("m-1")
        assertEquals("m-1", engine.sendSipMessage("acc-1", "sip:bob@example.com", "hi"))
        assertNull(engine.sendSipMessage("nope", "sip:bob@example.com", "hi"))
        assertNull(engine.sendSipMessage("acc-1", " ", "hi"))
    }

    @Test
    fun callStatsAreMappedOrNull() {
        val key = startCall()
        val stats = engine.getCallStats(key)
        assertNotNull(stats)
        assertEquals("opus", stats!!.audioCodec)
        assertEquals(48000, stats.audioSampleRateHz)
        assertEquals("unknown", stats.iceState)
        port.stats = port.stats!!.copy(iceState = "RelayConnection")
        assertEquals("RelayConnection", engine.getCallStats(key)!!.iceState)
        assertNull(engine.getCallStats("nope"))
        port.stats = null
        assertNull(engine.getCallStats(key))
        port.caps = port.caps.copy(callStats = false)
        assertNull(engine.getCallStats(key))
    }

    @Test
    fun dtmfValidatesAndNormalizes() {
        val key = startCall()
        engine.sendDtmf(key, '5')
        engine.sendDtmf(key, '#')
        engine.sendDtmf(key, 'a')
        engine.sendDtmf(key, 'x')
        assertEquals(listOf(key to '5', key to '#', key to 'A'), port.dtmf)
        assertTrue(listener.logs.any { it.contains("invalid DTMF") })
    }

    @Test
    fun onlyAsciiDtmfReachesThePort() {
        val key = startCall()
        "0123456789*#aBcD".forEach { engine.sendDtmf(key, it) }
        "٣५５+!,; ".forEach { engine.sendDtmf(key, it) }
        assertEquals("0123456789*#ABCD".map { key to it }, port.dtmf)
    }

    @Test
    fun dtmfWhileHeldIsRefusedWithoutPortCallAndLogsOnce() {
        val key = startCall()
        assertTrue(engine.setHold(key, true))
        listener.logs.clear()
        assertFalse(engine.sendDtmf(key, '7'))
        assertTrue(port.dtmf.isEmpty())
        assertEquals(listOf("DTMF refused: call on hold"), listener.logs)
        assertFalse("refusal line must never contain the pressed digit", listener.logs.any { '7' in it })
        // Resume: the active-call path sends exactly as before.
        assertTrue(engine.setHold(key, false))
        listener.logs.clear()
        assertTrue(engine.sendDtmf(key, '7'))
        assertEquals(listOf(key to '7'), port.dtmf)
        assertTrue(listener.logs.isEmpty())
    }

    @Test
    fun dtmfFailureDoesNotRetryOrExposeNativeDetails() {
        val key = startCall()
        port.dtmfResult = { BaresipNativePort.Result.Error(500, "secret digit 7") }
        engine.sendDtmf(key, '7')
        port.dtmfResult = { error("secret digit 3") }
        engine.sendDtmf(key, '3')
        assertEquals(listOf(key to '7', key to '3'), port.dtmf)
        assertEquals(listOf("DTMF send failed", "DTMF send failed"), listener.logs.filter { "DTMF" in it })
        assertFalse(listener.logs.any { "secret digit" in it })
    }

    @Test
    fun restoredPreferencesCannotDisableMandatoryFallbackCodecs() {
        val saved = listOf(
            AudioCodecPreference("PCMU/8000/1", false),
            AudioCodecPreference("OPUS/48000/2", false),
            AudioCodecPreference("PCMA/8000/1", false),
        )
        engine.applyAudioCodecPreferences(saved)
        assertEquals(
            listOf(saved[0].copy(enabled = true), saved[1], saved[2].copy(enabled = true)),
            port.preferences,
        )
    }

    @Test
    fun muteHoldAndCodecsDelegate() {
        val key = startCall()
        engine.setMute(true)
        engine.setHold(key, true)
        assertEquals(listOf(true), port.muted)
        assertEquals(listOf(key to true), port.held)
        assertEquals(2, engine.getAudioCodecs().size)
        val prefs = listOf(AudioCodecPreference("OPUS/48000/2", true))
        engine.applyAudioCodecPreferences(prefs)
        assertEquals(prefs, port.preferences)
    }

    @Test
    fun holdRejectionIsLoggedWithItsCode() {
        val key = startCall()
        port.holdResult = BaresipNativePort.Result.Error(488, "hold rejected")
        assertFalse(engine.setHold(key, true))
        assertTrue(listener.logs.any { it.contains("setHold failed") && it.contains("488") })
    }

    @Test
    fun reRegistrationSignalsDelegate() {
        engine.syncAccounts(listOf(account()))
        port.registered.clear()
        engine.refreshRegistrations()
        engine.onAppForeground()
        engine.onNetworkAvailable()
        engine.onPushWake()
        assertEquals(
            listOf("acc-1" to false, "acc-1" to true, "acc-1" to true, "acc-1" to true),
            port.registered,
        )
    }

    @Test
    fun closeContinuesAfterNativeReleaseFailures() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String, epoch: Long): BaresipNativePort.Result {
                if (callId == "call-1") error("private native detail")
                return port.hangup(callId, epoch)
            }

            override fun removeAccount(accountId: String): BaresipNativePort.Result {
                if (accountId == "acc-1") error("private native detail")
                return port.removeAccount(accountId)
            }
        }
        engine = BaresipSipEngine(native, listener)
        engine.syncAccounts(listOf(account(), account("acc-2", username = "bob")))
        val first = requireNotNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        port.nextCallId = "call-2"
        val second = requireNotNull(engine.makeCall("acc-2", "sip:alice@example.com"))
        engine.close()
        engine.close()
        assertFalse(engine.hasCall(first))
        assertFalse(engine.hasCall(second))
        assertEquals(listOf(second), port.hungUp)
        assertEquals(listOf("acc-2"), port.removed)
        assertEquals(1, port.shutdownCount)
        assertTrue(listener.logs.any { "hangup" in it })
        assertTrue(listener.logs.any { "removeAccount" in it })
        assertFalse(listener.logs.any { "private native detail" in it })
    }

    @Test
    fun removeAllDeliversSynchronousCallEndExactlyOnce() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String, epoch: Long): BaresipNativePort.Result {
                port.emitCallEnded(callId, port.epochOf(callId), "normal")
                return port.hangup(callId, epoch)
            }
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.removeAll()
        port.emitCallEnded(key, port.epochOf(key), "late")
        assertEquals(listOf("$key:normal"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun rejectedHangupIsReportedWithoutLeakingTheNativeMessage() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String, epoch: Long) =
                BaresipNativePort.Result.Error(500, "private native detail")
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.removeAll()
        engine.close()
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, listener.logs.count { "hangup" in it })
        assertFalse(listener.logs.any { "private native detail" in it })
        assertEquals(1, port.shutdownCount)
    }

    @Test
    fun failedListenerDetachStillShutsDownAndIgnoresLateEvents() {
        val native = object : BaresipNativePort by port {
            var attached = false
            override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
                check(!attached)
                attached = true
                port.setEventListener(listener)
            }
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.close()
        port.emitIncomingCall("late", port.epochOf("late"), "acc-1", "+1", "Late")
        assertFalse(engine.hasCall("late"))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(1, port.shutdownCount)
    }

    @Test
    fun removeAllAndCloseAreCleanTeardown() {
        val key = startCall()
        port.emitCallConnected(key, port.epochOf(key), "opus")
        engine.removeAll()
        assertTrue(key in port.hungUp)
        assertTrue("acc-1" in port.removed)
        assertFalse(engine.hasCall(key))
        engine.syncAccounts(listOf(account()))
        engine.close()
        assertEquals(1, port.shutdownCount)
    }

    // ------------------------------------------ issue #46 shutdown()

    @Test
    fun shutdownViaInterfaceEqualsCloseSemanticsDoubleShutdown() {
        val key = startCall()
        val sipEngine: SipEngine = engine
        assertTrue(sipEngine.shutdown())
        assertTrue("repeat shutdown stays true (idempotent)", sipEngine.shutdown())
        assertEquals(1, port.shutdownCount)
        assertFalse(engine.hasCall(key))
        assertEquals(
            1,
            listener.logs.count { it == "evensteven: engine shutdown engine=baresip category=terminal" },
        )
    }

    @Test
    fun shutdownViaInterfaceBeforeInitReturnsTrueWithoutPortShutdown() {
        val sipEngine: SipEngine = engine
        assertTrue(sipEngine.shutdown())
        assertTrue(sipEngine.shutdown())
        // Never initialized: close-before-init skips port.shutdown().
        assertEquals(0, port.shutdownCount)
        assertEquals(0, port.initCount)
    }

    @Test
    fun shutdownReturnsFalseWhenPortShutdownThrowsAndTrueOnRepeat() {
        startCall()
        port.shutdownException = RuntimeException("boom")
        val sipEngine: SipEngine = engine

        val first = sipEngine.shutdown()

        assertFalse("completing shutdown must report failure when port.shutdown() throws", first)
        // Closed state is private; proven observably by the repeat call below
        // returning true without re-running teardown (shutdownCount stays 1).
        assertEquals(1, port.shutdownCount)

        val second = sipEngine.shutdown()
        assertTrue("repeat shutdown after failed port shutdown must be idempotent true", second)
        assertEquals("repeat shutdown must not re-run teardown", 1, port.shutdownCount)
        // No success log on the failed completing call; none on the repeat either.
        assertEquals(
            0,
            listener.logs.count { it == "evensteven: engine shutdown engine=baresip category=terminal" },
        )
    }

    @Test
    fun postClosePortDirectOpsRefusedAndPortUntouched() {
        startCall()
        engine.close()

        val audioCodecsBefore = port.audioCodecsCount
        val applyPrefsBefore = port.applyCodecPreferencesCount
        val preferencesBefore = port.preferences
        val videoWindowsBefore = port.videoWindowsCount
        val switchCameraBefore = port.switchCameraCount
        val canSwitchCameraBefore = port.canSwitchCameraCount
        val availableRoutesBefore = port.availableRoutesCount
        val currentRouteBefore = port.currentRouteCount
        val mutedBefore = port.muted.toList()

        assertTrue(engine.getAudioCodecs().isEmpty())
        engine.applyAudioCodecPreferences(
            listOf(AudioCodecPreference(key = "OPUS/48000/2", enabled = false))
        )
        engine.setVideoWindows(null, null)
        assertFalse(engine.switchCamera())
        assertFalse("post-close canSwitchCamera must refuse without touching port", engine.canSwitchCamera())
        assertNull("post-close currentRoute(null) must refuse without touching port", engine.currentRoute(null))
        // SipEngine.setMute returns Unit: refusal is a no-op (port untouched).
        engine.setMute(true)
        assertTrue(engine.availableRoutes().isEmpty())

        assertEquals(audioCodecsBefore, port.audioCodecsCount)
        assertEquals(applyPrefsBefore, port.applyCodecPreferencesCount)
        assertEquals(preferencesBefore, port.preferences)
        assertEquals(videoWindowsBefore, port.videoWindowsCount)
        assertEquals(switchCameraBefore, port.switchCameraCount)
        assertEquals(canSwitchCameraBefore, port.canSwitchCameraCount)
        assertEquals(availableRoutesBefore, port.availableRoutesCount)
        assertEquals(currentRouteBefore, port.currentRouteCount)
        assertEquals(mutedBefore, port.muted.toList())
        // Type-matched refusals include one category-only log each.
        assertEquals(1, listener.logs.count { "getAudioCodecs refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "applyAudioCodecPreferences refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "setVideoWindows refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "switchCamera refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "canSwitchCamera refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "currentRoute refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "setMute refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "availableRoutes refused: engine closed" in it })
    }

    @Test
    fun portDirectOpsStillWorkBeforeClose() {
        startCall()
        assertEquals(2, engine.getAudioCodecs().size)
        engine.applyAudioCodecPreferences(
            listOf(AudioCodecPreference(key = "OPUS/48000/2", enabled = true))
        )
        engine.setVideoWindows(null, null)
        assertTrue(engine.switchCamera())
        engine.setMute(true)
        assertEquals(setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER), engine.availableRoutes())
        assertEquals(1, port.audioCodecsCount)
        assertEquals(1, port.applyCodecPreferencesCount)
        assertEquals(1, port.videoWindowsCount)
        assertEquals(1, port.switchCameraCount)
        assertEquals(listOf(true), port.muted)
        assertTrue(port.availableRoutesCount >= 1)
    }

    @Test
    fun registrationFromRemovedAccountCannotResurrectIt() {
        engine.syncAccounts(listOf(account()))
        val delayed = BaresipNativePort.Event.Registration("acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERED)
        engine.syncAccounts(emptyList())
        val before = listener.registrations.toList()
        port.emit(delayed)
        assertEquals(before, listener.registrations)
    }

    @Test
    fun reusedAccountIdAcceptsOnlyCurrentRegistration() {
        engine.syncAccounts(listOf(account()))
        val first = port.attempts.getValue("acc-1")
        engine.syncAccounts(emptyList())
        engine.syncAccounts(listOf(account(), account(id = "acc-2")))
        val second = port.attempts.getValue("acc-1")
        val before = listener.registrations.size
        port.emit(BaresipNativePort.Event.Registration("acc-1", first, RegistrationState.REGISTERED))
        port.emit(BaresipNativePort.Event.Registration("acc-2", second, RegistrationState.REGISTERED))
        assertEquals(before, listener.registrations.size)
        port.emit(BaresipNativePort.Event.Registration("acc-1", second, RegistrationState.REGISTERED))
        assertEquals(before + 1, listener.registrations.size)
    }

    @Test
    fun refreshAcceptsInlineResultAndIgnoresSupersededAttempt() {
        port.onRegister = { id, attempt ->
            port.emit(BaresipNativePort.Event.Registration(id, attempt, RegistrationState.REGISTERED))
        }
        engine.syncAccounts(listOf(account()))
        val first = port.attempts.getValue("acc-1")
        engine.refreshRegistrations()
        port.emit(BaresipNativePort.Event.Registration("acc-1", first, RegistrationState.ERROR))
        assertEquals(
            listOf(RegistrationState.REGISTERING, RegistrationState.REGISTERED, RegistrationState.REGISTERED),
            listener.registrations.map { it.state },
        )
    }

    @Test
    fun failedUpdateCannotRegisterObsoleteCredentialsOnWake() {
        engine.syncAccounts(listOf(account()))
        port.updateResult = BaresipNativePort.Result.Error(400, "private account details")
        engine.syncAccounts(listOf(account(username = "bob")))
        engine.onPushWake()
        assertEquals(1, port.registered.size)
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        assertTrue(port.callsMade.isEmpty())
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertFalse(listener.registrations.last().detail.contains("private"))
    }

    @Test
    fun failedRegisterInvalidatesAttemptAndRedactsPortMessage() {
        port.caps = port.caps.copy(messaging = true)
        port.registerResult = BaresipNativePort.Result.Error(503, "private account details")
        engine.syncAccounts(listOf(account()))
        val failed = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", failed, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertNull(engine.sendSipMessage("acc-1", "sip:bob@example.com", "blocked"))
        assertTrue(port.messages.isEmpty())
        assertFalse(listener.registrations.last().detail.contains("private"))
    }

    @Test
    fun failedAddNeverRegistersOrDials() {
        port.addResult = BaresipNativePort.Result.Error(400, "private details")
        engine.syncAccounts(listOf(account()))
        assertEquals(RegistrationState.ERROR, listener.registrations.single().state)
        assertTrue(port.registered.isEmpty())
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
    }

    @Test
    fun rejectedRefreshIgnoresOldSuccessUntilNextAttempt() {
        port.caps = port.caps.copy(messaging = true)
        engine.syncAccounts(listOf(account()))
        val old = port.attempts.getValue("acc-1")
        port.registerResult = BaresipNativePort.Result.Error(503, "unavailable")
        engine.refreshRegistrations()
        port.emit(BaresipNativePort.Event.Registration("acc-1", old, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.ERROR, listener.registrations.last().state)
        assertNull(engine.sendSipMessage("acc-1", "sip:bob@example.com", "blocked"))
        assertTrue(port.messages.isEmpty())
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        port.registerResult = BaresipNativePort.Result.Ok()
        engine.onNetworkAvailable()
        val current = port.attempts.getValue("acc-1")
        port.emit(BaresipNativePort.Event.Registration("acc-1", current, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.REGISTERED, listener.registrations.last().state)
        assertEquals("call-1", engine.makeCall("acc-1", "sip:bob@example.com"))
        assertEquals("msg-1", engine.sendSipMessage("acc-1", "sip:bob@example.com", "ready"))
        assertEquals("ready", port.messages.single().third)
    }

    @Test
    fun portReattachedToNewEngineIgnoresOldAttempt() {
        engine.syncAccounts(listOf(account()))
        val old = port.attempts.getValue("acc-1")
        engine.close()
        engine = BaresipSipEngine(port, listener)
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.Registration("acc-1", old, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.REGISTERING, listener.registrations.last().state)
    }

    // ------------------------------------ issue #43 registration attempts

    @Test
    fun supersededRegistrationAttemptDoesNotChangeForwardedStatus() {
        engine.syncAccounts(listOf(account()))
        val first = port.attempts.getValue("acc-1")
        engine.refreshRegistrations()
        val second = port.attempts.getValue("acc-1")
        assertTrue("re-register must mint a fresh attempt", second > first)
        val before = listener.registrations.toList()
        val stale = port.emitSupersededRegistration("acc-1", RegistrationState.REGISTERED)
        assertEquals(first, stale)
        assertEquals(before, listener.registrations)
    }

    @Test
    fun currentRegistrationAttemptChangesForwardedStatus() {
        engine.syncAccounts(listOf(account()))
        val current = port.attempts.getValue("acc-1")
        port.emit(
            BaresipNativePort.Event.Registration(
                "acc-1", current, RegistrationState.REGISTERED, "ok",
            ),
        )
        assertEquals(
            AccountStatus("acc-1", RegistrationState.REGISTERED, "ok"),
            listener.registrations.last(),
        )
    }

    @Test
    fun reRegisteringIncrementsAttemptAndInvalidatesPrevious() {
        engine.syncAccounts(listOf(account()))
        val first = port.attempts.getValue("acc-1")
        engine.refreshRegistrations()
        val second = port.attempts.getValue("acc-1")
        assertTrue("re-register must mint a fresh attempt", second > first)
        assertEquals(listOf(first, second), port.registrationAttempts.getValue("acc-1"))
        val before = listener.registrations.toList()
        port.emit(
            BaresipNativePort.Event.Registration("acc-1", first, RegistrationState.REGISTERED),
        )
        assertEquals("previous attempt must be ignored", before, listener.registrations)
        port.emit(
            BaresipNativePort.Event.Registration("acc-1", second, RegistrationState.REGISTERED),
        )
        assertEquals(RegistrationState.REGISTERED, listener.registrations.last().state)
    }

    @Test
    fun miscellaneousNativeEventsAreForwarded() {
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.Registration("acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERED, "ok"))
        assertEquals(
            AccountStatus("acc-1", RegistrationState.REGISTERED, "ok"),
            listener.registrations.last(),
        )
        port.emit(BaresipNativePort.Event.AudioDevicesChanged)
        port.emit(BaresipNativePort.Event.SipLog("REGISTER ok"))
        port.emit(BaresipNativePort.Event.MessageReceived("acc-1", "sip:bob", "Bob", "hello", "m-2"))
        port.emitMessageState("m-2", VoipMessageStatus.DELIVERED)
        // video state is forwarded only for a live call; start one first.
        engine.syncAccounts(listOf(account()))
        val liveKey = engine.makeCall("acc-1", "sip:bob@example.com")!!
        port.emitVideoState(liveKey, port.epochOf(liveKey), true, false, true, true)
        assertEquals(1, listener.audioDevices.size)
        // The first sync applied the account: its displayName is attributed
        // (field name only) because the port contract carries no display name.
        assertEquals(
            listOf(
                "evensteven: account route fields not applied by this engine: displayName",
                "evensteven: native diagnostic suppressed",
            ),
            listener.logs,
        )
        assertEquals(listOf("acc-1:sip:bob:Bob:hello:m-2"), listener.messages)
        assertEquals(listOf("m-2:DELIVERED:"), listener.messageStates)
        assertEquals(listOf("$liveKey:true:false:true:true"), listener.videoStates)
    }

    // ------------------------------------------ issue #44 S1 reconcileEnd

    @Test
    fun reconcileEndEndedDialogDeliversMissedEndExactlyOnce() {
        val key = startCall()
        port.dialogStates[key] = BaresipNativePort.DialogState.Ended
        assertFalse(engine.reconcileEnd(key))
        assertEquals(listOf("$key:Call ended"), listener.ended)
        assertFalse(engine.hasCall(key))
        assertFalse(engine.reconcileEnd(key))
        assertEquals(1, listener.ended.size)
        assertEquals(listOf(key to port.epochOf(key)), port.dialogStateQueries)
    }

    @Test
    fun reconcileEndAliveDialogStaysLiveWithoutEnd() {
        val key = startCall()
        port.dialogStates[key] = BaresipNativePort.DialogState.Alive
        assertTrue(engine.reconcileEnd(key))
        assertTrue(listener.ended.isEmpty())
        assertTrue(engine.hasCall(key))
        assertEquals(listOf(key to port.epochOf(key)), port.dialogStateQueries)
    }

    @Test
    fun reconcileEndUnknownDialogStateKeepsCallWithoutEnd() {
        val key = startCall()
        // #44 fake: a minted incarnation is Alive by default; stage Unknown
        // explicitly like the sibling Alive/Ended reconcile tests.
        port.dialogStates[key] = BaresipNativePort.DialogState.Unknown
        assertFalse(engine.reconcileEnd(key))
        assertTrue(engine.hasCall(key))
        assertTrue(listener.ended.isEmpty())
        assertEquals(listOf(key to port.epochOf(key)), port.dialogStateQueries)
    }

    @Test
    fun reconcileEndUnknownKeyReturnsFalseWithoutQueryingPort() {
        startCall()
        assertFalse(engine.reconcileEnd("nope"))
        assertTrue(port.dialogStateQueries.isEmpty())
        assertTrue(listener.ended.isEmpty())
    }

    // ------------------------------------------- issue #44 S2 target resolve

    @Test
    fun bareTargetIsResolvedAgainstAccountDomainForPortCall() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "bob")
        assertNotNull(key)
        assertEquals(
            listOf(Triple("acc-1", "sip:bob@example.com", false)),
            port.callsMade,
        )
    }

    @Test
    fun fullSipUriTargetIsPassedUnchangedToPort() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:carol@other.example.com")
        assertNotNull(key)
        assertEquals(
            listOf(Triple("acc-1", "sip:carol@other.example.com", false)),
            port.callsMade,
        )
    }

    @Test
    fun invalidMakeCallTargetReturnsNullWithoutCallingPort() {
        engine.syncAccounts(listOf(account()))
        assertNull(engine.makeCall("acc-1", "sip:SECRET_TARGET_44@"))
        assertTrue(port.callsMade.isEmpty())
        assertTrue(listener.logs.any { it.contains("invalid target") })
        assertFalse(listener.logs.any { it.contains("SECRET") })
    }

    @Test
    fun sendSipMessageResolvesTargetAndRejectsInvalidWithoutPortCall() {
        engine.syncAccounts(listOf(account()))
        assertEquals("msg-1", engine.sendSipMessage("acc-1", "bob", "hi"))
        assertEquals(
            listOf(Triple("acc-1", "sip:bob@example.com", "hi")),
            port.messages,
        )
        assertNull(engine.sendSipMessage("acc-1", "sip:SECRET_MSG_44@", "hi"))
        assertEquals(1, port.messages.size)
        assertFalse(listener.logs.any { it.contains("SECRET") })
    }

    // ------------------------------------------- issue #44 S3 audio capability

    @Test
    fun audioCapabilityFalseBlocksMakeCallWithoutPortCall() {
        port.caps = port.caps.copy(audio = false)
        engine.syncAccounts(listOf(account()))
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        assertTrue(port.callsMade.isEmpty())
        assertTrue(listener.logs.any { it.contains("unsupported") && it.contains("AUDIO_CALL") })
    }

    @Test
    fun audioCapabilityFalseBlocksAnswerWithoutPortCall() {
        engine.syncAccounts(listOf(account()))
        port.emitIncomingCall("audio-answer", port.epochOf("audio-answer"), "acc-1", "101", "Bob")
        port.caps = port.caps.copy(audio = false)
        engine.answer("audio-answer")
        assertTrue(port.answered.isEmpty())
        assertTrue(listener.logs.any { it.contains("unsupported") && it.contains("AUDIO_CALL") })
    }

    @Test
    fun audioCapableBuildStillMakesCalls() {
        port.caps = port.caps.copy(audio = true)
        engine.syncAccounts(listOf(account()))
        assertNotNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        assertEquals(1, port.callsMade.size)
    }

    @Test
    fun holdCapabilityFalseBlocksSetHoldWithoutPortCall() {
        val key = startCall()
        port.caps = port.caps.copy(hold = false)
        assertFalse(engine.setHold(key, true))
        assertTrue(port.held.isEmpty())
        assertTrue(listener.logs.any { it.contains("unsupported") && it.contains("HOLD") })
    }

    @Test
    fun dtmfCapabilityFalseBlocksSendDtmfWithoutPortCall() {
        val key = startCall()
        port.caps = port.caps.copy(dtmf = false)
        engine.sendDtmf(key, '5')
        assertTrue(port.dtmf.isEmpty())
        assertTrue(listener.logs.any { it.contains("unsupported") && it.contains("DTMF") })
    }

    @Test
    fun audioRouteCapabilityFalseBlocksSetAudioRouteWithoutPortCall() {
        val key = startCall()
        port.caps = port.caps.copy(audioRoute = false)
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertTrue(port.routesSet.isEmpty())
        assertTrue(listener.logs.any { it.contains("unsupported") && it.contains("AUDIO_ROUTE") })
    }

    // ------------------------------------------- issue #44 S5 adapter bundle

    @Test
    fun makeCallOkWithoutCallIdLogsAndReturnsNull() {
        engine.syncAccounts(listOf(account()))
        port.makeCallResult = BaresipNativePort.Result.Ok(null)
        var created = 0
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com", onCreated = { created++ }))
        assertEquals(0, created)
        assertEquals(1, port.callsMade.size)
        assertTrue(listener.logs.any { it.contains("missing call id") })
        assertTrue(listener.ended.isEmpty())
    }

    @Test
    fun successfulDeclineRemovesCallWithoutSyntheticEndAndSuppressesLateEnd() {
        engine.syncAccounts(listOf(account()))
        port.emitIncomingCall("decline-pin", port.epochOf("decline-pin"), "acc-1", "+1555", "Bob")
        assertTrue(engine.decline("decline-pin", busy = true))
        assertEquals(listOf("decline-pin" to true), port.declined)
        assertFalse(engine.hasCall("decline-pin"))
        assertTrue(listener.ended.isEmpty())
        port.emitCallEnded("decline-pin", port.epochOf("decline-pin"), "normal")
        assertTrue(listener.ended.isEmpty())
    }

    // ------------------------------------------- issue #44 slice B teardown pins

    @Test
    fun declineOnLiveIncomingCallRecordsOnceAndSecondDeclineRecordsNothing() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("decline-once")
        port.emitIncomingCall("decline-once", epoch, "acc-1", "+1555", "Bob")

        assertTrue(engine.decline("decline-once", busy = true))
        assertEquals(listOf("decline-once" to true), port.declined)
        assertEquals(listOf(Triple("decline-once", epoch, true)), port.declineRequests)
        assertTrue(port.staleDeclines.isEmpty())
        assertFalse(engine.hasCall("decline-once"))

        assertFalse(engine.decline("decline-once", busy = true))
        assertEquals(listOf("decline-once" to true), port.declined)
        assertEquals(listOf(Triple("decline-once", epoch, true)), port.declineRequests)
        assertTrue(port.staleDeclines.isEmpty())
        assertTrue(listener.ended.isEmpty())
    }

    @Test
    fun declineAfterEndRecordsNothingAtPort() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("decline-after-end")
        port.emitIncomingCall("decline-after-end", epoch, "acc-1", "+1555", "Bob")
        port.emitCallEnded("decline-after-end", epoch, "remote")
        assertEquals(listOf("decline-after-end:remote"), listener.ended)

        assertFalse(engine.decline("decline-after-end", busy = true))

        assertTrue(port.declined.isEmpty())
        assertTrue(port.declineRequests.isEmpty())
        assertTrue(port.staleDeclines.isEmpty())
        assertFalse(engine.hasCall("decline-after-end"))
        assertEquals(listOf("decline-after-end:remote"), listener.ended)
    }

    @Test
    fun hangupOnLiveCallRecordsOnceAndReentrantEndEndsExactlyOnce() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("hangup-once")
        port.emitIncomingCall("hangup-once", epoch, "acc-1", "+1555", "Bob")
        port.hangupReentersEnd = true

        assertTrue(engine.hangup("hangup-once"))
        assertEquals(listOf("hangup-once"), port.hungUp)
        assertEquals(listOf("hangup-once" to epoch), port.hangupRequests)
        assertTrue(port.staleHangups.isEmpty())
        assertEquals(listOf("hangup-once:normal"), listener.ended)
        assertFalse(engine.hasCall("hangup-once"))

        assertFalse(engine.hangup("hangup-once"))
        assertEquals(listOf("hangup-once"), port.hungUp)
        assertEquals(listOf("hangup-once" to epoch), port.hangupRequests)
        assertTrue(port.staleHangups.isEmpty())
        assertEquals(listOf("hangup-once:normal"), listener.ended)
    }

    @Test
    fun staleEpochHangupIsRecordedOnlyInStaleHangups() {
        engine.syncAccounts(listOf(account()))
        val firstEpoch = port.epochOf("stale-hangup")
        port.emitIncomingCall("stale-hangup", firstEpoch, "acc-1", "101", "Bob")
        val recycled = port.recycleCallId("stale-hangup")
        assertTrue(recycled != firstEpoch)

        assertTrue(engine.hangup("stale-hangup"))

        assertEquals(listOf("stale-hangup" to firstEpoch), port.hangupRequests)
        assertEquals(listOf("stale-hangup" to firstEpoch), port.staleHangups)
        assertTrue(port.hungUp.isEmpty())
        assertTrue(port.staleDeclines.isEmpty())
        // Remove-first teardown: a stale port hangup still ends the call
        // locally with the "local hangup" reason (pin current behavior).
        assertEquals(listOf("stale-hangup:local hangup"), listener.ended)
        assertFalse(engine.hasCall("stale-hangup"))
    }

    @Test
    fun staleEpochDeclineIsRecordedOnlyInStaleDeclines() {
        engine.syncAccounts(listOf(account()))
        val firstEpoch = port.epochOf("stale-decline")
        port.emitIncomingCall("stale-decline", firstEpoch, "acc-1", "101", "Bob")
        val recycled = port.recycleCallId("stale-decline")
        assertTrue(recycled != firstEpoch)

        assertTrue(engine.decline("stale-decline", busy = true))

        assertEquals(listOf(Triple("stale-decline", firstEpoch, true)), port.declineRequests)
        assertEquals(listOf(Triple("stale-decline", firstEpoch, true)), port.staleDeclines)
        assertTrue(port.declined.isEmpty())
        assertTrue(port.staleHangups.isEmpty())
        assertTrue(listener.ended.isEmpty())
        assertFalse(engine.hasCall("stale-decline"))
    }

    @Test
    fun setMuteFailureIsLoggedWithCodeOnly() {
        port.muteResult = BaresipNativePort.Result.Error(488, "secret mute detail")
        engine.setMute(true)
        assertEquals(listOf(true), port.muted)
        assertTrue(listener.logs.any { it.contains("setMute failed") && it.contains("488") })
        assertFalse(listener.logs.any { it.contains("secret") })
    }

    @Test
    fun unknownAccountMessageAndStateAreDropped() {
        engine.syncAccounts(listOf(account()))
        port.emit(
            BaresipNativePort.Event.MessageReceived(
                "unknown-acc", "sip:eve@example.com", "Eve", "hi", "m-ghost",
            ),
        )
        port.emitMessageState("m-ghost", VoipMessageStatus.DELIVERED)
        assertTrue(listener.messages.isEmpty())
        assertTrue(listener.messageStates.isEmpty())
        assertTrue(listener.logs.any { it.contains("unknown account suppressed") })
        assertTrue(listener.logs.any { it.contains("unknown message suppressed") })
        // Known-account received and sent states still forward.
        port.emit(
            BaresipNativePort.Event.MessageReceived(
                "acc-1", "sip:bob@example.com", "Bob", "hello", "m-ok",
            ),
        )
        port.emitMessageState("m-ok", VoipMessageStatus.DELIVERED)
        assertEquals("msg-1", engine.sendSipMessage("acc-1", "sip:bob@example.com", "hi"))
        port.emitMessageState("msg-1", VoipMessageStatus.SENT)
        assertEquals(listOf("acc-1:sip:bob@example.com:Bob:hello:m-ok"), listener.messages)
        assertEquals(listOf("m-ok:DELIVERED:", "msg-1:SENT:"), listener.messageStates)
    }

    // ------------------------------------------- issue #60 S2 recording staging

    @Test
    fun recordingCapabilityFalseAllOpsFailClosedWithoutPortRecording() {
        val key = startCall()
        port.caps = port.caps.copy(recording = false)

        assertFalse(engine.canRecordCall())
        assertFalse(engine.startRecording(key, "/data/user/0/example/call_recordings/SECRET_SENTINEL.partial.wav"))
        assertFalse(engine.stopRecording(key))

        assertEquals(3, listener.logs.count { it.contains("recording unsupported") && it.contains("RECORDING") })
        assertFalse(listener.logs.any { it.contains("SECRET_SENTINEL") })
        // Adapter gates pre-port: no port operation exists for recording, so
        // no port-side recording call can happen; call state is unchanged.
        assertTrue(port.held.isEmpty())
        assertTrue(port.hungUp.isEmpty())
        assertTrue(engine.hasCall(key))
    }

    @Test
    fun recordingCapabilityTrueStillFailClosedWithoutPortOperation() {
        val key = startCall()
        port.caps = port.caps.copy(recording = true)

        assertFalse(engine.canRecordCall())
        assertFalse(engine.startRecording(key, "/data/user/0/example/call_recordings/SECRET_SENTINEL.partial.wav"))
        assertFalse(engine.stopRecording(key))

        assertEquals(3, listener.logs.count { it.contains("recording unsupported") && it.contains("RECORDING") })
        assertFalse(listener.logs.any { it.contains("SECRET_SENTINEL") })
        assertTrue(port.held.isEmpty())
        assertTrue(port.hungUp.isEmpty())
        assertTrue(engine.hasCall(key))
    }

    @Test
    fun recordingUnknownCallFailsWithoutPortCallOrSentinelLeak() {
        startCall()

        assertFalse(engine.startRecording("nope", "/data/user/0/example/call_recordings/SECRET_SENTINEL.partial.wav"))
        assertFalse(engine.stopRecording("nope"))

        assertTrue(listener.logs.any { it.contains("unknown call") })
        assertFalse(listener.logs.any { it.contains("SECRET_SENTINEL") })
        assertTrue(port.held.isEmpty())
        assertTrue(port.hungUp.isEmpty())
    }

    // ------------------------------------------- issue #45 F1/F2/F3a

    @Test
    fun queuedEventDuringMakeCallIsDeliveredAfterEntryInsert() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val queued = mutableListOf<Runnable>()
        val e = BaresipSipEngine(p, l, eventPoster = { queued += it })
        // Optional account: this F2 test covers poster delivery, not the S4
        // mandatory-encryption gate, which would defer the connect.
        e.syncAccounts(listOf(account(mandatory = false)))
        p.makeCallHook = {
            p.emitCallConnected("call-1", p.epochOf("call-1"), "opus")
        }
        val key = e.makeCall("acc-1", "sip:bob@example.com")
        assertEquals("call-1", key)
        assertTrue(e.hasCall("call-1"))
        assertTrue(l.connected.isEmpty())
        assertEquals(1, queued.size)
        while (queued.isNotEmpty()) {
            val delivery = queued[0]
            queued.removeAt(0)
            delivery.run()
        }
        assertEquals(listOf("call-1:opus"), l.connected)
        assertTrue(e.hasCall("call-1"))
    }

    @Test
    fun closeInvalidatesQueuedEvent() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val queued = mutableListOf<Runnable>()
        val e = BaresipSipEngine(p, l, eventPoster = { queued += it })
        // Optional account as above, so only close/epoch suppression (not
        // the S4 gate) can keep the queued connect from the listener.
        e.syncAccounts(listOf(account(mandatory = false)))
        val key = e.makeCall("acc-1", "sip:bob@example.com")!!
        p.emitCallConnected(key, p.epochOf(key), "opus")
        assertEquals(1, queued.size)
        assertTrue(l.connected.isEmpty())
        e.close()
        while (queued.isNotEmpty()) {
            val delivery = queued[0]
            queued.removeAt(0)
            delivery.run()
        }
        assertTrue(l.connected.isEmpty())
        assertFalse(e.hasCall(key))
        assertEquals(1, p.shutdownCount)
    }

    @Test
    fun offThreadEventLogsMismatchAndStillDelivers() {
        // Optional account: off-thread delivery, not the S4 connected gate.
        val key = startCall(mandatory = false)
        listener.logs.clear()
        val emitter = Thread {
            port.emitCallConnected(key, port.epochOf(key), "opus")
        }
        emitter.start()
        emitter.join()
        assertEquals(listOf("$key:opus"), listener.connected)
        val mismatch = listener.logs.single { it.contains("off-thread") }
        assertTrue(mismatch.contains("CallConnected"))
        assertTrue(mismatch.contains("present"))
        assertFalse(mismatch.contains(key))
    }

    @Test
    fun recycledIncomingAfterEndSuppressesOnlySameEpoch() {
        engine.syncAccounts(listOf(account()))
        val firstEpoch = port.epochOf("call-x")
        port.emitIncomingCall("call-x", firstEpoch, "acc-1", "101", "Bob")
        assertTrue(engine.hasCall("call-x"))
        port.emitCallEnded("call-x", firstEpoch, "normal")
        assertFalse(engine.hasCall("call-x"))
        listener.logs.clear()
        // Same-epoch late delivery is suppressed.
        port.emitIncomingCall("call-x", firstEpoch, "acc-1", "101", "Bob")
        assertFalse(engine.hasCall("call-x"))
        assertEquals(1, listener.incoming.size)
        assertTrue(listener.logs.any { it.contains("incoming for ended call suppressed") })
        // A new epoch is a new incarnation and binds before any makeCall rebind.
        val recycled = port.recycleCallId("call-x")
        port.emitIncomingCall("call-x", recycled, "acc-1", "101", "Bob")
        assertTrue(engine.hasCall("call-x#$recycled"))
        assertEquals(2, listener.incoming.size)
    }

    @Test
    fun sameThreadEventsProduceNoOffThreadLog() {
        // Optional account: off-thread logging, not the S4 connected gate.
        val key = startCall(mandatory = false)
        listener.logs.clear()
        port.emitCallRinging(key, port.epochOf(key), false)
        port.emitCallConnected(key, port.epochOf(key), "opus")
        port.emitRemoteHold(key, port.epochOf(key), true)
        port.nextCallId = "call-2"
        assertNotNull(engine.makeCall("acc-1", "sip:carol@example.com"))
        assertTrue(listener.logs.none { it.contains("off-thread") })
        assertEquals(listOf("$key:opus"), listener.connected)
    }

    // ------------------------------------------- issue #45 regression pins (test-harness slice)

    @Test
    fun synchronousRingingDuringDialIsDeliveredUnderFreshLogicalKey() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val queued = mutableListOf<Runnable>()
        val e = BaresipSipEngine(p, l, eventPoster = { queued += it })
        e.syncAccounts(listOf(account()))

        // Drain any queued registration side effects (none expected, but keep the pin focused).
        queued.clear()
        l.ringing.clear()

        p.dialEmitsRingingSynchronously = true
        val key = e.makeCall("acc-1", "sip:bob@example.com")

        // makeCall returned the fresh logical key and the call is live.
        assertEquals("call-1", key)
        assertNotNull(key)
        assertTrue(e.hasCall(key!!))
        // The synchronous native callback was captured but not delivered inline
        // (poster defers it until after makeCall returns / entry inserted).
        assertTrue(l.ringing.isEmpty())
        assertEquals(1, queued.size)

        while (queued.isNotEmpty()) {
            val delivery = queued.removeAt(0)
            delivery.run()
        }

        // Delivered under the fresh logical key, exactly once, and call remains live.
        assertEquals(listOf("call-1:false"), l.ringing)
        assertTrue(e.hasCall("call-1"))
        assertTrue(l.ended.isEmpty())
        // Sanity: only the one makeCall happened (no duplicate live entry / no re-dial).
        assertEquals(1, p.callsMade.size)
        assertEquals("acc-1", p.callsMade.single().first)
        assertEquals("sip:bob@example.com", p.callsMade.single().second)
    }

    @Test
    fun delayedTerminalEventAfterCloseDoesNotResurrectOrAffectReplacement() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val e = BaresipSipEngine(p, l) // direct poster: deliveries happen when emitted
        e.syncAccounts(listOf(account()))

        val key = e.makeCall("acc-1", "sip:bob@example.com")
        assertEquals("call-1", key)
        assertTrue(e.hasCall("call-1"))

        // Delay the terminal event (held by the fake, not delivered).
        p.queue(BaresipNativePort.Event.CallEnded("call-1", p.epochOf("call-1"), "remote hangup"))
        assertTrue(p.queuedEvents.size == 1)
        assertTrue(e.hasCall("call-1"))
        assertTrue(l.ended.isEmpty())

        // Close the engine (detaches listener, invalidates epoch).
        e.close()
        assertFalse(e.hasCall("call-1"))
        val endedAfterClose = l.ended.toList()
        val logsAfterClose = l.logs.toList()

        // A replacement engine takes over the port; its state must be independent.
        val l2 = RecordingVoipListener()
        val e2 = BaresipSipEngine(p, l2)
        e2.syncAccounts(listOf(account()))
        p.nextCallId = "call-2"
        val replacementKey = e2.makeCall("acc-1", "sip:carol@example.com")
        assertEquals("call-2", replacementKey)
        assertTrue(e2.hasCall("call-2"))

        // Flush the delayed terminal event now (after close + replacement active).
        p.flushQueued()

        // The stale delayed end must not resurrect the closed engine's call, must
        // not change the closed engine's observed end/log record, and must not
        // end or alter the replacement engine's unrelated live call.
        assertFalse(e.hasCall("call-1"))
        assertEquals(endedAfterClose, l.ended)
        assertEquals(logsAfterClose, l.logs)
        assertTrue(e2.hasCall("call-2"))
        assertTrue(l2.ended.none { it.startsWith("call-2:") })
        assertTrue(l2.ended.isEmpty())
    }

    @Test
    fun delayedTerminalEventForReusedHandlePinsEpochIsolation() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val e = BaresipSipEngine(p, l) // direct poster
        e.syncAccounts(listOf(account()))

        // Call A on native handle "call-1".
        val a = e.makeCall("acc-1", "sip:bob@example.com")
        assertEquals("call-1", a)
        assertTrue(e.hasCall("call-1"))
        val epochA = p.epochOf("call-1")

        // End A normally; delay a stale terminal event for the same native handle.
        portHangupEndsNormally(p, "call-1")
        assertTrue(e.hangup("call-1"))
        assertFalse(e.hasCall("call-1"))
        val endedAfterA = l.ended.toList()
        assertTrue(endedAfterA.any { it.startsWith("call-1:") })

        // Arm a delayed stale end for call A's handle+epoch (late native callback).
        p.queue(BaresipNativePort.Event.CallEnded("call-1", epochA, "stale-bye"))

        // Call B reuses the same native handle id (a fresh epoch is minted).
        // The engine disambiguates the reused native id in the logical key
        // (e.g. "call-1#62"), so assert against the returned key.
        p.nextCallId = "call-1"
        val b = e.makeCall("acc-1", "sip:carol@example.com")
        assertNotNull(b)
        assertTrue(e.hasCall(b!!))

        // Deliver the stale delayed terminal event for the reused handle.
        p.flushQueued()

        // Epoch isolation (desired + current engine behavior since #164):
        // the stale event names A's epoch, so it must not end B even though
        // the native handle id was reused.
        assertTrue("stale epoch end must not end the replacement call", e.hasCall(b!!))
        assertTrue(l.ended.none { it.contains("stale-bye") })
    }

    private fun portHangupEndsNormally(p: FakeBaresipPort, callId: String) {
        // Ensure hangup emits no re-entrant end (default); explicit for readability.
        p.hangupReentersEnd = false
        p.hangupReentersConnected = false
    }
}
