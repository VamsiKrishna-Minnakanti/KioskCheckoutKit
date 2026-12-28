package io.kioskcheckoutkit.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.testing.TestListenableWorkerBuilder
import io.kioskcheckoutkit.android.outbox.AndroidSQLiteOutboxStore
import io.kioskcheckoutkit.android.work.OutboxReconciliationWorker
import io.kioskcheckoutkit.android.work.OutboxWorkScheduler
import io.kioskcheckoutkit.core.basket.BasketLineItem
import io.kioskcheckoutkit.core.outbox.FaultInjectingOutboxTransport
import io.kioskcheckoutkit.core.outbox.IdempotentOutbox
import io.kioskcheckoutkit.core.outbox.OfflineBasketDraft
import io.kioskcheckoutkit.core.outbox.OutboxReconciler
import io.kioskcheckoutkit.core.outbox.OutboxSubmissionResult
import io.kioskcheckoutkit.core.outbox.OutboxTransactionRecord
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SQLiteOutboxAndWorkerTest {

    @Test
    fun sqliteOutboxStorePersistsBasketsAndTransactionsAcrossReopen() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "kiosk-test-${System.nanoTime()}.db"

        val store1 = AndroidSQLiteOutboxStore(context, dbName)
        val outbox1 = IdempotentOutbox(store1)
        outbox1.saveOfflineBasket(
            OfflineBasketDraft(
                basketId = "B-SQL-AND-1",
                items = listOf(BasketLineItem("SKU-1", "Coffee", 450L, 1, 0L, false)),
                updatedAtEpochMs = 1_700_000_000_000L
            )
        )
        outbox1.enqueueAuthorizedTransaction(
            OutboxTransactionRecord(
                transactionId = "TX-AND-1",
                idempotencyKey = "KEY-AND-1",
                basketId = "B-SQL-AND-1",
                totalPaidMinor = 450L,
                authCodes = listOf("AUTH-AND-1"),
                createdAtEpochMs = 1_700_000_001_000L
            )
        )
        store1.close()

        val store2 = AndroidSQLiteOutboxStore(context, dbName)
        try {
            val outbox2 = IdempotentOutbox(store2)
            assertEquals("SKU-1", outbox2.loadOfflineBasket("B-SQL-AND-1")?.items?.first()?.sku)
            assertEquals(1, outbox2.pendingTransactions().size)
        } finally {
            store2.close()
        }
    }

    @Test
    fun reconciliationWorkerReturnsSuccessAndRetryAppropriately() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AndroidSQLiteOutboxStore(context, "kiosk-worker-${System.nanoTime()}.db")
        try {
            val outbox = IdempotentOutbox(store)
            val transport = FaultInjectingOutboxTransport()
            val reconciler = OutboxReconciler(outbox, transport)
            OutboxReconciliationWorker.reconcilerProvider = { reconciler }

            outbox.enqueueAuthorizedTransaction(
                OutboxTransactionRecord(
                    transactionId = "TX-W-1",
                    idempotencyKey = "KEY-W-1",
                    basketId = "B-W-1",
                    totalPaidMinor = 799L,
                    authCodes = listOf("AUTH-W-1"),
                    createdAtEpochMs = 1_000L
                )
            )

            // Transient failure -> Worker requests WorkManager retry
            transport.enqueueOutcome(OutboxSubmissionResult.TransientFailure("503"))
            val worker1 = TestListenableWorkerBuilder<OutboxReconciliationWorker>(context).build()
            assertEquals(ListenableWorker.Result.retry(), worker1.doWork())

            // Next run after due time -> Accepted -> Worker returns success
            transport.enqueueOutcome(OutboxSubmissionResult.Accepted("RCPT-W-1"))
            OutboxReconciliationWorker.clockMs = { Long.MAX_VALUE / 2 }
            val worker2 = TestListenableWorkerBuilder<OutboxReconciliationWorker>(context).build()
            assertEquals(ListenableWorker.Result.success(), worker2.doWork())
            assertTrue(outbox.pendingTransactions().isEmpty())
        } finally {
            OutboxReconciliationWorker.reconcilerProvider = null
            OutboxReconciliationWorker.clockMs = System::currentTimeMillis
            store.close()
        }
    }

    @Test
    fun workSchedulerBuildsConnectedNetworkRequest() {
        val request = OutboxWorkScheduler.buildOneTimeRequest()
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
    }
}
