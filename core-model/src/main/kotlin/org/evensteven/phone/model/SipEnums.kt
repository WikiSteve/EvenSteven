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
 * Per-account media-relay policy (issue #53), separate from signaling:
 * this names whether RTP media itself must traverse a TURN relay, never
 * whether signaling goes via the embedded tsnet relay
 * (`SignalingRoute.requiresRelay`) or the #52 SOCKS5 signaling proxy.
 *
 * Pure vocabulary only: naming a value enables nothing. [OFF] is the
 * legacy default (direct media, as today). [RELAY_PREFERRED] is advisory
 * only until a TURN surface exists. [RELAY_ONLY] means media must use a
 * relay and direct media must never fall back; with no TURN configured
 * (today: always, no endpoint field exists) engines refuse the account.
 * Deliberately no label resources: no UI consumes this yet.
 */
enum class MediaRelayPolicy {
    OFF,
    RELAY_PREFERRED,
    RELAY_ONLY
}

/**
 * Curated global catalog of popular VoIP / SIP providers across regions.
 * Brand names are universal proper nouns; LOCAL_PBX and CUSTOM carry localized
 * names via the app-side `ProviderPreset.nameRes` extension in :app.
 */
enum class ProviderPreset(
    val brandName: String,
    val regionTag: String,
    val defaultDomain: String,
    val defaultPort: Int,
    val defaultTransport: SipTransport
) {
    LOCAL_PBX(
        brandName = "Local PBX / LAN",
        regionTag = "LAN",
        defaultDomain = "192.168.1.10",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    TAILSCALE_PBX(
        brandName = "Tailscale PBX",
        regionTag = "Tailnet",
        defaultDomain = "pbx.ts.net",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    // Self-hosted: each company has its own SIP domain, so the domain is left for the user.
    Q_PBX(
        brandName = "Q-PBX",
        regionTag = "Self-hosted",
        defaultDomain = "",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    LINPHONE(
        brandName = "Linphone.org",
        regionTag = "Global",
        defaultDomain = "sip.linphone.org",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    VOIP_MS(
        brandName = "VoIP.ms",
        regionTag = "US/CA",
        defaultDomain = "atlanta1.voip.ms",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    TELNYX(
        brandName = "Telnyx",
        regionTag = "Global",
        defaultDomain = "sip.telnyx.com",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    TWILIO(
        brandName = "Twilio",
        regionTag = "Global",
        defaultDomain = "example.pstn.twilio.com",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    ONSIP(
        brandName = "OnSIP",
        regionTag = "US",
        defaultDomain = "sip.onsip.com",
        defaultPort = 5061,
        defaultTransport = SipTransport.TLS
    ),
    CALLCENTRIC(
        brandName = "Callcentric",
        regionTag = "US/Intl",
        defaultDomain = "callcentric.com",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    SIPGATE(
        brandName = "sipgate",
        regionTag = "DE/UK",
        defaultDomain = "sipgate.de",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    FRITZBOX(
        brandName = "FRITZ!Box",
        regionTag = "DE/EU",
        defaultDomain = "fritz.box",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    OVH_TELECOM(
        brandName = "OVHcloud",
        regionTag = "FR/EU",
        defaultDomain = "sip.ovh.net",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    ZADARMA(
        brandName = "Zadarma",
        regionTag = "EU/Global",
        defaultDomain = "sip.zadarma.com",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    SIPNET(
        brandName = "SIPNET",
        regionTag = "CIS/Global",
        defaultDomain = "sipnet.ru",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    MANGO_OFFICE(
        brandName = "Mango Office",
        regionTag = "CIS",
        defaultDomain = "vpbx.mangosip.ru",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    BRASTEL(
        brandName = "Brastel 050",
        regionTag = "JP",
        defaultDomain = "sip.brastel.ne.jp",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    ),
    CUSTOM(
        brandName = "Custom SIP",
        regionTag = "",
        defaultDomain = "",
        defaultPort = 5060,
        defaultTransport = SipTransport.UDP
    )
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
    SOCKS5
}
