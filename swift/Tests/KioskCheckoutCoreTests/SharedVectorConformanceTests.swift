import Foundation
import Testing
@testable import KioskCheckoutCore

private func repoRootURL(from filePath: StaticString = #filePath) -> URL {
    URL(fileURLWithPath: "\(filePath)")
        .deletingLastPathComponent() // KioskCheckoutCoreTests
        .deletingLastPathComponent() // Tests
        .deletingLastPathComponent() // swift
        .deletingLastPathComponent() // repo root
}

// MARK: - Basket & Tax Spec Decoding

private struct BasketSpecDocument: Decodable {
    let schemaVersion: String
    let vectors: [BasketVector]
}

private struct BasketVector: Decodable {
    let id: String
    let taxRateBasisPoints: Int
    let roundingMode: String
    let cashRoundingIncrementMinor: Int64
    let items: [BasketItemInput]
    let expected: BasketExpected
}

private struct BasketItemInput: Decodable {
    let sku: String
    let unitPriceMinor: Int64
    let quantity: Int
    let discountMinor: Int64
    let taxable: Bool
}

private struct BasketExpected: Decodable {
    let subtotalMinor: Int64
    let discountTotalMinor: Int64
    let taxableSubtotalMinor: Int64
    let taxTotalMinor: Int64
    let grandTotalMinor: Int64
    let cashTotalMinor: Int64
}

// MARK: - State Machine Spec Decoding

private struct StateMachineSpecDocument: Decodable {
    let schemaVersion: String
    let vectors: [StateMachineVector]
}

private struct StateMachineVector: Decodable {
    let id: String
    let description: String
    let steps: [StateMachineStep]
}

private struct StateMachineStep: Decodable {
    let event: SpecEvent
    let expectedState: String
    let expectedRemainingMinor: Int64?
    let expectedEffect: String?
}

private struct SpecEvent: Decodable {
    let type: String
    let basketId: String?
    let sku: String?
    let name: String?
    let unitPriceMinor: Int64?
    let taxable: Bool?
    let ageRestricted: Bool?
    let requiresWeightCheck: Bool?
    let attendantId: String?
    let attemptId: String?
    let idempotencyKey: String?
    let amountMinor: Int64?
    let tenderKind: String?
    let approvedMinor: Int64?
    let authCode: String?
    let receiptNumber: String?
    let faultKind: String?
}

@Suite("Shared JSON Conformance Vectors (Swift 6)")
struct SharedVectorConformanceTests {

    @Test("Basket, tax, and cash-rounding vectors match spec/basket-tax-vectors.json")
    func basketTaxVectors() throws {
        let url = repoRootURL().appendingPathComponent("spec/basket-tax-vectors.json")
        let data = try Data(contentsOf: url)
        let doc = try JSONDecoder().decode(BasketSpecDocument.self, from: data)
        #expect(!doc.vectors.isEmpty)

        for vector in doc.vectors {
            let mode: TaxRoundingMode = vector.roundingMode == "halfEven" ? .halfEven : .halfUp
            let config = TaxConfiguration(
                taxRateBasisPoints: vector.taxRateBasisPoints,
                roundingMode: mode,
                cashRoundingIncrementMinor: vector.cashRoundingIncrementMinor
            )
            let items = vector.items.map {
                BasketLineItem(
                    sku: $0.sku,
                    name: $0.sku,
                    unitPriceMinor: $0.unitPriceMinor,
                    quantity: $0.quantity,
                    discountMinor: $0.discountMinor,
                    taxable: $0.taxable
                )
            }
            let totals = BasketCalculator.calculate(items: items, taxConfig: config)
            #expect(totals.subtotalMinor == vector.expected.subtotalMinor, "Vector \(vector.id) subtotal")
            #expect(totals.discountTotalMinor == vector.expected.discountTotalMinor, "Vector \(vector.id) discount")
            #expect(totals.taxableSubtotalMinor == vector.expected.taxableSubtotalMinor, "Vector \(vector.id) taxableSubtotal")
            #expect(totals.taxTotalMinor == vector.expected.taxTotalMinor, "Vector \(vector.id) tax")
            #expect(totals.grandTotalMinor == vector.expected.grandTotalMinor, "Vector \(vector.id) grandTotal")
            #expect(totals.cashTotalMinor == vector.expected.cashTotalMinor, "Vector \(vector.id) cashTotal")
        }
    }

    @Test("State machine vectors match spec/state-machine-vectors.json")
    func stateMachineVectors() async throws {
        let url = repoRootURL().appendingPathComponent("spec/state-machine-vectors.json")
        let data = try Data(contentsOf: url)
        let doc = try JSONDecoder().decode(StateMachineSpecDocument.self, from: data)
        #expect(!doc.vectors.isEmpty)

        for vector in doc.vectors {
            let engine = KioskCheckoutEngine(taxConfig: TaxConfiguration(taxRateBasisPoints: 0))
            for (index, step) in vector.steps.enumerated() {
                let event = try mapEvent(step.event)
                let transition = await engine.send(event)
                #expect(
                    transition.state.kind.rawValue == step.expectedState,
                    "Vector \(vector.id) step \(index): expected \(step.expectedState), got \(transition.state.kind.rawValue)"
                )
                if let expectedRemaining = step.expectedRemainingMinor {
                    #expect(
                        transition.state.remainingMinor == expectedRemaining,
                        "Vector \(vector.id) step \(index): expected remaining \(expectedRemaining), got \(String(describing: transition.state.remainingMinor))"
                    )
                }
                if let expectedEffect = step.expectedEffect {
                    let effectKinds = transition.effects.map(\.kindTag)
                    #expect(
                        effectKinds.contains(expectedEffect),
                        "Vector \(vector.id) step \(index): expected effect \(expectedEffect), got \(effectKinds)"
                    )
                }
            }
        }
    }

    private func mapEvent(_ raw: SpecEvent) throws -> KioskEvent {
        switch raw.type {
        case "startSession":
            return .startSession(basketId: raw.basketId ?? "B-0")
        case "scanItem":
            return .scanItem(
                ScannedProduct(
                    sku: raw.sku ?? "",
                    name: raw.name ?? "",
                    unitPriceMinor: raw.unitPriceMinor ?? 0,
                    taxable: raw.taxable ?? false,
                    ageRestricted: raw.ageRestricted ?? false,
                    requiresWeightCheck: raw.requiresWeightCheck ?? false
                )
            )
        case "proceedToTender":
            return .proceedToTender
        case "attendantApprove":
            return .attendantApprove(attendantId: raw.attendantId ?? "ATTEND-1")
        case "beginPayment":
            let kind: TenderKind = raw.tenderKind == "cash" ? .cash : .card
            return .beginPayment(
                attemptId: raw.attemptId ?? "",
                idempotencyKey: raw.idempotencyKey ?? "",
                amountMinor: raw.amountMinor ?? 0,
                tenderKind: kind
            )
        case "terminalApproved":
            return .terminalApproved(
                attemptId: raw.attemptId ?? "",
                approvedMinor: raw.approvedMinor ?? 0,
                authCode: raw.authCode ?? ""
            )
        case "terminalPartialApproval":
            return .terminalPartialApproval(
                attemptId: raw.attemptId ?? "",
                approvedMinor: raw.approvedMinor ?? 0,
                authCode: raw.authCode ?? ""
            )
        case "terminalFault":
            let fault = TerminalFaultKind(rawValue: raw.faultKind ?? "timeout") ?? .timeout
            return .terminalFault(attemptId: raw.attemptId ?? "", faultKind: fault)
        case "retryTender":
            return .retryTender
        case "voidRecoveryCompleted":
            return .voidRecoveryCompleted(attemptId: raw.attemptId ?? "")
        case "outboxReconciled":
            return .outboxReconciled(receiptNumber: raw.receiptNumber ?? "")
        default:
            throw NSError(domain: "SpecTest", code: 1, userInfo: [NSLocalizedDescriptionKey: "Unknown event \(raw.type)"])
        }
    }
}
