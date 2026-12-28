package io.kioskcheckoutkit.core.statemachine

import io.kioskcheckoutkit.core.basket.BasketCalculator
import io.kioskcheckoutkit.core.basket.BasketLineItem
import io.kioskcheckoutkit.core.basket.BasketTotals
import io.kioskcheckoutkit.core.basket.TaxConfiguration
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

enum class KioskStateKind(val wireName: String) {
    IDLE("idle"),
    SCANNING("scanning"),
    INTERVENTION_REQUIRED("interventionRequired"),
    TENDERING("tendering"),
    TERMINAL_AUTHORIZING("terminalAuthorizing"),
    OUTBOX_RECONCILING("outboxReconciling"),
    COMPLETED("completed"),
    FAULT_RECOVERY("faultRecovery")
}

enum class InterventionReason(val wireName: String) {
    AGE_VERIFICATION("ageVerification"),
    WEIGHT_MISMATCH("weightMismatch"),
    VOID_APPROVAL("voidApproval")
}

@Serializable
enum class TenderKind {
    CARD,
    CASH
}

enum class TerminalFaultKind(val wireName: String, val requiresVoidCheck: Boolean) {
    TIMEOUT("timeout", requiresVoidCheck = true),
    CABLE_DISCONNECTED("cableDisconnected", requiresVoidCheck = false),
    BLE_DISCONNECTED("bleDisconnected", requiresVoidCheck = false),
    NETWORK_DROP_AFTER_AUTH("networkDropAfterAuth", requiresVoidCheck = true),
    DECLINED("declined", requiresVoidCheck = false);

    companion object {
        fun fromWireName(name: String): TerminalFaultKind =
            entries.firstOrNull { it.wireName == name } ?: TIMEOUT
    }
}

data class ScannedProduct(
    val sku: String,
    val name: String,
    val unitPriceMinor: Long,
    val taxable: Boolean = true,
    val ageRestricted: Boolean = false,
    val requiresWeightCheck: Boolean = false
)

data class ApprovedTender(
    val attemptId: String,
    val idempotencyKey: String,
    val tenderKind: TenderKind,
    val approvedMinor: Long,
    val authCode: String
)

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
        get() = tenders.sumOf { it.approvedMinor }

    val remainingMinor: Long?
        get() = when (kind) {
            KioskStateKind.TENDERING,
            KioskStateKind.TERMINAL_AUTHORIZING,
            KioskStateKind.OUTBOX_RECONCILING,
            KioskStateKind.FAULT_RECOVERY -> maxOf(0L, totals.grandTotalMinor - authorizedMinor)
            else -> null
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
        val totalPaidMinor: Long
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
        is KioskEvent.StartSession -> {
            if (state.kind != KioskStateKind.IDLE && state.kind != KioskStateKind.COMPLETED) {
                KioskTransition(state, listOf(KioskEffect.TransitionRejected("Session already active")))
            } else {
                val next = KioskState(
                    kind = KioskStateKind.SCANNING,
                    basketId = event.basketId
                )
                KioskTransition(next, listOf(KioskEffect.PersistOfflineBasket(event.basketId)))
            }
        }

        is KioskEvent.ScanItem -> {
            if (state.kind != KioskStateKind.SCANNING) {
                KioskTransition(state, listOf(KioskEffect.ScanIgnored(event.product.sku)))
            } else {
                val updatedItems = state.items + BasketLineItem(
                    sku = event.product.sku,
                    name = event.product.name,
                    unitPriceMinor = event.product.unitPriceMinor,
                    quantity = 1,
                    discountMinor = 0L,
                    taxable = event.product.taxable
                )
                val totals = BasketCalculator.calculate(updatedItems, taxConfig)
                val intervention = when {
                    event.product.ageRestricted -> InterventionReason.AGE_VERIFICATION
                    event.product.requiresWeightCheck -> InterventionReason.WEIGHT_MISMATCH
                    else -> null
                }
                val nextKind = if (intervention != null) {
                    KioskStateKind.INTERVENTION_REQUIRED
                } else {
                    KioskStateKind.SCANNING
                }
                val effects = buildList {
                    state.basketId?.let { add(KioskEffect.PersistOfflineBasket(it)) }
                    intervention?.let { add(KioskEffect.RequestAttendant(it)) }
                }
                val next = state.copy(
                    kind = nextKind,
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
                KioskTransition(next, effects)
            }
        }

        is KioskEvent.AttendantApprove -> {
            if (state.kind != KioskStateKind.INTERVENTION_REQUIRED) {
                KioskTransition(state, listOf(KioskEffect.TransitionRejected("No intervention pending")))
            } else {
                KioskTransition(
                    state = state.copy(
                        kind = KioskStateKind.SCANNING,
                        pendingIntervention = null
                    ),
                    effects = emptyList()
                )
            }
        }

        is KioskEvent.AttendantReject -> {
            if (state.kind != KioskStateKind.INTERVENTION_REQUIRED) {
                KioskTransition(state, listOf(KioskEffect.TransitionRejected("No intervention pending")))
            } else {
                val trimmed = if (state.items.isNotEmpty()) state.items.dropLast(1) else emptyList()
                val totals = BasketCalculator.calculate(trimmed, taxConfig)
                KioskTransition(
                    state = state.copy(
                        kind = KioskStateKind.SCANNING,
                        items = trimmed,
                        totals = totals,
                        pendingIntervention = null
                    ),
                    effects = emptyList()
                )
            }
        }

        is KioskEvent.ProceedToTender -> {
            if (state.kind != KioskStateKind.SCANNING || state.items.isEmpty()) {
                KioskTransition(
                    state,
                    listOf(KioskEffect.TransitionRejected("Cannot tender from ${state.kind.wireName}"))
                )
            } else {
                KioskTransition(
                    state = state.copy(
                        kind = KioskStateKind.TENDERING,
                        pendingIntervention = null
                    ),
                    effects = emptyList()
                )
            }
        }

        is KioskEvent.BeginPayment -> {
            if (state.kind == KioskStateKind.TERMINAL_AUTHORIZING) {
                KioskTransition(state, listOf(KioskEffect.DuplicateSubmissionBlocked(event.attemptId)))
            } else if (state.kind != KioskStateKind.TENDERING || event.amountMinor <= 0L) {
                KioskTransition(state, listOf(KioskEffect.TransitionRejected("Not in tendering state")))
            } else {
                val next = state.copy(
                    kind = KioskStateKind.TERMINAL_AUTHORIZING,
                    activeAttemptId = event.attemptId,
                    activeIdempotencyKey = event.idempotencyKey,
                    activeTenderKind = event.tenderKind,
                    activeRequestedMinor = event.amountMinor,
                    lastFault = null,
                    failedAttemptId = null
                )
                KioskTransition(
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
        }

        is KioskEvent.TerminalApproved -> {
            if (state.kind != KioskStateKind.TERMINAL_AUTHORIZING || state.activeAttemptId != event.attemptId) {
                KioskTransition(state, listOf(KioskEffect.StaleTerminalCallbackIgnored(event.attemptId)))
            } else {
                applyApproval(state, event.attemptId, event.approvedMinor, event.authCode)
            }
        }

        is KioskEvent.TerminalPartialApproval -> {
            if (state.kind != KioskStateKind.TERMINAL_AUTHORIZING || state.activeAttemptId != event.attemptId) {
                KioskTransition(state, listOf(KioskEffect.StaleTerminalCallbackIgnored(event.attemptId)))
            } else {
                applyApproval(state, event.attemptId, event.approvedMinor, event.authCode)
            }
        }

        is KioskEvent.TerminalFault -> {
            if (state.kind != KioskStateKind.TERMINAL_AUTHORIZING || state.activeAttemptId != event.attemptId) {
                KioskTransition(state, listOf(KioskEffect.StaleTerminalCallbackIgnored(event.attemptId)))
            } else {
                val key = state.activeIdempotencyKey ?: event.attemptId
                val next = state.copy(
                    kind = KioskStateKind.FAULT_RECOVERY,
                    activeAttemptId = null,
                    activeIdempotencyKey = key,
                    activeRequestedMinor = null,
                    lastFault = event.faultKind,
                    failedAttemptId = event.attemptId
                )
                val effects = if (event.faultKind.requiresVoidCheck) {
                    listOf(KioskEffect.RequestVoidRecovery(event.attemptId, key))
                } else {
                    emptyList()
                }
                KioskTransition(next, effects)
            }
        }

        is KioskEvent.RetryTender -> {
            if (state.kind != KioskStateKind.FAULT_RECOVERY) {
                KioskTransition(state, listOf(KioskEffect.TransitionRejected("Not in faultRecovery")))
            } else {
                KioskTransition(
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
        }

        is KioskEvent.VoidRecoveryCompleted -> {
            if (state.kind != KioskStateKind.FAULT_RECOVERY || state.failedAttemptId != event.attemptId) {
                KioskTransition(state, listOf(KioskEffect.StaleTerminalCallbackIgnored(event.attemptId)))
            } else {
                KioskTransition(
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
        }

        is KioskEvent.OutboxReconciled -> {
            if (state.kind != KioskStateKind.OUTBOX_RECONCILING) {
                KioskTransition(state, listOf(KioskEffect.TransitionRejected("Not in outboxReconciling")))
            } else {
                KioskTransition(
                    state = state.copy(
                        kind = KioskStateKind.COMPLETED,
                        activeAttemptId = null,
                        activeIdempotencyKey = null,
                        activeTenderKind = null,
                        activeRequestedMinor = null,
                        receiptNumber = event.receiptNumber
                    ),
                    effects = emptyList()
                )
            }
        }

        is KioskEvent.ResetToIdle -> {
            if (state.kind == KioskStateKind.TERMINAL_AUTHORIZING) {
                KioskTransition(
                    state,
                    listOf(KioskEffect.TransitionRejected("Cannot reset while terminal authorizing"))
                )
            } else {
                KioskTransition(KioskState.IDLE, emptyList())
            }
        }
    }

    private fun applyApproval(
        state: KioskState,
        attemptId: String,
        approvedMinor: Long,
        authCode: String
    ): KioskTransition {
        val tender = ApprovedTender(
            attemptId = attemptId,
            idempotencyKey = state.activeIdempotencyKey ?: attemptId,
            tenderKind = state.activeTenderKind ?: TenderKind.CARD,
            approvedMinor = maxOf(0L, approvedMinor),
            authCode = authCode
        )
        val updatedTenders = state.tenders + tender
        val totalAuthorized = updatedTenders.sumOf { it.approvedMinor }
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
                        totalPaidMinor = totalAuthorized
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
}

/**
 * Mutex-serialized checkout engine exposing immutable StateFlow snapshots and transition effects.
 */
class KioskCheckoutEngine(
    private val taxConfig: TaxConfiguration = TaxConfiguration(taxRateBasisPoints = 0),
    initialState: KioskState = KioskState.IDLE
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<KioskState> = _state.asStateFlow()

    private val _transitions = MutableSharedFlow<KioskTransition>(extraBufferCapacity = 64)
    val transitions: SharedFlow<KioskTransition> = _transitions.asSharedFlow()

    suspend fun send(event: KioskEvent): KioskTransition = mutex.withLock {
        val transition = KioskStateReducer.reduce(_state.value, event, taxConfig)
        _state.value = transition.state
        _transitions.tryEmit(transition)
        transition
    }
}
