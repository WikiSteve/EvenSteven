package org.evensteven.smsinbound

import org.evensteven.smspersistence.CompletedMarker
import org.evensteven.smspersistence.InsertResult
import org.evensteven.smspersistence.SmsAuditEntry
import org.evensteven.smspersistence.SmsKeywordRule
import org.evensteven.smspersistence.SmsStore
import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smspersistence.StoredRow

/**
 * In-memory [SmsStore] for restart tests. Inbound rows are never deleted;
 * only the completed-marker cache is pruned.
 */
class InMemorySmsStore : SmsStore {
    val rows = mutableListOf<StoredMessage>()
    val blockedRows = mutableListOf<StoredMessage>()
    val auditEntries = mutableListOf<SmsAuditEntry>()
    val seededKeywordRules = mutableListOf<SmsKeywordRule>()
    private val markers = mutableMapOf<Triple<Int, String, Int>, CompletedMarker>()
    private val alerts = mutableMapOf<Long, Long>()
    private val read = mutableSetOf<Long>()

    override fun findByProviderId(providerId: Long): StoredRow? {
        val index = rows.indexOfFirst { it.providerId == providerId }
        if (index == -1) return null
        val id = index + 1L
        return StoredRow(id, rows[index], unread = id !in read)
    }

    override fun insert(message: StoredMessage): InsertResult =
        if (rows.any {
                it.subscriptionId == message.subscriptionId &&
                    it.sender == message.sender &&
                    it.reference == message.reference &&
                    it.generation == message.generation
            }
        ) {
            InsertResult.DUPLICATE
        } else {
            rows += message
            InsertResult.INSERTED
        }

    override fun markRead(id: Long): Boolean {
        if (id < 1 || id > rows.size) return false
        read += id
        return true
    }

    override fun onAlert(id: Long, shownAt: Long) {
        alerts[id] = shownAt
    }

    override fun decideAlert(message: StoredMessage, shownAt: Long): Boolean {
        val index = rows.indexOfFirst {
            it.subscriptionId == message.subscriptionId &&
                it.sender == message.sender &&
                it.reference == message.reference &&
                it.generation == message.generation
        }
        if (index < 0) return false
        val id = index + 1L
        if (id in read) return false
        if (alerts.containsKey(id)) return false
        alerts[id] = shownAt
        return true
    }

    override fun cancelAlert(message: StoredMessage): Boolean {
        val index = rows.indexOfFirst {
            it.subscriptionId == message.subscriptionId &&
                it.sender == message.sender &&
                it.reference == message.reference &&
                it.generation == message.generation
        }
        if (index < 0) return false
        return alerts.remove(index + 1L) != null
    }

    override fun saveAssembled(message: StoredMessage,
                               marker: CompletedMarker): InsertResult {
        val result = insert(message)
        recordCompleted(marker)
        return result
    }

    override fun unread(subscriptionId: Int?): List<StoredRow> =
        rows.withIndex()
            .filter { it.index + 1L !in read }
            .filter { subscriptionId == null || it.value.subscriptionId == subscriptionId }
            .map { StoredRow(it.index + 1L, it.value, unread = true) }

    override fun count(): Int = rows.size

    override fun recordCompleted(marker: CompletedMarker) {
        markers[Triple(marker.subscriptionId, marker.sender, marker.reference)] = marker
    }

    override fun completedMarkers(since: Long): List<CompletedMarker> =
        markers.values.filter { it.completedAt >= since }

    override fun pruneCompleted(before: Long): Int {
        val old = markers.filterValues { it.completedAt < before }.keys
        old.forEach { markers.remove(it) }
        return old.size
    }

    override fun saveBlockedSms(message: StoredMessage): InsertResult =
        if (blockedRows.any {
                it.subscriptionId == message.subscriptionId &&
                    it.sender == message.sender &&
                    it.reference == message.reference &&
                    it.generation == message.generation
            }
        ) {
            InsertResult.DUPLICATE
        } else {
            blockedRows += message
            InsertResult.INSERTED
        }

    override fun blockedMessages(subscriptionId: Int): List<StoredRow> =
        blockedRows.withIndex()
            .filter { it.value.subscriptionId == subscriptionId }
            .map { StoredRow(it.index + 1L, it.value, unread = false) }

    override fun keywordRules(): List<SmsKeywordRule> =
        seededKeywordRules.sortedWith(compareBy({ it.pattern }, { it.action }))

    override fun auditSmsDecision(entry: SmsAuditEntry) {
        auditEntries += entry
    }

    override fun close() = Unit
}
