import Foundation
import Testing
@testable import KioskCheckoutCore

private func reconciliationSpecURL(from filePath: StaticString = #filePath) -> URL {
    URL(fileURLWithPath: "\(filePath)")
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("spec/reconciliation-vectors.json")
}

private struct ReconciliationSpecDoc: Decodable {
    let schemaVersion: String
    let vectors: [ReconciliationVector]
}

private struct ReconciliationVector: Decodable {
    let id: String
    let policy: ReconciliationPolicyInput
    let steps: [ReconciliationStepInput]
}

private struct ReconciliationPolicyInput: Decodable {
    let baseDelayMs: Int64
    let maxDelayMs: Int64
    let maxAttempts: Int
}

private struct ReconciliationStepInput: Decodable {
    let nowEpochMs: Int64
    let transportOutcome: TransportOutcomeInput
    let expectedStatus: String
    let expectedAttemptCount: Int
    let expectedNextRetryAtEpochMs: Int64?
    let expectedReceiptNumber: String?
}

private struct TransportOutcomeInput: Decodable {
    let type: String
    let receiptNumber: String?
    let reason: String?
}

@Suite("v0.2.0 Outbox Reconciliation & SQLite WAL Store (Swift 6)")
struct ReconciliationAndSQLiteTests {

    @Test("Reconciliation engine matches shared spec/reconciliation-vectors.json")
    func sharedReconciliationVectors() async throws {
        let data = try Data(contentsOf: reconciliationSpecURL())
        let doc = try JSONDecoder().decode(ReconciliationSpecDoc.self, from: data)
        #expect(!doc.vectors.isEmpty)

        for vector in doc.vectors {
            let store = InMemoryOutboxStore()
            let outbox = IdempotentOutbox(store: store)
            let transport = FaultInjectingOutboxTransport()
            let policy = RetryPolicy(
                baseDelayMs: vector.policy.baseDelayMs,
                maxDelayMs: vector.policy.maxDelayMs,
                maxAttempts: vector.policy.maxAttempts
            )
            let reconciler = OutboxReconciler(outbox: outbox, transport: transport, policy: policy)

            let idempotencyKey = "KEY-\(vector.id)"
            try await outbox.enqueueAuthorizedTransaction(
                OutboxTransactionRecord(
                    transactionId: "TX-\(vector.id)",
                    idempotencyKey: idempotencyKey,
                    basketId: "B-\(vector.id)",
                    totalPaidMinor: 1200,
                    authCodes: ["AUTH-1"],
                    createdAtEpochMs: 1_000
                )
            )

            for (index, step) in vector.steps.enumerated() {
                await transport.enqueueOutcome(mapOutcome(step.transportOutcome))
                _ = try await reconciler.reconcileDue(nowEpochMs: step.nowEpochMs)
                let record = try await outbox.transaction(idempotencyKey: idempotencyKey)
                #expect(record != nil, "Vector \(vector.id) step \(index): record missing")
                #expect(
                    record?.status.rawValue == step.expectedStatus,
                    "Vector \(vector.id) step \(index): expected \(step.expectedStatus), got \(String(describing: record?.status.rawValue))"
                )
                #expect(
                    record?.attemptCount == step.expectedAttemptCount,
                    "Vector \(vector.id) step \(index): expected attemptCount \(step.expectedAttemptCount), got \(String(describing: record?.attemptCount))"
                )
                if let expectedNext = step.expectedNextRetryAtEpochMs {
                    #expect(
                        record?.nextRetryAtEpochMs == expectedNext,
                        "Vector \(vector.id) step \(index): expected nextRetryAtEpochMs \(expectedNext), got \(String(describing: record?.nextRetryAtEpochMs))"
                    )
                }
                if let expectedReceipt = step.expectedReceiptNumber {
                    #expect(record?.receiptNumber == expectedReceipt)
                }
            }
        }
    }

    @Test("Reconciler skips records whose nextRetryAtEpochMs is in the future")
    func skipsNotDueRecords() async throws {
        let outbox = IdempotentOutbox(store: InMemoryOutboxStore())
        let transport = FaultInjectingOutboxTransport()
        let reconciler = OutboxReconciler(
            outbox: outbox,
            transport: transport,
            policy: RetryPolicy(baseDelayMs: 5_000, maxDelayMs: 30_000, maxAttempts: 3)
        )

        try await outbox.enqueueAuthorizedTransaction(
            OutboxTransactionRecord(
                transactionId: "TX-DUE",
                idempotencyKey: "KEY-DUE",
                basketId: "B-DUE",
                totalPaidMinor: 499,
                authCodes: ["AUTH-DUE"],
                createdAtEpochMs: 1_000
            )
        )

        await transport.enqueueOutcome(.transientFailure(reason: "503"))
        let first = try await reconciler.reconcileDue(nowEpochMs: 10_000)
        #expect(first.rescheduledCount == 1)

        // Too early (nextRetryAtEpochMs = 15_000)
        let early = try await reconciler.reconcileDue(nowEpochMs: 12_000)
        #expect(early.skippedNotDueCount == 1)
        #expect(early.reconciledCount == 0)

        // Now due
        await transport.enqueueOutcome(.accepted(receiptNumber: "RCPT-DUE"))
        let finalReport = try await reconciler.reconcileDue(nowEpochMs: 15_000)
        #expect(finalReport.reconciledCount == 1)
    }

    @Test("SQLiteOutboxStore persists baskets, transactions, and dead-letters across reopens in WAL mode")
    func sqliteOutboxStoreDurabilityAndWAL() async throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("kiosk-sqlite-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let dbURL = tempDir.appendingPathComponent("kiosk-outbox.sqlite")
        do {
            let store = try SQLiteOutboxStore(databaseURL: dbURL)
            let outbox = IdempotentOutbox(store: store)
            try await outbox.saveOfflineBasket(
                OfflineBasketDraft(
                    basketId: "B-SQL-1",
                    items: [BasketLineItem(sku: "MILK", name: "Milk", unitPriceMinor: 399, quantity: 1, discountMinor: 0, taxable: false)],
                    updatedAtEpochMs: 1_700_000_000_000
                )
            )
            try await outbox.enqueueAuthorizedTransaction(
                OutboxTransactionRecord(
                    transactionId: "TX-SQL-1",
                    idempotencyKey: "KEY-SQL-1",
                    basketId: "B-SQL-1",
                    totalPaidMinor: 399,
                    authCodes: ["AUTH-SQL"],
                    createdAtEpochMs: 1_700_000_001_000
                )
            )
            let transport = FaultInjectingOutboxTransport()
            await transport.enqueueOutcome(.permanentFailure(reason: "422 Invalid"))
            let reconciler = OutboxReconciler(outbox: outbox, transport: transport)
            let report = try await reconciler.reconcileDue(nowEpochMs: 1_700_000_002_000)
            #expect(report.deadLetteredCount == 1)
        }

        // Reopen fresh SQLiteOutboxStore instance from disk
        let reopenedStore = try SQLiteOutboxStore(databaseURL: dbURL)
        let reopenedOutbox = IdempotentOutbox(store: reopenedStore)
        let draft = try await reopenedOutbox.loadOfflineBasket(basketId: "B-SQL-1")
        #expect(draft?.items.first?.sku == "MILK")

        let deadLetters = try await reopenedOutbox.deadLetterTransactions()
        #expect(deadLetters.count == 1)
        #expect(deadLetters.first?.idempotencyKey == "KEY-SQL-1")
        #expect(deadLetters.first?.lastError == "422 Invalid")
    }

    private func mapOutcome(_ raw: TransportOutcomeInput) -> OutboxSubmissionResult {
        switch raw.type {
        case "accepted":
            return .accepted(receiptNumber: raw.receiptNumber ?? "RCPT-0")
        case "alreadyReconciled":
            return .alreadyReconciled(receiptNumber: raw.receiptNumber ?? "RCPT-0")
        case "transientFailure":
            return .transientFailure(reason: raw.reason ?? "transient")
        case "permanentFailure":
            return .permanentFailure(reason: raw.reason ?? "permanent")
        default:
            return .transientFailure(reason: "unknown")
        }
    }
}
