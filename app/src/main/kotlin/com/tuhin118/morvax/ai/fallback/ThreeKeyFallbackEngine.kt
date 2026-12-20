package com.tuhin118.morvax.ai.fallback

import com.tuhin118.morvax.ai.model.AdapterImplementationStatus
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.ai.model.ApiKeySlot
import com.tuhin118.morvax.ai.model.FallbackExecutionSummary
import com.tuhin118.morvax.ai.model.KeySlotOutcome
import com.tuhin118.morvax.ai.model.KeySlotStatusSnapshot
import com.tuhin118.morvax.ai.model.ProviderRequestOutcome
import com.tuhin118.morvax.ai.model.ProviderStatusSnapshot
import com.tuhin118.morvax.ai.registry.DynamicProviderRegistry
import com.tuhin118.morvax.core.security.ApiKeyVault
import com.tuhin118.morvax.core.security.VaultError
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.security.VaultRetrieveResult
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import com.tuhin118.morvax.logs.manager.SystemLogManager
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class ThreeKeyFallbackEngine(
    private val providerRegistry: DynamicProviderRegistry,
    private val apiKeyVault: ApiKeyVault,
    private val connectivityMonitor: ConnectivityMonitor,
    private val systemLogManager: SystemLogManager
) {

    private val requestSequence = AtomicLong(0L)
    private val snapshotMutex = Mutex()

    private val _providerStatuses = MutableStateFlow<Map<String, ProviderStatusSnapshot>>(emptyMap())
    val providerStatuses: StateFlow<Map<String, ProviderStatusSnapshot>> =
        _providerStatuses.asStateFlow()

    suspend fun refreshProviderSnapshot(providerId: String): ProviderStatusSnapshot? {
        val normalizedId = DynamicProviderRegistry.normalizeProviderId(providerId) ?: return null
        val descriptor = providerRegistry.getDescriptor(normalizedId) ?: return null
        connectivityMonitor.refresh()
        val connMode = connectivityMonitor.connectionMode.value
        val slotVaultStatuses = apiKeyVault.getAllProviderKeyStatuses(normalizedId)
        val availability = providerRegistry.evaluateAvailability(normalizedId, slotVaultStatuses, connMode)
        val now = System.currentTimeMillis()

        return snapshotMutex.withLock {
            val current = _providerStatuses.value[normalizedId]
            val updated = ProviderStatusSnapshot(
                providerId = normalizedId,
                displayName = descriptor.displayName,
                availability = availability,
                primaryStatus = mergeVaultRefresh(current?.primaryStatus, ApiKeySlot.PRIMARY, slotVaultStatuses[ApiKeySlot.PRIMARY], now),
                backup1Status = mergeVaultRefresh(current?.backup1Status, ApiKeySlot.BACKUP_1, slotVaultStatuses[ApiKeySlot.BACKUP_1], now),
                backup2Status = mergeVaultRefresh(current?.backup2Status, ApiKeySlot.BACKUP_2, slotVaultStatuses[ApiKeySlot.BACKUP_2], now),
                lastActiveSlot = current?.lastActiveSlot,
                lastRequestOutcome = current?.lastRequestOutcome,
                lastCompletedRequestSeq = current?.lastCompletedRequestSeq ?: 0L,
                lastUpdatedMs = now
            )
            _providerStatuses.update { it + (normalizedId to updated) }
            updated
        }
    }

    suspend fun execute(
        request: AiRequest,
        config: AiProviderConfig
    ): AiResult {
        currentCoroutineContext().ensureActive()

        val reqSeq = requestSequence.incrementAndGet()
        val reqId = UUID.randomUUID().toString()

        val providerId = DynamicProviderRegistry.normalizeProviderId(config.providerIdKey)
            ?: return AiResult.Failure(
                AiError(
                    type = AiErrorType.PROVIDER_NOT_IMPLEMENTED,
                    userMessage = "Invalid AI provider identifier.",
                    fallbackSummary = buildSummary(reqSeq, reqId, 0, 0, null),
                    networkRequestDispatched = false
                )
            )

        val descriptor = providerRegistry.getDescriptor(providerId)
        val displayName = descriptor?.displayName ?: config.activeProviderId.displayName
        val implStatus = providerRegistry.getImplementationStatus(providerId)
        val adapter = providerRegistry.getCompatibleAdapter(providerId)

        if (adapter == null) {
            val msg = if (implStatus == AdapterImplementationStatus.INCOMPATIBLE_ADAPTER) {
                "$displayName adapter failed protocol compatibility verification."
            } else {
                "$displayName adapter is not implemented in this build."
            }
            recordTerminalNonAttemptSnapshot(
                providerId = providerId,
                displayName = displayName,
                reqSeq = reqSeq,
                connMode = connectivityMonitor.connectionMode.value,
                outcome = ProviderRequestOutcome.NOT_IMPLEMENTED
            )
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.PROVIDER_NOT_IMPLEMENTED,
                    userMessage = msg,
                    fallbackSummary = buildSummary(reqSeq, reqId, 0, 0, null),
                    networkRequestDispatched = false
                )
            )
        }

        connectivityMonitor.refresh()
        val connMode = connectivityMonitor.connectionMode.value
        if (connMode != ConnectionMode.ONLINE) {
            val msg = if (connMode == ConnectionMode.OFFLINE) {
                "Device is offline. Cloud AI is unavailable."
            } else {
                "Internet connection is unvalidated or degraded. Cloud AI cannot run reliably."
            }
            recordTerminalNonAttemptSnapshot(
                providerId = providerId,
                displayName = displayName,
                reqSeq = reqSeq,
                connMode = connMode,
                outcome = ProviderRequestOutcome.OFFLINE_OR_DEGRADED
            )
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.OFFLINE_OR_DEGRADED,
                    userMessage = msg,
                    fallbackSummary = buildSummary(reqSeq, reqId, 0, 0, null),
                    networkRequestDispatched = false
                )
            )
        }

        if (!adapter.isValidModelId(config.modelId)) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_MODEL_FORMAT,
                    userMessage = "Configured model ID format is invalid.",
                    fallbackSummary = buildSummary(reqSeq, reqId, 0, 0, null),
                    networkRequestDispatched = false
                )
            )
        }

        val latestUserMessage = request.messages.lastOrNull { it.role == AiRole.USER }
        if (request.messages.isEmpty() || latestUserMessage == null || latestUserMessage.content.isBlank()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "A non-empty user message is required.",
                    fallbackSummary = buildSummary(reqSeq, reqId, 0, 0, null),
                    networkRequestDispatched = false
                )
            )
        }
        if (latestUserMessage.content.length > AiBounds.MAX_USER_INPUT_CHARS) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "User message exceeds the ${AiBounds.MAX_USER_INPUT_CHARS} character limit.",
                    fallbackSummary = buildSummary(reqSeq, reqId, 0, 0, null),
                    networkRequestDispatched = false
                )
            )
        }

        // Strict per-request immutable slot ordering; never influenced by concurrent request states.
        val orderedSlots = ApiKeySlot.entries
        var slotsInspected = 0
        var networkAttempts = 0
        val slotUpdates = linkedMapOf<ApiKeySlot, KeySlotStatusSnapshot>()
        var lastError: AiError? = null

        for ((index, slot) in orderedSlots.withIndex()) {
            currentCoroutineContext().ensureActive()
            slotsInspected += 1
            val now = System.currentTimeMillis()

            // Each slot is decrypted at most ONCE per request inside this loop.
            when (val vaultResult = apiKeyVault.retrieveProviderKey(providerId, slot)) {
                VaultRetrieveResult.Missing -> {
                    slotUpdates[slot] = KeySlotStatusSnapshot(
                        slot = slot,
                        vaultStatus = VaultKeyStatus.MISSING,
                        lastOutcome = KeySlotOutcome.MISSING,
                        lastErrorType = null,
                        lastUpdatedSeq = reqSeq,
                        lastUpdatedMs = now
                    )
                    continue
                }

                is VaultRetrieveResult.Failure -> {
                    when (vaultResult.error) {
                        VaultError.VAULT_KEY_UNRECOVERABLE -> {
                            slotUpdates[slot] = KeySlotStatusSnapshot(
                                slot = slot,
                                vaultStatus = VaultKeyStatus.UNRECOVERABLE,
                                lastOutcome = KeySlotOutcome.VAULT_UNRECOVERABLE,
                                lastErrorType = AiErrorType.VAULT_KEY_UNRECOVERABLE,
                                lastUpdatedSeq = reqSeq,
                                lastUpdatedMs = now
                            )
                            val summary = buildSummary(reqSeq, reqId, slotsInspected, networkAttempts, null)
                            commitRequestSnapshot(
                                providerId = providerId,
                                displayName = displayName,
                                reqSeq = reqSeq,
                                connMode = connMode,
                                slotUpdates = slotUpdates,
                                usedSlot = null,
                                requestOutcome = ProviderRequestOutcome.VAULT_MASTER_KEY_UNRECOVERABLE
                            )
                            return AiResult.Failure(
                                AiError(
                                    type = AiErrorType.VAULT_KEY_UNRECOVERABLE,
                                    userMessage = vaultResult.userMessage,
                                    fallbackSummary = summary,
                                    networkRequestDispatched = false
                                )
                            )
                        }

                        VaultError.VAULT_TEMPORARY_UNAVAILABLE,
                        VaultError.STORAGE_STATE_UNCERTAIN,
                        VaultError.STORAGE_COMMIT_FAILED,
                        VaultError.CRYPTO_OPERATION_FAILED,
                        VaultError.INVALID_INPUT -> {
                            slotUpdates[slot] = KeySlotStatusSnapshot(
                                slot = slot,
                                vaultStatus = VaultKeyStatus.TEMPORARY_UNAVAILABLE,
                                lastOutcome = KeySlotOutcome.VAULT_TEMP_UNAVAILABLE,
                                lastErrorType = AiErrorType.VAULT_TEMPORARY_UNAVAILABLE,
                                lastUpdatedSeq = reqSeq,
                                lastUpdatedMs = now
                            )
                            val summary = buildSummary(reqSeq, reqId, slotsInspected, networkAttempts, null)
                            commitRequestSnapshot(
                                providerId = providerId,
                                displayName = displayName,
                                reqSeq = reqSeq,
                                connMode = connMode,
                                slotUpdates = slotUpdates,
                                usedSlot = null,
                                requestOutcome = ProviderRequestOutcome.VAULT_TEMPORARY_UNAVAILABLE
                            )
                            return AiResult.Failure(
                                AiError(
                                    type = AiErrorType.VAULT_TEMPORARY_UNAVAILABLE,
                                    userMessage = vaultResult.userMessage,
                                    fallbackSummary = summary,
                                    networkRequestDispatched = false
                                )
                            )
                        }

                        VaultError.VAULT_KEY_CORRUPTED -> {
                            // Individual slot corruption: mark CORRUPTED, never decrypt again in this request,
                            // preserve encrypted payload untouched, and fall back to next slot.
                            slotUpdates[slot] = KeySlotStatusSnapshot(
                                slot = slot,
                                vaultStatus = VaultKeyStatus.CORRUPTED,
                                lastOutcome = KeySlotOutcome.VAULT_CORRUPTED,
                                lastErrorType = AiErrorType.VAULT_KEY_CORRUPTED,
                                lastUpdatedSeq = reqSeq,
                                lastUpdatedMs = now
                            )
                            lastError = AiError(
                                type = AiErrorType.VAULT_KEY_CORRUPTED,
                                userMessage = vaultResult.userMessage,
                                networkRequestDispatched = false
                            )
                            if (index < orderedSlots.lastIndex) {
                                logFallbackTransition(
                                    providerId = providerId,
                                    failedSlot = slot,
                                    errorType = AiErrorType.VAULT_KEY_CORRUPTED,
                                    httpStatus = null,
                                    attemptCount = networkAttempts
                                )
                            }
                        }
                    }
                }

                is VaultRetrieveResult.Success -> {
                    currentCoroutineContext().ensureActive()

                    val callResult = adapter.generate(
                        request = request,
                        config = config,
                        apiKey = vaultResult.apiKey
                    )

                    when (callResult) {
                        is AiResult.Success -> {
                            // Correction 3: Increment networkAttempts ONLY for actual dispatched HTTP requests.
                            networkAttempts += 1
                            slotUpdates[slot] = KeySlotStatusSnapshot(
                                slot = slot,
                                vaultStatus = VaultKeyStatus.PRESENT,
                                lastOutcome = KeySlotOutcome.SUCCESS,
                                lastErrorType = null,
                                lastUpdatedSeq = reqSeq,
                                lastUpdatedMs = System.currentTimeMillis()
                            )
                            val summary = buildSummary(
                                reqSeq = reqSeq,
                                reqId = reqId,
                                slotsInspected = slotsInspected,
                                networkAttempts = networkAttempts,
                                usedSlot = slot
                            )
                            commitRequestSnapshot(
                                providerId = providerId,
                                displayName = displayName,
                                reqSeq = reqSeq,
                                connMode = connMode,
                                slotUpdates = slotUpdates,
                                usedSlot = slot,
                                requestOutcome = ProviderRequestOutcome.SUCCESS
                            )
                            return AiResult.Success(
                                callResult.response.copy(
                                    usedSlot = slot,
                                    fallbackSummary = summary
                                )
                            )
                        }

                        is AiResult.Failure -> {
                            val err = callResult.error
                            if (err.networkRequestDispatched) {
                                networkAttempts += 1
                            }

                            val decision = classifyFallbackDecision(err.type)
                            slotUpdates[slot] = KeySlotStatusSnapshot(
                                slot = slot,
                                vaultStatus = VaultKeyStatus.PRESENT,
                                lastOutcome = decision.slotOutcome,
                                lastErrorType = err.type,
                                lastUpdatedSeq = reqSeq,
                                lastUpdatedMs = System.currentTimeMillis()
                            )
                            lastError = err

                            if (!decision.eligibleForFallback) {
                                val summary = buildSummary(
                                    reqSeq = reqSeq,
                                    reqId = reqId,
                                    slotsInspected = slotsInspected,
                                    networkAttempts = networkAttempts,
                                    usedSlot = if (err.networkRequestDispatched) slot else null
                                )
                                commitRequestSnapshot(
                                    providerId = providerId,
                                    displayName = displayName,
                                    reqSeq = reqSeq,
                                    connMode = connMode,
                                    slotUpdates = slotUpdates,
                                    usedSlot = if (err.networkRequestDispatched) slot else null,
                                    requestOutcome = ProviderRequestOutcome.NON_FALLBACK_ERROR
                                )
                                return AiResult.Failure(err.copy(fallbackSummary = summary))
                            }

                            if (index < orderedSlots.lastIndex) {
                                logFallbackTransition(
                                    providerId = providerId,
                                    failedSlot = slot,
                                    errorType = err.type,
                                    httpStatus = err.httpStatusCode,
                                    attemptCount = networkAttempts
                                )
                            }
                        }
                    }
                }
            }
        }

        val summary = buildSummary(
            reqSeq = reqSeq,
            reqId = reqId,
            slotsInspected = slotsInspected,
            networkAttempts = networkAttempts,
            usedSlot = null
        )

        if (networkAttempts == 0) {
            val allMissing = slotUpdates.values.all { it.lastOutcome == KeySlotOutcome.MISSING }
            val anyCorrupted = slotUpdates.values.any { it.lastOutcome == KeySlotOutcome.VAULT_CORRUPTED }
            val outcome = if (allMissing) {
                ProviderRequestOutcome.MISSING_ALL_KEYS
            } else {
                ProviderRequestOutcome.ALL_KEYS_EXHAUSTED_OR_FAILED
            }
            commitRequestSnapshot(
                providerId = providerId,
                displayName = displayName,
                reqSeq = reqSeq,
                connMode = connMode,
                slotUpdates = slotUpdates,
                usedSlot = null,
                requestOutcome = outcome
            )
            return when {
                allMissing -> {
                    AiResult.Failure(
                        AiError(
                            type = AiErrorType.MISSING_API_KEY,
                            userMessage = "No API key configured for $displayName across Primary, Backup 1, or Backup 2 slots.",
                            fallbackSummary = summary,
                            networkRequestDispatched = false
                        )
                    )
                }
                anyCorrupted && lastError?.type == AiErrorType.VAULT_KEY_CORRUPTED -> {
                    AiResult.Failure(
                        AiError(
                            type = AiErrorType.VAULT_KEY_CORRUPTED,
                            userMessage = "All configured API key slots for $displayName are corrupted; clear and re-save them in Settings.",
                            fallbackSummary = summary,
                            networkRequestDispatched = false
                        )
                    )
                }
                else -> {
                    AiResult.Failure(
                        (lastError ?: AiError(
                            type = AiErrorType.INVALID_REQUEST,
                            userMessage = "Request failed local validation before reaching $displayName.",
                            networkRequestDispatched = false
                        )).copy(fallbackSummary = summary)
                    )
                }
            }
        }

        val finalErrorType = lastError?.type ?: AiErrorType.UNKNOWN
        systemLogManager.log(
            eventCode = SystemLogEventCode.API_KEY_ALL_SLOTS_FAILED,
            source = SystemLogSource.THREE_KEY_FALLBACK_ENGINE,
            metadata = buildMap {
                put(LogMetadataKey.PROVIDER_ID, LogScalar.Text(providerId))
                put(LogMetadataKey.ATTEMPT_COUNT, LogScalar.IntVal(networkAttempts))
                put(LogMetadataKey.ERROR_TYPE, LogScalar.Text(finalErrorType.name))
                lastError?.httpStatusCode?.let { put(LogMetadataKey.HTTP_STATUS, LogScalar.IntVal(it)) }
            }
        )

        commitRequestSnapshot(
            providerId = providerId,
            displayName = displayName,
            reqSeq = reqSeq,
            connMode = connMode,
            slotUpdates = slotUpdates,
            usedSlot = null,
            requestOutcome = ProviderRequestOutcome.ALL_KEYS_EXHAUSTED_OR_FAILED
        )

        val detailSuffix = lastError?.userMessage?.let { " $it" }.orEmpty()
        return AiResult.Failure(
            AiError(
                type = finalErrorType,
                httpStatusCode = lastError?.httpStatusCode,
                userMessage = "All configured API key slots for $displayName failed ($networkAttempts attempt(s)).$detailSuffix",
                fallbackSummary = summary
            )
        )
    }

    private fun classifyFallbackDecision(errorType: AiErrorType): FallbackDecision {
        return when (errorType) {
            AiErrorType.RATE_LIMIT -> FallbackDecision(KeySlotOutcome.RATE_LIMITED, true)
            AiErrorType.QUOTA_EXHAUSTED -> FallbackDecision(KeySlotOutcome.QUOTA_EXHAUSTED, true)
            AiErrorType.RATE_LIMIT_OR_QUOTA -> FallbackDecision(KeySlotOutcome.RATE_LIMIT_OR_QUOTA, true)
            AiErrorType.UNAUTHENTICATED -> FallbackDecision(KeySlotOutcome.AUTH_FAILED_401, true)
            AiErrorType.INVALID_API_KEY -> FallbackDecision(KeySlotOutcome.INVALID_KEY_400, true)
            AiErrorType.API_KEY_RESTRICTED -> FallbackDecision(KeySlotOutcome.RESTRICTED_403, true)
            AiErrorType.PROJECT_PERMISSION_DENIED -> FallbackDecision(KeySlotOutcome.PROJECT_PERMISSION_403, true)
            AiErrorType.PERMISSION_DENIED -> FallbackDecision(KeySlotOutcome.PERMISSION_DENIED_403, false)
            else -> FallbackDecision(KeySlotOutcome.NON_FALLBACK_ERROR, false)
        }
    }

    private fun logFallbackTransition(
        providerId: String,
        failedSlot: ApiKeySlot,
        errorType: AiErrorType,
        httpStatus: Int?,
        attemptCount: Int
    ) {
        val metadata = buildMap {
            put(LogMetadataKey.PROVIDER_ID, LogScalar.Text(providerId))
            put(LogMetadataKey.KEY_SLOT, LogScalar.Text(failedSlot.name))
            put(LogMetadataKey.ERROR_TYPE, LogScalar.Text(errorType.name))
            put(LogMetadataKey.ATTEMPT_COUNT, LogScalar.IntVal(attemptCount))
            if (httpStatus != null) {
                put(LogMetadataKey.HTTP_STATUS, LogScalar.IntVal(httpStatus))
            }
        }
        systemLogManager.log(
            eventCode = SystemLogEventCode.API_KEY_FALLBACK_TRIGGERED,
            source = SystemLogSource.THREE_KEY_FALLBACK_ENGINE,
            metadata = metadata
        )
    }

    private suspend fun recordTerminalNonAttemptSnapshot(
        providerId: String,
        displayName: String,
        reqSeq: Long,
        connMode: ConnectionMode,
        outcome: ProviderRequestOutcome
    ) {
        commitRequestSnapshot(
            providerId = providerId,
            displayName = displayName,
            reqSeq = reqSeq,
            connMode = connMode,
            slotUpdates = emptyMap(),
            usedSlot = null,
            requestOutcome = outcome
        )
    }

    /**
     * Correction 2: Never invokes `apiKeyVault.getAllProviderKeyStatuses()` (no second decryption pass).
     * Reuses vault statuses discovered during this request (`slotUpdates`) and preserves prior
     * vault status for any slot not inspected by this request.
     */
    private suspend fun commitRequestSnapshot(
        providerId: String,
        displayName: String,
        reqSeq: Long,
        connMode: ConnectionMode,
        slotUpdates: Map<ApiKeySlot, KeySlotStatusSnapshot>,
        usedSlot: ApiKeySlot?,
        requestOutcome: ProviderRequestOutcome
    ) {
        val now = System.currentTimeMillis()

        snapshotMutex.withLock {
            val current = _providerStatuses.value[providerId]
            val primary = mergeSlotUpdate(current?.primaryStatus, ApiKeySlot.PRIMARY, slotUpdates[ApiKeySlot.PRIMARY], now)
            val backup1 = mergeSlotUpdate(current?.backup1Status, ApiKeySlot.BACKUP_1, slotUpdates[ApiKeySlot.BACKUP_1], now)
            val backup2 = mergeSlotUpdate(current?.backup2Status, ApiKeySlot.BACKUP_2, slotUpdates[ApiKeySlot.BACKUP_2], now)

            val effectiveVaultStatuses = mapOf(
                ApiKeySlot.PRIMARY to primary.vaultStatus,
                ApiKeySlot.BACKUP_1 to backup1.vaultStatus,
                ApiKeySlot.BACKUP_2 to backup2.vaultStatus
            )
            val availability = providerRegistry.evaluateAvailability(providerId, effectiveVaultStatuses, connMode)

            val shouldAdvanceHeader = reqSeq >= (current?.lastCompletedRequestSeq ?: 0L)
            val nextSnapshot = ProviderStatusSnapshot(
                providerId = providerId,
                displayName = displayName,
                availability = availability,
                primaryStatus = primary,
                backup1Status = backup1,
                backup2Status = backup2,
                lastActiveSlot = if (shouldAdvanceHeader) usedSlot else current?.lastActiveSlot,
                lastRequestOutcome = if (shouldAdvanceHeader) requestOutcome else current?.lastRequestOutcome,
                lastCompletedRequestSeq = if (shouldAdvanceHeader) reqSeq else (current?.lastCompletedRequestSeq ?: 0L),
                lastUpdatedMs = now
            )
            _providerStatuses.update { it + (providerId to nextSnapshot) }
        }
    }

    private fun mergeSlotUpdate(
        existing: KeySlotStatusSnapshot?,
        slot: ApiKeySlot,
        candidate: KeySlotStatusSnapshot?,
        now: Long
    ): KeySlotStatusSnapshot {
        val current = existing ?: KeySlotStatusSnapshot(slot = slot)
        return if (candidate != null && candidate.lastUpdatedSeq >= current.lastUpdatedSeq) {
            candidate
        } else {
            current.copy(lastUpdatedMs = current.lastUpdatedMs ?: now)
        }
    }

    private fun mergeVaultRefresh(
        existing: KeySlotStatusSnapshot?,
        slot: ApiKeySlot,
        vaultStatus: VaultKeyStatus?,
        now: Long
    ): KeySlotStatusSnapshot {
        val current = existing ?: KeySlotStatusSnapshot(slot = slot)
        val resolved = vaultStatus ?: VaultKeyStatus.MISSING
        val outcome = if (resolved == VaultKeyStatus.MISSING) KeySlotOutcome.MISSING else current.lastOutcome
        return current.copy(
            vaultStatus = resolved,
            lastOutcome = outcome,
            lastUpdatedMs = now
        )
    }

    private fun buildSummary(
        reqSeq: Long,
        reqId: String,
        slotsInspected: Int,
        networkAttempts: Int,
        usedSlot: ApiKeySlot?
    ): FallbackExecutionSummary {
        return FallbackExecutionSummary(
            requestSeq = reqSeq,
            requestId = reqId,
            slotsInspected = slotsInspected,
            networkAttempts = networkAttempts,
            fallbackAttemptCount = (networkAttempts - 1).coerceAtLeast(0),
            usedSlot = usedSlot
        )
    }

    private data class FallbackDecision(
        val slotOutcome: KeySlotOutcome,
        val eligibleForFallback: Boolean
    )
}
