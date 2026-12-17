package org.evensteven.phone.sms.eligibility

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.provider.Telephony
import android.telephony.TelephonyManager
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.smsprovider.InboundMmsHeaders
import org.evensteven.smsprovider.InboundMmsDescriptorParser
import org.evensteven.smsprovider.InboundMmsParseResult
import org.evensteven.smsprovider.SmsRoleGate

/** This flavor proves entry shape only. No result authorizes handling a payload. */
internal enum class EntryRefusal {
    WRONG_INTENT,
    ROLE_REQUIRED,
    UNIMPLEMENTED,
}

internal enum class SmsRoleEntry(
    private val expectedAction: String,
    private val expectedType: String? = null,
    private val needsMessagingScheme: Boolean = false,
) {
    SMS(Telephony.Sms.Intents.SMS_DELIVER_ACTION),
    MMS(Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION, expectedType = "application/vnd.wap.mms-message"),
    COMPOSE(Intent.ACTION_SENDTO, needsMessagingScheme = true),
    RESPOND(TelephonyManager.ACTION_RESPOND_VIA_MESSAGE, needsMessagingScheme = true);

    fun matches(intent: Intent?): Boolean {
        if (intent?.action != expectedAction || intent.type != expectedType) return false
        return if (needsMessagingScheme) intent.scheme in MESSAGING_SCHEMES else intent.data == null
    }

    fun inspect(intent: Intent?, role: SmsRoleGate, log: (String) -> Unit = {}): EntryRefusal {
        if (!matches(intent)) return EntryRefusal.WRONG_INTENT
        val held = try {
            role.isSmsRoleHeld()
        } catch (e: RuntimeException) {
            log.logSafely("GATE_EXCEPTION category=role_entry gate=${e.javaClass.simpleName}")
            return EntryRefusal.ROLE_REQUIRED
        }
        if (held) return EntryRefusal.UNIMPLEMENTED
        log.logSafely("ROLE_LOST category=role_entry")
        return EntryRefusal.ROLE_REQUIRED
    }

    private companion object {
        val MESSAGING_SCHEMES = setOf("sms", "smsto", "mms", "mmsto")
    }
}

private fun Context.inspect(entry: SmsRoleEntry, intent: Intent?) {
    // No extras, recipient, provider access or notification work in this proof.
    entry.inspect(intent, AndroidSmsRoleGate(this), smsRoleLogger)
}

class MmsDeliveryEligibilityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.inspect(SmsRoleEntry.MMS, intent)
        context.logMmsDescriptorOutcome(intent)
    }
}

/**
 * Proof-only descriptor parse after inspect. Only `intent.type` is present in
 * this proof receiver; WAP-push transaction/message/report headers are not
 * sourced from new extras, so they are passed as absent. Parts are likewise
 * unavailable here and passed as an empty list. No descriptor is persisted or
 * surfaced, and only the category is logged.
 */
private fun Context.logMmsDescriptorOutcome(intent: Intent) {
    val line = runCatching {
        val contentType = intent.type
        // Content-type is the only intent-available header in the proof receiver.
        val headers = if (contentType != null) {
            mapOf(InboundMmsHeaders.CONTENT_TYPE to contentType)
        } else {
            emptyMap()
        }
        val result = InboundMmsDescriptorParser.parse(headers, emptyList())
        when (result) {
            is InboundMmsParseResult.Parsed -> "MMS_DESCRIPTOR category=parsed"
            else -> "MMS_DESCRIPTOR category=${result.javaClass.simpleName}"
        }
    }.getOrElse { "MMS_DESCRIPTOR category=error" }
    smsRoleLogger.logSafely(line)
}

class ComposeEligibilityActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inspect(SmsRoleEntry.COMPOSE, intent)
        finish()
    }
}

class RespondEligibilityService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        inspect(SmsRoleEntry.RESPOND, intent)
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
