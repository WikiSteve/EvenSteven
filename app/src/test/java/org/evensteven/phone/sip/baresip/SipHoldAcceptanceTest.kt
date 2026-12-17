package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for the UnifiedCallCoordinator.setSipHold false-success bug:
 * a rejected native hold must never be reported as accepted, and a call that
 * ends or is replaced by a synchronous callback during the native hold call
 * must not be treated as the same live call afterwards.
 */
class SipHoldAcceptanceTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account() = SipAccount(
        id = "acc-1",
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        enabled = true,
    )

    private fun startCall(callId: String = "call-1"): String {
        engine.syncAccounts(listOf(account()))
        port.nextCallId = callId
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        assertEquals(callId, key)
        return key!!
    }

    @Test
    fun nativeRejectionIsNotAccepted() {
        val key = startCall()
        port.holdResult = BaresipNativePort.Result.Error(488, "hold rejected")
        assertFalse(engine.setHold(key, true))
        assertEquals(listOf(key to true), port.held)
        assertTrue(engine.hasCall(key))
    }

    @Test
    fun nativeAcceptanceIsAccepted() {
        val key = startCall()
        assertTrue(engine.setHold(key, true))
        assertTrue(engine.setHold(key, false))
        assertEquals(listOf(key to true, key to false), port.held)
    }

    @Test
    fun unknownCallIsNotAcceptedAndNeverReachedNative() {
        startCall()
        assertFalse(engine.setHold("nope", true))
        assertTrue(port.held.isEmpty())
    }

    @Test
    fun rejectionDoesNotPoisonLaterAcceptance() {
        val key = startCall()
        port.holdResult = BaresipNativePort.Result.Error(488, "hold rejected")
        assertFalse(engine.setHold(key, true))
        port.holdResult = BaresipNativePort.Result.Ok()
        assertTrue(engine.setHold(key, true))
    }

    @Test
    fun synchronousEndDuringHoldIsNotAcceptedAndDoesNotResurrect() {
        val key = startCall()
        port.onHoldHook = { id, _ -> port.emitCallEnded(id, port.epochOf(id), "normal") }
        assertFalse(engine.setHold(key, true))
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:normal"), listener.ended)
    }

    @Test
    fun synchronousReplacementDuringHoldIsNotAccepted() {
        val key = startCall()
        var replacement: String? = null
        port.onHoldHook = { id, _ ->
            port.emitCallEnded(id, port.epochOf(id), "normal")
            // #45 F3: the recycled native id binds a new logical key.
            port.nextCallId = id
            replacement = engine.makeCall("acc-1", "sip:bob@example.com")
        }
        // The replacement is a different live entry: the in-flight hold was
        // issued against the ended call, not this one.
        assertFalse(engine.setHold(key, true))
        assertNotNull(replacement)
        assertTrue(engine.hasCall(replacement!!))
        port.onHoldHook = null
        assertTrue(engine.setHold(replacement!!, true))
    }

    @Test
    fun nativeAcceptanceIsOnlyAcceptanceNotConfirmation() {
        val key = startCall()
        assertTrue(engine.setHold(key, true))
        // The listener contract has onSipLocalHoldChanged, but this port has no
        // local-hold signal: acceptance must not be reported as either a local
        // or a remote hold confirmation.
        assertTrue(listener.localHold.isEmpty())
        assertTrue(listener.remoteHold.isEmpty())
        assertTrue(engine.hasCall(key))
    }

    @Test
    fun synchronousRemoteHoldDuringAcceptedHoldIsForwarded() {
        val key = startCall()
        port.onHoldHook = { id, _ -> port.emit(BaresipNativePort.Event.RemoteHold(id, true)) }
        assertTrue(engine.setHold(key, true))
        assertEquals(listOf(key to true), listener.remoteHold)
    }

    @Test
    fun synchronousRemoteHoldDuringHoldIsForwarded() {
        val key = startCall()
        port.onHoldHook = { id, _ -> port.emitRemoteHold(id, port.epochOf(id), true) }
        port.holdResult = BaresipNativePort.Result.Error(488, "hold rejected")
        assertFalse(engine.setHold(key, false))
        assertEquals(listOf(key to true), listener.remoteHold)
    }

    @Test
    fun remoteHoldAfterRejectionIsStillForwarded() {
        val key = startCall()
        port.holdResult = BaresipNativePort.Result.Error(488, "hold rejected")
        assertFalse(engine.setHold(key, true))
        port.emitRemoteHold(key, port.epochOf(key), true)
        assertEquals(listOf(key to true), listener.remoteHold)
    }

    @Test
    fun multiCallRejectionAndAcceptanceStayPerCall() {
        val first = startCall("call-1")
        port.nextCallId = "call-2"
        val second = engine.makeCall("acc-1", "sip:carol@example.com")!!
        assertEquals("call-2", second)

        port.holdResult = BaresipNativePort.Result.Error(488, "hold rejected")
        assertFalse(engine.setHold(first, true))
        assertFalse(engine.setHold(second, true))

        port.holdResult = BaresipNativePort.Result.Ok()
        assertTrue(engine.setHold(second, true))
        assertTrue(engine.setHold(first, false))
        assertTrue(engine.hasCall(first))
        assertTrue(engine.hasCall(second))
        assertEquals(
            listOf(first to true, second to true, second to true, first to false),
            port.held,
        )
    }
}
