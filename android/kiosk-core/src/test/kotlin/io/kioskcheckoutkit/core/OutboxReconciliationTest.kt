package io.kioskcheckoutkit.core

import io.kioskcheckoutkit.core.outbox.FaultInjectingOutboxTransport
import io.kioskcheckoutkit.core.outbox.IdempotentOutbox
import io.kioskcheckoutkit.core.outbox.InMemoryOutboxStore
import io.kioskcheckoutkit.core.outbox.OutboxReconciler
import io.kioskcheckoutkit.core.outbox.OutboxSubmissionResult
import io.kioskcheckoutkit.core.outbox.OutboxTransactionRecord
import io.kioskcheckoutkit.core.outbox.RetryPolicy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val reconJson = Json { ignoreUnknownKeys = true }

private fun locateReconSpec(): File {
    val candidates = listOf(
        File("../../spec/reconciliation-vectors.json"),
        File("../spec/reconciliation-vectors.json"),
        File("spec/reconciliation-vectors.json")
    )
    return candidates.firstOrNull { it.exists() }
        ?: error("Unable to locate spec/reconciliation-vectors.json from ${File(".").absolutePath}")
}

@Serializable
private data class ReconSpecDoc(
    val schemaVersion: String,
    val vectors: List<ReconVector>
)

@Serializable
private data class ReconVector(
    val id: String,
    val policy: ReconPolicyInput,
    val steps: List<ReconStepInput>
)

@Serializable
private data class ReconPolicyInput(
    val baseDelayMs: Long,
    val maxDelayMs: Long,
    val maxAttempts: Int
)

@Serializable
private data class ReconStepInput(
    val nowEpochMs: Long,
    val transportOutcome: ReconOutcomeInput,
    val expectedStatus: String,
    val expectedAttemptCount: Int,
    val expectedNextRetryAtEpochMs: Long? = null,
    val expectedReceiptNumber: String? = null
)

@Serializable
private data class ReconOutcomeInput(
    val type: String,
    val receiptNumber: String? = null,
    val reason: String? = null
)

class OutboxReconciliationTest {

    @Test
    fun reconciliationMatchesSharedSpecVectors() = runTest {
        val doc = reconJson.decodeFromString<ReconSpecDoc>(locateReconSpec().readText())
        assertTrue(doc.vectors.isNotEmpty())

        for (vector in doc.vectors) {
            val outbox = IdempotentOutbox(InMemoryOutboxStore())
            val transport = FaultInjectingOutboxTransport()
            val policy = RetryPolicy(
                baseDelayMs = vector.policy.baseDelayMs,
                maxDelayMs = vector.policy.maxDelayMs,
                maxAttempts = vector.policy.maxAttempts
            )
            val reconciler = OutboxReconciler(outbox, transport, policy)
            val key = "KEY-${vector.id}"

            outbox.enqueueAuthorizedTransaction(
                OutboxTransactionRecord(
                    transactionId = "TX-${vector.id}",
                    idempotencyKey = key,
                    basketId = "B-${vector.id}",
                    totalPaidMinor = 1200L,
                    authCodes = listOf("AUTH-1"),
                    createdAtEpochMs = 1_000L
                )
            )

            vector.steps.forEachIndexed { index, step ->
                transport.enqueueOutcome(mapOutcome(step.transportOutcome))
                reconciler.reconcileDue(step.nowEpochMs)
                val record = outbox.transaction(key)
                assertNotNull(record, "Vector ${vector.id} step $index missing record")
                assertEquals(
                    step.expectedStatus,
                    record.status.wireName,
                    "Vector ${vector.id} step $index status mismatch"
                )
                assertEquals(
                    step.expectedAttemptCount,
                    record.attemptCount,
                    "Vector ${vector.id} step $index attemptCount mismatch"
                )
                step.expectedNextRetryAtEpochMs?.let { expectedNext ->
                    assertEquals(expectedNext, record.nextRetryAtEpochMs, "Vector ${vector.id} step $index nextRetry mismatch")
                }
                step.expectedReceiptNumber?.let { expectedReceipt ->
                    assertEquals(expectedReceipt, record.receiptNumber, "Vector ${vector.id} step $index receipt mismatch")
                }
            }
        }
    }

    @Test
    fun reconcilerSkipsFutureRetriesUntilDue() = runTest {
        val outbox = IdempotentOutbox(InMemoryOutboxStore())
        val transport = FaultInjectingOutboxTransport()
        val reconciler = OutboxReconciler(
            outbox = outbox,
            transport = transport,
            policy = RetryPolicy(baseDelayMs = 5_000L, maxDelayMs = 30_000L, maxAttempts = 3)
        )

        outbox.enqueueAuthorizedTransaction(
            OutboxTransactionRecord(
                transactionId = "TX-DUE",
                idempotencyKey = "KEY-DUE",
                basketId = "B-DUE",
                totalPaidMinor = 499L,
                authCodes = listOf("AUTH-DUE"),
                createdAtEpochMs = 1_000L
            )
        )

        transport.enqueueOutcome(OutboxSubmissionResult.TransientFailure("503"))
        assertEquals(1, reconciler.reconcileDue(10_000L).rescheduledCount)

        val early = reconciler.reconcileDue(12_000L)
        assertEquals(1, early.skippedNotDueCount)
        assertEquals(0, early.reconciledCount)

        transport.enqueueOutcome(OutboxSubmissionResult.Accepted("RCPT-DUE"))
        assertEquals(1, reconciler.reconcileDue(15_000L).reconciledCount)
    }

    private fun mapOutcome(raw: ReconOutcomeInput): OutboxSubmissionResult = when (raw.type) {
        "accepted" -> OutboxSubmissionResult.Accepted(raw.receiptNumber ?: "RCPT-0")
        "alreadyReconciled" -> OutboxSubmissionResult.AlreadyReconciled(raw.receiptNumber ?: "RCPT-0")
        "transientFailure" -> OutboxSubmissionResult.TransientFailure(raw.reason ?: "transient")
        "permanentFailure" -> OutboxSubmissionResult.PermanentFailure(raw.reason ?: "permanent")
        else -> error("Unknown transport outcome ${raw.type}")
    }
}
