package io.kioskcheckoutkit.android.scanner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import io.kioskcheckoutkit.core.scanner.ScanBurstDebouncer
import io.kioskcheckoutkit.core.scanner.ScanEvent
import io.kioskcheckoutkit.core.scanner.ScannerSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Public Zebra DataWedge Intent extra keys (openly documented DataWedge Intent Output API).
 * Zero proprietary SDK binaries required.
 */
object DataWedgeIntentContract {
    const val EXTRA_DATA_STRING = "com.symbol.datawedge.data_string"
    const val EXTRA_LABEL_TYPE = "com.symbol.datawedge.label_type"
    const val DEFAULT_SYMBOLOGY = "UNKNOWN"
}

/**
 * Clean-room Android BroadcastReceiver adapter for DataWedge-style hardware barcode scanners
 * with built-in duplicate-scan burst cooldown suppression.
 */
class DataWedgeBroadcastScannerAdapter(
    private val action: String,
    cooldownMs: Long = 750L,
    private val clockMs: () -> Long = System::currentTimeMillis
) : ScannerSource {

    private val debouncer = ScanBurstDebouncer(cooldownMs)
    private val _scans = MutableSharedFlow<ScanEvent>(extraBufferCapacity = 64)
    override val scans: Flow<ScanEvent> = _scans.asSharedFlow()

    private var registeredReceiver: BroadcastReceiver? = null

    fun handleIntent(intent: Intent): Boolean {
        if (intent.action != action) return false
        val barcode = intent.getStringExtra(DataWedgeIntentContract.EXTRA_DATA_STRING)
            ?.trim()
            .orEmpty()
        if (barcode.isEmpty()) return false

        val timestamp = clockMs()
        if (!debouncer.shouldAccept(barcode, timestamp)) return false

        val symbology = intent.getStringExtra(DataWedgeIntentContract.EXTRA_LABEL_TYPE)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DataWedgeIntentContract.DEFAULT_SYMBOLOGY

        return _scans.tryEmit(
            ScanEvent(
                barcode = barcode,
                symbology = symbology,
                timestampMs = timestamp
            )
        )
    }

    /**
     * Registers a dynamic BroadcastReceiver for [action].
     * Defaults to [Context.RECEIVER_NOT_EXPORTED] on Android 13+; set [exported] = true
     * only when receiving cross-process broadcasts from an enterprise scanner service.
     */
    fun register(context: Context, exported: Boolean = false) {
        if (registeredReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent != null) {
                    handleIntent(intent)
                }
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val flags = if (exported) Context.RECEIVER_EXPORTED else Context.RECEIVER_NOT_EXPORTED
            context.registerReceiver(receiver, filter, flags)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        registeredReceiver = receiver
    }

    fun unregister(context: Context) {
        val receiver = registeredReceiver ?: return
        try {
            context.unregisterReceiver(receiver)
        } finally {
            registeredReceiver = null
        }
    }
}
