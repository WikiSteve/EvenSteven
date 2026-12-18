package org.evensteven.phone.model

enum class SipMediaEncryption(val shortLabel: String) {
    NONE(""),
    SRTP("SRTP"),
    DTLS("DTLS"),
    ZRTP("ZRTP")
}

enum class SipTransport(val label: String, val defaultPort: Int) {
    UDP("UDP", 5060),
    TCP("TCP", 5060),
    TLS("TLS", 5061)
}

enum class RegistrationState {
    UNREGISTERED,
    REGISTERING,
    REGISTERED,
    ERROR
}

/**
 * Required network (SOCKS5) signaling-proxy type for an account (issue #52).
 *
 * Pure descriptor vocabulary only: naming a type here does not dial anything.
 * [NONE] means no network proxy is required and any proxy fields are ignored.
 * [SOCKS5] means signaling must go through an authenticated SOCKS5 hop;
 * engines without a dialer must refuse the account, never dial direct.
 * UDP-associate is out of scope (signaling here is TCP/TLS).
 */
enum class SignalingProxyType {
    NONE,
    SOCKS5,
}
