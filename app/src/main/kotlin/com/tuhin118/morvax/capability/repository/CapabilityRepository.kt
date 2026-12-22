package com.tuhin118.morvax.capability.repository

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.tuhin118.morvax.capability.local.MorvaxCapabilityDbHelper
import com.tuhin118.morvax.capability.model.ApprovalScope
import com.tuhin118.morvax.capability.model.CapabilityApprovalRecord
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CapabilityManifest
import com.tuhin118.morvax.capability.model.CapabilitySource
import com.tuhin118.morvax.capability.model.CapabilityStatus
import com.tuhin118.morvax.capability.model.CapabilityType
import com.tuhin118.morvax.capability.model.InstalledCapabilityRecord
import com.tuhin118.morvax.capability.model.ValidationFailureCode
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.model.WorkflowRunRecord
import com.tuhin118.morvax.capability.model.WorkflowRunState
import com.tuhin118.morvax.capability.validation.JsonCanonicalizer
import com.tuhin118.morvax.capability.validation.PackageValidationResult
import com.tuhin118.morvax.capability.validation.PackageValidator
import com.tuhin118.morvax.capability.validation.SemVer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface PackageStoreResult {
    data class Success(val record: InstalledCapabilityRecord) : PackageStoreResult
    data class Failure(
        val failureCode: ValidationFailureCode?,
        val userMessage: String
    ) : PackageStoreResult
}

data class StartupRecoveryReport(
    val loadedManifests: Map<String, CapabilityManifest>,
    val records: List<InstalledCapabilityRecord>,
    val quarantinedIds: List<String>,
    val interruptedRunIds: List<String>
)

class CapabilityRepository(
    context: Context,
    private val dbHelper: MorvaxCapabilityDbHelper
) {

    private val appContext = context.applicationContext
    private val packagesRootDir = File(appContext.filesDir, "morvax_packages")
    private val stagingDir = File(packagesRootDir, "staging")
    private val activeDir = File(packagesRootDir, "active")

    private val fsAndDbMutex = Mutex()
    private val isRecoveryCompleted = AtomicBoolean(false)

    suspend fun initializeAndRecover(validator: PackageValidator): StartupRecoveryReport =
        fsAndDbMutex.withLock {
            ensureDirectoriesExist()

            val interruptedRunIds = mutableListOf<String>()
            val journalEntries = mutableListOf<JournalEntry>()

            dbHelper.runWriteTransaction { db ->
                // Ephemeral SESSION approvals never survive process termination.
                db.delete(
                    MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                    "${MorvaxCapabilityDbHelper.COL_APPROVAL_SCOPE} = ?",
                    arrayOf(ApprovalScope.SESSION.name)
                )

                db.query(
                    MorvaxCapabilityDbHelper.TABLE_WORKFLOW_RUNS,
                    arrayOf(MorvaxCapabilityDbHelper.COL_RUN_ID),
                    "${MorvaxCapabilityDbHelper.COL_STATE} IN (?, ?, ?, ?, ?)",
                    arrayOf(
                        WorkflowRunState.CREATED.name,
                        WorkflowRunState.VALIDATING.name,
                        WorkflowRunState.AWAITING_APPROVAL.name,
                        WorkflowRunState.RUNNING.name,
                        WorkflowRunState.VERIFYING.name
                    ),
                    null,
                    null,
                    null
                ).use { cursor ->
                    val runIdIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_RUN_ID)
                    while (cursor.moveToNext()) {
                        interruptedRunIds.add(cursor.getString(runIdIdx))
                    }
                }

                if (interruptedRunIds.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val updateVals = ContentValues().apply {
                        put(MorvaxCapabilityDbHelper.COL_STATE, WorkflowRunState.INTERRUPTED_ON_CRASH.name)
                        put(MorvaxCapabilityDbHelper.COL_FAILURE_CODE, WorkflowFailureCode.PROCESS_INTERRUPTED.name)
                        put(MorvaxCapabilityDbHelper.COL_UPDATED_AT_MS, now)
                    }
                    db.update(
                        MorvaxCapabilityDbHelper.TABLE_WORKFLOW_RUNS,
                        updateVals,
                        "${MorvaxCapabilityDbHelper.COL_STATE} IN (?, ?, ?, ?, ?)",
                        arrayOf(
                            WorkflowRunState.CREATED.name,
                            WorkflowRunState.VALIDATING.name,
                            WorkflowRunState.AWAITING_APPROVAL.name,
                            WorkflowRunState.RUNNING.name,
                            WorkflowRunState.VERIFYING.name
                        )
                    )
                }

                journalEntries.addAll(queryJournalLocked(db))
            }

            // Reconcile every interrupted journal entry checking BOTH staging and active paths against DB truth.
            for (entry in journalEntries) {
                reconcileJournalEntry(entry)
            }

            cleanupOrphanStagingFiles()
            cleanupOrphanActiveUuidFiles()

            // Reload all installed capabilities and verify SHA-256 + schema on disk.
            val dbRecords = dbHelper.runRead { db -> queryInstalledRecordsLocked(db) }
            val loadedManifests = linkedMapOf<String, CapabilityManifest>()
            val quarantinedIds = mutableListOf<String>()
            val finalRecords = mutableListOf<InstalledCapabilityRecord>()

            for (record in dbRecords) {
                if (record.source == CapabilitySource.BUILT_IN) {
                    finalRecords.add(record)
                    continue
                }

                val targetFile = runCatching {
                    resolveContainedFile(record.manifestRelPath, activeDir)
                }.getOrNull()

                if (targetFile == null || !targetFile.exists() || !targetFile.isFile) {
                    val q = markQuarantined(record)
                    quarantinedIds.add(record.id)
                    finalRecords.add(q)
                    continue
                }

                val fileBytes = readBoundedFileBytes(targetFile)
                if (fileBytes == null) {
                    val q = markQuarantined(record)
                    quarantinedIds.add(record.id)
                    finalRecords.add(q)
                    continue
                }

                when (val validation = validator.validateRawBytes(fileBytes)) {
                    is PackageValidationResult.Invalid -> {
                        val q = markQuarantined(record)
                        quarantinedIds.add(record.id)
                        finalRecords.add(q)
                    }
                    is PackageValidationResult.Valid -> {
                        if (!JsonCanonicalizer.digestsMatchConstantTime(
                                record.sha256Digest,
                                validation.canonicalSha256
                            ) ||
                            validation.manifest.id != record.id ||
                            validation.manifest.version != record.version
                        ) {
                            val q = markQuarantined(record)
                            quarantinedIds.add(record.id)
                            finalRecords.add(q)
                        } else if (!validation.isCompatibleWithDeviceSdk &&
                            record.status != CapabilityStatus.INCOMPATIBLE
                        ) {
                            val updated = updateStatusInternal(record.id, CapabilityStatus.INCOMPATIBLE)
                                ?: record.copy(status = CapabilityStatus.INCOMPATIBLE)
                            loadedManifests[record.id] = validation.manifest
                            finalRecords.add(updated)
                        } else {
                            loadedManifests[record.id] = validation.manifest
                            finalRecords.add(record)
                        }
                    }
                }
            }

            isRecoveryCompleted.set(true)
            StartupRecoveryReport(
                loadedManifests = loadedManifests,
                records = finalRecords,
                quarantinedIds = quarantinedIds,
                interruptedRunIds = interruptedRunIds
            )
        }

    suspend fun importOrUpgradePackage(
        validated: PackageValidationResult.Valid,
        upgradeConfirmed: Boolean
    ): PackageStoreResult = fsAndDbMutex.withLock {
        if (!isRecoveryCompleted.get()) {
            return@withLock PackageStoreResult.Failure(
                failureCode = null,
                userMessage = "Startup recovery has not completed yet; package operation rejected."
            )
        }
        ensureDirectoriesExist()

        val manifest = validated.manifest
        val newSemVer = SemVer.parse(manifest.version)
            ?: return@withLock PackageStoreResult.Failure(
                failureCode = ValidationFailureCode.INVALID_ID_OR_SEMVER,
                userMessage = "Invalid package SemVer format."
            )

        val existing = dbHelper.runRead { db -> queryInstalledByIdLocked(db, manifest.id) }

        if (existing != null) {
            if (existing.source == CapabilitySource.BUILT_IN) {
                return@withLock PackageStoreResult.Failure(
                    failureCode = ValidationFailureCode.SECURITY_POLICY_VIOLATION,
                    userMessage = "Built-in capabilities cannot be replaced."
                )
            }
            val existingSemVer = SemVer.parse(existing.version)
                ?: return@withLock PackageStoreResult.Failure(
                    failureCode = ValidationFailureCode.INVALID_ID_OR_SEMVER,
                    userMessage = "Installed capability has invalid SemVer metadata."
                )

            val cmp = newSemVer.compareTo(existingSemVer)
            if (cmp == 0) {
                return@withLock PackageStoreResult.Failure(
                    failureCode = ValidationFailureCode.ALREADY_INSTALLED,
                    userMessage = "Capability '${manifest.id}' v${manifest.version} is already installed."
                )
            }
            if (cmp < 0) {
                return@withLock PackageStoreResult.Failure(
                    failureCode = ValidationFailureCode.DOWNGRADE_REJECTED,
                    userMessage = "Downgrade rejected: '${manifest.id}' v${manifest.version} is lower than installed v${existing.version}."
                )
            }
            if (!upgradeConfirmed) {
                return@withLock PackageStoreResult.Failure(
                    failureCode = ValidationFailureCode.UPGRADE_CONFIRMATION_REQUIRED,
                    userMessage = "Upgrade confirmation required to update '${manifest.id}' from v${existing.version} to v${manifest.version}."
                )
            }
        }

        val opId = UUID.randomUUID().toString()
        val stagingRel = "staging/${UUID.randomUUID()}.tmp"
        val targetRel = "active/${UUID.randomUUID()}.json"
        val stagingFile = resolveContainedFile(stagingRel, stagingDir)
        val targetFile = resolveContainedFile(targetRel, activeDir)

        if (targetFile.exists()) {
            return@withLock PackageStoreResult.Failure(
                failureCode = null,
                userMessage = "Target storage collision; import aborted safely."
            )
        }

        val now = System.currentTimeMillis()
        val isUpgrade = existing != null
        val opType = if (isUpgrade) OP_UPGRADE else OP_IMPORT
        val initialJournalState = if (isUpgrade) STATE_UPGRADE_STAGED else STATE_STAGED

        try {
            writeCanonicalBytesWithSync(stagingFile, validated.canonicalJson.toByteArray(Charsets.UTF_8))

            dbHelper.runWriteTransaction { db ->
                insertJournalLocked(
                    db = db,
                    opId = opId,
                    opType = opType,
                    capabilityId = manifest.id,
                    stagingRelPath = stagingRel,
                    targetRelPath = targetRel,
                    backupRelPath = existing?.manifestRelPath,
                    sha256Digest = validated.canonicalSha256,
                    journalState = initialJournalState,
                    createdAtMs = now
                )
            }

            try {
                withContext(Dispatchers.IO) {
                    Files.move(
                        stagingFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE
                    )
                }
            } catch (_: AtomicMoveNotSupportedException) {
                safeDeleteFile(stagingFile)
                deleteJournalRowSafely(opId)
                return@withLock PackageStoreResult.Failure(
                    failureCode = null,
                    userMessage = "Atomic filesystem move is not supported on this storage; import aborted."
                )
            } catch (_: IOException) {
                safeDeleteFile(stagingFile)
                deleteJournalRowSafely(opId)
                return@withLock PackageStoreResult.Failure(
                    failureCode = null,
                    userMessage = "Failed to move staged package file atomically."
                )
            }

            val movedJournalState = if (isUpgrade) STATE_UPGRADE_MOVED else STATE_FILE_MOVED
            dbHelper.runWriteTransaction { db ->
                updateJournalStateLocked(db, opId, movedJournalState)
            }

            val initialStatus = if (validated.isCompatibleWithDeviceSdk) {
                CapabilityStatus.PENDING_APPROVAL
            } else {
                CapabilityStatus.INCOMPATIBLE
            }
            val sourceType = when (manifest.packageType) {
                CapabilityType.SKILL -> CapabilitySource.IMPORTED_SKILL
                CapabilityType.WORKFLOW -> CapabilitySource.IMPORTED_WORKFLOW
                CapabilityType.BUILT_IN_TOOL -> CapabilitySource.BUILT_IN
            }

            val savedRecord = dbHelper.runWriteTransaction { db ->
                val installedAt = existing?.installedAtMs ?: now
                val record = InstalledCapabilityRecord(
                    id = manifest.id,
                    source = sourceType,
                    packageType = manifest.packageType,
                    version = manifest.version,
                    status = initialStatus,
                    sha256Digest = validated.canonicalSha256,
                    manifestRelPath = targetRel,
                    minCoreVersion = manifest.minCoreVersion,
                    minAndroidSdk = manifest.minAndroidSdk,
                    installedAtMs = installedAt,
                    updatedAtMs = now
                )

                val cv = ContentValues().apply {
                    put(MorvaxCapabilityDbHelper.COL_ID, record.id)
                    put(MorvaxCapabilityDbHelper.COL_SOURCE, record.source.name)
                    put(MorvaxCapabilityDbHelper.COL_PACKAGE_TYPE, record.packageType.name)
                    put(MorvaxCapabilityDbHelper.COL_VERSION, record.version)
                    put(MorvaxCapabilityDbHelper.COL_STATUS, record.status.name)
                    put(MorvaxCapabilityDbHelper.COL_SHA256_DIGEST, record.sha256Digest)
                    put(MorvaxCapabilityDbHelper.COL_MANIFEST_REL_PATH, record.manifestRelPath)
                    put(MorvaxCapabilityDbHelper.COL_MIN_CORE_VERSION, record.minCoreVersion)
                    put(MorvaxCapabilityDbHelper.COL_MIN_ANDROID_SDK, record.minAndroidSdk)
                    put(MorvaxCapabilityDbHelper.COL_INSTALLED_AT_MS, record.installedAtMs)
                    put(MorvaxCapabilityDbHelper.COL_UPDATED_AT_MS, record.updatedAtMs)
                }

                if (isUpgrade) {
                    db.update(
                        MorvaxCapabilityDbHelper.TABLE_INSTALLED_CAPABILITIES,
                        cv,
                        "${MorvaxCapabilityDbHelper.COL_ID} = ?",
                        arrayOf(record.id)
                    )
                    // Invalidate ALL prior approvals (both SESSION and PERSISTENT) on upgrade.
                    db.delete(
                        MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                        "${MorvaxCapabilityDbHelper.COL_CAPABILITY_ID} = ?",
                        arrayOf(record.id)
                    )
                    updateJournalStateLocked(db, opId, STATE_UPGRADE_DB_COMMITTED)
                } else {
                    db.insertOrThrow(MorvaxCapabilityDbHelper.TABLE_INSTALLED_CAPABILITIES, null, cv)
                    deleteJournalLocked(db, opId)
                }
                record
            }

            if (isUpgrade && existing != null) {
                val oldFile = runCatching {
                    resolveContainedFile(existing.manifestRelPath, activeDir)
                }.getOrNull()
                if (oldFile != null && (!oldFile.exists() || safeDeleteFile(oldFile))) {
                    deleteJournalRowSafely(opId)
                }
            }

            PackageStoreResult.Success(savedRecord)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            safeDeleteFile(stagingFile)
            if (!targetFile.exists() || safeDeleteFile(targetFile)) {
                deleteJournalRowSafely(opId)
            }
            PackageStoreResult.Failure(
                failureCode = null,
                userMessage = "Storage I/O error while saving package."
            )
        } catch (_: SQLiteException) {
            safeDeleteFile(stagingFile)
            if (!targetFile.exists() || safeDeleteFile(targetFile)) {
                deleteJournalRowSafely(opId)
            }
            PackageStoreResult.Failure(
                failureCode = null,
                userMessage = "Database error while registering package."
            )
        }
    }

    suspend fun removeImportedCapability(capabilityId: String): Boolean = fsAndDbMutex.withLock {
        if (!isRecoveryCompleted.get()) return@withLock false
        val existing = dbHelper.runRead { db -> queryInstalledByIdLocked(db, capabilityId) }
            ?: return@withLock false
        if (existing.source == CapabilitySource.BUILT_IN) {
            return@withLock false
        }

        val opId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        try {
            dbHelper.runWriteTransaction { db ->
                insertJournalLocked(
                    db = db,
                    opId = opId,
                    opType = OP_REMOVE,
                    capabilityId = existing.id,
                    stagingRelPath = null,
                    targetRelPath = existing.manifestRelPath,
                    backupRelPath = null,
                    sha256Digest = existing.sha256Digest,
                    journalState = STATE_PENDING_DELETE,
                    createdAtMs = now
                )
            }

            dbHelper.runWriteTransaction { db ->
                db.delete(
                    MorvaxCapabilityDbHelper.TABLE_INSTALLED_CAPABILITIES,
                    "${MorvaxCapabilityDbHelper.COL_ID} = ?",
                    arrayOf(existing.id)
                )
                updateJournalStateLocked(db, opId, STATE_DB_DELETED)
            }

            val targetFile = runCatching {
                resolveContainedFile(existing.manifestRelPath, activeDir)
            }.getOrNull()
            if (targetFile != null && (!targetFile.exists() || safeDeleteFile(targetFile))) {
                deleteJournalRowSafely(opId)
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            deleteJournalRowSafely(opId)
            false
        }
    }

    suspend fun updateCapabilityStatus(
        capabilityId: String,
        newStatus: CapabilityStatus
    ): InstalledCapabilityRecord? = fsAndDbMutex.withLock {
        if (!isRecoveryCompleted.get()) return@withLock null
        updateStatusInternal(capabilityId, newStatus)
    }

    suspend fun getApproval(
        capabilityId: String,
        packageVersion: String,
        sha256Digest: String,
        permissionId: String,
        approvalScope: ApprovalScope
    ): CapabilityApprovalRecord? {
        return dbHelper.runRead { db ->
            db.query(
                MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                null,
                "${MorvaxCapabilityDbHelper.COL_CAPABILITY_ID} = ? AND " +
                    "${MorvaxCapabilityDbHelper.COL_PACKAGE_VERSION} = ? AND " +
                    "${MorvaxCapabilityDbHelper.COL_SHA256_DIGEST} = ? AND " +
                    "${MorvaxCapabilityDbHelper.COL_PERMISSION_ID} = ? AND " +
                    "${MorvaxCapabilityDbHelper.COL_APPROVAL_SCOPE} = ?",
                arrayOf(capabilityId, packageVersion, sha256Digest, permissionId, approvalScope.name),
                null,
                null,
                null
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                readApprovalFromCursor(cursor)
            }
        }
    }

    suspend fun grantApproval(record: CapabilityApprovalRecord) {
        dbHelper.runWriteTransaction { db ->
            val cv = ContentValues().apply {
                put(MorvaxCapabilityDbHelper.COL_CAPABILITY_ID, record.capabilityId)
                put(MorvaxCapabilityDbHelper.COL_PACKAGE_VERSION, record.packageVersion)
                put(MorvaxCapabilityDbHelper.COL_SHA256_DIGEST, record.sha256Digest)
                put(MorvaxCapabilityDbHelper.COL_PERMISSION_ID, record.permissionId)
                put(MorvaxCapabilityDbHelper.COL_APPROVAL_SCOPE, record.approvalScope.name)
                put(MorvaxCapabilityDbHelper.COL_GRANTED_AT_MS, record.grantedAtMs)
                if (record.expiresAtMs != null) {
                    put(MorvaxCapabilityDbHelper.COL_EXPIRES_AT_MS, record.expiresAtMs)
                } else {
                    putNull(MorvaxCapabilityDbHelper.COL_EXPIRES_AT_MS)
                }
            }
            // UNIQUE includes approval_scope, so SESSION and PERSISTENT remain strictly isolated.
            db.insertWithOnConflict(
                MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                null,
                cv,
                SQLiteDatabase.CONFLICT_REPLACE
            )
        }
    }

    suspend fun revokeSessionApprovals() {
        try {
            dbHelper.runWriteTransaction { db ->
                db.delete(
                    MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                    "${MorvaxCapabilityDbHelper.COL_APPROVAL_SCOPE} = ?",
                    arrayOf(ApprovalScope.SESSION.name)
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            // Best-effort cleanup; evaluator also checks live lifecycle & TTL fail-closed.
        }
    }

    suspend fun revokePersistentApprovalsForCapability(capabilityId: String) {
        dbHelper.runWriteTransaction { db ->
            db.delete(
                MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                "${MorvaxCapabilityDbHelper.COL_CAPABILITY_ID} = ? AND ${MorvaxCapabilityDbHelper.COL_APPROVAL_SCOPE} = ?",
                arrayOf(capabilityId, ApprovalScope.PERSISTENT.name)
            )
        }
    }

    suspend fun revokeAllApprovalsForCapability(capabilityId: String) {
        dbHelper.runWriteTransaction { db ->
            db.delete(
                MorvaxCapabilityDbHelper.TABLE_CAPABILITY_APPROVALS,
                "${MorvaxCapabilityDbHelper.COL_CAPABILITY_ID} = ?",
                arrayOf(capabilityId)
            )
        }
    }

    suspend fun recordWorkflowRun(run: WorkflowRunRecord) {
        try {
            dbHelper.runWriteTransaction { db ->
                val cv = ContentValues().apply {
                    put(MorvaxCapabilityDbHelper.COL_RUN_ID, run.runId)
                    put(MorvaxCapabilityDbHelper.COL_CAPABILITY_ID, run.capabilityId)
                    put(MorvaxCapabilityDbHelper.COL_PACKAGE_VERSION, run.packageVersion)
                    put(MorvaxCapabilityDbHelper.COL_STATE, run.state.name)
                    put(MorvaxCapabilityDbHelper.COL_CURRENT_STEP_INDEX, run.currentStepIndex)
                    put(MorvaxCapabilityDbHelper.COL_TOTAL_STEPS, run.totalSteps)
                    if (run.failureCode != null) {
                        put(MorvaxCapabilityDbHelper.COL_FAILURE_CODE, run.failureCode.name)
                    } else {
                        putNull(MorvaxCapabilityDbHelper.COL_FAILURE_CODE)
                    }
                    put(MorvaxCapabilityDbHelper.COL_STARTED_AT_MS, run.startedAtMs)
                    put(MorvaxCapabilityDbHelper.COL_UPDATED_AT_MS, run.updatedAtMs)
                }
                db.insertWithOnConflict(
                    MorvaxCapabilityDbHelper.TABLE_WORKFLOW_RUNS,
                    null,
                    cv,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                pruneWorkflowRunHistoryLocked(db)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            // Best-effort workflow run persistence.
        }
    }

    suspend fun queryRecentWorkflowRuns(limit: Int = 25): List<WorkflowRunRecord> {
        val bounded = limit.coerceIn(1, CapabilityBounds.MAX_WORKFLOW_RUN_HISTORY)
        return try {
            dbHelper.runRead { db ->
                val list = mutableListOf<WorkflowRunRecord>()
                db.query(
                    MorvaxCapabilityDbHelper.TABLE_WORKFLOW_RUNS,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "${MorvaxCapabilityDbHelper.COL_STARTED_AT_MS} DESC",
                    bounded.toString()
                ).use { cursor ->
                    val runIdIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_RUN_ID)
                    val capIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_CAPABILITY_ID)
                    val verIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_PACKAGE_VERSION)
                    val stateIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_STATE)
                    val stepIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_CURRENT_STEP_INDEX)
                    val totalIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_TOTAL_STEPS)
                    val failIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_FAILURE_CODE)
                    val startIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_STARTED_AT_MS)
                    val updIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_UPDATED_AT_MS)

                    while (cursor.moveToNext()) {
                        val st = runCatching {
                            WorkflowRunState.valueOf(cursor.getString(stateIdx))
                        }.getOrDefault(WorkflowRunState.FAILED)
                        val fc = if (cursor.isNull(failIdx)) {
                            null
                        } else {
                            runCatching {
                                WorkflowFailureCode.valueOf(cursor.getString(failIdx))
                            }.getOrNull()
                        }
                        list.add(
                            WorkflowRunRecord(
                                runId = cursor.getString(runIdIdx),
                                capabilityId = cursor.getString(capIdx),
                                packageVersion = cursor.getString(verIdx),
                                state = st,
                                currentStepIndex = cursor.getInt(stepIdx),
                                totalSteps = cursor.getInt(totalIdx),
                                failureCode = fc,
                                startedAtMs = cursor.getLong(startIdx),
                                updatedAtMs = cursor.getLong(updIdx)
                            )
                        )
                    }
                }
                list
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            emptyList()
        }
    }

    private suspend fun updateStatusInternal(
        capabilityId: String,
        newStatus: CapabilityStatus
    ): InstalledCapabilityRecord? {
        return dbHelper.runWriteTransaction { db ->
            val now = System.currentTimeMillis()
            val cv = ContentValues().apply {
                put(MorvaxCapabilityDbHelper.COL_STATUS, newStatus.name)
                put(MorvaxCapabilityDbHelper.COL_UPDATED_AT_MS, now)
            }
            db.update(
                MorvaxCapabilityDbHelper.TABLE_INSTALLED_CAPABILITIES,
                cv,
                "${MorvaxCapabilityDbHelper.COL_ID} = ?",
                arrayOf(capabilityId)
            )
            queryInstalledByIdLocked(db, capabilityId)
        }
    }

    private suspend fun markQuarantined(record: InstalledCapabilityRecord): InstalledCapabilityRecord {
        return updateStatusInternal(record.id, CapabilityStatus.QUARANTINED_CORRUPTED)
            ?: record.copy(status = CapabilityStatus.QUARANTINED_CORRUPTED)
    }

    private suspend fun reconcileJournalEntry(entry: JournalEntry) {
        val dbRow = dbHelper.runRead { db -> queryInstalledByIdLocked(db, entry.capabilityId) }

        when (entry.opType) {
            OP_IMPORT -> {
                val stagingDeleted = deleteRelFileIfExists(entry.stagingRelPath, stagingDir)
                val committedThisTarget = dbRow != null && dbRow.manifestRelPath == entry.targetRelPath
                val targetHandled = if (committedThisTarget) {
                    true
                } else {
                    // Handles crashes both AFTER Files.move and BEFORE FILE_MOVED update,
                    // as well as AFTER FILE_MOVED and BEFORE DB commit.
                    deleteRelFileIfExists(entry.targetRelPath, activeDir)
                }
                if (stagingDeleted && targetHandled) {
                    deleteJournalRowSafely(entry.opId)
                }
            }
            OP_UPGRADE -> {
                val stagingDeleted = deleteRelFileIfExists(entry.stagingRelPath, stagingDir)
                val committedNewTarget = dbRow != null && dbRow.manifestRelPath == entry.targetRelPath
                if (committedNewTarget) {
                    // Upgrade committed in DB; finish deleting previous version file.
                    val oldDeleted = deleteRelFileIfExists(entry.backupRelPath, activeDir)
                    if (stagingDeleted && oldDeleted) {
                        deleteJournalRowSafely(entry.opId)
                    }
                } else {
                    // Crash occurred before DB upgrade commit: roll back new target file, keep old version intact.
                    val newTargetDeleted = deleteRelFileIfExists(entry.targetRelPath, activeDir)
                    if (stagingDeleted && newTargetDeleted) {
                        deleteJournalRowSafely(entry.opId)
                    }
                }
            }
            OP_REMOVE -> {
                if (dbRow == null) {
                    // DB record was already deleted; ensure target file is deleted before removing journal.
                    val targetDeleted = deleteRelFileIfExists(entry.targetRelPath, activeDir)
                    if (targetDeleted) {
                        deleteJournalRowSafely(entry.opId)
                    }
                } else {
                    // Crash occurred before DB delete commit: keep package intact and clear journal.
                    deleteJournalRowSafely(entry.opId)
                }
            }
            else -> deleteJournalRowSafely(entry.opId)
        }
    }

    /**
     * Deletes [relPath] only if it is non-null, non-blank, and safely contained inside [expectedDir].
     * - Returns `true` when [relPath] is `null` (no path recorded for that stage) or file is confirmed absent/deleted.
     * - Returns `false` if a non-null [relPath] is blank, invalid/unsafe (escapes [expectedDir]), or deletion fails,
     *   ensuring callers treat it as a recovery failure and retain the journal entry.
     */
    private fun deleteRelFileIfExists(relPath: String?, expectedDir: File): Boolean {
        if (relPath == null) return true
        if (relPath.isBlank()) return false
        val file = runCatching { resolveContainedFile(relPath, expectedDir) }.getOrNull() ?: return false
        return !file.exists() || safeDeleteFile(file)
    }

    private fun ensureDirectoriesExist() {
        if (!packagesRootDir.exists()) packagesRootDir.mkdirs()
        if (!stagingDir.exists()) stagingDir.mkdirs()
        if (!activeDir.exists()) activeDir.mkdirs()
    }

    private fun cleanupOrphanStagingFiles() {
        val files = stagingDir.listFiles() ?: return
        for (f in files) {
            if (f.isFile && UUID_TMP_FILE_REGEX.matches(f.name)) {
                safeDeleteFile(f)
            }
        }
    }

    private suspend fun cleanupOrphanActiveUuidFiles() {
        val referencedRelPaths = dbHelper.runRead { db ->
            val refs = HashSet<String>()
            for (rec in queryInstalledRecordsLocked(db)) {
                refs.add(rec.manifestRelPath)
            }
            for (j in queryJournalLocked(db)) {
                refs.add(j.targetRelPath)
                j.backupRelPath?.let { refs.add(it) }
            }
            refs
        }

        val files = activeDir.listFiles() ?: return
        for (f in files) {
            if (!f.isFile) continue
            // Only remove MORVAX app-generated UUID `.json` files that have no DB or journal reference.
            // Never blindly delete unknown or unexpected non-UUID files.
            if (UUID_JSON_FILE_REGEX.matches(f.name)) {
                val relPath = "active/${f.name}"
                if (relPath !in referencedRelPaths) {
                    safeDeleteFile(f)
                }
            }
        }
    }

    private fun resolveContainedFile(relPath: String, expectedBaseDir: File): File {
        val candidate = File(packagesRootDir, relPath).canonicalFile
        val baseCanonical = expectedBaseDir.canonicalFile
        val prefix = baseCanonical.path + File.separator
        if (!candidate.path.startsWith(prefix)) {
            throw SecurityException("Package path escapes permitted base directory.")
        }
        return candidate
    }

    private suspend fun writeCanonicalBytesWithSync(target: File, bytes: ByteArray) {
        withContext(Dispatchers.IO) {
            FileOutputStream(target).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
        }
    }

    private fun readBoundedFileBytes(file: File): ByteArray? {
        return try {
            val len = file.length()
            if (len <= 0L || len > CapabilityBounds.MAX_PACKAGE_BYTES.toLong()) {
                return null
            }
            file.readBytes()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun safeDeleteFile(file: File): Boolean {
        return try {
            if (!file.exists()) true else file.delete()
        } catch (_: SecurityException) {
            false
        }
    }

    private suspend fun deleteJournalRowSafely(opId: String) {
        try {
            dbHelper.runWriteTransaction { db ->
                deleteJournalLocked(db, opId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SQLiteException) {
            // Retain journal if deletion fails so next startup retries.
        }
    }

    private fun pruneWorkflowRunHistoryLocked(db: SQLiteDatabase) {
        db.execSQL(
            """
            DELETE FROM ${MorvaxCapabilityDbHelper.TABLE_WORKFLOW_RUNS}
            WHERE ${MorvaxCapabilityDbHelper.COL_RUN_ID} NOT IN (
                SELECT ${MorvaxCapabilityDbHelper.COL_RUN_ID}
                FROM ${MorvaxCapabilityDbHelper.TABLE_WORKFLOW_RUNS}
                ORDER BY ${MorvaxCapabilityDbHelper.COL_STARTED_AT_MS} DESC
                LIMIT ${CapabilityBounds.MAX_WORKFLOW_RUN_HISTORY}
            )
            """.trimIndent()
        )
    }

    private fun insertJournalLocked(
        db: SQLiteDatabase,
        opId: String,
        opType: String,
        capabilityId: String,
        stagingRelPath: String?,
        targetRelPath: String,
        backupRelPath: String?,
        sha256Digest: String,
        journalState: String,
        createdAtMs: Long
    ) {
        val cv = ContentValues().apply {
            put(MorvaxCapabilityDbHelper.COL_OP_ID, opId)
            put(MorvaxCapabilityDbHelper.COL_OP_TYPE, opType)
            put(MorvaxCapabilityDbHelper.COL_CAPABILITY_ID, capabilityId)
            if (stagingRelPath != null) put(MorvaxCapabilityDbHelper.COL_STAGING_REL_PATH, stagingRelPath) else putNull(MorvaxCapabilityDbHelper.COL_STAGING_REL_PATH)
            put(MorvaxCapabilityDbHelper.COL_TARGET_REL_PATH, targetRelPath)
            if (backupRelPath != null) put(MorvaxCapabilityDbHelper.COL_BACKUP_REL_PATH, backupRelPath) else putNull(MorvaxCapabilityDbHelper.COL_BACKUP_REL_PATH)
            put(MorvaxCapabilityDbHelper.COL_SHA256_DIGEST, sha256Digest)
            put(MorvaxCapabilityDbHelper.COL_JOURNAL_STATE, journalState)
            put(MorvaxCapabilityDbHelper.COL_CREATED_AT_MS, createdAtMs)
        }
        db.insertOrThrow(MorvaxCapabilityDbHelper.TABLE_PACKAGE_JOURNAL, null, cv)
    }

    private fun updateJournalStateLocked(db: SQLiteDatabase, opId: String, newState: String) {
        val cv = ContentValues().apply {
            put(MorvaxCapabilityDbHelper.COL_JOURNAL_STATE, newState)
        }
        db.update(
            MorvaxCapabilityDbHelper.TABLE_PACKAGE_JOURNAL,
            cv,
            "${MorvaxCapabilityDbHelper.COL_OP_ID} = ?",
            arrayOf(opId)
        )
    }

    private fun deleteJournalLocked(db: SQLiteDatabase, opId: String) {
        db.delete(
            MorvaxCapabilityDbHelper.TABLE_PACKAGE_JOURNAL,
            "${MorvaxCapabilityDbHelper.COL_OP_ID} = ?",
            arrayOf(opId)
        )
    }

    private fun queryJournalLocked(db: SQLiteDatabase): List<JournalEntry> {
        val list = mutableListOf<JournalEntry>()
        db.query(
            MorvaxCapabilityDbHelper.TABLE_PACKAGE_JOURNAL,
            null,
            null,
            null,
            null,
            null,
            "${MorvaxCapabilityDbHelper.COL_CREATED_AT_MS} ASC"
        ).use { cursor ->
            val opIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_OP_ID)
            val typeIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_OP_TYPE)
            val capIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_CAPABILITY_ID)
            val stgIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_STAGING_REL_PATH)
            val tgtIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_TARGET_REL_PATH)
            val bkpIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_BACKUP_REL_PATH)
            val shaIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_SHA256_DIGEST)
            val jsIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_JOURNAL_STATE)

            while (cursor.moveToNext()) {
                list.add(
                    JournalEntry(
                        opId = cursor.getString(opIdx),
                        opType = cursor.getString(typeIdx),
                        capabilityId = cursor.getString(capIdx),
                        stagingRelPath = if (cursor.isNull(stgIdx)) null else cursor.getString(stgIdx),
                        targetRelPath = cursor.getString(tgtIdx),
                        backupRelPath = if (cursor.isNull(bkpIdx)) null else cursor.getString(bkpIdx),
                        sha256Digest = cursor.getString(shaIdx),
                        journalState = cursor.getString(jsIdx)
                    )
                )
            }
        }
        return list
    }

    private fun queryInstalledByIdLocked(db: SQLiteDatabase, id: String): InstalledCapabilityRecord? {
        db.query(
            MorvaxCapabilityDbHelper.TABLE_INSTALLED_CAPABILITIES,
            null,
            "${MorvaxCapabilityDbHelper.COL_ID} = ?",
            arrayOf(id),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return readInstalledFromCursor(cursor)
        }
    }

    private fun queryInstalledRecordsLocked(db: SQLiteDatabase): List<InstalledCapabilityRecord> {
        val list = mutableListOf<InstalledCapabilityRecord>()
        db.query(
            MorvaxCapabilityDbHelper.TABLE_INSTALLED_CAPABILITIES,
            null,
            null,
            null,
            null,
            null,
            "${MorvaxCapabilityDbHelper.COL_INSTALLED_AT_MS} ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readInstalledFromCursor(cursor))
            }
        }
        return list
    }

    private fun readInstalledFromCursor(cursor: Cursor): InstalledCapabilityRecord {
        return InstalledCapabilityRecord(
            id = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_ID)),
            source = CapabilitySource.valueOf(cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_SOURCE))),
            packageType = CapabilityType.valueOf(cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_PACKAGE_TYPE))),
            version = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_VERSION)),
            status = CapabilityStatus.valueOf(cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_STATUS))),
            sha256Digest = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_SHA256_DIGEST)),
            manifestRelPath = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_MANIFEST_REL_PATH)),
            minCoreVersion = cursor.getInt(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_MIN_CORE_VERSION)),
            minAndroidSdk = cursor.getInt(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_MIN_ANDROID_SDK)),
            installedAtMs = cursor.getLong(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_INSTALLED_AT_MS)),
            updatedAtMs = cursor.getLong(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_UPDATED_AT_MS))
        )
    }

    private fun readApprovalFromCursor(cursor: Cursor): CapabilityApprovalRecord {
        val expIdx = cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_EXPIRES_AT_MS)
        return CapabilityApprovalRecord(
            capabilityId = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_CAPABILITY_ID)),
            packageVersion = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_PACKAGE_VERSION)),
            sha256Digest = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_SHA256_DIGEST)),
            permissionId = cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_PERMISSION_ID)),
            approvalScope = ApprovalScope.valueOf(cursor.getString(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_APPROVAL_SCOPE))),
            grantedAtMs = cursor.getLong(cursor.getColumnIndexOrThrow(MorvaxCapabilityDbHelper.COL_GRANTED_AT_MS)),
            expiresAtMs = if (cursor.isNull(expIdx)) null else cursor.getLong(expIdx)
        )
    }

    private data class JournalEntry(
        val opId: String,
        val opType: String,
        val capabilityId: String,
        val stagingRelPath: String?,
        val targetRelPath: String,
        val backupRelPath: String?,
        val sha256Digest: String,
        val journalState: String
    )

    companion object {
        private const val OP_IMPORT = "IMPORT"
        private const val OP_UPGRADE = "UPGRADE"
        private const val OP_REMOVE = "REMOVE"

        private const val STATE_STAGED = "STAGED"
        private const val STATE_FILE_MOVED = "FILE_MOVED"
        private const val STATE_UPGRADE_STAGED = "UPGRADE_STAGED"
        private const val STATE_UPGRADE_MOVED = "UPGRADE_MOVED"
        private const val STATE_UPGRADE_DB_COMMITTED = "UPGRADE_DB_COMMITTED"
        private const val STATE_PENDING_DELETE = "PENDING_DELETE"
        private const val STATE_DB_DELETED = "DB_DELETED"

        private val UUID_JSON_FILE_REGEX =
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.json$")
        private val UUID_TMP_FILE_REGEX =
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.tmp$")
    }
}
