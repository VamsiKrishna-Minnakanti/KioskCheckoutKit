package io.kioskcheckoutkit.core.statemachine

import io.kioskcheckoutkit.core.basket.BasketCalculator
import io.kioskcheckoutkit.core.basket.BasketLineItem
import io.kioskcheckoutkit.core.basket.BasketTotals
import io.kioskcheckoutkit.core.basket.TaxConfiguration
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class KioskStateKind(val wireName: String) {
    @SerialName("idle") IDLE("idle"),
    @SerialName("scanning") SCANNING("scanning"),
    @SerialName("interventionRequired") INTERVENTION_REQUIRED("interventionRequired"),
    @SerialName("tendering") TENDERING("tendering"),
    @SerialName("terminalAuthorizing") TERMINAL_AUTHORIZING("terminalAuthorizing"),
    @SerialName("outboxReconciling") OUTBOX_RECONCILING("outboxReconciling"),
    @SerialName("completed") COMPLETED("completed"),
    @SerialName("faultRecovery") FAULT_RECOVERY("faultRecovery")
}

@Serializable
enum class InterventionReason(val wireName: String) {
    @SerialName("ageVerification") AGE_VERIFICATION("ageVerification"),
    @SerialName("weightMismatch") WEIGHT_MISMATCH("weightMismatch"),
    @SerialName("voidApproval") VOID_APPROVAL("voidApproval")
}

@Serializable
enum class TenderKind {
    @SerialName("card") CARD,
    @SerialName("cash") CASH
}

@Serializable
enum class TerminalFaultKind(val wireName: String, val requiresVoidCheck: Boolean) {
    @SerialName("timeout") TIMEOUT("timeout", requiresVoidCheck = true),
    @SerialName("cableDisconnected") CABLE_DISCONNECTED("cableDisconnected", requiresVoidCheck = false),
    @SerialName("bleDisconnected") BLE_DISCONNECTED("bleDisconnected", requiresVoidCheck = false),
    @SerialName("networkDropAfterAuth") NETWORK_DROP_AFTER_AUTH("networkDropAfterAuth", requiresVoidCheck = true),
    @SerialName("declined") DECLINED("declined", requiresVoidCheck = false);

    companion object {
        fun fromWireName(name: String): TerminalFaultKind =
            entries.firstOrNull { it.wireName == name } ?: TIMEOUT
    }
}

@Serializable
data class ScannedProduct(
    val sku: String,
    val name: String,
    val unitPriceMinor: Long,
    val taxable: Boolean = true,
    val ageRestricted: Boolean = false,
    val requiresWeightCheck: Boolean = false
) {
    init {
        require(unitPriceMinor >= 0L) { "unitPriceMinor must be non-negative" }
    }
}

@Serializable
data class ApprovedTender(
    val attemptId: String,
    val idempotencyKey: String,
    val tenderKind: TenderKind,
    val approvedMinor: Long,
    val authCode: String
) {
    init {
        require(approvedMinor >= 0L) { "approvedMinor must be non-negative" }
    }
}

@Serializable
data class KioskState(
    val kind: KioskStateKind = KioskStateKind.IDLE,
    val basketId: String? = null,
    val items: List<BasketLineItem> = emptyList(),
    val totals: BasketTotals = BasketTotals.ZERO,
    val pendingIntervention: InterventionReason? = null,
    val tenders: List<ApprovedTender> = emptyList(),
    val activeAttemptId: String? = null,
    val activeIdempotencyKey: String? = null,
    val activeTenderKind: TenderKind? = null,
    val activeRequestedMinor: Long? = null,
    val lastFault: TerminalFaultKind? = null,
    val failedAttemptId: String? = null,
    val receiptNumber: String? = null
) {
    val authorizedMinor: Long
        get() = tenders.fold(0L) { acc, tender ->
            try {
                Math.addExact(acc, tender.approvedMinor)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
        }

    val remainingMinor: Long?
        get() = when (kind) {
            KioskStateKind.TENDERING,
            KioskStateKind.TERMINAL_AUTHORIZING,
            KioskStateKind.OUTBOX_RECONCILING,
            KioskStateKind.FAULT_RECOVERY -> maxOf(0L, totals.grandTotalMinor - authorizedMinor)
            KioskStateKind.IDLE,
            KioskStateKind.SCANNING,
            KioskStateKind.INTERVENTION_REQUIRED,
            KioskStateKind.COMPLETED -> null
        }

    companion object {
        val IDLE = KioskState()
    }
}

sealed interface KioskEvent {
    data class StartSession(val basketId: String) : KioskEvent
    data class ScanItem(val product: ScannedProduct) : KioskEvent
    data object ProceedToTender : KioskEvent
    data class AttendantApprove(val attendantId: String) : KioskEvent
    data object AttendantReject : KioskEvent
    data class BeginPayment(
        val attemptId: String,
        val idempotencyKey: String,
        val amountMinor: Long,
        val tenderKind: TenderKind = TenderKind.CARD
    ) : KioskEvent
    data class TerminalApproved(
        val attemptId: String,
        val approvedMinor: Long,
        val authCode: String
    ) : KioskEvent
    data class TerminalPartialApproval(
        val attemptId: String,
        val approvedMinor: Long,
        val authCode: String
    ) : KioskEvent
    data class TerminalFault(
        val attemptId: String,
        val faultKind: TerminalFaultKind
    ) : KioskEvent
    data object RetryTender : KioskEvent
    data class VoidRecoveryCompleted(val attemptId: String) : KioskEvent
    data class OutboxReconciled(val receiptNumber: String) : KioskEvent
    data object ResetToIdle : KioskEvent
}

sealed interface KioskEffect {
    val kindTag: String

    data class PersistOfflineBasket(val basketId: String) : KioskEffect {
        override val kindTag: String = "persistOfflineBasket"
    }
    data class RequestAttendant(val reason: InterventionReason) : KioskEffect {
        override val kindTag: String = "requestAttendant"
    }
    data class DispatchTerminalAuthorization(
        val attemptId: String,
        val idempotencyKey: String,
        val amountMinor: Long
    ) : KioskEffect {
        override val kindTag: String = "dispatchTerminalAuthorization"
    }
    data class EnqueueOutboxTransaction(
        val basketId: String,
        val idempotencyKey: String,
        val totalPaidMinor: Long,
        val authCodes: List<String>
    ) : KioskEffect {
        override val kindTag: String = "enqueueOutboxTransaction"
    }
    data class RequestVoidRecovery(
        val attemptId: String,
        val idempotencyKey: String
    ) : KioskEffect {
        override val kindTag: String = "requestVoidRecovery"
    }
    data class ScanIgnored(val sku: String) : KioskEffect {
        override val kindTag: String = "scanIgnored"
    }
    data class DuplicateSubmissionBlocked(val attemptId: String) : KioskEffect {
        override val kindTag: String = "duplicateSubmissionBlocked"
    }
    data class StaleTerminalCallbackIgnored(val attemptId: String) : KioskEffect {
        override val kindTag: String = "staleTerminalCallbackIgnored"
    }
    data class TransitionRejected(val reason: String) : KioskEffect {
        override val kindTag: String = "transitionRejected"
    }
}

data class KioskTransition(
    val sequence: Long = 0L,
    val state: KioskState,
    val effects: List<KioskEffect>
)

/**
 * Pure, deterministic state-machine reducer with 1:1 parity with Swift's KioskStateReducer.
 */
object KioskStateReducer {
    fun reduce(
        state: KioskState,
        event: KioskEvent,
        taxConfig: TaxConfiguration
    ): KioskTransition = when (event) {
        is KioskEvent.StartSession -> reduceStartSession(state, event.basketId)
        is KioskEvent.ScanItem -> reduceScanItem(state, event.product, taxConfig)
        is KioskEvent.AttendantApprove -> reduceAttendantApprove(state)
        is KioskEvent.AttendantReject -> reduceAttendantReject(state, taxConfig)
        is KioskEvent.ProceedToTender -> reduceProceedToTender(state)
        is KioskEvent.BeginPayment -> reduceBeginPayment(state, event)
        is KioskEvent.TerminalApproved -> reduceTerminalApproval(state, event.attemptId, event.approvedMinor, event.authCode)
        is KioskEvent.TerminalPartialApproval -> reduceTerminalApproval(state, event.attemptId, event.approvedMinor, event.authCode)
        is KioskEvent.TerminalFault -> reduceTerminalFault(state, event.attemptId, event.faultKind)
        is KioskEvent.RetryTender -> reduceRetryTender(state)
        is KioskEvent.VoidRecoveryCompleted -> reduceVoidRecoveryCompleted(state, event.attemptId)
        is KioskEvent.OutboxReconciled -> reduceOutboxReconciled(state, event.receiptNumber)
        is KioskEvent.ResetToIdle -> reduceResetToIdle(state)
    }

    private fun reduceStartSession(state: KioskState, basketId: String): KioskTransition {
        val trimmedId = basketId.trim()
        if (trimmedId.isEmpty()) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("Blank basketId")))
        }
        if (state.kind != KioskStateKind.IDLE && state.kind != KioskStateKind.COMPLETED) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("Session already active")))
        }
        val next = KioskState(kind = KioskStateKind.SCANNING, basketId = trimmedId)
        return KioskTransition(state = next, effects = listOf(KioskEffect.PersistOfflineBasket(trimmedId)))
    }

    private fun reduceScanItem(
        state: KioskState,
        product: ScannedProduct,
        taxConfig: TaxConfiguration
    ): KioskTransition {
        if (state.kind != KioskStateKind.SCANNING) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.ScanIgnored(product.sku)))
        }
        val updatedItems = state.items + BasketLineItem(
            sku = product.sku,
            name = product.name,
            unitPriceMinor = product.unitPriceMinor,
            quantity = 1,
            discountMinor = 0L,
            taxable = product.taxable
        )
        val totals = BasketCalculator.calculate(updatedItems, taxConfig)
        val intervention = when {
            product.ageRestricted -> InterventionReason.AGE_VERIFICATION
            product.requiresWeightCheck -> InterventionReason.WEIGHT_MISMATCH
            else -> null
        }
        val effects = buildList {
            state.basketId?.let { add(KioskEffect.PersistOfflineBasket(it)) }
            intervention?.let { add(KioskEffect.RequestAttendant(it)) }
        }
        val next = state.copy(
            kind = if (intervention != null) KioskStateKind.INTERVENTION_REQUIRED else KioskStateKind.SCANNING,
            items = updatedItems,
            totals = totals,
            pendingIntervention = intervention,
            activeAttemptId = null,
            activeIdempotencyKey = null,
            activeTenderKind = null,
            activeRequestedMinor = null,
            lastFault = null,
            failedAttemptId = null,
            receiptNumber = null
        )
        return KioskTransition(state = next, effects = effects)
    }

    private fun reduceAttendantApprove(state: KioskState): KioskTransition {
        if (state.kind != KioskStateKind.INTERVENTION_REQUIRED) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("No intervention pending")))
        }
        return KioskTransition(
            state = state.copy(kind = KioskStateKind.SCANNING, pendingIntervention = null),
            effects = emptyList()
        )
    }

    private fun reduceAttendantReject(state: KioskState, taxConfig: TaxConfiguration): KioskTransition {
        if (state.kind != KioskStateKind.INTERVENTION_REQUIRED) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("No intervention pending")))
        }
        val trimmed = if (state.items.isNotEmpty()) state.items.dropLast(1) else emptyList()
        val totals = BasketCalculator.calculate(trimmed, taxConfig)
        return KioskTransition(
            state = state.copy(
                kind = KioskStateKind.SCANNING,
                items = trimmed,
                totals = totals,
                pendingIntervention = null
            ),
            effects = emptyList()
        )
    }

    private fun reduceProceedToTender(state: KioskState): KioskTransition {
        if (state.kind != KioskStateKind.SCANNING || state.items.isEmpty()) {
            return KioskTransition(
                state = state,
                effects = listOf(KioskEffect.TransitionRejected("Cannot tender from ${state.kind.wireName}"))
            )
        }
        return KioskTransition(
            state = state.copy(kind = KioskStateKind.TENDERING, pendingIntervention = null),
            effects = emptyList()
        )
    }

    private fun reduceBeginPayment(state: KioskState, event: KioskEvent.BeginPayment): KioskTransition {
        if (state.kind == KioskStateKind.TERMINAL_AUTHORIZING) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.DuplicateSubmissionBlocked(event.attemptId)))
        }
        val remaining = state.remainingMinor
        if (state.kind != KioskStateKind.TENDERING ||
            remaining == null ||
            event.amountMinor <= 0L ||
            event.amountMinor > remaining ||
            event.attemptId.isBlank() ||
            event.idempotencyKey.isBlank()
        ) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("Invalid tender request")))
        }
        if (state.tenders.any { it.attemptId == event.attemptId || it.idempotencyKey == event.idempotencyKey }) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.DuplicateSubmissionBlocked(event.attemptId)))
        }
        val next = state.copy(
            kind = KioskStateKind.TERMINAL_AUTHORIZING,
            activeAttemptId = event.attemptId,
            activeIdempotencyKey = event.idempotencyKey,
            activeTenderKind = event.tenderKind,
            activeRequestedMinor = event.amountMinor,
            lastFault = null,
            failedAttemptId = null
        )
        return KioskTransition(
            state = next,
            effects = listOf(
                KioskEffect.DispatchTerminalAuthorization(
                    attemptId = event.attemptId,
                    idempotencyKey = event.idempotencyKey,
                    amountMinor = event.amountMinor
                )
            )
        )
    }

    private fun reduceTerminalApproval(
        state: KioskState,
        attemptId: String,
        approvedMinor: Long,
        authCode: String
    ): KioskTransition {
        if (state.kind != KioskStateKind.TERMINAL_AUTHORIZING || state.activeAttemptId != attemptId) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.StaleTerminalCallbackIgnored(attemptId)))
        }
        if (approvedMinor <= 0L || authCode.isBlank()) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("Invalid approval payload")))
        }
        val tender = ApprovedTender(
            attemptId = attemptId,
            idempotencyKey = state.activeIdempotencyKey ?: attemptId,
            tenderKind = state.activeTenderKind ?: TenderKind.CARD,
            approvedMinor = approvedMinor,
            authCode = authCode
        )
        val updatedTenders = state.tenders + tender
        val totalAuthorized = updatedTenders.fold(0L) { acc, item ->
            try {
                Math.addExact(acc, item.approvedMinor)
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
        }
        val remaining = maxOf(0L, state.totals.grandTotalMinor - totalAuthorized)

        return if (remaining == 0L) {
            val key = state.activeIdempotencyKey ?: attemptId
            val next = state.copy(
                kind = KioskStateKind.OUTBOX_RECONCILING,
                tenders = updatedTenders,
                activeAttemptId = null,
                activeIdempotencyKey = key,
                activeTenderKind = null,
                activeRequestedMinor = null,
                lastFault = null,
                failedAttemptId = null
            )
            KioskTransition(
                state = next,
                effects = listOf(
                    KioskEffect.EnqueueOutboxTransaction(
                        basketId = state.basketId.orEmpty(),
                        idempotencyKey = key,
                        totalPaidMinor = totalAuthorized,
                        authCodes = updatedTenders.map { it.authCode }
                    )
                )
            )
        } else {
            val next = state.copy(
                kind = KioskStateKind.TENDERING,
                tenders = updatedTenders,
                activeAttemptId = null,
                activeIdempotencyKey = null,
                activeTenderKind = null,
                activeRequestedMinor = null,
                lastFault = null,
                failedAttemptId = null
            )
            KioskTransition(state = next, effects = emptyList())
        }
    }

    private fun reduceTerminalFault(
        state: KioskState,
        attemptId: String,
        faultKind: TerminalFaultKind
    ): KioskTransition {
        if (state.kind != KioskStateKind.TERMINAL_AUTHORIZING || state.activeAttemptId != attemptId) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.StaleTerminalCallbackIgnored(attemptId)))
        }
        val key = state.activeIdempotencyKey ?: attemptId
        val next = state.copy(
            kind = KioskStateKind.FAULT_RECOVERY,
            activeAttemptId = null,
            activeIdempotencyKey = key,
            activeRequestedMinor = null,
            lastFault = faultKind,
            failedAttemptId = attemptId
        )
        val effects = if (faultKind.requiresVoidCheck) {
            listOf(KioskEffect.RequestVoidRecovery(attemptId, key))
        } else {
            emptyList()
        }
        return KioskTransition(state = next, effects = effects)
    }

    private fun reduceRetryTender(state: KioskState): KioskTransition {
        if (state.kind != KioskStateKind.FAULT_RECOVERY) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("Not in faultRecovery")))
        }
        return KioskTransition(
            state = state.copy(
                kind = KioskStateKind.TENDERING,
                activeAttemptId = null,
                activeIdempotencyKey = null,
                activeTenderKind = null,
                activeRequestedMinor = null,
                lastFault = null,
                failedAttemptId = null
            ),
            effects = emptyList()
        )
    }

    private fun reduceVoidRecoveryCompleted(state: KioskState, attemptId: String): KioskTransition {
        if (state.kind != KioskStateKind.FAULT_RECOVERY || state.failedAttemptId != attemptId) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.StaleTerminalCallbackIgnored(attemptId)))
        }
        return KioskTransition(
            state = state.copy(
                kind = KioskStateKind.TENDERING,
                activeAttemptId = null,
                activeIdempotencyKey = null,
                activeTenderKind = null,
                activeRequestedMinor = null,
                lastFault = null,
                failedAttemptId = null
            ),
            effects = emptyList()
        )
    }

    private fun reduceOutboxReconciled(state: KioskState, receiptNumber: String): KioskTransition {
        val trimmedReceipt = receiptNumber.trim()
        if (state.kind != KioskStateKind.OUTBOX_RECONCILING || trimmedReceipt.isEmpty()) {
            return KioskTransition(state = state, effects = listOf(KioskEffect.TransitionRejected("Cannot reconcile outbox")))
        }
        return KioskTransition(
            state = state.copy(
                kind = KioskStateKind.COMPLETED,
                activeAttemptId = null,
                activeIdempotencyKey = null,
                activeTenderKind = null,
                activeRequestedMinor = null,
                receiptNumber = trimmedReceipt
            ),
            effects = emptyList()
        )
    }

    private fun reduceResetToIdle(state: KioskState): KioskTransition {
        if (state.kind == KioskStateKind.TERMINAL_AUTHORIZING || state.kind == KioskStateKind.OUTBOX_RECONCILING) {
            return KioskTransition(
                state = state,
                effects = listOf(KioskEffect.TransitionRejected("Cannot reset during ${state.kind.wireName}"))
            )
        }
        if (state.kind != KioskStateKind.COMPLETED && state.tenders.isNotEmpty()) {
            return KioskTransition(
                state = state,
                effects = listOf(KioskEffect.TransitionRejected("Cannot reset with unvoided tenders"))
            )
        }
        if (state.lastFault?.requiresVoidCheck == true) {
            return KioskTransition(
                state = state,
                effects = listOf(KioskEffect.TransitionRejected("Void recovery required before reset"))
            )
        }
        return KioskTransition(state = KioskState.IDLE, effects = emptyList())
    }
}

/**
 * Mutex-serialized checkout engine exposing immutable StateFlow snapshots and transition effects.
 * Note: The [KioskTransition] returned directly by [send] is the authoritative effect contract;
 * [transitions] provides a bounded observation stream for telemetry and UI side effects.
 */
class KioskCheckoutEngine(
    private val taxConfig: TaxConfiguration = TaxConfiguration(taxRateBasisPoints = 0),
    initialState: KioskState = KioskState.IDLE
) {
    private val mutex = Mutex()
    private var sequenceNumber = 0L
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<KioskState> = _state.asStateFlow()

    private val _transitions = MutableSharedFlow<KioskTransition>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val transitions: SharedFlow<KioskTransition> = _transitions.asSharedFlow()

    suspend fun send(event: KioskEvent): KioskTransition = mutex.withLock {
        val reduced = KioskStateReducer.reduce(_state.value, event, taxConfig)
        sequenceNumber += 1L
        val transition = reduced.copy(sequence = sequenceNumber)
        _state.value = transition.state
        _transitions.tryEmit(transition)
        transition
    }
}
