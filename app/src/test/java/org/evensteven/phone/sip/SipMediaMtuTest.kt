package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #377 regression pin: the SIP media MTU must keep a full video packet
 * (payload + RTP/SRTP + UDP/IP headers) below the 1280-byte inner MTU of the
 * built-in Tailscale tunnel, with reserve for tunnel encapsulation. At the
 * previous Linphone default (1300) full packets were fragmented and the
 * picture froze.
 */
class SipMediaMtuTest {

    @Test
    fun videoMtuIsTheWebRtcInteropDefault() {
        assertEquals(1200, SipMediaMtu.MEDIA_MTU)
    }

    @Test
    fun worstCaseOnWirePacketFitsTheTunnelMtuWithReserve() {
        assertEquals(1250, SipMediaMtu.WORST_CASE_ON_WIRE)
        assertTrue(
            "worst-case on-wire ${SipMediaMtu.WORST_CASE_ON_WIRE} must stay below tunnel ${SipMediaMtu.TUNNEL_MTU}",
            SipMediaMtu.WORST_CASE_ON_WIRE < SipMediaMtu.TUNNEL_MTU
        )
    }

    @Test
    fun linphoneDefaultWouldHaveExceededTheTunnelMtu() {
        // The pre-fix core default was 1300: payload + headers > 1280.
        val oldDefaultOnWire = 1300 + SipMediaMtu.IP_UDP_OVERHEAD + SipMediaMtu.RTP_SRTP_OVERHEAD
        assertTrue(oldDefaultOnWire > SipMediaMtu.TUNNEL_MTU)
    }
}
