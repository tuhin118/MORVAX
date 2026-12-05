package com.tuhin118.morvax.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MorvaxDbHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {

    private val writeMutex = Mutex()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CONVERSATIONS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TITLE TEXT NOT NULL,
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_MESSAGES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_THREAD_ID INTEGER NOT NULL,
                $COL_ROLE TEXT NOT NULL,
                $COL_CONTENT TEXT NOT NULL,
                $COL_ACTIVITY_TAG TEXT NOT NULL,
                $COL_CONNECTION_TAG TEXT NOT NULL,
                $COL_CREATED_AT INTEGER NOT NULL,
                FOREIGN KEY($COL_THREAD_ID) REFERENCES $TABLE_CONVERSATIONS($COL_ID) ON DELETE CASCADE
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_messages_thread_time
            ON $TABLE_MESSAGES($COL_THREAD_ID, $COL_CREATED_AT)
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_MEMORY_ITEMS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_CATEGORY TEXT NOT NULL,
                $COL_TITLE TEXT NOT NULL,
                $COL_CONTENT TEXT NOT NULL,
                $COL_USER_CONSENTED INTEGER NOT NULL DEFAULT 0,
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Phase 1 starts at schema version 1. Future upgrades must preserve existing user data.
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

    companion object {
        const val DATABASE_NAME = "morvax_local.db"
        const val DATABASE_VERSION = 1

        const val TABLE_CONVERSATIONS = "conversations"
        const val TABLE_MESSAGES = "messages"
        const val TABLE_MEMORY_ITEMS = "memory_items"

        const val COL_ID = "id"
        const val COL_TITLE = "title"
        const val COL_THREAD_ID = "thread_id"
        const val COL_ROLE = "role"
        const val COL_CONTENT = "content"
        const val COL_CATEGORY = "category"
        const val COL_USER_CONSENTED = "user_consented"
        const val COL_ACTIVITY_TAG = "activity_tag"
        const val COL_CONNECTION_TAG = "connection_tag"
        const val COL_CREATED_AT = "created_at"
        const val COL_UPDATED_AT = "updated_at"
    }
}
