package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #45 F3 dialog-epoch identity: a recycled native id is a new incarnation,
 * stale events from the old incarnation can never touch it, and a live
 * binding is never replaced. The F2 engine epoch (close invalidation) stays
 * orthogonal and is covered by [BaresipSipEngineTest].
 */
class EpochRecycleTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account(mandatory: Boolean = true) = SipAccount(
        id = "acc-1",
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = mandatory,
        enabled = true,
    )

    private fun startCall(callId: String = "call-1", mandatory: Boolean = true): String {
        engine.syncAccounts(listOf(account(mandatory)))
        port.nextCallId = callId
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        return key!!
    }

    @Test
    fun recycledIdReuseBindsNewIncarnationAndLeavesOldKeyAlone() {
        // Optional account: this epoch test covers incarnation identity, not
        // the S4 mandatory-encryption connected gate, which would defer it.
        val first = startCall("call-1", mandatory = false)
        val firstEpoch = port.callEpochs.getValue("call-1")
        port.emitCallConnected("call-1", firstEpoch)
        assertEquals(listOf("call-1:opus"), listener.connected)
        port.emitCallEnded("call-1", firstEpoch)
        assertFalse(engine.hasCall(first))

        port.nextCallId = "call-1"
        val second = engine.makeCall("acc-1", "sip:carol@example.com")!!
        val secondEpoch = port.callEpochs.getValue("call-1")
        assertTrue(secondEpoch > firstEpoch)
        assertEquals("call-1#$secondEpoch", second)
        assertTrue(engine.hasCall(second))
        assertFalse(engine.hasCall(first))

        // Events from the dead incarnation stay stale for the new one.
        port.emitCallRinging("call-1", firstEpoch)
        port.emitCallConnected("call-1", firstEpoch, "stale")
        port.emitCallEnded("call-1", firstEpoch, "late")

        assertTrue(engine.hasCall(second))
        assertEquals(1, listener.connected.size)
        assertEquals(1, listener.ended.size)
        assertTrue(listener.ringing.isEmpty())
    }

    @Test
    fun delayedTerminalAfterRecycleEndsOnlyNewIncarnationOnce() {
        val first = startCall("call-r")
        val firstEpoch = port.callEpochs.getValue("call-r")
        port.emitCallEnded("call-r", firstEpoch)
        assertEquals(listOf("$first:normal"), listener.ended)

        port.nextCallId = "call-r"
        val second = engine.makeCall("acc-1", "sip:carol@example.com")!!
        val secondEpoch = port.callEpochs.getValue("call-r")
        assertEquals("call-r#$secondEpoch", second)

        // Delayed terminal from the dead incarnation: dropped.
        port.emitCallEnded("call-r", firstEpoch, "late")
        assertTrue(engine.hasCall(second))
        assertEquals(1, listener.ended.size)

        // The new incarnation's terminal applies exactly once.
        port.emitCallEnded("call-r", secondEpoch, "remote")
        assertFalse(engine.hasCall(second))
        assertEquals(listOf("$first:normal", "$second:remote"), listener.ended)

        port.emitCallEnded("call-r", secondEpoch, "duplicate")
        assertEquals(2, listener.ended.size)
    }

    @Test
    fun sameEpochDuplicateIncomingDropped() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("in-dup")
        port.emitIncomingCall("in-dup", epoch)
        port.emitIncomingCall("in-dup", epoch)
        assertEquals(1, listener.incoming.size)
        assertTrue(engine.hasCall("in-dup"))
        assertTrue(listener.logs.any { it.contains("duplicate incoming") })
    }

    @Test
    fun recycledIncomingNewEpochBindsAfterOldEnded() {
        engine.syncAccounts(listOf(account()))
        val firstEpoch = port.epochOf("in-r")
        port.emitIncomingCall("in-r", firstEpoch)
        port.emitCallEnded("in-r", firstEpoch)

        // Same epoch after the end is late, not a resurrection.
        port.emitIncomingCall("in-r", firstEpoch)
        assertEquals(1, listener.incoming.size)
        assertFalse(engine.hasCall("in-r"))

        val secondEpoch = port.recycleCallId("in-r")
        port.emitIncomingCall("in-r", secondEpoch)
        assertEquals(2, listener.incoming.size)
        assertTrue(engine.hasCall("in-r#$secondEpoch"))
        assertFalse(engine.hasCall("in-r"))
    }

    @Test
    fun recycledIncomingWhileOldCallLiveIsRefused() {
        engine.syncAccounts(listOf(account()))
        val firstEpoch = port.epochOf("in-live")
        port.emitIncomingCall("in-live", firstEpoch)

        val secondEpoch = port.recycleCallId("in-live")
        port.emitIncomingCall("in-live", secondEpoch)

        assertEquals(1, listener.incoming.size)
        assertTrue(engine.hasCall("in-live"))
        assertTrue(listener.logs.any { it.contains("recycled incoming") })
    }

    @Test
    fun makeCallRefusesRebindWhileNativeIdLive() {
        val first = startCall("call-live")
        port.nextCallId = "call-live"
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        assertTrue(engine.hasCall(first))
        assertTrue(listener.logs.any { it.contains("reused while live") })
    }

    @Test
    fun staleEpochConnectedAndEncryptionAreDroppedWithoutListenerCall() {
        // Optional account as above, so only epoch staleness (not the S4
        // connected gate) can keep the stale events from the listener.
        val first = startCall("call-s", mandatory = false)
        val firstEpoch = port.callEpochs.getValue("call-s")
        port.emitCallEnded("call-s", firstEpoch)
        port.nextCallId = "call-s"
        val second = engine.makeCall("acc-1", "sip:carol@example.com")!!
        val secondEpoch = port.callEpochs.getValue("call-s")
        assertTrue(first != second)

        port.emitCallConnected("call-s", firstEpoch, "opus")
        port.emitEncryption("call-s", firstEpoch, SipMediaEncryption.NONE)

        assertTrue(listener.connected.isEmpty())
        assertTrue(listener.encryptions.isEmpty())
        assertTrue("stale encryption must not hang up", port.hungUp.isEmpty())
        assertTrue(engine.hasCall(second))

        port.emitCallConnected("call-s", secondEpoch, "opus")
        assertEquals(listOf("$second:opus"), listener.connected)
    }

    @Test
    fun staleEpochVideoStateIsSilent() {
        val first = startCall("call-v")
        val firstEpoch = port.callEpochs.getValue("call-v")
        port.emitCallEnded("call-v", firstEpoch)
        port.nextCallId = "call-v"
        engine.makeCall("acc-1", "sip:carol@example.com")!!

        listener.logs.clear()
        port.emitVideoState("call-v", firstEpoch, true, true, true, true)
        assertTrue(listener.videoStates.isEmpty())
        assertTrue("video-state stale drops are silent", listener.logs.isEmpty())
    }

    @Test
    fun reconcileEndQueriesNativeIdWithEntryEpoch() {
        val key = startCall("call-rec")
        val epoch = port.callEpochs.getValue("call-rec")
        port.dialogStates["call-rec"] = BaresipNativePort.DialogState.Ended

        assertFalse(engine.reconcileEnd(key))

        assertEquals(listOf("call-rec" to epoch), port.dialogStateQueries)
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:Call ended"), listener.ended)
    }

    // ---- #44 test-double: dialogState is epoch-scoped ----

    // A recycled native id is a new incarnation: a query naming the dead one
    // must be Unknown, never answered from the replacement's state, and the
    // mismatch is recorded for assertions.
    @Test
    fun staleDialogStateQueryAfterRecycleIsUnknownAndCounted() {
        val firstEpoch = port.mintCallEpoch("call-fs")
        assertEquals(BaresipNativePort.DialogState.Alive, port.dialogState("call-fs", firstEpoch))

        val secondEpoch = port.recycleCallId("call-fs")
        assertTrue(secondEpoch > firstEpoch)
        // Describes the replacement incarnation only.
        port.dialogStates["call-fs"] = BaresipNativePort.DialogState.Ended

        assertEquals(BaresipNativePort.DialogState.Unknown, port.dialogState("call-fs", firstEpoch))
        assertEquals(BaresipNativePort.DialogState.Ended, port.dialogState("call-fs", secondEpoch))

        assertEquals(listOf("call-fs" to firstEpoch), port.staleDialogStateQueries)
        // Both the initial first-epoch query and the replacement query matched
        // the then-current incarnation.
        assertEquals(
            listOf("call-fs" to firstEpoch, "call-fs" to secondEpoch),
            port.matchedDialogStateQueries,
        )
    }

    // An ended incarnation stays Ended for its own epoch, and recycling the
    // id never resurrects it.
    @Test
    fun endedIncarnationIsTerminalForItsEpochOnly() {
        val epoch = port.mintCallEpoch("call-fe")
        port.emitCallEnded("call-fe", epoch)
        assertEquals(BaresipNativePort.DialogState.Ended, port.dialogState("call-fe", epoch))

        val recycled = port.recycleCallId("call-fe")
        assertEquals(BaresipNativePort.DialogState.Unknown, port.dialogState("call-fe", epoch))
        assertEquals(BaresipNativePort.DialogState.Alive, port.dialogState("call-fe", recycled))
        assertEquals(listOf("call-fe" to epoch), port.staleDialogStateQueries)
    }

    // An acknowledged hangup is an Alive -> Ended transition of the exact
    // incarnation the request named.
    @Test
    fun acknowledgedHangupEndsTheIncarnation() {
        val key = startCall("call-fh")
        val epoch = port.callEpochs.getValue("call-fh")

        assertTrue(engine.hangup(key))

        assertEquals(listOf("call-fh"), port.hungUp)
        assertEquals(BaresipNativePort.DialogState.Ended, port.dialogState("call-fh", epoch))
        assertTrue(port.staleDialogStateQueries.isEmpty())
    }

    // Correct-epoch Ended query ends the call exactly once.
    @Test
    fun reconcileEndWithCorrectEpochEndsExactlyOnce() {
        val key = startCall("call-ok")
        val epoch = port.callEpochs.getValue("call-ok")
        port.dialogStates["call-ok"] = BaresipNativePort.DialogState.Ended

        assertFalse(engine.reconcileEnd(key))

        assertEquals(listOf("call-ok" to epoch), port.dialogStateQueries)
        assertEquals(listOf("call-ok" to epoch), port.matchedDialogStateQueries)
        assertTrue(port.staleDialogStateQueries.isEmpty())
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("$key:Call ended"), listener.ended)

        // A duplicate terminal for the same epoch adds no second end.
        port.emitCallEnded("call-ok", epoch, "duplicate")
        assertEquals(1, listener.ended.size)
        assertFalse(engine.hasCall(key))
    }

    // A stale-epoch query must be Unknown, so reconcileEnd keeps the tracked
    // call instead of ending it from the replacement dialog's state.
    @Test
    fun reconcileEndWithStaleEpochKeepsCallAfterRecycle() {
        val key = startCall("call-rst")
        val firstEpoch = port.callEpochs.getValue("call-rst")
        // A refused hangup restores the entry while the native id recycles.
        port.hangupResult = BaresipNativePort.Result.Error(1, "failed")
        port.hangupHook = { port.recycleCallId("call-rst") }

        assertFalse(engine.hangup(key))
        val secondEpoch = port.callEpochs.getValue("call-rst")
        assertTrue(secondEpoch > firstEpoch)
        assertTrue(engine.hasCall(key))
        // The replacement dialog is gone; it is not the tracked incarnation.
        port.dialogStates["call-rst"] = BaresipNativePort.DialogState.Ended

        engine.reconcileEnd(key)

        assertEquals(listOf("call-rst" to firstEpoch), port.dialogStateQueries)
        assertEquals(listOf("call-rst" to firstEpoch), port.staleDialogStateQueries)
        assertTrue(port.matchedDialogStateQueries.isEmpty())
        assertTrue(engine.hasCall(key))
        assertTrue(listener.ended.isEmpty())
    }

    // Regression (#164 review): hangup must remove the entry+binding BEFORE
    // the port call, like the mandatory-encryption terminate path. A
    // synchronous Ended (and any other synchronous call-scoped event) during
    // the port hangup must not translate to the removed incarnation: stale
    // translations are dropped, exactly one end is recorded (keeping the
    // native reason), and nothing resurrects or repeats.
    @Test
    fun synchronousEndedDuringHangupEndsExactlyOnceWithStaleTranslationsDropped() {
        val key = startCall("call-h")
        val epoch = port.callEpochs.getValue("call-h")
        var hasCallDuringPortHangup: Boolean? = null
        port.hangupHook = {
            hasCallDuringPortHangup = engine.hasCall(key)
            port.emitCallConnected("call-h", epoch, "opus")
            port.emitCallRinging("call-h", epoch, false)
            port.emitRemoteHold("call-h", epoch, true)
            port.emitVideoState("call-h", epoch, true, true, false, false)
            port.emitCallEnded("call-h", epoch, "normal")
        }

        assertTrue(engine.hangup(key))

        assertEquals(false, hasCallDuringPortHangup)
        assertEquals(listOf("call-h"), port.hungUp)
        assertEquals(listOf("$key:normal"), listener.ended)
        assertFalse(engine.hasCall(key))
        assertTrue(listener.connected.isEmpty())
        assertTrue(listener.ringing.isEmpty())
        assertTrue(listener.remoteHold.isEmpty())
        assertTrue(listener.videoStates.isEmpty())

        port.emitCallEnded("call-h", epoch, "duplicate")
        assertEquals(listOf("$key:normal"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    // Same remove-first reasoning applies to decline: it previously kept the
    // entry+binding during the port call (with not even a terminating guard),
    // so a synchronous connected could be forwarded for a declining call.
    @Test
    fun synchronousEventsDuringDeclineAreDroppedAndEndOnce() {
        engine.syncAccounts(listOf(account()))
        val epoch = port.epochOf("in-d")
        port.emitIncomingCall("in-d", epoch)
        var hasCallDuringPortDecline: Boolean? = null
        port.declineHook = {
            hasCallDuringPortDecline = engine.hasCall("in-d")
            port.emitCallConnected("in-d", epoch, "opus")
            port.emitCallEnded("in-d", epoch, "normal")
        }

        assertTrue(engine.decline("in-d", false))

        assertEquals(false, hasCallDuringPortDecline)
        assertEquals(listOf("in-d" to false), port.declined)
        assertEquals(listOf("in-d:normal"), listener.ended)
        assertTrue(listener.connected.isEmpty())
        assertFalse(engine.hasCall("in-d"))
    }

    // The teardown window owns the native id: an incoming that recycles it
    // underneath the port call is deferred, never bound while the old
    // incarnation is still being torn down. A confirmed teardown delivers
    // it as a fresh incarnation; the old call still ends exactly once.
    @Test
    fun incomingRecycledDuringHangupIsDeferredThenDelivered() {
        val key = startCall("call-d")
        val firstEpoch = port.callEpochs.getValue("call-d")
        var recycledEpoch = 0L
        port.hangupHook = {
            recycledEpoch = port.recycleCallId("call-d")
            port.emitIncomingCall("call-d", recycledEpoch)
        }

        assertTrue(engine.hangup(key))

        val fresh = "call-d#$recycledEpoch"
        // The in-flight request named E1, never the recycled E2.
        assertEquals(listOf("call-d" to firstEpoch), port.hangupRequests)
        // E1 ended exactly once; the E2 incarnation was never ended.
        assertEquals(listOf("$key:local hangup"), listener.ended)
        // E2 bound only after the teardown completed and surfaced once.
        assertEquals(listOf("$fresh:acc-1:101:Bob:false"), listener.incoming)
        assertTrue(engine.hasCall(fresh))
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("call-d"), port.hungUp)

        // A late hangup that still names E1 is a targeted no-op: the fake
        // epoch log proves it never touched E2.
        assertTrue(port.hangup("call-d", firstEpoch) is BaresipNativePort.Result.Ok)
        assertEquals(listOf("call-d" to firstEpoch), port.staleHangups)
        assertTrue(engine.hasCall(fresh))
        assertEquals(listOf("$key:local hangup"), listener.ended)
    }

    // Same remove-first window for decline: E2 is deferred, the E1 decline
    // happens once, and a late decline naming E1 never touches E2.
    @Test
    fun incomingRecycledDuringDeclineIsDeferredThenDelivered() {
        engine.syncAccounts(listOf(account()))
        val firstEpoch = port.epochOf("in-dd")
        port.emitIncomingCall("in-dd", firstEpoch)
        var recycledEpoch = 0L
        port.declineHook = {
            recycledEpoch = port.recycleCallId("in-dd")
            port.emitIncomingCall("in-dd", recycledEpoch)
        }

        assertTrue(engine.decline("in-dd", false))

        val fresh = "in-dd#$recycledEpoch"
        assertEquals(listOf(Triple("in-dd", firstEpoch, false)), port.declineRequests)
        assertEquals(listOf("in-dd" to false), port.declined)
        assertTrue(listener.ended.isEmpty())
        assertEquals(1, listener.incoming.count { it == "$fresh:acc-1:101:Bob:false" })
        assertTrue(engine.hasCall(fresh))
        assertFalse(engine.hasCall("in-dd"))

        assertTrue(port.decline("in-dd", firstEpoch, true) is BaresipNativePort.Result.Ok)
        assertEquals(listOf(Triple("in-dd", firstEpoch, true)), port.staleDeclines)
        assertTrue(engine.hasCall(fresh))
    }

    // A refused teardown restores the old entry, so the deferred incoming is
    // contradictory and must be dropped fail-closed, never bound over it.
    @Test
    fun incomingRecycledDuringRefusedHangupIsDroppedAndOldCallRestored() {
        val key = startCall("call-e")
        port.hangupResult = BaresipNativePort.Result.Error(1, "failed")
        port.hangupHook = {
            port.emitIncomingCall("call-e", port.recycleCallId("call-e"))
        }

        assertFalse(engine.hangup(key))

        assertTrue(listener.incoming.isEmpty())
        assertTrue(engine.hasCall(key))
        assertTrue(listener.ended.isEmpty())
        assertTrue(listener.logs.any { it.contains("deferred incoming dropped") })
    }

    @Test
    fun queuedEpochEventsFlushInFifoOrderOnEmitterThread() {
        // Optional account as above: FIFO/thread delivery, not the S4 gate.
        engine.syncAccounts(listOf(account(mandatory = false)))
        port.nextCallId = "call-q"
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        val epoch = port.callEpochs.getValue("call-q")
        port.queue(BaresipNativePort.Event.CallRinging(key, epoch, false))
        port.queue(BaresipNativePort.Event.CallConnected(key, epoch, "opus"))
        assertEquals(2, port.queuedEvents.size)
        assertTrue(listener.ringing.isEmpty())
        assertTrue(listener.connected.isEmpty())

        port.flushQueued()

        assertEquals(listOf("$key:false"), listener.ringing)
        assertEquals(listOf("$key:opus"), listener.connected)
        assertTrue(port.emitThreads.all { it === Thread.currentThread() })
    }
}
