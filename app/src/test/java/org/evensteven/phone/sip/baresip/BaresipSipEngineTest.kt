package org.evensteven.phone.sip.baresip

import org.evensteven.phone.data.SipAccountRecords
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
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

    private fun startCall(): String {
        engine.syncAccounts(listOf(account()))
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
        duringRouteLookup { port.emit(BaresipNativePort.Event.CallEnded("call-1", "normal")) }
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
        duringRouteLookup { port.emit(BaresipNativePort.Event.CallEnded("call-2", "normal")) }
        val target = startCall()
        port.nextCallId = "call-2"
        val other = engine.makeCall("acc-1", "sip:carol@example.com")!!

        engine.setAudioRoute(target, AudioRoute.SPEAKER)

        assertFalse(engine.hasCall(other))
        assertEquals(listOf(AudioRoute.SPEAKER), port.routesSet)
    }

    @Test
    fun replacementWithSameKeyCannotInheritRouteChange() {
        duringRouteLookup {
            port.emit(BaresipNativePort.Event.CallEnded("call-1", "normal"))
            port.emit(BaresipNativePort.Event.IncomingCall("call-1", "acc-1", "bob", "Bob", false))
        }
        val first = startCall()

        engine.setAudioRoute(first, AudioRoute.SPEAKER)

        assertTrue(engine.hasCall(first))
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
    fun availableRouteIsApplied() {
        val key = startCall()
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertEquals(listOf(AudioRoute.SPEAKER), port.routesSet)
        assertEquals(AudioRoute.SPEAKER, engine.currentRoute(key))
    }

    // --------------------------------------------------------------- calls

    private fun ring(id: String = "acc-1", key: String = "pending") {
        port.emit(BaresipNativePort.Event.IncomingCall(key, id, "101", "Bob"))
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
        port.emit(BaresipNativePort.Event.CallEnded("pending", "late"))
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
        port.emit(BaresipNativePort.Event.Encryption("pending", SipMediaEncryption.NONE))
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
        port.emit(BaresipNativePort.Event.CallEnded("pending", "remote"))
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
        port.emit(BaresipNativePort.Event.IncomingCall("call-9", "acc-1", "+1555", "Bob", true))
        assertEquals(listOf("call-9:acc-1:+1555:Bob:true"), listener.incoming)
        assertTrue(engine.hasCall("call-9"))

        engine.answer("call-9")
        assertEquals(listOf("call-9" to false), port.answered)

        port.emit(BaresipNativePort.Event.CallRinging("call-9", false))
        port.emit(BaresipNativePort.Event.CallConnected("call-9", "opus"))
        port.emit(BaresipNativePort.Event.RemoteHold("call-9", true))
        assertEquals(listOf("call-9:false"), listener.ringing)
        assertEquals(listOf("call-9:opus"), listener.connected)
        assertEquals(listOf("call-9" to true), listener.remoteHold)

        port.emit(BaresipNativePort.Event.CallEnded("call-9", "normal"))
        assertFalse(engine.hasCall("call-9"))
        assertEquals(listOf("call-9:normal"), listener.ended)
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
                port.emit(BaresipNativePort.Event.IncomingCall(key, "acc-1", "+1555", "Bob"))
                port.declineResult = failure
                port.hangupResult = failure
                assertFalse(if (decline) engine.decline(key) else engine.hangup(key))
                assertTrue(engine.hasCall(key))
                assertFalse(listener.ended.contains("$key:normal"))
                port.emit(BaresipNativePort.Event.CallEnded(key, "normal"))
                port.emit(BaresipNativePort.Event.CallEnded(key, "duplicate"))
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
            port.emit(BaresipNativePort.Event.IncomingCall(key, "acc-1", "+1555", "Bob"))
            repeat(2) {
                assertFalse(if (key == "decline") engine.decline(key) else engine.hangup(key))
            }
            assertFalse(engine.hasCall(key))
            port.emit(BaresipNativePort.Event.CallEnded(key, "duplicate"))
        }
        assertEquals(listOf("decline:normal", "hangup:normal"), listener.ended)
        assertEquals(listOf("decline" to false), port.declined)
        assertEquals(listOf("hangup"), port.hungUp)
    }

    @Test
    fun outgoingCallEndedRemovesKey() {
        val key = startCall()
        assertTrue(engine.hasCall(key))
        port.emit(BaresipNativePort.Event.CallEnded(key, "busy"))
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun unencryptedMediaOnMandatoryCallTerminatesIt() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.Encryption(key, SipMediaEncryption.NONE))
        assertEquals(listOf(key), port.hungUp)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
        assertTrue(listener.encryptions.isEmpty())
    }

    @Test
    fun encryptedMediaIsForwarded() {
        val key = startCall()
        port.emit(
            BaresipNativePort.Event.Encryption(key, SipMediaEncryption.SRTP, verified = true, sasToken = "1234"),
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
            override fun hangup(callId: String): BaresipNativePort.Result {
                if (callId == "call-1") error("private native detail")
                return port.hangup(callId)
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
            override fun hangup(callId: String): BaresipNativePort.Result {
                port.emit(BaresipNativePort.Event.CallEnded(callId, "normal"))
                return port.hangup(callId)
            }
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.removeAll()
        port.emit(BaresipNativePort.Event.CallEnded(key, "late"))
        assertEquals(listOf("$key:normal"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun rejectedHangupIsReportedWithoutLeakingTheNativeMessage() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String) =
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
        port.emit(BaresipNativePort.Event.IncomingCall("late", "acc-1", "+1", "Late"))
        assertFalse(engine.hasCall("late"))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(1, port.shutdownCount)
    }

    @Test
    fun removeAllAndCloseAreCleanTeardown() {
        val key = startCall()
        port.emit(BaresipNativePort.Event.CallConnected(key, "opus"))
        engine.removeAll()
        assertTrue(key in port.hungUp)
        assertTrue("acc-1" in port.removed)
        assertFalse(engine.hasCall(key))
        engine.syncAccounts(listOf(account()))
        engine.close()
        assertEquals(1, port.shutdownCount)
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
        port.emit(BaresipNativePort.Event.VideoState(liveKey, true, false, true, true))
        assertEquals(1, listener.audioDevices.size)
        assertEquals(listOf("REGISTER ok"), listener.logs)
        assertEquals(listOf("acc-1:sip:bob:Bob:hello:m-2"), listener.messages)
        assertEquals(listOf("m-2:DELIVERED:"), listener.messageStates)
        assertEquals(listOf("$liveKey:true:false:true:true"), listener.videoStates)
    }
}
