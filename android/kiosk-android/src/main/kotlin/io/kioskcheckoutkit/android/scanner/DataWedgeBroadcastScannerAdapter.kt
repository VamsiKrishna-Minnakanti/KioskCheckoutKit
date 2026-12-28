package io.kioskcheckoutkit.android.scanner

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import io.kioskcheckoutkit.core.scanner.ScanBurstDebouncer
import io.kioskcheckoutkit.core.scanner.ScanEvent
import io.kioskcheckoutkit.core.scanner.ScannerSource
import kotlinx.coroutines.channels.BufferOverflow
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
 * with monotonic-clock duplicate-scan burst cooldown suppression and thread-safe lifecycle.
 */
class DataWedgeBroadcastScannerAdapter(
    private val action: String,
    cooldownMs: Long = 750L,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime
) : ScannerSource {

    init {
        require(action.isNotBlank()) { "Broadcast action must not be blank" }
    }

    private val debouncer = ScanBurstDebouncer(cooldownMs)
    private val _scans = MutableSharedFlow<ScanEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val scans: Flow<ScanEvent> = _scans.asSharedFlow()

    private val lifecycleLock = Any()
    private var registeredReceiver: BroadcastReceiver? = null
    private var registeredContext: Context? = null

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
     * Registers a dynamic BroadcastReceiver on `context.applicationContext` for [action].
     *
     * - On Android 13+ (API 33+), defaults to [Context.RECEIVER_NOT_EXPORTED]; pass `exported = true`
     *   only when receiving cross-process broadcasts from an enterprise scanner service.
     * - Pass [senderPermission] (ideally a signature-level permission) to restrict which senders can
     *   deliver scan intents, especially on API 26-32 where `RECEIVER_NOT_EXPORTED` is unavailable.
     */
    fun register(
        context: Context,
        exported: Boolean = false,
        senderPermission: String? = null
    ) = synchronized(lifecycleLock) {
        if (registeredReceiver != null) return
        val appContext = context.applicationContext ?: context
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
            appContext.registerReceiver(receiver, filter, senderPermission, null, flags)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter, senderPermission, null)
        }
        registeredReceiver = receiver
        registeredContext = appContext
    }

    fun unregister(): Unit = synchronized(lifecycleLock) {
        val receiver = registeredReceiver ?: return
        val appContext = registeredContext
        try {
            appContext?.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Receiver already unregistered by OS or lifecycle teardown
        } finally {
            registeredReceiver = null
            registeredContext = null
        }
        Unit
    }
}
