package org.evensteven.phone.sip

import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LinphoneRegistrationFieldsTest {
    private val account = SipAccount(
        displayName = "Test", username = "alice", authUsername = "a",
        password = "b|c", domain = "example.org"
    )

    private fun SipAccount.fields() = linphoneRegistrationFields(null, "")

    @Test fun changingFieldBoundariesRequiresRegistration() {
        assertNotEquals(account.fields(), account.copy(authUsername = "a|b", password = "c").fields())
        assertNotEquals(
            account.copy(authUsername = "a|", password = "").fields(),
            account.copy(password = "|").fields()
        )
        assertNotEquals(
            account.copy(password = "b", domain = "c|example.org").fields(),
            account.fields()
        )
    }

    @Test fun equivalentConfigurationCanKeepRegistration() {
        assertEquals(account.fields(), account.copy(username = "alice@example.org", authUsername = " a ").fields())
    }

    @Test fun routingAndMediaPolicyChangesRequireRegistration() {
        assertNotEquals(account.fields(), account.linphoneRegistrationFields(5061, ""))
        assertNotEquals(account.fields(), account.linphoneRegistrationFields(null, "pn-param=test"))
        assertNotEquals(account.fields(), account.copy(mediaEncryptionMandatory = true).fields())
    }

    @Test fun mediaRelayPolicyChangesRequireRegistration() {
        assertNotEquals(
            account.fields(),
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED).fields(),
        )
        assertNotEquals(
            account.fields(),
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY).fields(),
        )
        assertNotEquals(
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_PREFERRED).fields(),
            account.copy(mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY).fields(),
        )
    }

    @Test fun signalingProxyChangesRequireRegistration() {
        val withProxy = account.copy(
            signalingProxyType = SignalingProxyType.SOCKS5,
            signalingProxyHost = "socks.example",
            signalingProxyPort = 1080,
            signalingProxyUsername = "socks-user",
            signalingProxyPassword = "proxy-secret",
            signalingProxyAuthRequired = true,
        )
        assertNotEquals(account.fields(), withProxy.fields())
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyPassword = "rotated-secret").fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyHost = "other-socks.example").fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyPort = 1081).fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyUsername = "other-user").fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyAuthRequired = false).fields(),
        )
        assertNotEquals(
            withProxy.fields(),
            withProxy.copy(signalingProxyPort = null).fields(),
        )
    }
}
