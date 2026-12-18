package org.evensteven.phone.data

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SipAccountRecordsTest {
    private fun line(id: String) = JSONObject()
        .put("id", id).put("username", "alice").put("password", "")
        .put("domain", "example.invalid").put("enabled", true)

    @Test fun absentFieldsKeepLegacyDefaults() {
        val account = SipAccountRecords.decode(JSONArray().put(line("old")).toString()).accounts.single()
        assertTrue(account.enabled)
        assertFalse(account.requiresPolicyReview)
        assertEquals(SipTransport.UDP, account.transport)
        assertEquals(SipMediaEncryption.NONE, account.mediaEncryption)
        assertEquals(MediaRelayPolicy.OFF, account.mediaRelayPolicy)
        assertEquals(SignalingProxyType.NONE, account.signalingProxyType)
        assertEquals("", account.signalingProxyHost)
        assertNull(account.signalingProxyPort)
        assertEquals("", account.signalingProxyUsername)
        assertEquals("", account.signalingProxyPassword)
        assertFalse(account.signalingProxyAuthRequired)
    }

    @Test fun unknownPolicyStaysDisabledAcrossUnrelatedSaveAndRestart() {
        for ((key, value) in listOf(
            "transport" to "new-protocol", "transport" to JSONObject.NULL,
            "mediaEncryption" to "future", "mediaEncryption" to 3,
            "mediaEncryptionMandatory" to "true", "mediaEncryptionMandatory" to JSONObject.NULL
        )) {
            val raw = JSONArray().put(line("a").put(key, value)).put(line("b"))
            val records = SipAccountRecords.decode(raw.toString())
            val bad = records.accounts.first()
            assertTrue(key, bad.requiresPolicyReview)
            assertFalse(key, bad.enabled)
            assertSame(records, records.save(bad.copy(enabled = true)))
            val saved = records.save(records.accounts.last().copy(displayName = "Office"))
            val encoded = saved.encode()
            assertEquals(value, JSONArray(encoded).getJSONObject(0).get(key))
            val restored = SipAccountRecords.decode(encoded)
            assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
            assertEquals("Office", restored.accounts.last().displayName)
            assertEquals("b", restored.delete("a").accounts.single().id)
        }
    }

    @Test fun requiredEncryptionWithoutAModeCannotRegister() {
        val raw = JSONArray().put(line("a").put("mediaEncryptionMandatory", true))
        val account = SipAccountRecords.decode(raw.toString()).accounts.single()
        assertFalse(account.enabled)
        assertTrue(account.requiresPolicyReview)
    }

    @Test fun explicitRepairStaysOffUntilEnabled() {
        val raw = JSONArray().put(line("a").put("transport", "unknown"))
        val records = SipAccountRecords.decode(raw.toString())
        val repaired = records.accounts.single().copy(transport = SipTransport.TLS,
            mediaEncryption = SipMediaEncryption.SRTP, mediaEncryptionMandatory = true,
            requiresPolicyReview = false)
        val saved = SipAccountRecords.decode(records.save(repaired).encode())
        assertFalse(saved.accounts.single().enabled)
        assertEquals(repaired, saved.accounts.single())
        assertTrue(saved.save(repaired.copy(enabled = true)).accounts.single().enabled)
    }

    @Test fun unknownSignalingProxyTypeStaysDisabledAcrossSave() {
        val raw = JSONArray().put(line("a").put("signalingProxyType", "future-socks")).put(line("b"))
        val records = SipAccountRecords.decode(raw.toString())
        val bad = records.accounts.first()
        assertTrue(bad.requiresPolicyReview)
        assertFalse(bad.enabled)
        assertEquals(SignalingProxyType.NONE, bad.signalingProxyType)
        assertSame(records, records.save(bad.copy(enabled = true)))
        val encoded = records.save(records.accounts.last().copy(displayName = "Office")).encode()
        assertEquals("future-socks", JSONArray(encoded).getJSONObject(0).get("signalingProxyType"))
        val restored = SipAccountRecords.decode(encoded)
        assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
        assertEquals("Office", restored.accounts.last().displayName)
    }

    @Test fun signalingProxyFieldsRoundTripIncludingPassword() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        val withProxy = records.accounts.single().copy(
            signalingProxyType = SignalingProxyType.SOCKS5,
            signalingProxyHost = "socks-sentinel.example",
            signalingProxyPort = 1081,
            signalingProxyUsername = "proxy-user-sentinel",
            signalingProxyPassword = "PROXY_SECRET_SENTINEL",
            signalingProxyAuthRequired = true,
        )
        val encoded = records.save(withProxy).encode()
        val stored = JSONArray(encoded).getJSONObject(0)
        assertEquals("SOCKS5", stored.getString("signalingProxyType"))
        assertEquals("socks-sentinel.example", stored.getString("signalingProxyHost"))
        assertEquals(1081, stored.getInt("signalingProxyPort"))
        assertEquals("proxy-user-sentinel", stored.getString("signalingProxyUsername"))
        assertEquals("PROXY_SECRET_SENTINEL", stored.getString("signalingProxyPassword"))
        assertTrue(stored.getBoolean("signalingProxyAuthRequired"))
        val restored = SipAccountRecords.decode(encoded).accounts.single()
        assertEquals(withProxy, restored)
        assertTrue(restored.enabled)
        assertFalse(restored.requiresPolicyReview)

        val withoutPort = withProxy.copy(signalingProxyPort = null)
        val nullPortEncoded = records.save(withoutPort).encode()
        assertTrue(JSONArray(nullPortEncoded).getJSONObject(0).isNull("signalingProxyPort"))
        assertNull(SipAccountRecords.decode(nullPortEncoded).accounts.single().signalingProxyPort)
    }

    @Test fun mediaRelayPolicyFieldsRoundTrip() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        for (policy in MediaRelayPolicy.entries) {
            val withPolicy = records.accounts.single().copy(mediaRelayPolicy = policy)
            val encoded = records.save(withPolicy).encode()
            assertEquals(policy.name, JSONArray(encoded).getJSONObject(0).getString("mediaRelayPolicy"))
            val restored = SipAccountRecords.decode(encoded).accounts.single()
            assertEquals(withPolicy, restored)
            assertTrue(restored.enabled)
            assertFalse(restored.requiresPolicyReview)
        }
    }

    @Test fun unknownMediaRelayPolicyStaysDisabledAcrossSave() {
        for (value in listOf<Any>("future-relay", 3, JSONObject.NULL)) {
            val raw = JSONArray().put(line("a").put("mediaRelayPolicy", value)).put(line("b"))
            val records = SipAccountRecords.decode(raw.toString())
            val bad = records.accounts.first()
            assertTrue(bad.requiresPolicyReview)
            assertFalse(bad.enabled)
            assertEquals(MediaRelayPolicy.OFF, bad.mediaRelayPolicy)
            assertSame(records, records.save(bad.copy(enabled = true)))
            val saved = records.save(records.accounts.last().copy(displayName = "Office"))
            val encoded = saved.encode()
            assertEquals(value, JSONArray(encoded).getJSONObject(0).get("mediaRelayPolicy"))
            val restored = SipAccountRecords.decode(encoded)
            assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
            assertEquals("Office", restored.accounts.last().displayName)
            assertEquals("b", restored.delete("a").accounts.single().id)
        }
    }
}
