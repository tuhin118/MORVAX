package com.tuhin118.morvax.logs.manager

import com.tuhin118.morvax.logs.model.LogEnqueueResult
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.PendingSystemLog
import com.tuhin118.morvax.logs.model.SystemLogCategory
import com.tuhin118.morvax.logs.model.SystemLogEntry
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSeverity
import com.tuhin118.morvax.logs.model.SystemLogSource
import com.tuhin118.morvax.logs.model.SystemLogStats
import com.tuhin118.morvax.logs.repository.SystemLogRepository
import com.tuhin118.morvax.logs.sanitizer.LogSanitizeResult
import com.tuhin118.morvax.logs.sanitizer.SystemLogSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SystemLogManager(
    private val sanitizer: SystemLogSanitizer,
    private val repository: SystemLogRepository
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isActiveQueue = AtomicBoolean(true)

    private val droppedNormalCount = AtomicLong(0L)
    private val droppedCriticalCount = AtomicLong(0L)
    private val rejectedSanitizationCount = AtomicLong(0L)

    // Normal events use DROP_OLDEST; evicted oldest events are explicitly counted.
    private val normalChannel = Channel<PendingSystemLog>(
        capacity = NORMAL_QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = {
            droppedNormalCount.incrementAndGet()
        }
    )

    // Critical events use SUSPEND capacity policy with non-blocking trySend() at producers.
    // Existing queued critical items are preserved; new items exceeding capacity are rejected
    // cleanly without blocking the caller thread and counted explicitly.
    private val criticalChannel = Channel<PendingSystemLog>(
        capacity = CRITICAL_QUEUE_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND
    )

    val recentLogs: StateFlow<List<SystemLogEntry>> = repository.recentLogs

    init {
        startConsumer()
    }

    fun log(
        eventCode: SystemLogEventCode,
        source: SystemLogSource,
        metadata: Map<LogMetadataKey, LogScalar> = emptyMap(),
        severityOverride: SystemLogSeverity? = null
    ): LogEnqueueResult {
        if (!isActiveQueue.get()) {
            return LogEnqueueResult.FAILED_INACTIVE
        }

        val sanitized = when (
            val res = sanitizer.sanitize(
                eventCode = eventCode,
                source = source,
                metadata = metadata,
                severityOverride = severityOverride
            )
        ) {
            is LogSanitizeResult.Accepted -> res.entry
            is LogSanitizeResult.Rejected -> {
                rejectedSanitizationCount.incrementAndGet()
                return LogEnqueueResult.REJECTED_SANITIZATION
            }
        }

        return if (sanitized.severity.isCriticalPriority) {
            val sendResult = criticalChannel.trySend(sanitized)
            if (sendResult.isSuccess) {
                LogEnqueueResult.QUEUED
            } else {
                droppedCriticalCount.incrementAndGet()
                LogEnqueueResult.DROPPED_QUEUE_FULL
            }
        } else {
            val sendResult = normalChannel.trySend(sanitized)
            if (sendResult.isSuccess) {
                LogEnqueueResult.QUEUED
            } else {
                droppedNormalCount.incrementAndGet()
                LogEnqueueResult.DROPPED_QUEUE_FULL
            }
        }
    }

    suspend fun queryLogs(
        category: SystemLogCategory? = null,
        severity: SystemLogSeverity? = null,
        limit: Int = 200
    ): List<SystemLogEntry> {
        return repository.queryLogs(category = category, severity = severity, limit = limit)
    }

    suspend fun clearAllLogs(): Boolean {
        return repository.clearAllLogs()
    }

    fun getStats(): SystemLogStats {
        return SystemLogStats(
            persistedRecentCount = repository.recentLogs.value.size,
            droppedNormalCount = droppedNormalCount.get(),
            droppedCriticalCount = droppedCriticalCount.get(),
            rejectedSanitizationCount = rejectedSanitizationCount.get(),
            dbWriteFailureCount = repository.dbWriteFailureCount
        )
    }

    private fun startConsumer() {
        scope.launch {
            repository.initializeAndPrune()

            var consecutiveCritical = 0
            while (isActive) {
                val (entry, fromCritical) = dequeueNextFairly(consecutiveCritical)
                    ?: break

                if (fromCritical) {
                    consecutiveCritical += 1
                } else {
                    consecutiveCritical = 0
                }

                // Never re-log repository write errors recursively.
                repository.insertLog(entry)
            }
        }
    }

    private suspend fun dequeueNextFairly(
        consecutiveCritical: Int
    ): Pair<PendingSystemLog, Boolean>? {
        // Bounded fairness: prioritize critical events up to MAX_CONSECUTIVE_CRITICAL,
        // then allow one normal event so normal logs cannot starve indefinitely.
        if (consecutiveCritical < MAX_CONSECUTIVE_CRITICAL) {
            criticalChannel.tryReceive().getOrNull()?.let { return it to true }
            normalChannel.tryReceive().getOrNull()?.let { return it to false }
        } else {
            normalChannel.tryReceive().getOrNull()?.let { return it to false }
            criticalChannel.tryReceive().getOrNull()?.let { return it to true }
        }

        return try {
            select<Pair<PendingSystemLog, Boolean>?> {
                criticalChannel.onReceiveCatching { result ->
                    result.getOrNull()?.let { it to true }
                }
                normalChannel.onReceiveCatching { result ->
                    result.getOrNull()?.let { it to false }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        }
    }

    companion object {
        const val NORMAL_QUEUE_CAPACITY = 128
        const val CRITICAL_QUEUE_CAPACITY = 64
        private const val MAX_CONSECUTIVE_CRITICAL = 8
    }
}
