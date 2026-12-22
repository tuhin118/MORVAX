package com.tuhin118.morvax.ui.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tuhin118.morvax.ai.manager.AiProviderConfigRepository
import com.tuhin118.morvax.ai.manager.AiProviderManager
import com.tuhin118.morvax.ai.manager.ConfigUpdateResult
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.ai.model.ApiKeySlot
import com.tuhin118.morvax.ai.model.ProviderStatusSnapshot
import com.tuhin118.morvax.capability.model.ApprovalScope
import com.tuhin118.morvax.capability.model.CloudConsentGrant
import com.tuhin118.morvax.capability.model.PermissionRequirement
import com.tuhin118.morvax.capability.permission.CapabilityPermissionEvaluator
import com.tuhin118.morvax.capability.permission.PermissionEvaluationResult
import com.tuhin118.morvax.capability.registry.CapabilityImportOutcome
import com.tuhin118.morvax.capability.registry.CapabilityMutationOutcome
import com.tuhin118.morvax.capability.registry.CapabilityRegistry
import com.tuhin118.morvax.capability.registry.CapabilityVerifyOutcome
import com.tuhin118.morvax.core.security.ApiKeyVault
import com.tuhin118.morvax.core.security.VaultClearResult
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.security.VaultSaveResult
import com.tuhin118.morvax.core.state.ActiveAiProviderUiState
import com.tuhin118.morvax.core.state.AiErrorUiState
import com.tuhin118.morvax.core.state.AiProcessingPhase
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.core.state.IntentUiSnapshot
import com.tuhin118.morvax.core.state.MorvaxActivityState
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.core.state.PendingPackageUpgradeUi
import com.tuhin118.morvax.core.state.PendingWorkflowRunConfirmationUi
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting
import com.tuhin118.morvax.core.state.SlotFeedbackUi
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import com.tuhin118.morvax.core.system.DeviceDiagnostics
import com.tuhin118.morvax.data.model.LocalCommandType
import com.tuhin118.morvax.data.model.MemoryCategory
import com.tuhin118.morvax.data.model.MessageRole
import com.tuhin118.morvax.data.repository.ConversationRepository
import com.tuhin118.morvax.data.repository.MemoryRepository
import com.tuhin118.morvax.data.repository.PreferencesRepository
import com.tuhin118.morvax.intent.engine.IntentUnderstandingEngine
import com.tuhin118.morvax.intent.model.IntentAnalysisResult
import com.tuhin118.morvax.intent.model.IntentBounds
import com.tuhin118.morvax.intent.model.IntentEngineResult
import com.tuhin118.morvax.intent.model.IntentType
import com.tuhin118.morvax.logs.manager.SystemLogManager
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSeverity
import com.tuhin118.morvax.logs.model.SystemLogSource
import com.tuhin118.morvax.workflow.planner.WorkflowExecutionPlan
import com.tuhin118.morvax.workflow.planner.WorkflowPlanResult
import com.tuhin118.morvax.workflow.planner.WorkflowPlanner
import com.tuhin118.morvax.workflow.runtime.WorkflowRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MorvaxWorkspaceViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val conversationRepository: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val connectivityMonitor: ConnectivityMonitor,
    private val deviceDiagnostics: DeviceDiagnostics,
    private val apiKeyVault: ApiKeyVault,
    private val aiProviderConfigRepository: AiProviderConfigRepository,
    private val aiProviderManager: AiProviderManager,
    private val intentUnderstandingEngine: IntentUnderstandingEngine,
    private val systemLogManager: SystemLogManager,
    private val capabilityRegistry: CapabilityRegistry,
    private val capabilityPermissionEvaluator: CapabilityPermissionEvaluator,
    private val workflowPlanner: WorkflowPlanner,
    private val workflowRuntime: WorkflowRuntime
) : ViewModel() {

    private enum class ActiveProviderOp {
        NONE,
        KEY_OPERATION,
        PROVIDER_SELECTION,
        CONFIG_UPDATE
    }

    private val _uiState = MutableStateFlow(
        MorvaxWorkspaceUiState(
            connectionMode = connectivityMonitor.connectionMode.value,
            preferences = preferencesRepository.preferences.value,
            diagnostics = deviceDiagnostics.capture(),
            activeAiProvider = mapConfigToUiState(
                config = aiProviderConfigRepository.config.value,
                current = ActiveAiProviderUiState(
                    providerDescriptors = aiProviderManager.getAllProviderDescriptors()
                )
            )
        )
    )
    val uiState: StateFlow<MorvaxWorkspaceUiState> = _uiState.asStateFlow()

    private var activeOperationJob: Job? = null
    private var activeOperationToken: Long = 0L

    private val activeProviderOp = AtomicReference(ActiveProviderOp.NONE)
    private val keyOperationMutex = Mutex()
    private val configOperationMutex = Mutex()

    private val capabilityOpAdmission = AtomicBoolean(false)
    private val capabilityOpMutex = Mutex()
    private var pendingUpgradeBytes: ByteArray? = null
    private var pendingRunPlan: WorkflowExecutionPlan? = null
    private var pendingApprovalReqs: List<PermissionRequirement> = emptyList()

    private var lastLoggedVaultStatus: VaultKeyStatus? = null
    private var lastDiagnosticLogAtMs: Long = 0L

    init {
        observeSources()
        bootstrapLocalStores()
    }

    private fun observeSources() {
        viewModelScope.launch {
            connectivityMonitor.connectionMode.collectLatest { mode ->
                _uiState.update { it.copy(connectionMode = mode) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.preferences.collectLatest { prefs ->
                _uiState.update { it.copy(preferences = prefs) }
            }
        }
        viewModelScope.launch {
            conversationRepository.messages.collectLatest { list ->
                _uiState.update { it.copy(messages = list) }
            }
        }
        viewModelScope.launch {
            memoryRepository.memoryItems.collectLatest { items ->
                _uiState.update { it.copy(memoryItems = items) }
            }
        }
        viewModelScope.launch {
            aiProviderConfigRepository.config.collectLatest { config ->
                _uiState.update { state ->
                    val providerChanged = state.activeAiProvider.providerIdKey != config.providerIdKey
                    val snapshot = aiProviderManager.providerStatuses.value[config.providerIdKey]
                    val resolvedKeyStatus = resolveSummaryVaultStatus(snapshot)
                        ?: if (providerChanged) VaultKeyStatus.MISSING else state.activeAiProvider.keyStatus
                    state.copy(
                        activeAiProvider = mapConfigToUiState(
                            config = config,
                            current = state.activeAiProvider.copy(
                                keyStatus = resolvedKeyStatus,
                                providerDescriptors = aiProviderManager.getAllProviderDescriptors(),
                                activeProviderSnapshot = if (providerChanged) snapshot else (snapshot ?: state.activeAiProvider.activeProviderSnapshot),
                                slotFeedbackMessages = if (providerChanged) emptyMap() else state.activeAiProvider.slotFeedbackMessages,
                                vaultFeedbackMessage = if (providerChanged) null else state.activeAiProvider.vaultFeedbackMessage
                            )
                        )
                    )
                }
            }
        }
        viewModelScope.launch {
            aiProviderManager.providerStatuses.collectLatest { snapshotsMap ->
                _uiState.update { state ->
                    val activeKey = state.activeAiProvider.providerIdKey
                    val snapshot = snapshotsMap[activeKey]
                    val summaryStatus = resolveSummaryVaultStatus(snapshot) ?: state.activeAiProvider.keyStatus
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            keyStatus = summaryStatus,
                            activeProviderSnapshot = snapshot ?: state.activeAiProvider.activeProviderSnapshot,
                            providerDescriptors = aiProviderManager.getAllProviderDescriptors()
                        )
                    )
                }
            }
        }
        viewModelScope.launch {
            capabilityRegistry.capabilities.collectLatest { list ->
                _uiState.update { state ->
                    state.copy(capabilityState = state.capabilityState.copy(capabilities = list))
                }
            }
        }
        viewModelScope.launch {
            capabilityRegistry.recentRuns.collectLatest { runs ->
                _uiState.update { state ->
                    state.copy(capabilityState = state.capabilityState.copy(recentRuns = runs))
                }
            }
        }
        viewModelScope.launch {
            workflowRuntime.activeSnapshot.collectLatest { runSnap ->
                _uiState.update { state ->
                    state.copy(capabilityState = state.capabilityState.copy(activeRun = runSnap))
                }
            }
        }
    }

    private fun bootstrapLocalStores() {
        val token = nextOperationToken()
        activeOperationJob = viewModelScope.launch {
            try {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.EXECUTING,
                        isOperationActive = true,
                        statusDetail = "Loading local foundation..."
                    )
                }
                val savedThreadId = preferencesRepository.preferences.value.activeThreadId
                val resolvedId = conversationRepository.ensureThreadAndLoad(savedThreadId)
                if (resolvedId != savedThreadId) {
                    preferencesRepository.setActiveThreadId(resolvedId)
                }
                memoryRepository.loadAllConsented()
                capabilityRegistry.initialize()

                val snapshot = aiProviderManager.refreshActiveProviderStatus()
                val keyStatus = resolveSummaryVaultStatus(snapshot) ?: aiProviderManager.getActiveKeyStatus()
                val diagSnapshot = deviceDiagnostics.capture()

                if (isCurrentToken(token) && isActive) {
                    lastLoggedVaultStatus = keyStatus
                    systemLogManager.log(
                        eventCode = SystemLogEventCode.LOCAL_STORES_READY,
                        source = SystemLogSource.WORKSPACE_VIEW_MODEL,
                        metadata = mapOf(
                            LogMetadataKey.SDK_INT to LogScalar.IntVal(diagSnapshot.sdkInt),
                            LogMetadataKey.RAM_FREE_MB to LogScalar.LongVal(diagSnapshot.availableRamMb),
                            LogMetadataKey.RAM_TOTAL_MB to LogScalar.LongVal(diagSnapshot.totalRamMb),
                            LogMetadataKey.VAULT_STATUS to LogScalar.Text(keyStatus.name),
                            LogMetadataKey.ITEM_COUNT to LogScalar.IntVal(memoryRepository.memoryItems.value.size)
                        )
                    )

                    _uiState.update { state ->
                        state.copy(
                            activityState = MorvaxActivityState.IDLE,
                            isOperationActive = false,
                            statusDetail = "MORVAX Ready",
                            diagnostics = diagSnapshot,
                            activeAiProvider = state.activeAiProvider.copy(
                                keyStatus = keyStatus,
                                providerDescriptors = aiProviderManager.getAllProviderDescriptors(),
                                activeProviderSnapshot = snapshot ?: state.activeAiProvider.activeProviderSnapshot
                            )
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.LOCAL_STORES_INIT_FAILED,
                    source = SystemLogSource.WORKSPACE_VIEW_MODEL
                )
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Database initialization failed",
                            transientNotice = "Local database failed to initialize."
                        )
                    }
                }
            } finally {
                if (isCurrentToken(token) && _uiState.value.isOperationActive) {
                    _uiState.update { it.copy(isOperationActive = false) }
                }
            }
        }
    }

    fun onEvent(event: MorvaxControlEvent) {
        when (event) {
            is MorvaxControlEvent.UpdateDraftInput -> {
                _uiState.update { it.copy(draftInput = event.text) }
            }
            MorvaxControlEvent.SubmitInput -> handleSubmitInput()
            MorvaxControlEvent.CancelActiveOperation -> cancelAndReset("Operation cancelled")
            MorvaxControlEvent.StopSession -> cancelAndReset("Session stopped")
            is MorvaxControlEvent.DeleteMessage -> handleDeleteMessage(event.messageId)
            MorvaxControlEvent.ClearActiveThread -> handleClearActiveThread()
            is MorvaxControlEvent.SelectPerformanceProfile -> updatePerformanceProfile(event.profile)
            is MorvaxControlEvent.SelectReducedMotion -> updateReducedMotion(event.setting)
            is MorvaxControlEvent.CreateMemoryWithConsent -> handleCreateMemory(event)
            is MorvaxControlEvent.UpdateMemoryWithConsent -> handleUpdateMemory(event)
            is MorvaxControlEvent.DeleteMemory -> handleDeleteMemory(event.memoryId)
            MorvaxControlEvent.ClearAllMemory -> handleClearAllMemory()
            MorvaxControlEvent.RefreshSystemInfo -> refreshSystemAndVaultStatus()
            MorvaxControlEvent.DismissNotice -> {
                _uiState.update { it.copy(transientNotice = null) }
            }
            is MorvaxControlEvent.SaveApiKey -> {
                handleSaveProviderApiKey(
                    providerIdKey = _uiState.value.activeAiProvider.providerIdKey,
                    slot = ApiKeySlot.PRIMARY,
                    rawApiKey = event.rawApiKey
                )
            }
            MorvaxControlEvent.ClearApiKey -> {
                handleClearProviderApiKey(
                    providerIdKey = _uiState.value.activeAiProvider.providerIdKey,
                    slot = ApiKeySlot.PRIMARY
                )
            }
            is MorvaxControlEvent.SaveProviderApiKey -> {
                handleSaveProviderApiKey(
                    providerIdKey = event.providerIdKey,
                    slot = event.slot,
                    rawApiKey = event.rawApiKey
                )
            }
            is MorvaxControlEvent.ClearProviderApiKey -> {
                handleClearProviderApiKey(
                    providerIdKey = event.providerIdKey,
                    slot = event.slot
                )
            }
            is MorvaxControlEvent.SelectActiveProvider -> handleSelectActiveProvider(event.providerIdKey)
            is MorvaxControlEvent.UpdateModelId -> handleUpdateModelId(event.modelId)
            is MorvaxControlEvent.UpdateTimeouts -> handleUpdateTimeouts(
                event.connectTimeoutMs,
                event.readTimeoutMs
            )
            is MorvaxControlEvent.UpdateMaxOutputTokens -> handleUpdateMaxOutputTokens(
                event.maxOutputTokens
            )
            MorvaxControlEvent.RefreshAiStatus -> refreshSystemAndVaultStatus()
            MorvaxControlEvent.DismissAiError -> {
                _uiState.update { state ->
                    val resetActivity = if (state.activityState == MorvaxActivityState.ERROR) {
                        MorvaxActivityState.IDLE
                    } else {
                        state.activityState
                    }
                    state.copy(
                        activityState = resetActivity,
                        aiProcessingPhase = if (state.aiProcessingPhase == AiProcessingPhase.FAILED) {
                            AiProcessingPhase.IDLE
                        } else {
                            state.aiProcessingPhase
                        },
                        statusDetail = if (resetActivity == MorvaxActivityState.IDLE) "MORVAX Ready" else state.statusDetail,
                        aiErrorState = null
                    )
                }
            }
            MorvaxControlEvent.ClearClarificationState -> {
                _uiState.update { state ->
                    state.copy(
                        activeClarificationPrompt = null,
                        aiProcessingPhase = if (state.aiProcessingPhase == AiProcessingPhase.AWAITING_CLARIFICATION) {
                            AiProcessingPhase.IDLE
                        } else {
                            state.aiProcessingPhase
                        }
                    )
                }
            }
            MorvaxControlEvent.DismissProviderFeedback -> {
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            vaultFeedbackMessage = null,
                            configFeedbackMessage = null,
                            slotFeedbackMessages = emptyMap()
                        )
                    )
                }
            }
            is MorvaxControlEvent.ImportCapabilityBytes -> handleImportCapabilityBytes(event.rawBytes, upgradeConfirmed = false)
            is MorvaxControlEvent.ReportCapabilityImportReadError -> {
                _uiState.update { state ->
                    state.copy(
                        capabilityState = state.capabilityState.copy(
                            isImporting = false,
                            feedbackMessage = event.message,
                            feedbackIsError = true
                        )
                    )
                }
            }
            MorvaxControlEvent.ConfirmPendingUpgrade -> {
                val bytes = pendingUpgradeBytes
                pendingUpgradeBytes = null
                _uiState.update { state ->
                    state.copy(capabilityState = state.capabilityState.copy(pendingUpgrade = null))
                }
                if (bytes != null) {
                    handleImportCapabilityBytes(bytes, upgradeConfirmed = true)
                }
            }
            MorvaxControlEvent.CancelPendingUpgrade -> {
                pendingUpgradeBytes = null
                _uiState.update { state ->
                    state.copy(
                        capabilityState = state.capabilityState.copy(
                            pendingUpgrade = null,
                            feedbackMessage = "Package upgrade cancelled.",
                            feedbackIsError = false
                        )
                    )
                }
            }
            is MorvaxControlEvent.ActivateCapability -> handleCapabilityMutation(event.capabilityId, MutationKind.ACTIVATE)
            is MorvaxControlEvent.DisableCapability -> handleCapabilityMutation(event.capabilityId, MutationKind.DISABLE)
            is MorvaxControlEvent.RemoveCapability -> handleCapabilityMutation(event.capabilityId, MutationKind.REMOVE)
            is MorvaxControlEvent.RequestRunCapability -> handleRequestRunCapability(event.capabilityId, event.rawInputs)
            is MorvaxControlEvent.ConfirmPendingWorkflowRun -> handleConfirmPendingWorkflowRun(
                event.approvalScope,
                event.cloudConsentGranted
            )
            MorvaxControlEvent.CancelPendingWorkflowRun -> {
                pendingRunPlan = null
                pendingApprovalReqs = emptyList()
                _uiState.update { state ->
                    state.copy(
                        capabilityState = state.capabilityState.copy(
                            pendingRunConfirmation = null,
                            feedbackMessage = "Workflow execution cancelled before running.",
                            feedbackIsError = false
                        )
                    )
                }
            }
            is MorvaxControlEvent.ApprovePendingCloudConsent -> handleApprovePendingCloudConsent(event.grant)
            is MorvaxControlEvent.DeclinePendingCloudConsent -> handleDeclinePendingCloudConsent(
                event.runId,
                event.stepId
            )
            MorvaxControlEvent.CancelActiveWorkflow -> {
                workflowRuntime.cancelActiveRun()
            }
            MorvaxControlEvent.DismissCapabilityFeedback -> {
                _uiState.update { state ->
                    state.copy(
                        capabilityState = state.capabilityState.copy(feedbackMessage = null)
                    )
                }
            }
            MorvaxControlEvent.DismissChatSuggestion -> {
                _uiState.update { state ->
                    state.copy(
                        capabilityState = state.capabilityState.copy(pendingChatSuggestion = null)
                    )
                }
            }
        }
    }

    private enum class MutationKind { ACTIVATE, DISABLE, REMOVE }

    private fun handleApprovePendingCloudConsent(grant: CloudConsentGrant) {
        viewModelScope.launch {
            val accepted = workflowRuntime.submitCloudConsentGrant(grant)
            if (!accepted) {
                _uiState.update { state ->
                    state.copy(
                        capabilityState = state.capabilityState.copy(
                            feedbackMessage = "Cloud consent prompt is no longer active.",
                            feedbackIsError = true
                        )
                    )
                }
            }
        }
    }

    private fun handleDeclinePendingCloudConsent(runId: String, stepId: String) {
        viewModelScope.launch {
            workflowRuntime.declinePendingCloudConsent(runId, stepId)
        }
    }

    private fun handleImportCapabilityBytes(rawBytes: ByteArray, upgradeConfirmed: Boolean) {
        if (!viewModelScope.isActive || !capabilityOpAdmission.compareAndSet(false, true)) return

        val job = try {
            viewModelScope.launch {
                try {
                    capabilityOpMutex.withLock {
                        _uiState.update { state ->
                            state.copy(
                                capabilityState = state.capabilityState.copy(
                                    isImporting = true,
                                    feedbackMessage = null
                                )
                            )
                        }

                        when (val outcome = capabilityRegistry.importFromBytes(rawBytes, upgradeConfirmed)) {
                            is CapabilityImportOutcome.Imported -> {
                                pendingUpgradeBytes = null
                                val capId = outcome.summary.id
                                if (pendingRunPlan?.capability?.id == capId) {
                                    pendingRunPlan = null
                                    pendingApprovalReqs = emptyList()
                                }
                                _uiState.update { state ->
                                    val clearedConfirm = if (state.capabilityState.pendingRunConfirmation?.capabilityId == capId) {
                                        null
                                    } else {
                                        state.capabilityState.pendingRunConfirmation
                                    }
                                    val clearedSuggestion = if (state.capabilityState.pendingChatSuggestion?.capabilityId == capId) {
                                        null
                                    } else {
                                        state.capabilityState.pendingChatSuggestion
                                    }
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            pendingUpgrade = null,
                                            pendingRunConfirmation = clearedConfirm,
                                            pendingChatSuggestion = clearedSuggestion,
                                            feedbackMessage = "Imported '${outcome.summary.name}' (v${outcome.summary.version}) as ${outcome.summary.status.name}.",
                                            feedbackIsError = false
                                        ),
                                        transientNotice = "Imported ${outcome.summary.name}"
                                    )
                                }
                            }
                            is CapabilityImportOutcome.UpgradeConfirmationRequired -> {
                                pendingUpgradeBytes = outcome.rawBytes
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            pendingUpgrade = PendingPackageUpgradeUi(
                                                capabilityId = outcome.capabilityId,
                                                currentVersion = outcome.currentVersion,
                                                newVersion = outcome.newVersion
                                            )
                                        )
                                    )
                                }
                            }
                            is CapabilityImportOutcome.Rejected -> {
                                pendingUpgradeBytes = null
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            pendingUpgrade = null,
                                            feedbackMessage = outcome.userMessage,
                                            feedbackIsError = true
                                        )
                                    )
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    pendingUpgradeBytes = null
                    _uiState.update { state ->
                        state.copy(
                            capabilityState = state.capabilityState.copy(
                                feedbackMessage = "Failed to import capability package.",
                                feedbackIsError = true
                            )
                        )
                    }
                } finally {
                    withContext(NonCancellable) {
                        _uiState.update { state ->
                            state.copy(capabilityState = state.capabilityState.copy(isImporting = false))
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            capabilityOpAdmission.set(false)
            throw t
        }
        job.invokeOnCompletion {
            capabilityOpAdmission.set(false)
        }
    }

    private fun handleCapabilityMutation(capabilityId: String, kind: MutationKind) {
        if (!viewModelScope.isActive || !capabilityOpAdmission.compareAndSet(false, true)) return

        val job = try {
            viewModelScope.launch {
                try {
                    capabilityOpMutex.withLock {
                        val result = when (kind) {
                            MutationKind.ACTIVATE -> capabilityRegistry.activateCapability(capabilityId)
                            MutationKind.DISABLE -> capabilityRegistry.disableCapability(capabilityId)
                            MutationKind.REMOVE -> capabilityRegistry.removeCapability(capabilityId)
                        }

                        when (result) {
                            is CapabilityMutationOutcome.Success -> {
                                val invalidatesPlan = kind == MutationKind.REMOVE || kind == MutationKind.DISABLE
                                if (invalidatesPlan && pendingRunPlan?.capability?.id == capabilityId) {
                                    pendingRunPlan = null
                                    pendingApprovalReqs = emptyList()
                                }
                                _uiState.update { state ->
                                    val clearedPending = if (invalidatesPlan &&
                                        state.capabilityState.pendingRunConfirmation?.capabilityId == capabilityId
                                    ) {
                                        null
                                    } else {
                                        state.capabilityState.pendingRunConfirmation
                                    }
                                    val clearedSuggestion = if (kind != MutationKind.ACTIVATE &&
                                        state.capabilityState.pendingChatSuggestion?.capabilityId == capabilityId
                                    ) {
                                        null
                                    } else {
                                        state.capabilityState.pendingChatSuggestion
                                    }
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            pendingRunConfirmation = clearedPending,
                                            pendingChatSuggestion = clearedSuggestion,
                                            feedbackMessage = result.message,
                                            feedbackIsError = false
                                        ),
                                        transientNotice = result.message
                                    )
                                }
                            }
                            is CapabilityMutationOutcome.Failure -> {
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            feedbackMessage = result.userMessage,
                                            feedbackIsError = true
                                        )
                                    )
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    _uiState.update { state ->
                        state.copy(
                            capabilityState = state.capabilityState.copy(
                                feedbackMessage = "Capability operation failed.",
                                feedbackIsError = true
                            )
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            capabilityOpAdmission.set(false)
            throw t
        }
        job.invokeOnCompletion {
            capabilityOpAdmission.set(false)
        }
    }

    private fun handleRequestRunCapability(capabilityId: String, rawInputs: Map<String, String>) {
        if (!viewModelScope.isActive || !capabilityOpAdmission.compareAndSet(false, true)) return

        val job = try {
            viewModelScope.launch {
                try {
                    capabilityOpMutex.withLock {
                        if (_uiState.value.capabilityState.activeRun.isActive) {
                            _uiState.update { state ->
                                state.copy(
                                    capabilityState = state.capabilityState.copy(
                                        feedbackMessage = "Another workflow is already running.",
                                        feedbackIsError = true
                                    )
                                )
                            }
                            return@withLock
                        }

                        when (val planRes = workflowPlanner.buildExecutionPlan(capabilityId, rawInputs)) {
                            is WorkflowPlanResult.Rejected -> {
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            feedbackMessage = planRes.userMessage,
                                            feedbackIsError = true
                                        )
                                    )
                                }
                            }
                            is WorkflowPlanResult.Ready -> {
                                val plan = planRes.plan
                                val permEval = capabilityPermissionEvaluator.evaluateForExecution(plan.capability)
                                val missingOs = when (permEval) {
                                    is PermissionEvaluationResult.MissingOsPermissions -> permEval.missing
                                    else -> emptyList()
                                }
                                val unapproved = when (permEval) {
                                    is PermissionEvaluationResult.NeedsUserApproval -> permEval.unapproved
                                    PermissionEvaluationResult.LifecycleUncertainFailClosed -> plan.capability.requiredPermissions
                                    else -> emptyList()
                                }

                                pendingRunPlan = plan
                                pendingApprovalReqs = unapproved

                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            pendingChatSuggestion = null,
                                            pendingRunConfirmation = PendingWorkflowRunConfirmationUi(
                                                runId = plan.runId,
                                                capabilityId = plan.capability.id,
                                                capabilityName = plan.capability.name,
                                                packageVersion = plan.capability.version,
                                                totalSteps = plan.orderedSteps.size,
                                                totalTimeoutMs = plan.totalTimeoutMs,
                                                missingOsPermissions = missingOs,
                                                pendingApprovals = unapproved,
                                                lifecycleUncertainWarning = permEval == PermissionEvaluationResult.LifecycleUncertainFailClosed,
                                                cloudDisclosure = plan.cloudDisclosure
                                            )
                                        )
                                    )
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    _uiState.update { state ->
                        state.copy(
                            capabilityState = state.capabilityState.copy(
                                feedbackMessage = "Failed to prepare workflow execution plan.",
                                feedbackIsError = true
                            )
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            capabilityOpAdmission.set(false)
            throw t
        }
        job.invokeOnCompletion {
            capabilityOpAdmission.set(false)
        }
    }

    private fun handleConfirmPendingWorkflowRun(
        approvalScope: ApprovalScope,
        cloudConsentGranted: Boolean
    ) {
        if (!viewModelScope.isActive || !capabilityOpAdmission.compareAndSet(false, true)) return

        val job = try {
            viewModelScope.launch {
                try {
                    capabilityOpMutex.withLock {
                        val plan = pendingRunPlan
                        val reqsToGrant = pendingApprovalReqs
                        pendingRunPlan = null
                        pendingApprovalReqs = emptyList()

                        _uiState.update { state ->
                            state.copy(
                                capabilityState = state.capabilityState.copy(pendingRunConfirmation = null)
                            )
                        }

                        if (plan == null) return@withLock

                        // Verify capability is still active, compatible, and unchanged (same version & SHA-256).
                        when (
                            val verifyOutcome = capabilityRegistry.verifyActiveAndUnchanged(
                                capabilityId = plan.capability.id,
                                expectedVersion = plan.capability.version,
                                expectedSha256 = plan.capability.sha256Digest
                            )
                        ) {
                            is CapabilityVerifyOutcome.Rejected -> {
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            feedbackMessage = verifyOutcome.message,
                                            feedbackIsError = true
                                        )
                                    )
                                }
                                return@withLock
                            }
                            is CapabilityVerifyOutcome.ActiveAndMatching -> Unit
                        }

                        val disclosure = plan.cloudDisclosure
                        if (disclosure != null) {
                            if (!cloudConsentGranted) {
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            feedbackMessage = "Cloud AI data-transfer consent is required to start this workflow.",
                                            feedbackIsError = true
                                        )
                                    )
                                }
                                return@withLock
                            }
                            val currentConfig = aiProviderManager.config.value
                            if (currentConfig.providerIdKey != disclosure.providerIdKey ||
                                currentConfig.modelId != disclosure.modelId
                            ) {
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            feedbackMessage = "Active AI provider or model changed since plan was prepared; please confirm again.",
                                            feedbackIsError = true
                                        )
                                    )
                                }
                                return@withLock
                            }
                        }

                        val osCheck = capabilityPermissionEvaluator.evaluateForExecution(plan.capability)
                        if (osCheck is PermissionEvaluationResult.MissingOsPermissions) {
                            _uiState.update { state ->
                                state.copy(
                                    capabilityState = state.capabilityState.copy(
                                        feedbackMessage = "Required Android OS permission is missing.",
                                        feedbackIsError = true
                                    )
                                )
                            }
                            return@withLock
                        }

                        if (reqsToGrant.isNotEmpty()) {
                            val granted = capabilityPermissionEvaluator.grantApprovalsForCapability(
                                capability = plan.capability,
                                requirements = reqsToGrant,
                                scope = approvalScope
                            )
                            if (!granted) {
                                _uiState.update { state ->
                                    state.copy(
                                        capabilityState = state.capabilityState.copy(
                                            feedbackMessage = "Session approval failed because foreground state was not confirmed.",
                                            feedbackIsError = true
                                        )
                                    )
                                }
                                return@withLock
                            }
                        }

                        val started = workflowRuntime.executeApprovedPlan(
                            plan = plan,
                            userConfirmedExecution = true,
                            cloudTransferConsented = cloudConsentGranted,
                            memoryCloudConsentGranted = false
                        )
                        if (!started) {
                            val reason = workflowRuntime.activeSnapshot.value.failureMessage
                                ?: "Workflow could not start (busy or stale plan)."
                            _uiState.update { state ->
                                state.copy(
                                    capabilityState = state.capabilityState.copy(
                                        feedbackMessage = reason,
                                        feedbackIsError = true
                                    )
                                )
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    _uiState.update { state ->
                        state.copy(
                            capabilityState = state.capabilityState.copy(
                                feedbackMessage = "Failed to launch workflow.",
                                feedbackIsError = true
                            )
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            capabilityOpAdmission.set(false)
            throw t
        }
        job.invokeOnCompletion {
            capabilityOpAdmission.set(false)
        }
    }

    private fun handleSubmitInput() {
        if (_uiState.value.isOperationActive) return

        val rawInput = _uiState.value.draftInput
        if (rawInput.isBlank()) return

        if (rawInput.length > AiBounds.MAX_USER_INPUT_CHARS) {
            systemLogManager.log(
                eventCode = SystemLogEventCode.AI_REQUEST_FAILED,
                source = SystemLogSource.WORKSPACE_VIEW_MODEL,
                metadata = mapOf(
                    LogMetadataKey.ERROR_TYPE to LogScalar.Text(AiErrorType.INVALID_REQUEST.name)
                ),
                severityOverride = SystemLogSeverity.WARN
            )
            _uiState.update {
                it.copy(
                    activityState = MorvaxActivityState.ERROR,
                    aiProcessingPhase = AiProcessingPhase.FAILED,
                    statusDetail = "Input exceeds character limit",
                    aiErrorState = AiErrorUiState(
                        errorType = AiErrorType.INVALID_REQUEST,
                        userMessage = "Message exceeds the ${AiBounds.MAX_USER_INPUT_CHARS} character limit (${rawInput.length} chars)."
                    )
                )
            }
            return
        }

        val trimmedInput = rawInput.trim()
        val token = nextOperationToken()
        activeOperationJob?.cancel()

        _uiState.update { state ->
            state.copy(
                draftInput = "",
                aiErrorState = null,
                activeClarificationPrompt = null,
                capabilityState = state.capabilityState.copy(pendingChatSuggestion = null)
            )
        }

        activeOperationJob = viewModelScope.launch {
            var shouldReturnIdle = false
            try {
                if (!isCurrentToken(token)) return@launch

                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.EXECUTING,
                        aiProcessingPhase = AiProcessingPhase.IDLE,
                        isOperationActive = true,
                        statusDetail = "Saving message locally..."
                    )
                }

                val threadId = _uiState.value.preferences.activeThreadId
                connectivityMonitor.refresh()
                val connectionMode = connectivityMonitor.connectionMode.value
                val connTag = connectionMode.name

                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.USER,
                    content = trimmedInput,
                    activityTag = MorvaxActivityState.EXECUTING.name,
                    connectionTag = connTag
                )

                currentCoroutineContext().ensureActive()
                if (!isCurrentToken(token)) return@launch

                val localCommand = LocalCommandType.match(trimmedInput)
                if (localCommand != null) {
                    val diagnosticReply = buildLocalDiagnosticsReply(connectionMode)
                    conversationRepository.appendMessage(
                        threadId = threadId,
                        role = MessageRole.SYSTEM_LOCAL,
                        content = diagnosticReply,
                        activityTag = MorvaxActivityState.SUCCESS.name,
                        connectionTag = connTag
                    )
                    logDiagnosticsWithCooldown(localCommand, connectionMode)

                    if (isCurrentToken(token) && isActive) {
                        _uiState.update {
                            it.copy(
                                activityState = MorvaxActivityState.SUCCESS,
                                aiProcessingPhase = AiProcessingPhase.COMPLETED,
                                isOperationActive = false,
                                statusDetail = "Local diagnostics complete"
                            )
                        }
                        delay(400L)
                        shouldReturnIdle = true
                    }
                    return@launch
                }

                if (connectionMode != ConnectionMode.ONLINE) {
                    val offlineMsg = if (connectionMode == ConnectionMode.OFFLINE) {
                        "Device is offline. Cloud AI is unavailable; message saved locally. Local commands (/status, /diagnostics) and local workflows remain available."
                    } else {
                        "Internet connection is unvalidated or degraded. Cloud AI cannot run reliably; message saved locally."
                    }
                    val offlineSuggestion = workflowPlanner.suggestForChatInput(trimmedInput)
                    systemLogManager.log(
                        eventCode = SystemLogEventCode.AI_REQUEST_BLOCKED_OFFLINE,
                        source = SystemLogSource.WORKSPACE_VIEW_MODEL,
                        metadata = mapOf(
                            LogMetadataKey.CONNECTION_MODE to LogScalar.Text(connectionMode.name),
                            LogMetadataKey.PROVIDER_ID to LogScalar.Text(
                                _uiState.value.activeAiProvider.providerIdKey
                            )
                        )
                    )
                    conversationRepository.appendMessage(
                        threadId = threadId,
                        role = MessageRole.SYSTEM_LOCAL,
                        content = offlineMsg,
                        activityTag = MorvaxActivityState.ERROR.name,
                        connectionTag = connTag
                    )
                    if (isCurrentToken(token)) {
                        _uiState.update { state ->
                            state.copy(
                                activityState = MorvaxActivityState.ERROR,
                                aiProcessingPhase = AiProcessingPhase.FAILED,
                                isOperationActive = false,
                                statusDetail = "Offline / No Internet",
                                aiErrorState = AiErrorUiState(
                                    errorType = AiErrorType.OFFLINE_OR_DEGRADED,
                                    userMessage = offlineMsg
                                ),
                                capabilityState = state.capabilityState.copy(
                                    pendingChatSuggestion = offlineSuggestion
                                )
                            )
                        }
                    }
                    return@launch
                }

                val persistedContext = conversationRepository.getPersistedAiContext(threadId)
                val priorHistory = if (persistedContext.lastOrNull()?.role == AiRole.USER) {
                    persistedContext.dropLast(1)
                } else {
                    persistedContext
                }

                currentCoroutineContext().ensureActive()
                if (!isCurrentToken(token)) return@launch

                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.THINKING,
                        aiProcessingPhase = AiProcessingPhase.ANALYZING_INTENT_AND_REPLY,
                        statusDetail = "Analyzing intent & generating reply..."
                    )
                }

                val requestStartMs = System.currentTimeMillis()
                val engineResult = intentUnderstandingEngine.analyze(
                    userInput = trimmedInput,
                    conversationHistory = priorHistory
                )
                val durationMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(0L)

                currentCoroutineContext().ensureActive()
                if (!isCurrentToken(token) || !isActive) return@launch

                when (engineResult) {
                    is IntentEngineResult.Success -> {
                        shouldReturnIdle = handleSuccessfulAnalysis(
                            token = token,
                            threadId = threadId,
                            connTag = connTag,
                            analysis = engineResult.analysis,
                            durationMs = durationMs
                        )
                    }
                    is IntentEngineResult.Failure -> {
                        handleAiFailure(
                            token = token,
                            error = engineResult.error,
                            durationMs = durationMs
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.UNEXPECTED_OPERATION_ERROR,
                    source = SystemLogSource.WORKSPACE_VIEW_MODEL,
                    metadata = mapOf(
                        LogMetadataKey.CONFIG_FIELD to LogScalar.Text("submit_input")
                    )
                )
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            aiProcessingPhase = AiProcessingPhase.FAILED,
                            isOperationActive = false,
                            statusDetail = "Operation failed",
                            aiErrorState = AiErrorUiState(
                                errorType = AiErrorType.UNKNOWN,
                                userMessage = "An unexpected error occurred while processing your request."
                            )
                        )
                    }
                }
            } finally {
                if (isCurrentToken(token)) {
                    _uiState.update { state ->
                        if (shouldReturnIdle && state.activityState == MorvaxActivityState.SUCCESS) {
                            state.copy(
                                activityState = MorvaxActivityState.IDLE,
                                isOperationActive = false,
                                statusDetail = "MORVAX Ready"
                            )
                        } else {
                            state.copy(isOperationActive = false)
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleSuccessfulAnalysis(
        token: Long,
        threadId: Long,
        connTag: String,
        analysis: IntentAnalysisResult,
        durationMs: Long
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!isCurrentToken(token)) return false

        val snapshot = IntentUiSnapshot(
            intentType = analysis.intentType,
            confidence = analysis.confidence,
            interpretedGoal = analysis.interpretedGoal,
            requiresClarification = analysis.requiresClarification,
            clarificationPrompt = analysis.clarificationPrompt,
            isAdvisoryConfidenceOnly = analysis.isAdvisoryConfidenceOnly
        )

        val formattedConfidence = String.format(Locale.US, "%.2f", analysis.confidence)

        when {
            analysis.intentType == IntentType.ACTION_REQUEST -> {
                // Only suggest a matching ACTIVE capability; NEVER auto-execute from chat or AI output.
                val suggestion = workflowPlanner.suggestForChatInput(analysis.originalInput)
                    ?: workflowPlanner.suggestForChatInput(analysis.interpretedGoal)

                val actionNotice = buildString {
                    if (analysis.requiresClarification) {
                        val prompt = analysis.clarificationPrompt
                            ?: IntentBounds.DEFAULT_ACTION_CLARIFICATION_PROMPT
                        appendLine("Clarification Needed: $prompt")
                        appendLine()
                    }
                    appendLine("Intent Detected: ACTION_REQUEST (Advisory Confidence: $formattedConfidence)")
                    appendLine("Interpreted Goal: ${analysis.interpretedGoal}")
                    if (suggestion != null) {
                        append("Suggested Capability: '${suggestion.capabilityName}'. Explicit user confirmation is required to run.")
                    } else {
                        append("No device/system control action was executed.")
                    }
                }

                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.SYSTEM_LOCAL,
                    content = actionNotice,
                    activityTag = analysis.intentType.name,
                    connectionTag = connTag
                )

                systemLogManager.log(
                    eventCode = SystemLogEventCode.AI_ACTION_INTENT_GUARDED,
                    source = SystemLogSource.INTENT_ENGINE,
                    metadata = mapOf(
                        LogMetadataKey.PROVIDER_ID to LogScalar.Text(analysis.providerId.name),
                        LogMetadataKey.MODEL_ID to LogScalar.Text(analysis.modelId),
                        LogMetadataKey.INTENT_TYPE to LogScalar.Text(analysis.intentType.name),
                        LogMetadataKey.REQUIRES_CLARIFICATION to LogScalar.BoolVal(analysis.requiresClarification),
                        LogMetadataKey.DURATION_MS to LogScalar.LongVal(durationMs)
                    )
                )

                if (!isCurrentToken(token)) return false

                _uiState.update { state ->
                    state.copy(
                        activityState = MorvaxActivityState.SUCCESS,
                        aiProcessingPhase = if (analysis.requiresClarification) {
                            AiProcessingPhase.AWAITING_CLARIFICATION
                        } else {
                            AiProcessingPhase.COMPLETED
                        },
                        isOperationActive = false,
                        statusDetail = if (analysis.requiresClarification) {
                            "Action clarification required"
                        } else if (suggestion != null) {
                            "Capability suggested (confirmation required)"
                        } else {
                            "Action intent logged"
                        },
                        lastIntentSnapshot = snapshot,
                        activeClarificationPrompt = if (analysis.requiresClarification) {
                            analysis.clarificationPrompt ?: IntentBounds.DEFAULT_ACTION_CLARIFICATION_PROMPT
                        } else {
                            null
                        },
                        capabilityState = state.capabilityState.copy(pendingChatSuggestion = suggestion)
                    )
                }
                delay(400L)
                return true
            }

            analysis.requiresClarification || analysis.intentType == IntentType.UNKNOWN -> {
                val prompt = analysis.clarificationPrompt ?: IntentBounds.DEFAULT_CLARIFICATION_PROMPT
                val localClarificationCardText = buildString {
                    appendLine("Clarification Required (${analysis.intentType.name}):")
                    append(prompt)
                }
                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.SYSTEM_LOCAL,
                    content = localClarificationCardText,
                    activityTag = analysis.intentType.name,
                    connectionTag = connTag
                )

                systemLogManager.log(
                    eventCode = SystemLogEventCode.AI_REQUEST_SUCCEEDED,
                    source = SystemLogSource.INTENT_ENGINE,
                    metadata = mapOf(
                        LogMetadataKey.PROVIDER_ID to LogScalar.Text(analysis.providerId.name),
                        LogMetadataKey.MODEL_ID to LogScalar.Text(analysis.modelId),
                        LogMetadataKey.INTENT_TYPE to LogScalar.Text(analysis.intentType.name),
                        LogMetadataKey.REQUIRES_CLARIFICATION to LogScalar.BoolVal(true),
                        LogMetadataKey.DURATION_MS to LogScalar.LongVal(durationMs)
                    )
                )

                if (!isCurrentToken(token)) return false

                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.SUCCESS,
                        aiProcessingPhase = AiProcessingPhase.AWAITING_CLARIFICATION,
                        isOperationActive = false,
                        statusDetail = "Awaiting clarification",
                        lastIntentSnapshot = snapshot,
                        activeClarificationPrompt = prompt
                    )
                }
                delay(400L)
                return true
            }

            else -> {
                val replyText = analysis.assistantReply?.trim()
                if (replyText.isNullOrEmpty()) {
                    handleAiFailure(
                        token = token,
                        error = AiError(
                            type = AiErrorType.INVALID_RESPONSE,
                            httpStatusCode = 200,
                            userMessage = "AI returned an empty assistant reply; nothing was saved."
                        ),
                        durationMs = durationMs
                    )
                    return false
                }

                conversationRepository.appendAiAssistantMessage(
                    threadId = threadId,
                    content = replyText,
                    activityTag = analysis.intentType.name,
                    connectionTag = connTag
                )

                systemLogManager.log(
                    eventCode = SystemLogEventCode.AI_REQUEST_SUCCEEDED,
                    source = SystemLogSource.AI_PROVIDER_MANAGER,
                    metadata = mapOf(
                        LogMetadataKey.PROVIDER_ID to LogScalar.Text(analysis.providerId.name),
                        LogMetadataKey.MODEL_ID to LogScalar.Text(analysis.modelId),
                        LogMetadataKey.INTENT_TYPE to LogScalar.Text(analysis.intentType.name),
                        LogMetadataKey.REQUIRES_CLARIFICATION to LogScalar.BoolVal(false),
                        LogMetadataKey.DURATION_MS to LogScalar.LongVal(durationMs)
                    )
                )

                if (!isCurrentToken(token)) return false

                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.SUCCESS,
                        aiProcessingPhase = AiProcessingPhase.COMPLETED,
                        isOperationActive = false,
                        statusDetail = "Response ready",
                        lastIntentSnapshot = snapshot,
                        activeClarificationPrompt = null
                    )
                }
                delay(400L)
                return true
            }
        }
    }

    private suspend fun handleAiFailure(
        token: Long,
        error: AiError,
        durationMs: Long
    ) {
        if (!isCurrentToken(token)) return

        val providerState = _uiState.value.activeAiProvider
        val errMetadata = buildMap {
            put(LogMetadataKey.PROVIDER_ID, LogScalar.Text(providerState.providerIdKey))
            put(LogMetadataKey.MODEL_ID, LogScalar.Text(providerState.modelId))
            put(LogMetadataKey.ERROR_TYPE, LogScalar.Text(error.type.name))
            error.httpStatusCode?.let { put(LogMetadataKey.HTTP_STATUS, LogScalar.IntVal(it)) }
            error.fallbackSummary?.let {
                put(LogMetadataKey.ATTEMPT_COUNT, LogScalar.IntVal(it.networkAttempts))
                put(LogMetadataKey.SLOTS_INSPECTED, LogScalar.IntVal(it.slotsInspected))
            }
            put(LogMetadataKey.DURATION_MS, LogScalar.LongVal(durationMs))
        }
        systemLogManager.log(
            eventCode = SystemLogEventCode.AI_REQUEST_FAILED,
            source = SystemLogSource.AI_PROVIDER_MANAGER,
            metadata = errMetadata
        )

        val latestSummary = resolveSummaryVaultStatus(
            aiProviderManager.providerStatuses.value[providerState.providerIdKey]
        ) ?: providerState.keyStatus
        logVaultStatusIfChanged(latestSummary)

        if (!isCurrentToken(token)) return

        _uiState.update { state ->
            state.copy(
                activityState = MorvaxActivityState.ERROR,
                aiProcessingPhase = AiProcessingPhase.FAILED,
                isOperationActive = false,
                statusDetail = "AI Error: ${error.type.name}",
                aiErrorState = AiErrorUiState(
                    errorType = error.type,
                    httpStatusCode = error.httpStatusCode,
                    userMessage = error.userMessage
                ),
                activeAiProvider = state.activeAiProvider.copy(keyStatus = latestSummary)
            )
        }
    }

    private fun buildLocalDiagnosticsReply(mode: ConnectionMode): String {
        val diag = deviceDiagnostics.capture()
        _uiState.update { it.copy(diagnostics = diag) }
        val providerState = _uiState.value.activeAiProvider
        val snap = providerState.activeProviderSnapshot
        val slotSummary = if (snap != null) {
            "P:${snap.primaryStatus.vaultStatus.name}, B1:${snap.backup1Status.vaultStatus.name}, B2:${snap.backup2Status.vaultStatus.name}"
        } else {
            providerState.keyStatusLabel
        }
        return buildString {
            appendLine("MORVAX Local Diagnostics")
            appendLine("• Device: ${diag.manufacturer} ${diag.deviceModel}")
            appendLine("• Android: ${diag.androidVersion} (SDK ${diag.sdkInt})")
            appendLine("• RAM: ${diag.availableRamMb} MB free / ${diag.totalRamMb} MB total")
            appendLine("• ConnectionMode: ${mode.name}")
            appendLine("• AI Provider: ${providerState.providerDisplayName} (${providerState.modelId})")
            appendLine("• Key Slots: $slotSummary")
            appendLine("• Capabilities: ${_uiState.value.capabilityState.capabilities.size} registered")
            appendLine("• PowerSave: ${diag.isPowerSaveMode} | Sys Reduced Motion: ${diag.isSystemReducedMotion}")
            append("• Consented Memory Entries: ${_uiState.value.memoryItems.size}")
        }
    }

    private fun logDiagnosticsWithCooldown(
        commandType: LocalCommandType,
        mode: ConnectionMode
    ) {
        val now = System.currentTimeMillis()
        if (now - lastDiagnosticLogAtMs < DIAGNOSTIC_LOG_COOLDOWN_MS) {
            return
        }
        lastDiagnosticLogAtMs = now
        val diag = _uiState.value.diagnostics
        systemLogManager.log(
            eventCode = SystemLogEventCode.LOCAL_DIAGNOSTICS_EXECUTED,
            source = SystemLogSource.DEVICE_DIAGNOSTICS,
            metadata = mapOf(
                LogMetadataKey.COMMAND_TYPE to LogScalar.Text(commandType.name),
                LogMetadataKey.CONNECTION_MODE to LogScalar.Text(mode.name),
                LogMetadataKey.RAM_FREE_MB to LogScalar.LongVal(diag.availableRamMb)
            )
        )
    }

    private fun logVaultStatusIfChanged(newStatus: VaultKeyStatus) {
        if (lastLoggedVaultStatus == newStatus) return
        lastLoggedVaultStatus = newStatus

        val severity = when (newStatus) {
            VaultKeyStatus.PRESENT,
            VaultKeyStatus.MISSING -> SystemLogSeverity.INFO
            VaultKeyStatus.TEMPORARY_UNAVAILABLE -> SystemLogSeverity.WARN
            VaultKeyStatus.CORRUPTED,
            VaultKeyStatus.UNRECOVERABLE,
            VaultKeyStatus.STORAGE_UNCERTAIN -> SystemLogSeverity.ERROR
        }

        systemLogManager.log(
            eventCode = SystemLogEventCode.VAULT_STATUS_CHANGED,
            source = SystemLogSource.API_KEY_VAULT,
            metadata = mapOf(
                LogMetadataKey.PROVIDER_ID to LogScalar.Text(_uiState.value.activeAiProvider.providerIdKey),
                LogMetadataKey.VAULT_STATUS to LogScalar.Text(newStatus.name)
            ),
            severityOverride = severity
        )
    }

    private fun tryAcquireProviderOp(targetOp: ActiveProviderOp): Boolean {
        if (!viewModelScope.isActive) return false
        return activeProviderOp.compareAndSet(ActiveProviderOp.NONE, targetOp)
    }

    private fun launchCoordinatedProviderOp(
        opType: ActiveProviderOp,
        block: suspend () -> Unit
    ) {
        val job = try {
            viewModelScope.launch {
                block()
            }
        } catch (t: Throwable) {
            activeProviderOp.compareAndSet(opType, ActiveProviderOp.NONE)
            throw t
        }
        job.invokeOnCompletion {
            activeProviderOp.compareAndSet(opType, ActiveProviderOp.NONE)
        }
    }

    private fun handleSaveProviderApiKey(
        providerIdKey: String,
        slot: ApiKeySlot,
        rawApiKey: String
    ) {
        if (!tryAcquireProviderOp(ActiveProviderOp.KEY_OPERATION)) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active provider or key operation to finish.")
            }
            return
        }

        launchCoordinatedProviderOp(ActiveProviderOp.KEY_OPERATION) {
            try {
                keyOperationMutex.withLock {
                    _uiState.update { state ->
                        if (state.activeAiProvider.providerIdKey != providerIdKey) {
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isKeyOperationInProgress = true,
                                    activeSlotOperation = slot
                                )
                            )
                        } else {
                            val updatedMsgs = state.activeAiProvider.slotFeedbackMessages - slot
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isKeyOperationInProgress = true,
                                    activeSlotOperation = slot,
                                    vaultFeedbackMessage = null,
                                    slotFeedbackMessages = updatedMsgs
                                )
                            )
                        }
                    }

                    val saveResult = apiKeyVault.saveProviderKey(
                        providerId = providerIdKey,
                        slot = slot,
                        rawApiKey = rawApiKey
                    )
                    val updatedSnapshot = aiProviderManager.refreshProviderStatus(providerIdKey)
                    val slotStatus = slotVaultStatus(updatedSnapshot, slot)
                    val summaryStatus = resolveSummaryVaultStatus(updatedSnapshot)
                        ?: apiKeyVault.getAllProviderKeyStatuses(providerIdKey).let { resolveBestFromMap(it) }

                    when (saveResult) {
                        VaultSaveResult.Success -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.API_KEY_SAVED,
                                source = SystemLogSource.API_KEY_VAULT,
                                metadata = mapOf(
                                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(providerIdKey),
                                    LogMetadataKey.KEY_SLOT to LogScalar.Text(slot.name),
                                    LogMetadataKey.VAULT_STATUS to LogScalar.Text(slotStatus.name)
                                )
                            )
                            _uiState.update { state ->
                                if (state.activeAiProvider.providerIdKey != providerIdKey) {
                                    state
                                } else {
                                    lastLoggedVaultStatus = summaryStatus
                                    val newCounters = state.activeAiProvider.slotSaveSuccessCounters.toMutableMap()
                                    newCounters[slot] = (newCounters[slot] ?: 0L) + 1L
                                    val newFeedback = state.activeAiProvider.slotFeedbackMessages.toMutableMap()
                                    newFeedback[slot] = SlotFeedbackUi(
                                        message = "${slot.displayLabel} key saved securely.",
                                        isError = false
                                    )
                                    state.copy(
                                        activeAiProvider = state.activeAiProvider.copy(
                                            keyStatus = summaryStatus,
                                            activeProviderSnapshot = updatedSnapshot ?: state.activeAiProvider.activeProviderSnapshot,
                                            slotSaveSuccessCounters = newCounters,
                                            slotFeedbackMessages = newFeedback,
                                            apiKeySaveSuccessCounter = if (slot == ApiKeySlot.PRIMARY) {
                                                state.activeAiProvider.apiKeySaveSuccessCounter + 1L
                                            } else {
                                                state.activeAiProvider.apiKeySaveSuccessCounter
                                            },
                                            vaultFeedbackMessage = "${slot.displayLabel} API key saved securely.",
                                            vaultFeedbackIsError = false
                                        ),
                                        aiErrorState = if (state.aiErrorState?.errorType in setOf(
                                                AiErrorType.MISSING_API_KEY,
                                                AiErrorType.INVALID_API_KEY,
                                                AiErrorType.UNAUTHENTICATED,
                                                AiErrorType.VAULT_KEY_CORRUPTED,
                                                AiErrorType.VAULT_KEY_UNRECOVERABLE
                                            )
                                        ) {
                                            null
                                        } else {
                                            state.aiErrorState
                                        },
                                        transientNotice = "${slot.displayLabel} API key saved."
                                    )
                                }
                            }
                        }
                        is VaultSaveResult.Failure -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.API_KEY_SAVE_FAILED,
                                source = SystemLogSource.API_KEY_VAULT,
                                metadata = mapOf(
                                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(providerIdKey),
                                    LogMetadataKey.KEY_SLOT to LogScalar.Text(slot.name),
                                    LogMetadataKey.VAULT_ERROR to LogScalar.Text(saveResult.error.name),
                                    LogMetadataKey.VAULT_STATUS to LogScalar.Text(slotStatus.name)
                                )
                            )
                            _uiState.update { state ->
                                if (state.activeAiProvider.providerIdKey != providerIdKey) {
                                    state
                                } else {
                                    lastLoggedVaultStatus = summaryStatus
                                    val newFeedback = state.activeAiProvider.slotFeedbackMessages.toMutableMap()
                                    newFeedback[slot] = SlotFeedbackUi(
                                        message = saveResult.userMessage,
                                        isError = true
                                    )
                                    state.copy(
                                        activeAiProvider = state.activeAiProvider.copy(
                                            keyStatus = summaryStatus,
                                            activeProviderSnapshot = updatedSnapshot ?: state.activeAiProvider.activeProviderSnapshot,
                                            slotFeedbackMessages = newFeedback,
                                            vaultFeedbackMessage = saveResult.userMessage,
                                            vaultFeedbackIsError = true
                                        ),
                                        transientNotice = saveResult.userMessage
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.API_KEY_SAVE_FAILED,
                    source = SystemLogSource.API_KEY_VAULT,
                    metadata = mapOf(
                        LogMetadataKey.PROVIDER_ID to LogScalar.Text(providerIdKey),
                        LogMetadataKey.KEY_SLOT to LogScalar.Text(slot.name)
                    )
                )
                _uiState.update { state ->
                    if (state.activeAiProvider.providerIdKey != providerIdKey) {
                        state
                    } else {
                        val newFeedback = state.activeAiProvider.slotFeedbackMessages.toMutableMap()
                        newFeedback[slot] = SlotFeedbackUi(
                            message = "Failed to save ${slot.displayLabel} key safely.",
                            isError = true
                        )
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                slotFeedbackMessages = newFeedback,
                                vaultFeedbackMessage = "Failed to save API key safely.",
                                vaultFeedbackIsError = true
                            )
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isKeyOperationInProgress = false,
                                activeSlotOperation = null
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleClearProviderApiKey(
        providerIdKey: String,
        slot: ApiKeySlot
    ) {
        if (!tryAcquireProviderOp(ActiveProviderOp.KEY_OPERATION)) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active provider or key operation to finish.")
            }
            return
        }

        launchCoordinatedProviderOp(ActiveProviderOp.KEY_OPERATION) {
            try {
                keyOperationMutex.withLock {
                    _uiState.update { state ->
                        if (state.activeAiProvider.providerIdKey != providerIdKey) {
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isKeyOperationInProgress = true,
                                    activeSlotOperation = slot
                                )
                            )
                        } else {
                            val updatedMsgs = state.activeAiProvider.slotFeedbackMessages - slot
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isKeyOperationInProgress = true,
                                    activeSlotOperation = slot,
                                    vaultFeedbackMessage = null,
                                    slotFeedbackMessages = updatedMsgs
                                )
                            )
                        }
                    }

                    val clearResult = apiKeyVault.clearProviderKey(
                        providerId = providerIdKey,
                        slot = slot
                    )
                    val updatedSnapshot = aiProviderManager.refreshProviderStatus(providerIdKey)
                    val slotStatus = slotVaultStatus(updatedSnapshot, slot)
                    val summaryStatus = resolveSummaryVaultStatus(updatedSnapshot)
                        ?: apiKeyVault.getAllProviderKeyStatuses(providerIdKey).let { resolveBestFromMap(it) }

                    when (clearResult) {
                        VaultClearResult.Success -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.API_KEY_CLEARED,
                                source = SystemLogSource.API_KEY_VAULT,
                                metadata = mapOf(
                                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(providerIdKey),
                                    LogMetadataKey.KEY_SLOT to LogScalar.Text(slot.name),
                                    LogMetadataKey.VAULT_STATUS to LogScalar.Text(slotStatus.name)
                                )
                            )
                            _uiState.update { state ->
                                if (state.activeAiProvider.providerIdKey != providerIdKey) {
                                    state
                                } else {
                                    lastLoggedVaultStatus = summaryStatus
                                    val newFeedback = state.activeAiProvider.slotFeedbackMessages.toMutableMap()
                                    newFeedback[slot] = SlotFeedbackUi(
                                        message = "${slot.displayLabel} slot cleared.",
                                        isError = false
                                    )
                                    state.copy(
                                        activeAiProvider = state.activeAiProvider.copy(
                                            keyStatus = summaryStatus,
                                            activeProviderSnapshot = updatedSnapshot ?: state.activeAiProvider.activeProviderSnapshot,
                                            slotFeedbackMessages = newFeedback,
                                            vaultFeedbackMessage = "${slot.displayLabel} API key cleared.",
                                            vaultFeedbackIsError = false
                                        ),
                                        transientNotice = "${slot.displayLabel} key cleared."
                                    )
                                }
                            }
                        }
                        is VaultClearResult.Failure -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.API_KEY_CLEAR_FAILED,
                                source = SystemLogSource.API_KEY_VAULT,
                                metadata = mapOf(
                                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(providerIdKey),
                                    LogMetadataKey.KEY_SLOT to LogScalar.Text(slot.name),
                                    LogMetadataKey.VAULT_ERROR to LogScalar.Text(clearResult.error.name)
                                )
                            )
                            _uiState.update { state ->
                                if (state.activeAiProvider.providerIdKey != providerIdKey) {
                                    state
                                } else {
                                    lastLoggedVaultStatus = summaryStatus
                                    val newFeedback = state.activeAiProvider.slotFeedbackMessages.toMutableMap()
                                    newFeedback[slot] = SlotFeedbackUi(
                                        message = clearResult.userMessage,
                                        isError = true
                                    )
                                    state.copy(
                                        activeAiProvider = state.activeAiProvider.copy(
                                            keyStatus = summaryStatus,
                                            activeProviderSnapshot = updatedSnapshot ?: state.activeAiProvider.activeProviderSnapshot,
                                            slotFeedbackMessages = newFeedback,
                                            vaultFeedbackMessage = clearResult.userMessage,
                                            vaultFeedbackIsError = true
                                        ),
                                        transientNotice = clearResult.userMessage
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.API_KEY_CLEAR_FAILED,
                    source = SystemLogSource.API_KEY_VAULT,
                    metadata = mapOf(
                        LogMetadataKey.PROVIDER_ID to LogScalar.Text(providerIdKey),
                        LogMetadataKey.KEY_SLOT to LogScalar.Text(slot.name)
                    )
                )
                _uiState.update { state ->
                    if (state.activeAiProvider.providerIdKey != providerIdKey) {
                        state
                    } else {
                        val newFeedback = state.activeAiProvider.slotFeedbackMessages.toMutableMap()
                        newFeedback[slot] = SlotFeedbackUi(
                            message = "Failed to clear ${slot.displayLabel} key.",
                            isError = true
                        )
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                slotFeedbackMessages = newFeedback,
                                vaultFeedbackMessage = "Failed to clear stored API key.",
                                vaultFeedbackIsError = true
                            )
                        )
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isKeyOperationInProgress = false,
                                activeSlotOperation = null
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleSelectActiveProvider(providerIdKey: String) {
        if (!tryAcquireProviderOp(ActiveProviderOp.PROVIDER_SELECTION)) {
            val msg = if (activeProviderOp.get() == ActiveProviderOp.KEY_OPERATION) {
                "Please wait for the active API key operation to finish."
            } else {
                "Please wait for the active configuration update to finish."
            }
            _uiState.update { it.copy(transientNotice = msg) }
            return
        }

        launchCoordinatedProviderOp(ActiveProviderOp.PROVIDER_SELECTION) {
            try {
                configOperationMutex.withLock {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = true,
                                configFeedbackMessage = null
                            )
                        )
                    }

                    when (val result = aiProviderManager.selectActiveProvider(providerIdKey)) {
                        ConfigUpdateResult.Success -> {
                            val snapshot = aiProviderManager.refreshProviderStatus(providerIdKey)
                            val summaryStatus = resolveSummaryVaultStatus(snapshot)
                                ?: apiKeyVault.getAllProviderKeyStatuses(providerIdKey).let { resolveBestFromMap(it) }
                            lastLoggedVaultStatus = summaryStatus
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        keyStatus = summaryStatus,
                                        activeProviderSnapshot = snapshot ?: state.activeAiProvider.activeProviderSnapshot,
                                        providerDescriptors = aiProviderManager.getAllProviderDescriptors(),
                                        slotFeedbackMessages = emptyMap(),
                                        vaultFeedbackMessage = null,
                                        configFeedbackMessage = "Active provider updated.",
                                        configFeedbackIsError = false
                                    ),
                                    transientNotice = "Active provider updated."
                                )
                            }
                        }
                        is ConfigUpdateResult.Failure -> {
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = result.userMessage,
                                        configFeedbackIsError = true
                                    ),
                                    transientNotice = result.userMessage
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            configFeedbackMessage = "Failed to switch AI provider.",
                            configFeedbackIsError = true
                        )
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = false
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleUpdateModelId(modelId: String) {
        if (!tryAcquireProviderOp(ActiveProviderOp.CONFIG_UPDATE)) return

        launchCoordinatedProviderOp(ActiveProviderOp.CONFIG_UPDATE) {
            try {
                configOperationMutex.withLock {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = true,
                                configFeedbackMessage = null
                            )
                        )
                    }
                    when (val result = aiProviderConfigRepository.setModelId(modelId)) {
                        ConfigUpdateResult.Success -> {
                            val updatedModel = aiProviderConfigRepository.config.value.modelId
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.AI_CONFIG_UPDATED,
                                source = SystemLogSource.AI_CONFIG_REPO,
                                metadata = mapOf(
                                    LogMetadataKey.CONFIG_FIELD to LogScalar.Text("model_id"),
                                    LogMetadataKey.MODEL_ID to LogScalar.Text(updatedModel)
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = "Model ID updated.",
                                        configFeedbackIsError = false
                                    ),
                                    transientNotice = "Model ID updated."
                                )
                            }
                        }
                        is ConfigUpdateResult.Failure -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.AI_CONFIG_UPDATE_FAILED,
                                source = SystemLogSource.AI_CONFIG_REPO,
                                metadata = mapOf(
                                    LogMetadataKey.CONFIG_FIELD to LogScalar.Text("model_id"),
                                    LogMetadataKey.ERROR_TYPE to LogScalar.Text(result.errorType.name)
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = result.userMessage,
                                        configFeedbackIsError = true
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.AI_CONFIG_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("model_id"))
                )
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            configFeedbackMessage = "Failed to update model ID.",
                            configFeedbackIsError = true
                        )
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = false
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleUpdateTimeouts(connectTimeoutMs: Int, readTimeoutMs: Int) {
        if (!tryAcquireProviderOp(ActiveProviderOp.CONFIG_UPDATE)) return

        launchCoordinatedProviderOp(ActiveProviderOp.CONFIG_UPDATE) {
            try {
                configOperationMutex.withLock {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = true,
                                configFeedbackMessage = null
                            )
                        )
                    }
                    when (val result = aiProviderConfigRepository.setTimeouts(connectTimeoutMs, readTimeoutMs)) {
                        ConfigUpdateResult.Success -> {
                            val updated = aiProviderConfigRepository.config.value
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.AI_CONFIG_UPDATED,
                                source = SystemLogSource.AI_CONFIG_REPO,
                                metadata = mapOf(
                                    LogMetadataKey.CONFIG_FIELD to LogScalar.Text("timeouts")
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = "Timeouts saved (${updated.connectTimeoutMs} ms / ${updated.readTimeoutMs} ms).",
                                        configFeedbackIsError = false
                                    )
                                )
                            }
                        }
                        is ConfigUpdateResult.Failure -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.AI_CONFIG_UPDATE_FAILED,
                                source = SystemLogSource.AI_CONFIG_REPO,
                                metadata = mapOf(
                                    LogMetadataKey.CONFIG_FIELD to LogScalar.Text("timeouts"),
                                    LogMetadataKey.ERROR_TYPE to LogScalar.Text(result.errorType.name)
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = result.userMessage,
                                        configFeedbackIsError = true
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.AI_CONFIG_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("timeouts"))
                )
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            configFeedbackMessage = "Failed to update timeouts.",
                            configFeedbackIsError = true
                        )
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = false
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleUpdateMaxOutputTokens(maxOutputTokens: Int) {
        if (!tryAcquireProviderOp(ActiveProviderOp.CONFIG_UPDATE)) return

        launchCoordinatedProviderOp(ActiveProviderOp.CONFIG_UPDATE) {
            try {
                configOperationMutex.withLock {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = true,
                                configFeedbackMessage = null
                            )
                        )
                    }
                    when (val result = aiProviderConfigRepository.setMaxOutputTokens(maxOutputTokens)) {
                        ConfigUpdateResult.Success -> {
                            val updated = aiProviderConfigRepository.config.value
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.AI_CONFIG_UPDATED,
                                source = SystemLogSource.AI_CONFIG_REPO,
                                metadata = mapOf(
                                    LogMetadataKey.CONFIG_FIELD to LogScalar.Text("max_output_tokens")
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = "Max output tokens saved (${updated.maxOutputTokens}).",
                                        configFeedbackIsError = false
                                    )
                                )
                            }
                        }
                        is ConfigUpdateResult.Failure -> {
                            systemLogManager.log(
                                eventCode = SystemLogEventCode.AI_CONFIG_UPDATE_FAILED,
                                source = SystemLogSource.AI_CONFIG_REPO,
                                metadata = mapOf(
                                    LogMetadataKey.CONFIG_FIELD to LogScalar.Text("max_output_tokens"),
                                    LogMetadataKey.ERROR_TYPE to LogScalar.Text(result.errorType.name)
                                )
                            )
                            _uiState.update { state ->
                                state.copy(
                                    activeAiProvider = state.activeAiProvider.copy(
                                        configFeedbackMessage = result.userMessage,
                                        configFeedbackIsError = true
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.AI_CONFIG_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("max_output_tokens"))
                )
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            configFeedbackMessage = "Failed to update max output tokens.",
                            configFeedbackIsError = true
                        )
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    _uiState.update { state ->
                        state.copy(
                            activeAiProvider = state.activeAiProvider.copy(
                                isConfigOperationInProgress = false
                            )
                        )
                    }
                }
            }
        }
    }

    private fun refreshSystemAndVaultStatus() {
        connectivityMonitor.refresh()
        viewModelScope.launch {
            val targetProviderKey = _uiState.value.activeAiProvider.providerIdKey
            val snapshot = try {
                aiProviderManager.refreshProviderStatus(targetProviderKey)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
            val keyStatus = resolveSummaryVaultStatus(snapshot) ?: try {
                apiKeyVault.getAllProviderKeyStatuses(targetProviderKey).let { resolveBestFromMap(it) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                VaultKeyStatus.TEMPORARY_UNAVAILABLE
            }
            _uiState.update { state ->
                if (state.activeAiProvider.providerIdKey != targetProviderKey) {
                    state.copy(diagnostics = deviceDiagnostics.capture())
                } else {
                    logVaultStatusIfChanged(keyStatus)
                    state.copy(
                        diagnostics = deviceDiagnostics.capture(),
                        activeAiProvider = state.activeAiProvider.copy(
                            keyStatus = keyStatus,
                            activeProviderSnapshot = snapshot ?: state.activeAiProvider.activeProviderSnapshot,
                            providerDescriptors = aiProviderManager.getAllProviderDescriptors()
                        )
                    )
                }
            }
        }
    }

    private fun cancelAndReset(reason: String) {
        val token = nextOperationToken()
        activeOperationJob?.cancel()
        activeOperationJob = null
        if (isCurrentToken(token)) {
            _uiState.update {
                it.copy(
                    activityState = MorvaxActivityState.IDLE,
                    aiProcessingPhase = AiProcessingPhase.IDLE,
                    isOperationActive = false,
                    statusDetail = reason
                )
            }
        }
    }

    private fun handleDeleteMessage(messageId: Long) {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active operation to finish.")
            }
            return
        }
        viewModelScope.launch {
            try {
                val threadId = _uiState.value.preferences.activeThreadId
                conversationRepository.deleteMessage(threadId, messageId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.CONVERSATION_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("delete_message"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Delete message failed",
                        transientNotice = "Failed to delete message due to a local database error."
                    )
                }
            }
        }
    }

    private fun handleClearActiveThread() {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Another operation is currently in progress.")
            }
            return
        }

        val token = nextOperationToken()
        activeOperationJob?.cancel()

        activeOperationJob = viewModelScope.launch {
            try {
                if (!isCurrentToken(token)) return@launch
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.EXECUTING,
                        isOperationActive = true,
                        statusDetail = "Clearing conversation..."
                    )
                }

                val currentThread = _uiState.value.preferences.activeThreadId
                val newThreadId = conversationRepository.clearThread(currentThread)
                preferencesRepository.setActiveThreadId(newThreadId)

                systemLogManager.log(
                    eventCode = SystemLogEventCode.CONVERSATION_CLEARED,
                    source = SystemLogSource.CONVERSATION_REPO
                )

                if (isCurrentToken(token) && isActive) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.IDLE,
                            aiProcessingPhase = AiProcessingPhase.IDLE,
                            isOperationActive = false,
                            lastIntentSnapshot = null,
                            activeClarificationPrompt = null,
                            aiErrorState = null,
                            statusDetail = "Conversation cleared",
                            transientNotice = "Conversation history cleared."
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.CONVERSATION_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("clear_thread"))
                )
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Clear failed",
                            transientNotice = "Failed to clear conversation due to a local database error."
                        )
                    }
                }
            } finally {
                if (isCurrentToken(token) && _uiState.value.isOperationActive) {
                    _uiState.update { it.copy(isOperationActive = false) }
                }
            }
        }
    }

    private fun updatePerformanceProfile(profile: PerformanceProfile) {
        viewModelScope.launch {
            try {
                preferencesRepository.setPerformanceProfile(profile)
                systemLogManager.log(
                    eventCode = SystemLogEventCode.PREFERENCES_UPDATED,
                    source = SystemLogSource.PREFERENCES_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("performance_profile"))
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.PREFERENCES_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("performance_profile"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Preferences save failed",
                        transientNotice = "Failed to update performance profile."
                    )
                }
            }
        }
    }

    private fun updateReducedMotion(setting: ReducedMotionSetting) {
        viewModelScope.launch {
            try {
                preferencesRepository.setReducedMotion(setting)
                systemLogManager.log(
                    eventCode = SystemLogEventCode.PREFERENCES_UPDATED,
                    source = SystemLogSource.PREFERENCES_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("reduced_motion"))
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.PREFERENCES_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("reduced_motion"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Preferences save failed",
                        transientNotice = "Failed to update reduced motion setting."
                    )
                }
            }
        }
    }

    private fun handleCreateMemory(event: MorvaxControlEvent.CreateMemoryWithConsent) {
        if (!event.userConsented) {
            _uiState.update {
                it.copy(transientNotice = "Explicit user consent is required to save memory.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.createMemory(
                    category = MemoryCategory.fromKey(event.category),
                    title = event.title,
                    content = event.content,
                    userConsented = true
                )
                systemLogManager.log(
                    eventCode = SystemLogEventCode.MEMORY_CONSENT_UPDATED,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(
                        LogMetadataKey.CONFIG_FIELD to LogScalar.Text("create"),
                        LogMetadataKey.ITEM_COUNT to LogScalar.IntVal(memoryRepository.memoryItems.value.size)
                    )
                )
                _uiState.update { it.copy(transientNotice = "Memory saved with user consent.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("create_memory"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Memory save failed",
                        transientNotice = "Failed to save memory due to a local storage error."
                    )
                }
            }
        }
    }

    private fun handleUpdateMemory(event: MorvaxControlEvent.UpdateMemoryWithConsent) {
        if (!event.userConsented) {
            _uiState.update {
                it.copy(transientNotice = "Explicit user consent is required to update memory.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.updateMemory(
                    id = event.id,
                    category = MemoryCategory.fromKey(event.category),
                    title = event.title,
                    content = event.content,
                    userConsented = true
                )
                systemLogManager.log(
                    eventCode = SystemLogEventCode.MEMORY_CONSENT_UPDATED,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("update"))
                )
                _uiState.update { it.copy(transientNotice = "Memory updated.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("update_memory"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Memory update failed",
                        transientNotice = "Failed to update memory due to a local storage error."
                    )
                }
            }
        }
    }

    private fun handleDeleteMemory(memoryId: Long) {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active operation to finish.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.deleteMemory(memoryId)
                systemLogManager.log(
                    eventCode = SystemLogEventCode.MEMORY_CONSENT_UPDATED,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(
                        LogMetadataKey.CONFIG_FIELD to LogScalar.Text("delete"),
                        LogMetadataKey.ITEM_COUNT to LogScalar.IntVal(memoryRepository.memoryItems.value.size)
                    )
                )
                _uiState.update { it.copy(transientNotice = "Memory deleted.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("delete_memory"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Delete memory failed",
                        transientNotice = "Failed to delete memory due to a local storage error."
                    )
                }
            }
        }
    }

    private fun handleClearAllMemory() {
        if (_uiState.value.isOperationActive) {
            _uiState.update {
                it.copy(transientNotice = "Please wait for the active operation to finish.")
            }
            return
        }
        viewModelScope.launch {
            try {
                memoryRepository.clearAllMemory()
                systemLogManager.log(
                    eventCode = SystemLogEventCode.MEMORY_CONSENT_UPDATED,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(
                        LogMetadataKey.CONFIG_FIELD to LogScalar.Text("clear_all"),
                        LogMetadataKey.ITEM_COUNT to LogScalar.IntVal(0)
                    )
                )
                _uiState.update { it.copy(transientNotice = "All consented memory cleared.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                systemLogManager.log(
                    eventCode = SystemLogEventCode.INTERNAL_STORAGE_ERROR,
                    source = SystemLogSource.MEMORY_REPO,
                    metadata = mapOf(LogMetadataKey.CONFIG_FIELD to LogScalar.Text("clear_all_memory"))
                )
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Clear memory failed",
                        transientNotice = "Failed to clear all memory due to a local storage error."
                    )
                }
            }
        }
    }

    private fun mapConfigToUiState(
        config: AiProviderConfig,
        current: ActiveAiProviderUiState
    ): ActiveAiProviderUiState {
        return current.copy(
            providerId = config.activeProviderId,
            providerIdKey = config.providerIdKey,
            providerDisplayName = config.activeProviderId.displayName,
            modelId = config.modelId,
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.readTimeoutMs,
            maxOutputTokens = config.maxOutputTokens
        )
    }

    private fun slotVaultStatus(
        snapshot: ProviderStatusSnapshot?,
        slot: ApiKeySlot
    ): VaultKeyStatus {
        return when (slot) {
            ApiKeySlot.PRIMARY -> snapshot?.primaryStatus?.vaultStatus ?: VaultKeyStatus.MISSING
            ApiKeySlot.BACKUP_1 -> snapshot?.backup1Status?.vaultStatus ?: VaultKeyStatus.MISSING
            ApiKeySlot.BACKUP_2 -> snapshot?.backup2Status?.vaultStatus ?: VaultKeyStatus.MISSING
        }
    }

    private fun resolveSummaryVaultStatus(snapshot: ProviderStatusSnapshot?): VaultKeyStatus? {
        if (snapshot == null) return null
        val statuses = listOf(
            snapshot.primaryStatus.vaultStatus,
            snapshot.backup1Status.vaultStatus,
            snapshot.backup2Status.vaultStatus
        )
        return resolveBestFromList(statuses)
    }

    private fun resolveBestFromMap(statuses: Map<ApiKeySlot, VaultKeyStatus>): VaultKeyStatus {
        return resolveBestFromList(ApiKeySlot.entries.map { statuses[it] ?: VaultKeyStatus.MISSING })
    }

    private fun resolveBestFromList(statuses: List<VaultKeyStatus>): VaultKeyStatus {
        return when {
            statuses.any { it == VaultKeyStatus.PRESENT } -> VaultKeyStatus.PRESENT
            statuses.all { it == VaultKeyStatus.MISSING } -> VaultKeyStatus.MISSING
            statuses.any { it == VaultKeyStatus.UNRECOVERABLE } -> VaultKeyStatus.UNRECOVERABLE
            statuses.any { it == VaultKeyStatus.TEMPORARY_UNAVAILABLE || it == VaultKeyStatus.STORAGE_UNCERTAIN } ->
                VaultKeyStatus.TEMPORARY_UNAVAILABLE
            else -> VaultKeyStatus.CORRUPTED
        }
    }

    private fun nextOperationToken(): Long {
        activeOperationToken += 1L
        return activeOperationToken
    }

    private fun isCurrentToken(token: Long): Boolean = token == activeOperationToken

    override fun onCleared() {
        activeOperationToken += 1L
        activeOperationJob?.cancel()
        activeOperationJob = null
        workflowRuntime.cancelActiveRun()
        pendingUpgradeBytes = null
        pendingRunPlan = null
        pendingApprovalReqs = emptyList()
        super.onCleared()
    }

    companion object {
        private const val DIAGNOSTIC_LOG_COOLDOWN_MS = 30_000L
    }
}
