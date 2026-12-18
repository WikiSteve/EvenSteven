package org.evensteven.phone.model

import java.util.UUID

data class SipAccount(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    val username: String,
    val authUsername: String = "",
    val password: String,
    val domain: String,
    val port: Int = 5060,
    val outboundProxy: String = "",
    // Required network SOCKS5 signaling proxy (issue #52), separate from the
    // SIP outboundProxy above. Defaults preserve existing behavior. The
    // password rides the same encrypted accounts blob as the SIP password
    // (SipAccountRepository); it never enters the signaling descriptor.
    val signalingProxyType: SignalingProxyType = SignalingProxyType.NONE,
    val signalingProxyHost: String = "",
    val signalingProxyPort: Int? = null,
    val signalingProxyUsername: String = "",
    val signalingProxyPassword: String = "",
    val signalingProxyAuthRequired: Boolean = false,
    // Required media-relay policy (issue #53), separate from the signaling
    // proxy fields above. Defaults preserve existing behavior; RELAY_ONLY
    // is refused by both engines while no TURN relay can be configured.
    val mediaRelayPolicy: MediaRelayPolicy = MediaRelayPolicy.OFF,
    val transport: SipTransport = SipTransport.UDP,
    val preset: ProviderPreset = ProviderPreset.CUSTOM,
    val enabled: Boolean = true,
    val useEmbeddedTailscale: Boolean = false,
    val mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
    val mediaEncryptionMandatory: Boolean = false,
    val registerExpirySec: Int = 180,
    val keepAliveIntervalSec: Int = 25,
    val requiresPolicyReview: Boolean = false
) {
    val cleanUser: String
        get() = username.trim().substringBefore('@')

    val effectiveAuthUser: String
        get() = authUsername.trim().ifBlank { cleanUser }

    val sipUri: String
        get() = "sip:$cleanUser@${domain.trim()}"

    val effectiveLabel: String
        get() = displayName.trim().ifBlank { domain.trim().ifBlank { cleanUser } }
}

data class AccountStatus(
    val accountId: String,
    val state: RegistrationState = RegistrationState.UNREGISTERED,
    val detail: String = ""
)
