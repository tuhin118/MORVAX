package com.tuhin118.morvax.logs.repository

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.tuhin118.morvax.logs.local.MorvaxSystemDbHelper
import com.tuhin118.morvax.logs.model.PendingSystemLog
import com.tuhin118.morvax.logs.model.SystemLogCategory
import com.tuhin118.morvax.logs.model.SystemLogEntry
import com.tuhin118.morvax.logs.model.SystemLogSeverity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

enum class LogInsertOutcome {
    INSERTED,
    SKIPPED_SUPERSEDED_BY_CLEAR,
    FAILED_DB
}

class SystemLogRepository(
    private val systemDbHelper: MorvaxSystemDbHelper
) {

    private val _recentLogs = MutableStateFlow<List<SystemLogEntry>>(emptyList())
    val recentLogs: StateFlow<List<SystemLogEntry>> = _recentLogs.asStateFlow()

    private val repositoryStateMutex = Mutex()
    private var activeClearEpoch: Long = 0L
    private val _settledClearEpoch = MutableStateFlow(0L)

    private val writesSincePrune = AtomicLong(0L)
    private val _dbWriteFailureCount = AtomicLong(0L)
    val dbWriteFailureCount: Long
        get() = _dbWriteFailureCount.get()

    suspend fun initializeAndPrune(): Boolean {
        return try {
            repositoryStateMutex.withLock {
                val snapshot = systemDbHelper.runWriteTransaction { db ->
                    pruneExpiredAndExcessLocked(db, System.currentTimeMillis())
                    queryRecentFromDbLocked(db, RECENT_WINDOW_LIMIT)
                }
                _recentLogs.value = snapshot
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            _dbWriteFailureCount.incrementAndGet()
            false
        } catch (_: IllegalStateException) {
            _dbWriteFailureCount.incrementAndGet()
            false
        } catch (_: RuntimeException) {
            _dbWriteFailureCount.incrementAndGet()
            false
        }
    }

    suspend fun insertLog(entry: PendingSystemLog): LogInsertOutcome {
        return try {
            // Wait OUTSIDE repositoryStateMutex if an in-flight clearAllLogs() has already
            // advanced clearEpoch in SystemLogManager but has not finished clearing SQLite yet.
            if (entry.clearEpoch > _settledClearEpoch.value) {
                _settledClearEpoch.first { settled -> settled >= entry.clearEpoch }
            }

            repositoryStateMutex.withLock {
                if (entry.clearEpoch < activeClearEpoch) {
                    return@withLock LogInsertOutcome.SKIPPED_SUPERSEDED_BY_CLEAR
                }

                val shouldPrune = writesSincePrune.incrementAndGet() % PRUNE_BATCH_INTERVAL == 0L
                val txOutcome = systemDbHelper.runWriteTransaction { db ->
                    val values = ContentValues().apply {
                        put(MorvaxSystemDbHelper.COL_EVENT_UUID, entry.eventUuid)
                        put(MorvaxSystemDbHelper.COL_TIMESTAMP_MS, entry.timestampMs)
                        put(MorvaxSystemDbHelper.COL_CATEGORY, entry.category.name)
                        put(MorvaxSystemDbHelper.COL_SEVERITY, entry.severity.name)
                        put(MorvaxSystemDbHelper.COL_EVENT_SOURCE, entry.eventSource)
                        put(MorvaxSystemDbHelper.COL_EVENT_CODE, entry.eventCode)
                        put(MorvaxSystemDbHelper.COL_SHORT_DESCRIPTION, entry.shortDescription)
                        if (entry.safeMetadataJson != null) {
                            put(MorvaxSystemDbHelper.COL_SAFE_METADATA_JSON, entry.safeMetadataJson)
                        } else {
                            putNull(MorvaxSystemDbHelper.COL_SAFE_METADATA_JSON)
                        }
                    }
                    val id = db.insertOrThrow(MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS, null, values)

                    if (shouldPrune) {
                        pruneExpiredAndExcessLocked(db, System.currentTimeMillis())
                        InsertTxOutcome.PrunedSnapshot(queryRecentFromDbLocked(db, RECENT_WINDOW_LIMIT))
                    } else {
                        InsertTxOutcome.InsertedRow(
                            SystemLogEntry(
                                id = id,
                                eventUuid = entry.eventUuid,
                                timestampMs = entry.timestampMs,
                                category = entry.category,
                                severity = entry.severity,
                                eventSource = entry.eventSource,
                                eventCode = entry.eventCode,
                                shortDescription = entry.shortDescription,
                                safeMetadataJson = entry.safeMetadataJson
                            )
                        )
                    }
                }

                when (txOutcome) {
                    is InsertTxOutcome.PrunedSnapshot -> {
                        _recentLogs.value = txOutcome.entries
                    }
                    is InsertTxOutcome.InsertedRow -> {
                        updateRecentWindow(txOutcome.entry)
                    }
                }
                LogInsertOutcome.INSERTED
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            _dbWriteFailureCount.incrementAndGet()
            LogInsertOutcome.FAILED_DB
        } catch (_: IllegalStateException) {
            _dbWriteFailureCount.incrementAndGet()
            LogInsertOutcome.FAILED_DB
        } catch (_: RuntimeException) {
            _dbWriteFailureCount.incrementAndGet()
            LogInsertOutcome.FAILED_DB
        }
    }

    suspend fun queryLogs(
        category: SystemLogCategory? = null,
        severity: SystemLogSeverity? = null,
        limit: Int = DEFAULT_QUERY_LIMIT
    ): List<SystemLogEntry> {
        val boundedLimit = limit.coerceIn(1, MAX_RETENTION_ROWS)
        return try {
            systemDbHelper.runRead { db ->
                val selectionParts = mutableListOf<String>()
                val selectionArgs = mutableListOf<String>()

                if (category != null) {
                    selectionParts.add("${MorvaxSystemDbHelper.COL_CATEGORY} = ?")
                    selectionArgs.add(category.name)
                }
                if (severity != null) {
                    selectionParts.add("${MorvaxSystemDbHelper.COL_SEVERITY} = ?")
                    selectionArgs.add(severity.name)
                }

                val selection = if (selectionParts.isEmpty()) {
                    null
                } else {
                    selectionParts.joinToString(" AND ")
                }
                val args = if (selectionArgs.isEmpty()) null else selectionArgs.toTypedArray()

                val list = mutableListOf<SystemLogEntry>()
                db.query(
                    MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS,
                    null,
                    selection,
                    args,
                    null,
                    null,
                    "${MorvaxSystemDbHelper.COL_TIMESTAMP_MS} DESC, ${MorvaxSystemDbHelper.COL_ID} DESC",
                    boundedLimit.toString()
                ).use { cursor ->
                    readEntries(cursor, list)
                }
                list
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            emptyList()
        } catch (_: IllegalStateException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    suspend fun clearAllLogs(targetClearEpoch: Long = activeClearEpoch): Boolean {
        return try {
            repositoryStateMutex.withLock {
                systemDbHelper.runWriteTransaction { db ->
                    db.delete(MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS, null, null)
                }
                if (targetClearEpoch > activeClearEpoch) {
                    activeClearEpoch = targetClearEpoch
                }
                _recentLogs.value = emptyList()
                if (targetClearEpoch > _settledClearEpoch.value) {
                    _settledClearEpoch.value = targetClearEpoch
                }
                true
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            _dbWriteFailureCount.incrementAndGet()
            false
        } catch (_: IllegalStateException) {
            _dbWriteFailureCount.incrementAndGet()
            false
        } catch (_: RuntimeException) {
            _dbWriteFailureCount.incrementAndGet()
            false
        }
    }

    suspend fun markClearEpochSettled(targetClearEpoch: Long) {
        repositoryStateMutex.withLock {
            if (targetClearEpoch > _settledClearEpoch.value) {
                _settledClearEpoch.value = targetClearEpoch
            }
        }
    }

    private fun queryRecentFromDbLocked(db: SQLiteDatabase, limit: Int): List<SystemLogEntry> {
        val list = mutableListOf<SystemLogEntry>()
        db.query(
            MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS,
            null,
            null,
            null,
            null,
            null,
            "${MorvaxSystemDbHelper.COL_TIMESTAMP_MS} DESC, ${MorvaxSystemDbHelper.COL_ID} DESC",
            limit.toString()
        ).use { cursor ->
            readEntries(cursor, list)
        }
        return list
    }

    private fun updateRecentWindow(newEntry: SystemLogEntry) {
        val current = _recentLogs.value
        val updated = ArrayList<SystemLogEntry>(minOf(current.size + 1, RECENT_WINDOW_LIMIT))
        updated.add(newEntry)
        val takeFromOld = (RECENT_WINDOW_LIMIT - 1).coerceAtLeast(0)
        for (i in 0 until minOf(current.size, takeFromOld)) {
            updated.add(current[i])
        }
        _recentLogs.value = updated
    }

    private fun pruneExpiredAndExcessLocked(db: SQLiteDatabase, nowMs: Long) {
        val cutoffMs = nowMs - MAX_RETENTION_AGE_MS
        db.delete(
            MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS,
            "${MorvaxSystemDbHelper.COL_TIMESTAMP_MS} < ?",
            arrayOf(cutoffMs.toString())
        )

        db.execSQL(
            """
            DELETE FROM ${MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS}
            WHERE ${MorvaxSystemDbHelper.COL_ID} NOT IN (
                SELECT ${MorvaxSystemDbHelper.COL_ID}
                FROM ${MorvaxSystemDbHelper.TABLE_SYSTEM_LOGS}
                ORDER BY ${MorvaxSystemDbHelper.COL_TIMESTAMP_MS} DESC, ${MorvaxSystemDbHelper.COL_ID} DESC
                LIMIT $MAX_RETENTION_ROWS
            )
            """.trimIndent()
        )
    }

    private fun readEntries(cursor: Cursor, target: MutableList<SystemLogEntry>) {
        val idIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_ID)
        val uuidIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_EVENT_UUID)
        val tsIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_TIMESTAMP_MS)
        val catIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_CATEGORY)
        val sevIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_SEVERITY)
        val srcIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_EVENT_SOURCE)
        val codeIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_EVENT_CODE)
        val descIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_SHORT_DESCRIPTION)
        val metaIdx = cursor.getColumnIndexOrThrow(MorvaxSystemDbHelper.COL_SAFE_METADATA_JSON)

        while (cursor.moveToNext()) {
            val category = runCatching {
                SystemLogCategory.valueOf(cursor.getString(catIdx))
            }.getOrDefault(SystemLogCategory.INTERNAL_ERROR)
            val severity = runCatching {
                SystemLogSeverity.valueOf(cursor.getString(sevIdx))
            }.getOrDefault(SystemLogSeverity.INFO)

            target.add(
                SystemLogEntry(
                    id = cursor.getLong(idIdx),
                    eventUuid = cursor.getString(uuidIdx),
                    timestampMs = cursor.getLong(tsIdx),
                    category = category,
                    severity = severity,
                    eventSource = cursor.getString(srcIdx),
                    eventCode = cursor.getString(codeIdx),
                    shortDescription = cursor.getString(descIdx),
                    safeMetadataJson = if (cursor.isNull(metaIdx)) null else cursor.getString(metaIdx)
                )
            )
        }
    }

    private sealed interface InsertTxOutcome {
        data class PrunedSnapshot(val entries: List<SystemLogEntry>) : InsertTxOutcome
        data class InsertedRow(val entry: SystemLogEntry) : InsertTxOutcome
    }

    companion object {
        const val MAX_RETENTION_ROWS = 2_000
        const val MAX_RETENTION_AGE_MS = 14L * 24L * 60L * 60L * 1000L
        private const val PRUNE_BATCH_INTERVAL = 50L
        private const val RECENT_WINDOW_LIMIT = 200
        private const val DEFAULT_QUERY_LIMIT = 200
    }
}