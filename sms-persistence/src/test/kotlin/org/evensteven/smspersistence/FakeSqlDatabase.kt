package org.evensteven.smspersistence

/** Models a process dying at a transaction boundary. */
class SimulatedCrash(message: String) : RuntimeException(message)

/**
 * Deterministic in-memory [SqlDatabase] with SQLite-like semantics for the
 * statements in [SmsSchema]: `INSERT OR IGNORE` respects the UNIQUE
 * (subscription_id, sender, reference, generation) constraint, and a
 * transaction is atomic (all staged changes roll back on failure).
 *
 * In-memory test double for deterministic transaction failures.
 */
class FakeSqlDatabase : SqlDatabase {
    private data class Row(
        val id: Long,
        val subscriptionId: Int,
        val sender: String,
        val reference: Int,
        val body: String,
        val receivedAt: Long,
        val generation: Long,
        val providerId: Long?,
        val unread: Boolean,
    )

    private data class Marker(
        val generation: Long,
        val completedAt: Long,
    )

    private val rows = linkedMapOf<Long, Row>()
    private val alerts = mutableMapOf<Long, Long>()
    private val markers = linkedMapOf<Triple<Int, String, Int>, Marker>()
    private val blockedRows = linkedMapOf<Long, Row>()
    private val auditEntries = mutableListOf<List<Any?>>()
    private val keywordRuleRows = mutableListOf<Pair<String, String>>()
    private var nextId = 1L
    private var nextBlockedId = 1L

    /** Throw after staging the insert, modelling a crash before COMMIT. */
    var crashBeforeCommit = false

    /** Throw after COMMIT, modelling a crash once the row is durable. */
    var crashAfterCommit = false

    override fun execute(sql: String, args: List<Any?>): Int = when (sql.trim()) {
        SmsSchema.CREATE.trim(), SmsSchema.CREATE_ALERTS.trim(),
        SmsSchema.CREATE_MARKERS.trim(), SmsSchema.CREATE_BLOCKED.trim(),
        SmsSchema.CREATE_AUDIT.trim(), SmsSchema.CREATE_KEYWORD_RULES.trim() -> 0
        SmsSchema.INSERT.trim() -> insertRow(args)
        SmsSchema.INSERT_BLOCKED.trim() -> insertBlockedRow(args)
        SmsSchema.INSERT_AUDIT.trim() -> {
            auditEntries.add(args)
            1
        }
        SmsSchema.MARK_READ.trim() -> markRead(args)
        SmsSchema.RECORD_ALERT.trim() -> recordAlert(args)
        SmsSchema.DECIDE_ALERT.trim() -> decideAlert(args)
        SmsSchema.CANCEL_ALERT.trim() -> cancelAlert(args)
        SmsSchema.RECORD_COMPLETED.trim() -> recordCompleted(args)
        SmsSchema.PRUNE_COMPLETED.trim() -> pruneCompleted(args)
        else -> error("unsupported SQL: $sql")
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        when (sql.trim()) {
            SmsSchema.INBOX_COLUMNS -> listOf(mapOf("name" to "provider_id"), mapOf("name" to "generation"))
            SmsSchema.SELECT_UNREAD.trim() -> selectUnread(null)
            SmsSchema.SELECT_UNREAD_BY_SUBSCRIPTION.trim() ->
                selectUnread(args[0] as Int)
            SmsSchema.COUNT.trim() -> listOf(mapOf("n" to rows.size))
            SmsSchema.SELECT_BY_PROVIDER_ID.trim() -> rows.values
                .filter { it.providerId == args[0] as Long }
                .sortedBy { it.id }
                .take(1)
                .map {
                    mapOf(
                        "id" to it.id,
                        "subscription_id" to it.subscriptionId,
                        "sender" to it.sender,
                        "reference" to it.reference,
                        "body" to it.body,
                        "received_at" to it.receivedAt,
                        "generation" to it.generation,
                        "provider_id" to it.providerId,
                        "unread" to if (it.unread) 1 else 0,
                    )
                }
            SmsSchema.COUNT_COMPLETED.trim() ->
                listOf(mapOf("n" to markers.size))
            SmsSchema.SELECT_BLOCKED_BY_SUBSCRIPTION.trim() ->
                selectBlocked(args[0] as Int)
            SmsSchema.SELECT_KEYWORD_RULES.trim() ->
                keywordRuleRows.sortedWith(compareBy({ it.first }, { it.second }))
                    .map { mapOf("pattern" to it.first, "action" to it.second) }
            SmsSchema.SELECT_COMPLETED.trim() -> markers
                .filterValues { it.completedAt >= args[0] as Long }
                .map { (key, marker) ->
                    mapOf(
                        "subscription_id" to key.first,
                        "sender" to key.second,
                        "reference" to key.third,
                        "generation" to marker.generation,
                        "completed_at" to marker.completedAt,
                    )
                }
            else -> error("unsupported SQL: $sql")
        }

    override fun <T> transaction(block: () -> T): T {
        val rowsBefore = rows.toMap()
        val alertsBefore = alerts.toMap()
        val markersBefore = markers.toMap()
        val blockedBefore = blockedRows.toMap()
        val auditBefore = auditEntries.toList()
        val nextIdBefore = nextId
        val nextBlockedIdBefore = nextBlockedId
        val result = try {
            block()
        } catch (error: Throwable) {
            rows.clear()
            rows.putAll(rowsBefore)
            alerts.clear()
            alerts.putAll(alertsBefore)
            markers.clear()
            markers.putAll(markersBefore)
            blockedRows.clear()
            blockedRows.putAll(blockedBefore)
            auditEntries.clear()
            auditEntries.addAll(auditBefore)
            nextId = nextIdBefore
            nextBlockedId = nextBlockedIdBefore
            throw error
        }
        if (crashAfterCommit) {
            crashAfterCommit = false
            throw SimulatedCrash("after commit")
        }
        return result
    }

    fun alertCount(): Int = alerts.size

    fun auditCount(): Int = auditEntries.size

    /** Seed a keyword rule row (no writer SQL exists in the schema). */
    fun seedKeywordRule(pattern: String, action: String) {
        keywordRuleRows.add(pattern to action)
    }

    fun markerCount(): Int = markers.size

    fun isUnread(id: Long): Boolean = rows.getValue(id).unread

    private fun insertRow(args: List<Any?>): Int {
        val subscriptionId = args[0] as Int
        val sender = args[1] as String
        val reference = args[2] as Int
        val body = args[3] as String
        val receivedAt = args[4] as Long
        val generation = args[5] as Long
        val providerId = args[6] as Long?
        val duplicate = rows.values.any {
            it.subscriptionId == subscriptionId &&
                it.sender == sender && it.reference == reference &&
                it.generation == generation
        }
        val changed = if (duplicate) {
            0
        } else {
            rows[nextId] = Row(nextId, subscriptionId, sender, reference, body,
                receivedAt, generation, providerId, unread = true)
            nextId++
            1
        }
        if (crashBeforeCommit) {
            crashBeforeCommit = false
            throw SimulatedCrash("before commit")
        }
        return changed
    }

    private fun markRead(args: List<Any?>): Int {
        val id = args[0] as Long
        val row = rows[id] ?: return 0
        rows[id] = row.copy(unread = false)
        return 1
    }

    private fun recordAlert(args: List<Any?>): Int {
        alerts[args[0] as Long] = args[1] as Long
        return 1
    }

    private fun decideAlert(args: List<Any?>): Int {
        val shownAt = args[0] as Long
        val subscriptionId = args[1] as Int
        val sender = args[2] as String
        val reference = args[3] as Int
        val generation = args[4] as Long
        val row = rows.values.firstOrNull {
            it.subscriptionId == subscriptionId && it.sender == sender &&
                it.reference == reference && it.generation == generation
        } ?: return 0
        if (!row.unread) return 0
        if (alerts.containsKey(row.id)) return 0
        alerts[row.id] = shownAt
        return 1
    }

    private fun cancelAlert(args: List<Any?>): Int {
        val subscriptionId = args[0] as Int
        val sender = args[1] as String
        val reference = args[2] as Int
        val generation = args[3] as Long
        val row = rows.values.firstOrNull {
            it.subscriptionId == subscriptionId && it.sender == sender &&
                it.reference == reference && it.generation == generation
        } ?: return 0
        return if (alerts.remove(row.id) != null) 1 else 0
    }

    private fun recordCompleted(args: List<Any?>): Int {
        markers[Triple(args[0] as Int, args[1] as String, args[2] as Int)] =
            Marker(args[3] as Long, args[4] as Long)
        return 1
    }

    private fun pruneCompleted(args: List<Any?>): Int {
        val before = args[0] as Long
        val removed = markers.filterValues { it.completedAt < before }.keys
        removed.forEach { markers.remove(it) }
        return removed.size
    }

    private fun selectUnread(subscriptionId: Int?): List<Map<String, Any?>> =
        rows.values
            .filter { it.unread && (subscriptionId == null || it.subscriptionId == subscriptionId) }
            .sortedWith(compareBy({ it.receivedAt }, { it.id }))
            .map {
                mapOf(
                    "id" to it.id,
                    "subscription_id" to it.subscriptionId,
                    "sender" to it.sender,
                    "reference" to it.reference,
                    "body" to it.body,
                    "received_at" to it.receivedAt,
                    "generation" to it.generation,
                    "provider_id" to it.providerId,
                    "unread" to if (it.unread) 1 else 0,
                )
            }

    private fun insertBlockedRow(args: List<Any?>): Int {
        val subscriptionId = args[0] as Int
        val sender = args[1] as String
        val reference = args[2] as Int
        val body = args[3] as String
        val receivedAt = args[4] as Long
        val generation = args[5] as Long
        val providerId = args[6] as Long?
        val duplicate = blockedRows.values.any {
            it.subscriptionId == subscriptionId &&
                it.sender == sender && it.reference == reference &&
                it.generation == generation
        }
        if (duplicate) return 0
        blockedRows[nextBlockedId] = Row(nextBlockedId, subscriptionId, sender,
            reference, body, receivedAt, generation, providerId, unread = false)
        nextBlockedId++
        return 1
    }

    private fun selectBlocked(subscriptionId: Int): List<Map<String, Any?>> =
        blockedRows.values
            .filter { it.subscriptionId == subscriptionId }
            .sortedWith(compareBy({ it.receivedAt }, { it.id }))
            .map {
                mapOf(
                    "id" to it.id,
                    "subscription_id" to it.subscriptionId,
                    "sender" to it.sender,
                    "reference" to it.reference,
                    "body" to it.body,
                    "received_at" to it.receivedAt,
                    "generation" to it.generation,
                    "provider_id" to it.providerId,
                    "unread" to if (it.unread) 1 else 0,
                )
            }
}
