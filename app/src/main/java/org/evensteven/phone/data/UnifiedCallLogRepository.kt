package org.evensteven.phone.data

import org.evensteven.phone.telecom.DefaultDialerHelper
import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.UnifiedCallRecord
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Call Log & Favorites repository:
 * - Persists SIP call history and Favorites (with optional pinned CallLineId) in local SQLite.
 * - Reads Android's system CallLog.Calls (GSM/VoLTE/CDMA) and resolves custom SIM names.
 * - Merges both streams chronologically into [callLogs].
 */
class UnifiedCallLogRepository(
    context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository
) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshGeneration = AtomicLong(0L)

    private val _callLogs = MutableStateFlow<List<UnifiedCallRecord>>(emptyList())
    val callLogs: StateFlow<List<UnifiedCallRecord>> = _callLogs.asStateFlow()

    private val favoritesGeneration = AtomicLong(0L)
    private val _favorites = MutableStateFlow<List<FavoriteContact>>(emptyList())
    val favorites: StateFlow<List<FavoriteContact>> = _favorites.asStateFlow()

    init {
        refreshAll()
    }

    // Called on the main thread from resume and the dialer-change receiver.
    // Invalidate pending reads even if a role is lost and immediately regained.
    fun onRoleOrPermissionChanged() {
        refreshGeneration.incrementAndGet()
        if (!DefaultDialerHelper.hasCallLogAccess(appContext)) {
            _callLogs.value = _callLogs.value.filter { it.transportType == CallTransportType.SIP }
        }
        refreshAll()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sip_call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                remote_number TEXT NOT NULL,
                remote_name TEXT NOT NULL,
                account_id TEXT NOT NULL,
                account_label TEXT NOT NULL,
                direction TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE favorites (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                number TEXT NOT NULL,
                pinned_line_key TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper owns the transaction and updates user_version on success.
        migrateCallLog(oldVersion, newVersion) { db.execSQL(it) }
    }

    fun refreshAll() {
        val gen = refreshGeneration.incrementAndGet()
        ioScope.launch {
            val contactLookup = buildContactNameLookup()
            val sipLogs = readLocalSipLogs().sortedByDescending { it.timestampMs }.take(300)
            val merged = (sipLogs + readSystemCellularLogs(gen))
                .sortedByDescending { it.timestampMs }
                .take(300)
            val history = HistorySnapshot(sipLogs, merged) { applyContactName(it, contactLookup) }
            withContext(Dispatchers.Main.immediate) {
                if (gen != refreshGeneration.get()) return@withContext
                _callLogs.value = history.visible(
                    callLogAccess = DefaultDialerHelper.hasCallLogAccess(appContext),
                    contactsAccess = ContextCompat.checkSelfPermission(
                        appContext, Manifest.permission.READ_CONTACTS
                    ) == PackageManager.PERMISSION_GRANTED
                )
            }
            refreshFavorites()
        }
    }

    // A favorite edit supersedes earlier favorite reads, never a permission refresh.
    private suspend fun refreshFavorites() {
        val generation = favoritesGeneration.incrementAndGet()
        val rows = readFavorites()
        withContext(Dispatchers.Main.immediate) {
            if (generation == favoritesGeneration.get()) _favorites.value = rows
        }
    }

    fun addSipCallRecord(
        remoteNumber: String,
        remoteName: String,
        accountId: String,
        accountLabel: String,
        direction: CallDirection,
        timestampMs: Long,
        durationSec: Long
    ) {
        ioScope.launch {
            val values = ContentValues().apply {
                put("remote_number", remoteNumber)
                put("remote_name", remoteName)
                put("account_id", accountId)
                put("account_label", accountLabel)
                put("direction", direction.name)
                put("timestamp_ms", timestampMs)
                put("duration_sec", durationSec)
            }
            writableDatabase.insert("sip_call_logs", null, values)
            refreshAll()
        }
    }

    fun clearSipCallLogs() {
        ioScope.launch {
            writableDatabase.delete("sip_call_logs", null, null)
            refreshAll()
        }
    }

    fun deleteCallRecord(record: UnifiedCallRecord) {
        deleteCallRecords(listOf(record))
    }

    fun deleteCallRecords(records: List<UnifiedCallRecord>) {
        if (records.isEmpty()) return
        ioScope.launch {
            val localIds = records.mapNotNull { it.localDbId }
            localIds.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                writableDatabase.delete(
                    "sip_call_logs",
                    "id IN ($placeholders)",
                    chunk.map { it.toString() }.toTypedArray()
                )
            }

            val sysIds = records.mapNotNull { it.systemCallLogId }
            if (sysIds.isNotEmpty() && DefaultDialerHelper.isDefaultDialer(appContext) &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_CALL_LOG)
                == PackageManager.PERMISSION_GRANTED
            ) {
                sysIds.chunked(200).forEach { chunk ->
                    if (!DefaultDialerHelper.isDefaultDialer(appContext)) return@forEach
                    val placeholders = chunk.joinToString(",") { "?" }
                    runCatching {
                        appContext.contentResolver.delete(
                            CallLog.Calls.CONTENT_URI,
                            "${CallLog.Calls._ID} IN ($placeholders)",
                            chunk.map { it.toString() }.toTypedArray()
                        )
                    }
                }
            }
            refreshAll()
        }
    }

    /**
     * Adds a favorite or updates the existing favorite if the same normalized number/URI already exists.
     * Prevents unlimited duplicate entries for the same phone number.
     */
    fun addFavorite(contact: FavoriteContact) {
        val cleanNumber = contact.number.trim()
        if (cleanNumber.isEmpty()) return
        val cleanName = contact.name.trim().ifBlank { cleanNumber }
        ioScope.launch {
            val existing = readFavorites().firstOrNull {
                canonicalFavoriteNumber(it.number) == canonicalFavoriteNumber(cleanNumber)
            }
            val values = ContentValues().apply {
                put("name", cleanName)
                put("number", cleanNumber)
                put("pinned_line_key", contact.pinnedLineKey)
            }
            if (existing != null) {
                writableDatabase.update("favorites", values, "id = ?", arrayOf(existing.id.toString()))
            } else {
                writableDatabase.insert("favorites", null, values)
            }
            refreshFavorites()
        }
    }

    fun updateFavorite(contact: FavoriteContact) {
        val cleanNumber = contact.number.trim()
        if (cleanNumber.isEmpty()) return
        val cleanName = contact.name.trim().ifBlank { cleanNumber }
        ioScope.launch {
            val all = readFavorites()
            val canonical = canonicalFavoriteNumber(cleanNumber)
            // Remove any other duplicate row with the same number if user edited number to match another favorite
            all.filter { it.id != contact.id && canonicalFavoriteNumber(it.number) == canonical }
                .forEach { dup ->
                    writableDatabase.delete("favorites", "id = ?", arrayOf(dup.id.toString()))
                }
            val values = ContentValues().apply {
                put("name", cleanName)
                put("number", cleanNumber)
                put("pinned_line_key", contact.pinnedLineKey)
            }
            writableDatabase.update("favorites", values, "id = ?", arrayOf(contact.id.toString()))
            refreshFavorites()
        }
    }

    fun removeFavorite(id: Long) {
        ioScope.launch {
            writableDatabase.delete("favorites", "id = ?", arrayOf(id.toString()))
            refreshFavorites()
        }
    }

    private fun buildContactNameLookup(): Map<String, String> {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyMap()
        }
        val map = HashMap<String, String>()
        runCatching {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val number = cursor.getString(0)?.trim().orEmpty()
                    val name = cursor.getString(1)?.trim().orEmpty()
                    if (number.isBlank() || name.isBlank()) continue
                    val key = canonicalFavoriteNumber(number)
                    if (key.isNotEmpty()) {
                        map.putIfAbsent(key, name)
                    }
                    val digits = number.filter { it in '0'..'9' }
                    if (digits.length >= 7) {
                        map.putIfAbsent("s:${digits.takeLast(9)}", name)
                    }
                }
            }
        }
        return map
    }

    private fun applyContactName(
        record: UnifiedCallRecord,
        contactLookup: Map<String, String>
    ): UnifiedCallRecord {
        if (contactLookup.isEmpty() || record.remoteNumber.isBlank()) return record
        val exactKey = canonicalFavoriteNumber(record.remoteNumber)
        val digits = record.remoteNumber.filter { it in '0'..'9' }
        val resolved = contactLookup[exactKey]
            ?: if (digits.length >= 7) contactLookup["s:${digits.takeLast(9)}"] else null
        return if (!resolved.isNullOrBlank() && resolved != record.remoteName) {
            record.copy(remoteName = resolved)
        } else {
            record
        }
    }

    private fun readLocalSipLogs(): List<UnifiedCallRecord> {
        val list = mutableListOf<UnifiedCallRecord>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec " +
                    "FROM sip_call_logs ORDER BY timestamp_ms DESC LIMIT 200",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val number = cursor.getString(1)
                    val name = cursor.getString(2)
                    val accountId = cursor.getString(3)
                    val storedLabel = cursor.getString(4)
                    val liveLabel = sipAccountRepository.getAccount(accountId)?.effectiveLabel
                        ?: storedLabel.ifBlank { "SIP" }
                    val direction = runCatching {
                        CallDirection.valueOf(cursor.getString(5))
                    }.getOrDefault(CallDirection.UNKNOWN)

                    list.add(
                        UnifiedCallRecord(
                            uniqueKey = "sip_$id",
                            localDbId = id,
                            transportType = CallTransportType.SIP,
                            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
                            lineLabel = liveLabel,
                            remoteNumber = number,
                            remoteName = name.ifBlank { number },
                            direction = direction,
                            timestampMs = cursor.getLong(6),
                            durationSec = cursor.getLong(7)
                        )
                    )
                }
            }
        }
        return list
    }

    private fun readSystemCellularLogs(gen: Long): List<UnifiedCallRecord> {
        if (!DefaultDialerHelper.isDefaultDialer(appContext) ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val list = mutableListOf<UnifiedCallRecord>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME,
            CallLog.Calls.PHONE_ACCOUNT_ID
        )

        runCatching {
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (gen == refreshGeneration.get() && count < 200 && cursor.moveToNext()) {
                    val sysId = cursor.getLong(0)
                    val number = cursor.getString(1).orEmpty()
                    val cachedName = cursor.getString(2).orEmpty()
                    val callType = cursor.getInt(3)
                    val dateMs = cursor.getLong(4)
                    val durationSec = cursor.getLong(5)
                    val compName = cursor.getString(6)
                    val phoneAccId = cursor.getString(7)

                    // Avoid duplicating our own SIP account entries if Android ever logs them
                    if (compName?.contains(appContext.packageName) == true) continue

                    val (simLineId, simLabel) = simRepository.resolveBySystemLogIds(compName, phoneAccId)
                    val direction = cellularCallDirection(callType)

                    list.add(
                        UnifiedCallRecord(
                            uniqueKey = "cell_$sysId",
                            systemCallLogId = sysId,
                            transportType = CallTransportType.CELLULAR,
                            lineId = simLineId,
                            lineLabel = simLabel,
                            remoteNumber = number,
                            remoteName = cachedName.ifBlank { number.ifBlank { "Unknown" } },
                            direction = direction,
                            timestampMs = dateMs,
                            durationSec = durationSec
                        )
                    )
                    count++
                }
            }
        }
        return list
    }

    private fun readFavorites(): List<FavoriteContact> {
        val list = mutableListOf<FavoriteContact>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, name, number, pinned_line_key FROM favorites ORDER BY name ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        FavoriteContact(
                            id = cursor.getLong(0),
                            name = cursor.getString(1),
                            number = cursor.getString(2),
                            pinnedLineKey = cursor.getString(3)
                        )
                    )
                }
            }
        }
        return list
    }

    companion object {
        private const val DB_NAME = "evensteven.db"
        private const val DB_VERSION = 1

        /**
         * Normalizes a phone number or SIP URI for favorite deduplication and contact name lookup.
         */
        fun canonicalFavoriteNumber(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val lower = trimmed.lowercase()
            if (lower.startsWith("sip:") || lower.startsWith("sips:") || lower.contains('@')) {
                return lower.removePrefix("sip:").removePrefix("sips:").trim()
            }
            val digits = trimmed.filter { it in '0'..'9' }
            return if (digits.isNotEmpty()) digits else lower
        }
    }
}

internal fun cellularCallDirection(type: Int): CallDirection = when (type) {
    CallLog.Calls.INCOMING_TYPE -> CallDirection.INCOMING
    CallLog.Calls.OUTGOING_TYPE -> CallDirection.OUTGOING
    CallLog.Calls.MISSED_TYPE -> CallDirection.MISSED
    CallLog.Calls.REJECTED_TYPE -> CallDirection.REJECTED
    CallLog.Calls.BLOCKED_TYPE -> CallDirection.BLOCKED
    CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> CallDirection.ANSWERED_ELSEWHERE
    CallLog.Calls.VOICEMAIL_TYPE -> CallDirection.VOICEMAIL
    else -> CallDirection.UNKNOWN
}
