# KioskCheckoutKit v0.1.0 — TDD Evidence Report

## 1. Scope & User Journeys

Journeys derived from the approved `v0.1.0` cross-platform kiosk architecture:

1. **Deterministic Checkout Lifecycle:** Idle -> Scanning -> InterventionRequired (age/weight attendant gate) -> Tendering -> TerminalAuthorizing -> OutboxReconciling -> Completed.
2. **Split Tender & Fault Recovery:** Partial approvals preserve authorized tenders and remaining balance; timeout / cable disconnect / BLE disconnect / network drop after auth transition to `FaultRecovery` with idempotent void support.
3. **Race Immunity:** Rapid laser barcode bursts, duplicate payment submissions, and stale terminal callbacks never corrupt tender state across concurrent Swift 6 `TaskGroup` and Kotlin `Dispatchers.Default` stress tests.
4. **Hardware Scanner Ingestion:** Fragmented CR/LF HID wedge streams and Android DataWedge Broadcast Intents assemble cleanly and suppress duplicate bursts within the cooldown window.
5. **Offline Basket vs. Online Auth Invariant:** Offline basket drafts persist locally during scanning; outbox transaction commits require non-blank terminal `authCodes` for positive totals and deduplicate atomically by `idempotencyKey`.

## 2. RED -> GREEN Verification Summary

| Module | RED Gate Evidence | GREEN Validation Command | Result |
|---|---|---|---|
| **Swift 6 Core (`KioskCheckoutCore`)** | Commit `92f5761`: compile-time RED (`cannot find type 'KioskEvent' in scope`) | `swift test --enable-swift-testing -Xswiftc -F ...` | PASS (6/6 tests in 3 suites, `0.004s`) |
| **Kotlin Core (`:kiosk-core`)** | Commit `8645def`: compile-time RED (`Unresolved reference 'KioskEvent'`) | `./gradlew :kiosk-core:test` | PASS (all shared spec vectors, simulator, outbox, 60-way race test) |
| **Android Adapter (`:kiosk-android`)** | Commit `76970f5`: compile-time RED (`Unresolved reference 'DataWedgeBroadcastScannerAdapter'`) | `./gradlew :kiosk-android:testDebugUnitTest` (Robolectric SDK 34) | PASS (3/3 tests) |

## 3. Code Review & Hardening

- **`swift-reviewer`:** Resolved all CRITICAL and HIGH findings in commit `46271aa` (`AsyncStream.makeStream`, atomic `OutboxStore.update` eliminating actor-reentrancy lost updates, 128-bit `multipliedFullWidth` tax arithmetic, `resetToIdle` / `beginPayment` financial guards, `deinit` stream termination, and monotonic sequence ordering in `KioskCheckoutStore`).
- **`kotlin-reviewer`:** Resolved all HIGH findings across `:kiosk-core` and `:kiosk-android` (`BigInteger` overflow-safe tax math, `@SerialName` cross-platform JSON parity with Swift, `Dispatchers.IO` + `fd.sync()` + `ATOMIC_MOVE` fallback in `FileOutboxStore`, monotonic `SystemClock.elapsedRealtime` clock, and thread-safe `BroadcastReceiver` lifecycle with `senderPermission` guard).
