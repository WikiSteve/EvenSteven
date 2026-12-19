package org.evensteven.smspersistence

object SmsSchema {
    const val INBOX_COLUMNS = "PRAGMA table_info(inbound_sms)"
    const val ADD_PROVIDER_ID = "ALTER TABLE inbound_sms ADD COLUMN provider_id INTEGER"
    const val CREATE = """
        CREATE TABLE IF NOT EXISTS inbound_sms (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            subscription_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            reference INTEGER NOT NULL,
            body TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            generation INTEGER NOT NULL DEFAULT 0,
            provider_id INTEGER,
            unread INTEGER NOT NULL DEFAULT 1,
            UNIQUE (subscription_id, sender, reference, generation)
        )"""
    const val CREATE_ALERTS = """
        CREATE TABLE IF NOT EXISTS sms_alert (
            message_id INTEGER PRIMARY KEY,
            shown_at INTEGER NOT NULL
        )"""
    const val CREATE_MARKERS = """
        CREATE TABLE IF NOT EXISTS completed_marker (
            subscription_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            reference INTEGER NOT NULL,
            generation INTEGER NOT NULL,
            completed_at INTEGER NOT NULL,
            PRIMARY KEY (subscription_id, sender, reference)
        )"""
    const val PENDING_COLUMNS = "PRAGMA table_info(pending_part)"
    const val ADD_PENDING_GENERATION = "ALTER TABLE pending_part ADD COLUMN generation INTEGER"
    const val CREATE_PENDING = """
        CREATE TABLE IF NOT EXISTS pending_part (
            subscription_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            reference INTEGER NOT NULL,
            part_index INTEGER NOT NULL,
            total_parts INTEGER NOT NULL,
            body TEXT NOT NULL,
            first_received_at INTEGER NOT NULL,
            last_received_at INTEGER NOT NULL,
            conflicted INTEGER NOT NULL DEFAULT 0,
            generation INTEGER,
            PRIMARY KEY (subscription_id, sender, reference, part_index)
        )"""
    const val PENDING_RECORD = """
        INSERT OR REPLACE INTO pending_part
            (subscription_id, sender, reference, part_index, total_parts,
             body, first_received_at, last_received_at, conflicted, generation)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
    const val PENDING_CLEAR = """
        DELETE FROM pending_part
        WHERE subscription_id = ? AND sender = ? AND reference = ?"""
    const val PENDING_CLEAR_ALL = "DELETE FROM pending_part"
    const val SELECT_PENDING = """
        SELECT subscription_id, sender, reference, part_index, total_parts,
               body, first_received_at, last_received_at, conflicted, generation
        FROM pending_part
        ORDER BY first_received_at, subscription_id, sender, reference, part_index"""
    const val COUNT_PENDING = "SELECT COUNT(*) AS n FROM pending_part"
    const val INSERT = """
        INSERT OR IGNORE INTO inbound_sms
            (subscription_id, sender, reference, body, received_at,
             generation, provider_id, unread)
        VALUES (?, ?, ?, ?, ?, ?, ?, 1)"""
    const val MARK_READ = "UPDATE inbound_sms SET unread = 0 WHERE id = ?"
    const val RECORD_ALERT = """
        INSERT OR REPLACE INTO sms_alert (message_id, shown_at) VALUES (?, ?)"""
    const val DECIDE_ALERT = """
        INSERT OR IGNORE INTO sms_alert (message_id, shown_at)
        SELECT id, ? FROM inbound_sms
        WHERE subscription_id = ? AND sender = ? AND reference = ?
          AND generation = ? AND unread = 1"""
    const val CANCEL_ALERT = """
        DELETE FROM sms_alert WHERE message_id = (
            SELECT id FROM inbound_sms
            WHERE subscription_id = ? AND sender = ? AND reference = ?
              AND generation = ?)"""
    const val RECORD_COMPLETED = """
        INSERT OR REPLACE INTO completed_marker
            (subscription_id, sender, reference, generation, completed_at)
        VALUES (?, ?, ?, ?, ?)"""
    const val SELECT_COMPLETED = """
        SELECT subscription_id, sender, reference, generation, completed_at
        FROM completed_marker WHERE completed_at >= ?"""
    const val PRUNE_COMPLETED = "DELETE FROM completed_marker WHERE completed_at < ?"
    const val SELECT_UNREAD = """
        SELECT id, subscription_id, sender, reference, body, received_at,
               generation, provider_id, unread
        FROM inbound_sms WHERE unread = 1 ORDER BY received_at, id"""
    const val SELECT_UNREAD_BY_SUBSCRIPTION = """
        SELECT id, subscription_id, sender, reference, body, received_at,
               generation, provider_id, unread
        FROM inbound_sms WHERE unread = 1 AND subscription_id = ?
        ORDER BY received_at, id"""
    const val SELECT_BY_PROVIDER_ID = """
        SELECT id, subscription_id, sender, reference, body, received_at,
               generation, provider_id, unread
        FROM inbound_sms WHERE provider_id = ? ORDER BY id LIMIT 1"""
    const val COUNT = "SELECT COUNT(*) AS n FROM inbound_sms"
    const val COUNT_COMPLETED = "SELECT COUNT(*) AS n FROM completed_marker"
    const val CREATE_BLOCKED = """
        CREATE TABLE IF NOT EXISTS blocked_sms (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            subscription_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            reference INTEGER NOT NULL,
            body TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            generation INTEGER NOT NULL DEFAULT 0,
            provider_id INTEGER,
            unread INTEGER NOT NULL DEFAULT 1,
            UNIQUE (subscription_id, sender, reference, generation)
        )"""
    const val CREATE_AUDIT = """
        CREATE TABLE IF NOT EXISTS sms_audit (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            message_id TEXT NOT NULL,
            sender TEXT NOT NULL,
            decision TEXT NOT NULL,
            reason TEXT NOT NULL,
            timestamp_ms INTEGER NOT NULL
        )"""
    const val CREATE_KEYWORD_RULES = """
        CREATE TABLE IF NOT EXISTS sms_keyword_rule (
            pattern TEXT NOT NULL,
            action TEXT NOT NULL,
            PRIMARY KEY (pattern, action)
        )"""
    const val INSERT_BLOCKED = """
        INSERT OR IGNORE INTO blocked_sms
            (subscription_id, sender, reference, body, received_at,
             generation, provider_id, unread)
        VALUES (?, ?, ?, ?, ?, ?, ?, 0)"""
    const val SELECT_BLOCKED_BY_SUBSCRIPTION = """
        SELECT id, subscription_id, sender, reference, body, received_at,
               generation, provider_id, unread
        FROM blocked_sms WHERE subscription_id = ?
        ORDER BY received_at DESC, id DESC LIMIT 500"""
    const val INSERT_AUDIT = """
        INSERT INTO sms_audit (message_id, sender, decision, reason, timestamp_ms)
        VALUES (?, ?, ?, ?, ?)"""
    const val SELECT_KEYWORD_RULES = """
        SELECT pattern, action FROM sms_keyword_rule ORDER BY pattern, action"""
}

/**
 * Idempotent SQLite implementation of [SmsStore] over the [SqlDatabase]
 * surface. Every mutation runs in one transaction.
 */
class SqliteSmsStore(private val database: SqlDatabase) : SmsStore {

    init {
        database.schemaTransaction {
            database.execute(SmsSchema.CREATE)
            val columns = database.query(SmsSchema.INBOX_COLUMNS).map { it["name"] }.toSet()
            if ("generation" !in columns) {
                // The legacy UNIQUE key omits generation. Adding the column alone
                // would silently discard later messages reusing the same reference.
                check(columns == setOf("id", "subscription_id", "sender", "reference",
                    "body", "received_at", "unread")) { "Unknown legacy inbox schema" }
                database.execute("ALTER TABLE inbound_sms RENAME TO legacy_inbound_sms")
                database.execute(SmsSchema.CREATE)
                database.execute("""INSERT INTO inbound_sms
                    (id, subscription_id, sender, reference, body, received_at, unread)
                    SELECT id, subscription_id, sender, reference, body, received_at, unread
                    FROM legacy_inbound_sms""")
                database.execute("""UPDATE sqlite_sequence SET seq = MAX(seq,
                    COALESCE((SELECT seq FROM sqlite_sequence WHERE name='legacy_inbound_sms'), 0))
                    WHERE name='inbound_sms'""")
                database.execute("DROP TABLE legacy_inbound_sms")
            } else if ("provider_id" !in columns) {
                database.execute(SmsSchema.ADD_PROVIDER_ID)
            }
            database.execute(SmsSchema.CREATE_ALERTS)
            database.execute(SmsSchema.CREATE_MARKERS)
            database.execute(SmsSchema.CREATE_BLOCKED)
            database.execute(SmsSchema.CREATE_AUDIT)
            database.execute(SmsSchema.CREATE_KEYWORD_RULES)
        }
    }

    override fun insert(message: StoredMessage): InsertResult =
        database.transaction {
            val changed = database.execute(
                SmsSchema.INSERT,
                listOf(message.subscriptionId, message.sender,
                    message.reference, message.body, message.receivedAt,
                    message.generation, message.providerId))
            if (changed > 0) InsertResult.INSERTED else InsertResult.DUPLICATE
        }

    override fun markRead(id: Long): Boolean =
        database.transaction {
            database.execute(SmsSchema.MARK_READ, listOf(id)) > 0
        }

    /** An alert is recorded separately; it never touches the inbound row. */
    override fun onAlert(id: Long, shownAt: Long) {
        database.transaction {
            database.execute(SmsSchema.RECORD_ALERT, listOf(id, shownAt))
        }
    }

    override fun unread(subscriptionId: Int?): List<StoredRow> {
        val rows = if (subscriptionId == null) {
            database.query(SmsSchema.SELECT_UNREAD)
        } else {
            database.query(SmsSchema.SELECT_UNREAD_BY_SUBSCRIPTION,
                listOf(subscriptionId))
        }
        return rows.map(::row)
    }

    override fun count(): Int =
        (database.query(SmsSchema.COUNT).single()["n"] as Number).toInt()

    override fun recordCompleted(marker: CompletedMarker) {
        database.transaction {
            database.execute(SmsSchema.RECORD_COMPLETED,
                listOf(marker.subscriptionId, marker.sender, marker.reference,
                    marker.generation, marker.completedAt))
        }
    }

    override fun completedMarkers(since: Long): List<CompletedMarker> =
        database.query(SmsSchema.SELECT_COMPLETED, listOf(since)).map {
            CompletedMarker(
                subscriptionId = (it.getValue("subscription_id") as Number).toInt(),
                sender = it.getValue("sender") as String,
                reference = (it.getValue("reference") as Number).toInt(),
                generation = (it.getValue("generation") as Number).toLong(),
                completedAt = (it.getValue("completed_at") as Number).toLong())
        }

    /** Only the marker cache is pruned; inbound rows are never deleted. */
    override fun pruneCompleted(before: Long): Int =
        database.transaction {
            database.execute(SmsSchema.PRUNE_COMPLETED, listOf(before))
        }

    /**
     * One transaction for the inbox row and its marker: a crash cannot leave
     * a stored message without its restart marker (or the reverse).
     */
    override fun saveAssembled(message: StoredMessage,
                               marker: CompletedMarker): InsertResult =
        database.transaction {
            val changed = database.execute(SmsSchema.INSERT,
                listOf(message.subscriptionId, message.sender,
                    message.reference, message.body, message.receivedAt,
                    message.generation, message.providerId))
            database.execute(SmsSchema.RECORD_COMPLETED,
                listOf(marker.subscriptionId, marker.sender, marker.reference,
                    marker.generation, marker.completedAt))
            if (changed > 0) InsertResult.INSERTED else InsertResult.DUPLICATE
        }

    /** True only for the first decider; the alert row is never replaced. */
    override fun decideAlert(message: StoredMessage, shownAt: Long): Boolean =
        database.transaction {
            database.execute(SmsSchema.DECIDE_ALERT,
                listOf(shownAt, message.subscriptionId, message.sender,
                    message.reference, message.generation)) > 0
        }

    override fun cancelAlert(message: StoredMessage): Boolean =
        database.transaction {
            database.execute(SmsSchema.CANCEL_ALERT,
                listOf(message.subscriptionId, message.sender,
                    message.reference, message.generation)) > 0
        }

    /** The inbox row with this provider identity, for ambiguous success. */
    override fun findByProviderId(providerId: Long): StoredRow? =
        database.query(SmsSchema.SELECT_BY_PROVIDER_ID, listOf(providerId))
            .firstOrNull()?.let(::row)

    /**
     * Blocked folder (issue #448): same idempotent insert shape as the
     * inbox, into a separate table — blocked rows never enter
     * [unread]/counts/alerts, which read only `inbound_sms`.
     */
    override fun saveBlockedSms(message: StoredMessage): InsertResult =
        database.transaction {
            val changed = database.execute(
                SmsSchema.INSERT_BLOCKED,
                listOf(message.subscriptionId, message.sender,
                    message.reference, message.body, message.receivedAt,
                    message.generation, message.providerId))
            if (changed > 0) InsertResult.INSERTED else InsertResult.DUPLICATE
        }

    override fun blockedMessages(subscriptionId: Int): List<StoredRow> =
        database.query(
            SmsSchema.SELECT_BLOCKED_BY_SUBSCRIPTION, listOf(subscriptionId))
            .map(::row)

    override fun keywordRules(): List<SmsKeywordRule> =
        database.query(SmsSchema.SELECT_KEYWORD_RULES).map {
            SmsKeywordRule(
                pattern = it.getValue("pattern") as String,
                action = it.getValue("action") as String)
        }

    override fun auditSmsDecision(entry: SmsAuditEntry) {
        database.transaction {
            database.execute(
                SmsSchema.INSERT_AUDIT,
                listOf(entry.messageId, entry.sender, entry.decision.name,
                    entry.reason, entry.timestampMs))
        }
    }

    override fun close() = Unit

    private fun row(values: Map<String, Any?>): StoredRow = StoredRow(
        id = (values.getValue("id") as Number).toLong(),
        message = StoredMessage(
            subscriptionId = (values.getValue("subscription_id") as Number).toInt(),
            sender = values.getValue("sender") as String,
            reference = (values.getValue("reference") as Number).toInt(),
            body = values.getValue("body") as String,
            receivedAt = (values.getValue("received_at") as Number).toLong(),
            generation = (values.getValue("generation") as Number).toLong(),
            providerId = (values["provider_id"] as? Number)?.toLong()),
        unread = (values.getValue("unread") as Number).toInt() != 0)
}

/** JDBC-backed SQL surface; a SQLite driver is supplied by the caller. */
class JdbcSqlDatabase(
    private val connection: java.sql.Connection,
) : SqlDatabase {
    override fun execute(sql: String, args: List<Any?>): Int =
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                statement.setObject(index + 1, value)
            }
            statement.executeUpdate()
        }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                statement.setObject(index + 1, value)
            }
            statement.executeQuery().use { result ->
                val columns = (1..result.metaData.columnCount).map {
                    result.metaData.getColumnLabel(it)
                }
                buildList {
                    while (result.next()) {
                        add(columns.associateWith { column -> result.getObject(column) })
                    }
                }
            }
        }

    // Serialize the schema read and write before either opener reads the old columns.
    override fun <T> schemaTransaction(block: () -> T): T {
        check(connection.autoCommit) { "Cannot migrate inside a caller transaction" }
        connection.createStatement().use { statement ->
            statement.execute("BEGIN IMMEDIATE")
            try {
                val result = block()
                statement.execute("COMMIT")
                return result
            } catch (failure: Throwable) {
                try {
                    statement.execute("ROLLBACK")
                } catch (rollback: java.sql.SQLException) {
                    failure.addSuppressed(rollback)
                }
                throw failure
            }
        }
    }

    override fun <T> transaction(block: () -> T): T {
        val previous = connection.autoCommit
        connection.autoCommit = false
        return try {
            val result = block()
            connection.commit()
            result
        } catch (error: Throwable) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = previous
        }
    }
}
