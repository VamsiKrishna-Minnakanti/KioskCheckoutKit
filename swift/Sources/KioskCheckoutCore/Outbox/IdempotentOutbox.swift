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
    case deadLetter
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
    public let attemptCount: Int
    public let nextRetryAtEpochMs: Int64
    public let lastError: String?

    public init(
        transactionId: String,
        idempotencyKey: String,
        basketId: String,
        totalPaidMinor: Int64,
        authCodes: [String],
        status: OutboxStatus = .pendingReconciliation,
        receiptNumber: String? = nil,
        createdAtEpochMs: Int64,
        attemptCount: Int = 0,
        nextRetryAtEpochMs: Int64 = 0,
        lastError: String? = nil
    ) {
        self.transactionId = transactionId
        self.idempotencyKey = idempotencyKey
        self.basketId = basketId
        self.totalPaidMinor = totalPaidMinor
        self.authCodes = authCodes
        self.status = status
        self.receiptNumber = receiptNumber
        self.createdAtEpochMs = createdAtEpochMs
        self.attemptCount = max(0, attemptCount)
        self.nextRetryAtEpochMs = max(0, nextRetryAtEpochMs)
        self.lastError = lastError
    }

    private enum CodingKeys: String, CodingKey {
        case transactionId, idempotencyKey, basketId, totalPaidMinor, authCodes
        case status, receiptNumber, createdAtEpochMs, attemptCount, nextRetryAtEpochMs, lastError
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.transactionId = try c.decode(String.self, forKey: .transactionId)
        self.idempotencyKey = try c.decode(String.self, forKey: .idempotencyKey)
        self.basketId = try c.decode(String.self, forKey: .basketId)
        self.totalPaidMinor = try c.decode(Int64.self, forKey: .totalPaidMinor)
        self.authCodes = try c.decode([String].self, forKey: .authCodes)
        self.status = try c.decode(OutboxStatus.self, forKey: .status)
        self.receiptNumber = try c.decodeIfPresent(String.self, forKey: .receiptNumber)
        self.createdAtEpochMs = try c.decode(Int64.self, forKey: .createdAtEpochMs)
        self.attemptCount = max(0, try c.decodeIfPresent(Int.self, forKey: .attemptCount) ?? 0)
        self.nextRetryAtEpochMs = max(0, try c.decodeIfPresent(Int64.self, forKey: .nextRetryAtEpochMs) ?? 0)
        self.lastError = try c.decodeIfPresent(String.self, forKey: .lastError)
    }
}

public struct OutboxSnapshot: Sendable, Codable, Equatable {
    public var schemaVersion: Int
    public var baskets: [String: OfflineBasketDraft]
    public var transactions: [String: OutboxTransactionRecord]

    public init(
        schemaVersion: Int = 2,
        baskets: [String: OfflineBasketDraft] = [:],
        transactions: [String: OutboxTransactionRecord] = [:]
    ) {
        self.schemaVersion = schemaVersion
        self.baskets = baskets
        self.transactions = transactions
    }
}

public enum OutboxError: Error, Sendable, Equatable {
    case missingAuthorizationEvidence
    case invalidRecord(String)
    case idempotencyConflict(idempotencyKey: String)
    case transactionNotFound(idempotencyKey: String)
    case storageFailure(String)
}

public enum FailureOutcome: Sendable, Equatable {
    case rescheduled
    case deadLettered
    case ignored
}

/// Atomic persistence contract preventing actor-reentrancy lost updates.
public protocol OutboxStore: Sendable {
    func read() async throws -> OutboxSnapshot
    func update<T: Sendable>(_ transform: @Sendable (inout OutboxSnapshot) throws -> T) async throws -> T
}

public actor InMemoryOutboxStore: OutboxStore {
    private var snapshot: OutboxSnapshot

    public init(initial: OutboxSnapshot = OutboxSnapshot()) {
        self.snapshot = initial
    }

    public func read() async throws -> OutboxSnapshot {
        snapshot
    }

    public func update<T: Sendable>(_ transform: @Sendable (inout OutboxSnapshot) throws -> T) async throws -> T {
        var copy = snapshot
        let result = try transform(&copy)
        snapshot = copy
        return result
    }
}

public actor FileOutboxStore: OutboxStore {
    private let fileURL: URL
    private let encoder: JSONEncoder
    private let decoder: JSONDecoder

    public init(fileURL: URL) {
        self.fileURL = fileURL
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        self.encoder = encoder
        self.decoder = JSONDecoder()
    }

    public func read() async throws -> OutboxSnapshot {
        try readSync()
    }

    public func update<T: Sendable>(_ transform: @Sendable (inout OutboxSnapshot) throws -> T) async throws -> T {
        var snapshot = try readSync()
        let result = try transform(&snapshot)
        try writeSync(snapshot)
        return result
    }

    private func readSync() throws -> OutboxSnapshot {
        do {
            let data = try Data(contentsOf: fileURL)
            return try decoder.decode(OutboxSnapshot.self, from: data)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return OutboxSnapshot()
        }
    }

    private func writeSync(_ snapshot: OutboxSnapshot) throws {
        let parentDir = fileURL.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: parentDir, withIntermediateDirectories: true)
        let data = try encoder.encode(snapshot)
        #if os(iOS)
        try data.write(to: fileURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        #else
        try data.write(to: fileURL, options: [.atomic])
        #endif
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
        guard !draft.basketId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw OutboxError.invalidRecord("basketId must not be blank")
        }
        try await store.update { snapshot in
            snapshot.baskets[draft.basketId] = draft
        }
    }

    public func loadOfflineBasket(basketId: String) async throws -> OfflineBasketDraft? {
        let snapshot = try await store.read()
        return snapshot.baskets[basketId]
    }

    /// Enqueues an authorized transaction idempotently by `idempotencyKey`.
    /// Returns `true` if inserted, `false` if an identical entry already exists.
    @discardableResult
    public func enqueueAuthorizedTransaction(_ record: OutboxTransactionRecord) async throws -> Bool {
        guard !record.transactionId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !record.idempotencyKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !record.basketId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              record.totalPaidMinor >= 0
        else {
            throw OutboxError.invalidRecord("Invalid transaction identifiers or negative total")
        }
        let validAuthCodes = record.authCodes.filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        if record.totalPaidMinor > 0 && validAuthCodes.isEmpty {
            throw OutboxError.missingAuthorizationEvidence
        }

        return try await store.update { snapshot in
            if let existing = snapshot.transactions[record.idempotencyKey] {
                if existing.basketId != record.basketId || existing.totalPaidMinor != record.totalPaidMinor {
                    throw OutboxError.idempotencyConflict(idempotencyKey: record.idempotencyKey)
                }
                return false
            }
            snapshot.transactions[record.idempotencyKey] = record
            return true
        }
    }

    public func transaction(idempotencyKey: String) async throws -> OutboxTransactionRecord? {
        let snapshot = try await store.read()
        return snapshot.transactions[idempotencyKey]
    }

    public func pendingTransactions() async throws -> [OutboxTransactionRecord] {
        let snapshot = try await store.read()
        return snapshot.transactions.values
            .filter { $0.status == .pendingReconciliation }
            .sorted { $0.createdAtEpochMs < $1.createdAtEpochMs }
    }

    public func deadLetterTransactions() async throws -> [OutboxTransactionRecord] {
        let snapshot = try await store.read()
        return snapshot.transactions.values
            .filter { $0.status == .deadLetter }
            .sorted { $0.createdAtEpochMs < $1.createdAtEpochMs }
    }

    public func markReconciled(
        idempotencyKey: String,
        receiptNumber: String,
        incrementAttempt: Bool = false
    ) async throws {
        let trimmedReceipt = receiptNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedReceipt.isEmpty else {
            throw OutboxError.invalidRecord("receiptNumber must not be blank")
        }
        try await store.update { snapshot in
            guard let existing = snapshot.transactions[idempotencyKey] else {
                throw OutboxError.transactionNotFound(idempotencyKey: idempotencyKey)
            }
            guard existing.status == .pendingReconciliation else { return }
            snapshot.transactions[idempotencyKey] = OutboxTransactionRecord(
                transactionId: existing.transactionId,
                idempotencyKey: existing.idempotencyKey,
                basketId: existing.basketId,
                totalPaidMinor: existing.totalPaidMinor,
                authCodes: existing.authCodes,
                status: .reconciled,
                receiptNumber: trimmedReceipt,
                createdAtEpochMs: existing.createdAtEpochMs,
                attemptCount: incrementAttempt ? existing.attemptCount + 1 : existing.attemptCount,
                nextRetryAtEpochMs: 0,
                lastError: nil
            )
        }
    }

    /// Atomically increments attemptCount and either reschedules with backoff or quarantines to deadLetter.
    public func recordTransientFailureOrQuarantine(
        idempotencyKey: String,
        reason: String,
        nowEpochMs: Int64,
        policy: RetryPolicy
    ) async throws -> FailureOutcome {
        try await store.update { snapshot in
            guard let existing = snapshot.transactions[idempotencyKey] else {
                throw OutboxError.transactionNotFound(idempotencyKey: idempotencyKey)
            }
            guard existing.status == .pendingReconciliation else { return .ignored }
            let nextAttempt = existing.attemptCount + 1
            if policy.shouldQuarantine(afterAttemptCount: nextAttempt) {
                snapshot.transactions[idempotencyKey] = OutboxTransactionRecord(
                    transactionId: existing.transactionId,
                    idempotencyKey: existing.idempotencyKey,
                    basketId: existing.basketId,
                    totalPaidMinor: existing.totalPaidMinor,
                    authCodes: existing.authCodes,
                    status: .deadLetter,
                    receiptNumber: existing.receiptNumber,
                    createdAtEpochMs: existing.createdAtEpochMs,
                    attemptCount: nextAttempt,
                    nextRetryAtEpochMs: 0,
                    lastError: reason
                )
                return .deadLettered
            } else {
                let delay = policy.delayMs(forFailedAttempt: nextAttempt)
                let (nextAt, overflow) = nowEpochMs.addingReportingOverflow(delay)
                snapshot.transactions[idempotencyKey] = OutboxTransactionRecord(
                    transactionId: existing.transactionId,
                    idempotencyKey: existing.idempotencyKey,
                    basketId: existing.basketId,
                    totalPaidMinor: existing.totalPaidMinor,
                    authCodes: existing.authCodes,
                    status: .pendingReconciliation,
                    receiptNumber: existing.receiptNumber,
                    createdAtEpochMs: existing.createdAtEpochMs,
                    attemptCount: nextAttempt,
                    nextRetryAtEpochMs: overflow ? Int64.max : max(0, nextAt),
                    lastError: reason
                )
                return .rescheduled
            }
        }
    }

    public func markDeadLetter(idempotencyKey: String, reason: String) async throws {
        try await store.update { snapshot in
            guard let existing = snapshot.transactions[idempotencyKey] else {
                throw OutboxError.transactionNotFound(idempotencyKey: idempotencyKey)
            }
            guard existing.status == .pendingReconciliation else { return }
            snapshot.transactions[idempotencyKey] = OutboxTransactionRecord(
                transactionId: existing.transactionId,
                idempotencyKey: existing.idempotencyKey,
                basketId: existing.basketId,
                totalPaidMinor: existing.totalPaidMinor,
                authCodes: existing.authCodes,
                status: .deadLetter,
                receiptNumber: existing.receiptNumber,
                createdAtEpochMs: existing.createdAtEpochMs,
                attemptCount: existing.attemptCount + 1,
                nextRetryAtEpochMs: 0,
                lastError: reason
            )
        }
    }
}
