package io.kioskcheckoutkit.core.outbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * Deterministic exponential backoff and poison-pill quarantine policy.
 */
@Serializable
data class RetryPolicy(
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 60_000L,
    val maxAttempts: Int = 5
) {
    init {
        require(baseDelayMs >= 1L) { "baseDelayMs must be >= 1" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs" }
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
    }

    /** Computes delay for the 1-based failed attempt number (`baseDelayMs * 2^(attempt-1)` capped at `maxDelayMs`). */
    fun delayMs(forFailedAttempt: Int): Long {
        val clampedExponent = (forFailedAttempt - 1).coerceIn(0, 30)
        val multiplier = 1L shl clampedExponent
        return try {
            minOf(Math.multiplyExact(baseDelayMs, multiplier), maxDelayMs)
        } catch (_: ArithmeticException) {
            maxDelayMs
        }
    }

    fun shouldQuarantine(afterAttemptCount: Int): Boolean = afterAttemptCount >= maxAttempts
}

sealed interface OutboxSubmissionResult {
    data class Accepted(val receiptNumber: String) : OutboxSubmissionResult
    data class AlreadyReconciled(val receiptNumber: String) : OutboxSubmissionResult
    data class TransientFailure(val reason: String) : OutboxSubmissionResult
    data class PermanentFailure(val reason: String) : OutboxSubmissionResult
}

/**
 * Vendor-agnostic backend/OMS submission contract for outbox reconciliation.
 */
interface OutboxTransport {
    suspend fun submit(record: OutboxTransactionRecord): OutboxSubmissionResult
}

/**
 * Fault-injecting transport simulator for local testing and demos.
 */
class FaultInjectingOutboxTransport(
    private var defaultOutcome: OutboxSubmissionResult = OutboxSubmissionResult.Accepted("SIM-RCPT")
) : OutboxTransport {
    private val mutex = Mutex()
    private val outcomeQueue = ArrayDeque<OutboxSubmissionResult>()
    private val _submittedKeys = mutableListOf<String>()

    suspend fun enqueueOutcome(outcome: OutboxSubmissionResult) = mutex.withLock {
        outcomeQueue.addLast(outcome)
    }

    suspend fun setDefaultOutcome(outcome: OutboxSubmissionResult) = mutex.withLock {
        defaultOutcome = outcome
    }

    suspend fun submittedKeys(): List<String> = mutex.withLock { _submittedKeys.toList() }

    override suspend fun submit(record: OutboxTransactionRecord): OutboxSubmissionResult = mutex.withLock {
        _submittedKeys.add(record.idempotencyKey)
        if (outcomeQueue.isNotEmpty()) outcomeQueue.removeFirst() else defaultOutcome
    }
}

data class ReconciliationBatchReport(
    val reconciledCount: Int,
    val rescheduledCount: Int,
    val deadLetteredCount: Int,
    val skippedNotDueCount: Int
)

/**
 * Drives due outbox transactions through [OutboxTransport] with deterministic backoff,
 * per-record fault isolation, and cooperative cancellation handling.
 */
class OutboxReconciler(
    private val outbox: IdempotentOutbox,
    private val transport: OutboxTransport,
    private val policy: RetryPolicy = RetryPolicy()
) {
    private val mutex = Mutex()

    suspend fun reconcileDue(nowEpochMs: Long): ReconciliationBatchReport = mutex.withLock {
        val pending = outbox.pendingTransactions()
        var reconciled = 0
        var rescheduled = 0
        var deadLettered = 0
        var skipped = 0

        for (record in pending) {
            currentCoroutineContext().ensureActive()

            if (record.nextRetryAtEpochMs > nowEpochMs) {
                skipped += 1
                continue
            }

            val outcome = try {
                transport.submit(record)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                OutboxSubmissionResult.TransientFailure(e.message ?: e::class.simpleName.orEmpty())
            }

            when (outcome) {
                is OutboxSubmissionResult.Accepted -> {
                    val receipt = outcome.receiptNumber.trim()
                    if (receipt.isEmpty()) {
                        when (outbox.recordTransientFailureOrQuarantine(
                            record.idempotencyKey,
                            "Transport returned blank receiptNumber",
                            nowEpochMs,
                            policy
                        )) {
                            FailureOutcome.DEAD_LETTERED -> deadLettered += 1
                            FailureOutcome.RESCHEDULED -> rescheduled += 1
                            FailureOutcome.IGNORED -> Unit
                        }
                    } else {
                        outbox.markReconciled(record.idempotencyKey, receipt, incrementAttempt = true)
                        reconciled += 1
                    }
                }
                is OutboxSubmissionResult.AlreadyReconciled -> {
                    val receipt = outcome.receiptNumber.trim()
                    if (receipt.isEmpty()) {
                        when (outbox.recordTransientFailureOrQuarantine(
                            record.idempotencyKey,
                            "Transport returned blank receiptNumber",
                            nowEpochMs,
                            policy
                        )) {
                            FailureOutcome.DEAD_LETTERED -> deadLettered += 1
                            FailureOutcome.RESCHEDULED -> rescheduled += 1
                            FailureOutcome.IGNORED -> Unit
                        }
                    } else {
                        outbox.markReconciled(record.idempotencyKey, receipt, incrementAttempt = true)
                        reconciled += 1
                    }
                }
                is OutboxSubmissionResult.TransientFailure -> {
                    when (outbox.recordTransientFailureOrQuarantine(
                        record.idempotencyKey,
                        outcome.reason,
                        nowEpochMs,
                        policy
                    )) {
                        FailureOutcome.DEAD_LETTERED -> deadLettered += 1
                        FailureOutcome.RESCHEDULED -> rescheduled += 1
                        FailureOutcome.IGNORED -> Unit
                    }
                }
                is OutboxSubmissionResult.PermanentFailure -> {
                    outbox.markDeadLetter(record.idempotencyKey, outcome.reason)
                    deadLettered += 1
                }
            }
        }

        ReconciliationBatchReport(
            reconciledCount = reconciled,
            rescheduledCount = rescheduled,
            deadLetteredCount = deadLettered,
            skippedNotDueCount = skipped
        )
    }
}
