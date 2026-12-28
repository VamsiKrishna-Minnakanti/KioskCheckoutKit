import Foundation

public struct ScanEvent: Sendable, Codable, Equatable {
    public let barcode: String
    public let symbology: String
    public let timestampMs: Int64

    public init(barcode: String, symbology: String = "UNKNOWN", timestampMs: Int64) {
        self.barcode = barcode
        self.symbology = symbology
        self.timestampMs = timestampMs
    }
}

/// Vendor-agnostic hardware scanner stream contract for iPadOS/iOS kiosks.
public protocol ScannerSource: Sendable {
    var scans: AsyncStream<ScanEvent> { get }
}

/// Parses chunked USB/Bluetooth HID keyboard-wedge barcode input framed by CR/LF.
public struct HIDWedgeStreamParser: Sendable {
    private let maxBufferLength: Int
    private var buffer: String = ""

    public init(maxBufferLength: Int = 4096) {
        self.maxBufferLength = max(64, maxBufferLength)
    }

    public mutating func feed(_ chunk: String) -> [String] {
        guard !chunk.isEmpty else { return [] }
        buffer.append(chunk)
        var completed: [String] = []

        while let newlineRange = buffer.rangeOfCharacter(from: .newlines) {
            let token = String(buffer[..<newlineRange.lowerBound])
                .trimmingCharacters(in: .whitespacesAndNewlines)
            buffer.removeSubrange(..<newlineRange.upperBound)
            if !token.isEmpty {
                completed.append(token)
            }
        }
        if buffer.count > maxBufferLength {
            buffer.removeAll(keepingCapacity: false)
        }
        return completed
    }

    public mutating func reset() {
        buffer.removeAll(keepingCapacity: false)
    }
}

/// Thread-safe duplicate-scan burst suppressor using per-barcode cooldown windows.
public final class ScanBurstDebouncer: @unchecked Sendable {
    private static let maxTrackedBarcodes = 1024

    private let cooldownMs: Int64
    private let lock = NSLock()
    private var lastAcceptedByBarcode: [String: Int64] = [:]

    public init(cooldownMs: Int64 = 750) {
        self.cooldownMs = max(0, cooldownMs)
    }

    public func shouldAccept(barcode: String, timestampMs: Int64) -> Bool {
        lock.withLock {
            if let previous = lastAcceptedByBarcode[barcode] {
                let (delta, overflow) = timestampMs.subtractingReportingOverflow(previous)
                if !overflow && delta >= 0 && delta < cooldownMs {
                    return false
                }
            }
            if lastAcceptedByBarcode.count >= Self.maxTrackedBarcodes {
                pruneExpiredLocked(nowMs: timestampMs)
            }
            lastAcceptedByBarcode[barcode] = timestampMs
            return true
        }
    }

    public func reset() {
        lock.withLock {
            lastAcceptedByBarcode.removeAll()
        }
    }

    private func pruneExpiredLocked(nowMs: Int64) {
        lastAcceptedByBarcode = lastAcceptedByBarcode.filter { _, ts in
            let (delta, overflow) = nowMs.subtractingReportingOverflow(ts)
            return !overflow && delta >= 0 && delta < cooldownMs
        }
    }
}

/// In-memory simulated scanner source for local testing, demos, and SwiftUI previews.
public final class SimulatedScannerSource: ScannerSource, Sendable {
    public let scans: AsyncStream<ScanEvent>
    private let continuation: AsyncStream<ScanEvent>.Continuation
    private let debouncer: ScanBurstDebouncer

    public init(cooldownMs: Int64 = 750) {
        self.debouncer = ScanBurstDebouncer(cooldownMs: cooldownMs)
        let (stream, continuation) = AsyncStream<ScanEvent>.makeStream(bufferingPolicy: .bufferingNewest(64))
        self.scans = stream
        self.continuation = continuation
    }

    deinit {
        continuation.finish()
    }

    @discardableResult
    public func emit(barcode: String, symbology: String = "EAN-13", timestampMs: Int64) -> Bool {
        guard debouncer.shouldAccept(barcode: barcode, timestampMs: timestampMs) else {
            return false
        }
        continuation.yield(ScanEvent(barcode: barcode, symbology: symbology, timestampMs: timestampMs))
        return true
    }

    public func finish() {
        continuation.finish()
    }
}
