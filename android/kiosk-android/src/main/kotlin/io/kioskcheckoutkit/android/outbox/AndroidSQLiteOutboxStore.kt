package io.kioskcheckoutkit.android.outbox

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.kioskcheckoutkit.core.outbox.OutboxSnapshot
import io.kioskcheckoutkit.core.outbox.OutboxStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * WAL-mode Android SQLite [OutboxStore] executing all database I/O on [ioDispatcher]
 * inside explicit SQLite transactions.
 */
class AndroidSQLiteOutboxStore(
    context: Context,
    databaseName: String = DEFAULT_DB_NAME,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : OutboxStore, AutoCloseable {

    private val mutex = Mutex()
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
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_STATE (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    payload TEXT NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    override suspend fun read(): OutboxSnapshot = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.readableDatabase
            db.rawQuery("SELECT payload FROM $TABLE_STATE WHERE id = 1", null).use { cursor ->
                if (cursor.moveToFirst()) {
                    val raw = cursor.getString(0)
                    json.decodeFromString(raw)
                } else {
                    OutboxSnapshot()
                }
            }
        }
    }

    override suspend fun write(snapshot: OutboxSnapshot): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val payload = json.encodeToString(snapshot)
            db.beginTransaction()
            try {
                val values = ContentValues().apply {
                    put("id", 1)
                    put("payload", payload)
                }
                db.insertWithOnConflict(TABLE_STATE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            Unit
        }
    }

    override fun close() {
        helper.close()
    }

    companion object {
        const val DEFAULT_DB_NAME = "kiosk_checkout_outbox.db"
        private const val DB_VERSION = 1
        private const val TABLE_STATE = "outbox_state"
    }
}
