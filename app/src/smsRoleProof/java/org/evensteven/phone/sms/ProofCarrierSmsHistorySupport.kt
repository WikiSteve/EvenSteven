package org.evensteven.phone.sms

import android.content.ContentValues
import android.content.Context
import android.provider.Telephony
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.messaging.CarrierSmsSendGateway
import org.evensteven.phone.messaging.CarrierSmsSendOutcome
import org.evensteven.phone.messaging.SubscriptionRef
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.smsprovider.OutgoingSmsDispatcher
import org.evensteven.smsprovider.SmsEligibility
import org.evensteven.smsprovider.SmsEligibilityProvider
import org.evensteven.smsprovider.SmsSubscriptionResolver

/**
 * Proof-flavor carrier-SMS history for the Messages screen (issue #42
 * overnight §1-B). Registered via META-INF/services; absent in
 * release builds, where [CarrierSmsHistoryHolder] answers empty and
 * the Messages surface stays SIP-only.
 *
 * Reads are role-gated (default-SMS holder only, fail-closed empty),
 * capped, and mapped through the pure :data
 * [CarrierSmsHistoryMapper]. Sends go through the #41 carrier stack
 * on the thread's already-bound subscription — never re-resolved to
 * another SIM or transport. [send] blocks on the sent-report latch
 * and must be called off the main thread.
 */
class ProofCarrierSmsHistorySupport : CarrierSmsHistorySupport {

    // Last provider snapshot; invalidated by markRead/send so the next
    // read re-queries. Volatile: reads happen on the composition thread,
    // writes on the send/markRead worker threads.
    @Volatile
    private var cache:
        Pair<List<VoipConversation>, Map<String, List<VoipMessage>>>? = null

    @Volatile
    private var blockedCache: List<VoipMessage>? = null

    override fun conversations(context: Context): List<VoipConversation> =
        loadHistory(context).first

    override fun messages(context: Context, threadKey: String): List<VoipMessage> =
        if (threadKey == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) {
            blockedMessages(context)
        } else {
            loadHistory(context).second[threadKey].orEmpty()
        }

    override fun blockedMessages(context: Context): List<VoipMessage> {
        // Role gate before cache: a cache hit must never leak rows
        // across a role transition (subagent A F2 residual).
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) {
            blockedCache = null
            return emptyList()
        }
        return blockedCache ?: org.evensteven.phone.sms.eligibility
            .loadBlockedCarrierMessages(context)
            .sortedBy { it.timestampMs }
            .takeLast(MAX_BLOCKED_ROWS)
            .also { blockedCache = it }
    }

    override fun markRead(context: Context, threadKey: String): Boolean {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) return false
        loadHistory(context).second[threadKey].orEmpty().filter { !it.isRead && it.id.startsWith("mms:") }.forEach { m ->
            runCatching { context.contentResolver.update(android.net.Uri.parse("content://mms/" + m.id.split(":")[1]), ContentValues().apply { put("read", 1) }, null, null) }
        }
        val ids = loadHistory(context).second[threadKey].orEmpty()
            .filter { !it.isRead }
            .mapNotNull { it.id.removePrefix("carrier:").toLongOrNull() }
        if (ids.isEmpty()) {
            cache = null; blockedCache = null
            return true
        }
        val values = ContentValues().apply { put(Telephony.Sms.READ, 1) }
        val selection = "${Telephony.Sms._ID} IN (${ids.joinToString(",")})"
        val updated = runCatching {
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI, values, selection, null,
            ) > 0
        }.getOrDefault(false)
        cache = null; blockedCache = null
        return updated
    }

    override fun send(
        context: Context,
        subscriptionId: Int,
        address: String,
        body: String,
    ): VoipMessageSendResult {
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) {
            return VoipMessageSendResult.Failed("sms_role_not_held")
        }
        if (subscriptionId < 0 || address.isBlank() || body.isBlank()) {
            return VoipMessageSendResult.Failed("invalid_carrier_send")
        }
        // The row exists before the radio is touched: the user sees the text at
        // once, and a process kill in the middle cannot lose it.
        val row = insertProviderRow(
            context, subscriptionId, address, body, Telephony.Sms.MESSAGE_TYPE_OUTBOX,
        )
        row?.lastPathSegment?.toLongOrNull()?.let(inFlight::add)
        cache = null; blockedCache = null
        // Strictly one at a time, in the order the user pressed Send.
        sendLock.lock()
        val result = try {
            sendNow(context, gate, subscriptionId, address, body, row)
        } finally {
            sendLock.unlock()
        }
        updateRow(context, row) {
            put(
                Telephony.Sms.TYPE,
                if (result is VoipMessageSendResult.Dispatched) {
                    Telephony.Sms.MESSAGE_TYPE_SENT
                } else {
                    Telephony.Sms.MESSAGE_TYPE_FAILED
                },
            )
            // No answer from the radio: the text may have gone out, so it is
            // shown as not confirmed and never offered for a blind resend.
            if (result == VoipMessageSendResult.Failed("carrier_send_has_unknown")) {
                put(Telephony.Sms.ERROR_CODE, ERROR_UNCONFIRMED)
            }
        }
        row?.lastPathSegment?.toLongOrNull()?.let(inFlight::remove)
        cache = null; blockedCache = null
        return result
    }

    override fun takeFailed(context: Context, messageId: String): Boolean {
        if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
        val id = messageId.removePrefix("carrier:").toLongOrNull() ?: return false
        // The provider's delete count is not reliable across vendors, so the
        // single claim is ours: the first press takes the row, others stop.
        val uri = android.content.ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id)
        val retryable = runCatching {
            context.contentResolver.query(
                uri, arrayOf(Telephony.Sms.TYPE, Telephony.Sms.ERROR_CODE), null, null, null,
            )?.use {
                it.moveToFirst() && it.getInt(0) == Telephony.Sms.MESSAGE_TYPE_FAILED &&
                    it.getInt(1) != ERROR_UNCONFIRMED
            }
        }.getOrNull() ?: false
        val removed = retryable && takenForRetry.add(id)
        if (removed) runCatching { context.contentResolver.delete(uri, null, null) }
        cache = null; blockedCache = null
        return removed
    }

    private fun sendNow(
        context: Context,
        gate: AndroidSmsRoleGate,
        subscriptionId: Int,
        address: String,
        body: String,
        row: android.net.Uri?,
    ): VoipMessageSendResult {
        val ref = SubscriptionRef(subscriptionId, slotIndexOf(context, subscriptionId))
        val dispatcherRef = AtomicReference<OutgoingSmsDispatcher?>(null)
        val manager = AndroidSmsSender.smsManagerFor(context, subscriptionId)
            ?: return VoipMessageSendResult.Failed("no_sms_manager")
        val parts = runCatching { manager.divideMessage(body) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return VoipMessageSendResult.Failed("divide_failed")
        val undelivered = java.util.concurrent.atomic.AtomicInteger(parts.size)
        val sender = AndroidSmsSender(
            context, subscriptionId, address,
            onDelivered = { partId ->
                dispatcherRef.get()?.onDeliveryReport(partId)
                if (undelivered.decrementAndGet() == 0) {
                    Thread {
                        updateRow(context, row) {
                            put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_COMPLETE)
                        }
                        cache = null; blockedCache = null
                    }.start()
                }
            },
            multipartBodies = parts,
        )
        val dispatcher = OutgoingSmsDispatcher(
            SmsSubscriptionResolver { id -> if (id == subscriptionId) sender else null },
            SmsEligibilityProvider {
                if (gate.isSmsRoleHeld()) SmsEligibility.READY else SmsEligibility.NOT_HELD
            },
        )
        dispatcherRef.set(dispatcher)
        val gateway = CarrierSmsSendGateway(
            dispatcher,
            resolveSubscriptionId = { it.subscriptionId },
        )
        val messageId = UUID.randomUUID().toString()
        val queued = gateway.queueMessage(ref, messageId, parts)
        if (queued !is org.evensteven.phone.messaging.CarrierSmsSendGate.Dispatch) {
            sender.close()
            return VoipMessageSendResult.Failed("carrier_gate_refused")
        }
        val outcome = gateway.sendMessage(ref, messageId)
        // Keep the callback receiver registered briefly for delivery
        // reports, mirroring the proof compose lifetime.
        Thread {
            runCatching { Thread.sleep(DELIVERY_WINDOW_MS) }
            sender.close()
        }.apply { isDaemon = true }.start()
        return when (outcome) {
            is CarrierSmsSendOutcome.Attempted -> when (outcome.rollup.name) {
                "COMPLETE" -> VoipMessageSendResult.Dispatched(
                    externalMessageId = "carrier:$subscriptionId:$messageId",
                    threadKey = CarrierSmsHistoryMapper.carrierThreadKey(
                        subscriptionId, address,
                    ),
                )
                else -> VoipMessageSendResult.Failed(
                    "carrier_send_${outcome.rollup.name.lowercase()}",
                )
            }
            is CarrierSmsSendOutcome.Blocked ->
                VoipMessageSendResult.Failed("carrier_gate_refused")
        }
    }

    private fun insertProviderRow(
        context: Context,
        subscriptionId: Int,
        address: String,
        body: String,
        type: Int,
    ): android.net.Uri? = runCatching {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.TYPE, type)
            put(Telephony.Sms.SUBSCRIPTION_ID, subscriptionId)
        }
        context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
    }.getOrNull()

    private fun updateRow(
        context: Context,
        row: android.net.Uri?,
        change: ContentValues.() -> Unit,
    ) {
        if (row == null) return
        runCatching {
            context.contentResolver.update(row, ContentValues().apply(change), null, null)
        }
    }

    /**
     * Outbox rows left by a killed process: their result will never arrive, so
     * they must not show "sending" for ever. Runs once per process.
     */
    private fun failAbandonedOutbox(context: Context) {
        if (!outboxChecked.compareAndSet(false, true)) return
        val skip = inFlight.toList()
        runCatching {
            context.contentResolver.update(
                Telephony.Sms.CONTENT_URI,
                ContentValues().apply {
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_FAILED)
                    put(Telephony.Sms.ERROR_CODE, ERROR_UNCONFIRMED)
                },
                "${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_OUTBOX}" +
                    if (skip.isEmpty()) "" else " AND ${Telephony.Sms._ID} NOT IN (${skip.joinToString(",")})",
                null,
            )
        }
    }

    override fun sendPicture(context: Context, subscriptionId: Int, address: String, picture: android.net.Uri, text: String): Boolean =
        org.evensteven.phone.sms.eligibility.MmsLive.send(context.applicationContext, subscriptionId, address.split(';'), picture, text).also { cache = null; blockedCache = null }

    override fun retryPictureDownload(context: Context, messageId: String): Boolean {
        val row = messageId.removePrefix("mms:").substringBefore(':').toLongOrNull() ?: return false
        return org.evensteven.phone.sms.eligibility.MmsLive.retryRow(context.applicationContext, row).also { cache = null; blockedCache = null }
    }

    override fun startObserving(
        context: Context,
        onChange: () -> Unit,
    ): AutoCloseable {
        // Registration starts a fresh observation window: drop any cache
        // left stale while no observer was registered (dispose window).
        cache = null; blockedCache = null
        val observer = object : android.database.ContentObserver(
            android.os.Handler(android.os.Looper.getMainLooper()),
        ) {
            override fun onChange(selfChange: Boolean) {
                cache = null; blockedCache = null
                onChange()
            }
        }
        context.contentResolver.registerContentObserver(
            Telephony.Sms.CONTENT_URI, true, observer,
        )
        context.contentResolver.registerContentObserver(android.net.Uri.parse("content://mms-sms/"), true, observer)
        return AutoCloseable {
            runCatching {
                context.contentResolver.unregisterContentObserver(observer)
            }
        }
    }

    private fun slotIndexOf(context: Context, subscriptionId: Int): Int =
        runCatching {
            android.telephony.SubscriptionManager.from(context)
                .getActiveSubscriptionInfo(subscriptionId)
                ?.simSlotIndex
        }.getOrNull() ?: 0

    private fun loadHistory(
        context: Context,
    ): Pair<List<VoipConversation>, Map<String, List<VoipMessage>>> {
        cache?.let { return it }
        val gate = AndroidSmsRoleGate(context)
        if (!gate.isSmsRoleHeld()) return emptyList<VoipConversation>() to emptyMap()
        failAbandonedOutbox(context)
        // App-start/history-load duty: retry pending picture downloads in background.
        Thread { runCatching { org.evensteven.phone.sms.eligibility.MmsLive.retryPending(context.applicationContext) } }.start()
        val rows = runCatching {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.SUBSCRIPTION_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ,
                Telephony.Sms.STATUS,
                Telephony.Sms.ERROR_CODE,
            )
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val out = mutableListOf<CarrierSmsHistoryMapper.CarrierSmsRow>()
                while (cursor.moveToNext() && out.size < MAX_ROWS) {
                    out += CarrierSmsHistoryMapper.CarrierSmsRow(
                        providerId = cursor.getLong(0),
                        subscriptionId = cursor.getInt(1),
                        address = cursor.getString(2).orEmpty(),
                        body = cursor.getString(3).orEmpty(),
                        dateMs = cursor.getLong(4),
                        type = cursor.getInt(5),
                        read = cursor.getInt(6) != 0,
                        delivered = !cursor.isNull(7) &&
                            cursor.getInt(7) == Telephony.Sms.STATUS_COMPLETE,
                        unconfirmed = cursor.getInt(8) == ERROR_UNCONFIRMED,
                    )
                }
                out
            }.orEmpty()
        }.getOrDefault(emptyList())
        return CarrierSmsHistoryMapper.mapHistory(rows + org.evensteven.phone.sms.eligibility.MmsLive.rows(context)).also { cache = it }
    }

    private companion object {
        const val MAX_ROWS = 500
        const val MAX_BLOCKED_ROWS = 500
        const val ERROR_UNCONFIRMED = 9001
        const val DELIVERY_WINDOW_MS = 120_000L

        // Fair lock: queued sends leave in the order they were requested.
        val sendLock = java.util.concurrent.locks.ReentrantLock(true)
        val takenForRetry: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val inFlight: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val outboxChecked = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
