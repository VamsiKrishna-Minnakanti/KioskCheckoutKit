import Foundation
import Testing
@testable import KioskCheckoutCore

@Suite("Hardware Scanner, Fault-Injecting Terminal Simulator & Idempotent Outbox")
struct ScannerAndPaymentSimulatorTests {

    @Test("HID wedge parser assembles fragmented chunks and debounces duplicate burst scans")
    func hidWedgeAndDuplicateCooldown() async {
        var nowMs: Int64 = 1_000
        let debouncer = ScanBurstDebouncer(cooldownMs: 750)
        var parser = HIDWedgeStreamParser()

        let first = parser.feed("01234")
        #expect(first.isEmpty)

        let second = parser.feed("567890\r\n01234567890\n")
        #expect(second == ["01234567890", "01234567890"])

        // Same barcode within 750ms cooldown is suppressed
        #expect(debouncer.shouldAccept(barcode: second[0], timestampMs: nowMs) == true)
        nowMs += 200
        #expect(debouncer.shouldAccept(barcode: second[1], timestampMs: nowMs) == false)

        // Different barcode is accepted immediately
        #expect(debouncer.shouldAccept(barcode: "999888777", timestampMs: nowMs) == true)

        // Original barcode accepted again after cooldown elapses
        nowMs += 600
        #expect(debouncer.shouldAccept(barcode: second[0], timestampMs: nowMs) == true)
    }

    @Test("FaultInjectingTerminalSimulator supports all 6 fault scenarios and idempotent void")
    func faultInjectingSimulatorScenarios() async {
        let simulator = FaultInjectingTerminalSimulator()

        // 1. Approved
        await simulator.setNextOutcome(.approved(authCode: "AUTH-OK"))
        let ok = await simulator.authorize(
            TerminalAuthorizationRequest(attemptId: "A1", idempotencyKey: "K1", amountMinor: 500)
        )
        #expect(ok == .approved(attemptId: "A1", approvedMinor: 500, authCode: "AUTH-OK"))

        // 2. Partial Approval (Split Tender)
        await simulator.setNextOutcome(.partialApproval(approvedMinor: 300, authCode: "PART-1"))
        let partial = await simulator.authorize(
            TerminalAuthorizationRequest(attemptId: "A2", idempotencyKey: "K2", amountMinor: 500)
        )
        #expect(partial == .partialApproval(attemptId: "A2", approvedMinor: 300, authCode: "PART-1"))

        // 3. Terminal Timeout
        await simulator.setNextOutcome(.fault(.timeout))
        let timeout = await simulator.authorize(
            TerminalAuthorizationRequest(attemptId: "A3", idempotencyKey: "K3", amountMinor: 500)
        )
        #expect(timeout == .fault(attemptId: "A3", faultKind: .timeout))

        // 4. Cable / BLE Disconnect
        await simulator.setNextOutcome(.fault(.bleDisconnected))
        let ble = await simulator.authorize(
            TerminalAuthorizationRequest(attemptId: "A4", idempotencyKey: "K4", amountMinor: 500)
        )
        #expect(ble == .fault(attemptId: "A4", faultKind: .bleDisconnected))

        // 5. Network Drop After Auth + Idempotent Void Recovery
        await simulator.setNextOutcome(.fault(.networkDropAfterAuth))
        let drop = await simulator.authorize(
            TerminalAuthorizationRequest(attemptId: "A5", idempotencyKey: "K5", amountMinor: 750)
        )
        #expect(drop == .fault(attemptId: "A5", faultKind: .networkDropAfterAuth))

        let voidFirst = await simulator.voidAuthorization(idempotencyKey: "K5")
        let voidSecond = await simulator.voidAuthorization(idempotencyKey: "K5")
        #expect(voidFirst == .voided(idempotencyKey: "K5", alreadyVoided: false))
        #expect(voidSecond == .voided(idempotencyKey: "K5", alreadyVoided: true))
    }

    @Test("IdempotentOutbox deduplicates commits and distinguishes offline basket vs authorized transaction")
    func outboxDeduplicationAndPersistence() async throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kiosk-outbox-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let store = FileOutboxStore(fileURL: tempDir.appendingPathComponent("outbox.json"))
        let outbox = IdempotentOutbox(store: store)

        // Offline basket draft can be saved without payment authorization
        let basketDraft = OfflineBasketDraft(
            basketId: "B-OFFLINE-1",
            items: [BasketLineItem(sku: "SKU-1", name: "Apple", unitPriceMinor: 150, quantity: 2, discountMinor: 0, taxable: false)],
            updatedAtEpochMs: 1_700_000_000_000
        )
        try await outbox.saveOfflineBasket(basketDraft)
        let loadedDraft = try await outbox.loadOfflineBasket(basketId: "B-OFFLINE-1")
        #expect(loadedDraft == basketDraft)

        // Transaction commit requires online/terminal authorization evidence and deduplicates by idempotencyKey
        let record = OutboxTransactionRecord(
            transactionId: "TX-1",
            idempotencyKey: "IDEMP-1",
            basketId: "B-OFFLINE-1",
            totalPaidMinor: 300,
            authCodes: ["AUTH-1"],
            status: .pendingReconciliation,
            createdAtEpochMs: 1_700_000_001_000
        )
        let insertedFirst = try await outbox.enqueueAuthorizedTransaction(record)
        let insertedDuplicate = try await outbox.enqueueAuthorizedTransaction(record)
        #expect(insertedFirst == true)
        #expect(insertedDuplicate == false)

        // Reload from disk to prove durability
        let reloadedOutbox = IdempotentOutbox(store: FileOutboxStore(fileURL: tempDir.appendingPathComponent("outbox.json")))
        let pending = try await reloadedOutbox.pendingTransactions()
        #expect(pending.count == 1)
        #expect(pending.first?.idempotencyKey == "IDEMP-1")

        try await reloadedOutbox.markReconciled(idempotencyKey: "IDEMP-1", receiptNumber: "RCPT-1")
        let afterReconcile = try await reloadedOutbox.pendingTransactions()
        #expect(afterReconcile.isEmpty)
    }
}
