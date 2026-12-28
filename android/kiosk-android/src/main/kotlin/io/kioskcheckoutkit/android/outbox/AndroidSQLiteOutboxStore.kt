package io.kioskcheckoutkit.android.outbox

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.kioskcheckoutkit.core.outbox.OfflineBasketDraft
import io.kioskcheckoutkit.core.outbox.OutboxSnapshot
import io.kioskcheckoutkit.core.outbox.OutboxStore
import io.kioskcheckoutkit.core.outbox.OutboxTransactionRecord
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * WAL-mode Android SQLite [OutboxStore] with normalized per-row tables (`baskets` and `transactions`),
 * `PRAGMA synchronous=FULL`, atomic `BEGIN IMMEDIATE` (`beginTransactionNonExclusive`) updates,
 * and synchronized close protection on [ioDispatcher].
 */
class AndroidSQLiteOutboxStore(
    context: Context,
    databaseName: String = DEFAULT_DB_NAME,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : OutboxStore, AutoCloseable {

    private val dbLock = ReentrantLock()
    @Volatile
    private var closed = false

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
    }

    private val helper = object : SQLiteOpenHelper(
        context.applicationContext ?: context,
        databaseName,
        null,
        DB_VERSION
    ) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.rawQuery("PRAGMA synchronous=FULL", null).use { }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_BASKETS (
                    basket_id TEXT PRIMARY KEY,
                    payload TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_TRANSACTIONS (
                    idempotency_key TEXT PRIMARY KEY,
                    payload TEXT NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    override suspend fun read(): OutboxSnapshot = withContext(ioDispatcher) {
        dbLock.withLock {
            check(!closed) { "AndroidSQLiteOutboxStore is closed" }
            readSnapshotLocked(helper.readableDatabase)
        }
    }

    override suspend fun <T> update(transform: (OutboxSnapshot) -> Pair<OutboxSnapshot, T>): T =
        withContext(ioDispatcher) {
            dbLock.withLock {
                check(!closed) { "AndroidSQLiteOutboxStore is closed" }
                val db = helper.writableDatabase
                db.beginTransactionNonExclusive()
                try {
                    val current = readSnapshotLocked(db)
                    val (updated, result) = transform(current)
                    writeSnapshotLocked(db, updated)
                    db.setTransactionSuccessful()
                    result
                } finally {
                    db.endTransaction()
                }
            }
        }

    private fun readSnapshotLocked(db: SQLiteDatabase): OutboxSnapshot {
        val baskets = mutableMapOf<String, OfflineBasketDraft>()
        db.rawQuery("SELECT basket_id, payload FROM $TABLE_BASKETS", null).use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.getString(0)
                val payload = cursor.getString(1)
                baskets[key] = json.decodeFromString(payload)
            }
        }
        val transactions = mutableMapOf<String, OutboxTransactionRecord>()
        db.rawQuery("SELECT idempotency_key, payload FROM $TABLE_TRANSACTIONS", null).use { cursor ->
            while (cursor.moveToNext()) {
                val key = cursor.getString(0)
                val payload = cursor.getString(1)
                transactions[key] = json.decodeFromString(payload)
            }
        }
        return OutboxSnapshot(schemaVersion = 2, baskets = baskets, transactions = transactions)
    }

    private fun writeSnapshotLocked(db: SQLiteDatabase, snapshot: OutboxSnapshot) {
        db.delete(TABLE_BASKETS, null, null)
        for ((key, draft) in snapshot.baskets) {
            val values = ContentValues().apply {
                put("basket_id", key)
                put("payload", json.encodeToString(draft))
            }
            db.insertWithOnConflict(TABLE_BASKETS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
        db.delete(TABLE_TRANSACTIONS, null, null)
        for ((key, record) in snapshot.transactions) {
            val values = ContentValues().apply {
                put("idempotency_key", key)
                put("payload", json.encodeToString(record))
            }
            db.insertWithOnConflict(TABLE_TRANSACTIONS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun close() {
        dbLock.withLock {
            if (!closed) {
                closed = true
                helper.close()
            }
        }
    }

    companion object {
        const val DEFAULT_DB_NAME = "kiosk_checkout_outbox.db"
        private const val DB_VERSION = 2
        private const val TABLE_BASKETS = "baskets"
        private const val TABLE_TRANSACTIONS = "transactions"
    }
}
