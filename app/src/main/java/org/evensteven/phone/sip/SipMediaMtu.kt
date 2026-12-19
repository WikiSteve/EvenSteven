package org.evensteven.phone.sip

/**
 * Issue #377: video packet-size cap for the SIP media path.
 *
 * Deployed evidence (Steve/Shri call 2026-12-19, steve-call counters/log
 * lines): the built-in Tailscale tunnel advertises a 1280-byte inner MTU,
 * while the Linphone core default MTU (1300) plus RTP/SRTP/UDP/IP headers
 * produced full video packets of 1290 bytes and up. Every full packet was
 * fragmented inside the tunnel, and fragment spells on the PVE path lost
 * continuations ("FU continuation but no start"), freezing/blocking the
 * picture.
 *
 * 1200 is the WebRTC interop default. Worst case on the wire is
 * 1200 + 28 (IPv4+UDP) + 22 (RTP header + SRTP auth tag) = 1250 bytes,
 * 30 bytes below the 1280 tunnel MTU as reserve for tunnel encapsulation.
 * Audio is unaffected: 20 ms G.711 is 160 bytes.
 *
 * Applied to every line, not only tunnel lines: SOCKS5/TURN and mobile
 * paths add their own overhead and only benefit, and no supported codec
 * needs the extra 100 bytes of payload.
 *
 * Baresip parity: baresip's video encoder packet size is the compile-time
 * PKT_SIZE in src/video.c; scripts/build-baresip.sh patches it to
 * [MEDIA_MTU] (the native artifact is rebuilt by the build, never committed
 * to the payload).
 */
internal object SipMediaMtu {

    /** Inner MTU of the deployed Tailscale/WireGuard tunnel. */
    const val TUNNEL_MTU: Int = 1280

    /** IPv4 (20) + UDP (8) header bytes around the RTP packet. */
    const val IP_UDP_OVERHEAD: Int = 28

    /** RTP header (12) + SRTP authentication tag (10). */
    const val RTP_SRTP_OVERHEAD: Int = 22

    /** MTU handed to the Linphone core ([org.linphone.core.Core.setMtu]). */
    const val MEDIA_MTU: Int = 1200

    /** Largest worst-case on-wire packet at [MEDIA_MTU]. */
    const val WORST_CASE_ON_WIRE: Int = MEDIA_MTU + IP_UDP_OVERHEAD + RTP_SRTP_OVERHEAD
}
