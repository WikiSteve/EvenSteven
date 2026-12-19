package org.evensteven.phone.sms.eligibility

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.util.Log
import org.evensteven.phone.R
import org.evensteven.phone.sms.AndroidSmsProviderGateway
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.evensteven.phone.screening.withSharedCallScreeningLists
import org.evensteven.smsinbound.InboundAlertMode

private const val SMS_ROLE_LOG_TAG = "SmsRoleProof"

/**
 * Production attribution logger for the SMS role proof paths. Lines stay
 * category-only, and a logging failure must never escape an instrumented path.
 */
internal val smsRoleLogger: (String) -> Unit = { line ->
    runCatching { Log.w(SMS_ROLE_LOG_TAG, line) }
}

internal fun deliverOnAndroid(
    context: Context,
    complete: IntakeOutcome.Complete,
    log: (String) -> Unit = smsRoleLogger,
) {
    val role = AndroidSmsRoleGate(context)
    when (role.checkHeld("delivery_runtime", log)) {
        GateCheck.HELD -> Unit
        GateCheck.ROLE_LOST -> {
            log.logSafely("ROLE_LOST category=delivery_runtime")
            return
        }
        GateCheck.EXCEPTION -> return // gate_exception already logged
    }
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        val store = SqliteSmsStore(sql)
        val journal = SqliteDeliveryJournal(sql)
        val gateway = AndroidSmsProviderGateway(context.contentResolver, role)
        // #448 intake wiring: screen the assembled message before any
        // durable storage/provider insert. Blocked messages go to the
        // blocked folder + audit trail only (never the system inbox,
        // never an alert); Allow/NoResponse fail open into the
        // existing durable path unchanged.
        when (val outcome = screenIncomingSms(context, complete)) {
            is org.evensteven.phone.screening.ScreeningOutcome.Reject,
            is org.evensteven.phone.screening.ScreeningOutcome.SilentReject -> {
                val reason = when (outcome) {
                    is org.evensteven.phone.screening.ScreeningOutcome.Reject ->
                        outcome.reason
                    is org.evensteven.phone.screening.ScreeningOutcome.SilentReject ->
                        outcome.reason
                    else -> error("unreachable")
                }
                val message = complete.message
                store.saveBlockedSms(
                    org.evensteven.smspersistence.StoredMessage(
                        subscriptionId = message.key.subscriptionId,
                        sender = message.key.sender,
                        reference = message.key.reference,
                        body = message.body,
                        receivedAt = message.completedAt,
                        generation = message.firstPartAt,
                    ),
                )
                store.auditSmsDecision(
                    org.evensteven.smspersistence.SmsAuditEntry(
                        messageId = complete.wireIdentity ?: "blocked",
                        sender = message.key.sender,
                        decision = org.evensteven.smspersistence.SmsDecision.BLOCKED,
                        reason = reason.name,
                        timestampMs = message.completedAt,
                    ),
                )
                log.logSafely("SMS_SCREENED category=blocked reason=${reason.name}")
                // Blocked rows live only in our private DB: no provider URI
                // changes, so the history ContentObserver would never fire.
                // Nudge it so an open Messages screen shows the folder update.
                runCatching {
                    context.contentResolver.notifyChange(
                        android.provider.Telephony.Sms.CONTENT_URI, null,
                    )
                }
                return
            }
            else -> Unit // Allow / NoResponse: fail open, existing path
        }
        // Alert mode from the same persisted setting the intake used
        // (default OFF = alert all senders; §1-B.5 + missing-notification
        // fix). Screening suppression still applies upstream via
        // complete.alertAllowed (blocked/screened senders stay silent).
        DurableSmsDelivery(
            store, journal, gateway, role, log = log,
            alertMode = smsAlertModeFor(context),
        ) { _tag ->
            when (role.checkHeld("delivery_runtime", log)) {
                GateCheck.HELD -> postCarrierSmsAlert(context, complete)
                GateCheck.ROLE_LOST -> {
                    log.logSafely("ROLE_LOST category=delivery_runtime")
                    false
                }
                GateCheck.EXCEPTION -> false // gate_exception already logged
            }
        }.deliver(complete)
    }
}

/**
 * Runs the #448 SMS screening coordinator over one assembled inbound
 * message. Config comes from the `evensteven_sms_screening` prefs via
 * the persisted codec (defaults fail-open/disabled until a settings
 * surface writes config — blocked-folder UI is a follow-up slice).
 * Snapshot mapping: SMS role held + permissions feed the coordinator's
 * SMS gates; call-screening fields stay neutral (SMS screening is
 * independent of CALL_SCREENING by design).
 */
private fun screenIncomingSms(
    context: Context,
    complete: IntakeOutcome.Complete,
): org.evensteven.phone.screening.ScreeningOutcome {
    val producer = AndroidSmsRoleSnapshotProducer(context)
    val coordinator = org.evensteven.phone.screening.SmsScreeningCoordinator(
        snapshots = org.evensteven.phone.screening.RoleSnapshotSource { nowMs ->
            val s = producer.snapshot()
            org.evensteven.phone.screening.RoleSnapshot(
                takenAtMs = nowMs,
                sdkInt = Build.VERSION.SDK_INT,
                roleAvailable = s.roleAvailable,
                roleHeld = false,
                ownComponentEligible = s.roleHeld,
                screeningPermissionGranted = s.permissionsGranted,
                smsRoleHeld = s.roleHeld && s.permissionsGranted && !s.observationFailed,
            )
        },
        configProvider = {
            val prefs = context.getSharedPreferences(
                "evensteven_sms_screening", Context.MODE_PRIVATE,
            )
            val sms = org.evensteven.phone.data.SmsScreeningConfigCodec.decode(
                prefs.all.filterValues { it != null },
            )
            // Shared #36 lists (issue #448): union call-screening
            // explicit deny/allow from the main settings prefs so one
            // blocked-sender list governs calls and SMS. SMS toggles
            // stay SMS-specific; deny precedence is unchanged.
            val callPrefs = context.getSharedPreferences(
                "evensteven_settings", Context.MODE_PRIVATE,
            )
            val call = org.evensteven.phone.data.ScreeningConfigCodec.decode(
                callPrefs.all.filterValues { it != null },
            )
            sms.withSharedCallScreeningLists(call)
        },
        clockMs = { android.os.SystemClock.elapsedRealtime() },
    )
    return coordinator.onIncomingSms(
        org.evensteven.phone.screening.IncomingSms(sender = complete.message.key.sender),
    )
}

/**
 * Blocked-folder rows for the Messages UI (issue #448): every blocked
 * message across subscriptions, oldest first, presented as incoming
 * read messages under the single blocked pseudo-thread. Role-gated;
 * empty when the role is not held or the store is unreadable.
 */
internal fun loadBlockedCarrierMessages(
    context: Context,
): List<org.evensteven.phone.model.VoipMessage> {
    if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return emptyList()
    return runCatching {
        AndroidSmsProofDatabase(context).use { helper ->
            val sql = SmsProofSqlDatabase(helper.readableDatabase)
            val store = SqliteSmsStore(sql)
            val subs = sql.query(
                "SELECT DISTINCT subscription_id FROM blocked_sms ORDER BY subscription_id",
            ).map { (it.getValue("subscription_id") as Number).toInt() }
            subs.flatMap { store.blockedMessages(it) }
                .sortedWith(compareBy({ it.message.receivedAt }, { it.id }))
                .map { row ->
                    org.evensteven.phone.model.VoipMessage(
                        id = "blocked:${row.id}",
                        threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY,
                        accountId = org.evensteven.phone.data.CarrierSmsHistoryMapper
                            .carrierAccountId(row.message.subscriptionId),
                        remoteAddress = row.message.sender,
                        remoteDisplayName = row.message.sender,
                        body = row.message.body,
                        direction = org.evensteven.phone.model.VoipMessageDirection.INCOMING,
                        status = org.evensteven.phone.model.VoipMessageStatus.RECEIVED,
                        transport = org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS,
                        timestampMs = row.message.receivedAt,
                        isRead = true,
                    )
                }
        }
    }.onFailure { failure ->
        smsRoleLogger.logSafely(
            "BLOCKED_LOAD category=failed gate=${failure.javaClass.simpleName}",
        )
    }.getOrDefault(emptyList())
}

private class AndroidSmsProofDatabase(context: Context) :
    SQLiteOpenHelper(context, "sms-delivery-proof-v1.db", null, 1) {
    // Each donor schema runs in a transaction on the same private connection.
    override fun onCreate(db: SQLiteDatabase) = Unit
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("unexpected SMS proof database version")
    }
}

private class SmsProofSqlDatabase(private val database: SQLiteDatabase) : SqlDatabase {
    override fun execute(sql: String, args: List<Any?>): Int {
        if (args.isEmpty()) {
            database.execSQL(sql)
            return 0
        }
        return database.compileStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                when (value) {
                    null -> statement.bindNull(index + 1)
                    is Number -> statement.bindLong(index + 1, value.toLong())
                    is String -> statement.bindString(index + 1, value)
                    else -> error("unsupported SMS proof bind value")
                }
            }
            statement.executeUpdateDelete()
        }
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        database.rawQuery(sql, args.map { requireNotNull(it).toString() }.toTypedArray()).use { cursor ->
            val names = cursor.columnNames
            buildList {
                while (cursor.moveToNext()) {
                    add(names.indices.associate { index ->
                        names[index] to when (cursor.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                            Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                            else -> error("unsupported SMS proof column type")
                        }
                    })
                }
            }
        }

    override fun <T> transaction(block: () -> T): T {
        database.beginTransaction()
        return try {
            val result = block()
            database.setTransactionSuccessful()
            result
        } finally {
            database.endTransaction()
        }
    }
}

/**
 * Carrier SMS arrival alert (overnight §1-B.5): sender + text, tap
 * opens the carrier thread, inline reply sends on the same SIM.
 * Body text stays in the notification only — never logged (the
 * caller logs categories). VISIBILITY_PRIVATE keeps content off
 * the secure lockscreen while showing sender+text in the shade.
 */
internal const val CARRIER_REPLY_ACTION = "org.evensteven.phone.sms.CARRIER_REPLY"
internal const val CARRIER_REPLY_INPUT_KEY = "carrier_reply_text"
internal const val EXTRA_CARRIER_SUBSCRIPTION_ID = "carrier_subscription_id"
internal const val EXTRA_CARRIER_ADDRESS = "carrier_address"
internal const val EXTRA_CARRIER_NOTIF_ID = "carrier_notif_id"

private fun postCarrierSmsAlert(context: Context, complete: IntakeOutcome.Complete): Boolean = complete.message.let {
    postCarrierAlert(context, it.key.subscriptionId, it.key.sender, it.displayName, it.body)
}

internal fun postCarrierAlert(context: Context, subscriptionId: Int, sender: String, displayName: String?, body: String): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(
            channel,
            context.getString(R.string.tab_messages),
            NotificationManager.IMPORTANCE_DEFAULT,
        ),
    )
    if (manager.getNotificationChannel(channel)?.importance ==
        NotificationManager.IMPORTANCE_NONE
    ) return false

    val threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper
        .carrierThreadKey(subscriptionId, sender)
    val notifId = threadKey.hashCode()

    val openIntent = android.content.Intent(
        context,
        org.evensteven.phone.ui.MainActivity::class.java,
    ).apply {
        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
    }
    val openPending = android.app.PendingIntent.getActivity(
        context, notifId, openIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    val replyIntent = android.content.Intent(CARRIER_REPLY_ACTION).apply {
        setClass(context, CarrierSmsReplyReceiver::class.java)
        putExtra(EXTRA_CARRIER_SUBSCRIPTION_ID, subscriptionId)
        putExtra(EXTRA_CARRIER_ADDRESS, sender)
        putExtra(EXTRA_CARRIER_NOTIF_ID, notifId)
        putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
    }
    val replyPending = android.app.PendingIntent.getBroadcast(
        context, notifId, replyIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_MUTABLE,
    )
    val replyAction = Notification.Action.Builder(
        android.R.drawable.ic_menu_send,
        context.getString(R.string.notif_carrier_reply),
        replyPending,
    ).addRemoteInput(
        android.app.RemoteInput.Builder(CARRIER_REPLY_INPUT_KEY)
            .setLabel(context.getString(R.string.messages_input_hint))
            .build(),
    ).build()

    val notification = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setContentTitle(displayName?.takeIf { it.isNotBlank() } ?: sender)
        .setContentText(body.take(120))
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setContentIntent(openPending)
        .setAutoCancel(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .addAction(replyAction)
        .build()
    manager.notify(threadKey, notifId, notification)
    return true
}

/**
 * Inline notification reply (proof flavor): sends on the thread's bound
 * SIM via the carrier history support send path, then cancels the
 * notification. Category-only logging; the reply text is never logged.
 */
class CarrierSmsReplyReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val results = android.app.RemoteInput.getResultsFromIntent(intent)
        val text = results?.getCharSequence(CARRIER_REPLY_INPUT_KEY)
            ?.toString()?.takeIf { it.isNotBlank() } ?: return
        val subscriptionId = intent.getIntExtra(EXTRA_CARRIER_SUBSCRIPTION_ID, -1)
        val address = intent.getStringExtra(EXTRA_CARRIER_ADDRESS).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_CARRIER_NOTIF_ID, 0)
        val threadKey = intent.getStringExtra(
            org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD,
        )
        if (subscriptionId < 0 || address.isBlank()) return
        Thread {
            val result = org.evensteven.phone.sms.CarrierSmsHistoryHolder
                .send(context, subscriptionId, address, text)
            smsRoleLogger.logSafely(
                "CARRIER_REPLY category=" +
                    result?.javaClass?.simpleName?.lowercase(),
            )
            val manager = context.getSystemService(NotificationManager::class.java)
            if (threadKey == null || manager == null) return@Thread
            // The system keeps a notification that was replied to until the app
            // updates it, so a plain cancel leaves it in the shade. Update it:
            // sent = goes away by itself, failed = stays and says so.
            val sent = result is org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched
            val open = android.app.PendingIntent.getActivity(
                context, notifId,
                android.content.Intent(context, org.evensteven.phone.ui.MainActivity::class.java).apply {
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
                },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            manager.notify(
                threadKey, notifId,
                Notification.Builder(context, "sms_carrier")
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(address)
                    .setContentText(if (sent) text else context.getString(R.string.notif_carrier_not_sent, text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .apply { if (sent) setTimeoutAfter(1_000) }
                    .build(),
            )
        }.start()
    }
}
