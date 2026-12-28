package io.kioskcheckoutkit.core.scanner

import kotlinx.coroutines.channels.BufferOverflow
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
 * Thread-safe with a bounded internal buffer to prevent unbounded growth on malformed input.
 */
class HidWedgeStreamParser(private val maxBufferLength: Int = 4096) {
    private val limit = maxOf(64, maxBufferLength)
    private val lock = Any()
    private val buffer = StringBuilder()

    fun feed(chunk: String): List<String> = synchronized(lock) {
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
        if (buffer.length > limit) {
            buffer.clear()
        }
        completed
    }

    fun reset() = synchronized(lock) {
        buffer.clear()
    }
}

/**
 * Thread-safe duplicate-scan burst suppressor using per-barcode cooldown windows.
 * Guards against backward clock skew and bounds memory on 24/7 kiosks.
 */
class ScanBurstDebouncer(cooldownMs: Long = 750L) {
    private val cooldownWindowMs = maxOf(0L, cooldownMs)
    private val lock = Any()
    private val lastAcceptedByBarcode = mutableMapOf<String, Long>()

    fun shouldAccept(barcode: String, timestampMs: Long): Boolean = synchronized(lock) {
        val previous = lastAcceptedByBarcode[barcode]
        if (previous != null) {
            val delta = timestampMs - previous
            if (delta in 0 until cooldownWindowMs) {
                return false
            }
        }
        if (lastAcceptedByBarcode.size >= MAX_TRACKED_BARCODES) {
            lastAcceptedByBarcode.entries.removeIf { (_, ts) ->
                val delta = timestampMs - ts
                delta < 0L || delta >= cooldownWindowMs
            }
        }
        lastAcceptedByBarcode[barcode] = timestampMs
        true
    }

    fun reset() = synchronized(lock) {
        lastAcceptedByBarcode.clear()
    }

    companion object {
        private const val MAX_TRACKED_BARCODES = 1024
    }
}

/**
 * In-memory simulated scanner source for local testing, demos, and Compose previews.
 */
class SimulatedScannerSource(cooldownMs: Long = 750L) : ScannerSource {
    private val debouncer = ScanBurstDebouncer(cooldownMs)
    private val _scans = MutableSharedFlow<ScanEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val scans: Flow<ScanEvent> = _scans.asSharedFlow()

    fun emit(barcode: String, symbology: String = "EAN-13", timestampMs: Long): Boolean {
        if (!debouncer.shouldAccept(barcode, timestampMs)) return false
        return _scans.tryEmit(ScanEvent(barcode, symbology, timestampMs))
    }
}
