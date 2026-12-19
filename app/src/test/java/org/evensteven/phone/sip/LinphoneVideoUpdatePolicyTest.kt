package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #595 regression pin: while a remote video update is deferred
 * (UpdatedByRemote), the Video tap must ACCEPT the pending update instead of
 * sending a fresh re-INVITE (which liblinphone refuses with rc=-1), and a
 * failed toggle must never report local video as ON.
 */
class LinphoneVideoUpdatePolicyTest {

    @Test
    fun deferredRemoteUpdateAcceptsInsteadOfSending() {
        assertEquals(
            LinphoneVideoUpdatePolicy.Action.ACCEPT_PENDING_UPDATE,
            LinphoneVideoUpdatePolicy.action(deferredRemoteUpdate = true)
        )
    }

    @Test
    fun noPendingUpdateSendsFreshReInvite() {
        assertEquals(
            LinphoneVideoUpdatePolicy.Action.SEND_UPDATE,
            LinphoneVideoUpdatePolicy.action(deferredRemoteUpdate = false)
        )
    }

    @Test
    fun negotiatedLocalVideoNeedsSendDirectionAndCamera() {
        val on = LinphoneVideoUpdatePolicy.negotiated(
            videoEnabled = true, sendDirection = true, recvDirection = true, cameraEnabled = true
        )
        assertTrue(on.local)
        assertTrue(on.remote)

        assertFalse(
            "camera off means local video is off",
            LinphoneVideoUpdatePolicy.negotiated(
                videoEnabled = true, sendDirection = true, recvDirection = true, cameraEnabled = false
            ).local
        )
        assertFalse(
            "recv-only must not claim local video",
            LinphoneVideoUpdatePolicy.negotiated(
                videoEnabled = true, sendDirection = false, recvDirection = true, cameraEnabled = true
            ).local
        )
        assertFalse(
            "video not negotiated means off",
            LinphoneVideoUpdatePolicy.negotiated(
                videoEnabled = false, sendDirection = true, recvDirection = true, cameraEnabled = true
            ).local
        )
    }

    @Test
    fun failedToggleReportsLocalOffAndKeepsNegotiatedRemote() {
        val before = LinphoneVideoUpdatePolicy.Negotiated(local = false, remote = true)
        val after = LinphoneVideoUpdatePolicy.failed(before)
        assertFalse(after.local)
        assertTrue("remote video is independent and must survive the local failure", after.remote)

        val none = LinphoneVideoUpdatePolicy.failed(
            LinphoneVideoUpdatePolicy.Negotiated(local = false, remote = false)
        )
        assertFalse(none.local)
        assertFalse(none.remote)
    }
}
