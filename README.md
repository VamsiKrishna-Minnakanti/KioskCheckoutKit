# KioskCheckoutKit

**Deterministic, race-free self-checkout & kiosk transaction primitives for Android Enterprise (Kotlin / Coroutines / Jetpack Compose) and iPadOS / iOS (Swift 6 / Actors / SwiftUI).**

`KioskCheckoutKit` is a 100% clean-room, vendor-agnostic open-source reference library designed for mission-critical retail self-checkout, assisted POS, and regulated commerce kiosks — where laser barcode bursts, payment terminal timeouts, cable/BLE disconnects, partial approvals, and network drops must never corrupt tender state or create duplicate charges.

---

## Architecture & State Machine

Both Kotlin (`kiosk-core`) and Swift 6 (`KioskCheckoutCore`) implement the exact same pure reducer and verify parity against shared JSON conformance suites in [`spec/`](spec/).

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Scanning : StartSession
    Scanning --> InterventionRequired : ScanItem (age / weight gate)
    InterventionRequired --> Scanning : AttendantApprove / AttendantReject
    Scanning --> Tendering : ProceedToTender
    Tendering --> TerminalAuthorizing : BeginPayment
    TerminalAuthorizing --> Tendering : TerminalPartialApproval (remaining > 0)
    TerminalAuthorizing --> OutboxReconciling : TerminalApproved (remaining == 0)
    TerminalAuthorizing --> FaultRecovery : TerminalFault (timeout / disconnect / drop)
    FaultRecovery --> Tendering : RetryTender / VoidRecoveryCompleted
    OutboxReconciling --> Completed : OutboxReconciled (receiptNumber)
    Completed --> Idle : ResetToIdle
```

### Core Guarantees (`v0.1.0`)

1. **Race-Free Checkout State Machine (Swift 6 `actor` + Kotlin `Mutex`/`StateFlow`):**
   - Ignores laser barcode bursts once checkout enters `Tendering` / `TerminalAuthorizing` (`scanIgnored`).
   - Blocks duplicate payment submissions while a terminal call is in flight (`duplicateSubmissionBlocked`).
   - Ignores late/stale terminal callbacks from timed-out attempts (`staleTerminalCallbackIgnored`).
   - Refuses `ResetToIdle` while funds are authorized, outbox reconciliation is pending, or void recovery is unresolved.
2. **Hardware Scanner Stream Adapters:**
   - **Android (`kiosk-android`):** Clean-room `DataWedgeBroadcastScannerAdapter` using public Zebra DataWedge Intent extra keys (`com.symbol.datawedge.data_string`, `com.symbol.datawedge.label_type`), monotonic-clock duplicate burst suppression, API 33+ `RECEIVER_NOT_EXPORTED` default, and optional sender permission guard.
   - **Cross-Platform HID Wedge:** Chunked CR/LF keyboard-wedge parser (`HIDWedgeStreamParser` / `HidWedgeStreamParser`) with bounded buffer + per-barcode cooldown debouncer.
3. **Fault-Injecting Payment Terminal Simulator:**
   - Vendor-agnostic `PaymentTerminalDriver` protocol/interface with zero proprietary SDK binaries.
   - Built-in `FaultInjectingTerminalSimulator` for instant local testing of:
     - `Approved`
     - `PartialApproval` (split tender)
     - `Timeout` (with void check)
     - `CableDisconnected` / `BleDisconnected`
     - `NetworkDropAfterAuth`
     - `IdempotentVoid` recovery
4. **Deterministic Minor-Unit Basket Engine & Idempotent Outbox:**
   - 64-bit integer minor units (`Int64` / `Long`) with overflow-safe 128-bit / `BigInteger` tax computation (`halfUp` & `halfEven`) and cash-only rounding (e.g., Canada 5-cent Swedish rounding).
   - `IdempotentOutbox` strictly distinguishes **offline basket persistence** (allowed offline during scanning) from **online/terminal-authorized transaction reconciliation** (requires non-blank terminal `authCodes` and deduplicates by `idempotencyKey` with crash-safe atomic JSON writes).

---

## 60-Second Quickstart

### Swift 6 (iPadOS / iOS / macOS)

Add `KioskCheckoutKit` via Swift Package Manager (`Package.swift`):

```swift
import KioskCheckoutCore

let engine = KioskCheckoutEngine(taxConfig: TaxConfiguration(taxRateBasisPoints: 825))
let terminal = FaultInjectingTerminalSimulator(defaultOutcome: .partialApproval(approvedMinor: 300, authCode: "PART-01"))

await engine.send(.startSession(basketId: "KIOSK-01"))
await engine.send(.scanItem(ScannedProduct(sku: "SKU-COFFEE", name: "Coffee", unitPriceMinor: 500, taxable: false)))
await engine.send(.proceedToTender)
await engine.send(.beginPayment(attemptId: "ATT-1", idempotencyKey: "KEY-1", amountMinor: 500, tenderKind: .card))

let result = await terminal.authorize(
    TerminalAuthorizationRequest(attemptId: "ATT-1", idempotencyKey: "KEY-1", amountMinor: 500)
)
if case let .partialApproval(attemptId, approvedMinor, authCode) = result {
    let transition = await engine.send(.terminalPartialApproval(attemptId: attemptId, approvedMinor: approvedMinor, authCode: authCode))
    print(transition.state.kind, transition.state.remainingMinor ?? 0) // tendering, 200
}
```

Run Swift tests locally:

```bash
# With Xcode installed:
swift test

# On macOS with Command Line Tools only (no Xcode.app):
swift test --enable-swift-testing \
  -Xswiftc -F -Xswiftc /Library/Developer/CommandLineTools/Library/Developer/Frameworks \
  -Xlinker -F -Xlinker /Library/Developer/CommandLineTools/Library/Developer/Frameworks \
  -Xlinker -rpath -Xlinker /Library/Developer/CommandLineTools/Library/Developer/Frameworks \
  -Xlinker -rpath -Xlinker /Library/Developer/CommandLineTools/Library/Developer/usr/lib
```

### Kotlin & Android Enterprise

```kotlin
import io.kioskcheckoutkit.core.basket.TaxConfiguration
import io.kioskcheckoutkit.core.payment.*
import io.kioskcheckoutkit.core.statemachine.*

val engine = KioskCheckoutEngine(TaxConfiguration(taxRateBasisPoints = 825))
val terminal = FaultInjectingTerminalSimulator(
    defaultOutcome = SimulatedTerminalOutcome.PartialApproval(approvedMinor = 300L, authCode = "PART-01")
)

engine.send(KioskEvent.StartSession("KIOSK-01"))
engine.send(KioskEvent.ScanItem(ScannedProduct("SKU-COFFEE", "Coffee", 500L, taxable = false)))
engine.send(KioskEvent.ProceedToTender)
engine.send(KioskEvent.BeginPayment("ATT-1", "KEY-1", 500L, TenderKind.CARD))

val result = terminal.authorize(TerminalAuthorizationRequest("ATT-1", "KEY-1", 500L))
if (result is TerminalAuthorizationResult.PartialApproval) {
    val transition = engine.send(
        KioskEvent.TerminalPartialApproval(result.attemptId, result.approvedMinor, result.authCode)
    )
    println("${transition.state.kind} remaining=${transition.state.remainingMinor}") // TENDERING remaining=200
}
```

Run Kotlin Core & Android Robolectric tests locally:

```bash
cd android
./gradlew :kiosk-core:test :kiosk-android:testDebugUnitTest
```

---

## Repository Layout

| Path | Description |
|---|---|
| `spec/` | Shared JSON conformance vectors (`state-machine-vectors.json`, `basket-tax-vectors.json`) verified by both Swift and Kotlin |
| `Package.swift` + `swift/Sources/KioskCheckoutCore` | Pure Swift 6 + Foundation core (`actor` engine, HID wedge, fault simulator, atomic outbox) |
| `swift/Sources/KioskCheckoutSwiftUI` | Thin `@MainActor @Observable` SwiftUI state holder (`KioskCheckoutStore`) |
| `android/kiosk-core` | Pure Kotlin JVM + Coroutines/Flow core (`Mutex` engine, HID wedge, fault simulator, `Dispatchers.IO` atomic outbox) |
| `android/kiosk-android` | Android Library with `DataWedgeBroadcastScannerAdapter` and Compose-ready `KioskCheckoutController` |
| `.github/workflows/ci.yml` | Dual CI running macOS Xcode Swift 6 tests and Ubuntu Android/Kotlin Gradle tests |

---

## Roadmap (`v0.1.0` -> `v1.0.0`)

- **`v0.1.0` (Released):** Deterministic state machine, shared JSON conformance suite, HID wedge + DataWedge BroadcastReceiver adapters, fault-injecting payment simulator, minor-unit basket/tax/cash-rounding engine, crash-safe idempotent outbox.
- **`v0.2.0` (Current):** Shared reconciliation conformance vectors (`spec/reconciliation-vectors.json`), `OutboxReconciler` with exponential backoff & poison-pill dead-letter quarantine, normalized WAL-mode SQLite outbox stores (`SQLite3` in Swift, `AndroidSQLiteOutboxStore` on Android), `WorkManager` `OutboxReconciliationWorker`, and iOS `BGProcessingTask` `BackgroundReconciliationScheduler`.
- **`v0.3.0`:** Jetpack Compose & SwiftUI reference kiosk demo apps with live fault-injection debug drawer.
- **`v1.0.0`:** Production telemetry hooks, structured audit-log export, and published Maven Central + Swift Package Registry releases.

---

## License

MIT License — see [`LICENSE`](LICENSE).
