package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #489 T2: pure mapping from javap-verified Linphone 5.4.129 values into
 * the snapshot extensions. Absence must stay null, never a zero guess.
 */
class LinphoneStatsMappingTest {

    @Test
    fun directionTokensAreStableUpperSnake() {
        assertEquals("SEND_RECV", LinphoneStatsMapping.directionToken("SendRecv"))
        assertEquals("SEND_ONLY", LinphoneStatsMapping.directionToken("SendOnly"))
        assertEquals("RECV_ONLY", LinphoneStatsMapping.directionToken("RecvOnly"))
        assertEquals("INACTIVE", LinphoneStatsMapping.directionToken("Inactive"))
    }

    @Test
    fun invalidOrUnknownDirectionIsWithheld() {
        assertNull(LinphoneStatsMapping.directionToken(null))
        assertNull(LinphoneStatsMapping.directionToken(""))
        assertNull(LinphoneStatsMapping.directionToken("Invalid"))
        assertNull(LinphoneStatsMapping.directionToken("SomethingNew"))
    }

    @Test
    fun cameraFacingUsesTheExistingDeviceNameEvidence() {
        assertEquals("front", LinphoneStatsMapping.cameraFacing("Android video capture: camera2, facing=1"))
        assertEquals("back", LinphoneStatsMapping.cameraFacing("Android video capture: camera2, facing=0"))
        assertEquals("front", LinphoneStatsMapping.cameraFacing("Front Camera"))
        assertEquals("back", LinphoneStatsMapping.cameraFacing("Rear Camera"))
    }

    @Test
    fun noDeviceIsNullButUnclassifiableDeviceIsUnknown() {
        assertNull(LinphoneStatsMapping.cameraFacing(null))
        assertNull(LinphoneStatsMapping.cameraFacing("  "))
        assertEquals("unknown", LinphoneStatsMapping.cameraFacing("Some Capture Device"))
    }

    @Test
    fun bitrateSumsReportedDirections() {
        assertEquals(50f, LinphoneStatsMapping.aggregateBitrateKbps(30f, 20f, null, null))
        assertEquals(80f, LinphoneStatsMapping.aggregateBitrateKbps(30f, 20f, 20f, 10f))
    }

    @Test
    fun bitrateNullOnlyWhenNothingReported() {
        assertNull(LinphoneStatsMapping.aggregateBitrateKbps(null, null, null, null))
        assertEquals(0f, LinphoneStatsMapping.aggregateBitrateKbps(0f, 0f, null, null))
    }

    @Test
    fun bitrateClampsNegativeValues() {
        assertEquals(10f, LinphoneStatsMapping.aggregateBitrateKbps(-5f, 10f, null, null))
    }

    @Test
    fun packetLossKeepsARealZero() {
        assertNull(LinphoneStatsMapping.cumulativePacketLoss(null, null))
        assertEquals(0, LinphoneStatsMapping.cumulativePacketLoss(0, null))
        assertEquals(5, LinphoneStatsMapping.cumulativePacketLoss(3, 2))
        assertEquals(0, LinphoneStatsMapping.cumulativePacketLoss(-1, null))
    }

    @Test
    fun previewSizeRejectsUnsetDefinition() {
        assertEquals(640 to 480, LinphoneStatsMapping.previewSize(640, 480))
        assertNull(LinphoneStatsMapping.previewSize(0, 480))
        assertNull(LinphoneStatsMapping.previewSize(640, 0))
        assertNull(LinphoneStatsMapping.previewSize(-2, -2))
    }
}
