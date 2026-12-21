package com.tuhin118.morvax.capability.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MorvaxCapabilityDbHelper(context: Context) : SQLiteOpenHelper(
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
            CREATE TABLE IF NOT EXISTS $TABLE_INSTALLED_CAPABILITIES (
                $COL_ID TEXT PRIMARY KEY,
                $COL_SOURCE TEXT NOT NULL,
                $COL_PACKAGE_TYPE TEXT NOT NULL,
                $COL_VERSION TEXT NOT NULL,
                $COL_STATUS TEXT NOT NULL,
                $COL_SHA256_DIGEST TEXT NOT NULL,
                $COL_MANIFEST_REL_PATH TEXT NOT NULL,
                $COL_MIN_CORE_VERSION INTEGER NOT NULL,
                $COL_MIN_ANDROID_SDK INTEGER NOT NULL,
                $COL_INSTALLED_AT_MS INTEGER NOT NULL,
                $COL_UPDATED_AT_MS INTEGER NOT NULL
            )
            """.trimIndent()
        )

        createApprovalsTableSql(db, TABLE_CAPABILITY_APPROVALS)

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_WORKFLOW_RUNS (
                $COL_RUN_ID TEXT PRIMARY KEY,
                $COL_CAPABILITY_ID TEXT NOT NULL,
                $COL_PACKAGE_VERSION TEXT NOT NULL,
                $COL_STATE TEXT NOT NULL,
                $COL_CURRENT_STEP_INDEX INTEGER NOT NULL,
                $COL_TOTAL_STEPS INTEGER NOT NULL,
                $COL_FAILURE_CODE TEXT,
                $COL_STARTED_AT_MS INTEGER NOT NULL,
                $COL_UPDATED_AT_MS INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_workflow_runs_started
            ON $TABLE_WORKFLOW_RUNS($COL_STARTED_AT_MS DESC)
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_PACKAGE_JOURNAL (
                $COL_OP_ID TEXT PRIMARY KEY,
                $COL_OP_TYPE TEXT NOT NULL,
                $COL_CAPABILITY_ID TEXT NOT NULL,
                $COL_STAGING_REL_PATH TEXT,
                $COL_TARGET_REL_PATH TEXT NOT NULL,
                $COL_BACKUP_REL_PATH TEXT,
                $COL_SHA256_DIGEST TEXT NOT NULL,
                $COL_JOURNAL_STATE TEXT NOT NULL,
                $COL_CREATED_AT_MS INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            migrateV1ApprovalsToScopeIsolatedV2(db)
        }
    }

    private fun migrateV1ApprovalsToScopeIsolatedV2(db: SQLiteDatabase) {
        val tempTable = "${TABLE_CAPABILITY_APPROVALS}_v2"
        db.execSQL("DROP TABLE IF EXISTS $tempTable")
        createApprovalsTableSql(db, tempTable)

        // Preserve ONLY existing rows with an explicit valid scope and valid parent capability;
        // never fabricate or guess a scope for malformed records.
        db.execSQL(
            """
            INSERT OR IGNORE INTO $tempTable (
                $COL_CAPABILITY_ID,
                $COL_PACKAGE_VERSION,
                $COL_SHA256_DIGEST,
                $COL_PERMISSION_ID,
                $COL_APPROVAL_SCOPE,
                $COL_GRANTED_AT_MS,
                $COL_EXPIRES_AT_MS
            )
            SELECT
                $COL_CAPABILITY_ID,
                $COL_PACKAGE_VERSION,
                $COL_SHA256_DIGEST,
                $COL_PERMISSION_ID,
                $COL_APPROVAL_SCOPE,
                $COL_GRANTED_AT_MS,
                $COL_EXPIRES_AT_MS
            FROM $TABLE_CAPABILITY_APPROVALS
            WHERE $COL_APPROVAL_SCOPE IN ('SESSION', 'PERSISTENT')
              AND $COL_CAPABILITY_ID IN (SELECT $COL_ID FROM $TABLE_INSTALLED_CAPABILITIES)
            """.trimIndent()
        )

        db.execSQL("DROP TABLE $TABLE_CAPABILITY_APPROVALS")
        db.execSQL("ALTER TABLE $tempTable RENAME TO $TABLE_CAPABILITY_APPROVALS")
    }

    private fun createApprovalsTableSql(db: SQLiteDatabase, tableName: String) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $tableName (
                $COL_APPROVAL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_CAPABILITY_ID TEXT NOT NULL,
                $COL_PACKAGE_VERSION TEXT NOT NULL,
                $COL_SHA256_DIGEST TEXT NOT NULL,
                $COL_PERMISSION_ID TEXT NOT NULL,
                $COL_APPROVAL_SCOPE TEXT NOT NULL,
                $COL_GRANTED_AT_MS INTEGER NOT NULL,
                $COL_EXPIRES_AT_MS INTEGER,
                FOREIGN KEY($COL_CAPABILITY_ID) REFERENCES $TABLE_INSTALLED_CAPABILITIES($COL_ID) ON DELETE CASCADE,
                UNIQUE($COL_CAPABILITY_ID, $COL_PACKAGE_VERSION, $COL_SHA256_DIGEST, $COL_PERMISSION_ID, $COL_APPROVAL_SCOPE)
            )
            """.trimIndent()
        )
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
        const val DATABASE_NAME = "morvax_capabilities.db"
        const val DATABASE_VERSION = 2

        const val TABLE_INSTALLED_CAPABILITIES = "installed_capabilities"
        const val TABLE_CAPABILITY_APPROVALS = "capability_approvals"
        const val TABLE_WORKFLOW_RUNS = "workflow_runs"
        const val TABLE_PACKAGE_JOURNAL = "package_journal"

        const val COL_ID = "id"
        const val COL_SOURCE = "source"
        const val COL_PACKAGE_TYPE = "package_type"
        const val COL_VERSION = "version"
        const val COL_STATUS = "status"
        const val COL_SHA256_DIGEST = "sha256_digest"
        const val COL_MANIFEST_REL_PATH = "manifest_rel_path"
        const val COL_MIN_CORE_VERSION = "min_core_version"
        const val COL_MIN_ANDROID_SDK = "min_android_sdk"
        const val COL_INSTALLED_AT_MS = "installed_at_ms"
        const val COL_UPDATED_AT_MS = "updated_at_ms"

        const val COL_APPROVAL_ID = "id"
        const val COL_CAPABILITY_ID = "capability_id"
        const val COL_PACKAGE_VERSION = "package_version"
        const val COL_PERMISSION_ID = "permission_id"
        const val COL_APPROVAL_SCOPE = "approval_scope"
        const val COL_GRANTED_AT_MS = "granted_at_ms"
        const val COL_EXPIRES_AT_MS = "expires_at_ms"

        const val COL_RUN_ID = "run_id"
        const val COL_STATE = "state"
        const val COL_CURRENT_STEP_INDEX = "current_step_index"
        const val COL_TOTAL_STEPS = "total_steps"
        const val COL_FAILURE_CODE = "failure_code"
        const val COL_STARTED_AT_MS = "started_at_ms"

        const val COL_OP_ID = "op_id"
        const val COL_OP_TYPE = "op_type"
        const val COL_STAGING_REL_PATH = "staging_rel_path"
        const val COL_TARGET_REL_PATH = "target_rel_path"
        const val COL_BACKUP_REL_PATH = "backup_rel_path"
        const val COL_JOURNAL_STATE = "journal_state"
        const val COL_CREATED_AT_MS = "created_at_ms"
    }
}
