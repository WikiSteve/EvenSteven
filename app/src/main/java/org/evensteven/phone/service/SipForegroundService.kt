package org.evensteven.phone.service

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.ui.MainActivity
import org.evensteven.phone.ui.incall.InCallActivity

class SipForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var initialNetworkSeen = false
    private var pendingNetworkRefresh: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannels()
        val statusNotif = buildStatusNotification(this)
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val phoneCallAttempt = runCatching {
                ServiceCompat.startForeground(
                    this,
                    STATUS_NOTIFICATION_ID,
                    statusNotif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                )
            }
            if (phoneCallAttempt.isSuccess) {
                true
            } else {
                Log.w(TAG, "onCreate: phoneCall startForeground failed, retrying with dataSync", phoneCallAttempt.exceptionOrNull())
                runCatching {
                    ServiceCompat.startForeground(
                        this,
                        STATUS_NOTIFICATION_ID,
                        statusNotif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                }.isSuccess
            }
        } else {
            runCatching {
                ServiceCompat.startForeground(this, STATUS_NOTIFICATION_ID, statusNotif, 0)
            }.isSuccess
        }
        if (!started) {
            // Avoid Android 14+ ForegroundServiceDidNotStartInTimeException crash
            Log.e(TAG, "onCreate: startForeground failed, stopping self")
            stopSelf()
            return
        }
        acquireWifiLock()
        registerNetworkRecoveryCallback()

        val app = EvenStevenApp.instance
        app.embeddedTailscaleManager.startIfEnabled()
        app.pushNotificationManager.startOrUpdate()
        scope.launch {
            app.sipAccountRepository.accounts.collectLatest { accounts ->
                app.callCoordinator.syncSipAccounts(accounts)
                val cfg = app.settingsRepository.current
                val tsEnabled = cfg.embeddedTailscaleEnabled
                val directPushEnabled = cfg.pushEnabled && cfg.pushMode == org.evensteven.phone.push.PushMode.DIRECT_NTFY
                if (!tsEnabled && !directPushEnabled && accounts.none { it.enabled } &&
                    app.callCoordinator.callState.value.primaryCall?.transportType != CallTransportType.SIP
                ) {
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep SIP registrations alive when the user swipes the app from Recents (e.g. Motorola / Android 12-15)
        val app = EvenStevenApp.instance
        val cfg = app.settingsRepository.current
        val shouldStayAlive = app.sipAccountRepository.getAccounts().any { it.enabled } ||
            cfg.embeddedTailscaleEnabled ||
            (cfg.pushEnabled && cfg.pushMode == org.evensteven.phone.push.PushMode.DIRECT_NTFY)
        if (shouldStayAlive) {
            start(applicationContext)
            updateStatusNotification(applicationContext)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        unregisterNetworkRecoveryCallback()
        releaseWifiLock()
        EvenStevenApp.instance.pushNotificationManager.stop()
        EvenStevenApp.instance.embeddedTailscaleManager.stop()
        EvenStevenApp.instance.callCoordinator.stopAllSip()
        scope.cancel()
        super.onDestroy()
    }

    private fun acquireWifiLock() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "EvenSteven:SipWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun registerNetworkRecoveryCallback() {
        runCatching {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!initialNetworkSeen) {
                        initialNetworkSeen = true
                        return
                    }
                    pendingNetworkRefresh?.let { mainHandler.removeCallbacks(it) }
                    val task = Runnable {
                        pendingNetworkRefresh = null
                        runCatching {
                            val app = EvenStevenApp.instance
                            app.callCoordinator.onNetworkAvailable()
                            app.pushNotificationManager.onNetworkAvailable()
                        }
                    }
                    pendingNetworkRefresh = task
                    mainHandler.postDelayed(task, 1200L)
                }
            }
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkRecoveryCallback() {
        pendingNetworkRefresh?.let { mainHandler.removeCallbacks(it) }
        pendingNetworkRefresh = null
        networkCallback?.let { cb ->
            runCatching {
                val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SIP_STATUS,
                getString(R.string.channel_sip_status),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
            }
        )
        val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val ringtoneAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_INCOMING_CALL,
                getString(R.string.channel_incoming_calls),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(ringtoneUri, ringtoneAttrs)
                enableVibration(true)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ONGOING_CALL,
                getString(R.string.channel_ongoing_calls),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ESSENTIAL_MISSED,
                getString(R.string.channel_essential_missed),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SIP_MESSAGES,
                getString(R.string.channel_sip_messages),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
            }
        )
    }

    companion object {
        @Volatile
        private var activeInstance: SipForegroundService? = null

        private const val TAG = "SipForegroundService"
        private const val CHANNEL_SIP_STATUS = "evensteven_sip_status"
        private const val CHANNEL_INCOMING_CALL = "evensteven_sip_incoming"
        private const val CHANNEL_ONGOING_CALL = "evensteven_sip_ongoing"
        private const val CHANNEL_ESSENTIAL_MISSED = "evensteven_essential_missed"
        private const val CHANNEL_SIP_MESSAGES = "evensteven_sip_messages"
        private const val STATUS_NOTIFICATION_ID = 1001
        private const val CALL_NOTIFICATION_ID = 1002
        private const val MISSED_NOTIFICATION_ID = 1003
        private const val ONGOING_FOREGROUND_NOTIFICATION_ID = 1004
        private const val MESSAGE_NOTIFICATION_BASE_ID = 2000

        fun start(context: Context) {
            val intent = Intent(context, SipForegroundService::class.java)
            val result = runCatching { context.startForegroundService(intent) }
            if (result.isFailure) {
                Log.w(TAG, "start: startForegroundService failed", result.exceptionOrNull())
            }
        }

        fun updateStatusNotification(context: Context) {
            if (activeInstance == null) return
            val active = EvenStevenApp.instance.callCoordinator.callState.value.primaryCall
            if (active?.transportType == CallTransportType.SIP) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.notify(STATUS_NOTIFICATION_ID, buildStatusNotification(context)) }
        }

        fun showIncomingCallNotification(context: Context, call: UnifiedCallInfo) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val canFsi = canUseFullScreenIntentCompat(context)
            val isKeyguardLocked =
                (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
            Log.w(TAG, "showIncomingCallNotification: canUseFullScreenIntent=$canFsi isKeyguardLocked=$isKeyguardLocked")
            val presentation = incomingPresentation(canFsi, isKeyguardLocked)

            val fullScreenIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, InCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val answerIntent = PendingIntent.getActivity(
                context,
                1,
                Intent(context, InCallActivity::class.java).apply {
                    action = CallActionReceiver.ACTION_ANSWER
                    putExtra(CallActionReceiver.EXTRA_CALL_ID, call.callId)
                    putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.SIP.name)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val declineIntent = PendingIntent.getBroadcast(
                context,
                2,
                Intent(context, CallActionReceiver::class.java).apply {
                    action = CallActionReceiver.ACTION_DECLINE
                    putExtra(CallActionReceiver.EXTRA_CALL_ID, call.callId)
                    putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.SIP.name)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val caller = Person.Builder()
                    .setName(call.remoteName.ifBlank { call.remoteNumber })
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher_foreground))
                    .setImportant(true)
                    .build()
                // Lockscreen defense-in-depth (issue #29 D2): generic public
                // version with no number/name; answer/decline and
                // contentIntent stay on the main notification only.
                val publicVersion = Notification.Builder(context, CHANNEL_INCOMING_CALL)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(context.getString(R.string.history_unknown))
                    .build()
                val notif = Notification.Builder(context, CHANNEL_INCOMING_CALL)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(call.remoteName.ifBlank { call.remoteNumber })
                    .setContentText("SIP (${call.lineLabel}) • ${call.remoteNumber}")
                    .setStyle(Notification.CallStyle.forIncomingCall(caller, declineIntent, answerIntent))
                    .setContentIntent(fullScreenIntent)
                    .setPublicVersion(publicVersion)
                    .apply { if (presentation == IncomingPresentation.FULL_SCREEN) setFullScreenIntent(fullScreenIntent, true) }
                    .setCategory(Notification.CATEGORY_CALL)
                    .setOngoing(true)
                    .build()
                if (runCatching { nm.notify(CALL_NOTIFICATION_ID, notif) }.isSuccess) return
            }

            // Lockscreen defense-in-depth (issue #29 D2): generic public
            // version, no identity and no actions; main builder keeps its
            // answer/decline actions and contentIntent.
            val publicFallbackVersion = NotificationCompat.Builder(context, CHANNEL_INCOMING_CALL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.history_unknown))
                .build()
            val fallback = NotificationCompat.Builder(context, CHANNEL_INCOMING_CALL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(call.remoteName.ifBlank { call.remoteNumber })
                .setContentText("SIP • ${call.lineLabel}")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(fullScreenIntent)
                .setPublicVersion(publicFallbackVersion)
                .apply { if (presentation == IncomingPresentation.FULL_SCREEN) setFullScreenIntent(fullScreenIntent, true) }
                .addAction(0, context.getString(R.string.notif_answer), answerIntent)
                .addAction(0, context.getString(R.string.notif_decline), declineIntent)
                .setOngoing(true)
                .build()
            runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) }
        }

        fun showOngoingCallNotification(context: Context, call: UnifiedCallInfo) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(CALL_NOTIFICATION_ID)

            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, InCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val hangupIntent = PendingIntent.getBroadcast(
                context,
                3,
                Intent(context, CallActionReceiver::class.java).apply {
                    action = CallActionReceiver.ACTION_HANGUP
                    putExtra(CallActionReceiver.EXTRA_CALL_ID, call.callId)
                    putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.SIP.name)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val service = activeInstance
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && service != null) {
                val caller = Person.Builder()
                    .setName(call.remoteName.ifBlank { call.remoteNumber })
                    .setImportant(true)
                    .build()
                val callStyleNotif = Notification.Builder(context, CHANNEL_ONGOING_CALL)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentIntent(openIntent)
                    .setStyle(Notification.CallStyle.forOngoingCall(caller, hangupIntent))
                    .setUsesChronometer(true)
                    .setOngoing(true)
                    .build()
                val hasCameraPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    if (call.isVideoCall && hasCameraPerm) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                    }
                } else 0
                var attempt = runCatching {
                    ServiceCompat.startForeground(service, ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif, fgsType)
                }
                if (attempt.isFailure && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    Log.w(TAG, "showOngoingCallNotification: startForeground failed, retrying phoneCall-only", attempt.exceptionOrNull())
                    attempt = runCatching {
                        ServiceCompat.startForeground(
                            service,
                            ONGOING_FOREGROUND_NOTIFICATION_ID,
                            callStyleNotif,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                        )
                    }
                }
                if (attempt.isSuccess) return
                // Falls through to the plain CALL_NOTIFICATION_ID notification below; make the
                // reason visible instead of swallowing it, so a stale notification can be
                // attributed to the right id.
                Log.w(TAG, "showOngoingCallNotification: startForeground failed, using fallback", attempt.exceptionOrNull())
            } else if (service == null) {
                Log.w(TAG, "showOngoingCallNotification: activeInstance is null, using plain notification fallback")
            }

            val fallback = NotificationCompat.Builder(context, CHANNEL_ONGOING_CALL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(call.remoteName.ifBlank { call.remoteNumber })
                .setContentText("${context.getString(R.string.phase_active)} • ${call.lineLabel}")
                .setContentIntent(openIntent)
                .setUsesChronometer(true)
                .addAction(0, context.getString(R.string.notif_hangup), hangupIntent)
                .setOngoing(true)
                .build()
            runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) }
        }

        fun showMissedCallNotification(context: Context, lineLabel: String, caller: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openMain = PendingIntent.getActivity(
                context,
                11,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ESSENTIAL_MISSED)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.notif_missed_call, lineLabel, caller))
                .setContentIntent(openMain)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                .build()
            runCatching { nm.notify(MISSED_NOTIFICATION_ID, notif) }
        }

        fun showIncomingMessageNotification(
            context: Context,
            lineLabel: String,
            senderName: String,
            body: String,
            threadKey: String
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notifId = MESSAGE_NOTIFICATION_BASE_ID + (threadKey.hashCode() and 0x0FFF)
            val openThread = PendingIntent.getActivity(
                context,
                notifId,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_SIP_MESSAGES)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("$senderName ($lineLabel)")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openThread)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            runCatching { nm.notify(notifId, notif) }
        }

        fun clearCallNotification(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(CALL_NOTIFICATION_ID)
            val service = activeInstance
            if (service == null) {
                // No live service owns STATUS_NOTIFICATION_ID. The system removes a live
                // service's foreground notification itself and ignores app-side cancels of it,
                // so this only ever removes an orphaned ongoing-call notification.
                runCatching { nm.cancel(ONGOING_FOREGROUND_NOTIFICATION_ID) }
                return
            }
            val statusNotif = runCatching { buildStatusNotification(context) }.getOrElse { t ->
                Log.w(TAG, "clearCallNotification: cannot build status notification", t)
                return
            }
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            } else 0
            val restored = runCatching {
                ServiceCompat.startForeground(service, STATUS_NOTIFICATION_ID, statusNotif, fgsType)
            }
            if (restored.isSuccess) {
                // The service owns the idle notification again. The call banner can now be removed.
                nm.cancel(ONGOING_FOREGROUND_NOTIFICATION_ID)
            } else {
                Log.w(TAG, "Could not restore SIP status notification", restored.exceptionOrNull())
            }
        }

        private fun buildStatusNotification(context: Context): Notification {
            val app = EvenStevenApp.instance
            val accounts = app.sipAccountRepository.getAccounts().filter { it.enabled }
            val statuses = app.callCoordinator.accountStatuses.value
            val registeredCount = accounts.count { statuses[it.id]?.state == RegistrationState.REGISTERED }
            val registeringCount = accounts.count { statuses[it.id]?.state == RegistrationState.REGISTERING }

            val text = when {
                accounts.isEmpty() -> context.getString(R.string.notif_no_accounts)
                registeredCount == accounts.size -> context.getString(R.string.notif_all_online, registeredCount, accounts.size)
                registeredCount == 0 && registeringCount > 0 -> context.getString(R.string.notif_connecting, accounts.size)
                registeredCount == 0 -> context.getString(R.string.notif_offline, accounts.size)
                else -> context.getString(R.string.notif_partial_online, registeredCount, accounts.size)
            }

            val openMain = PendingIntent.getActivity(
                context,
                10,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_SIP_STATUS)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("EvenSteven SIP")
                .setContentText(text)
                .setContentIntent(openMain)
                .setOngoing(true)
                .setSilent(true)
                .build()
        }
    }
}
