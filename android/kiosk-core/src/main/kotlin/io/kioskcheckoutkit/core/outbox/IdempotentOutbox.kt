package io.kioskcheckoutkit.core.outbox

import io.kioskcheckoutkit.core.basket.BasketLineItem
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
enum class OutboxStatus {
    PENDING_RECONCILIATION,
    RECONCILED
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
    val createdAtEpochMs: Long
)

@Serializable
data class OutboxSnapshot(
    val baskets: Map<String, OfflineBasketDraft> = emptyMap(),
    val transactions: Map<String, OutboxTransactionRecord> = emptyMap()
)

class MissingAuthorizationEvidenceException :
    IllegalStateException("Authorized transaction with positive total requires terminal authCodes")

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

class FileOutboxStore(private val file: File) : OutboxStore {
    private val mutex = Mutex()
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    override suspend fun read(): OutboxSnapshot = mutex.withLock {
        if (!file.exists()) return OutboxSnapshot()
        json.decodeFromString(file.readText())
    }

    override suspend fun write(snapshot: OutboxSnapshot): Unit = mutex.withLock {
        file.parentFile?.mkdirs()
        val tempFile = File(file.parentFile, "${file.name}.tmp")
        tempFile.writeText(json.encodeToString(snapshot))
        Files.move(
            tempFile.toPath(),
            file.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
        Unit
    }
}

/**
 * Persistent idempotent outbox strictly separating offline basket persistence
 * from online/terminal-authorized transaction reconciliation.
 */
class IdempotentOutbox(private val store: OutboxStore) {
    private val mutex = Mutex()

    suspend fun saveOfflineBasket(draft: OfflineBasketDraft) = mutex.withLock {
        val snapshot = store.read()
        store.write(snapshot.copy(baskets = snapshot.baskets + (draft.basketId to draft)))
    }

    suspend fun loadOfflineBasket(basketId: String): OfflineBasketDraft? = mutex.withLock {
        store.read().baskets[basketId]
    }

    /**
     * Enqueues an authorized transaction idempotently by [OutboxTransactionRecord.idempotencyKey].
     * Returns `true` if inserted, `false` if an entry with the same key already exists.
     */
    suspend fun enqueueAuthorizedTransaction(record: OutboxTransactionRecord): Boolean = mutex.withLock {
        if (record.totalPaidMinor > 0L && record.authCodes.isEmpty()) {
            throw MissingAuthorizationEvidenceException()
        }
        val snapshot = store.read()
        if (snapshot.transactions.containsKey(record.idempotencyKey)) {
            return false
        }
        store.write(snapshot.copy(transactions = snapshot.transactions + (record.idempotencyKey to record)))
        true
    }

    suspend fun pendingTransactions(): List<OutboxTransactionRecord> = mutex.withLock {
        store.read().transactions.values
            .filter { it.status == OutboxStatus.PENDING_RECONCILIATION }
            .sortedBy { it.createdAtEpochMs }
    }

    suspend fun markReconciled(idempotencyKey: String, receiptNumber: String) = mutex.withLock {
        val snapshot = store.read()
        val existing = snapshot.transactions[idempotencyKey] ?: return
        val updated = existing.copy(
            status = OutboxStatus.RECONCILED,
            receiptNumber = receiptNumber
        )
        store.write(snapshot.copy(transactions = snapshot.transactions + (idempotencyKey to updated)))
    }
}
