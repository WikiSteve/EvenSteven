package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.VoipEngineListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Mandatory encryption must be an immutable per-call snapshot taken
 * at call creation. Removing or replacing the account
 * afterwards must not silently weaken a live mandatory call, and a later
 * strengthening must not retroactively change an optional call either.
 * Fresh calls take a fresh snapshot from the then-current account.
 * Unknown/ended handles stay suppressed with no duplicate end, including
 * when the native hangup re-enters synchronously with CallEnded.
 */
class PerCallMandatoryEncryptionTest {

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

    private fun mandatoryAccount() = account()

    private fun optionalAccount() = account(
        transport = SipTransport.UDP, media = SipMediaEncryption.NONE, mandatory = false,
    )

    private fun makeCall(nextId: String): String {
        port.nextCallId = nextId
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull(key)
        return key!!
    }

    private fun incoming(callId: String) {
        port.emitIncomingCall(callId, port.epochOf(callId), "acc-1", "101", "Bob", false)
        assertTrue(engine.hasCall(callId))
    }

    private fun emitNone(key: String) =
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.NONE)

    private fun assertTerminatedOnce(key: String) {
        assertFalse(engine.hasCall(key))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
        assertTrue(listener.encryptions.isEmpty())
    }

    private fun assertForwardedNone(key: String) {
        assertTrue(engine.hasCall(key))
        assertTrue(port.hungUp.isEmpty())
        assertTrue(listener.ended.isEmpty())
        assertEquals(listOf(Triple(key, SipMediaEncryption.NONE, false)), listener.encryptions)
    }

    // ---- mandatory at creation, then weakened by replacement/removal ----

    @Test fun outboundRenegotiationCannotReplaceMandatorySrtpWithDtls() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("out")
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.DTLS)))
        repeat(2) { port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.DTLS) }

        assertFalse(engine.hasCall(key))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(listOf("$key:unexpected media encryption"), listener.ended)
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, false)), listener.encryptions)
    }

    @Test fun incomingMandatoryDtlsRejectsSrtpEvenAfterAccountRemoval() {
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.DTLS)))
        incoming("in")
        engine.syncAccounts(emptyList())
        port.emitEncryption("in", port.epochOf("in"), SipMediaEncryption.SRTP)

        assertFalse(engine.hasCall("in"))
        assertEquals(listOf("in"), port.hungUp)
        assertTrue(listener.encryptions.isEmpty())
    }

    @Test fun optionalEncryptionStillReportsTheNegotiatedMode() {
        engine.syncAccounts(listOf(account(mandatory = false)))
        val key = makeCall("optional")
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.DTLS)

        assertTrue(engine.hasCall(key))
        assertEquals(listOf(Triple(key, SipMediaEncryption.DTLS, false)), listener.encryptions)
    }

    @Test fun mandatoryOutgoingReplacementToOptionalNoneTerminates() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        engine.syncAccounts(listOf(optionalAccount()))
        emitNone(key)
        assertTerminatedOnce(key)
    }

    @Test fun mandatoryOutgoingRemovalNoneTerminates() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        engine.syncAccounts(emptyList())
        assertEquals(listOf("acc-1"), port.removed)
        assertTrue(engine.hasCall(key)) // entry survives removal (B321 U1)
        emitNone(key)
        assertTerminatedOnce(key)
    }

    @Test fun mandatoryIncomingReplacementToOptionalNoneTerminates() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("in-1")
        engine.syncAccounts(listOf(optionalAccount()))
        emitNone("in-1")
        assertTerminatedOnce("in-1")
    }

    @Test fun mandatoryConnectedIncomingRemovalNoneTerminates() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("in-1")
        port.emitCallConnected("in-1", port.epochOf("in-1"), "opus")
        engine.syncAccounts(emptyList())
        emitNone("in-1")
        assertTerminatedOnce("in-1")
    }

    // ---- fresh calls take a fresh snapshot ----

    @Test fun freshOptionalAfterReplacementUnaffected() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        makeCall("call-1")
        engine.syncAccounts(listOf(optionalAccount()))
        val fresh = makeCall("call-2")
        emitNone(fresh)
        assertForwardedNone(fresh)
    }

    @Test fun freshOptionalAfterRemovalReaddUnaffectedOldStillMandatory() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val old = makeCall("call-1")
        engine.syncAccounts(emptyList())
        engine.syncAccounts(listOf(optionalAccount()))
        val fresh = makeCall("call-2")
        emitNone(fresh)
        assertForwardedNone(fresh)
        // The pre-removal call keeps its mandatory snapshot.
        emitNone(old)
        assertFalse(engine.hasCall(old))
        assertEquals(listOf(old), port.hungUp)
        assertEquals(listOf("$old:unencrypted media rejected"), listener.ended)
    }

    @Test fun twoCallsIndependentSnapshots() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val first = makeCall("call-1") // mandatory snapshot
        engine.syncAccounts(listOf(optionalAccount()))
        val second = makeCall("call-2") // optional snapshot
        emitNone(second)
        assertForwardedNone(second)
        emitNone(first)
        assertFalse(engine.hasCall(first))
        assertTrue(engine.hasCall(second))
        assertEquals(listOf(first), port.hungUp)
        assertEquals(listOf("$first:unencrypted media rejected"), listener.ended)
    }

    // ---- snapshot is frozen in both directions ----

    @Test fun optionalAtCreationStrengthenedReplacementNoneForwarded() {
        engine.syncAccounts(listOf(optionalAccount()))
        val key = makeCall("call-1")
        engine.syncAccounts(listOf(mandatoryAccount()))
        emitNone(key)
        assertForwardedNone(key)
    }

    // ---- preserved valid paths ----

    @Test fun mandatorySrtpForwardedAfterOptionalReplacement() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        engine.syncAccounts(listOf(optionalAccount()))
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP, verified = true)
        assertTrue(engine.hasCall(key))
        assertTrue(port.hungUp.isEmpty())
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, true)), listener.encryptions)
    }

    @Test fun mandatoryStillMandatoryReplacementNoneTerminates() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.DTLS, mandatory = true)))
        emitNone(key)
        assertTerminatedOnce(key)
    }

    @Test fun nonMandatoryFromStartNoneForwarded() {
        engine.syncAccounts(listOf(optionalAccount()))
        val key = makeCall("call-1")
        emitNone(key)
        assertForwardedNone(key)
    }

    // ---- unknown handles / exactly-once / reentrancy ----

    @Test fun unknownHandleEncryptionSuppressed() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        emitNone("ghost")
        assertTrue(port.hungUp.isEmpty())
        assertTrue(listener.ended.isEmpty())
        assertTrue(listener.encryptions.isEmpty())
        assertTrue(listener.logs.any { it.contains("late encryption for ended call suppressed") })
        assertTrue(listener.logs.none { it.contains("ghost") })
    }

    @Test fun duplicateNoneAfterTerminationSuppressedExactlyOnce() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        emitNone(key)
        assertTerminatedOnce(key)
        emitNone(key)
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        assertEquals(listOf(key), port.hungUp)
        assertEquals(listOf("$key:unencrypted media rejected"), listener.ended)
    }

    @Test fun reentrantHangupExactlyOnceAfterOptionalReplacement() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        engine.syncAccounts(listOf(optionalAccount()))
        port.hangupReentersEnd = true
        emitNone(key)
        assertTerminatedOnce(key)
    }

    // The mandatory-terminate hangup owns the native id too: a recycled
    // incoming during the port call is deferred and delivered afterwards,
    // while the security-relevant reason still ends the old call once.
    @Test fun recycledIncomingDuringMandatoryTerminationDeliveredAfter() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        val firstEpoch = port.callEpochs.getValue("call-1")
        var freshEpoch = 0L
        port.hangupHook = {
            freshEpoch = port.recycleCallId("call-1")
            port.emitIncomingCall("call-1", freshEpoch, "acc-1", "101", "Bob", false)
        }
        emitNone(key)
        assertTerminatedOnce(key)
        val fresh = "call-1#$freshEpoch"
        // The terminate request named E1, never the recycled E2.
        assertEquals(listOf("call-1" to firstEpoch), port.hangupRequests)
        assertEquals(listOf("$fresh:acc-1:101:Bob:false"), listener.incoming)
        assertTrue(engine.hasCall(fresh))
        // A late hangup naming E1 is a targeted no-op and cannot kill E2.
        assertTrue(port.hangup("call-1", firstEpoch) is BaresipNativePort.Result.Ok)
        assertEquals(listOf("call-1" to firstEpoch), port.staleHangups)
        assertTrue(engine.hasCall(fresh))
    }

    // ---- connected gate: mandatory calls connect only after encryption ----

    private fun connected(key: String, codec: String = "opus") =
        port.emitCallConnected(key, port.epochOf(key), codec)

    @Test fun mandatoryConnectedFirstHeldUntilMatchingEncryption() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        assertTrue(listener.connected.isEmpty())

        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        assertEquals(listOf("$key:opus"), listener.connected)
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, false)), listener.encryptions)
        assertTrue(engine.hasCall(key))
    }

    @Test fun mandatoryConnectedFirstConnectsBeforeForwardingEncryption() {
        val order = mutableListOf<String>()
        engine = BaresipSipEngine(port, object : VoipEngineListener by listener {
            override fun onCallConnected(callKey: String, codecName: String) {
                order += "connected"
                listener.onCallConnected(callKey, codecName)
            }

            override fun onCallEncryptionChanged(
                callKey: String,
                encryption: SipMediaEncryption,
                verified: Boolean,
                sasToken: String,
            ) {
                order += "encryption"
                listener.onCallEncryptionChanged(callKey, encryption, verified, sasToken)
            }
        })
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)

        assertEquals(listOf("connected", "encryption"), order)
        assertEquals(listOf("$key:opus"), listener.connected)
    }

    @Test fun mandatoryConnectedFirstNoneEncryptionTerminatesWithoutConnect() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        emitNone(key)
        assertTerminatedOnce(key)
        assertTrue(listener.connected.isEmpty())
    }

    @Test fun mandatoryConnectedFirstWrongEncryptionTerminatesWithoutConnect() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.DTLS)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(listOf("$key:unexpected media encryption"), listener.ended)
        assertTrue(listener.connected.isEmpty())

        // The entry is gone: a later matching mode cannot connect it anymore.
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        assertEquals(listOf(key), port.hungUp)
        assertTrue(listener.connected.isEmpty())
    }

    @Test fun mandatoryIncomingConnectedFirstHeldUntilMatchingEncryption() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("in-1")
        connected("in-1")
        assertTrue(listener.connected.isEmpty())

        port.emitEncryption("in-1", port.epochOf("in-1"), SipMediaEncryption.SRTP)
        assertEquals(listOf("in-1:opus"), listener.connected)
    }

    @Test fun optionalConnectedFirstForwardedImmediately() {
        engine.syncAccounts(listOf(optionalAccount()))
        val key = makeCall("call-1")
        connected(key)
        assertEquals(listOf("$key:opus"), listener.connected)
        emitNone(key)
        assertForwardedNone(key)
    }

    @Test fun confirmedBeforeConnectedForwardedImmediately() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        connected(key)
        assertEquals(listOf("$key:opus"), listener.connected)
        assertEquals(listOf(Triple(key, SipMediaEncryption.SRTP, false)), listener.encryptions)
    }

    @Test fun endedBeforeEncryptionNeverEmitsDeferredConnected() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        port.emitCallEnded(key, port.epochOf(key), "normal")
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        assertTrue(listener.connected.isEmpty())
        assertTrue(listener.encryptions.isEmpty())
        assertEquals(listOf("$key:normal"), listener.ended)
    }

    @Test fun removeAllDropsPendingConnected() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        engine.removeAll()
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        assertTrue(listener.connected.isEmpty())
        assertTrue(listener.encryptions.isEmpty())
    }

    @Test fun localHangupDropsPendingConnected() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val key = makeCall("call-1")
        connected(key)
        assertTrue(engine.hangup(key))
        port.emitEncryption(key, port.epochOf(key), SipMediaEncryption.SRTP)
        assertTrue(listener.connected.isEmpty())
        assertTrue(listener.encryptions.isEmpty())
    }

    // ---- #49 residual: INVITE-time pin survives edits while ringing ----

    @Test fun incomingMandatoryAtInviteStaysMandatoryAfterEditToOptional() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("in-edit")
        engine.syncAccounts(listOf(account(mandatory = false)))
        emitNone("in-edit")
        assertTerminatedOnce("in-edit")
    }

    @Test fun incomingOptionalAtInviteStaysOptionalAfterEditToMandatory() {
        engine.syncAccounts(listOf(account(mandatory = false)))
        incoming("in-edit")
        engine.syncAccounts(listOf(mandatoryAccount()))
        emitNone("in-edit")
        assertForwardedNone("in-edit")
    }

    @Test fun answeredIncomingKeepsInvitePinAfterEdit() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("in-answer")
        engine.answer("in-answer")
        engine.syncAccounts(listOf(account(mandatory = false)))
        port.emitCallConnected("in-answer", port.epochOf("in-answer"), "opus")
        emitNone("in-answer")
        assertTerminatedOnce("in-answer")
    }

    @Test fun answeredIncomingKeepsOptionalInvitePinAfterStrengthen() {
        engine.syncAccounts(listOf(account(mandatory = false)))
        incoming("in-answer")
        engine.answer("in-answer")
        engine.syncAccounts(listOf(mandatoryAccount()))
        port.emitCallConnected("in-answer", port.epochOf("in-answer"), "opus")
        emitNone("in-answer")
        assertForwardedNone("in-answer")
    }

    @Test fun nextIncomingAfterEditUsesEditedValues() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("first")
        engine.syncAccounts(listOf(account(mandatory = false)))
        incoming("second")
        emitNone("second")
        assertForwardedNone("second")
        // The earlier ringing call keeps its own INVITE-time snapshot.
        emitNone("first")
        assertFalse(engine.hasCall("first"))
        assertEquals(listOf("first"), port.hungUp)
        assertEquals(listOf("first:unencrypted media rejected"), listener.ended)
    }

    @Test fun unchangedIncomingAccountStillEnforcesMandatory() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("in-stable")
        emitNone("in-stable")
        assertTerminatedOnce("in-stable")
    }

    @Test fun incomingEditDoesNotChangeOutgoingPin() {
        engine.syncAccounts(listOf(mandatoryAccount()))
        val outgoing = makeCall("out-edit")
        incoming("in-edit")
        engine.syncAccounts(listOf(account(mandatory = false)))
        emitNone(outgoing)
        assertTerminatedOnce(outgoing)
    }

    @Test fun nextIncomingAfterStrengthenUsesMandatory() {
        engine.syncAccounts(listOf(account(mandatory = false)))
        incoming("first")
        engine.syncAccounts(listOf(mandatoryAccount()))
        incoming("second")
        emitNone("second")
        assertTerminatedOnce("second")
        // The earlier ringing call keeps its optional INVITE-time snapshot.
        emitNone("first")
        assertEquals(listOf("second"), port.hungUp)
        assertEquals(listOf("second:unencrypted media rejected"), listener.ended)
        assertEquals(listOf(Triple("first", SipMediaEncryption.NONE, false)), listener.encryptions)
    }

    @Test fun incomingEditDoesNotChangePinnedMode() {
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.DTLS)))
        incoming("in-mode")
        engine.syncAccounts(listOf(account(media = SipMediaEncryption.SRTP, mandatory = false)))
        port.emitEncryption("in-mode", port.epochOf("in-mode"), SipMediaEncryption.SRTP)
        assertFalse(engine.hasCall("in-mode"))
        assertEquals(listOf("in-mode"), port.hungUp)
        assertEquals(listOf("in-mode:unexpected media encryption"), listener.ended)
        assertTrue(listener.encryptions.isEmpty())
    }
}
