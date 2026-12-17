package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Diagnostic privacy: raw native errors and call/message data must never
 * reach listener.onSipLog (logs) nor leak into sanitized AccountStatus
 * details, while stable operation labels and numeric codes are retained
 * and legitimate functional callbacks keep their payload.
 *
 * Distinctive secret sentinels are placed in native Error.message, SipLog
 * lines, targets, bodies, account ids and call ids. Assertions require
 * that no sentinel ever appears in any log line, and that label+code do.
 */
class DiagnosticPrivacyTest {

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
    ) = SipAccount(
        id = id, displayName = "Alice", username = "alice",
        password = "secret", domain = "example.com", port = 5061,
        transport = transport, mediaEncryption = media,
        mediaEncryptionMandatory = mandatory, enabled = true,
    )

    private fun syncOk() {
        engine.syncAccounts(listOf(account()))
        listener.logs.clear()
        listener.registrations.clear()
    }

    private fun startCall(): String {
        syncOk()
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        listener.logs.clear()
        return key!!
    }

    private fun assertNoSentinel(vararg sentinels: String) {
        for (log in listener.logs) {
            for (s in sentinels) {
                assertFalse("log leaked sentinel '$s': $log", log.contains(s))
            }
        }
    }

    private fun err(code: Int, secret: String) = BaresipNativePort.Result.Error(code, "raw $secret trace sip:secret@hidden")

    // ------------------------------------------------- Result.Error paths

    @Test
    fun makeCallErrorKeepsLabelAndCodeOnly() {
        val secret = "SECRET_MAKECALL_9f27"
        val targetSecret = "TARGET_SECRET_CALL_31"
        syncOk()
        port.makeCallResult = err(403, secret)
        assertEquals(null, engine.makeCall("acc-1", "sip:$targetSecret@example.com"))
        assertNoSentinel(secret, targetSecret)
        assertTrue(listener.logs.any { it.contains("call failed") && it.contains("403") })
    }

    @Test
    fun sendSipMessageErrorKeepsLabelAndCodeOnly() {
        val secret = "SECRET_SENDMSG_71ab"
        val targetSecret = "TARGET_SECRET_MSG_88"
        val bodySecret = "BODY_SECRET_MSG_66"
        syncOk()
        port.messageResult = err(488, secret)
        assertEquals(null, engine.sendSipMessage("acc-1", "sip:$targetSecret@example.com", "hi $bodySecret"))
        assertNoSentinel(secret, targetSecret, bodySecret)
        assertTrue(listener.logs.any { it.contains("SIP message failed") && it.contains("488") })
    }

    @Test
    fun answerErrorKeepsLabelAndCodeOnly() {
        val secret = "SECRET_ANSWER_12cd"
        syncOk()
        val key = "SECRET_INCOMING_KEY"
        port.emitIncomingCall(key, port.epochOf(key), "acc-1", "101", "Bob")
        port.answerResult = err(486, secret)
        engine.answer(key)
        assertNoSentinel(secret, key)
        assertTrue(listener.logs.any { it.contains("answer failed") && it.contains("486") })
    }

    @Test
    fun switchCameraErrorKeepsLabelAndCodeOnly() {
        val secret = "SECRET_CAMERA_55ef"
        startCall()
        port.switchCameraResult = err(500, secret)
        assertFalse(engine.switchCamera())
        assertNoSentinel(secret)
        assertTrue(listener.logs.any { it.contains("camera switch failed") && it.contains("500") })
    }

    @Test
    fun reportPortResultPathsKeepLabelAndCodeOnly() {
        val secret = "SECRET_PORT_33aa"
        val key = startCall()
        val code = 502

        port.videoWindowsResult = err(code, secret)
        engine.setVideoWindows(null, null)
        assertTrue(listener.logs.any { it.contains("setVideoWindows failed") && it.contains("502") })
        listener.logs.clear()

        port.videoEnabledResult = err(code, secret)
        engine.setVideoEnabled(key, true)
        assertTrue(listener.logs.any { it.contains("setVideoEnabled failed") && it.contains("502") })
        listener.logs.clear()

        port.videoUpgradeResult = err(code, secret)
        engine.respondToRemoteVideoUpgrade(key, true)
        assertTrue(listener.logs.any { it.contains("respondToRemoteVideoUpgrade failed") && it.contains("502") })
        listener.logs.clear()

        port.zrtpResult = err(code, secret)
        engine.verifyZrtpSas(key, true)
        assertTrue(listener.logs.any { it.contains("verifyZrtpSas failed") && it.contains("502") })
        listener.logs.clear()

        port.dtmfResult = { err(code, secret) }
        engine.sendDtmf(key, '5')
        assertEquals(listOf("DTMF send failed"), listener.logs)
        listener.logs.clear()

        port.audioRouteResult = err(code, secret)
        engine.setAudioRoute(key, AudioRoute.SPEAKER)
        assertTrue(listener.logs.any { it.contains("setAudioRoute failed") && it.contains("502") })

        assertNoSentinel(secret, key)
    }

    // --------------------------------------------------------- SipLog event

    @Test
    fun nativeSipLogEventIsReplacedWithFixedGenericLine() {
        val secret = "SECRET_SIPLOG_b41e sip:alice:password@hidden.example REGISTER ok"
        port.emit(BaresipNativePort.Event.SipLog(secret))
        assertFalse(listener.logs.isEmpty())
        assertNoSentinel(secret, "SECRET_SIPLOG_b41e", "password@hidden", "REGISTER ok")
        // Exactly one fixed generic diagnostic line, no native content.
        assertEquals(1, listener.logs.size)
        assertTrue(
            "generic line carries no dynamic content: ${listener.logs[0]}",
            listener.logs[0] == "evensteven: native diagnostic" || listener.logs[0].startsWith("evensteven:"),
        )
        assertFalse(listener.logs[0].contains(secret.substringBefore(" ")))
    }

    // ---------------------------------------- AccountStatus sanitization

    @Test
    fun addAccountErrorDetailKeepsCodeDropsMessage() {
        val secret = "SECRET_ADDACC_90d3"
        port.addResult = err(603, secret)
        engine.syncAccounts(listOf(account()))
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertFalse("detail leaked: ${status.detail}", status.detail.contains(secret))
        assertFalse(status.detail.contains("SECRET"))
        assertTrue("detail keeps numeric code: ${status.detail}", status.detail.contains("603"))
        assertNoSentinel(secret)
    }

    @Test
    fun updateAccountErrorKeepsCodeWithoutNativeText() {
        syncOk()
        val secret = "SECRET_UPDATE"
        port.updateResult = err(503, secret)
        engine.syncAccounts(listOf(account().copy(domain = "changed.example.com")))
        assertEquals(1, port.updated.size)
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertEquals("registration failed (503)", status.detail)
        assertNoSentinel(secret)
    }

    @Test
    fun initializeErrorDetailKeepsCodeDropsMessage() {
        val secret = "SECRET_INIT_47c8"
        port.initResult = err(599, secret)
        engine.syncAccounts(listOf(account()))
        val status = listener.registrations.last()
        assertEquals(RegistrationState.ERROR, status.state)
        assertFalse("detail leaked: ${status.detail}", status.detail.contains(secret))
        assertTrue("detail keeps numeric code: ${status.detail}", status.detail.contains("599"))
        assertTrue(status.detail.contains("initialize failed"))
        assertNoSentinel(secret)
    }

    // ------------------------------------------- own log id interpolation

    @Test
    fun accountRejectedLogHasNoDynamicId() {
        val secretId = "SECRET_ACCID_77f0"
        // Mandatory encryption with NONE media is rejected before addAccount.
        engine.syncAccounts(listOf(account(id = secretId, media = SipMediaEncryption.NONE, mandatory = true)))
        assertNoSentinel(secretId)
        assertTrue(listener.logs.any { it.contains("account") && it.contains("rejected") })
    }

    @Test
    fun unknownAccountLogsHaveNoDynamicId() {
        val secretId = "SECRET_UNKNOWNACC_21b9"
        syncOk()
        assertEquals(null, engine.sendSipMessage(secretId, "sip:bob@example.com", "hi"))
        assertEquals(null, engine.makeCall(secretId, "sip:bob@example.com"))
        assertNoSentinel(secretId)
        assertTrue(listener.logs.any { it.contains("unavailable account") })
    }

    @Test
    fun unknownCallLogHasNoDynamicId() {
        val secretKey = "SECRET_UNKNOWN_CALL_08e6"
        engine.answer(secretKey)
        engine.setHold(secretKey, true)
        assertNoSentinel(secretKey)
        assertTrue(listener.logs.any { it.contains("unknown call") })
    }

    @Test
    fun lateEventLogsHaveNoDynamicCallIds() {
        val ghost = "SECRET_GHOST_CALL_6a14"
        val ghostEpoch = port.epochOf(ghost)
        port.emitCallRinging(ghost, ghostEpoch, false)
        port.emitCallConnected(ghost, ghostEpoch, "opus")
        port.emitCallEnded(ghost, ghostEpoch, "normal")
        port.emitRemoteHold(ghost, ghostEpoch, true)
        port.emitEncryption(ghost, ghostEpoch, SipMediaEncryption.NONE)
        assertNoSentinel(ghost)
        assertTrue(listener.logs.any { it.contains("late ringing") })
        assertTrue(listener.logs.any { it.contains("late connect") })
        assertTrue(listener.logs.any { it.contains("duplicate/late end") })
        assertTrue(listener.logs.any { it.contains("late remote-hold") })
        assertTrue(listener.logs.any { it.contains("late encryption") })
    }

    @Test
    fun unencryptedMediaLogHasNoDynamicCallId() {
        val key = startCall()
        // Port makes a recognizable id by default? nextCallId is call-1; use incoming with secret id.
        port.emitIncomingCall("SECRET_INCALL_59d2", port.epochOf("SECRET_INCALL_59d2"), "acc-1", "101", "Bob", false)
        listener.logs.clear()
        port.emitEncryption("SECRET_INCALL_59d2", port.epochOf("SECRET_INCALL_59d2"), SipMediaEncryption.NONE)
        assertNoSentinel("SECRET_INCALL_59d2")
        assertTrue(listener.logs.any { it.contains("unencrypted media") && it.contains("terminating") })
        // Functional callback still fires with the real key (not a log).
        assertTrue(listener.ended.any { it.contains("SECRET_INCALL_59d2") })
    }

    @Test
    fun explicitPlaintextWarningLogHasNoDynamicId() {
        val secretId = "SECRET_PLAIN_ACC_4c90"
        engine.syncAccounts(
            listOf(account(id = secretId, transport = SipTransport.UDP, media = SipMediaEncryption.NONE, mandatory = false)),
        )
        assertNoSentinel(secretId)
        assertTrue(listener.logs.any { it.contains("without encryption") })
    }

    // ------------------------------------------- functional callbacks intact

    @Test
    fun functionalCallbacksStillReceiveLegitData() {
        syncOk()
        // Incoming call number/name.
        port.emitIncomingCall("in-privacy-1", port.epochOf("in-privacy-1"), "acc-1", "+15550001111", "Bob Privacy", true)
        assertEquals(listOf("in-privacy-1:acc-1:+15550001111:Bob Privacy:true"), listener.incoming)

        // Native registration event detail untouched.
        port.emit(BaresipNativePort.Event.Registration("acc-1", port.attempts.getValue("acc-1"), RegistrationState.REGISTERED, "native detail with code 200"))
        assertEquals("native detail with code 200", listener.registrations.last().detail)
        assertEquals(RegistrationState.REGISTERED, listener.registrations.last().state)

        // Message body.
        port.emit(BaresipNativePort.Event.MessageReceived("acc-1", "sip:bob@example.com", "Bob", "hello legit body", "m-legit-1"))
        assertEquals(listOf("acc-1:sip:bob@example.com:Bob:hello legit body:m-legit-1"), listener.messages)

        // Message state error detail untouched.
        port.emit(
            BaresipNativePort.Event.MessageState(
                "m-legit-1", VoipMessageStatus.FAILED, "legit error detail 480",
            ),
        )
        assertEquals(listOf("m-legit-1:FAILED:legit error detail 480"), listener.messageStates)

        // Call ended reason untouched.
        port.emitCallEnded("in-privacy-1", port.epochOf("in-privacy-1"), "legit reason busy")
        assertEquals(listOf("in-privacy-1:legit reason busy"), listener.ended)
    }

    @Test
    fun unsupportedFeatureLabelsRetained() {
        syncOk()
        port.messageResult = BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.SIP_MESSAGE)
        assertEquals(null, engine.sendSipMessage("acc-1", "sip:bob@example.com", "hi"))
        assertTrue(listener.logs.any { it.contains("SIP messaging unsupported") && it.contains("SIP_MESSAGE") })
    }
}
