package org.evensteven.phone.data

import org.json.JSONArray
import org.json.JSONObject
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType

/** Keep untouched JSON rows intact, including fields newer clients may have written. */
internal class SipAccountRecords private constructor(private val rows: List<JSONObject>) {
    val accounts = rows.map(::readAccount)

    fun save(account: SipAccount): SipAccountRecords {
        if (account.requiresPolicyReview) return this
        val index = accounts.indexOfFirst { it.id == account.id }
        val next = rows.toMutableList()
        if (index < 0) next.add(writeAccount(account)) else next[index] = writeAccount(account)
        return SipAccountRecords(next)
    }

    fun delete(id: String) = SipAccountRecords(rows.filterNot { it.getString("id") == id })

    fun encode(): String = JSONArray(rows).toString()

    companion object {
        fun decode(json: String): SipAccountRecords {
            val array = JSONArray(json)
            return SipAccountRecords(List(array.length()) { array.getJSONObject(it) })
        }
    }
}

private fun writeAccount(acc: SipAccount) = JSONObject().apply {
    put("id", acc.id)
    put("displayName", acc.displayName)
    put("username", acc.username)
    put("authUsername", acc.authUsername)
    put("password", acc.password)
    put("domain", acc.domain)
    put("port", acc.port)
    put("outboundProxy", acc.outboundProxy)
    put("signalingProxyType", acc.signalingProxyType.name)
    put("signalingProxyHost", acc.signalingProxyHost)
    val signalingProxyPort = acc.signalingProxyPort
    if (signalingProxyPort != null) {
        put("signalingProxyPort", signalingProxyPort)
    } else {
        put("signalingProxyPort", JSONObject.NULL)
    }
    put("signalingProxyUsername", acc.signalingProxyUsername)
    put("signalingProxyPassword", acc.signalingProxyPassword)
    put("signalingProxyAuthRequired", acc.signalingProxyAuthRequired)
    put("transport", acc.transport.name)
    put("preset", acc.preset.name)
    put("enabled", acc.enabled)
    put("useEmbeddedTailscale", acc.useEmbeddedTailscale)
    put("mediaEncryption", acc.mediaEncryption.name)
    put("mediaEncryptionMandatory", acc.mediaEncryptionMandatory)
    put("mediaRelayPolicy", acc.mediaRelayPolicy.name)
    put("registerExpirySec", acc.registerExpirySec)
    put("keepAliveIntervalSec", acc.keepAliveIntervalSec)
}

private fun readAccount(obj: JSONObject): SipAccount {
    // A missing field predates the setting. An explicit unsupported value must not
    // silently opt an account into cleartext signaling or media.
    val transport = if (obj.has("transport")) {
        SipTransport.entries.singleOrNull { it.name == obj.opt("transport") }
    } else SipTransport.UDP
    val media = if (obj.has("mediaEncryption")) {
        SipMediaEncryption.entries.singleOrNull { it.name == obj.opt("mediaEncryption") }
    } else SipMediaEncryption.NONE
    val mandatory = if (obj.has("mediaEncryptionMandatory")) {
        obj.opt("mediaEncryptionMandatory") as? Boolean
    } else false
    // A missing media-relay policy predates issue #53 (legacy rows read as
    // OFF). An explicit unknown value takes the same review path as above:
    // never silently downgrade a required relay to direct media.
    val mediaRelayPolicy = if (obj.has("mediaRelayPolicy")) {
        MediaRelayPolicy.entries.singleOrNull { it.name == obj.opt("mediaRelayPolicy") }
    } else MediaRelayPolicy.OFF
    // A missing signaling-proxy type predates issue #52 (legacy rows read as
    // NONE). An explicit unknown value takes the same review path as above:
    // never silently downgrade a required proxy to a direct connection.
    val signalingProxyType = if (obj.has("signalingProxyType")) {
        SignalingProxyType.entries.singleOrNull { it.name == obj.opt("signalingProxyType") }
    } else SignalingProxyType.NONE
    val signalingProxyPort = if (!obj.has("signalingProxyPort") || obj.isNull("signalingProxyPort")) {
        null
    } else {
        (obj.opt("signalingProxyPort") as? Number)?.toInt()
    }
    val review = transport == null || media == null || mandatory == null || signalingProxyType == null ||
        mediaRelayPolicy == null || (mandatory && media == SipMediaEncryption.NONE)
    return SipAccount(
        id = obj.getString("id"),
        displayName = obj.optString("displayName", ""),
        username = obj.getString("username"),
        authUsername = obj.optString("authUsername", ""),
        password = obj.getString("password"),
        domain = obj.getString("domain"),
        port = obj.optInt("port", 5060),
        outboundProxy = obj.optString("outboundProxy", ""),
        signalingProxyType = signalingProxyType ?: SignalingProxyType.NONE,
        signalingProxyHost = obj.optString("signalingProxyHost", ""),
        signalingProxyPort = signalingProxyPort,
        signalingProxyUsername = obj.optString("signalingProxyUsername", ""),
        signalingProxyPassword = obj.optString("signalingProxyPassword", ""),
        signalingProxyAuthRequired = obj.optBoolean("signalingProxyAuthRequired", false),
        transport = transport ?: SipTransport.UDP,
        preset = runCatching {
            ProviderPreset.valueOf(obj.optString("preset", "CUSTOM"))
        }.getOrDefault(ProviderPreset.CUSTOM),
        enabled = !review && obj.optBoolean("enabled", true),
        requiresPolicyReview = review,
        useEmbeddedTailscale = obj.optBoolean("useEmbeddedTailscale", false),
        mediaEncryption = media ?: SipMediaEncryption.NONE,
        mediaEncryptionMandatory = mandatory ?: true,
        mediaRelayPolicy = mediaRelayPolicy ?: MediaRelayPolicy.OFF,
        registerExpirySec = obj.optInt("registerExpirySec", 180),
        keepAliveIntervalSec = obj.optInt("keepAliveIntervalSec", 25)
    )
}
