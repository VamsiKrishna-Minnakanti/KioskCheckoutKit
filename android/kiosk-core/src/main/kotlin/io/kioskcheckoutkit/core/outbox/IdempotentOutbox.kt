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

class MissingAuthorizationEvidenceException :
    IllegalStateException("Authorized transaction with positive total requires non-blank terminal authCodes")

class IdempotencyConflictException(idempotencyKey: String) :
    IllegalStateException("Conflicting transaction payload for idempotencyKey=$idempotencyKey")

interface OutboxStore {
    suspend fun read(): OutboxSnapshot
    suspend fun write(snapshot: OutboxSnapshot)
}

class InMemoryOutboxStore(initial: OutboxSnapshot = OutboxSnapshot()) : OutboxStore {
    private val mutex = Mutex()
    private var snapshot: OutboxSnapshot = initial

    override suspend fun read(): OutboxSnapshot = mutex.withLock { snapshot }

    override suspend fun write(snapshot: OutboxSnapshot) = mutex.withLock {
        this.snapshot = snapshot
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
        withContext(ioDispatcher) {
            if (!file.exists()) return@withContext OutboxSnapshot()
            json.decodeFromString(file.readText())
        }
    }

    override suspend fun write(snapshot: OutboxSnapshot): Unit = mutex.withLock {
        withContext(ioDispatcher) {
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
            Unit
        }
    }
}

/**
 * Persistent idempotent outbox strictly separating offline basket persistence
 * from online/terminal-authorized transaction reconciliation.
 */
class IdempotentOutbox(private val store: OutboxStore) {
    private val mutex = Mutex()

    suspend fun saveOfflineBasket(draft: OfflineBasketDraft) = mutex.withLock {
        require(draft.basketId.isNotBlank()) { "basketId must not be blank" }
        val snapshot = store.read()
        store.write(snapshot.copy(baskets = snapshot.baskets + (draft.basketId to draft)))
    }

    suspend fun loadOfflineBasket(basketId: String): OfflineBasketDraft? = mutex.withLock {
        store.read().baskets[basketId]
    }

    /**
     * Enqueues an authorized transaction idempotently by [OutboxTransactionRecord.idempotencyKey].
     * Returns `true` if inserted, `false` if an identical entry already exists.
     */
    suspend fun enqueueAuthorizedTransaction(record: OutboxTransactionRecord): Boolean = mutex.withLock {
        require(record.transactionId.isNotBlank()) { "transactionId must not be blank" }
        require(record.idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(record.basketId.isNotBlank()) { "basketId must not be blank" }
        require(record.totalPaidMinor >= 0L) { "totalPaidMinor must be non-negative" }

        val validAuthCodes = record.authCodes.filter { it.isNotBlank() }
        if (record.totalPaidMinor > 0L && validAuthCodes.isEmpty()) {
            throw MissingAuthorizationEvidenceException()
        }
        val snapshot = store.read()
        val existing = snapshot.transactions[record.idempotencyKey]
        if (existing != null) {
            if (existing.basketId != record.basketId || existing.totalPaidMinor != record.totalPaidMinor) {
                throw IdempotencyConflictException(record.idempotencyKey)
            }
            return false
        }
        store.write(snapshot.copy(transactions = snapshot.transactions + (record.idempotencyKey to record)))
        true
    }

    suspend fun transaction(idempotencyKey: String): OutboxTransactionRecord? = mutex.withLock {
        store.read().transactions[idempotencyKey]
    }

    suspend fun pendingTransactions(): List<OutboxTransactionRecord> = mutex.withLock {
        store.read().transactions.values
            .filter { it.status == OutboxStatus.PENDING_RECONCILIATION }
            .sortedBy { it.createdAtEpochMs }
    }

    suspend fun deadLetterTransactions(): List<OutboxTransactionRecord> = mutex.withLock {
        store.read().transactions.values
            .filter { it.status == OutboxStatus.DEAD_LETTER }
            .sortedBy { it.createdAtEpochMs }
    }

    suspend fun markReconciled(
        idempotencyKey: String,
        receiptNumber: String,
        incrementAttempt: Boolean = false
    ) = mutex.withLock {
        val trimmedReceipt = receiptNumber.trim()
        require(trimmedReceipt.isNotEmpty()) { "receiptNumber must not be blank" }
        val snapshot = store.read()
        val existing = snapshot.transactions[idempotencyKey] ?: return
        if (existing.status == OutboxStatus.RECONCILED) return
        val updated = existing.copy(
            status = OutboxStatus.RECONCILED,
            receiptNumber = trimmedReceipt,
            attemptCount = if (incrementAttempt) existing.attemptCount + 1 else existing.attemptCount,
            nextRetryAtEpochMs = 0L,
            lastError = null
        )
        store.write(snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)))
    }

    suspend fun recordTransientFailure(
        idempotencyKey: String,
        reason: String,
        nextRetryAtEpochMs: Long
    ) = mutex.withLock {
        val snapshot = store.read()
        val existing = snapshot.transactions[idempotencyKey] ?: return
        if (existing.status != OutboxStatus.PENDING_RECONCILIATION) return
        val updated = existing.copy(
            attemptCount = existing.attemptCount + 1,
            nextRetryAtEpochMs = maxOf(0L, nextRetryAtEpochMs),
            lastError = reason
        )
        store.write(snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)))
    }

    suspend fun markDeadLetter(idempotencyKey: String, reason: String) = mutex.withLock {
        val snapshot = store.read()
        val existing = snapshot.transactions[idempotencyKey] ?: return
        if (existing.status != OutboxStatus.PENDING_RECONCILIATION) return
        val updated = existing.copy(
            status = OutboxStatus.DEAD_LETTER,
            attemptCount = existing.attemptCount + 1,
            nextRetryAtEpochMs = 0L,
            lastError = reason
        )
        store.write(snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)))
    }
}
