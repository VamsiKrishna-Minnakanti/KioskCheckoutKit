package io.kioskcheckoutkit.core.outbox

import io.kioskcheckoutkit.core.basket.BasketLineItem
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class OfflineBasketDraft(
    val basketId: String,
    val items: List<BasketLineItem>,
    val updatedAtEpochMs: Long
)

@Serializable
enum class OutboxStatus(val wireName: String) {
    @SerialName("pendingReconciliation")
    PENDING_RECONCILIATION("pendingReconciliation"),

    @SerialName("reconciled")
    RECONCILED("reconciled"),

    @SerialName("deadLetter")
    DEAD_LETTER("deadLetter")
}

@Serializable
data class OutboxTransactionRecord(
    val transactionId: String,
    val idempotencyKey: String,
    val basketId: String,
    val totalPaidMinor: Long,
    val authCodes: List<String>,
    val status: OutboxStatus = OutboxStatus.PENDING_RECONCILIATION,
    val receiptNumber: String? = null,
    val createdAtEpochMs: Long,
    val attemptCount: Int = 0,
    val nextRetryAtEpochMs: Long = 0L,
    val lastError: String? = null
)

@Serializable
data class OutboxSnapshot(
    val schemaVersion: Int = 2,
    val baskets: Map<String, OfflineBasketDraft> = emptyMap(),
    val transactions: Map<String, OutboxTransactionRecord> = emptyMap()
)

enum class FailureOutcome {
    RESCHEDULED,
    DEAD_LETTERED,
    IGNORED
}

class MissingAuthorizationEvidenceException :
    IllegalStateException("Authorized transaction with positive total requires non-blank terminal authCodes")

class IdempotencyConflictException(idempotencyKey: String) :
    IllegalStateException("Conflicting transaction payload for idempotencyKey=$idempotencyKey")

/**
 * Atomic persistence contract matching Swift's OutboxStore.update to prevent lost updates
 * when multiple IdempotentOutbox instances or background workers share a store.
 */
interface OutboxStore {
    suspend fun read(): OutboxSnapshot
    suspend fun <T> update(transform: (OutboxSnapshot) -> Pair<OutboxSnapshot, T>): T
}

class InMemoryOutboxStore(initial: OutboxSnapshot = OutboxSnapshot()) : OutboxStore {
    private val mutex = Mutex()
    private var snapshot: OutboxSnapshot = initial

    override suspend fun read(): OutboxSnapshot = mutex.withLock { snapshot }

    override suspend fun <T> update(transform: (OutboxSnapshot) -> Pair<OutboxSnapshot, T>): T = mutex.withLock {
        val (updated, result) = transform(snapshot)
        snapshot = updated
        result
    }
}

/**
 * Crash-safe JSON file store executing disk I/O on [ioDispatcher], syncing to disk via `fd.sync()`,
 * and atomically replacing the target file (with fallback for non-atomic filesystems).
 */
class FileOutboxStore(
    private val file: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : OutboxStore {
    private val mutex = Mutex()
    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
    }

    override suspend fun read(): OutboxSnapshot = mutex.withLock {
        withContext(ioDispatcher) { readSync() }
    }

    override suspend fun <T> update(transform: (OutboxSnapshot) -> Pair<OutboxSnapshot, T>): T = mutex.withLock {
        withContext(ioDispatcher) {
            val current = readSync()
            val (updated, result) = transform(current)
            writeSync(updated)
            result
        }
    }

    private fun readSync(): OutboxSnapshot {
        if (!file.exists()) return OutboxSnapshot()
        return json.decodeFromString(file.readText())
    }

    private fun writeSync(snapshot: OutboxSnapshot) {
        val target = file.absoluteFile
        val parent = target.parentFile ?: error("Outbox file must have a parent directory")
        parent.mkdirs()

        val tempPath = Files.createTempFile(parent.toPath(), "${target.name}.", ".tmp")
        try {
            val payload = json.encodeToString(snapshot).toByteArray(Charsets.UTF_8)
            FileOutputStream(tempPath.toFile()).use { fos ->
                fos.write(payload)
                fos.flush()
                fos.fd.sync()
            }
            try {
                Files.move(
                    tempPath,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempPath,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (t: Throwable) {
            Files.deleteIfExists(tempPath)
            throw t
        }
    }
}

/**
 * Persistent idempotent outbox strictly separating offline basket persistence
 * from online/terminal-authorized transaction reconciliation.
 */
class IdempotentOutbox(private val store: OutboxStore) {

    suspend fun saveOfflineBasket(draft: OfflineBasketDraft) {
        require(draft.basketId.isNotBlank()) { "basketId must not be blank" }
        store.update { snapshot ->
            snapshot.copy(baskets = snapshot.baskets + (draft.basketId to draft)) to Unit
        }
    }

    suspend fun loadOfflineBasket(basketId: String): OfflineBasketDraft? =
        store.read().baskets[basketId]

    /**
     * Enqueues an authorized transaction idempotently by [OutboxTransactionRecord.idempotencyKey].
     * Returns `true` if inserted, `false` if an identical entry already exists.
     */
    suspend fun enqueueAuthorizedTransaction(record: OutboxTransactionRecord): Boolean {
        require(record.transactionId.isNotBlank()) { "transactionId must not be blank" }
        require(record.idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(record.basketId.isNotBlank()) { "basketId must not be blank" }
        require(record.totalPaidMinor >= 0L) { "totalPaidMinor must be non-negative" }

        val validAuthCodes = record.authCodes.filter { it.isNotBlank() }
        if (record.totalPaidMinor > 0L && validAuthCodes.isEmpty()) {
            throw MissingAuthorizationEvidenceException()
        }

        return store.update { snapshot ->
            val existing = snapshot.transactions[record.idempotencyKey]
            if (existing != null) {
                if (existing.basketId != record.basketId || existing.totalPaidMinor != record.totalPaidMinor) {
                    throw IdempotencyConflictException(record.idempotencyKey)
                }
                snapshot to false
            } else {
                snapshot.copy(transactions = snapshot.transactions + (record.idempotencyKey to record)) to true
            }
        }
    }

    suspend fun transaction(idempotencyKey: String): OutboxTransactionRecord? =
        store.read().transactions[idempotencyKey]

    suspend fun pendingTransactions(): List<OutboxTransactionRecord> =
        store.read().transactions.values
            .filter { it.status == OutboxStatus.PENDING_RECONCILIATION }
            .sortedBy { it.createdAtEpochMs }

    suspend fun deadLetterTransactions(): List<OutboxTransactionRecord> =
        store.read().transactions.values
            .filter { it.status == OutboxStatus.DEAD_LETTER }
            .sortedBy { it.createdAtEpochMs }

    suspend fun markReconciled(
        idempotencyKey: String,
        receiptNumber: String,
        incrementAttempt: Boolean = false
    ) {
        val trimmedReceipt = receiptNumber.trim()
        require(trimmedReceipt.isNotEmpty()) { "receiptNumber must not be blank" }
        store.update { snapshot ->
            val existing = snapshot.transactions[idempotencyKey] ?: return@update snapshot to Unit
            if (existing.status != OutboxStatus.PENDING_RECONCILIATION) return@update snapshot to Unit
            val updated = existing.copy(
                status = OutboxStatus.RECONCILED,
                receiptNumber = trimmedReceipt,
                attemptCount = if (incrementAttempt) existing.attemptCount + 1 else existing.attemptCount,
                nextRetryAtEpochMs = 0L,
                lastError = null
            )
            snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)) to Unit
        }
    }

    /**
     * Atomically increments attemptCount and either reschedules with backoff or quarantines to DEAD_LETTER.
     */
    suspend fun recordTransientFailureOrQuarantine(
        idempotencyKey: String,
        reason: String,
        nowEpochMs: Long,
        policy: RetryPolicy
    ): FailureOutcome = store.update { snapshot ->
        val existing = snapshot.transactions[idempotencyKey] ?: return@update snapshot to FailureOutcome.IGNORED
        if (existing.status != OutboxStatus.PENDING_RECONCILIATION) return@update snapshot to FailureOutcome.IGNORED
        val nextAttempt = existing.attemptCount + 1
        if (policy.shouldQuarantine(nextAttempt)) {
            val updated = existing.copy(
                status = OutboxStatus.DEAD_LETTER,
                attemptCount = nextAttempt,
                nextRetryAtEpochMs = 0L,
                lastError = reason
            )
            snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)) to FailureOutcome.DEAD_LETTERED
        } else {
            val delay = policy.delayMs(nextAttempt)
            val nextAt = try {
                Math.addExact(nowEpochMs, delay)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
            val updated = existing.copy(
                attemptCount = nextAttempt,
                nextRetryAtEpochMs = maxOf(0L, nextAt),
                lastError = reason
            )
            snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)) to FailureOutcome.RESCHEDULED
        }
    }

    suspend fun markDeadLetter(idempotencyKey: String, reason: String) {
        store.update { snapshot ->
            val existing = snapshot.transactions[idempotencyKey] ?: return@update snapshot to Unit
            if (existing.status != OutboxStatus.PENDING_RECONCILIATION) return@update snapshot to Unit
            val updated = existing.copy(
                status = OutboxStatus.DEAD_LETTER,
                attemptCount = existing.attemptCount + 1,
                nextRetryAtEpochMs = 0L,
                lastError = reason
            )
            snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)) to Unit
        }
    }
}
