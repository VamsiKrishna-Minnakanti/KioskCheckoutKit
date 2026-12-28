import Foundation

public struct OfflineBasketDraft: Sendable, Codable, Equatable {
    public let basketId: String
    public let items: [BasketLineItem]
    public let updatedAtEpochMs: Int64

    public init(basketId: String, items: [BasketLineItem], updatedAtEpochMs: Int64) {
        self.basketId = basketId
        self.items = items
        self.updatedAtEpochMs = updatedAtEpochMs
    }
}

public enum OutboxStatus: String, Sendable, Codable, Equatable {
    case pendingReconciliation
    case reconciled
}

public struct OutboxTransactionRecord: Sendable, Codable, Equatable {
    public let transactionId: String
    public let idempotencyKey: String
    public let basketId: String
    public let totalPaidMinor: Int64
    public let authCodes: [String]
    public let status: OutboxStatus
    public let receiptNumber: String?
    public let createdAtEpochMs: Int64

    public init(
        transactionId: String,
        idempotencyKey: String,
        basketId: String,
        totalPaidMinor: Int64,
        authCodes: [String],
        status: OutboxStatus = .pendingReconciliation,
        receiptNumber: String? = nil,
        createdAtEpochMs: Int64
    ) {
        self.transactionId = transactionId
        self.idempotencyKey = idempotencyKey
        self.basketId = basketId
        self.totalPaidMinor = totalPaidMinor
        self.authCodes = authCodes
        self.status = status
        self.receiptNumber = receiptNumber
        self.createdAtEpochMs = createdAtEpochMs
    }
}

public struct OutboxSnapshot: Sendable, Codable, Equatable {
    public var baskets: [String: OfflineBasketDraft]
    public var transactions: [String: OutboxTransactionRecord]

    public init(
        baskets: [String: OfflineBasketDraft] = [:],
        transactions: [String: OutboxTransactionRecord] = [:]
    ) {
        self.baskets = baskets
        self.transactions = transactions
    }
}

public enum OutboxError: Error, Sendable, Equatable {
    case missingAuthorizationEvidence
}

public protocol OutboxStore: Sendable {
    func read() async throws -> OutboxSnapshot
    func write(_ snapshot: OutboxSnapshot) async throws
}

public actor InMemoryOutboxStore: OutboxStore {
    private var snapshot: OutboxSnapshot

    public init(initial: OutboxSnapshot = OutboxSnapshot()) {
        self.snapshot = initial
    }

    public func read() async throws -> OutboxSnapshot {
        snapshot
    }

    public func write(_ snapshot: OutboxSnapshot) async throws {
        self.snapshot = snapshot
    }
}

public actor FileOutboxStore: OutboxStore {
    private let fileURL: URL
    private let encoder: JSONEncoder
    private let decoder: JSONDecoder

    public init(fileURL: URL) {
        self.fileURL = fileURL
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        self.encoder = encoder
        self.decoder = JSONDecoder()
    }

    public func read() async throws -> OutboxSnapshot {
        guard FileManager.default.fileExists(atPath: fileURL.path) else {
            return OutboxSnapshot()
        }
        let data = try Data(contentsOf: fileURL)
        return try decoder.decode(OutboxSnapshot.self, from: data)
    }

    public func write(_ snapshot: OutboxSnapshot) async throws {
        let data = try encoder.encode(snapshot)
        try data.write(to: fileURL, options: [.atomic])
    }
}

/// Persistent idempotent outbox strictly separating offline basket persistence
/// from online/terminal-authorized transaction reconciliation.
public actor IdempotentOutbox {
    private let store: any OutboxStore

    public init(store: any OutboxStore) {
        self.store = store
    }

    public func saveOfflineBasket(_ draft: OfflineBasketDraft) async throws {
        var snapshot = try await store.read()
        snapshot.baskets[draft.basketId] = draft
        try await store.write(snapshot)
    }

    public func loadOfflineBasket(basketId: String) async throws -> OfflineBasketDraft? {
        let snapshot = try await store.read()
        return snapshot.baskets[basketId]
    }

    /// Enqueues an authorized transaction idempotently by `idempotencyKey`.
    /// Returns `true` if inserted, `false` if an entry with the same `idempotencyKey` already exists.
    @discardableResult
    public func enqueueAuthorizedTransaction(_ record: OutboxTransactionRecord) async throws -> Bool {
        if record.totalPaidMinor > 0 && record.authCodes.isEmpty {
            throw OutboxError.missingAuthorizationEvidence
        }
        var snapshot = try await store.read()
        if snapshot.transactions[record.idempotencyKey] != nil {
            return false
        }
        snapshot.transactions[record.idempotencyKey] = record
        try await store.write(snapshot)
        return true
    }

    public func pendingTransactions() async throws -> [OutboxTransactionRecord] {
        let snapshot = try await store.read()
        return snapshot.transactions.values
            .filter { $0.status == .pendingReconciliation }
            .sorted { $0.createdAtEpochMs < $1.createdAtEpochMs }
    }

    public func markReconciled(idempotencyKey: String, receiptNumber: String) async throws {
        var snapshot = try await store.read()
        guard let existing = snapshot.transactions[idempotencyKey] else { return }
        snapshot.transactions[idempotencyKey] = OutboxTransactionRecord(
            transactionId: existing.transactionId,
            idempotencyKey: existing.idempotencyKey,
            basketId: existing.basketId,
            totalPaidMinor: existing.totalPaidMinor,
            authCodes: existing.authCodes,
            status: .reconciled,
            receiptNumber: receiptNumber,
            createdAtEpochMs: existing.createdAtEpochMs
        )
        try await store.write(snapshot)
    }
}
