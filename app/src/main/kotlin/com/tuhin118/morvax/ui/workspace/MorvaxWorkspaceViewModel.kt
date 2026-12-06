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
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
import java.util.Locale

class MorvaxWorkspaceViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val conversationRepository: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val connectivityMonitor: ConnectivityMonitor,
    private val deviceDiagnostics: DeviceDiagnostics,
    private val apiKeyVault: ApiKeyVault,
    private val aiProviderConfigRepository: AiProviderConfigRepository,
    private val aiProviderManager: AiProviderManager,
    private val intentUnderstandingEngine: IntentUnderstandingEngine
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        MorvaxWorkspaceUiState(
            connectionMode = connectivityMonitor.connectionMode.value,
            preferences = preferencesRepository.preferences.value,
            diagnostics = deviceDiagnostics.capture(),
            activeAiProvider = mapConfigToUiState(
                config = aiProviderConfigRepository.config.value,
                current = ActiveAiProviderUiState()
            )
        )
    )
    val uiState: StateFlow<MorvaxWorkspaceUiState> = _uiState.asStateFlow()

    private var activeOperationJob: Job? = null
    private var activeOperationToken: Long = 0L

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
                    state.copy(
                        activeAiProvider = mapConfigToUiState(
                            config = config,
                            current = state.activeAiProvider
                        )
                    )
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
                val keyStatus = apiKeyVault.getGeminiKeyStatus()

                if (isCurrentToken(token) && isActive) {
                    _uiState.update { state ->
                        state.copy(
                            activityState = MorvaxActivityState.IDLE,
                            isOperationActive = false,
                            statusDetail = "MORVAX Ready",
                            diagnostics = deviceDiagnostics.capture(),
                            activeAiProvider = state.activeAiProvider.copy(keyStatus = keyStatus)
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Database initialization failed",
                            transientNotice = e.message ?: "Local database failed to initialize."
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
            is MorvaxControlEvent.SaveApiKey -> handleSaveApiKey(event.rawApiKey)
            MorvaxControlEvent.ClearApiKey -> handleClearApiKey()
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
                            configFeedbackMessage = null
                        )
                    )
                }
            }
        }
    }

    private fun handleSubmitInput() {
        if (_uiState.value.isOperationActive) return

        val rawInput = _uiState.value.draftInput
        if (rawInput.isBlank()) return

        // Validate original raw input length before trimming or persisting.
        if (rawInput.length > AiBounds.MAX_USER_INPUT_CHARS) {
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

        _uiState.update {
            it.copy(
                draftInput = "",
                aiErrorState = null,
                activeClarificationPrompt = null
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

                // Step 3: Persist USER message to SQLite.
                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.USER,
                    content = trimmedInput,
                    activityTag = MorvaxActivityState.EXECUTING.name,
                    connectionTag = connTag
                )

                currentCoroutineContext().ensureActive()
                if (!isCurrentToken(token)) return@launch

                // Step 4: Local Command Priority (/status and /diagnostics never hit AI API).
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

                // Step 5: Block Cloud AI when OFFLINE or DEGRADED.
                if (connectionMode != ConnectionMode.ONLINE) {
                    val offlineMsg = if (connectionMode == ConnectionMode.OFFLINE) {
                        "Device is offline. Cloud AI is unavailable; message saved locally. Local commands (/status, /diagnostics) remain available."
                    } else {
                        "Internet connection is unvalidated or degraded. Cloud AI cannot run reliably; message saved locally."
                    }
                    conversationRepository.appendMessage(
                        threadId = threadId,
                        role = MessageRole.SYSTEM_LOCAL,
                        content = offlineMsg,
                        activityTag = MorvaxActivityState.ERROR.name,
                        connectionTag = connTag
                    )
                    if (isCurrentToken(token)) {
                        _uiState.update {
                            it.copy(
                                activityState = MorvaxActivityState.ERROR,
                                aiProcessingPhase = AiProcessingPhase.FAILED,
                                isOperationActive = false,
                                statusDetail = "Offline / No Internet",
                                aiErrorState = AiErrorUiState(
                                    errorType = AiErrorType.OFFLINE_OR_DEGRADED,
                                    userMessage = offlineMsg
                                )
                            )
                        }
                    }
                    return@launch
                }

                // Step 6: Build bounded AI context from ConversationRepository (excludes SYSTEM_LOCAL).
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

                // Step 7: Single-request IntentUnderstandingEngine call (no auto-retry).
                val engineResult = intentUnderstandingEngine.analyze(
                    userInput = trimmedInput,
                    conversationHistory = priorHistory
                )

                // Cancellation check BEFORE saving any AI output or updating state.
                currentCoroutineContext().ensureActive()
                if (!isCurrentToken(token) || !isActive) return@launch

                when (engineResult) {
                    is IntentEngineResult.Success -> {
                        shouldReturnIdle = handleSuccessfulAnalysis(
                            token = token,
                            threadId = threadId,
                            connTag = connTag,
                            analysis = engineResult.analysis
                        )
                    }
                    is IntentEngineResult.Failure -> {
                        handleAiFailure(token = token, error = engineResult.error)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            aiProcessingPhase = AiProcessingPhase.FAILED,
                            isOperationActive = false,
                            statusDetail = "Operation failed",
                            aiErrorState = AiErrorUiState(
                                errorType = AiErrorType.UNKNOWN,
                                userMessage = e.message ?: "Unexpected error processing your request."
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
        analysis: IntentAnalysisResult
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
                // Phase 2 NEVER executes system actions or claims action success.
                val actionNotice = buildString {
                    if (analysis.requiresClarification) {
                        val prompt = analysis.clarificationPrompt
                            ?: IntentBounds.DEFAULT_ACTION_CLARIFICATION_PROMPT
                        appendLine("Clarification Needed: $prompt")
                        appendLine()
                    }
                    appendLine("Intent Detected: ACTION_REQUEST (Advisory Confidence: $formattedConfidence)")
                    appendLine("Interpreted Goal: ${analysis.interpretedGoal}")
                    append("Note: System and tool action execution is not enabled in Phase 2 (scheduled for Phase 3). No device action was executed.")
                }

                conversationRepository.appendMessage(
                    threadId = threadId,
                    role = MessageRole.SYSTEM_LOCAL,
                    content = actionNotice,
                    activityTag = analysis.intentType.name,
                    connectionTag = connTag
                )

                if (!isCurrentToken(token)) return false

                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.SUCCESS,
                        aiProcessingPhase = if (analysis.requiresClarification) {
                            AiProcessingPhase.AWAITING_CLARIFICATION
                        } else {
                            AiProcessingPhase.COMPLETED
                        },
                        isOperationActive = false,
                        statusDetail = if (analysis.requiresClarification) {
                            "Action clarification required"
                        } else {
                            "Action intent logged (Phase 3 pending)"
                        },
                        lastIntentSnapshot = snapshot,
                        activeClarificationPrompt = if (analysis.requiresClarification) {
                            analysis.clarificationPrompt ?: IntentBounds.DEFAULT_ACTION_CLARIFICATION_PROMPT
                        } else {
                            null
                        }
                    )
                }
                delay(400L)
                return true
            }

            analysis.requiresClarification || analysis.intentType == IntentType.UNKNOWN -> {
                // Do NOT save an empty assistantReply as ASSISTANT_AI when clarification is needed.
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
                // QUESTION, INFORMATION_REQUEST, or CONVERSATION with non-empty assistantReply.
                val replyText = analysis.assistantReply?.trim()
                if (replyText.isNullOrEmpty()) {
                    handleAiFailure(
                        token = token,
                        error = AiError(
                            type = AiErrorType.INVALID_RESPONSE,
                            httpStatusCode = 200,
                            userMessage = "AI returned an empty assistant reply; nothing was saved."
                        )
                    )
                    return false
                }

                conversationRepository.appendAiAssistantMessage(
                    threadId = threadId,
                    content = replyText,
                    activityTag = analysis.intentType.name,
                    connectionTag = connTag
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

    private suspend fun handleAiFailure(token: Long, error: AiError) {
        if (!isCurrentToken(token)) return

        val shouldRefreshKeyStatus = error.type in setOf(
            AiErrorType.MISSING_API_KEY,
            AiErrorType.INVALID_API_KEY,
            AiErrorType.UNAUTHENTICATED,
            AiErrorType.API_KEY_RESTRICTED,
            AiErrorType.VAULT_KEY_CORRUPTED,
            AiErrorType.VAULT_KEY_UNRECOVERABLE,
            AiErrorType.VAULT_TEMPORARY_UNAVAILABLE
        )
        val refreshedKeyStatus = if (shouldRefreshKeyStatus) {
            apiKeyVault.getGeminiKeyStatus()
        } else {
            _uiState.value.activeAiProvider.keyStatus
        }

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
                activeAiProvider = state.activeAiProvider.copy(keyStatus = refreshedKeyStatus)
            )
        }
    }

    private fun buildLocalDiagnosticsReply(mode: ConnectionMode): String {
        val diag = deviceDiagnostics.capture()
        _uiState.update { it.copy(diagnostics = diag) }
        val providerState = _uiState.value.activeAiProvider
        return buildString {
            appendLine("MORVAX Local Diagnostics (Phase 2)")
            appendLine("• Device: ${diag.manufacturer} ${diag.deviceModel}")
            appendLine("• Android: ${diag.androidVersion} (SDK ${diag.sdkInt})")
            appendLine("• RAM: ${diag.availableRamMb} MB free / ${diag.totalRamMb} MB total")
            appendLine("• ConnectionMode: ${mode.name}")
            appendLine("• AI Provider: ${providerState.providerDisplayName} (${providerState.modelId})")
            appendLine("• API Key Status: ${providerState.keyStatusLabel}")
            appendLine("• PowerSave: ${diag.isPowerSaveMode} | Sys Reduced Motion: ${diag.isSystemReducedMotion}")
            append("• Consented Memory Entries: ${_uiState.value.memoryItems.size}")
        }
    }

    private fun handleSaveApiKey(rawApiKey: String) {
        if (_uiState.value.activeAiProvider.isKeyOperationInProgress) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    activeAiProvider = state.activeAiProvider.copy(
                        isKeyOperationInProgress = true,
                        vaultFeedbackMessage = null
                    )
                )
            }
            try {
                val saveResult = apiKeyVault.saveGeminiApiKey(rawApiKey)
                val latestStatus = apiKeyVault.getGeminiKeyStatus()

                when (saveResult) {
                    VaultSaveResult.Success -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    keyStatus = latestStatus,
                                    isKeyOperationInProgress = false,
                                    apiKeySaveSuccessCounter = state.activeAiProvider.apiKeySaveSuccessCounter + 1L,
                                    vaultFeedbackMessage = "Gemini API key saved securely.",
                                    vaultFeedbackIsError = false
                                ),
                                aiErrorState = if (state.aiErrorState?.errorType in setOf(
                                        AiErrorType.MISSING_API_KEY,
                                        AiErrorType.INVALID_API_KEY,
                                        AiErrorType.VAULT_KEY_CORRUPTED,
                                        AiErrorType.VAULT_KEY_UNRECOVERABLE
                                    )
                                ) {
                                    null
                                } else {
                                    state.aiErrorState
                                },
                                transientNotice = "API key saved."
                            )
                        }
                    }
                    is VaultSaveResult.Failure -> {
                        // Do NOT increment apiKeySaveSuccessCounter so UI keeps input intact.
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    keyStatus = latestStatus,
                                    isKeyOperationInProgress = false,
                                    vaultFeedbackMessage = saveResult.userMessage,
                                    vaultFeedbackIsError = true
                                ),
                                transientNotice = saveResult.userMessage
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                val fallbackStatus = runCatching { apiKeyVault.getGeminiKeyStatus() }
                    .getOrDefault(_uiState.value.activeAiProvider.keyStatus)
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            keyStatus = fallbackStatus,
                            isKeyOperationInProgress = false,
                            vaultFeedbackMessage = "Failed to save API key safely.",
                            vaultFeedbackIsError = true
                        )
                    )
                }
            }
        }
    }

    private fun handleClearApiKey() {
        if (_uiState.value.activeAiProvider.isKeyOperationInProgress) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    activeAiProvider = state.activeAiProvider.copy(
                        isKeyOperationInProgress = true,
                        vaultFeedbackMessage = null
                    )
                )
            }
            try {
                val clearResult = apiKeyVault.clearGeminiApiKey()
                val latestStatus = apiKeyVault.getGeminiKeyStatus()

                when (clearResult) {
                    VaultClearResult.Success -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    keyStatus = latestStatus,
                                    isKeyOperationInProgress = false,
                                    vaultFeedbackMessage = "Stored Gemini API key cleared.",
                                    vaultFeedbackIsError = false
                                ),
                                transientNotice = "API key cleared."
                            )
                        }
                    }
                    is VaultClearResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    keyStatus = latestStatus,
                                    isKeyOperationInProgress = false,
                                    vaultFeedbackMessage = clearResult.userMessage,
                                    vaultFeedbackIsError = true
                                ),
                                transientNotice = clearResult.userMessage
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _uiState.update { state ->
                    state.copy(
                        activeAiProvider = state.activeAiProvider.copy(
                            isKeyOperationInProgress = false,
                            vaultFeedbackMessage = "Failed to clear stored API key.",
                            vaultFeedbackIsError = true
                        )
                    )
                }
            }
        }
    }

    private fun handleUpdateModelId(modelId: String) {
        if (_uiState.value.activeAiProvider.isConfigOperationInProgress) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    activeAiProvider = state.activeAiProvider.copy(
                        isConfigOperationInProgress = true,
                        configFeedbackMessage = null
                    )
                )
            }
            try {
                when (val result = aiProviderConfigRepository.setModelId(modelId)) {
                    ConfigUpdateResult.Success -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isConfigOperationInProgress = false,
                                    configFeedbackMessage = "Model ID updated.",
                                    configFeedbackIsError = false
                                ),
                                transientNotice = "Model ID updated."
                            )
                        }
                    }
                    is ConfigUpdateResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isConfigOperationInProgress = false,
                                    configFeedbackMessage = result.userMessage,
                                    configFeedbackIsError = true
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
                        activeAiProvider = state.activeAiProvider.copy(
                            isConfigOperationInProgress = false,
                            configFeedbackMessage = "Failed to update model ID.",
                            configFeedbackIsError = true
                        )
                    )
                }
            }
        }
    }

    private fun handleUpdateTimeouts(connectTimeoutMs: Int, readTimeoutMs: Int) {
        if (_uiState.value.activeAiProvider.isConfigOperationInProgress) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    activeAiProvider = state.activeAiProvider.copy(
                        isConfigOperationInProgress = true,
                        configFeedbackMessage = null
                    )
                )
            }
            try {
                when (val result = aiProviderConfigRepository.setTimeouts(connectTimeoutMs, readTimeoutMs)) {
                    ConfigUpdateResult.Success -> {
                        val updated = aiProviderConfigRepository.config.value
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isConfigOperationInProgress = false,
                                    configFeedbackMessage = "Timeouts saved (${updated.connectTimeoutMs} ms / ${updated.readTimeoutMs} ms).",
                                    configFeedbackIsError = false
                                )
                            )
                        }
                    }
                    is ConfigUpdateResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isConfigOperationInProgress = false,
                                    configFeedbackMessage = result.userMessage,
                                    configFeedbackIsError = true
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
                        activeAiProvider = state.activeAiProvider.copy(
                            isConfigOperationInProgress = false,
                            configFeedbackMessage = "Failed to update timeouts.",
                            configFeedbackIsError = true
                        )
                    )
                }
            }
        }
    }

    private fun handleUpdateMaxOutputTokens(maxOutputTokens: Int) {
        if (_uiState.value.activeAiProvider.isConfigOperationInProgress) return

        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    activeAiProvider = state.activeAiProvider.copy(
                        isConfigOperationInProgress = true,
                        configFeedbackMessage = null
                    )
                )
            }
            try {
                when (val result = aiProviderConfigRepository.setMaxOutputTokens(maxOutputTokens)) {
                    ConfigUpdateResult.Success -> {
                        val updated = aiProviderConfigRepository.config.value
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isConfigOperationInProgress = false,
                                    configFeedbackMessage = "Max output tokens saved (${updated.maxOutputTokens}).",
                                    configFeedbackIsError = false
                                )
                            )
                        }
                    }
                    is ConfigUpdateResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                activeAiProvider = state.activeAiProvider.copy(
                                    isConfigOperationInProgress = false,
                                    configFeedbackMessage = result.userMessage,
                                    configFeedbackIsError = true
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
                        activeAiProvider = state.activeAiProvider.copy(
                            isConfigOperationInProgress = false,
                            configFeedbackMessage = "Failed to update max output tokens.",
                            configFeedbackIsError = true
                        )
                    )
                }
            }
        }
    }

    private fun refreshSystemAndVaultStatus() {
        connectivityMonitor.refresh()
        viewModelScope.launch {
            val keyStatus = try {
                apiKeyVault.getGeminiKeyStatus()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                VaultKeyStatus.TEMPORARY_UNAVAILABLE
            }
            _uiState.update { state ->
                state.copy(
                    diagnostics = deviceDiagnostics.capture(),
                    activeAiProvider = state.activeAiProvider.copy(keyStatus = keyStatus)
                )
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
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Delete message failed",
                        transientNotice = "Failed to delete message: ${e.message ?: "Database error"}"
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
            } catch (e: Exception) {
                if (isCurrentToken(token)) {
                    _uiState.update {
                        it.copy(
                            activityState = MorvaxActivityState.ERROR,
                            isOperationActive = false,
                            statusDetail = "Clear failed: ${e.message ?: "Database error"}",
                            transientNotice = "Failed to clear conversation: ${e.message ?: "Database error"}"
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
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Preferences save failed",
                        transientNotice = "Failed to update performance profile: ${e.message ?: "Storage error"}"
                    )
                }
            }
        }
    }

    private fun updateReducedMotion(setting: ReducedMotionSetting) {
        viewModelScope.launch {
            try {
                preferencesRepository.setReducedMotion(setting)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Preferences save failed",
                        transientNotice = "Failed to update reduced motion: ${e.message ?: "Storage error"}"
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
                _uiState.update { it.copy(transientNotice = "Memory saved with user consent.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Memory save failed",
                        transientNotice = "Failed to save memory: ${e.message ?: "Database error"}"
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
                _uiState.update { it.copy(transientNotice = "Memory updated.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Memory update failed",
                        transientNotice = "Failed to update memory: ${e.message ?: "Database error"}"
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
                _uiState.update { it.copy(transientNotice = "Memory deleted.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Delete memory failed",
                        transientNotice = "Failed to delete memory: ${e.message ?: "Database error"}"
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
                _uiState.update { it.copy(transientNotice = "All consented memory cleared.") }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activityState = MorvaxActivityState.ERROR,
                        statusDetail = "Clear memory failed",
                        transientNotice = "Failed to clear all memory: ${e.message ?: "Database error"}"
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
            providerDisplayName = config.activeProviderId.displayName,
            modelId = config.modelId,
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.readTimeoutMs,
            maxOutputTokens = config.maxOutputTokens
        )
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
        super.onCleared()
    }
}