import Foundation

public struct TerminalAuthorizationRequest: Sendable, Codable, Equatable {
    public let attemptId: String
    public let idempotencyKey: String
    public let amountMinor: Int64
    public let tenderKind: TenderKind

    public init(
        attemptId: String,
        idempotencyKey: String,
        amountMinor: Int64,
        tenderKind: TenderKind = .card
    ) {
        self.attemptId = attemptId
        self.idempotencyKey = idempotencyKey
        self.amountMinor = amountMinor
        self.tenderKind = tenderKind
    }
}

public enum TerminalAuthorizationResult: Sendable, Equatable {
    case approved(attemptId: String, approvedMinor: Int64, authCode: String)
    case partialApproval(attemptId: String, approvedMinor: Int64, authCode: String)
    case fault(attemptId: String, faultKind: TerminalFaultKind)
}

public enum VoidResult: Sendable, Equatable {
    case voided(idempotencyKey: String, alreadyVoided: Bool)
    case notFound(idempotencyKey: String)
}

/// Vendor-agnostic payment terminal driver contract (no proprietary SDK types).
public protocol PaymentTerminalDriver: Sendable {
    func authorize(_ request: TerminalAuthorizationRequest) async -> TerminalAuthorizationResult
    func voidAuthorization(idempotencyKey: String) async -> VoidResult
}

public enum SimulatedTerminalOutcome: Sendable, Equatable {
    case approved(authCode: String)
    case partialApproval(approvedMinor: Int64, authCode: String)
    case fault(TerminalFaultKind)
}

/// Fault-injecting payment terminal simulator supporting all kiosk edge cases out of the box.
public actor FaultInjectingTerminalSimulator: PaymentTerminalDriver {
    private var nextOutcome: SimulatedTerminalOutcome
    private var simulatedLatencyNs: UInt64
    private var recordedByIdempotencyKey: [String: TerminalAuthorizationResult] = [:]
    private var voidedKeys: Set<String> = []

    public init(
        defaultOutcome: SimulatedTerminalOutcome = .approved(authCode: "SIM-OK"),
        simulatedLatencyMs: UInt64 = 0
    ) {
        self.nextOutcome = defaultOutcome
        self.simulatedLatencyNs = simulatedLatencyMs * 1_000_000
    }

    public func setNextOutcome(_ outcome: SimulatedTerminalOutcome) {
        self.nextOutcome = outcome
    }

    public func setSimulatedLatencyMs(_ latencyMs: UInt64) {
        self.simulatedLatencyNs = latencyMs * 1_000_000
    }

    public func authorize(_ request: TerminalAuthorizationRequest) async -> TerminalAuthorizationResult {
        if simulatedLatencyNs > 0 {
            try? await Task.sleep(nanoseconds: simulatedLatencyNs)
        }

        if let existing = recordedByIdempotencyKey[request.idempotencyKey] {
            return existing
        }

        let result: TerminalAuthorizationResult
        switch nextOutcome {
        case let .approved(authCode):
            result = .approved(
                attemptId: request.attemptId,
                approvedMinor: request.amountMinor,
                authCode: authCode
            )
        case let .partialApproval(approvedMinor, authCode):
            let clamped = min(max(0, approvedMinor), request.amountMinor)
            result = .partialApproval(
                attemptId: request.attemptId,
                approvedMinor: clamped,
                authCode: authCode
            )
        case let .fault(faultKind):
            result = .fault(attemptId: request.attemptId, faultKind: faultKind)
        }

        recordedByIdempotencyKey[request.idempotencyKey] = result
        return result
    }

    public func voidAuthorization(idempotencyKey: String) async -> VoidResult {
        guard recordedByIdempotencyKey[idempotencyKey] != nil else {
            return .notFound(idempotencyKey: idempotencyKey)
        }
        if voidedKeys.contains(idempotencyKey) {
            return .voided(idempotencyKey: idempotencyKey, alreadyVoided: true)
        }
        voidedKeys.insert(idempotencyKey)
        return .voided(idempotencyKey: idempotencyKey, alreadyVoided: false)
    }
}
