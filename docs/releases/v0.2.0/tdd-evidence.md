# KioskCheckoutKit v0.2.0 — TDD Evidence Report

## 1. Scope & User Journeys

1. **Deterministic Outbox Reconciliation & Backoff (`spec/reconciliation-vectors.json`):**
   - Immediate acceptance (`200 OK`) and idempotent replay (`AlreadyReconciled`) settle records to `reconciled`.
   - Transient failures (`503`, socket timeouts) increment `attemptCount` and schedule exponential backoff (`baseDelayMs * 2^(attempt-1)` capped at `maxDelayMs`).
   - Exhausted retries (`attemptCount >= maxAttempts`) and permanent `4xx` rejections quarantine records to `deadLetter` without blocking subsequent transactions.
2. **Normalized SQLite WAL Persistence (Zero External Dependencies):**
   - **Swift 6 (`SQLiteOutboxStore`):** System `SQLite3` in `WAL` mode with `PRAGMA synchronous=FULL`, `sqlite3_busy_timeout(5000)`, normalized `baskets` + `transactions` tables, atomic `BEGIN IMMEDIATE` updates, and iOS `SQLITE_OPEN_FILEPROTECTION_COMPLETEUNTILFIRSTUSERAUTHENTICATION`.
   - **Android (`AndroidSQLiteOutboxStore`):** `SQLiteOpenHelper` in WAL mode with `PRAGMA synchronous=FULL`, normalized `baskets` + `transactions` tables (avoiding Android's 2 MB `CursorWindow` single-row cap), `beginTransactionNonExclusive()`, and `ReentrantLock`-synchronized `close()`.
3. **Background Reconciliation Workers:**
   - **Android (`OutboxReconciliationWorker` + `OutboxWorkScheduler`):** `CoroutineWorker` with `NetworkType.CONNECTED` constraints, exponential backoff, `ExistingWorkPolicy.APPEND_OR_REPLACE`, and explicit `CancellationException` rethrow.
   - **iOS/iPadOS (`BackgroundReconciliationScheduler`):** `BGProcessingTask` adapter with `OSAllocatedUnfairLock` once-only completion guard.

## 2. RED -> GREEN Verification Summary

| Module | RED Gate Evidence | GREEN Validation Command | Result |
|---|---|---|---|
| **Swift 6 (`KioskCheckoutCore`)** | Commit `367cb80`: compile-time RED (`cannot find 'OutboxReconciler' / 'SQLiteOutboxStore'`) | `swift test --enable-swift-testing -Xswiftc -F ...` | PASS (9/9 tests in 4 suites, `0.014s`) |
| **Kotlin Core (`:kiosk-core`)** | Commit `605ef8d`: compile-time RED (`Unresolved reference 'OutboxSubmissionResult'`) | `./gradlew :kiosk-core:test` | PASS (all 5 shared reconciliation vectors + due-time skip test) |
| **Android (`:kiosk-android`)** | Commit `166016f`: compile-time RED (`Unresolved reference 'OutboxReconciliationWorker'`) | `./gradlew :kiosk-android:testDebugUnitTest` (Robolectric SDK 34) | PASS (SQLite WAL reopen + `TestListenableWorkerBuilder` retry/success + `NetworkType.CONNECTED`) |

## 3. Code Review & Hardening

- **`swift-reviewer`:** Resolved all CRITICAL/HIGH findings in commit `b5417da` (single-flight `OutboxReconciler`, atomic `recordTransientFailureOrQuarantine`, normalized SQLite WAL tables, `sqlite3_busy_timeout`, `sqlite3_close_v2`, nil-column throw, `Task.checkCancellation()`, and `BGProcessingTask` once-only completion gate).
- **`kotlin-reviewer`:** Resolved all HIGH findings (atomic `OutboxStore.update` matching Swift, normalized per-row SQLite WAL tables with `PRAGMA synchronous=FULL`, `dbLock` close guard, `CancellationException` rethrow in both `OutboxReconciler` and `OutboxReconciliationWorker`, per-record exception isolation, and `ExistingWorkPolicy.APPEND_OR_REPLACE`).
