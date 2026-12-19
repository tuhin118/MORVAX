package com.tuhin118.morvax.logs.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MorvaxSystemDbHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {

    private val writeMutex = Mutex()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SYSTEM_LOGS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_EVENT_UUID TEXT NOT NULL,
                $COL_TIMESTAMP_MS INTEGER NOT NULL,
                $COL_CATEGORY TEXT NOT NULL,
                $COL_SEVERITY TEXT NOT NULL,
                $COL_EVENT_SOURCE TEXT NOT NULL,
                $COL_EVENT_CODE TEXT NOT NULL,
                $COL_SHORT_DESCRIPTION TEXT NOT NULL,
                $COL_SAFE_METADATA_JSON TEXT
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_system_logs_time
            ON $TABLE_SYSTEM_LOGS($COL_TIMESTAMP_MS DESC, $COL_ID DESC)
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_system_logs_category_time
            ON $TABLE_SYSTEM_LOGS($COL_CATEGORY, $COL_TIMESTAMP_MS DESC, $COL_ID DESC)
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_system_logs_severity_time
            ON $TABLE_SYSTEM_LOGS($COL_SEVERITY, $COL_TIMESTAMP_MS DESC, $COL_ID DESC)
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Phase A starts at version 1. Future upgrades must preserve existing logs.
    }

    suspend fun <T> runRead(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        block(readableDatabase)
    }

    suspend fun <T> runWriteTransaction(block: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val db = writableDatabase
                db.beginTransactionNonExclusive()
                try {
                    val result = block(db)
                    db.setTransactionSuccessful()
                    result
                } finally {
                    db.endTransaction()
                }
            }
        }

    suspend fun checkpointBestEffort(truncate: Boolean = false) {
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                try {
                    val mode = if (truncate) "TRUNCATE" else "PASSIVE"
                    writableDatabase.rawQuery("PRAGMA wal_checkpoint($mode)", null).use { cursor ->
                        cursor.moveToFirst()
                    }
                } catch (_: SQLiteException) {
                    // Best-effort WAL checkpoint; never crash the app.
                } catch (_: IllegalStateException) {
                    // Best-effort WAL checkpoint.
                }
            }
        }
    }

    companion object {
        const val DATABASE_NAME = "morvax_system.db"
        const val DATABASE_VERSION = 1

        const val TABLE_SYSTEM_LOGS = "system_logs"

        const val COL_ID = "id"
        const val COL_EVENT_UUID = "event_uuid"
        const val COL_TIMESTAMP_MS = "timestamp_ms"
        const val COL_CATEGORY = "category"
        const val COL_SEVERITY = "severity"
        const val COL_EVENT_SOURCE = "event_source"
        const val COL_EVENT_CODE = "event_code"
        const val COL_SHORT_DESCRIPTION = "short_description"
        const val COL_SAFE_METADATA_JSON = "safe_metadata_json"
    }
}
