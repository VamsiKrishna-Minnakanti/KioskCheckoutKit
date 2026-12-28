package io.kioskcheckoutkit.core

import io.kioskcheckoutkit.core.basket.BasketLineItem
import io.kioskcheckoutkit.core.outbox.FileOutboxStore
import io.kioskcheckoutkit.core.outbox.IdempotentOutbox
import io.kioskcheckoutkit.core.outbox.OfflineBasketDraft
import io.kioskcheckoutkit.core.outbox.OutboxStatus
import io.kioskcheckoutkit.core.outbox.OutboxTransactionRecord
import io.kioskcheckoutkit.core.payment.FaultInjectingTerminalSimulator
import io.kioskcheckoutkit.core.payment.SimulatedTerminalOutcome
import io.kioskcheckoutkit.core.payment.TerminalAuthorizationRequest
import io.kioskcheckoutkit.core.payment.TerminalAuthorizationResult
import io.kioskcheckoutkit.core.payment.VoidResult
import io.kioskcheckoutkit.core.scanner.HidWedgeStreamParser
import io.kioskcheckoutkit.core.scanner.ScanBurstDebouncer
import io.kioskcheckoutkit.core.statemachine.TerminalFaultKind
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class ScannerAndPaymentSimulatorTest {

    @Test
    fun hidWedgeParserAndDuplicateCooldownSuppressRapidBursts() {
        val parser = HidWedgeStreamParser()
        val debouncer = ScanBurstDebouncer(cooldownMs = 750L)
        var nowMs = 1_000L

        assertTrue(parser.feed("01234").isEmpty())
        val parsed = parser.feed("567890\r\n01234567890\n")
        assertEquals(listOf("01234567890", "01234567890"), parsed)

        assertTrue(debouncer.shouldAccept(parsed[0], nowMs))
        nowMs += 200L
        assertFalse(debouncer.shouldAccept(parsed[1], nowMs))
        assertTrue(debouncer.shouldAccept("999888777", nowMs))

        nowMs += 600L
        assertTrue(debouncer.shouldAccept(parsed[0], nowMs))
    }

    @Test
    fun faultInjectingSimulatorSupportsAllFaultModesAndIdempotentVoid() = runTest {
        val simulator = FaultInjectingTerminalSimulator()

        simulator.setNextOutcome(SimulatedTerminalOutcome.Approved("AUTH-OK"))
        val ok = simulator.authorize(TerminalAuthorizationRequest("A1", "K1", 500L))
        assertEquals(TerminalAuthorizationResult.Approved("A1", 500L, "AUTH-OK"), ok)

        simulator.setNextOutcome(SimulatedTerminalOutcome.PartialApproval(300L, "PART-1"))
        val partial = simulator.authorize(TerminalAuthorizationRequest("A2", "K2", 500L))
        assertEquals(TerminalAuthorizationResult.PartialApproval("A2", 300L, "PART-1"), partial)

        simulator.setNextOutcome(SimulatedTerminalOutcome.Fault(TerminalFaultKind.TIMEOUT))
        val timeout = simulator.authorize(TerminalAuthorizationRequest("A3", "K3", 500L))
        assertEquals(TerminalAuthorizationResult.Fault("A3", TerminalFaultKind.TIMEOUT), timeout)

        simulator.setNextOutcome(SimulatedTerminalOutcome.Fault(TerminalFaultKind.BLE_DISCONNECTED))
        val ble = simulator.authorize(TerminalAuthorizationRequest("A4", "K4", 500L))
        assertEquals(TerminalAuthorizationResult.Fault("A4", TerminalFaultKind.BLE_DISCONNECTED), ble)

        simulator.setNextOutcome(SimulatedTerminalOutcome.Fault(TerminalFaultKind.NETWORK_DROP_AFTER_AUTH))
        val drop = simulator.authorize(TerminalAuthorizationRequest("A5", "K5", 750L))
        assertEquals(TerminalAuthorizationResult.Fault("A5", TerminalFaultKind.NETWORK_DROP_AFTER_AUTH), drop)

        assertEquals(VoidResult.Voided("K5", alreadyVoided = false), simulator.voidAuthorization("K5"))
        assertEquals(VoidResult.Voided("K5", alreadyVoided = true), simulator.voidAuthorization("K5"))
    }

    @Test
    fun idempotentOutboxSeparatesOfflineBasketAndPersistsAuthorizedTransactions() = runTest {
        val tempDir = Files.createTempDirectory("kiosk-outbox-kt")
        val file = tempDir.resolve("outbox.json").toFile()
        try {
            val outbox = IdempotentOutbox(FileOutboxStore(file))
            val draft = OfflineBasketDraft(
                basketId = "B-OFFLINE-1",
                items = listOf(BasketLineItem("SKU-1", "Apple", 150L, quantity = 2, discountMinor = 0L, taxable = false)),
                updatedAtEpochMs = 1_700_000_000_000L
            )
            outbox.saveOfflineBasket(draft)
            assertEquals(draft, outbox.loadOfflineBasket("B-OFFLINE-1"))

            val record = OutboxTransactionRecord(
                transactionId = "TX-1",
                idempotencyKey = "IDEMP-1",
                basketId = "B-OFFLINE-1",
                totalPaidMinor = 300L,
                authCodes = listOf("AUTH-1"),
                status = OutboxStatus.PENDING_RECONCILIATION,
                createdAtEpochMs = 1_700_000_001_000L
            )
            assertTrue(outbox.enqueueAuthorizedTransaction(record))
            assertFalse(outbox.enqueueAuthorizedTransaction(record))

            val reloaded = IdempotentOutbox(FileOutboxStore(file))
            assertEquals(1, reloaded.pendingTransactions().size)
            reloaded.markReconciled("IDEMP-1", "RCPT-1")
            assertTrue(reloaded.pendingTransactions().isEmpty())
        } finally {
            file.delete()
            tempDir.toFile().delete()
        }
    }
}
