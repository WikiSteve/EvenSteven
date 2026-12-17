package org.evensteven.phone.sip.baresip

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

class LateEventTest {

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

    @Test fun noConnectedAfterEnd() {
        val key=startCall()
        port.emitCallEnded(key, port.epochOf(key), "normal")
        port.emitCallConnected(key, port.epochOf(key), "opus")
        assertTrue(listener.connected.isEmpty())
    }
    @Test fun endOnlyOnce() {
        val key=startCall()
        repeat(2) { port.emitCallEnded(key, port.epochOf(key), "normal") }
        assertEquals(1,listener.ended.size)
    }
    @Test fun connectedDuringLocalHangupIsSuppressed() {
        val key=startCall()
        port.emitCallRinging(key, port.epochOf(key), false)
        // Peer answers at the same moment the local hangup runs: the native
        // layer re-enters with CallConnected from inside port.hangup().
        port.hangupReentersConnected=true
        assertTrue(engine.hangup(key))
        assertTrue("peer answering as local hangup runs must not resurrect the call",listener.connected.isEmpty())
        assertEquals(listOf("$key:local hangup"),listener.ended)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf(key),port.hungUp)
    }
}
