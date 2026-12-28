# Contributing to KioskCheckoutKit

Thank you for your interest in contributing to **KioskCheckoutKit**.

## Core Engineering Principles

1. **100% Clean-Room & Vendor-Agnostic:** All code must use only public OS APIs and open specifications. Do not submit proprietary payment terminal SDKs, confidential hardware binaries, or employer-specific logic.
2. **Equal Cross-Platform Parity (Swift + Kotlin):** Any change to state-machine transitions, basket/tax arithmetic, or fault-recovery semantics must be defined first in `spec/*.json` and verified by both `swift test` and `./gradlew check`.
3. **Deterministic & Race-Free:** State transitions must remain pure and serialized (`actor` in Swift 6, `Mutex` + `StateFlow` in Kotlin). All monetary calculations must use 64-bit minor-unit integers (`Int64` / `Long`).
4. **Test-Driven Changes:** Include unit and concurrency tests for every bug fix or feature.

## Local Verification

```bash
# Swift 6 Core (macOS CLT or Xcode)
swift test

# Kotlin Core & Android Adapter (JDK 17/21)
cd android && ./gradlew check
```
