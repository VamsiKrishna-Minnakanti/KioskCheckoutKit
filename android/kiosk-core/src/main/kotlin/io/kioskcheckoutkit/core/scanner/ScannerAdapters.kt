package io.kioskcheckoutkit.core.scanner

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class ScanEvent(
    val barcode: String,
    val symbology: String = "UNKNOWN",
    val timestampMs: Long
)

/**
 * Vendor-agnostic hardware scanner stream contract for Android kiosks.
 */
interface ScannerSource {
    val scans: Flow<ScanEvent>
}

/**
 * Parses chunked USB/Bluetooth HID keyboard-wedge barcode streams framed by CR/LF.
 */
class HidWedgeStreamParser {
    private val buffer = StringBuilder()

    fun feed(chunk: String): List<String> {
        if (chunk.isEmpty()) return emptyList()
        buffer.append(chunk)
        val completed = mutableListOf<String>()

        while (true) {
            val newlineIdx = buffer.indexOfFirst { it == '\n' || it == '\r' }
            if (newlineIdx < 0) break
            val token = buffer.substring(0, newlineIdx).trim()
            var consumeEnd = newlineIdx + 1
            if (buffer[newlineIdx] == '\r' && consumeEnd < buffer.length && buffer[consumeEnd] == '\n') {
                consumeEnd += 1
            }
            buffer.delete(0, consumeEnd)
            if (token.isNotEmpty()) {
                completed.add(token)
            }
        }
        return completed
    }

    fun reset() {
        buffer.clear()
    }
}

/**
 * Thread-safe duplicate-scan burst suppressor using per-barcode cooldown windows.
 */
class ScanBurstDebouncer(private val cooldownMs: Long = 750L) {
    private val lock = Any()
    private val lastAcceptedByBarcode = mutableMapOf<String, Long>()

    fun shouldAccept(barcode: String, timestampMs: Long): Boolean = synchronized(lock) {
        val previous = lastAcceptedByBarcode[barcode]
        if (previous != null && (timestampMs - previous) < cooldownMs) {
            return false
        }
        lastAcceptedByBarcode[barcode] = timestampMs
        true
    }

    fun reset() = synchronized(lock) {
        lastAcceptedByBarcode.clear()
    }
}

/**
 * In-memory simulated scanner source for local testing, demos, and Compose previews.
 */
class SimulatedScannerSource(cooldownMs: Long = 750L) : ScannerSource {
    private val debouncer = ScanBurstDebouncer(cooldownMs)
    private val _scans = MutableSharedFlow<ScanEvent>(extraBufferCapacity = 64)
    override val scans: Flow<ScanEvent> = _scans.asSharedFlow()

    fun emit(barcode: String, symbology: String = "EAN-13", timestampMs: Long): Boolean {
        if (!debouncer.shouldAccept(barcode, timestampMs)) return false
        return _scans.tryEmit(ScanEvent(barcode, symbology, timestampMs))
    }
}
