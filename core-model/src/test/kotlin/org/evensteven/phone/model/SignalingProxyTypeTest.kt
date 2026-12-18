package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Persisted-name pin: `SignalingProxyType` is stored by `.name` in the
 * encrypted accounts blob (SipAccountRecords), so entry names/order are a
 * wire contract from the #11/#16 prerequisite move out of app's sip package.
 */
class SignalingProxyTypeTest {
    @Test
    fun entriesKeepPersistedOrder() {
        assertEquals(
            listOf("NONE", "SOCKS5"),
            SignalingProxyType.entries.map { it.name },
        )
    }
}
