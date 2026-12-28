import Foundation
import Testing
@testable import KioskCheckoutCore

@Suite("Swift 6 Actor Concurrency & Race Immunity")
struct ConcurrencyRaceTests {

    @Test("Concurrent burst scans and duplicate payment attempts never corrupt state")
    func concurrentBurstScansAndDuplicateSubmissions() async {
        let engine = KioskCheckoutEngine(taxConfig: TaxConfiguration(taxRateBasisPoints: 0))
        _ = await engine.send(.startSession(basketId: "B-RACE"))
        _ = await engine.send(.scanItem(ScannedProduct(sku: "SKU-BASE", name: "Item", unitPriceMinor: 500)))
        _ = await engine.send(.proceedToTender)
        _ = await engine.send(.beginPayment(attemptId: "ATT-PRIMARY", idempotencyKey: "KEY-PRIMARY", amountMinor: 500, tenderKind: .card))

        // Fire 20 concurrent scans, duplicate payment submissions, and stale terminal callbacks
        await withTaskGroup(of: Void.self) { group in
            for i in 0..<20 {
                group.addTask {
                    _ = await engine.send(.scanItem(ScannedProduct(sku: "BURST-\(i)", name: "Burst", unitPriceMinor: 100)))
                }
                group.addTask {
                    _ = await engine.send(.beginPayment(attemptId: "DUP-\(i)", idempotencyKey: "KDUP-\(i)", amountMinor: 500, tenderKind: .card))
                }
                group.addTask {
                    _ = await engine.send(.terminalApproved(attemptId: "STALE-\(i)", approvedMinor: 500, authCode: "GHOST"))
                }
            }
        }

        let currentState = await engine.currentState
        #expect(currentState.kind == .terminalAuthorizing)
        #expect(currentState.remainingMinor == 500)

        let finalTransition = await engine.send(.terminalApproved(attemptId: "ATT-PRIMARY", approvedMinor: 500, authCode: "REAL-AUTH"))
        #expect(finalTransition.state.kind == .outboxReconciling)
        #expect(finalTransition.state.remainingMinor == 0)
    }
}
