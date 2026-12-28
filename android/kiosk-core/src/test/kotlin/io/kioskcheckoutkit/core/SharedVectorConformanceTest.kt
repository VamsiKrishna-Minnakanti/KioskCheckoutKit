package io.kioskcheckoutkit.core

import io.kioskcheckoutkit.core.basket.BasketCalculator
import io.kioskcheckoutkit.core.basket.BasketLineItem
import io.kioskcheckoutkit.core.basket.TaxConfiguration
import io.kioskcheckoutkit.core.basket.TaxRoundingMode
import io.kioskcheckoutkit.core.statemachine.KioskCheckoutEngine
import io.kioskcheckoutkit.core.statemachine.KioskEvent
import io.kioskcheckoutkit.core.statemachine.ScannedProduct
import io.kioskcheckoutkit.core.statemachine.TenderKind
import io.kioskcheckoutkit.core.statemachine.TerminalFaultKind
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val specJson = Json { ignoreUnknownKeys = true }

private fun locateSpecFile(name: String): File {
    val candidates = listOf(
        File("../../spec/$name"),
        File("../spec/$name"),
        File("spec/$name")
    )
    return candidates.firstOrNull { it.exists() }
        ?: error("Unable to locate spec/$name from ${File(".").absolutePath}")
}

@Serializable
private data class BasketSpecDocument(
    val schemaVersion: String,
    val vectors: List<BasketVector>
)

@Serializable
private data class BasketVector(
    val id: String,
    val taxRateBasisPoints: Int,
    val roundingMode: String,
    val cashRoundingIncrementMinor: Long,
    val items: List<BasketItemInput>,
    val expected: BasketExpected
)

@Serializable
private data class BasketItemInput(
    val sku: String,
    val unitPriceMinor: Long,
    val quantity: Int,
    val discountMinor: Long,
    val taxable: Boolean
)

@Serializable
private data class BasketExpected(
    val subtotalMinor: Long,
    val discountTotalMinor: Long,
    val taxableSubtotalMinor: Long,
    val taxTotalMinor: Long,
    val grandTotalMinor: Long,
    val cashTotalMinor: Long
)

@Serializable
private data class StateMachineSpecDocument(
    val schemaVersion: String,
    val vectors: List<StateMachineVector>
)

@Serializable
private data class StateMachineVector(
    val id: String,
    val description: String,
    val steps: List<StateMachineStep>
)

@Serializable
private data class StateMachineStep(
    val event: SpecEvent,
    val expectedState: String,
    val expectedRemainingMinor: Long? = null,
    val expectedEffect: String? = null
)

@Serializable
private data class SpecEvent(
    val type: String,
    val basketId: String? = null,
    val sku: String? = null,
    val name: String? = null,
    val unitPriceMinor: Long? = null,
    val taxable: Boolean? = null,
    val ageRestricted: Boolean? = null,
    val requiresWeightCheck: Boolean? = null,
    val attendantId: String? = null,
    val attemptId: String? = null,
    val idempotencyKey: String? = null,
    val amountMinor: Long? = null,
    val tenderKind: String? = null,
    val approvedMinor: Long? = null,
    val authCode: String? = null,
    val receiptNumber: String? = null,
    val faultKind: String? = null
)

class SharedVectorConformanceTest {

    @Test
    fun basketTaxVectorsMatchSharedSpec() {
        val doc = specJson.decodeFromString<BasketSpecDocument>(
            locateSpecFile("basket-tax-vectors.json").readText()
        )
        assertTrue(doc.vectors.isNotEmpty())

        for (vector in doc.vectors) {
            val mode = if (vector.roundingMode == "halfEven") TaxRoundingMode.HALF_EVEN else TaxRoundingMode.HALF_UP
            val config = TaxConfiguration(
                taxRateBasisPoints = vector.taxRateBasisPoints,
                roundingMode = mode,
                cashRoundingIncrementMinor = vector.cashRoundingIncrementMinor
            )
            val items = vector.items.map {
                BasketLineItem(
                    sku = it.sku,
                    name = it.sku,
                    unitPriceMinor = it.unitPriceMinor,
                    quantity = it.quantity,
                    discountMinor = it.discountMinor,
                    taxable = it.taxable
                )
            }
            val totals = BasketCalculator.calculate(items, config)
            assertEquals(vector.expected.subtotalMinor, totals.subtotalMinor, "${vector.id} subtotal")
            assertEquals(vector.expected.discountTotalMinor, totals.discountTotalMinor, "${vector.id} discount")
            assertEquals(vector.expected.taxableSubtotalMinor, totals.taxableSubtotalMinor, "${vector.id} taxableSubtotal")
            assertEquals(vector.expected.taxTotalMinor, totals.taxTotalMinor, "${vector.id} tax")
            assertEquals(vector.expected.grandTotalMinor, totals.grandTotalMinor, "${vector.id} grandTotal")
            assertEquals(vector.expected.cashTotalMinor, totals.cashTotalMinor, "${vector.id} cashTotal")
        }
    }

    @Test
    fun stateMachineVectorsMatchSharedSpec() = runTest {
        val doc = specJson.decodeFromString<StateMachineSpecDocument>(
            locateSpecFile("state-machine-vectors.json").readText()
        )
        assertTrue(doc.vectors.isNotEmpty())

        for (vector in doc.vectors) {
            val engine = KioskCheckoutEngine(taxConfig = TaxConfiguration(taxRateBasisPoints = 0))
            vector.steps.forEachIndexed { index, step ->
                val transition = engine.send(mapEvent(step.event))
                assertEquals(
                    step.expectedState,
                    transition.state.kind.wireName,
                    "Vector ${vector.id} step $index state mismatch"
                )
                step.expectedRemainingMinor?.let { expectedRemaining ->
                    assertEquals(
                        expectedRemaining,
                        transition.state.remainingMinor,
                        "Vector ${vector.id} step $index remaining mismatch"
                    )
                }
                step.expectedEffect?.let { expectedEffect ->
                    val effectTags = transition.effects.map { it.kindTag }
                    assertTrue(
                        effectTags.contains(expectedEffect),
                        "Vector ${vector.id} step $index expected effect $expectedEffect, got $effectTags"
                    )
                }
            }
        }
    }

    private fun mapEvent(raw: SpecEvent): KioskEvent = when (raw.type) {
        "startSession" -> KioskEvent.StartSession(basketId = raw.basketId ?: "B-0")
        "scanItem" -> KioskEvent.ScanItem(
            ScannedProduct(
                sku = raw.sku.orEmpty(),
                name = raw.name.orEmpty(),
                unitPriceMinor = raw.unitPriceMinor ?: 0L,
                taxable = raw.taxable ?: false,
                ageRestricted = raw.ageRestricted ?: false,
                requiresWeightCheck = raw.requiresWeightCheck ?: false
            )
        )
        "proceedToTender" -> KioskEvent.ProceedToTender
        "attendantApprove" -> KioskEvent.AttendantApprove(attendantId = raw.attendantId ?: "ATTEND-1")
        "beginPayment" -> KioskEvent.BeginPayment(
            attemptId = raw.attemptId.orEmpty(),
            idempotencyKey = raw.idempotencyKey.orEmpty(),
            amountMinor = raw.amountMinor ?: 0L,
            tenderKind = if (raw.tenderKind == "cash") TenderKind.CASH else TenderKind.CARD
        )
        "terminalApproved" -> KioskEvent.TerminalApproved(
            attemptId = raw.attemptId.orEmpty(),
            approvedMinor = raw.approvedMinor ?: 0L,
            authCode = raw.authCode.orEmpty()
        )
        "terminalPartialApproval" -> KioskEvent.TerminalPartialApproval(
            attemptId = raw.attemptId.orEmpty(),
            approvedMinor = raw.approvedMinor ?: 0L,
            authCode = raw.authCode.orEmpty()
        )
        "terminalFault" -> KioskEvent.TerminalFault(
            attemptId = raw.attemptId.orEmpty(),
            faultKind = TerminalFaultKind.fromWireName(raw.faultKind ?: "timeout")
        )
        "retryTender" -> KioskEvent.RetryTender
        "voidRecoveryCompleted" -> KioskEvent.VoidRecoveryCompleted(attemptId = raw.attemptId.orEmpty())
        "outboxReconciled" -> KioskEvent.OutboxReconciled(receiptNumber = raw.receiptNumber.orEmpty())
        else -> error("Unknown spec event type: ${raw.type}")
    }
}
