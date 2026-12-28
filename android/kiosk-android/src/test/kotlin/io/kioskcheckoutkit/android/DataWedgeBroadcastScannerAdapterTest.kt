package io.kioskcheckoutkit.android

import android.content.Intent
import io.kioskcheckoutkit.android.controller.KioskCheckoutController
import io.kioskcheckoutkit.android.scanner.DataWedgeBroadcastScannerAdapter
import io.kioskcheckoutkit.android.scanner.DataWedgeIntentContract
import io.kioskcheckoutkit.core.basket.TaxConfiguration
import io.kioskcheckoutkit.core.statemachine.KioskCheckoutEngine
import io.kioskcheckoutkit.core.statemachine.KioskEvent
import io.kioskcheckoutkit.core.statemachine.KioskStateKind
import io.kioskcheckoutkit.core.statemachine.ScannedProduct
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataWedgeBroadcastScannerAdapterTest {

    @Test
    fun extractsPublicDataWedgeIntentAndDebouncesRapidDuplicates() = runTest {
        var nowMs = 5_000L
        val adapter = DataWedgeBroadcastScannerAdapter(
            action = "io.kioskcheckoutkit.SCAN",
            cooldownMs = 750L,
            clockMs = { nowMs }
        )

        val intent = Intent("io.kioskcheckoutkit.SCAN").apply {
            putExtra(DataWedgeIntentContract.EXTRA_DATA_STRING, "049000042566")
            putExtra(DataWedgeIntentContract.EXTRA_LABEL_TYPE, "LABEL-TYPE-UPCA")
        }

        val collected = mutableListOf<String>()
        val job = launch {
            collected.add(adapter.scans.first().barcode)
        }
        testScheduler.runCurrent()

        assertTrue(adapter.handleIntent(intent))
        nowMs += 100L
        assertFalse(adapter.handleIntent(intent))
        nowMs += 700L
        assertTrue(adapter.handleIntent(intent))

        job.join()
        assertEquals(listOf("049000042566"), collected)
    }

    @Test
    fun ignoresIntentWithoutBarcodeExtra() {
        val adapter = DataWedgeBroadcastScannerAdapter(action = "io.kioskcheckoutkit.SCAN")
        assertFalse(adapter.handleIntent(Intent("io.kioskcheckoutkit.SCAN")))
        assertFalse(adapter.handleIntent(Intent("io.kioskcheckoutkit.OTHER")))
    }

    @Test
    fun controllerExposesComposeReadyStateFlow() = runTest {
        val engine = KioskCheckoutEngine(TaxConfiguration(taxRateBasisPoints = 0))
        val controller = KioskCheckoutController(engine)

        assertEquals(KioskStateKind.IDLE, controller.state.value.kind)
        controller.dispatch(KioskEvent.StartSession("B-ANDROID-1"))
        controller.dispatch(KioskEvent.ScanItem(ScannedProduct("SKU-A", "Juice", 399L, taxable = false)))

        assertEquals(KioskStateKind.SCANNING, controller.state.value.kind)
        assertEquals(399L, controller.state.value.totals.grandTotalMinor)
    }
}
