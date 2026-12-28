import Foundation

/// Deterministic exponential backoff and poison-pill quarantine policy.
public struct RetryPolicy: Sendable, Codable, Equatable {
    public let baseDelayMs: Int64
    public let maxDelayMs: Int64
    public let maxAttempts: Int

    public init(
        baseDelayMs: Int64 = 1_000,
        maxDelayMs: Int64 = 60_000,
        maxAttempts: Int = 5
    ) {
        self.baseDelayMs = max(1, baseDelayMs)
        self.maxDelayMs = max(self.baseDelayMs, maxDelayMs)
        self.maxAttempts = max(1, maxAttempts)
    }

    /// Computes delay for the 1-based failed attempt number (`baseDelayMs * 2^(attempt-1)` capped at `maxDelayMs`).
    public func delayMs(forFailedAttempt attemptNumber: Int) -> Int64 {
        let clampedExponent = min(max(0, attemptNumber - 1), 30)
        let multiplier: Int64 = 1 << clampedExponent
        let (raw, overflow) = baseDelayMs.multipliedReportingOverflow(by: multiplier)
        if overflow {
            return maxDelayMs
        }
        return min(raw, maxDelayMs)
    }

    public func shouldQuarantine(afterAttemptCount nextAttemptCount: Int) -> Bool {
        nextAttemptCount >= maxAttempts
    }
}

public enum OutboxSubmissionResult: Sendable, Equatable {
    case accepted(receiptNumber: String)
    case alreadyReconciled(receiptNumber: String)
    case transientFailure(reason: String)
    case permanentFailure(reason: String)
}

/// Vendor-agnostic backend/OMS submission contract for outbox reconciliation.
public protocol OutboxTransport: Sendable {
    func submit(_ record: OutboxTransactionRecord) async -> OutboxSubmissionResult
}

/// Fault-injecting transport simulator for local testing and demos.
public actor FaultInjectingOutboxTransport: OutboxTransport {
    private var outcomeQueue: [OutboxSubmissionResult] = []
    private var defaultOutcome: OutboxSubmissionResult
    public private(set) var submittedKeys: [String] = []

    public init(defaultOutcome: OutboxSubmissionResult = .accepted(receiptNumber: "SIM-RCPT")) {
        self.defaultOutcome = defaultOutcome
    }

    public func enqueueOutcome(_ outcome: OutboxSubmissionResult) {
        outcomeQueue.append(outcome)
    }

    public func setDefaultOutcome(_ outcome: OutboxSubmissionResult) {
        self.defaultOutcome = outcome
    }

    public func submit(_ record: OutboxTransactionRecord) async -> OutboxSubmissionResult {
        submittedKeys.append(record.idempotencyKey)
        if !outcomeQueue.isEmpty {
            return outcomeQueue.removeFirst()
        }
        return defaultOutcome
    }
}

public struct ReconciliationBatchReport: Sendable, Equatable {
    public let reconciledCount: Int
    public let rescheduledCount: Int
    public let deadLetteredCount: Int
    public let skippedNotDueCount: Int

    public init(
        reconciledCount: Int,
        rescheduledCount: Int,
        deadLetteredCount: Int,
        skippedNotDueCount: Int
    ) {
        self.reconciledCount = reconciledCount
        self.rescheduledCount = rescheduledCount
        self.deadLetteredCount = deadLetteredCount
        self.skippedNotDueCount = skippedNotDueCount
    }
}

/// Drives due outbox transactions through [OutboxTransport] with deterministic backoff and dead-lettering.
public actor OutboxReconciler {
    private let outbox: IdempotentOutbox
    private let transport: any OutboxTransport
    private let policy: RetryPolicy

    public init(
        outbox: IdempotentOutbox,
        transport: any OutboxTransport,
        policy: RetryPolicy = RetryPolicy()
    ) {
        self.outbox = outbox
        self.transport = transport
        self.policy = policy
    }

    @discardableResult
    public func reconcileDue(nowEpochMs: Int64) async throws -> ReconciliationBatchReport {
        let pending = try await outbox.pendingTransactions()
        var reconciled = 0
        var rescheduled = 0
        var deadLettered = 0
        var skipped = 0

        for record in pending {
            if record.nextRetryAtEpochMs > nowEpochMs {
                skipped += 1
                continue
            }

            let outcome = await transport.submit(record)
            switch outcome {
            case let .accepted(receiptNumber), let .alreadyReconciled(receiptNumber):
                try await outbox.markReconciled(
                    idempotencyKey: record.idempotencyKey,
                    receiptNumber: receiptNumber,
                    incrementAttempt: true
                )
                reconciled += 1

            case let .transientFailure(reason):
                let nextAttempt = record.attemptCount + 1
                if policy.shouldQuarantine(afterAttemptCount: nextAttempt) {
                    try await outbox.markDeadLetter(idempotencyKey: record.idempotencyKey, reason: reason)
                    deadLettered += 1
                } else {
                    let delay = policy.delayMs(forFailedAttempt: nextAttempt)
                    let (nextAt, overflow) = nowEpochMs.addingReportingOverflow(delay)
                    try await outbox.recordTransientFailure(
                        idempotencyKey: record.idempotencyKey,
                        reason: reason,
                        nextRetryAtEpochMs: overflow ? Int64.max : nextAt
                    )
                    rescheduled += 1
                }

            case let .permanentFailure(reason):
                try await outbox.markDeadLetter(idempotencyKey: record.idempotencyKey, reason: reason)
                deadLettered += 1
            }
        }

        return ReconciliationBatchReport(
            reconciledCount: reconciled,
            rescheduledCount: rescheduled,
            deadLetteredCount: deadLettered,
            skippedNotDueCount: skipped
        )
    }
}
