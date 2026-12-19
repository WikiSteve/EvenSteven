package org.evensteven.smsinbound

import org.evensteven.smspersistence.CompletedMarker
import org.evensteven.smspersistence.InsertResult
import org.evensteven.smspersistence.SmsSchema
import org.evensteven.smspersistence.SmsStore
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.StoredMessage

/**
 * Pure Kotlin model of incoming multipart SMS assembly (issue #39).
 *
 * No Android imports and no SMS code: parts are supplied by an adapter. A
 * message is saved only when every part arrived and no duplicate conflicted;
 * notifications are emitted for saved messages only. Retention is exact
 * (count and bytes, oldest evicted first), and role loss discards pending
 * parts without touching saved messages.
 *
 * All caches are bounded with a caller-supplied clock:
 * - pending parts expire after [InboundConfig.partTtlMillis] and are capped
 *   by bytes and message count per SIM subscription;
 * - completed keys expire after [InboundConfig.completedTtlMillis] and are
 *   capped per SIM subscription, so a reused reference assembles again and a
 *   stale part can never mix with a fresh one;
 * - [PersistentInboundAssembler] stores completed markers through the
 *   [SmsStore] contract, so a restart does not save a message twice.
 */

data class IncomingPart(
    val subscriptionId: Int,
    val sender: String,
    val reference: Int,
    val partIndex: Int,
    val totalParts: Int,
    val body: String,
    /** Wall-clock receipt time, preserved on replay; used for storage/display and persisted. */
    val receivedAt: Long,
    /** Monotonic receipt stamp (elapsedRealtime) when available; `0L` means none was recorded,
     * in which case TTL decisions fall back to the injected {@code elapsedNow} (wall clock when
     * no monotonic clock is injected either — documented fallback). */
    val elapsedReceivedAt: Long = 0L,
)

data class MessageKey(
    val subscriptionId: Int,
    val sender: String,
    val reference: Int,
)

data class PendingMessage(
    val key: MessageKey,
    val totalParts: Int,
    val parts: Map<Int, String>,
    val firstReceivedAt: Long,
    val lastReceivedAt: Long,
    val conflicted: Boolean = false,
    /** Earliest segment receipt, independent of processing order and the TTL clock. */
    val generation: Long = firstReceivedAt,
    /** Monotonic first receipt for part-TTL decisions; equals firstReceivedAt (wall fallback) when no monotonic stamp was recorded. */
    val firstElapsedAt: Long = firstReceivedAt,
    /** Monotonic last receipt for part-TTL decisions; equals lastReceivedAt (wall fallback) when no monotonic stamp was recorded. */
    val lastElapsedAt: Long = lastReceivedAt,
) {
    /** Part bodies are stored for assembly but never logged. */
    override fun toString(): String =
        "PendingMessage(totalParts=$totalParts, " +
            "receivedParts=${parts.size}, firstReceivedAt=$firstReceivedAt, " +
            "lastReceivedAt=$lastReceivedAt, conflicted=$conflicted)"
}

data class AssembledMessage(
    val key: MessageKey,
    val body: String,
    val partCount: Int,
    val completedAt: Long,
    val displayName: String? = null,
    val firstPartAt: Long = 0,
)

enum class PartOutcome { ACCEPTED, DUPLICATE, CONFLICT, INVALID, ABORTED }

data class AssemblyResult(
    val state: InboundState,
    val outcome: PartOutcome,
    val assembled: AssembledMessage? = null,
    val notified: AssembledMessage? = null,
)

/** Bounds for every unbounded cache; all are per SIM subscription. */
data class InboundConfig(
    val partTtlMillis: Long = 24 * 60 * 60 * 1000,
    val completedTtlMillis: Long = 24 * 60 * 60 * 1000,
    val maxPendingBytesPerSubscription: Int = 32 * 1024,
    val maxPendingMessagesPerSubscription: Int = 64,
    val maxCompletedPerSubscription: Int = 256,
    val retentionCount: Int = 50,
    val retentionBytes: Int = 64 * 1024,
) {
    init {
        require(partTtlMillis > 0) { "part TTL must be positive" }
        require(completedTtlMillis > 0) { "completed TTL must be positive" }
        require(maxPendingBytesPerSubscription >= 0)
        require(maxPendingMessagesPerSubscription >= 0)
        require(maxCompletedPerSubscription >= 0)
        require(retentionCount >= 0) { "retention count must not be negative" }
        require(retentionBytes >= 0) { "retention bytes must not be negative" }
    }
}

data class InboundState(
    val roleHeld: Boolean = true,
    val pending: Map<MessageKey, PendingMessage> = emptyMap(),
    val saved: List<AssembledMessage> = emptyList(),
    /** message key -> completion time; bounded by TTL and per-SIM cap. */
    val completed: Map<MessageKey, Long> = emptyMap(),
    val config: InboundConfig = InboundConfig(),
)

object InboundAssembly {

    fun initial(retentionCount: Int = 50,
                retentionBytes: Int = 64 * 1024): InboundState =
        InboundState(config = InboundConfig(retentionCount = retentionCount,
            retentionBytes = retentionBytes))

    fun initial(config: InboundConfig,
                completed: Map<MessageKey, Long> = emptyMap(),
                pending: Map<MessageKey, PendingMessage> = emptyMap()): InboundState =
        InboundState(config = config, completed = completed, pending = pending)

    /** Exact retention: evict the oldest until both limits fit. */
    fun retain(messages: List<AssembledMessage>, count: Int,
               bytes: Int): List<AssembledMessage> {
        require(count >= 0) { "retention count must not be negative" }
        require(bytes >= 0) { "retention bytes must not be negative" }
        var kept = messages
        while (kept.size > count ||
            kept.sumOf { it.body.toByteArray().size } > bytes
        ) {
            kept = kept.drop(1)
        }
        return kept
    }

    fun onPart(
        state: InboundState,
        part: IncomingPart,
        contactLookup: (String) -> String? = { null },
        log: (String) -> Unit = {},
    ): AssemblyResult = onPart(state, part, part.receivedAt, contactLookup, log)

    /** Wall-clock `now` is used for storage/display stamps; `elapsedNow` (monotonic) is used for TTL decisions.
     * When no monotonic clock is available, pass `elapsedNow = now` so the wall clock is the documented fallback. */
    fun onPart(
        state: InboundState,
        part: IncomingPart,
        now: Long,
        contactLookup: (String) -> String? = { null },
        log: (String) -> Unit = {},
    ): AssemblyResult = onPart(state, part, now, now, contactLookup, log)

    fun onPart(
        state: InboundState,
        part: IncomingPart,
        now: Long,
        elapsedNow: Long,
        contactLookup: (String) -> String? = { null },
        log: (String) -> Unit = {},
    ): AssemblyResult {
        if (!state.roleHeld) {
            // Attribution only: a throwing logger must not change the abort.
            runCatching { log("ROLE_LOST category=inbound_assembly") }
            return AssemblyResult(state, PartOutcome.ABORTED)
        }
        if (part.sender.isBlank() || part.totalParts < 1 ||
            part.partIndex !in 0 until part.totalParts
        ) {
            return AssemblyResult(state, PartOutcome.INVALID)
        }
        // Expire stale pending parts and completed keys first: a part from a
        // year ago can never mix with a fresh one, and a reused reference is
        // accepted again once its completed key has expired. TTL decisions use
        // the injected monotonic `elapsedNow`; wall-clock jumps therefore
        // cannot expire pending parts early or stretch their TTLs.
        var current = purge(state, now, elapsedNow)
        val key = MessageKey(part.subscriptionId, part.sender, part.reference)
        if (key in current.completed) {
            return AssemblyResult(current, PartOutcome.DUPLICATE)
        }
        val existing = current.pending[key]
        if (existing != null) {
            // A changed part count poisons the message even when the index
            // and body were already stored (a retransmitted segment).
            if (existing.totalParts != part.totalParts) {
                return AssemblyResult(
                    current.copy(pending = current.pending +
                        (key to existing.copy(conflicted = true))),
                    PartOutcome.CONFLICT)
            }
            val known = existing.parts[part.partIndex]
            if (known != null) {
                return if (known == part.body) {
                    AssemblyResult(current, PartOutcome.DUPLICATE)
                } else {
                    // A conflicting duplicate poisons the message: it is
                    // never saved with an arbitrary winner.
                    AssemblyResult(
                        current.copy(pending = current.pending +
                            (key to existing.copy(conflicted = true))),
                        PartOutcome.CONFLICT)
                }
            }
        }
        val total = existing?.totalParts ?: part.totalParts
        val pending = PendingMessage(
            key = key, totalParts = total,
            parts = (existing?.parts ?: emptyMap()) + (part.partIndex to part.body),
            firstReceivedAt = existing?.firstReceivedAt ?: now,
            lastReceivedAt = now,
            conflicted = existing?.conflicted ?: false,
            generation = minOf(existing?.generation ?: part.receivedAt, part.receivedAt),
            // Monotonic stamps drive TTL decisions; the part's own monotonic receipt
            // stamp is preferred, falling back to the injected elapsedNow (wall when no
            // monotonic clock is available). Kept independent of the wall stamps above.
            firstElapsedAt = existing?.firstElapsedAt ?: part.elapsedReceivedAt.takeIf { it > 0L } ?: elapsedNow,
            lastElapsedAt = part.elapsedReceivedAt.takeIf { it > 0L } ?: elapsedNow,
        )
        // Bound pending bytes/messages for this SIM before completing.
        current = boundPending(current.copy(
            pending = current.pending + (key to pending)), part.subscriptionId)
        // A message evicted by the pending bound is never completed.
        if (pending.parts.size == total && !pending.conflicted &&
            key in current.pending
        ) {
            // Ordering: the body is always concatenated by part index.
            val body = (0 until total).joinToString("") {
                pending.parts[it] ?: ""
            }
            val name = runCatching { contactLookup(part.sender) }.getOrNull()
            val message = AssembledMessage(key, body, total, now, name,
                pending.generation)
            val saved = retain(current.saved + message,
                current.config.retentionCount, current.config.retentionBytes)
            // Saved-only notification: never notify for an evicted message.
            val kept = message in saved
            current = boundCompleted(current.copy(
                pending = current.pending - key,
                saved = saved,
                completed = current.completed + (key to elapsedNow)),
                part.subscriptionId)
            return AssemblyResult(current, PartOutcome.ACCEPTED, message,
                if (kept) message else null)
        }
        return AssemblyResult(current, PartOutcome.ACCEPTED)
    }

    /** Role loss: pending parts are discarded, saved messages are kept. */
    fun onRoleLost(state: InboundState): InboundState =
        state.copy(roleHeld = false, pending = emptyMap())

    private fun purge(state: InboundState, now: Long, elapsedNow: Long): InboundState {
        // A pending message expires on an idle gap OR on its total age: a
        // slow drip of fresh parts can never keep a day-0 part alive. Elapsed
        // stamps are compared against the monotonic clock so wall-clock jumps
        // (forward or backward) cannot expire pending parts early or stretch TTLs.
        val pending = state.pending.filterValues {
            elapsedNow - it.lastElapsedAt <= state.config.partTtlMillis &&
                elapsedNow - it.firstElapsedAt <= state.config.partTtlMillis
        }
        val completed = state.completed.filterValues {
            elapsedNow - it <= state.config.completedTtlMillis
        }
        return if (pending.size == state.pending.size &&
            completed.size == state.completed.size
        ) state else state.copy(pending = pending, completed = completed)
    }

    private fun pendingBytes(messages: Collection<PendingMessage>): Int =
        messages.sumOf { pending ->
            pending.parts.values.sumOf { it.toByteArray().size }
        }

    private fun boundPending(state: InboundState, subscriptionId: Int): InboundState {
        var pending = state.pending
        fun mine(): List<PendingMessage> =
            pending.values.filter { it.key.subscriptionId == subscriptionId }
        fun over(): Boolean = pendingBytes(mine()) >
            state.config.maxPendingBytesPerSubscription ||
            mine().size > state.config.maxPendingMessagesPerSubscription
        while (over()) {
            val oldest = mine().minWithOrNull(
                compareBy({ it.lastReceivedAt }, { it.key.reference })) ?: break
            pending = pending - oldest.key
        }
        return if (pending === state.pending) state else state.copy(pending = pending)
    }

    private fun boundCompleted(state: InboundState, subscriptionId: Int): InboundState {
        var completed = state.completed
        fun mine(): Map<MessageKey, Long> =
            completed.filterKeys { it.subscriptionId == subscriptionId }
        while (mine().size > state.config.maxCompletedPerSubscription) {
            val oldest = mine().minByOrNull { it.value } ?: break
            completed = completed - oldest.key
        }
        return if (completed === state.completed) state
        else state.copy(completed = completed)
    }
}

/**
 * Thread-safe assembler for a live adapter. Every submission is serialized,
 * so interleaved parts from concurrent callers assemble exactly once.
 */
class InboundAssembler(
    retentionCount: Int = 50,
    retentionBytes: Int = 64 * 1024,
    private val clock: () -> Long = { 0L },
    /** Monotonic clock for TTL decisions. Defaults to no monotonic clock, in which case
     * [clock] (wall) is used as the documented fallback. Inject SystemClock::elapsedRealtime
     * at the adapter layer to make TTL immune to wall-clock jumps. */
    private val elapsedClock: () -> Long = { 0L },
) {
    private var state = InboundAssembly.initial(retentionCount, retentionBytes)

    @Synchronized
    fun submit(part: IncomingPart,
               contactLookup: (String) -> String? = { null }): AssemblyResult {
        val now = clock()
        // A missing monotonic clock (sentinel 0L) falls back to the wall clock, preserving
        // prior TTL behavior when no elapsed clock is injected.
        val elapsedNow = elapsedClock().takeIf { it > 0L } ?: now
        val result = InboundAssembly.onPart(state, part, now, elapsedNow, contactLookup)
        state = result.state
        return result
    }

    @Synchronized
    fun roleLost() {
        state = InboundAssembly.onRoleLost(state)
    }

    @Synchronized
    fun saved(): List<AssembledMessage> = state.saved
}

/**
 * Restart-safe journal of partially assembled multipart messages. Parts
 * recorded here survive process death and are restored by
 * [JournaledInboundAssembler].
 */
interface PendingJournal {
    fun pending(): Map<MessageKey, PendingMessage>
    fun record(message: PendingMessage)
    fun clear(key: MessageKey)

    /** Role-loss cleanup: drop every pending message. */
    fun clearAll()
}

class InMemoryPendingJournal : PendingJournal {
    private val entries = linkedMapOf<MessageKey, PendingMessage>()

    @Synchronized
    override fun pending(): Map<MessageKey, PendingMessage> = entries.toMap()

    @Synchronized
    override fun record(message: PendingMessage) {
        entries[message.key] = message
    }

    @Synchronized
    override fun clear(key: MessageKey) {
        entries.remove(key)
    }

    @Synchronized
    override fun clearAll() {
        entries.clear()
    }
}

/**
 * Durable [PendingJournal] over the SQL surface. Each operation is one
 * transaction, so a recorded message is all-or-nothing and a completion or
 * role-loss cleanup removes every part of a key atomically. Part bodies are
 * stored (they are needed to assemble) but are never logged.
 */
class SqlitePendingJournal(private val database: SqlDatabase) : PendingJournal {
    init {
        database.schemaTransaction {
            database.execute(SmsSchema.CREATE_PENDING)
            if (database.query(SmsSchema.PENDING_COLUMNS).none { it["name"] == "generation" }) {
                database.execute(SmsSchema.ADD_PENDING_GENERATION)
            }
        }
    }

    override fun pending(): Map<MessageKey, PendingMessage> {
        val grouped = linkedMapOf<MessageKey, MutableList<Map<String, Any?>>>()
        for (row in database.query(SmsSchema.SELECT_PENDING)) {
            val key = MessageKey(
                (row.getValue("subscription_id") as Number).toInt(),
                row.getValue("sender") as String,
                (row.getValue("reference") as Number).toInt())
            grouped.getOrPut(key) { mutableListOf() } += row
        }
        return grouped.mapValues { (key, rows) ->
            val first = rows.first()
            PendingMessage(
                key = key,
                totalParts = (first.getValue("total_parts") as Number).toInt(),
                parts = rows.associate {
                    (it.getValue("part_index") as Number).toInt() to
                        it.getValue("body") as String
                }.toSortedMap(),
                firstReceivedAt =
                    (first.getValue("first_received_at") as Number).toLong(),
                lastReceivedAt = rows.maxOf {
                    (it.getValue("last_received_at") as Number).toLong()
                },
                // Older journals have only the original processing timestamp.
                generation = ((first["generation"] ?: first.getValue("first_received_at")) as Number).toLong(),
                conflicted = rows.any {
                    (it.getValue("conflicted") as Number).toInt() != 0
                })
        }
    }

    override fun record(message: PendingMessage) {
        database.transaction {
            database.execute(SmsSchema.PENDING_CLEAR,
                listOf(message.key.subscriptionId, message.key.sender,
                    message.key.reference))
            for ((index, body) in message.parts) {
                database.execute(SmsSchema.PENDING_RECORD, listOf(
                    message.key.subscriptionId, message.key.sender,
                    message.key.reference, index, message.totalParts, body,
                    message.firstReceivedAt, message.lastReceivedAt,
                    if (message.conflicted) 1 else 0, message.generation))
            }
        }
    }

    override fun clear(key: MessageKey) {
        database.transaction {
            database.execute(SmsSchema.PENDING_CLEAR,
                listOf(key.subscriptionId, key.sender, key.reference))
        }
    }

    override fun clearAll() {
        database.transaction {
            database.execute(SmsSchema.PENDING_CLEAR_ALL)
        }
    }
}

/**
 * Inbound assembler whose pending parts are journaled after every submission
 * and restored on construction, so a restart continues a multipart message
 * instead of losing its earlier parts. The journal keeps only pending state.
 */
class JournaledInboundAssembler(
    private val journal: PendingJournal,
    config: InboundConfig = InboundConfig(),
    private val clock: () -> Long = { 0L },
    /** Monotonic clock for TTL decisions; falls back to [clock] when unset (see [InboundAssembler]). */
    private val elapsedClock: () -> Long = { 0L },
) {
    private var state = InboundAssembly.initial(config, pending = journal.pending())

    @Synchronized
    fun submit(part: IncomingPart,
               contactLookup: (String) -> String? = { null }): AssemblyResult {
        val now = clock()
        val elapsedNow = elapsedClock().takeIf { it > 0L } ?: now
        val result = InboundAssembly.onPart(state, part, now, elapsedNow, contactLookup)
        syncJournal(result.state)
        state = result.state
        return result
    }

    @Synchronized
    fun roleLost() {
        state = InboundAssembly.onRoleLost(state)
        journal.clearAll()
    }

    @Synchronized
    fun saved(): List<AssembledMessage> = state.saved

    private fun syncJournal(state: InboundState) {
        state.pending.values.forEach(journal::record)
        for (key in journal.pending().keys - state.pending.keys) {
            journal.clear(key)
        }
    }
}

/**
 * Assembler that persists saved messages and completed markers through the
 * [SmsStore] contract. Completed markers are restored on startup and
 * pruned by age, so a restart neither saves a message twice nor blocks a
 * legitimately reused reference forever. Inbound rows are never deleted.
 */
class PersistentInboundAssembler(
    private val store: SmsStore,
    private val config: InboundConfig = InboundConfig(),
    private val clock: () -> Long = { 0L },
    private val journal: PendingJournal? = null,
    /** Monotonic clock for TTL decisions; falls back to [clock] when unset (see [InboundAssembler]). */
    private val elapsedClock: () -> Long = { 0L },
) {
    private var state: InboundState = restore()
    private var cleanupPending = false

    private fun restore(): InboundState {
        val since = clock() - config.completedTtlMillis
        store.pruneCompleted(since)
        return InboundAssembly.initial(config,
            completed = store.completedMarkers(since).associate {
                MessageKey(it.subscriptionId, it.sender, it.reference) to
                    it.completedAt
            },
            // Restart-safe: pending multipart parts come back from the journal.
            pending = journal?.pending().orEmpty())
    }

    @Synchronized
    fun submit(part: IncomingPart,
               contactLookup: (String) -> String? = { null }): AssemblyResult {
        if (cleanupPending && !clearPendingJournal()) return AssemblyResult(state, PartOutcome.ABORTED)
        val now = clock()
        val elapsedNow = elapsedClock().takeIf { it > 0L } ?: now
        val result = InboundAssembly.onPart(state, part, now, elapsedNow, contactLookup)
        val message = result.assembled
        if (message != null) {
            val row = stored(message)
            val marker = CompletedMarker(
                subscriptionId = message.key.subscriptionId,
                sender = message.key.sender,
                reference = message.key.reference,
                generation = message.firstPartAt,
                completedAt = now)
            // Expiry and eviction happen before completion. Persist those
            // removals first so a crash after the inbox commit cannot restore
            // an unrelated discarded message. Keep this message retryable.
            if (journal != null) {
                for (key in state.pending.keys - result.state.pending.keys - message.key) {
                    journal.clear(key)
                    state = state.copy(pending = state.pending - key)
                }
            }
            // One transaction: the inbox row and its restart marker are
            // both present or both absent after a crash or role loss.
            // A failed transaction must leave the last part retryable. Once committed,
            // a cleanup failure must not make the same message eligible for a second alert.
            val inserted = store.saveAssembled(row, marker) == InsertResult.INSERTED
            // A replay can outlive the bounded marker. Keep the refreshed marker
            // and cleared pending state without evicting a saved message or notifying.
            state = if (inserted) result.state else result.state.copy(saved = state.saved)
            // Completion cleanup, after the save is durable: a crash before
            // this clear leaves a pending entry that replays as DUPLICATE,
            // so nothing is lost and nothing is stored twice.
            journal?.clear(message.key)
            store.pruneCompleted(now - config.completedTtlMillis)
            if (!inserted) return AssemblyResult(state, PartOutcome.DUPLICATE)
        } else {
            syncPending(result.state)
            state = result.state
        }
        return result
    }

    /**
     * Single alert decision for a stored message: true only for the first
     * decider, so a redelivery or a concurrent decider cannot double-alert.
     * A stale decision (message read already) is canceled. The inbound row
     * is never touched.
     */
    @Synchronized
    fun decideAlert(message: AssembledMessage, shownAt: Long): Boolean =
        store.decideAlert(stored(message), shownAt)

    /** Withdraw the alert for a message; the inbox row is kept. */
    @Synchronized
    fun cancelAlert(message: AssembledMessage): Boolean =
        store.cancelAlert(stored(message))

    private fun stored(message: AssembledMessage) = StoredMessage(
        subscriptionId = message.key.subscriptionId,
        sender = message.key.sender,
        reference = message.key.reference,
        body = message.body,
        receivedAt = message.completedAt,
        generation = message.firstPartAt)

    /**
     * Role-loss cleanup. Returns false when the durable journal could not be
     * cleared; the cleanup is retried on the next [submit] or [roleLost].
     */
    @Synchronized
    fun roleLost(): Boolean {
        state = InboundAssembly.onRoleLost(state)
        return clearPendingJournal()
    }

    private fun clearPendingJournal(): Boolean {
        val journal = journal ?: return true
        return try {
            journal.clearAll()
            cleanupPending = false
            true
        } catch (_: Exception) {
            cleanupPending = true
            false
        }
    }

    @Synchronized
    fun saved(): List<AssembledMessage> = state.saved

    /**
     * Reconciles an ambiguous success: the provider insert may have committed
     * before the SQLite completion. A complete pending message whose provider
     * identity already exists is completed locally (inbox row + marker +
     * journal clear) instead of being inserted into the provider again.
     * A SecurityException from [providerIdentity] means role loss: the
     * reconciliation stops and keeps the remaining pending entries.
     */
    @Synchronized
    fun reconcile(providerIdentity: (StoredMessage) -> Long?): List<MessageKey> {
        val reconciled = mutableListOf<MessageKey>()
        for (pending in state.pending.values.toList()) {
            if (pending.parts.size != pending.totalParts || pending.conflicted) {
                continue
            }
            val candidate = storedMessage(pending)
            val providerId = try {
                providerIdentity(candidate)
            } catch (security: SecurityException) {
                break // role loss: keep the rest pending
            } ?: continue // provider has no row: nothing to reconcile
            val now = clock()
            val elapsedNow = elapsedClock().takeIf { it > 0L } ?: now
            // Idempotent under concurrent owners: the inbox key is unique,
            // the marker replaces and the journal clear is idempotent.
            store.saveAssembled(candidate.copy(providerId = providerId),
                CompletedMarker(
                    subscriptionId = pending.key.subscriptionId,
                    sender = pending.key.sender,
                    reference = pending.key.reference,
                    generation = pending.generation,
                    completedAt = now))
            journal?.clear(pending.key)
            state = state.copy(
                pending = state.pending - pending.key,
                completed = state.completed + (pending.key to elapsedNow))
            reconciled += pending.key
        }
        return reconciled
    }

    private fun storedMessage(pending: PendingMessage) = StoredMessage(
        subscriptionId = pending.key.subscriptionId,
        sender = pending.key.sender,
        reference = pending.key.reference,
        body = (0 until pending.totalParts).joinToString("") {
            pending.parts[it] ?: ""
        },
        receivedAt = pending.lastReceivedAt,
        generation = pending.generation)


    private fun syncPending(state: InboundState) {
        val journal = journal ?: return
        state.pending.values.forEach(journal::record)
        for (key in journal.pending().keys - state.pending.keys) {
            journal.clear(key)
        }
    }
}
