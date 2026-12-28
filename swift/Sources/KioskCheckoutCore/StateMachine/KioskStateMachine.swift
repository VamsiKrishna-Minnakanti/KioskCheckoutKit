import Foundation

public enum KioskStateKind: String, Sendable, Codable, Equatable {
    case idle
    case scanning
    case interventionRequired
    case tendering
    case terminalAuthorizing
    case outboxReconciling
    case completed
    case faultRecovery
}

public enum InterventionReason: String, Sendable, Codable, Equatable {
    case ageVerification
    case weightMismatch
    case voidApproval
}

public enum TenderKind: String, Sendable, Codable, Equatable {
    case card
    case cash
}

public enum TerminalFaultKind: String, Sendable, Codable, Equatable {
    case timeout
    case cableDisconnected
    case bleDisconnected
    case networkDropAfterAuth
    case declined

    public var requiresVoidCheck: Bool {
        switch self {
        case .timeout, .networkDropAfterAuth:
            return true
        case .cableDisconnected, .bleDisconnected, .declined:
            return false
        }
    }
}

public struct ScannedProduct: Sendable, Codable, Equatable {
    public let sku: String
    public let name: String
    public let unitPriceMinor: Int64
    public let taxable: Bool
    public let ageRestricted: Bool
    public let requiresWeightCheck: Bool

    public init(
        sku: String,
        name: String,
        unitPriceMinor: Int64,
        taxable: Bool = true,
        ageRestricted: Bool = false,
        requiresWeightCheck: Bool = false
    ) {
        self.sku = sku
        self.name = name
        self.unitPriceMinor = unitPriceMinor
        self.taxable = taxable
        self.ageRestricted = ageRestricted
        self.requiresWeightCheck = requiresWeightCheck
    }
}

public struct ApprovedTender: Sendable, Codable, Equatable {
    public let attemptId: String
    public let idempotencyKey: String
    public let tenderKind: TenderKind
    public let approvedMinor: Int64
    public let authCode: String

    public init(
        attemptId: String,
        idempotencyKey: String,
        tenderKind: TenderKind,
        approvedMinor: Int64,
        authCode: String
    ) {
        self.attemptId = attemptId
        self.idempotencyKey = idempotencyKey
        self.tenderKind = tenderKind
        self.approvedMinor = approvedMinor
        self.authCode = authCode
    }
}

public struct KioskState: Sendable, Equatable {
    public let kind: KioskStateKind
    public let basketId: String?
    public let items: [BasketLineItem]
    public let totals: BasketTotals
    public let pendingIntervention: InterventionReason?
    public let tenders: [ApprovedTender]
    public let activeAttemptId: String?
    public let activeIdempotencyKey: String?
    public let activeTenderKind: TenderKind?
    public let activeRequestedMinor: Int64?
    public let lastFault: TerminalFaultKind?
    public let failedAttemptId: String?
    public let receiptNumber: String?

    public var authorizedMinor: Int64 {
        tenders.reduce(0) { $0 + $1.approvedMinor }
    }

    public var remainingMinor: Int64? {
        switch kind {
        case .tendering, .terminalAuthorizing, .outboxReconciling, .faultRecovery:
            return max(0, totals.grandTotalMinor - authorizedMinor)
        default:
            return nil
        }
    }

    public static let idle = KioskState(
        kind: .idle,
        basketId: nil,
        items: [],
        totals: .zero,
        pendingIntervention: nil,
        tenders: [],
        activeAttemptId: nil,
        activeIdempotencyKey: nil,
        activeTenderKind: nil,
        activeRequestedMinor: nil,
        lastFault: nil,
        failedAttemptId: nil,
        receiptNumber: nil
    )

    public init(
        kind: KioskStateKind,
        basketId: String?,
        items: [BasketLineItem],
        totals: BasketTotals,
        pendingIntervention: InterventionReason?,
        tenders: [ApprovedTender],
        activeAttemptId: String?,
        activeIdempotencyKey: String?,
        activeTenderKind: TenderKind?,
        activeRequestedMinor: Int64?,
        lastFault: TerminalFaultKind?,
        failedAttemptId: String?,
        receiptNumber: String?
    ) {
        self.kind = kind
        self.basketId = basketId
        self.items = items
        self.totals = totals
        self.pendingIntervention = pendingIntervention
        self.tenders = tenders
        self.activeAttemptId = activeAttemptId
        self.activeIdempotencyKey = activeIdempotencyKey
        self.activeTenderKind = activeTenderKind
        self.activeRequestedMinor = activeRequestedMinor
        self.lastFault = lastFault
        self.failedAttemptId = failedAttemptId
        self.receiptNumber = receiptNumber
    }
}

public enum KioskEvent: Sendable, Equatable {
    case startSession(basketId: String)
    case scanItem(ScannedProduct)
    case proceedToTender
    case attendantApprove(attendantId: String)
    case attendantReject
    case beginPayment(attemptId: String, idempotencyKey: String, amountMinor: Int64, tenderKind: TenderKind)
    case terminalApproved(attemptId: String, approvedMinor: Int64, authCode: String)
    case terminalPartialApproval(attemptId: String, approvedMinor: Int64, authCode: String)
    case terminalFault(attemptId: String, faultKind: TerminalFaultKind)
    case retryTender
    case voidRecoveryCompleted(attemptId: String)
    case outboxReconciled(receiptNumber: String)
    case resetToIdle
}

public enum KioskEffect: Sendable, Equatable {
    case persistOfflineBasket(basketId: String)
    case requestAttendant(reason: InterventionReason)
    case dispatchTerminalAuthorization(attemptId: String, idempotencyKey: String, amountMinor: Int64)
    case enqueueOutboxTransaction(basketId: String, idempotencyKey: String, totalPaidMinor: Int64)
    case requestVoidRecovery(attemptId: String, idempotencyKey: String)
    case scanIgnored(sku: String)
    case duplicateSubmissionBlocked(attemptId: String)
    case staleTerminalCallbackIgnored(attemptId: String)
    case transitionRejected(reason: String)

    public var kindTag: String {
        switch self {
        case .persistOfflineBasket: return "persistOfflineBasket"
        case .requestAttendant: return "requestAttendant"
        case .dispatchTerminalAuthorization: return "dispatchTerminalAuthorization"
        case .enqueueOutboxTransaction: return "enqueueOutboxTransaction"
        case .requestVoidRecovery: return "requestVoidRecovery"
        case .scanIgnored: return "scanIgnored"
        case .duplicateSubmissionBlocked: return "duplicateSubmissionBlocked"
        case .staleTerminalCallbackIgnored: return "staleTerminalCallbackIgnored"
        case .transitionRejected: return "transitionRejected"
        }
    }
}

public struct KioskTransition: Sendable, Equatable {
    public let state: KioskState
    public let effects: [KioskEffect]

    public init(state: KioskState, effects: [KioskEffect]) {
        self.state = state
        self.effects = effects
    }
}

/// Pure, deterministic reducer shared conceptually 1:1 with Kotlin's KioskStateReducer.
public enum KioskStateReducer {
    public static func reduce(
        state: KioskState,
        event: KioskEvent,
        taxConfig: TaxConfiguration
    ) -> KioskTransition {
        switch event {
        case let .startSession(basketId):
            guard state.kind == .idle || state.kind == .completed else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "Session already active")])
            }
            let next = KioskState(
                kind: .scanning,
                basketId: basketId,
                items: [],
                totals: .zero,
                pendingIntervention: nil,
                tenders: [],
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [.persistOfflineBasket(basketId: basketId)])

        case let .scanItem(product):
            guard state.kind == .scanning else {
                return KioskTransition(state: state, effects: [.scanIgnored(sku: product.sku)])
            }
            var updatedItems = state.items
            updatedItems.append(
                BasketLineItem(
                    sku: product.sku,
                    name: product.name,
                    unitPriceMinor: product.unitPriceMinor,
                    quantity: 1,
                    discountMinor: 0,
                    taxable: product.taxable
                )
            )
            let totals = BasketCalculator.calculate(items: updatedItems, taxConfig: taxConfig)
            let intervention: InterventionReason? = product.ageRestricted
                ? .ageVerification
                : (product.requiresWeightCheck ? .weightMismatch : nil)

            let nextKind: KioskStateKind = intervention != nil ? .interventionRequired : .scanning
            var effects: [KioskEffect] = []
            if let basketId = state.basketId {
                effects.append(.persistOfflineBasket(basketId: basketId))
            }
            if let intervention {
                effects.append(.requestAttendant(reason: intervention))
            }
            let next = KioskState(
                kind: nextKind,
                basketId: state.basketId,
                items: updatedItems,
                totals: totals,
                pendingIntervention: intervention,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: effects)

        case .attendantApprove:
            guard state.kind == .interventionRequired else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "No intervention pending")])
            }
            let next = KioskState(
                kind: .scanning,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [])

        case .attendantReject:
            guard state.kind == .interventionRequired else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "No intervention pending")])
            }
            var trimmed = state.items
            if !trimmed.isEmpty {
                trimmed.removeLast()
            }
            let totals = BasketCalculator.calculate(items: trimmed, taxConfig: taxConfig)
            let next = KioskState(
                kind: .scanning,
                basketId: state.basketId,
                items: trimmed,
                totals: totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [])

        case .proceedToTender:
            guard state.kind == .scanning, !state.items.isEmpty else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "Cannot tender from \(state.kind.rawValue)")])
            }
            let next = KioskState(
                kind: .tendering,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [])

        case let .beginPayment(attemptId, idempotencyKey, amountMinor, tenderKind):
            if state.kind == .terminalAuthorizing {
                return KioskTransition(state: state, effects: [.duplicateSubmissionBlocked(attemptId: attemptId)])
            }
            guard state.kind == .tendering, amountMinor > 0 else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "Not in tendering state")])
            }
            let next = KioskState(
                kind: .terminalAuthorizing,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: attemptId,
                activeIdempotencyKey: idempotencyKey,
                activeTenderKind: tenderKind,
                activeRequestedMinor: amountMinor,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(
                state: next,
                effects: [.dispatchTerminalAuthorization(attemptId: attemptId, idempotencyKey: idempotencyKey, amountMinor: amountMinor)]
            )

        case let .terminalApproved(attemptId, approvedMinor, authCode):
            guard state.kind == .terminalAuthorizing, state.activeAttemptId == attemptId else {
                return KioskTransition(state: state, effects: [.staleTerminalCallbackIgnored(attemptId: attemptId)])
            }
            return applyApproval(
                state: state,
                attemptId: attemptId,
                approvedMinor: approvedMinor,
                authCode: authCode
            )

        case let .terminalPartialApproval(attemptId, approvedMinor, authCode):
            guard state.kind == .terminalAuthorizing, state.activeAttemptId == attemptId else {
                return KioskTransition(state: state, effects: [.staleTerminalCallbackIgnored(attemptId: attemptId)])
            }
            return applyApproval(
                state: state,
                attemptId: attemptId,
                approvedMinor: approvedMinor,
                authCode: authCode
            )

        case let .terminalFault(attemptId, faultKind):
            guard state.kind == .terminalAuthorizing, state.activeAttemptId == attemptId else {
                return KioskTransition(state: state, effects: [.staleTerminalCallbackIgnored(attemptId: attemptId)])
            }
            let key = state.activeIdempotencyKey ?? attemptId
            let next = KioskState(
                kind: .faultRecovery,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: key,
                activeTenderKind: state.activeTenderKind,
                activeRequestedMinor: nil,
                lastFault: faultKind,
                failedAttemptId: attemptId,
                receiptNumber: nil
            )
            let effects: [KioskEffect] = faultKind.requiresVoidCheck
                ? [.requestVoidRecovery(attemptId: attemptId, idempotencyKey: key)]
                : []
            return KioskTransition(state: next, effects: effects)

        case .retryTender:
            guard state.kind == .faultRecovery else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "Not in faultRecovery")])
            }
            let next = KioskState(
                kind: .tendering,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [])

        case let .voidRecoveryCompleted(attemptId):
            guard state.kind == .faultRecovery, state.failedAttemptId == attemptId else {
                return KioskTransition(state: state, effects: [.staleTerminalCallbackIgnored(attemptId: attemptId)])
            }
            let next = KioskState(
                kind: .tendering,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [])

        case let .outboxReconciled(receiptNumber):
            guard state.kind == .outboxReconciling else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "Not in outboxReconciling")])
            }
            let next = KioskState(
                kind: .completed,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: state.tenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: receiptNumber
            )
            return KioskTransition(state: next, effects: [])

        case .resetToIdle:
            guard state.kind != .terminalAuthorizing else {
                return KioskTransition(state: state, effects: [.transitionRejected(reason: "Cannot reset while terminal authorizing")])
            }
            return KioskTransition(state: .idle, effects: [])
        }
    }

    private static func applyApproval(
        state: KioskState,
        attemptId: String,
        approvedMinor: Int64,
        authCode: String
    ) -> KioskTransition {
        let tender = ApprovedTender(
            attemptId: attemptId,
            idempotencyKey: state.activeIdempotencyKey ?? attemptId,
            tenderKind: state.activeTenderKind ?? .card,
            approvedMinor: max(0, approvedMinor),
            authCode: authCode
        )
        let updatedTenders = state.tenders + [tender]
        let totalAuthorized = updatedTenders.reduce(0) { $0 + $1.approvedMinor }
        let remaining = max(0, state.totals.grandTotalMinor - totalAuthorized)

        if remaining == 0 {
            let key = state.activeIdempotencyKey ?? attemptId
            let next = KioskState(
                kind: .outboxReconciling,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: updatedTenders,
                activeAttemptId: nil,
                activeIdempotencyKey: key,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            let effects: [KioskEffect] = [
                .enqueueOutboxTransaction(
                    basketId: state.basketId ?? "",
                    idempotencyKey: key,
                    totalPaidMinor: totalAuthorized
                )
            ]
            return KioskTransition(state: next, effects: effects)
        } else {
            let next = KioskState(
                kind: .tendering,
                basketId: state.basketId,
                items: state.items,
                totals: state.totals,
                pendingIntervention: nil,
                tenders: updatedTenders,
                activeAttemptId: nil,
                activeIdempotencyKey: nil,
                activeTenderKind: nil,
                activeRequestedMinor: nil,
                lastFault: nil,
                failedAttemptId: nil,
                receiptNumber: nil
            )
            return KioskTransition(state: next, effects: [])
        }
    }
}

/// Swift 6 actor providing serialized, data-race-free checkout state transitions.
public actor KioskCheckoutEngine {
    private let taxConfig: TaxConfiguration
    public private(set) var currentState: KioskState
    private var continuations: [UUID: AsyncStream<KioskTransition>.Continuation] = [:]

    public init(
        taxConfig: TaxConfiguration = TaxConfiguration(taxRateBasisPoints: 0),
        initialState: KioskState = .idle
    ) {
        self.taxConfig = taxConfig
        self.currentState = initialState
    }

    @discardableResult
    public func send(_ event: KioskEvent) -> KioskTransition {
        let transition = KioskStateReducer.reduce(
            state: currentState,
            event: event,
            taxConfig: taxConfig
        )
        currentState = transition.state
        for continuation in continuations.values {
            continuation.yield(transition)
        }
        return transition
    }

    public func transitions() -> AsyncStream<KioskTransition> {
        let id = UUID()
        return AsyncStream { continuation in
            self.continuations[id] = continuation
            continuation.onTermination = { [weak self] _ in
                Task { await self?.removeContinuation(id: id) }
            }
        }
    }

    private func removeContinuation(id: UUID) {
        continuations.removeValue(forKey: id)
    }
}
