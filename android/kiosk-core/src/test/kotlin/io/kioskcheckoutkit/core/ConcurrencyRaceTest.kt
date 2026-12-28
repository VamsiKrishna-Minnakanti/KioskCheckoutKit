package io.kioskcheckoutkit.core

import io.kioskcheckoutkit.core.basket.TaxConfiguration
import io.kioskcheckoutkit.core.statemachine.KioskCheckoutEngine
import io.kioskcheckoutkit.core.statemachine.KioskEvent
import io.kioskcheckoutkit.core.statemachine.KioskStateKind
import io.kioskcheckoutkit.core.statemachine.ScannedProduct
import io.kioskcheckoutkit.core.statemachine.TenderKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

class ConcurrencyRaceTest {

    @Test
    fun concurrentBurstScansAndDuplicateSubmissionsNeverCorruptTenderState() = runBlocking {
        val engine = KioskCheckoutEngine(taxConfig = TaxConfiguration(taxRateBasisPoints = 0))
        engine.send(KioskEvent.StartSession("B-RACE"))
        engine.send(KioskEvent.ScanItem(ScannedProduct("SKU-BASE", "Item", 500L)))
        engine.send(KioskEvent.ProceedToTender)
        engine.send(KioskEvent.BeginPayment("ATT-PRIMARY", "KEY-PRIMARY", 500L, TenderKind.CARD))

        val jobs = (0 until 20).flatMap { i ->
            listOf(
                async(Dispatchers.Default) {
                    engine.send(KioskEvent.ScanItem(ScannedProduct("BURST-$i", "Burst", 100L)))
                },
                async(Dispatchers.Default) {
                    engine.send(KioskEvent.BeginPayment("DUP-$i", "KDUP-$i", 500L, TenderKind.CARD))
                },
                async(Dispatchers.Default) {
                    engine.send(KioskEvent.TerminalApproved("STALE-$i", 500L, "GHOST"))
                }
            )
        }
        jobs.awaitAll()

        assertEquals(KioskStateKind.TERMINAL_AUTHORIZING, engine.state.value.kind)
        assertEquals(500L, engine.state.value.remainingMinor)

        val finalTransition = engine.send(KioskEvent.TerminalApproved("ATT-PRIMARY", 500L, "REAL-AUTH"))
        assertEquals(KioskStateKind.OUTBOX_RECONCILING, finalTransition.state.kind)
        assertEquals(0L, finalTransition.state.remainingMinor)
    }
}
