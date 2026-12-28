package io.kioskcheckoutkit.core.payment

import io.kioskcheckoutkit.core.statemachine.TenderKind
import io.kioskcheckoutkit.core.statemachine.TerminalFaultKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TerminalAuthorizationRequest(
    val attemptId: String,
    val idempotencyKey: String,
    val amountMinor: Long,
    val tenderKind: TenderKind = TenderKind.CARD
) {
    init {
        require(amountMinor >= 0L) { "amountMinor must be non-negative" }
    }
}

sealed interface TerminalAuthorizationResult {
    data class Approved(
        val attemptId: String,
        val approvedMinor: Long,
        val authCode: String
    ) : TerminalAuthorizationResult

    data class PartialApproval(
        val attemptId: String,
        val approvedMinor: Long,
        val authCode: String
    ) : TerminalAuthorizationResult

    data class Fault(
        val attemptId: String,
        val faultKind: TerminalFaultKind
    ) : TerminalAuthorizationResult
}

sealed interface VoidResult {
    data class Voided(val idempotencyKey: String, val alreadyVoided: Boolean) : VoidResult
    data class NotFound(val idempotencyKey: String) : VoidResult
    data class NotVoidable(val idempotencyKey: String) : VoidResult
}

/**
 * Vendor-agnostic payment terminal driver contract (no proprietary SDK types).
 */
interface PaymentTerminalDriver {
    suspend fun authorize(request: TerminalAuthorizationRequest): TerminalAuthorizationResult
    suspend fun voidAuthorization(idempotencyKey: String): VoidResult
}

sealed interface SimulatedTerminalOutcome {
    data class Approved(val authCode: String) : SimulatedTerminalOutcome
    data class PartialApproval(val approvedMinor: Long, val authCode: String) : SimulatedTerminalOutcome
    data class Fault(val faultKind: TerminalFaultKind) : SimulatedTerminalOutcome
}

/**
 * Fault-injecting payment terminal simulator supporting all kiosk edge cases out of the box.
 */
class FaultInjectingTerminalSimulator(
    defaultOutcome: SimulatedTerminalOutcome = SimulatedTerminalOutcome.Approved("SIM-OK"),
    private var simulatedLatencyMs: Long = 0L
) : PaymentTerminalDriver {
    private val mutex = Mutex()
    private var nextOutcome: SimulatedTerminalOutcome = defaultOutcome
    private val recordedByIdempotencyKey = mutableMapOf<String, TerminalAuthorizationResult>()
    private val voidedKeys = mutableSetOf<String>()

    suspend fun setNextOutcome(outcome: SimulatedTerminalOutcome) = mutex.withLock {
        nextOutcome = outcome
    }

    suspend fun setSimulatedLatencyMs(latencyMs: Long) = mutex.withLock {
        simulatedLatencyMs = maxOf(0L, latencyMs)
    }

    override suspend fun authorize(request: TerminalAuthorizationRequest): TerminalAuthorizationResult {
        mutex.withLock {
            recordedByIdempotencyKey[request.idempotencyKey]?.let { return it }
        }

        val latency = mutex.withLock { simulatedLatencyMs }
        if (latency > 0L) {
            delay(latency)
        }

        return mutex.withLock {
            recordedByIdempotencyKey[request.idempotencyKey]?.let { return it }

            val result = when (val outcome = nextOutcome) {
                is SimulatedTerminalOutcome.Approved -> TerminalAuthorizationResult.Approved(
                    attemptId = request.attemptId,
                    approvedMinor = request.amountMinor,
                    authCode = outcome.authCode
                )
                is SimulatedTerminalOutcome.PartialApproval -> TerminalAuthorizationResult.PartialApproval(
                    attemptId = request.attemptId,
                    approvedMinor = outcome.approvedMinor.coerceIn(0L, request.amountMinor),
                    authCode = outcome.authCode
                )
                is SimulatedTerminalOutcome.Fault -> TerminalAuthorizationResult.Fault(
                    attemptId = request.attemptId,
                    faultKind = outcome.faultKind
                )
            }

            recordedByIdempotencyKey[request.idempotencyKey] = result
            result
        }
    }

    override suspend fun voidAuthorization(idempotencyKey: String): VoidResult = mutex.withLock {
        val existing = recordedByIdempotencyKey[idempotencyKey]
            ?: return VoidResult.NotFound(idempotencyKey)
        val isVoidable = when (existing) {
            is TerminalAuthorizationResult.Approved,
            is TerminalAuthorizationResult.PartialApproval -> true
            is TerminalAuthorizationResult.Fault -> existing.faultKind.requiresVoidCheck
        }
        if (!isVoidable) {
            return VoidResult.NotVoidable(idempotencyKey)
        }
        val alreadyVoided = !voidedKeys.add(idempotencyKey)
        VoidResult.Voided(idempotencyKey = idempotencyKey, alreadyVoided = alreadyVoided)
    }
}
